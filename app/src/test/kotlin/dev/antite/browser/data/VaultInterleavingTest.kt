package dev.antite.browser.data

import dev.antite.browser.data.MediaVault.Item
import dev.antite.keys.Cipher256
import dev.antite.keys.CrashDevice
import dev.antite.keys.CrashDisk
import dev.antite.keys.Disk
import dev.antite.keys.FaultDisk
import dev.antite.keys.KeyRing
import dev.antite.keys.fastKdf
import dev.antite.keys.readAll
import dev.antite.operations.Boundary
import dev.antite.operations.Stages
import java.io.File
import java.io.IOException
import org.junit.Assert.*
import org.junit.Test

class VaultInterleavingTest {
    private val dir = File("/data/files/vault")
    private val bytes = ByteArray(83) { it.toByte() }

    private inner class Fixture(val disk: CrashDisk = CrashDisk()) {
        val device = CrashDevice(disk)
        var original = true
        fun open(io: Disk = disk): VaultCore {
            val ring = KeyRing(io, File("/data/files/keys"), device, fastKdf()).apply { if (!exists) create() }
            return VaultCore(io, dir, ring, { error("legacy") }, { Cipher256.XCHACHA }, { false },
                { m, e -> throw AssertionError(m, e) }, now = { disk.clock + 3600000 }).apply { open() }
        }

        fun move(c: VaultCore, stages: Stages, name: String = "a", onDelete: () -> Unit = {}) {
            val item = Item(c.newFileId(), name, "application/octet-stream", bytes.size.toLong(), 1, "")
            c.store(item, { bytes.size.toLong() }, {
                onDelete()
                original = false
                true
            }, stages) { bytes.inputStream() }
        }

        fun checkCopies(vararg names: String) {
            val c = open()
            assertEquals(names.sorted(), c.items.map { it.name }.sorted())
            for (item in c.items) assertArrayEquals(bytes, c.reader(item).stream().use { it.readBytes() })
        }
    }

    private fun beforeDelete(action: (VaultCore) -> Unit): Fixture {
        val f = Fixture()
        val core = f.open()
        StageSchedule().run({ f.move(core, it) }, { action(core) }) { ready ->
            val first = ready.indexOfFirst { it.actor == 0 }
            if (first < 0 || ready.size == 1) 0
            else if (ready[first].path.lastOrNull() == "delete" && ready[first].edge == Boundary.Before) 1 - first else first
        }
        return f
    }

    @Test fun lockBetweenCommitAndDeleteRevokesPermission() {
        val f = beforeDelete { it.close(); it.open() }
        assertTrue("stale session deleted original", f.original)
        f.checkCopies("a")
    }

    @Test fun concurrentRemovalCannotLoseBothCopies() {
        val f = beforeDelete { it.remove(it.items.single()) }
        assertTrue("lost original and copy", f.original || f.open().items.isNotEmpty())
    }

    @Test fun removalInsideProviderCannotEraseCopy() {
        val f = Fixture()
        val c = f.open()
        f.move(c, Stages()) {
            assertThrows(IOException::class.java) { c.remove(c.items.single()) }
        }
        c.remove(c.items.single())
        f.checkCopies()
    }

    @Test fun corruptIndexCannotAuthorizeDeletion() {
        val f = Fixture()
        val index = File(dir, "index.box")
        val c = f.open()
        val stages = Stages { path, edge ->
            if (path.last() == "publish" && edge == Boundary.After) {
                val data = f.disk.readAll(index)
                data[data.lastIndex] = data.last().inc()
                f.disk.write(index, data)
            }
        }
        try {
            f.move(c, stages)
        } catch (_: IOException) {
            assertTrue(c.unreadable)
        }
        assertTrue("corrupt index authorized deletion", f.original)
    }

    @Test fun noProgressOnReadFailsImmediately() {
        val disk = CrashDisk()
        val file = File("/data/files/short")
        disk.write(file, bytes)
        var calls = 0
        val io = object : Disk by disk {
            override fun open(f: File, mode: Disk.Open): Disk.Handle {
                val real = disk.open(f, mode)
                return object : Disk.Handle by real {
                    override fun read(pos: Long, b: ByteArray, off: Int, len: Int): Int {
                        check(++calls == 1) { "retried without progress" }
                        return 0
                    }
                }
            }
        }
        assertThrows(IOException::class.java) { io.readAll(file) }
    }

    private fun sweep(failure: FaultDisk.Failure, persistent: Boolean) {
        fun attempt(at: Int): List<FaultDisk.Point> {
            val f = Fixture()
            val io = FaultDisk(f.disk)
            val c = f.open(io)
            f.move(c, Stages(), "old")
            f.original = true
            f.disk.settle()
            io.trace.clear()
            io.failure = failure
            io.persistent = persistent
            io.at = at
            try {
                f.move(c, Stages())
            } catch (e: IOException) {
                if (io.failures == 0) throw e
            } catch (e: OutOfMemoryError) {
                if (failure != FaultDisk.Failure.ALLOCATION || io.failures == 0 || e.message?.startsWith("simulated") != true) throw e
            }
            val where = "$failure persistent=$persistent at $at ${io.trace.getOrNull(at)}"
            if (at >= 0) assertTrue(where, io.failures > 0)
            assertEquals(where, 0, io.handles)
            f.disk.restart(CrashDisk.Cut.POWER)
            val got = f.open()
            assertTrue(where, got.items.any { it.name == "old" })
            assertTrue(where, f.original || got.items.any { it.name == "a" })
            for (item in got.items) assertArrayEquals(where, bytes, got.reader(item).stream().use { it.readBytes() })
            return io.trace
        }
        val trace = attempt(-1)
        for (i in trace.indices) attempt(i)
        println("$failure persistent=$persistent points=${trace.size}")
    }

