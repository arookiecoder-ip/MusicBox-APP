package `in`.synthora.musicbox.services

import `in`.synthora.musicbox.utils.SafeLog as Log
import `in`.synthora.musicbox.network.Backend
import `in`.synthora.musicbox.network.objectOrEmpty
import kotlinx.coroutines.CancellationException
import `in`.synthora.musicbox.network.BackendAuthException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.update
import `in`.synthora.musicbox.models.Track
import `in`.synthora.musicbox.network.metadata
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * Liked songs of the YouTube account behind the server, keyed by video id. Shared by the player,
 * the notification button and the library so a like shows everywhere at once.
 */
object AccountRepository {
    private const val TAG = "AccountRepository"
    private val _subscriptions = kotlinx.coroutines.flow.MutableSharedFlow<ArtistSubscriptionChange>(extraBufferCapacity = 4)
    val subscriptions = _subscriptions.asSharedFlow()
    fun subscriptionAccepted(artist: `in`.synthora.musicbox.network.BrowseItem, subscribed: Boolean) {
        _subscriptions.tryEmit(ArtistSubscriptionChange(artist, subscribed))
    }

    private var generation = 0L
    private val pending = mutableSetOf<String>()
    private var changes = 0L
    private val _liked = MutableStateFlow<Set<String>>(emptySet())
    val liked: StateFlow<Set<String>> = _liked.asStateFlow()

    fun isLiked(videoId: String?): Boolean = videoId != null && videoId in _liked.value

    suspend fun refreshLiked() = refreshLikedFrom { Backend.get("/api/liked_songs/").objectOrEmpty() }

    internal suspend fun refreshLikedFrom(fetch: suspend () -> JsonObject) {
        val started = synchronized(pending) {
            if (pending.isNotEmpty()) return
            ++changes
        }
        try {
            val data = fetch()
            val ids = data["liked_songs"] as? kotlinx.serialization.json.JsonArray ?: return
            val liked = ids.map { element ->
                val value = element as? JsonPrimitive ?: return
                if (!value.isString || value.content.isBlank()) return
                value.content
            }.toSet()
            synchronized(pending) {
                if (started == changes) _liked.value = liked
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: BackendAuthException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "Liked songs refresh failed: ${e.message}")
        }
    }

    /** Like or un-like on YouTube Music. The change shows immediately and is undone on failure. */
    suspend fun setLiked(videoId: String, liked: Boolean, track: Track? = null) =
        updateLiked(videoId, liked) {
            Backend.post("/alexa/like/", JsonObject((track?.metadata().orEmpty()) + mapOf(
                "video_id" to JsonPrimitive(videoId),
                "action" to JsonPrimitive(if (liked) "LIKE" else "INDIFFERENT")
            )))
        }

    internal suspend fun updateLiked(videoId: String, liked: Boolean, write: suspend () -> Unit) {
        val started = synchronized(pending) {
            if (!pending.add(videoId)) return
            changes++
            val previous = isLiked(videoId)
            _liked.update { if (liked) it + videoId else it - videoId }
            generation to previous
        }
        try {
            write()
        } catch (e: Exception) {
            synchronized(pending) {
                if (started.first == generation) _liked.update { if (started.second) it + videoId else it - videoId }
            }
            throw e
        } finally {
            synchronized(pending) {
                if (started.first == generation) pending.remove(videoId)
            }
        }
    }

    fun clear() = synchronized(pending) {
        pending.clear()
        changes++
        generation++
        _liked.value = emptySet()
    }
}
