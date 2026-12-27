package io.vlinx.profiler.agent.async;

import io.vlinx.profiler.agent.transform.CallSiteTransformer;

import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;

/**
 * Call-site bytecode transformer that wraps submitted tasks so they carry the submitting
 * thread's request and trace context across threads.
 *
 * <h2>Why Caller Call Sites Are Rewritten Instead of Thread Pools</h2>
 *
 * <p>Instrumenting {@code ThreadPoolExecutor.execute} directly is blocked by
 * {@code BootstrapWhitelist.NEVER}, which forbids {@code java/util/concurrent/} because
 * the agent's own rate limiting and re-entrancy guards rely on {@code AtomicLong}.
 * Instrumenting {@code java.util.concurrent} would cause recursive re-entry between
 * instrumentation hooks and rate limiters.
 *
 * <p>Instead, this transformer rewrites submission call sites (such as
 * {@code executor.submit(task)}) inside application classes:
 * <pre>
 *   Before: executor.submit(task)
 *   After:  executor.submit(AsyncContext.wrapRunnable(task))
 * </pre>
 *
 * <p>Because the wrapper preserves the static argument type (e.g., {@code Runnable}),
 * no type cast is needed at the call site. Stack argument shuffling and {@code COMPUTE_MAXS}
 * frame handling are shared via {@link CallSiteTransformer}.
 *
 * <h2>Limitations</h2>
 *
 * <p>Only submission signatures listed in {@link SubmissionSites} are matched; unlisted
 * custom handoff mechanisms (such as raw blocking queues) are not intercepted.
 */
public final class AsyncCallSiteTransformer extends CallSiteTransformer {

    @Override
    protected boolean mayContainSite(byte[] classfile) {
        return SubmissionSites.mayContainSubmission(classfile);
    }

    @Override
    protected Object matchSite(String inClass, String owner, String name, String descriptor) {
        SubmissionSites.Site site = SubmissionSites.match(owner, name, descriptor);
        if (site == null) {
            return null;
        }
        // Inside kotlinx.coroutines internal classes, only rewrite CoroutineDispatcher
        // dispatch sites and ignore all other submission patterns.
        //
        // In particular, kotlinx.coroutines.DefaultExecutor lazily spawns its scheduler
        // thread via new Thread(...) on the first delay() call. Wrapping that Thread
        // constructor would permanently bind the first request's context to the scheduler
        // thread for its entire lifetime and misattribute subsequent delay resumptions.
        if (inClass != null && inClass.startsWith("kotlinx/coroutines/")
                && site.wrap != SubmissionSites.Wrap.COROUTINE) {
            return null;
        }
        return site;
    }

    @Override
    protected int argIndexOf(Object site) {
        return ((SubmissionSites.Site) site).argIndex;
    }

    @Override
    protected void rewriteArgument(MethodVisitor mv, Object site, Type argType) {
        SubmissionSites.Wrap wrap = ((SubmissionSites.Site) site).wrap;
        if (wrap == SubmissionSites.Wrap.CAPTURE) {
            // Capture without replacing: duplicate the task reference for remember() while
            // leaving the original TimerTask on the operand stack so caller cancel() still works.
            mv.visitInsn(Opcodes.DUP);
            mv.visitMethodInsn(Opcodes.INVOKESTATIC, AsyncContext.INTERNAL_NAME,
                    wrap.method, wrap.descriptor, false);
            return;
        }
        mv.visitMethodInsn(Opcodes.INVOKESTATIC, AsyncContext.INTERNAL_NAME,
                wrap.method, wrap.descriptor, false);
    }

    @Override
    protected String label() {
        return "async context propagation";
    }
}
