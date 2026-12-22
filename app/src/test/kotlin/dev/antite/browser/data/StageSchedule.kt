package dev.antite.browser.data

import dev.antite.operations.Boundary
import dev.antite.operations.Stages
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

internal class StageSchedule {
    data class Stop(val actor: Int, val path: List<String>, val edge: Boundary)
    private class Signal(val stop: Stop?, val error: Throwable? = null)
    private class Actor {
        val permit = Semaphore(0)
        val signal = ArrayBlockingQueue<Signal>(1)
    }

    fun run(vararg jobs: (Stages) -> Unit, choose: (List<Stop>) -> Int): List<Stop> {
        val actors = jobs.map { Actor() }
        val trace = mutableListOf<Stop>()
        val threads = jobs.mapIndexed { i, job ->
            val actor = actors[i]
            thread(isDaemon = true, name = "stage-$i") {
                fun pause(path: List<String>, edge: Boundary) {
                    actor.signal.put(Signal(Stop(i, path, edge)))
                    actor.permit.acquire()
                }
                try {
                    pause(emptyList(), Boundary.Before)
                    job(Stages(probe = ::pause))
                    actor.signal.put(Signal(null))
                } catch (e: Throwable) {
                    actor.signal.offer(Signal(null, e))
                }
            }
        }
        fun await(i: Int): Stop? {
            val result = actors[i].signal.poll(5, TimeUnit.SECONDS)
                ?: error("No progress by actor $i after ${trace.takeLast(8)}")
            result.error?.let { throw AssertionError("Actor $i failed after ${trace.takeLast(8)}", it) }
            return result.stop
        }
        try {
            val ready = actors.indices.mapNotNull { await(it) }.toMutableList()
            while (ready.isNotEmpty()) {
                check(trace.size < 1000) { "Step budget exceeded: ${trace.takeLast(8)}" }
                val next = ready.removeAt(choose(ready))
                trace.add(next)
                actors[next.actor].permit.release()
                await(next.actor)?.let { ready.add(it) }
            }
            return trace
        } finally {
            threads.forEach { it.interrupt() }
            threads.forEach { it.join(1000) }
        }
    }
}
