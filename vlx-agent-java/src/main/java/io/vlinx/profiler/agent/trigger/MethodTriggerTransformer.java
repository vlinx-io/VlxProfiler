package io.vlinx.profiler.agent.trigger;

import io.vlinx.profiler.agent.AgentLog;
import io.vlinx.profiler.agent.probe.ProbeGuard;
import io.vlinx.profiler.agent.transform.SafeClassWriter;

import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassVisitor;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;
import org.objectweb.asm.commons.AdviceAdapter;

import java.lang.instrument.ClassFileTransformer;
import java.security.ProtectionDomain;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Bytecode transformer for method-invocation triggers that injects an entry notification into
 * user-specified target methods.
 *
 * <p>Method invocation is the only trigger condition requiring bytecode instrumentation; metric
 * conditions such as heap or CPU thresholds are evaluated by the native polling thread, whereas
 * method entry can only be observed inside the target method itself.
 *
 * <p>Although built on ASM like full CPU instrumentation, the design trade-offs are opposite:
 * CPU instrumentation covers thousands of methods with nanosecond-level overhead constraints,
 * whereas method triggers watch a few explicitly named methods whose actions (such as saving a
 * snapshot) take orders of magnitude longer. Emitted advice is therefore a plain static call
 * without shadow stacks or call tokens.
 *
 * <p>Only method entry is instrumented, not method exit. Triggers react to the invocation itself
 * rather than method duration (which belongs to Probes or CPU instrumentation), keeping the
 * emitted bytecode free of fallback exception handlers.
 */
public final class MethodTriggerTransformer implements ClassFileTransformer {

    private static final int ASM_API = Opcodes.ASM9;

    /** Single trigger rule binding a native trigger index to a target class and method pattern. */
    private static final class Rule {
        final int index;
        /** Target class in JVM internal name form, e.g. {@code com/example/Foo}. */
        final String internalClassName;
        /** Target method name, or {@code *} to match all methods in the class. */
        final String methodName;
        final boolean wantsArgs;

        Rule(int index, String internalClassName, String methodName, boolean wantsArgs) {
            this.index = index;
            this.internalClassName = internalClassName;
            this.methodName = methodName;
            this.wantsArgs = wantsArgs;
        }

        boolean matchesMethod(String name) {
            return "*".equals(methodName) || methodName.equals(name);
        }
    }

    private final List<Rule> rules;
    private final AtomicInteger plantedMethods = new AtomicInteger();

    private MethodTriggerTransformer(List<Rule> rules) {
        this.rules = rules;
    }

    /**
     * Reads configured method triggers from the native agent and builds a transformer.
     *
     * <p>Returns {@code null} when no valid method triggers are configured so the caller can skip
     * registering the transformer altogether and avoid per-classload checks.
     */
    public static MethodTriggerTransformer create() {
        int count = MethodTriggerNative.count();
        if (count <= 0) {
            return null;
        }
        List<Rule> rules = new ArrayList<>();
        for (int i = 0; i < count; i++) {
            String spec = MethodTriggerNative.methodOf(i);
            int dot = spec.lastIndexOf('.');
            if (dot <= 0 || dot == spec.length() - 1) {
                AgentLog.error("Method trigger 'method=' must be formatted as '<fully.qualified.ClassName>.<methodName>', "
                        + "got '" + spec + "'; this trigger will be ignored");
                continue;
            }
            rules.add(new Rule(i, spec.substring(0, dot).replace('.', '/'),
                    spec.substring(dot + 1), MethodTriggerNative.wantsArgs(i)));
        }
        return rules.isEmpty() ? null : new MethodTriggerTransformer(rules);
    }

    /** Returns the total number of methods instrumented so far. */
    public int plantedMethods() {
        return plantedMethods.get();
    }

    /** Returns the number of active method trigger rules. */
    public int ruleCount() {
        return rules.size();
    }

    /** Returns watched class names in binary dot notation so attach mode retransforms only targeted classes. */
    public java.util.Set<String> targetClassNames() {
        java.util.Set<String> names = new java.util.LinkedHashSet<>();
        for (int i = 0; i < rules.size(); i++) {
            names.add(rules.get(i).internalClassName.replace('/', '.'));
        }
        return names;
    }

