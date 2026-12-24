package `in`.synthora.musicbox.services

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test

class AccountRepositoryRaceTest {
    private val account = AccountRepository

    @Before fun reset() = account.clear()
    @After fun cleanUp() = account.clear()

    private fun library(vararg ids: String) = buildJsonObject {
        put("liked_songs", JsonArray(ids.map { JsonPrimitive(it) }))
    }

    @Test fun olderRefreshCannotUndoNewLikeOrRepopulateAfterSignOut() = runBlocking {
        val result = CompletableDeferred<JsonObject>()
        val old = launch(start = CoroutineStart.UNDISPATCHED) {
            account.refreshLikedFrom { result.await() }
        }
        account.updateLiked("new", true) {}
        result.complete(library("old"))
        old.join()
        assertEquals(setOf("new"), account.liked.value)
        account.refreshLikedFrom { account.clear(); library("private") }
        assertTrue(account.liked.value.isEmpty())
    }

    @Test fun oldAccountFailureCannotRollBackNewAccount() = runBlocking {
        val gate = CompletableDeferred<Unit>()
        val old = launch(start = CoroutineStart.UNDISPATCHED) {
            account.updateLiked("repeat", true) { gate.await(); throw CancellationException() }
        }
        account.updateLiked("repeat", false) { fail("duplicate in-flight mutation") }
        account.clear()
        account.updateLiked("repeat", true) {}
        gate.complete(Unit)
        old.join()
        assertTrue(account.isLiked("repeat"))
    }

    @Test fun malformedRefreshAndCancelledUnlikePreserveExistingLikes() = runBlocking {
        account.refreshLikedFrom { library("first") }
        account.refreshLikedFrom { buildJsonObject { put("liked_songs", JsonArray(listOf(JsonNull))) } }
        assertTrue(account.isLiked("first"))
        try {
            account.updateLiked("first", false) { throw CancellationException() }
            fail("Cancellation must propagate")
        } catch (_: CancellationException) {
            assertTrue(account.isLiked("first"))
        }
        account.refreshLikedFrom { library() }
        assertTrue(account.liked.value.isEmpty())
    }
}
