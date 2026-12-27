package io.vlinx.profiler.agent.async;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;

/**
 * Verifies that {@link SubmissionSites} matches supported task submission APIs while
 * rejecting unrelated application methods that happen to share method names.
 */
class SubmissionSitesTest {

    @Test
    void matchesExecutorSubmissionMethods() {
        assertNotNull(SubmissionSites.match("java/util/concurrent/ExecutorService", "submit",
                "(Ljava/lang/Runnable;)Ljava/util/concurrent/Future;"));
        assertNotNull(SubmissionSites.match("java/util/concurrent/Executor", "execute",
                "(Ljava/lang/Runnable;)V"));
        assertNotNull(SubmissionSites.match("java/util/concurrent/ExecutorService", "submit",
                "(Ljava/util/concurrent/Callable;)Ljava/util/concurrent/Future;"));
        assertNotNull(SubmissionSites.match("java/util/concurrent/ExecutorService", "submit",
                "(Ljava/lang/Runnable;Ljava/lang/Object;)Ljava/util/concurrent/Future;"));
    }

    @Test
    void matchesPlatformAndVirtualThreadStarts() {
        assertNotNull(SubmissionSites.match("java/lang/Thread", "<init>",
                "(Ljava/lang/Runnable;)V"));
        assertNotNull(SubmissionSites.match("java/lang/Thread$Builder$OfVirtual", "start",
                "(Ljava/lang/Runnable;)Ljava/lang/Thread;"));
    }

    @Test
    void wrapsTrailingExecutorParameterInConcurrentPackage() {
        // Covers CompletableFuture.*Async(fn, executor) overloads via a single rule.
        SubmissionSites.Site site = SubmissionSites.match(
                "java/util/concurrent/CompletableFuture", "thenApplyAsync",
                "(Ljava/util/function/Function;Ljava/util/concurrent/Executor;)"
                        + "Ljava/util/concurrent/CompletableFuture;");
        assertNotNull(site);
        assertEquals(1, site.argIndex);
        assertEquals(SubmissionSites.Wrap.EXECUTOR, site.wrap);
    }

    @Test
    void computesArgumentIndexAndCountFromDescriptor() {
        SubmissionSites.Site site = SubmissionSites.match(
                "java/util/concurrent/ScheduledExecutorService", "schedule",
                "(Ljava/lang/Runnable;JLjava/util/concurrent/TimeUnit;)"
                        + "Ljava/util/concurrent/ScheduledFuture;");
        assertNotNull(site);
        assertEquals(0, site.argIndex);
        // The middle long occupies two stack slots, requiring local-variable spilling rather than SWAP.
        assertEquals(3, SubmissionSites.countArgs(
                "(Ljava/lang/Runnable;JLjava/util/concurrent/TimeUnit;)"
                        + "Ljava/util/concurrent/ScheduledFuture;"));
    }

    @Test
    void matchesGuiEventQueueSubmissionMethods() {
        // Both AWT EventQueue and SwingUtilities must be recognized at application call sites.
        assertNotNull(SubmissionSites.match("java/awt/EventQueue", "invokeLater",
                "(Ljava/lang/Runnable;)V"));
        assertNotNull(SubmissionSites.match("java/awt/EventQueue", "invokeAndWait",
                "(Ljava/lang/Runnable;)V"));
        assertNotNull(SubmissionSites.match("javax/swing/SwingUtilities", "invokeLater",
                "(Ljava/lang/Runnable;)V"));
        assertNotNull(SubmissionSites.match("javax/swing/SwingUtilities", "invokeAndWait",
                "(Ljava/lang/Runnable;)V"));
        assertNotNull(SubmissionSites.match("org/eclipse/swt/widgets/Display", "asyncExec",
                "(Ljava/lang/Runnable;)V"));
        assertNotNull(SubmissionSites.match("org/eclipse/swt/widgets/Display", "syncExec",
                "(Ljava/lang/Runnable;)V"));
    }

