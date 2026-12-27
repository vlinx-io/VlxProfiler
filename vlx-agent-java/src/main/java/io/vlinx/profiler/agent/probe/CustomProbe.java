package io.vlinx.profiler.agent.probe;

import io.vlinx.profiler.agent.AgentLog;

import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;

import java.util.Collections;
import java.util.HashSet;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.LongAdder;

/**
 * Probe backed by a user-defined {@link ProbeDefinition}.
 *
 * <p>Implements {@link Probe} and registers in {@link ProbeRegistry} identically to built-in probes,
 * inheriting payload normalization, call-tree splitting, nesting suppression, rate limiting, template
 * aggregation, and UI views without special-casing.
 *
 * <p>{@link #matchesClass} runs on every class load, so it never parses pattern strings at runtime
 * and relies solely on the precompiled prefix/suffix checks in {@link ClassMatcher}.
 */
public final class CustomProbe implements Probe, ProbeRegistry.PrefixHinted {

    /** Matches {@code HttpClientProbe.RECEIVER_ARG}: resolve payload from {@code this}. */
    static final int RECEIVER_ARG = -2;

    private final ProbeDefinition definition;

    /** Count of instrumented methods; reported at shutdown if zero so silent typos are surfaced. */
    private final AtomicInteger instrumentedMethods = new AtomicInteger();

    /** Deduplicates warning keys so broad patterns do not flood logs. */
    private final Set<String> warned = Collections.synchronizedSet(new HashSet<>());

    /**
     * Self-diagnostics tracking total payload-resolution time, invocation count, and failure count.
     *
     * <p>Payload getter chains execute user-selected methods on application threads; exposing the
     * measured overhead directly lets users spot expensive getters. Uses {@link LongAdder} to avoid
     * cache-line contention under concurrent event recording.
     */
    private final LongAdder resolveNanos = new LongAdder();
    private final LongAdder resolveCalls = new LongAdder();
    private final LongAdder resolveFailures = new LongAdder();

    public CustomProbe(ProbeDefinition definition) {
        this.definition = definition;
    }

    public ProbeDefinition definition() {
        return definition;
    }

    public int instrumentedMethods() {
        return instrumentedMethods.get();
    }

    @Override
    public String name() {
        return definition.name();
    }

    @Override
    public String displayName() {
        return definition.displayName();
    }

    @Override
    public int payloadKind() {
        return definition.payloadKind();
    }

    @Override
    public String[] classPrefixes() {
        return new String[]{definition.classes().prefix()};
    }

    @Override
    public boolean matchesClass(String internalClassName) {
        return definition.classes().matches(internalClassName);
    }

    @Override
    public boolean isSplit() {
        return definition.isSplit();
    }

    @Override
    public InterceptPlan planFor(String internalClassName, String methodName, String descriptor,
                                 int access) {
        // Abstract and native methods have no bytecode body to instrument
        if ((access & Opcodes.ACC_ABSTRACT) != 0 || (access & Opcodes.ACC_NATIVE) != 0) {
            return null;
        }
        boolean isStatic = (access & Opcodes.ACC_STATIC) != 0;
        for (int i = 0; i < definition.methods().size(); i++) {
            ProbeDefinition.MethodRule rule = definition.methods().get(i);
            if (!rule.method.equals(methodName)) {
                continue;
            }
            InterceptPlan plan = planForRule(rule, i, internalClassName, methodName, descriptor,
                    isStatic);
            if (plan != null) {
                instrumentedMethods.incrementAndGet();
            }
            return plan;
        }
        return null;
    }

