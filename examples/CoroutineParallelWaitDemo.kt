import io.vlinx.profiler.agent.async.CoroutineLifecycle
import io.vlinx.profiler.agent.trace.TraceContext
import kotlinx.coroutines.*
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class ParallelWaitSteps {
    fun work(label: String, parent: Long) {
        check(TraceContext.currentSpanId() == parent) { "wrong parent: $label" }
    }
}

class ParallelWaitRequests(private val dispatcher: CoroutineDispatcher) {
    fun handle(tag: String) = runBlocking {
        withContext(dispatcher) {
            check(TraceContext.enterServer(null, 0))
            val parent = TraceContext.currentSpanId()
            val start = System.nanoTime()
            val steps = ParallelWaitSteps()
            try {
                var outside = System.nanoTime()
                Thread.sleep(40) // Uninstrumented blocking; must not be counted as measured coroutine wait.
                var uncovered = System.nanoTime() - outside
                coroutineScope {
                    val ready = listOf(CompletableDeferred<Unit>(), CompletableDeferred<Unit>())
                    val proceed = CompletableDeferred<Unit>()
                    val children = (0..1).map { child -> launch(dispatcher) {
                        steps.work("start-$child@$tag", parent)
                        ready[child].complete(Unit)
                        proceed.await()
                        delay(80)
                        steps.work("resume-$child@$tag", parent)
                    } }
                    ready.forEach { it.await() }
                    proceed.complete(Unit)
                    children.joinAll()
                }
                outside = System.nanoTime()
                Thread.sleep(40)
                uncovered += System.nanoTime() - outside
                val wall = System.nanoTime() - start
                val waited = TraceContext.currentWaitNanos()
                check(waited >= 70_000_000) { "missing wait: $waited" }
                // Two child coroutines and the parent wait overlap; summing and clamping to wall time would still fail this check.
                check(wall - waited >= uncovered - 5_000_000) {
                    "parallel wait double counted: wall=$wall waited=$waited uncovered=$uncovered"
                }
                println("PARALLEL tag=$tag wall=$wall waited=$waited observedOutside=$uncovered")
            } finally { TraceContext.exit() }
        }
    }
}

fun main() {
    val pool = Executors.newFixedThreadPool(8).asCoroutineDispatcher()
    val drive = Executors.newFixedThreadPool(4)
    try {
        val requests = ParallelWaitRequests(pool)
        (0..3).map { n -> drive.submit { requests.handle("parallel-$n") } }
            .forEach { it.get(20, TimeUnit.SECONDS) }
    } finally { drive.shutdown(); pool.close() }
    repeat(5) { System.gc(); Thread.sleep(20) }
    check(CoroutineLifecycle.activeAssociations() == 0)
    println("OK parallel requests=4 children=8 tasks=16 retained=0")
}
