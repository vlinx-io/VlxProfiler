import io.vlinx.profiler.agent.async.CoroutineLifecycle
import io.vlinx.profiler.agent.probe.ProbeRuntime
import io.vlinx.profiler.agent.trace.TraceContext
import kotlinx.coroutines.*
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

const val LIFECYCLE_REQUESTS = 8
const val LIFECYCLE_STEPS = 17

/** Verifies tags and parent span IDs inline across concurrent state machines; any mismatch fails immediately. */
class LifecycleSteps {
    fun work(tag: String, expected: String, parent: Long) {
        check(TraceContext.currentSpanId() == parent) { "span mismatch: $tag" }
        val split = ProbeRuntime.captureSplit()
        check(split != 0) { "missing split: $tag" }
        executed.incrementAndGet()
        check(tag.substringAfter('@') == expected)
    }
    companion object { val executed = AtomicInteger() }
}

class LifecycleRequests(private val first: CoroutineDispatcher, private val second: CoroutineDispatcher) {
    fun handle(tag: String) = runBlocking {
        withContext(first) {
            check(TraceContext.enterServer(null, 0))
            val span = TraceContext.currentSpanId()
            val steps = LifecycleSteps()
            fun work(name: String) = steps.work("$name@$tag", tag, span)
            try {
                work("start")
                delay(15); work("resume")
                coroutineScope {
                    launch(second) {
                        work("child-start"); delay(20); work("child-resume")
                    }.join()
                }
                withContext(second) {
                    work("switch-start")
                    repeat(3) { delay(10); work("repeat-$it") }
                }
                namedSuspend(steps, tag, span)
                coroutineScope {
                    val started = CompletableDeferred<Unit>()
                    val child = launch(second) {
                        try {
                            work("cancel-start"); started.complete(Unit); delay(10_000)
                            error("cancelled body continued")
                        } finally { work("cancel-finally") }
                    }
                    started.await(); child.cancelAndJoin(); work("cancel-parent")
                }
                try {
                    withTimeout(20) { work("timeout-start"); delay(10_000) }
                    error("timeout did not occur")
                } catch (expected: TimeoutCancellationException) { work("timeout-caught") }
                try {
                    withContext(second) { work("error-start"); delay(10); error("expected") }
                } catch (expected: IllegalStateException) { work("error-caught") }
                work("complete")
            } finally { TraceContext.exit() }
        }
    }
}

suspend fun namedSuspend(steps: LifecycleSteps, tag: String, span: Long) {
    delay(15)
    steps.work("named@$tag", tag, span)
}

fun main() {
    val a = Executors.newFixedThreadPool(2).asCoroutineDispatcher()
    val b = Executors.newFixedThreadPool(2).asCoroutineDispatcher()
    val drive = Executors.newFixedThreadPool(LIFECYCLE_REQUESTS)
    try {
        val requests = LifecycleRequests(a, b)
        val futures = (0 until LIFECYCLE_REQUESTS).map { n -> drive.submit { requests.handle("req-$n") } }
        futures.forEach { it.get(30, java.util.concurrent.TimeUnit.SECONDS) }
        check(LifecycleSteps.executed.get() == LIFECYCLE_REQUESTS * LIFECYCLE_STEPS) {
            "executed=${LifecycleSteps.executed.get()} expected=${LIFECYCLE_REQUESTS * LIFECYCLE_STEPS}"
        }
        // Probe raw dispatchers with no submitter context; worker threads must remain clean after requests finish.
        for (dispatcher in listOf(a, b)) {
            runBlocking { withContext(dispatcher) {
                check(ProbeRuntime.captureSplit() == 0)
                check(TraceContext.depth() == 0)
            } }
        }
    } finally { drive.shutdown(); a.close(); b.close() }
    repeat(5) { System.gc(); Thread.sleep(50) }
    check(CoroutineLifecycle.activeAssociations() == 0) {
        "retained=${CoroutineLifecycle.activeAssociations()}"
    }
    check(CoroutineLifecycle.overflowCount() == 0L)
    println("LIFECYCLE tasks=${LifecycleSteps.executed.get()} waits=${CoroutineLifecycle.waitCount()} completed=${CoroutineLifecycle.completedCount()} retained=0")
}