    @Override
    public byte[] transform(ClassLoader loader, String className, Class<?> classBeingRedefined,
                            ProtectionDomain protectionDomain, byte[] classfileBuffer) {
        if (className == null) {
            return null;
        }
        List<Rule> matched = null;
        for (int i = 0; i < rules.size(); i++) {
            if (rules.get(i).internalClassName.equals(className)) {
                if (matched == null) {
                    matched = new ArrayList<>(2);
                }
                matched.add(rules.get(i));
            }
        }
        if (matched == null) {
            return null;
        }
        // Classes whose class loader cannot resolve agent runtime classes must not be instrumented
        // (see ProbeGuard). Method triggers intentionally do not use the bootstrap trampoline reserved
        // for a fixed set of JDK probe points, since trigger targets are arbitrary user-supplied names.
        if (ProbeGuard.isForbidden(loader, className)) {
            AgentLog.error("Method trigger target " + className.replace('/', '.')
                    + " cannot resolve agent classes (" + ProbeGuard.loaderReason(loader)
                    + ") and would fail with NoClassDefFoundError at runtime; this trigger will not take effect");
            return null;
        }

        try {
            ClassReader reader = new ClassReader(classfileBuffer);
            ClassWriter writer = new SafeClassWriter(reader, loader, ClassWriter.COMPUTE_FRAMES);
            TriggerClassVisitor visitor = new TriggerClassVisitor(writer, className, matched);
            reader.accept(visitor, ClassReader.EXPAND_FRAMES);
            if (visitor.planted == 0) {
                AgentLog.warn("Method trigger target class " + className.replace('/', '.')
                        + " was loaded, but no methods matched; check the method name in 'method='");
                return null;
            }
            plantedMethods.addAndGet(visitor.planted);
            return writer.toByteArray();
        } catch (Throwable t) {
            AgentLog.error("Failed to instrument method trigger on " + className.replace('/', '.')
                    + "; this trigger will not take effect: " + t);
            return null;
        }
    }

    private static final class TriggerClassVisitor extends ClassVisitor {
        private final String className;
        private final List<Rule> rules;
        int planted;

        TriggerClassVisitor(ClassVisitor delegate, String className, List<Rule> rules) {
            super(ASM_API, delegate);
            this.className = className;
            this.rules = rules;
        }

        @Override
        public MethodVisitor visitMethod(int access, String name, String descriptor,
                                         String signature, String[] exceptions) {
            MethodVisitor delegate = super.visitMethod(access, name, descriptor, signature,
                    exceptions);
            if (delegate == null
                    || (access & (Opcodes.ACC_ABSTRACT | Opcodes.ACC_NATIVE)) != 0) {
                return delegate;
            }
            Rule hit = null;
            for (int i = 0; i < rules.size(); i++) {
                if (rules.get(i).matchesMethod(name)) {
                    hit = rules.get(i);
                    break;
                }
            }
            if (hit == null) {
                return delegate;
            }
            planted++;
            String label = className.replace('/', '.') + "." + name;
            AgentLog.info("Method trigger attached to " + label);
            return new TriggerMethodAdapter(delegate, access, name, descriptor, hit, label);
        }
    }

    private static final class TriggerMethodAdapter extends AdviceAdapter {
        private final Rule rule;
        private final String label;

        TriggerMethodAdapter(MethodVisitor delegate, int access, String name, String descriptor,
                             Rule rule, String label) {
            super(ASM_API, delegate, access, name, descriptor);
            this.rule = rule;
            this.label = label;
        }

        @Override
        protected void onMethodEnter() {
            push(rule.index);
            push(label);
            if (rule.wantsArgs) {
                // Box and pack arguments into an Object[]. Only emit this allocation when the trigger
                // actually prints arguments; snapshot and heap-dump triggers do not use them.
                loadArgArray();
            } else {
                // Push null for the argument array when argument capture is not requested.
                visitInsn(Opcodes.ACONST_NULL);
            }
            invokeStatic(Type.getObjectType(MethodTriggerRuntime.INTERNAL_NAME),
                    org.objectweb.asm.commons.Method.getMethod(
                            "void onCall (int, String, Object[])"));
        }
    }
}
