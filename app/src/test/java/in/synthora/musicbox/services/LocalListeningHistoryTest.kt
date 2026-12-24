package `in`.synthora.musicbox.services

import `in`.synthora.musicbox.network.BackendHttpException
import `in`.synthora.musicbox.network.text
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Test

class LocalListeningHistoryTest {
    @Test fun pendingAndProviderRepeatsRemainDistinct() {
        val rows = (1..4).map { index ->
            buildJsonObject { put("video_id", "same"); put("event", index) }
        }
        val result = listeningHistoryRows(rows.take(2), rows.drop(2))
        assertEquals(4, result.size)
        assertEquals(rows.map { it["event"] }, result.map { (it as kotlinx.serialization.json.JsonObject)["event"] })
        assertEquals(listOf("true", "true", null, null),
            result.map { (it as kotlinx.serialization.json.JsonObject)["pending"]?.toString() })
    }

    @Test fun failedListenRemainsPendingAndLaterSongIsUploaded() = runBlocking {
        val rows = listOf("failed", "played").map { event -> buildJsonObject { put("event", event) } }
        val acknowledged = mutableListOf<String>()
        uploadPendingListens(rows, deliver = { row ->
            if (row.text("event") == "failed") throw BackendHttpException(502, "Song unavailable")
            true
        }, acknowledge = { acknowledged += it.text("event") })
        assertEquals(listOf("played"), acknowledged)
    }

    @Test fun missingTrackingDoesNotBlockOtherSongsButAnAccountChangeStopsUploads() = runBlocking {
        val rows = listOf("pending", "played", "changed", "wrong-account")
            .map { event -> buildJsonObject { put("event", event) } }
        val attempts = mutableListOf<String>()
        val acknowledged = mutableListOf<String>()
        uploadPendingListens(rows, deliver = { row ->
            val event = row.text("event")
            attempts += event
            val code = when (event) {
                "pending" -> "history_sync_pending"
                "changed" -> "history_account_changed"
                else -> null
            }
            if (code != null) {
                throw BackendHttpException(409, code, payload = buildJsonObject {
                    put("error", buildJsonObject { put("code", code) })
                })
            }
            true
        }, acknowledge = { acknowledged += it.text("event") })
        assertEquals(listOf("pending", "played", "changed"), attempts)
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
