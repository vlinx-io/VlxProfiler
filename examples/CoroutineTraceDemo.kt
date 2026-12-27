import io.vlinx.profiler.agent.trace.TraceContext
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

/**
 * Kotlin coroutine workload target: each "request" suspends once and switches threads twice.
 *
 * ## Two questions this demo answers
 *
 * First, like other cross-thread targets: probe splitting context ("which endpoint is currently
 * being handled") is thread-local, so it is lost whenever a coroutine switches threads. This demo
 * measures three counts: **linked, missed, and misattributed**. The third count is critical:
 * missed calls show up in the UI as unattributed, which is obviously wrong, whereas misattributed
 * calls silently charge one request's latency to another request. Every task description therefore
 * embeds the request it **originally** belonged to.
 *
 * Second, specific to coroutines: **suspension time must be recorded separately**. A suspended
 * coroutine waiting on I/O consumes wall-clock time without consuming CPU. Recording only total
 * elapsed time makes a 200 ms wait look like active computation, even though the optimization
 * strategy is completely different.
 *
 * ## Request structure
 *
 * Requests run sequentially, with four work sites testing distinct behaviors:
 *
 * - **Site 0**: `withContext(sharedPool)` with no suspension. This hop should link cleanly.
 * - **Site 1**: Switch to the handler thread, open a span, and run work. This hop should also link.
 * - **Site 2**: Suspend via `delay` for [SUSPEND_MILLIS] ms, then run work. Verifies that context
 *   comes from the continuation rather than the resuming timer thread's ThreadLocal.
 * - **Site 3**: Dispatch work to the shared pool again after returning to the request thread.
 *   Verifies that the request thread's own context survives a suspension.
 *
 * The suspension at site 2 must appear in the span's wait-time field.
 *
 * ## Why the demo opens spans directly
 *
 * Only built-in HTTP server and HTTP client probes open spans automatically; custom probes do not
 * yet open spans. Pulling in Tomcat solely for this check is unnecessary, so this demo calls the
 * agent's [TraceContext] directly to open and close spans. **Opening the span is not the subject
 * under test**; the test verifies whether suspension duration is recorded into the span's wait time.
 *
 * Spans open on the single-threaded handler dispatcher and requests run sequentially, so open and
 * close always occur on the same thread without interleaving the span stack.
 *
 * This demo preserves the original sequential request shape for direct comparison against the
 * legacy 18/24 baseline. Concurrent requests, nested coroutines, cross-dispatcher span closing,
 * cancellation, timeouts, and exceptions are verified by CoroutineLifecycleDemo.
 */

/** Total number of requests. Read via reflection by verifiers to avoid duplication. */
const val REQUESTS = 6

/** Number of work sites per request. */
const val SHAPES = 4

/** Total number of work executions. */
const val TOTAL_TASKS = REQUESTS * SHAPES

/** Suspension duration per request in milliseconds; checked against span wait time. */
const val SUSPEND_MILLIS = 60

/**
 * Work site executed after suspension. Read via reflection by verifiers.
 *
 * Verifiers check this site's linked count separately to ensure resumes from a timer thread with
 * no request context are still attributed accurately.
 */
const val SUSPENDED_SHAPE = 2

/** Busy work duration per site in milliseconds; kept well below SUSPEND_MILLIS to separate work from wait. */
const val WORK_MILLIS = 2

fun main() {
    CoroutineSteps.setBusyMillis(WORK_MILLIS)
    // Single-threaded handler dispatcher ensures span open/close stay paired on the same thread.
    val handlerExec = Executors.newSingleThreadExecutor { r ->
        Thread(r, "vlx-coroutine-handler").apply { isDaemon = true }
    }
    val handler = handlerExec.asCoroutineDispatcher()
    val requests = CoroutineRequests(handler, Dispatchers.Default)
    for (i in 0 until REQUESTS) {
        requests.handle("req-$i")
    }
    handler.close()
    handlerExec.shutdown()
    // Pause briefly so the final events flush through JNI.
    Thread.sleep(300)
    println("Coroutine demo completed: $REQUESTS requests x $SHAPES work sites = $TOTAL_TASKS tasks, "
            + "executed ${CoroutineSteps.executed()}, suspend $SUSPEND_MILLIS ms per request")
}

/**
 * Represents a single "request". A splitting probe is attached to this class so events recorded
 * during its execution are attributed to it.
 */
class CoroutineRequests(
    private val handler: CoroutineDispatcher,
    private val pool: CoroutineDispatcher
) {

    /**
     * Handles a single request.
     *
     * @param tag request identifier (e.g. `req-3`), which also serves as the split context name
     */
    fun handle(tag: String) = runBlocking {
        // Site 0: dispatch to the shared pool with no suspension.
        withContext(pool) {
            CoroutineSteps.INSTANCE.work(step(0, tag))
        }

        // Sites 1 and 2: run work with a suspension on the handler thread inside an open span.
        withContext(handler) {
            // Pass 0 (first string-pool entry) as the span name; verifiers match one span per
            // request rather than relying on private native string-pool insertion.
            val pushed = TraceContext.enterServer(null, 0)
            try {
                CoroutineSteps.INSTANCE.work(step(1, tag))
                // Suspend; verifiers expect this duration in the span's wait-time field.
                delay(SUSPEND_MILLIS.toLong())
                CoroutineSteps.INSTANCE.work(step(2, tag))
            } finally {
                if (pushed) {
                    TraceContext.exit()
                }
            }
        }

        // Site 3: dispatch to the shared pool again to verify the request thread kept its context
        // across the preceding suspension.
        withContext(pool) {
            CoroutineSteps.INSTANCE.work(step(3, tag))
        }
    }

    /** Task description encoding its **original** request so verifiers can detect misattribution. */
    private fun step(shape: Int, tag: String) = "s$shape@$tag"
}

/**
 * Leaf work target. A payload-recording probe is attached here, recording one event per call.
 *
 * The event description carries the task's own tag (`s2@req-3`), while its attributed split context
 * comes from the executing thread's active context. Comparing the two immediately shows whether the
 * task was linked accurately or misattributed.
 */
class CoroutineSteps {

    fun work(stepTag: String) {
        EXECUTED.incrementAndGet()
        val until = System.nanoTime() + busyMillis * 1_000_000L
        var sink = 0L
        val scratch = ArrayList<Int>()
        while (System.nanoTime() < until) {
            for (i in 0 until 1000) {
                sink += i * 31L
            }
            scratch.add((sink and 0xFF).toInt())
            if (scratch.size > 64) {
                scratch.clear()
            }
        }
        if (sink == Long.MIN_VALUE) {
            println(stepTag)   // Unreachable; prevents dead-code elimination.
        }
    }

    companion object {
        val INSTANCE = CoroutineSteps()

        @Volatile
        private var busyMillis = 2
        private val EXECUTED = AtomicInteger()

        fun setBusyMillis(millis: Int) {
            busyMillis = millis
        }

        fun executed() = EXECUTED.get()
    }
}
