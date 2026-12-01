package `in`.synthora.musicbox.services

import android.os.SystemClock
import `in`.synthora.musicbox.models.Track
import `in`.synthora.musicbox.network.BrowseParser
import `in`.synthora.musicbox.network.array
import `in`.synthora.musicbox.network.flag
import `in`.synthora.musicbox.network.number
import `in`.synthora.musicbox.network.objectOrEmpty
import `in`.synthora.musicbox.network.text
import `in`.synthora.musicbox.network.toTrack
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.intOrNull

/** What the selected Echo is playing, as the server reports it. */
data class EchoState(
    val track: Track? = null,
    val queue: List<Track> = emptyList(),
    val index: Int = -1,
    val playing: Boolean = false,
    /** Position when the snapshot arrived, and the [SystemClock.elapsedRealtime] it arrived at. */
    val positionMs: Long = 0,
    val anchoredAt: Long = 0,
    val durationMs: Long = 0,
    val volume: Int? = null,
    val confirmed: Boolean = false,
    val processing: Boolean = false,
    val sharedOutput: SharedPlaybackOutput = SharedPlaybackOutput(),
    val queueVersion: Long = -1,
    val lyricsControlOffsetMs:Long=0,
    val playbackRevision: Long = -1,
    val clockAdjustmentMs: Long = 0,
    val clockAdjustmentDurationMs: Long = 0
) {
    /** Pause is not buffering, even while its acknowledgment is pending. */
    val loading: Boolean get() = (sharedOutput.mode == "phone" && processing && !confirmed) ||
        (playing && (processing || !confirmed))

    /** Live position: the server anchor plus the time since, while playing (like the web progress bar). */
    fun livePosition(now: Long = SystemClock.elapsedRealtime()): Long {
        val elapsed = if (playing && confirmed && !processing && !sharedOutput.handoffPending) (now - anchoredAt).coerceAtLeast(0) else 0
        val correction = if (clockAdjustmentDurationMs > 0) {
            clockAdjustmentMs * elapsed.coerceAtMost(clockAdjustmentDurationMs) / clockAdjustmentDurationMs
        } else 0
        val position = (positionMs + elapsed + correction).coerceAtLeast(0)
        return if (durationMs > 0) position.coerceAtMost(durationMs) else position
    }
}

/** Playback revisions reset across output generations and server restarts. */
internal fun EchoState.supersedes(previous: EchoState): Boolean {
    val output = sharedOutput
    val old = previous.sharedOutput
    if (output.epoch.isBlank() || output.epoch != old.epoch) return true
    if (output.revision != old.revision) return output.revision > old.revision
    return playbackRevision < 0 || previous.playbackRevision < 0 || playbackRevision >= previous.playbackRevision
}

