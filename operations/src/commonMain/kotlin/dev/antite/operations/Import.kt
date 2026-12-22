package dev.antite.operations

interface ImportStorage {
    fun generation(): Long
    fun size(): Long?
    fun copy(generation: Long, stages: Stages): Long
    fun sync()
    fun verifiedSize(): Long
    fun publish(generation: Long, size: Long)
    fun deleteOriginal(generation: Long): Boolean
    fun discard(generation: Long)
}

class IncompleteCopy : Exception("incomplete or changed source")
data class ImportResult(val size: Long, val moved: Boolean)

fun importFile(
    storage: ImportStorage,
    recordedSize: Long? = null,
    move: Boolean = false,
    stages: Stages = Stages(),
): ImportResult {
    val operation = Import(storage, recordedSize, move, stages)
    try {
        return operation.runImport(stages)
    } catch (e: Exception) {
        try {
            operation.abort()
        } catch (cleanup: Exception) {
            e.addSuppressed(cleanup)
        }
        throw e
    }
}

private data class Prepared(val generation: Long, val expected: Long?)
private data class Copied(val input: Prepared, val count: Long)
private data class Synced(val copy: Copied)
private data class Verified(val copy: Copied)
private data class Published(val verified: Verified)

private class Import(
    private val storage: ImportStorage,
    private val recorded: Long?,
    private val move: Boolean,
    private val stages: Stages,
) : ImportActions<Prepared, Copied, Synced, Verified, Published, ImportResult> {
    private var pending: Long? = null

    override fun inspect(): Prepared {
        val generation = storage.generation()
        val known = recorded?.takeIf { it >= 0 }
        val reported = storage.size()?.takeIf { it >= 0 }
        if (known != null && reported != null && reported != known) throw IncompleteCopy()
        return Prepared(generation, reported ?: known)
    }

    override fun copy(input: Prepared): Copied {
        pending = input.generation
        return Copied(input, storage.copy(input.generation, stages))
    }

    override fun sync(input: Copied): Synced {
        storage.sync()
        return Synced(input)
    }

    override fun verify(input: Synced): Verified {
        val (prepared, count) = input.copy
        if (count <= 0 || prepared.expected != null && count != prepared.expected || storage.verifiedSize() != count) {
            throw IncompleteCopy()
        }
        return Verified(input.copy)
    }

    override fun publish(input: Verified): Published {
        // A failed sync can leave the new index visible. Never erase its file on that path.
        pending = null
        storage.publish(input.copy.input.generation, input.copy.count)
        return Published(input)
    }

    override fun finish(input: Published): ImportResult {
        val copy = input.verified.copy
        val expected = copy.input.expected
        val moved = move && expected != null && stages.step("recheck") { storage.size() } == expected &&
            stages.step("delete") { storage.deleteOriginal(copy.input.generation) }
        return ImportResult(copy.count, moved)
    }

    fun abort() {
        pending?.let { storage.discard(it) }
    }
}
