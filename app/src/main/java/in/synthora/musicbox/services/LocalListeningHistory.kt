package `in`.synthora.musicbox.services

import android.content.Context
import `in`.synthora.musicbox.models.Track
import `in`.synthora.musicbox.network.*
import `in`.synthora.musicbox.utils.SecureStore
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.*
import java.security.MessageDigest

/** Encrypted, bounded, per-account pending history. Never sent to download credentials. */
object LocalListeningHistory {
    private val mutex = Mutex()
    private val syncMutex = Mutex()
    private fun prefs(context: Context, id: String) = context.getSharedPreferences(
        "listening_" + MessageDigest.getInstance("SHA-256").digest(id.toByteArray()).joinToString("") { "%02x".format(it) }, Context.MODE_PRIVATE)
    private fun read(context: Context, id: String): List<JsonElement> = runCatching {
        val encoded = prefs(context, id).getString("rows", null) ?: return emptyList()
        Json.parseToJsonElement(SecureStore.decrypt(encoded) ?: return emptyList()).jsonArray.toList()
    }.getOrDefault(emptyList())
    private fun write(context: Context, id: String, rows: List<JsonElement>) {
        val encrypted = SecureStore.encrypt(JsonArray(rows.take(100)).toString()) ?: return
        prefs(context, id).edit().putString("rows", encrypted).commit()
    }
    suspend fun deleteAccount(context: Context) = mutex.withLock {
        AccountScope.current(context)?.id?.let { prefs(context, it).edit().clear().commit() }
        Unit
    }
    suspend fun record(context: Context, track: Track) {
        val id = AccountScope.current(context)?.id ?: return
        val video = track.ytVideoId ?: return
        mutex.withLock {
            val row = buildJsonObject {
                put("video_id", video); put("videoId", video); put("title", track.title)
                put("artist", track.artist); put("thumbnail_url", track.thumbnailUri.orEmpty())
                put("played_at", System.currentTimeMillis()); put("event", java.util.UUID.randomUUID().toString())
            }
            // Separate plays of the same recording have independent event IDs.
            write(context, id, listOf(row) + read(context, id))
        }
        sync(context)
    }
    suspend fun sync(context: Context) = syncMutex.withLock {
        val id = AccountScope.current(context)?.id ?: return@withLock
        if (!Backend.hasSession()) return@withLock
        val pending = mutex.withLock { read(context, id).map { it.jsonObject }.asReversed() }
        // The listen endpoint requires this account's own authenticated YouTube session.
        uploadPendingListens(pending, deliver = { row ->
            AccountScope.current(context)?.id == id &&
                Backend.post("/api/track/${row.text("video_id")}/listen",
                    JsonObject(row + ("account_id" to JsonPrimitive(id)))).objectOrEmpty().flag("ok")
        }, acknowledge = { row ->
            mutex.withLock {
                write(context, id, read(context, id).filter { it.jsonObject.text("event") != row.text("event") })
            }
        })
    }
    suspend fun history(context: Context): JsonArray {
        val id = AccountScope.current(context)?.id ?: return JsonArray(emptyList())
        try { sync(context) }
        catch (e: kotlinx.coroutines.CancellationException) { throw e }
        catch (_: Exception) { /* Show pending local history while disconnected. */ }
        val remote = try { Backend.get("/history/") as? JsonArray ?: error("Invalid listening history") }
        catch (e: kotlinx.coroutines.CancellationException) { throw e }
        catch (e: BackendAuthException) { throw e }
        catch (e: Exception) {
            if (AccountScope.current(context)?.id != id) return JsonArray(emptyList())
            val pending = mutex.withLock { read(context, id) }
            if (pending.isEmpty()) throw e
            return listeningHistoryRows(pending, emptyList())
        }
        if (AccountScope.current(context)?.id != id) return JsonArray(emptyList())
        // Preserve separate provider occurrences of the same recording.
        return mutex.withLock { listeningHistoryRows(read(context, id), remote) }
    }
}

internal fun listeningHistoryRows(pending: List<JsonElement>, remote: List<JsonElement>): JsonArray =
    JsonArray(pending.map { JsonObject(it.jsonObject + ("pending" to JsonPrimitive(true))) } + remote)

internal suspend fun uploadPendingListens(
    rows: List<JsonObject>,
    deliver: suspend (JsonObject) -> Boolean,
    acknowledge: suspend (JsonObject) -> Unit
) {
    for (row in rows) {
        val delivered = try { deliver(row) }
        catch (error: BackendHttpException) {
            when (error.statusCode) {
                400, 422, 502 -> continue // Leave this listen queued and let the next song try.
                403 -> return
                409 -> {
                    when (error.payload.objectOrEmpty()["error"].objectOrEmpty().text("code")) {
                        "history_sync_pending" -> continue
                        "history_account_changed" -> return
                        else -> throw error
                    }
                }
                else -> throw error
            }
        }
        if (!delivered) return
        acknowledge(row)
    }
}
