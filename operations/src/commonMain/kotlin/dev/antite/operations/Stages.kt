package dev.antite.operations

import kotlin.coroutines.cancellation.CancellationException
import kotlin.time.Duration
import kotlin.time.TimeSource

enum class Phase { Prepare, Execute, Commit, Finalize }
enum class Boundary { Before, After }
enum class Status { Started, Progress, Finished, Failed, Cancelled }

data class Event(
    val path: List<String>,
    val status: Status,
    val elapsed: Duration,
    val done: Long? = null,
    val total: Long? = null,
)

fun interface Probe {
    fun visit(path: List<String>, boundary: Boundary)
}

class Stages(private val observer: ((Event) -> Unit)? = null, private val probe: Probe? = null) {
    private val path = mutableListOf<String>()
    private val starts = mutableListOf<TimeSource.Monotonic.ValueTimeMark>()
    var failure: List<String>? = null
        private set

    private fun emit(status: Status, done: Long? = null, total: Long? = null) {
        if (observer == null) return
        try {
            observer(Event(path.toList(), status, starts.last().elapsedNow(), done, total))
        } catch (_: Exception) {
            // A detached observer cannot change the outcome of a disk operation.
        }
    }

    fun progress(done: Long, total: Long? = null) {
        if (observer != null && path.isNotEmpty() && done >= 0) {
            emit(Status.Progress, done, total?.takeIf { it > 0 && it >= done })
        }
    }

    fun <T> step(name: String, work: () -> T): T {
        if (path.isEmpty()) failure = null
        path.add(name)
        if (observer != null) starts.add(TimeSource.Monotonic.markNow())
        try {
            emit(Status.Started)
            probe?.visit(path.toList(), Boundary.Before)
            val result = work()
            probe?.visit(path.toList(), Boundary.After)
            emit(Status.Finished)
            return result
        } catch (e: Exception) {
            if (failure == null) failure = path.toList()
            emit(if (e is CancellationException) Status.Cancelled else Status.Failed)
            throw e
        } finally {
            if (observer != null) starts.removeAt(starts.lastIndex)
            path.removeAt(path.lastIndex)
        }
    }
}
