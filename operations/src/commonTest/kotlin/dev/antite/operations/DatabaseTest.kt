package dev.antite.operations

import kotlin.coroutines.cancellation.CancellationException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse

class DatabaseTest {
    private class Store : DatabaseActions<Unit, Int> {
        var active = false
        var visible = 0

        override fun open() {
            active = true
        }

        override fun perform(database: Unit): Int {
            check(active)
            return 2
        }

        override fun publish(result: Int): Int {
            check(active)
            visible = result
            active = false
            return result
        }

        override fun rollbackIfActive() {
            active = false
        }
    }

    @Test
    fun cancellationAtEveryBoundary() {
        val trace = mutableListOf<Pair<String, Boundary>>()
        val stages = Stages(probe = Probe { path, boundary -> trace.add(path.last() to boundary) })
        assertEquals(2, Store().runDatabase("cleanup", stages))
        val commit = trace.indexOf("publish" to Boundary.After)
        check(commit > 0)
        for (cut in trace.indices) {
            var index = 0
            val store = Store()
            val interrupted = Stages(probe = Probe { _, _ ->
                if (index++ == cut) throw CancellationException()
            })
            assertFailsWith<CancellationException> { store.runDatabase("cleanup", interrupted) }
            assertFalse(store.active)
            assertEquals(if (cut < commit) 0 else 2, store.visible)
        }
    }
}
