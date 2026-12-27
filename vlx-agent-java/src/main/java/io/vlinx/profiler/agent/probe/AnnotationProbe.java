package io.vlinx.profiler.agent.probe;

import io.vlinx.profiler.agent.AgentLog;

import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;

import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;

/**
 * Probe scanner for methods annotated with {@code @VlxProbe}.
 *
 * <p>While external probe definition files target third-party frameworks without modifying their
 * source code, {@code @VlxProbe} lets application authors group or split Call Trees by domain
 * dimensions such as tenant, job type, or channel.
 *
 * <p>Scanning is restricted to the explicit package pattern configured via {@code annotations=} so
 * prefix filtering skips unrelated classes without parsing their bytecode. Because {@code @VlxProbe}
 * has {@code CLASS} retention, ASM reads it directly from class bytes and the annotation jar is not
 * required on the runtime classpath.
 */
public final class AnnotationProbe implements Probe, ProbeRegistry.PrefixHinted {

    /** JVM type descriptor of {@code @VlxProbe}, matched directly from bytecode without loading the class. */
    public static final String DESCRIPTOR = "Lio/vlinx/profiler/probe/api/VlxProbe;";

    private final ClassMatcher scope;
    private final ProbeRegistry registry;

    /** Dynamically registered probe placeholders keyed by probe name, created on first encounter. */
    private final Map<String, Registered> byName = new LinkedHashMap<>();

    private final Set<String> warned = Collections.synchronizedSet(new HashSet<>());

    /**
     * Per-thread annotation metadata collected during the bytecode pre-pass for the class currently
     * being transformed.
     */
    private final ThreadLocal<Facts> current = new ThreadLocal<>();

    public AnnotationProbe(ClassMatcher scope, ProbeRegistry registry) {
        this.scope = scope;
        this.registry = registry;
    }

    /** Method-level {@code @VlxProbe} attributes and parameter names extracted from a class file. */
    public interface Facts {
        /**
         * @param key method name concatenated with its JVM descriptor
         * @return parsed {@code @VlxProbe} metadata, or {@code null} if not annotated
         */
        Mark markOf(String key);
    }

    /** Parsed {@code @VlxProbe} values and method parameter names for a single method. */
    public static final class Mark {
        public String name = "";
        public String displayName = "";
        public boolean split;
        public String payload = "";
        /** Method parameter names when compiled with {@code -parameters}; empty if unavailable. */
        public String[] parameterNames = new String[0];
    }

    /** Installs annotation metadata before transforming a class on the current thread. */
    public void beginClass(Facts facts) {
        current.set(facts);
    }

    /** Clears thread-local annotation metadata after transforming a class. */
    public void endClass() {
        current.remove();
    }

    @Override
    public String name() {
        return "annotated";
    }

    @Override
    public String displayName() {
        return "Annotation Probe";
    }

    @Override
    public String[] classPrefixes() {
        return new String[]{scope.prefix()};
    }

    @Override
    public boolean matchesClass(String internalClassName) {
        return scope.matches(internalClassName);
    }

    @Override
    public InterceptPlan planFor(String internalClassName, String methodName, String descriptor,
                                 int access) {
        Facts facts = current.get();
        if (facts == null) {
            return null;
        }
        if ((access & Opcodes.ACC_ABSTRACT) != 0 || (access & Opcodes.ACC_NATIVE) != 0) {
            return null;
        }
        Mark mark = facts.markOf(methodName + descriptor);
        if (mark == null) {
            return null;
        }

        String at = internalClassName.replace('/', '.') + "." + methodName;
        String probeName = mark.name.isEmpty() ? simpleNameOf(internalClassName) : mark.name;
        Registered registered = registerIfNeeded(probeName, mark, at);
        if (registered == null) {
            return null;
        }

        int kind = mark.split ? InterceptPlan.KIND_SPLIT : InterceptPlan.KIND_PAYLOAD;
        int argIndex = payloadArgIndexOf(mark, descriptor, at);
        return new InterceptPlan(kind, 0, argIndex, -1, InterceptPlan.ATTACH_NONE, -1,
                registered.id);
    }