    @Test
    void matchesCoroutineDispatcherAndWrapsRunnableArgument() {
        SubmissionSites.Site site = SubmissionSites.match(
                "kotlinx/coroutines/CoroutineDispatcher", "dispatch",
                "(Lkotlin/coroutines/CoroutineContext;Ljava/lang/Runnable;)V");
        assertNotNull(site);
        // Parameter 0 is CoroutineContext; parameter 1 is the Runnable block to wrap.
        assertEquals(1, site.argIndex);
        assertEquals(SubmissionSites.Wrap.COROUTINE, site.wrap);
        assertNotNull(SubmissionSites.match("kotlinx/coroutines/CoroutineDispatcher",
                "dispatchYield", "(Lkotlin/coroutines/CoroutineContext;Ljava/lang/Runnable;)V"));
    }

    @Test
    void ignoresApplicationMethodsWithSameName() {
        assertNull(SubmissionSites.match("com/acme/Jobs", "execute",
                "(Ljava/lang/Runnable;)V"));
        assertNull(SubmissionSites.match("com/acme/Jobs", "submit",
                "(Ljava/lang/Runnable;)Ljava/util/concurrent/Future;"));
    }

    /**
     * Verifies that {@code java.util.Timer} scheduling methods use {@code Wrap.CAPTURE}
     * rather than replacing the {@code TimerTask} object, preserving {@code TimerTask.cancel()}.
     */
    @Test
    void capturesContextWithoutReplacingTimerTask() {
        for (String descriptor : new String[]{
                "(Ljava/util/TimerTask;J)V",
                "(Ljava/util/TimerTask;JJ)V",
                "(Ljava/util/TimerTask;Ljava/util/Date;)V",
                "(Ljava/util/TimerTask;Ljava/util/Date;J)V"}) {
            SubmissionSites.Site site =
                    SubmissionSites.match("java/util/Timer", "schedule", descriptor);
            assertNotNull(site, descriptor + " should be matched");
            assertEquals(SubmissionSites.Wrap.CAPTURE, site.wrap,
                    descriptor + " must capture without replacing so TimerTask.cancel() remains valid");
            assertEquals(0, site.argIndex);
        }
        assertEquals(SubmissionSites.Wrap.CAPTURE, SubmissionSites.match("java/util/Timer",
                "scheduleAtFixedRate", "(Ljava/util/TimerTask;JJ)V").wrap);
    }

    @Test
    void returnsNullForUnlistedSubmissionPatterns() {
        // Producer-consumer handoff via BlockingQueue has no task-submission API signature.
        assertNull(SubmissionSites.match("java/util/concurrent/ArrayBlockingQueue", "put",
                "(Ljava/lang/Object;)V"));
        // Only exact owner java/util/Timer is matched under java/util/.
        assertNull(SubmissionSites.match("java/util/TimerTask", "schedule",
                "(Ljava/util/TimerTask;J)V"));
    }

    @Test
    void ignoresApplicationGuiLikeMethods() {
        assertNull(SubmissionSites.match("com/acme/ui/Bus", "invokeLater",
                "(Ljava/lang/Runnable;)V"));
        assertNull(SubmissionSites.match("com/acme/Jobs", "dispatch",
                "(Lkotlin/coroutines/CoroutineContext;Ljava/lang/Runnable;)V"));
    }

    @Test
    void coarsePreFilterRetainsCandidateClasses() {
        byte[] hasExecute = "java/util/concurrent/Executor execute".getBytes();
        org.junit.jupiter.api.Assertions.assertTrue(
                SubmissionSites.mayContainSubmission(hasExecute));
        byte[] nothing = "com/acme/Plain toString hashCode".getBytes();
        org.junit.jupiter.api.Assertions.assertFalse(
                SubmissionSites.mayContainSubmission(nothing));
        org.junit.jupiter.api.Assertions.assertTrue(
                SubmissionSites.mayContainSubmission("invokeLater".getBytes()));
        org.junit.jupiter.api.Assertions.assertTrue(
                SubmissionSites.mayContainSubmission("invokeAndWait".getBytes()));
        // syncExec substring also covers asyncExec
        org.junit.jupiter.api.Assertions.assertTrue(
                SubmissionSites.mayContainSubmission("asyncExec".getBytes()));
        org.junit.jupiter.api.Assertions.assertTrue(
                SubmissionSites.mayContainSubmission("dispatch".getBytes()));
    }
}