/** Decode the shared web-remote snapshot without turning unknown fields into real values. */
internal fun parseEchoSnapshot(np: JsonObject, now: Long, previousVolume: Int?, preserveVolume: Boolean, previousQueue: List<Track> = emptyList(), previous: EchoState? = null): EchoState {
    val sameQueue = previous != null && np.number("queue_version") > 0 &&
        np.number("queue_version") == previous.queueVersion &&
        np.text("output_epoch") == previous.sharedOutput.epoch
    val decodedQueue = if (np["queue"] == null || sameQueue) previousQueue else np.array("queue").mapIndexedNotNull { i, raw ->
        val item = BrowseParser.item(raw.objectOrEmpty())
        item.takeIf { it.videoId.isNotBlank() }?.toTrack()?.copy(uuid = raw.objectOrEmpty().text("entry_id").ifBlank { "echo:$i:${item.videoId}" })
    }
    val queue = if (decodedQueue == previousQueue) previousQueue else decodedQueue
    val index = (np["queue_index"] as? JsonPrimitive)?.intOrNull ?: -1
    val videoId = np.text("video_id")
    // Current now-playing metadata wins over queued thumbnail/title snapshots for the same video.
    val queued = queue.getOrNull(index)?.takeIf { it.ytVideoId == videoId }
    val track = videoId.takeIf { it.isNotBlank() }?.let {
        val live = BrowseParser.item(np).toTrack()
        live.copy(uuid = queued?.uuid ?: "echo:current:$it", ytVideoId = it,
            title = np.text("title").takeIf(String::isNotBlank) ?: queued?.title ?: live.title,
            artist = live.artist.ifBlank { queued?.artist.orEmpty() },
            thumbnailUri = live.thumbnailUri ?: queued?.thumbnailUri,
            durationSec = live.durationSec.takeIf { it > 0 } ?: queued?.durationSec ?: 0,
            artists = live.artists.ifEmpty { queued?.artists.orEmpty() },
            artistId = live.artistId ?: queued?.artistId,
            albumId = live.albumId ?: queued?.albumId)
    }
    val volume = (np["volume"] as? JsonPrimitive)?.intOrNull?.coerceIn(0, 100)
    return EchoState(
        lyricsControlOffsetMs=echoLyricsOffset(previous,track?.uuid,np.number("position_ms"),np.text("output_epoch"),videoId),
        track = track,
        queue = queue,
        index = if (track != null && queue.getOrNull(index)?.uuid == track.uuid) index else -1,
        playing = np.flag("playing"),
        positionMs = np.number("position_ms").coerceAtLeast(0),
        anchoredAt = now,
        clockAdjustmentMs = np.number("clock_adjustment_ms").coerceIn(-1200, 1200),
        clockAdjustmentDurationMs = np.number("clock_adjustment_duration_ms").coerceIn(0, 4000),
        durationMs = np.number("duration_ms").takeIf { it > 0 }
            ?: (track?.durationSec?.times(1000L))?.takeIf { it > 0 }
            ?: previous?.takeIf { videoId.isNotBlank() && it.track?.ytVideoId == videoId }?.durationMs ?: 0,
        volume = if (preserveVolume) previousVolume else volume ?: previousVolume,
        confirmed = np.flag("playback_confirmed"),
        processing = np.flag("playback_processing"),
        sharedOutput = sharedPlaybackOutput(np),
        queueVersion = np.number("queue_version"),
        playbackRevision = if (np["playback_revision"] != null) np.number("playback_revision") else -1
    )
}

/** Mirrored phone metadata is never proof that an Echo handoff started. */
internal fun EchoState.confirmedOnAlexa(videoId: String): Boolean = sharedOutput.mode != "phone" &&
    confirmed && playing && track?.ytVideoId == videoId

/** Presence confirms a close before the slower now-playing refresh arrives. */
internal fun EchoState.withDisconnectedPhone(output: SharedPlaybackOutput, now: Long): EchoState =
    if (output.mode != "phone" || output.owner.isNotBlank()) this else copy(
        positionMs = livePosition(now), anchoredAt = now, playing = false, clockAdjustmentDurationMs = 0,
        confirmed = true, processing = false, sharedOutput = output)

/** Keep the notification timeline bounded while retaining previous/next controls. */
internal fun notificationQueueWindow(state: EchoState): Pair<List<Track>, Int> {
    val track = state.track ?: return emptyList<Track>() to androidx.media3.common.C.INDEX_UNSET
    val index = state.index
    if (index !in state.queue.indices || state.queue[index].ytVideoId != track.ytVideoId) return listOf(track) to 0
    val start = (index - 1).coerceAtLeast(0)
    val end = (index + 2).coerceAtMost(state.queue.size)
    return state.queue.subList(start, end).mapIndexed { i, song -> if (start + i == index) track else song } to (index - start)
}

internal fun transportStateSettled(state: EchoState, requestedPlaying: Boolean): Boolean =
    state.sharedOutput.mode != "phone" && !state.sharedOutput.handoffPending &&
        state.playing == requestedPlaying && state.confirmed && !state.processing

/** A transport correction belongs to this queue entry and output generation only. */
internal fun echoLyricsOffset(previous:EchoState?,entry:String?,position:Long,epoch:String,video:String?=null):Long {
    if(previous==null || entry==null || epoch!=previous.sharedOutput.epoch)return 0
    if(entry!=previous.track?.uuid && !(previous.index<0 && video!=null && video==previous.track?.ytVideoId))return 0
    val restarted=previous.playing && previous.confirmed && !previous.processing && previous.durationMs>0 && previous.positionMs>=previous.durationMs-2000 && position+2000<previous.positionMs
    return if(restarted)0 else previous.lyricsControlOffsetMs
}