    /**
     * Assigns a probe ID and registers the probe with the native agent on first encounter of
     * {@code probeName}.
     *
     * <p>Annotated application classes load lazily, so probe names are discovered incrementally at
     * class load time rather than via an upfront classpath scan.
     */
    private synchronized Registered registerIfNeeded(String probeName, Mark mark, String at) {
        Registered existing = byName.get(probeName);
        if (existing != null) {
            if (existing.split != mark.split && warned.add("split|" + probeName)) {
                AgentLog.warn("Annotation probe '" + probeName + "' at " + at
                        + " specifies a different split setting than an earlier method with the same name; "
                        + "split mode is probe-wide, keeping the first seen value");
            }
            return existing;
        }
        if (registry.contains(probeName)) {
            if (warned.add("dup|" + probeName)) {
                AgentLog.error("Skipping annotation probe '" + probeName + "' (" + at
                        + "): probe name is already in use by another probe");
            }
            return null;
        }
        Registered registered = new Registered(probeName,
                mark.displayName.isEmpty() ? probeName : mark.displayName, mark.split);
        registry.register(registered);
        registered.id = registry.idOf(registered);

        // Publish updated volatile lookup tables indexed by probe ID to ProbeRuntime.
        ProbeNative.registerProbe(registered.id, registered.name, registered.display,
                registered.split);
        ProbeNative.noteProbeStat(registered.id, "custom", "true");
        ProbeNative.noteProbeStat(registered.id, "event.0",
                at.substring(at.lastIndexOf('.') + 1));
        ProbeRuntime.setPayloadKinds(registry.payloadKinds());
        ProbeRuntime.setSplitProbes(registry.splitProbes());
        ProbeRuntime.setPayloadResolvers(registry.payloadResolvers());
        AgentLog.info("Registered annotation probe '" + registered.name + "' (" + registered.display
                + "), first seen on " + at + (registered.split ? " (split probe)" : ""));
        byName.put(probeName, registered);
        return registered;
    }

    /**
     * Resolves {@code mark.payload} to a zero-based {@code String} parameter index, falling back to
     * {@code argN} positional syntax when {@code -parameters} metadata is absent.
     *
     * @return parameter index, or -1 if no valid {@code String} payload parameter was resolved
     */
    private int payloadArgIndexOf(Mark mark, String descriptor, String at) {
        if (mark.payload.isEmpty()) {
            return -1;
        }
        Type[] args = Type.getArgumentTypes(descriptor);
        int index = -1;
        if (mark.parameterNames.length > 0) {
            for (int i = 0; i < mark.parameterNames.length && i < args.length; i++) {
                if (mark.payload.equals(mark.parameterNames[i])) {
                    index = i;
                    break;
                }
            }
        }
        if (index < 0 && mark.payload.startsWith("arg")) {
            try {
                index = Integer.parseInt(mark.payload.substring(3));
            } catch (NumberFormatException ignored) {
                index = -1;
            }
        }
        if (index < 0) {
            if (warned.add("payload|" + at + "|" + mark.payload)) {
                if (mark.parameterNames.length == 0) {
                    AgentLog.warn("Annotation probe on " + at + " specifies parameter name payload=\""
                            + mark.payload + "\", but the class was compiled without parameter names "
                            + "(javac -parameters). Use positional syntax (payload=\"arg0\") or compile "
                            + "with -parameters. Events will still be recorded without a payload");
                } else {
                    AgentLog.warn("Annotation probe on " + at + " specifies payload=\"" + mark.payload
                            + "\", which does not match any parameter name ("
                            + String.join(", ", mark.parameterNames)
                            + "). Events will still be recorded without a payload");
                }
            }
            return -1;
        }
        if (index >= args.length) {
            if (warned.add("range|" + at + "|" + mark.payload)) {
                AgentLog.warn("Annotation probe on " + at + " requests parameter index " + index
                        + ", but the method only has " + args.length
                        + " parameter(s). Events will still be recorded without a payload");
            }
            return -1;
        }
        boolean isString = args[index].getSort() == Type.OBJECT
                && "java/lang/String".equals(args[index].getInternalName());
        if (!isString) {
            if (warned.add("type|" + at + "|" + mark.payload)) {
                AgentLog.warn("Annotation probe on " + at + " requests parameter " + index
                        + " as payload, but its type is " + args[index].getClassName()
                        + ", not String. Pass a String parameter or use a probe definition file "
                        + "with an accessor chain. Events will still be recorded without a payload");
            }
            return -1;
        }
        return index;
    }

    private static String simpleNameOf(String internalClassName) {
        int slash = internalClassName.lastIndexOf('/');
        String simple = slash < 0 ? internalClassName : internalClassName.substring(slash + 1);
        int dollar = simple.lastIndexOf('$');
        return dollar < 0 ? simple : simple.substring(dollar + 1);
    }

    /** Registry placeholder occupying a dynamically assigned probe ID and display name. */
    private static final class Registered implements Probe {
        final String name;
        final String display;
        final boolean split;
        int id;

        Registered(String name, String display, boolean split) {
            this.name = name;
            this.display = display;
            this.split = split;
        }

        @Override
        public String name() {
            return name;
        }

        @Override
        public String displayName() {
            return display;
        }

        @Override
        public boolean isSplit() {
            return split;
        }

        @Override
        public boolean matchesClass(String internalClassName) {
            // Class matching is handled centrally by AnnotationProbe.
            return false;
        }

        @Override
        public InterceptPlan planFor(String internalClassName, String methodName,
                                     String descriptor, int access) {
            return null;
        }
    }
}
