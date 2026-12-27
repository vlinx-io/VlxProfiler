import io.vlinx.profiler.agent.async.CoroutineLifecycle
import io.vlinx.profiler.agent.trace.TraceContext
import kotlinx.coroutines.*

/** Retains cancelled Job references to prove association cleanup does not depend on GC of application handles. */
object CancelledJobs { val retained = ArrayList<Job>() }

fun main() {
    for (alreadyCancelledParent in listOf(false, true)) {
        for (deferred in listOf(false, true)) {
            repeat(4) {
                runBlocking {
                    check(TraceContext.enterServer(null, 0))
                    try {
                        val parent = if (alreadyCancelledParent) Job().apply { cancel() } else coroutineContext[Job]!!
                        val job = if (deferred) async(parent, start = CoroutineStart.LAZY) {
                            error("cancelled lazy async body ran")
                        } else launch(parent, start = CoroutineStart.LAZY) {
                            error("cancelled lazy launch body ran")
                        }
                        job.cancelAndJoin()
                        check(job.isCompleted && job.isCancelled)
                        CancelledJobs.retained.add(job)
                    } finally { TraceContext.exit() }
                }
            }
        }
    }
    check(CancelledJobs.retained.size == 16)
    val associations = CoroutineLifecycle.activeAssociations()
    println("UNSTARTED retainedJobs=16 associations=$associations")
    check(CoroutineLifecycle.activeJobAssociations() == 0)
    check(associations == 0) { "cancelled unstarted jobs retain associations=$associations" }
}