    @Test fun everyIoFailure() {
        for (kind in FaultDisk.Failure.entries - FaultDisk.Failure.ALLOCATION) {
            sweep(kind, false)
            sweep(kind, true)
        }
    }

    @Test fun everyAllocationFailure() = sweep(FaultDisk.Failure.ALLOCATION, false)

    @Test fun competingImportsRotationAndRemovalReplay() {
        fun run(seed: Int): List<StageSchedule.Stop> {
            val f = Fixture()
            val c = f.open()
            f.move(c, Stages(), "old")
            val old = c.items.single()
            val random = kotlin.random.Random(seed)
            val trace = StageSchedule().run(
                { f.move(c, it, "one") }, { f.move(c, it, "two") },
                { it.step("rotate") { c.saveRotated() } },
                { it.step("remove") { c.remove(old) } },
            ) { random.nextInt(it.size) }
            f.disk.restart(CrashDisk.Cut.POWER)
            f.checkCopies("one", "two")
            return trace
        }
        for (seed in 0 until 12) assertEquals("seed $seed", run(seed), run(seed))
    }

    @Test fun secondCrashDuringImportRecovery() {
        fun attempt(first: CrashDisk.Cut, at: Int, second: CrashDisk.Cut, during: Int): Pair<Int, Int> {
            val f = Fixture()
            val disk = f.disk
            val c = f.open()
            f.move(c, Stages(), "old")
            f.original = true
            disk.settle()
            disk.dieAt = at
            try {
                f.move(c, Stages())
            } catch (_: CrashDisk.Death) {
                assertTrue(disk.dead)
            }
            val writes = disk.steps
            disk.restart(first)
            disk.dieAt = during
            try {
                f.open()
            } catch (_: CrashDisk.Death) {
                assertTrue(disk.dead)
            }
            val recovery = disk.steps
            disk.restart(second)
            val result = f.open()
            val where = "$first at $at, $second at $during"
            assertTrue(where, result.items.any { it.name == "old" })
            assertTrue(where, f.original || result.items.any { it.name == "a" })
            for (item in result.items) assertArrayEquals(where, bytes, result.reader(item).stream().use { it.readBytes() })
            val names = result.items.map { it.name }.toTypedArray()
            f.checkCopies(*names)
            return writes to recovery
        }
        val count = attempt(CrashDisk.Cut.KILL, -1, CrashDisk.Cut.KILL, -1).first
        var tested = 0
        for (first in CrashDisk.Cut.entries) for (at in 0..count) {
            val recovery = attempt(first, at, CrashDisk.Cut.KILL, -1).second
            for (during in 0 until recovery) for (second in CrashDisk.Cut.entries) {
                attempt(first, at, second, during)
                tested++
            }
        }
        assertTrue(tested > 0)
        println("recovery interruptions=$tested")
    }

    @Test fun relockAtEveryStageBoundary() {
        fun run(at: Int): Int {
            val f = Fixture()
            val c = f.open()
            var seen = 0
            var locked = false
            val trace = StageSchedule().run({ stages ->
                try {
                    f.move(c, stages)
                } catch (e: IOException) {
                    if (!locked) throw e
                }
            }, {
                c.close()
                c.open()
                locked = true
            }) { ready ->
                val first = ready.indexOfFirst { it.actor == 0 }
                when {
                    ready.size == 1 -> 0
                    seen++ == at -> 1 - first
                    else -> first
                }
            }
            assertTrue(locked)
            f.disk.restart(CrashDisk.Cut.POWER)
            val got = f.open()
            assertTrue("lost both copies at $at", f.original || got.items.size == 1)
            for (item in got.items) assertArrayEquals(bytes, got.reader(item).stream().use { it.readBytes() })
            return trace.count { it.actor == 0 }
        }
        val count = run(-1)
        for (i in 0 until count) run(i)
        println("lock schedules=$count")
    }

    @Test fun interruptedWriterAndCompetingImport() {
        for (seed in 0 until 12) {
            val f = Fixture()
            val c = f.open()
            val random = kotlin.random.Random(seed)
            var stopped = false
            StageSchedule().run({ stages ->
                val first = Item(c.newFileId(), "interrupted", "application/octet-stream", 1, 1, "")
                assertThrows(IOException::class.java) {
                    c.store(first, stages = stages) { bytes.inputStream() }
                }
                stopped = true
            }, { f.move(c, it, "survivor") }) { random.nextInt(it.size) }
            assertTrue(stopped)
            f.disk.restart(CrashDisk.Cut.POWER)
            f.checkCopies("survivor")
        }
    }
}
