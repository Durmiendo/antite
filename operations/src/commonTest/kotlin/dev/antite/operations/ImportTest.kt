package dev.antite.operations

import kotlin.coroutines.cancellation.CancellationException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertSame
import kotlin.test.assertTrue

class ImportTest {
    private class Storage : ImportStorage {
        var length: Long? = 10
        var synced = false
        var published = false
        var original = true
        var discarded = false
        var cleanupFailure = false

        override fun generation() = 1L
        override fun size() = length
        override fun copy(generation: Long, stages: Stages) = stages.step("chunk") { 10L }
        override fun sync() { synced = true }
        override fun verifiedSize() = 10L
        override fun publish(generation: Long, size: Long) {
            check(synced && !discarded)
            published = true
        }
        override fun deleteOriginal(generation: Long): Boolean {
            check(published && !discarded)
            original = false
            return true
        }
        override fun discard(generation: Long) {
            check(!published)
            discarded = true
            if (cleanupFailure) error("cleanup")
        }
    }

    @Test
    fun observerCannotCancelOrChangeTheCommit() {
        val events = mutableListOf<Event>()
        val stages = Stages(observer = {
            events.add(it)
            if (it.status == Status.Finished) throw CancellationException("screen closed")
        })
        val storage = Storage()
        assertTrue(importFile(storage, move = true, stages = stages).moved)
        assertEquals(Status.Finished, events.last().status)
        assertEquals(listOf("Import"), events.last().path)
        stages.step("bytes") { stages.progress(12, 10) }
        val progress = events.single { it.status == Status.Progress }
        assertEquals(12L, progress.done)
        assertEquals(null, progress.total)
    }

    @Test
    fun interruptEveryBoundary() {
        val trace = mutableListOf<Pair<List<String>, Boundary>>()
        val stages = Stages { path, edge -> trace.add(path to edge) }
        assertTrue(importFile(Storage(), move = true, stages = stages).moved)
        assertTrue(trace.any { it.first == listOf("Import", "Execute", "copy", "chunk") })
        for (i in trace.indices) {
            for (cause in listOf(IllegalStateException("failure"), CancellationException("cancel"))) {
                val storage = Storage()
                var n = 0
                val cut = Stages { _, _ -> if (n++ == i) throw cause }
                val thrown = assertFailsWith<Exception> { importFile(storage, move = true, stages = cut) }
                assertSame(cause, thrown)
                assertEquals(trace[i].first, cut.failure)
                assertTrue(storage.original || storage.published && !storage.discarded)
                if (storage.published) assertFalse(storage.discarded)
            }
        }
    }

    @Test
    fun cleanupPreservesOriginalError() {
        val storage = Storage().apply { cleanupFailure = true }
        val stages = Stages { path, _ -> if (path.last() == "chunk") error("read") }
        val e = assertFailsWith<IllegalStateException> { importFile(storage, stages = stages) }
        assertEquals("read", e.message)
        assertEquals("cleanup", e.suppressedExceptions.single().message)
        assertTrue(storage.original)
    }

    @Test
    fun unknownOrChangedSizeKeepsSource() {
        for (length in listOf(null, 9L, 11L)) {
            val storage = Storage()
            val stages = Stages { path, _ -> if (path.last() == "recheck") storage.length = length }
            assertFalse(importFile(storage, move = true, stages = stages).moved)
            assertTrue(storage.original && storage.published)
        }
        val storage = Storage().apply { length = null }
        assertFalse(importFile(storage, move = true).moved)
        assertTrue(storage.original)
        assertFalse(importFile(Storage()).moved)
    }

    @Test
    fun sizeMismatchCannotPublish() {
        val storage = Storage().apply { length = 11 }
        assertFailsWith<IncompleteCopy> { importFile(storage, recordedSize = 10) }
        assertFalse(storage.discarded)
        assertFailsWith<IncompleteCopy> { importFile(storage, move = true) }
        assertTrue(storage.discarded && storage.original && !storage.published)
    }
}
