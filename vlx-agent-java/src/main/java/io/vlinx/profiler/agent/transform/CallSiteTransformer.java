package io.vlinx.profiler.agent.transform;

import io.vlinx.profiler.agent.AgentLog;
import io.vlinx.profiler.agent.probe.ProbeGuard;

import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassVisitor;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;

import java.lang.instrument.ClassFileTransformer;
import java.security.ProtectionDomain;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Rewrites a specific argument at <b>call sites</b> in application bytecode, turning
 * {@code f(a, b)} into {@code f(g(a), b)}.
 *
 * <h2>Why rewrite the caller instead of the callee</h2>
 *
 * <p>Two features rely on call-site rewriting to avoid hard boundaries on the callee side.
 * Cross-thread propagation needs to intercept {@code ThreadPoolExecutor.execute}, whereas
 * {@code java/util/concurrent/} is excluded by {@code BootstrapWhitelist.NEVER} because agent
 * rate limiting itself uses {@code AtomicLong}. Request tracing needs to attach headers to
 * OkHttp {@code Request} and JDK {@code HttpRequest}, both of which are immutable once created.
 *
 * <p>Rewriting the invocation inside the caller's application class avoids both issues: the
 * caller class is outside bootstrap forbidden zones and still holds the argument before dispatch.
 *
 * <h2>Subclass contract</h2>
 *
 * <p>Subclasses provide three hooks: a fast raw-byte filter ({@link #mayContainSite}), call-site
 * matching ({@link #matchSite} + {@link #argIndexOf}), and operand-stack argument rewriting
 * ({@link #rewriteArgument}). Pre-scanning, local-slot allocation, and {@link ClassWriter} setup
 * are shared here.
 *
 * <h2>Frame and local-variable constraints</h2>
 *
 * <p><b>Never enable {@code COMPUTE_FRAMES}.</b> Frame computation resolves common supertypes via
 * {@code Class.forName}; running {@code Class.forName} inside {@code transform} while the JVM is
 * defining classes across broad application code risks duplicate-definition {@code LinkageError}s.
 *
 * <p><b>Never use {@code LocalVariablesSorter}.</b> Renumbering existing local variables invalidates
 * existing stack map frames unless paired with {@code COMPUTE_FRAMES}, causing
 * {@code VerifyError: Stack map does not match the one at exception handler} under
 * {@code COMPUTE_MAXS}.
 *
 * <p>Instead, temporary slots are appended strictly at or after each method's original
 * {@code maxLocals} (recorded during a lightweight pre-scan). Existing local indices and existing
 * stack map frames remain untouched; stack map frames are permitted to omit trailing uninitialized
 * local slots up to {@code max_locals}.
 */
public abstract class CallSiteTransformer implements ClassFileTransformer {

    private static final int ASM_API = Opcodes.ASM9;

    /** Number of classes rewritten. */
    private final AtomicInteger classes = new AtomicInteger();
    /** Number of call sites rewritten. */
    private final AtomicInteger sites = new AtomicInteger();

    public int transformedClasses() {
        return classes.get();
    }

    public int rewrittenSites() {
        return sites.get();
    }

    /**
     * Fast raw-byte pre-filter checking whether {@code classfile} could contain a target call site.
     *
     * <p>Skips full ASM parsing for the vast majority of classes whose constant pool does not even
     * mention the target types or method names. False positives are filtered out by {@link Scanner}.
     */
    protected abstract boolean mayContainSite(byte[] classfile);

    /**
     * Tests whether an invocation instruction should be rewritten.
     *
     * <p>{@code inClass} is the internal name of the <b>caller class being transformed</b>, while
     * {@code owner} is the internal name of the <b>callee's declaring type</b>. Distinguishing
     * {@code inClass} lets subclasses restrict certain rewrites by caller package (for example,
     * inside Kotlin coroutines internals where rewriting internal scheduler threads would pin
     * the first request's trace context onto shared timer threads).
     *
     * @return an opaque site descriptor passed back to {@link #argIndexOf} and
     *         {@link #rewriteArgument}, or {@code null} if the call should not be rewritten
     */
    protected abstract Object matchSite(String inClass, String owner, String name,
                                        String descriptor);

    /** Returns the 0-based argument index to rewrite for a matched {@code site}. */
    protected abstract int argIndexOf(Object site);

    /**
     * Emits bytecode transforming the target argument currently on top of the operand stack,
     * leaving a value assignable to {@code argType} on top of the stack.
     *
     * @param argType static parameter type declared in the callee method descriptor
     */
    protected abstract void rewriteArgument(MethodVisitor mv, Object site, Type argType);

    /** Human-readable transformer name used in diagnostic debug logs. */
    protected abstract String label();

    @Override
    public byte[] transform(ClassLoader loader, String className, Class<?> classBeingRedefined,
                            ProtectionDomain protectionDomain, byte[] classfileBuffer) {
        if (className == null || classfileBuffer == null) {
            return null;
        }
        try {
            if (skip(loader, className)) {
                return null;
            }
            if (!mayContainSite(classfileBuffer)) {
                return null;
            }
            ClassReader reader = new ClassReader(classfileBuffer);
            Scanner scanner = new Scanner(this, className);
            reader.accept(scanner, ClassReader.SKIP_DEBUG | ClassReader.SKIP_FRAMES);
            if (!scanner.found) {
                // Pre-filter false positive; leave bytecode untouched.
                return null;
            }
            ClassWriter writer = new SafeClassWriter(reader, loader,
                    ClassWriter.COMPUTE_MAXS, className);
            Rewriter rewriter = new Rewriter(writer, this, className, scanner.maxLocals);
            reader.accept(rewriter, ClassReader.EXPAND_FRAMES);
            if (rewriter.rewritten == 0) {
                return null;
            }
            classes.incrementAndGet();
            sites.addAndGet(rewriter.rewritten);
            return writer.toByteArray();
        } catch (Throwable t) {
            // Always fall back to the original bytecode so a rewrite failure never crashes the app.
            AgentLog.debug(label() + ": failed to rewrite " + className
                    + ", passing through unchanged: " + t);
            return null;
        }
    }

    /**
     * Returns {@code true} if {@code className} must not be rewritten (either because its class
     * loader cannot resolve agent classes or because it belongs to the profiler agent itself).
     */
    private static boolean skip(ClassLoader loader, String className) {
        return className.startsWith("io/vlinx/profiler/")
                || ProbeGuard.isForbidden(loader, className);
    }

    /**
     * First pass: checks whether the class contains any matching call site and records each
     * method's original {@code maxLocals} so temporary spill slots can be placed safely after them.
     */
    private static final class Scanner extends ClassVisitor {
        private final CallSiteTransformer owner;
        /** Internal name of the class currently being scanned. */
        private final String inClass;
        boolean found;
        /** Maps {@code methodName + descriptor} to original {@code maxLocals}. */
        final Map<String, Integer> maxLocals = new HashMap<>();

        Scanner(CallSiteTransformer owner, String inClass) {
            super(ASM_API);
            this.owner = owner;
            this.inClass = inClass;
        }

        @Override
        public MethodVisitor visitMethod(int access, String name, String descriptor,
                                         String signature, String[] exceptions) {
            String key = name + descriptor;
            return new MethodVisitor(ASM_API) {
                @Override
                public void visitMethodInsn(int opcode, String insnOwner, String mname,
                                            String mdesc, boolean isInterface) {
                    if (owner.matchSite(inClass, insnOwner, mname, mdesc) != null) {
                        found = true;
                    }
                }

                @Override
                public void visitMaxs(int maxStack, int methodMaxLocals) {
                    maxLocals.put(key, methodMaxLocals);
                }
            };
        }
    }

    private static final class Rewriter extends ClassVisitor {
        int rewritten;
        private final CallSiteTransformer owner;
        /** Internal name of the class currently being rewritten. */
        final String inClass;
        private final Map<String, Integer> maxLocals;

        Rewriter(ClassVisitor next, CallSiteTransformer owner, String inClass,
                 Map<String, Integer> maxLocals) {
            super(ASM_API, next);
            this.owner = owner;
            this.inClass = inClass;
            this.maxLocals = maxLocals;
        }

        @Override
        public MethodVisitor visitMethod(int access, String name, String descriptor,
                                         String signature, String[] exceptions) {
            MethodVisitor next = super.visitMethod(access, name, descriptor, signature,
                    exceptions);
            if (next == null) {
                return null;
            }
            int base = maxLocals.getOrDefault(name + descriptor, 0);
            return new CallSiteVisitor(next, this, base);
        }
    }

    /** Rewrites matched call instructions by spilling trailing arguments and transforming the target argument. */
    private static final class CallSiteVisitor extends MethodVisitor {
        private final Rewriter rewriter;
        /** First safe local slot index (= original {@code maxLocals}), preserving all original local indices. */
        private final int base;
        /** Peak number of temporary local slots required across all rewritten sites in this method. */
        private int extraSlots;

        CallSiteVisitor(MethodVisitor next, Rewriter rewriter, int base) {
            super(ASM_API, next);
            this.rewriter = rewriter;
            this.base = base;
        }

        @Override
        public void visitMethodInsn(int opcode, String insnOwner, String name,
                                    String descriptor, boolean isInterface) {
            Object site = rewriter.owner.matchSite(rewriter.inClass, insnOwner, name,
                    descriptor);
            if (site == null) {
                super.visitMethodInsn(opcode, insnOwner, name, descriptor, isInterface);
                return;
            }
            Type[] args = Type.getArgumentTypes(descriptor);
            int argIndex = rewriter.owner.argIndexOf(site);
            if (argIndex < 0 || argIndex >= args.length) {
                super.visitMethodInsn(opcode, insnOwner, name, descriptor, isInterface);
                return;
            }
            int trailing = args.length - argIndex - 1;
            int[] slots = new int[trailing];
            // Pop arguments above argIndex into temporary local slots starting at `base`.
            // Slots are dead immediately after the call instruction and can be reused across sites.
            int cursor = base;
            for (int i = 0; i < trailing; i++) {
                Type type = args[args.length - 1 - i];
                slots[i] = cursor;
                cursor += type.getSize();
                super.visitVarInsn(type.getOpcode(Opcodes.ISTORE), slots[i]);
            }
            extraSlots = Math.max(extraSlots, cursor - base);
            // The target argument is now on top of the operand stack.
            rewriter.owner.rewriteArgument(this.mv, site, args[argIndex]);
            // Push trailing arguments back in their original order.
            for (int i = trailing - 1; i >= 0; i--) {
                Type type = args[args.length - 1 - i];
                super.visitVarInsn(type.getOpcode(Opcodes.ILOAD), slots[i]);
            }
            super.visitMethodInsn(opcode, insnOwner, name, descriptor, isInterface);
            rewriter.rewritten++;
        }

        @Override
        public void visitMaxs(int maxStack, int methodMaxLocals) {
            // Report updated maxLocals (COMPUTE_MAXS also recomputes it, so passing an upper bound is safe).
            super.visitMaxs(maxStack, Math.max(methodMaxLocals, base + extraSlots));
        }
    }
}
