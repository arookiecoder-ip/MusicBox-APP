package `in`.synthora.musicbox.services

import `in`.synthora.musicbox.network.BackendHttpException
import `in`.synthora.musicbox.network.text
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Test

class LocalListeningHistoryTest {
    @Test fun failedListenRemainsPendingAndLaterSongIsUploaded() = runBlocking {
        val rows = listOf("failed", "played").map { event -> buildJsonObject { put("event", event) } }
        val acknowledged = mutableListOf<String>()
        uploadPendingListens(rows, deliver = { row ->
            if (row.text("event") == "failed") throw BackendHttpException(502, "Song unavailable")
            true
        }, acknowledge = { acknowledged += it.text("event") })
        assertEquals(listOf("played"), acknowledged)
    }

    @Test fun missingYoutubeAuthorizationStopsTheBatch() = runBlocking {
        val rows = List(2) { buildJsonObject {} }
        var attempts = 0
        var acknowledged = 0
        uploadPendingListens(rows, deliver = {
            attempts++
            throw BackendHttpException(403, "YouTube Music authentication required")
        }, acknowledge = { acknowledged++ })
        assertEquals(1, attempts)
        assertEquals(0, acknowledged)
    }
}