    /**
     * Build an {@link InterceptPlan} for {@code rule} while validating its payload chain against the
     * target method signature at class-load time.
     *
     * <p>Validating during transformation surfaces type or arity mismatches immediately with the
     * exact rule origin and method name rather than silently emitting empty payloads at runtime.
     */
    private InterceptPlan planForRule(ProbeDefinition.MethodRule rule, int eventType,
                                      String internalClassName, String methodName,
                                      String descriptor, boolean isStatic) {
        int kind = rule.kind == ProbeDefinition.KIND_SPLIT
                ? InterceptPlan.KIND_SPLIT : InterceptPlan.KIND_PAYLOAD;
        PayloadChain chain = rule.payload;
        if (chain == null) {
            // No payload extraction; record invocation count and duration only
            return new InterceptPlan(kind, eventType, -1);
        }

        String at = internalClassName.replace('/', '.') + "." + methodName;
        Type[] args = Type.getArgumentTypes(descriptor);

        if (chain.rootKind() == PayloadChain.ROOT_THIS) {
            if (isStatic) {
                warnOnce(rule, at, "payload chain starts with 'this', but " + at
                        + " is static and has no receiver");
                return null;
            }
            return new InterceptPlan(kind, eventType, -1, RECEIVER_ARG);
        }

        int index = chain.argIndex();
        if (index >= args.length) {
            warnOnce(rule, at, "payload chain requests parameter " + index + ", but " + at
                    + " only has " + args.length + " parameter(s)");
            return null;
        }
        boolean isReference = args[index].getSort() == Type.OBJECT
                || args[index].getSort() == Type.ARRAY;
        if (chain.linkCount() == 0) {
            // Bare argN requires parameter N itself to be java.lang.String so instrumented bytecode
            // can pass it directly with zero allocation or reflection.
            if (!isString(args[index])) {
                warnOnce(rule, at, "payload chain specifies " + chain.source() + ", but parameter "
                        + index + " of " + at + " is " + args[index].getClassName()
                        + ", not String; use " + chain.source()
                        + ".getXxx() or select another parameter");
                return null;
            }
            return new InterceptPlan(kind, eventType, index);
        }
        if (!isReference) {
            warnOnce(rule, at, "payload chain calls a method on parameter " + index + ", but in "
                    + at + " that parameter has primitive type " + args[index].getClassName());
            return null;
        }
        return new InterceptPlan(kind, eventType, -1, index);
    }

    private static boolean isString(Type type) {
        return type.getSort() == Type.OBJECT && "java/lang/String".equals(type.getInternalName());
    }

    /**
     * Resolve the event payload by evaluating the rule's getter chain.
     *
     * <p>{@code eventType} is the rule's index in {@link ProbeDefinition#methods()}, disambiguating
     * definitions that declare multiple method rules with distinct payload chains.
     */
    @Override
    public String resolvePayload(int eventType, Object source) {
        if (eventType < 0 || eventType >= definition.methods().size()) {
            return null;
        }
        ProbeDefinition.MethodRule rule = definition.methods().get(eventType);
        if (rule.payload == null) {
            return null;
        }
        long started = System.nanoTime();
        String payload;
        try {
            payload = rule.payload.resolve(source, (link, type) -> onBadMethod(rule, link, type));
        } finally {
            resolveNanos.add(System.nanoTime() - started);
            resolveCalls.increment();
        }
        if (payload == null) {
            resolveFailures.increment();
        }
        return payload;
    }

    /**
     * Log once when a getter step cannot be found or returns an unsupported type, so empty payloads
     * in the UI can be distinguished from an idle probe.
     */
    private void onBadMethod(ProbeDefinition.MethodRule rule, int linkIndex, Class<?> type) {
        String method = rule.payload.methodAt(linkIndex);
        if (warned.add("resolve|" + rule.origin + "|" + linkIndex + "|" + type.getName())) {
            AgentLog.error("Probe " + definition.name() + " (" + rule.origin + "): step "
                    + (linkIndex + 1) + " " + method + "() in payload chain "
                    + rule.payload.source() + " could not be resolved on " + type.getName()
                    + ". Either this class has no such public no-arg method, "
                    + "or its return type is neither String nor a primitive"
                    + (linkIndex == rule.payload.linkCount() - 1 ? ""
                            : " (intermediate steps must return an object reference)")
                    + ". Payload for this event will be empty");
        }
    }

    /** Total time in nanoseconds spent resolving payloads. */
    public long resolveNanos() {
        return resolveNanos.sum();
    }

    /** Total number of payload resolution attempts. */
    public long resolveCalls() {
        return resolveCalls.sum();
    }

    /** Number of payload resolution attempts that returned {@code null}. */
    public long resolveFailures() {
        return resolveFailures.sum();
    }

    private void warnOnce(ProbeDefinition.MethodRule rule, String at, String message) {
        if (warned.add(rule.origin + "|" + at)) {
            AgentLog.warn("Probe " + definition.name() + " (" + rule.origin + "): " + message
                    + "; skipping method");
        }
    }
}
