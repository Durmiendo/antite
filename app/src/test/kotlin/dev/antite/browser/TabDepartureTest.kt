package dev.antite.browser

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TabDepartureTest {
    @Test
    fun changesWhileSavingRequireAnotherSuccessfulWrite() = runBlocking {
        var revision = 0L
        val first = CompletableDeferred<Boolean>()
        val second = CompletableDeferred<Boolean>()
        val result = async(start = CoroutineStart.UNDISPATCHED) {
            saveLatest({ revision }) { if (revision == 0L) first else second }
        }
        assertFalse(result.isCompleted)
        revision++
        first.complete(true)
        yield()
        assertFalse(result.isCompleted)
        second.complete(false)
        assertFalse(result.await())
        assertTrue(saveLatest({ revision }) { CompletableDeferred(true) })
    }
}
