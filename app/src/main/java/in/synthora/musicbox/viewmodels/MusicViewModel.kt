package `in`.synthora.musicbox.viewmodels

import android.app.Application
import `in`.synthora.musicbox.services.resolveTracks
import `in`.synthora.musicbox.utils.SafeLog as Log
import android.widget.Toast
import androidx.compose.ui.graphics.Color
import androidx.core.content.edit
import androidx.core.graphics.ColorUtils
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import androidx.palette.graphics.Palette
import androidx.room.withTransaction
import coil.imageLoader
import coil.request.ImageRequest
import coil.request.SuccessResult
import `in`.synthora.musicbox.database.MusicDatabase
import `in`.synthora.musicbox.database.toEntity
import `in`.synthora.musicbox.database.toTrack
import `in`.synthora.musicbox.models.Track
import `in`.synthora.musicbox.models.fetchLyricsWithRetry
import `in`.synthora.musicbox.models.withUpdatedLyrics
import `in`.synthora.musicbox.network.AlexaBackendApi
import `in`.synthora.musicbox.network.flag
import `in`.synthora.musicbox.network.number
import `in`.synthora.musicbox.network.Backend
import `in`.synthora.musicbox.network.BackendAuthException
import `in`.synthora.musicbox.network.LyricsApi
import `in`.synthora.musicbox.network.BrowseItem
import `in`.synthora.musicbox.network.BrowseParser
import `in`.synthora.musicbox.network.array
import `in`.synthora.musicbox.network.toTrack
import `in`.synthora.musicbox.network.toAppTrack
import `in`.synthora.musicbox.network.objectOrEmpty
import `in`.synthora.musicbox.network.text
import `in`.synthora.musicbox.network.metadata
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import `in`.synthora.musicbox.services.AccountRepository
import `in`.synthora.musicbox.services.EchoController
import `in`.synthora.musicbox.services.EchoState
import `in`.synthora.musicbox.services.transferPlayback
import `in`.synthora.musicbox.services.PlaybackManager
import `in`.synthora.musicbox.services.QueueManager
import `in`.synthora.musicbox.services.isRemotePhoneOutput
import `in`.synthora.musicbox.ui.theme.ExtractedColors
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlin.coroutines.coroutineContext
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.JsonPrimitive

/** Where music plays: the selected Echo (through the server) or this phone. */
enum class PlaybackOutput { ALEXA, PHONE, REMOTE_PHONE }

data class MusicUiState(
    val currentTrack: Track? = null,
    val queue: List<Track> = emptyList(),
    val queueIndex: Int = -1,
    val isPlaying: Boolean = false,
    val position: Long = 0,
    val duration: Long = 0,
    val isLoading: Boolean = false,
    val error: String? = null,
    val isQueueOperationInProgress: Boolean = false,
    val isShuffleEnabled: Boolean = false,
    val repeatMode: Int = androidx.media3.common.Player.REPEAT_MODE_OFF,
    val extractedColors: ExtractedColors? = null,
    val phase: `in`.synthora.musicbox.services.PlaybackPhase = `in`.synthora.musicbox.services.PlaybackPhase.IDLE
)

@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
class MusicViewModel(application: Application) : AndroidViewModel(application) {

    private val database = MusicDatabase.getDatabase(application)
    private val trackDao = database.trackDao()
    val playbackManager = `in`.synthora.musicbox.services.PlaybackCoordinator.phone(application)
    private val queueManager = QueueManager.getInstance(application)
    val recStatus = queueManager.recStatus

    private val settingsPrefs = application.getSharedPreferences(
        "music_settings_prefs",
        android.content.Context.MODE_PRIVATE
    )

    private val audioPrefs = application.getSharedPreferences(
        "audio_effects_prefs",
        android.content.Context.MODE_PRIVATE
    )

    // Skip Silence State
    private val _isSkipSilenceEnabled =
        MutableStateFlow(audioPrefs.getBoolean("skip_silence_enabled", false))
    val isSkipSilenceEnabled: StateFlow<Boolean> = _isSkipSilenceEnabled.asStateFlow()

    fun toggleSkipSilence(enabled: Boolean) {
        _isSkipSilenceEnabled.value = enabled
        audioPrefs.edit().putBoolean("skip_silence_enabled", enabled).apply()
    }

    /** Phone player state; [uiState] shows it while the output is [PlaybackOutput.PHONE]. */
    private val _uiState = MutableStateFlow(MusicUiState())

    private val _output = MutableStateFlow(
        runCatching { PlaybackOutput.valueOf(settingsPrefs.getString(KEY_OUTPUT, "") ?: "") }
            .getOrDefault(PlaybackOutput.PHONE)
    )
    val output: StateFlow<PlaybackOutput> = _output.asStateFlow()
    val mobileDevices = `in`.synthora.musicbox.services.MobileDeviceConnection.devices
    private val _remoteMobileOutput = MutableStateFlow(`in`.synthora.musicbox.services.SharedPlaybackOutput())
    val remoteMobileOutput = _remoteMobileOutput.asStateFlow()
    private val outputChosen get() = settingsPrefs.contains(KEY_OUTPUT)
    private val playbackTargetRestoration = `in`.synthora.musicbox.services.PlaybackTargetRestoration()
    private val restoringSavedQueue = MutableStateFlow(true)
    val restoringPlayback = combine(playbackTargetRestoration.loading, restoringSavedQueue) { target, queue -> target || queue }
        .stateIn(viewModelScope, SharingStarted.Eagerly, true)
    private var deferredPlaybackJob: Job? = null

    private suspend fun restorePlaybackTarget() = playbackTargetRestoration.ensure {
        val request = playbackRequestId
        if (!`in`.synthora.musicbox.network.NetworkFeedback.online.value) {
            setOutputPreference(PlaybackOutput.PHONE)
        } else {
            val latest = withTimeoutOrNull(8_000) {
                `in`.synthora.musicbox.services.MobileDeviceConnection.rememberOutput(AlexaBackendApi.phoneOutputStatus())
            } ?: throw java.io.IOException("Couldn't reconnect to the playback device. Please try again.")
            coroutineContext.ensureActive()
            if (signedIn && request == playbackRequestId && !_isSwitchingOutput.value) {
                check(!latest.handoffPending) { "Playback is moving between devices. Please try again." }
                if (latest.mode.isBlank()) {
                    _remoteMobileOutput.value = `in`.synthora.musicbox.services.SharedPlaybackOutput()
                    setOutputPreference(PlaybackOutput.PHONE)
                } else {
                    if (latest.mode == "alexa" && echo.devices.value.isEmpty()) echo.loadDevices()
                    onMobileOutput(latest)
                }
                withTimeoutOrNull(4_000) { remotePhoneRefreshJob?.join() }
            }
        }
    }

    /** A persisted output name is not a usable command target until reconciled. */
    private fun deferUntilPlaybackTargetReady(action: () -> Unit): Boolean {
        if (!signedIn || playbackTargetRestoration.ready) return false
        deferredPlaybackJob?.cancel()
        deferredPlaybackJob = viewModelScope.launch {
            try {
                if (restorePlaybackTarget() && signedIn) action()
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) {
                _messages.tryEmit(`in`.synthora.musicbox.network.networkErrorMessage(e) ?: e.message ?: "Couldn't restore the playback device. Please try again.")
            }
        }
        return true
    }

    private val outputSwitchRequests = `in`.synthora.musicbox.services.OutputSwitchRequests()
    private val _isSwitchingOutput = MutableStateFlow(false)
    val isSwitchingOutput: StateFlow<Boolean> = _isSwitchingOutput.asStateFlow()
    private val _artworkHandoff = MutableStateFlow(0L)
    val artworkHandoff = _artworkHandoff.asStateFlow()

    /** Short messages for the user (Echo errors, queue failures). */
    private val _messages = MutableSharedFlow<String>(extraBufferCapacity = 4)
    val messages: SharedFlow<String> = _messages.asSharedFlow()

    /** The server rejected the web session; the app must show the sign-in screen. */
    private val _signedOut = MutableSharedFlow<Unit>(extraBufferCapacity = 1)
    val signedOut: SharedFlow<Unit> = _signedOut.asSharedFlow()

    val echo = `in`.synthora.musicbox.services.PlaybackCoordinator.echo(application)
    private val sharedEchoErrors = viewModelScope.launch {
        `in`.synthora.musicbox.services.PlaybackCoordinator.errors.collect { _messages.tryEmit(it) }
    }
    private val sharedEchoAuth = viewModelScope.launch {
        `in`.synthora.musicbox.services.PlaybackCoordinator.signedOut.collect { _signedOut.tryEmit(Unit) }
    }

    // Ticks the Echo progress while the player screen asks for updates.
    private val _colors = MutableStateFlow<ExtractedColors?>(null)
    /** Lyrics fetched for Echo songs, keyed by video id (phone songs keep theirs in the database). */
    private val _echoLyrics = MutableStateFlow<Map<String, Track>>(emptyMap())
    private var isForeground = true
    private var signedIn = false
    private var signInJob: Job? = null

    private val _echoRequests = MutableStateFlow(0)
    private val transportLoading = MutableStateFlow(false)
    private val jamApplying = MutableStateFlow(false)
    private val allSkipLoading = combine(transportLoading,
        `in`.synthora.musicbox.services.PlaybackCoordinator.notificationLoading) { app, notification -> app || notification }
    private var skipLoadingJob: Job? = null
    private val playbackBusy = combine(combine(_isSwitchingOutput, jamApplying) { switching, applying -> switching || applying }, _echoRequests, playbackManager.isBufferingFlow,
        `in`.synthora.musicbox.services.PlaybackService.recoveryLoading, allSkipLoading) { switching, requests, buffering, recovering, skipping ->
        switching || (skipping && _output.value != PlaybackOutput.PHONE) || ((buffering || recovering) && _output.value == PlaybackOutput.PHONE)
    }
    private val likedQueuePresentation = `in`.synthora.musicbox.services.TrackQueuePresentation()
    private val echoQueuePresentation = `in`.synthora.musicbox.services.TrackQueuePresentation()
    private val combinedState: StateFlow<MusicUiState> = combine(
        _output,
        _uiState,
        echo.state,
        AccountRepository.liked,
        combine(_colors, _echoLyrics) { colors, lyrics -> colors to lyrics }
    ) { output, phone, echoState, liked, (colors, lyrics) ->
        val state = if (output != PlaybackOutput.PHONE) echoUiState(echoState, lyrics) else phone
        state.copy(
            currentTrack = state.currentTrack?.withLike(liked),
            queue = likedQueuePresentation.present(state.queue, liked),
            extractedColors = colors
        )
    }.stateIn(viewModelScope, SharingStarted.Eagerly, MusicUiState())

    private data class PendingSelection(val track: Track, val index: Int?, val requestId: Long, val loading: Boolean = true, val error: String? = null)
    private val pendingPlayback = MutableStateFlow<PendingSelection?>(null)
    private val presentedPlaybackRequest = MutableStateFlow(0L)
    private val lyricsRefreshJobs = mutableMapOf<String, Job>()
    private var paletteJob: Job? = null
    @Volatile private var paletteRevision = 0L
    private var pendingPlaybackJob: Job? = null
    private var youtubeLinkJob: Job? = null
    private var phoneQueueSyncJob: Job? = null
    private var playlistBackfillJob: Job? = null
    private var radioJob: Job? = null
    private var previousRadioExpansionSeed: String? = null
    private val phoneQueueMutex = kotlinx.coroutines.sync.Mutex()
    private var sharedPhoneQueueReady = false
    private var serverPlaybackChecked = false
    private var phoneQueueCheckVersion = -1L
    private var phoneQueueCheckToken = ""
    private var playbackRequestId = 0L

    private val remoteTransportPreview = MutableStateFlow<`in`.synthora.musicbox.services.RemoteTransportPreview?>(null)
    private var remoteTransportJob: Job? = null
    private var remoteTransportSequence = 0L
    private val remoteTransportMutex = kotlinx.coroutines.sync.Mutex()

    private val personalUiState: StateFlow<MusicUiState> = combine(combinedState, playbackBusy, pendingPlayback, remoteTransportPreview) { state, busy, pending, preview ->
        // Clearing the optimistic selection must wait for this projector to
        // consume the new underlying track, not only for Media3 to be ready.
        presentedPlaybackRequest.value = pending?.takeIf {
            selectionPresented(state, it.track.uuid, it.index) || (it.index == null &&
                !it.track.ytVideoId.isNullOrBlank() && state.currentTrack?.ytVideoId == it.track.ytVideoId)
        }?.requestId ?: 0L
        val base = withPendingPlayback(state.copy(isLoading = state.isLoading || busy), pending?.track, pending?.index, pending?.loading ?: true, pending?.error)
        val presented = if (isRemotePhone && pending == null && preview != null && preview.owner == _remoteMobileOutput.value.owner)
            preview.present(base, android.os.SystemClock.elapsedRealtime()) else base
        presented.copy(phase = `in`.synthora.musicbox.services.playbackPhase(presented.currentTrack != null,
            _isSwitchingOutput.value, pending?.loading == true,
            presented.isLoading, presented.isPlaying, presented.error != null))
    }.stateIn(viewModelScope, SharingStarted.Eagerly, MusicUiState())

    private var jamDecoded: EchoState? = null
    private var jamDecodedEpoch = ""
    private fun decodeJamSnapshot(snapshot: JsonObject): EchoState {
        if(jamDecodedEpoch != snapshot.text("queue_epoch")) {jamDecoded=null; jamDecodedEpoch=snapshot.text("queue_epoch")}
        return `in`.synthora.musicbox.services.parseEchoSnapshot(snapshot,
            android.os.SystemClock.elapsedRealtime(), null, false, jamDecoded?.queue.orEmpty(), jamDecoded).also {jamDecoded=it}
    }

    val uiState: StateFlow<MusicUiState> = combine(personalUiState, JamSession.state, AccountRepository.liked,_echoLyrics) { personal, jam, liked, lyrics ->
        if (!jam.active) personal else {
            val room = decodeJamSnapshot(jam.playback)
            val shown=presentJamPlayback(personal,room,jam.playback.array("selected").isNotEmpty())
            val current=room.track?.let {track->
                val cached=lyrics[track.ytVideoId] ?: personal.currentTrack?.takeIf{it.ytVideoId==track.ytVideoId} ?: track
                track.copy(syncedLyrics=cached.syncedLyrics,plainLyrics=cached.plainLyrics,
                    romanizedSyncedLyrics=cached.romanizedSyncedLyrics,romanizedPlainLyrics=cached.romanizedPlainLyrics,
                    lyricsOffsetMs=if(jam.playback["targets"].objectOrEmpty().values.any{it.jsonPrimitive.content.startsWith("alexa:")})
                        (if(jam.lyricsControlEntry==jam.playback.text("entry_id"))jam.lyricsControlOffsetMs else 0) else cached.lyricsOffsetMs)
            }
            shown.copy(currentTrack=current?.withLike(liked), queue=room.queue.map { it.withLike(liked) },
                queueIndex=room.index, duration=room.durationMs,isShuffleEnabled=jam.playback.flag("shuffle"),
                isLoading=shown.isLoading && jam.error==null,
                phase=if(jam.error!=null && !room.confirmed) `in`.synthora.musicbox.services.PlaybackPhase.FAILED else shown.phase,
                error=jam.error.takeIf{!room.confirmed},
                repeatMode=when(jam.playback.text("repeat")) { "all" -> 2; "one" -> 1; else -> 0 })
        }
    }.stateIn(viewModelScope, SharingStarted.Eagerly, MusicUiState())

    private var jamOriginalOutput: PlaybackOutput? = null
    private var jamWasListening = false
    private var jamAppliedQueue = -1L
    private var jamAppliedEntry = ""
    private var jamAppliedOutput = ""
    private var jamAppliedPlaying = false
    private var jamSeekRevision = -1L
    private var jamRateCorrection:Job?=null
    private var jamRateEpoch=0L
    private var jamTimingIntent=""
    private fun resetJamRate() {
        if(jamRateCorrection==null)return
        jamRateEpoch++
        jamRateCorrection?.cancel();jamRateCorrection=null
        playbackManager.setJamPlaybackSpeed(1f)
    }
    private suspend fun applyJamPlayback(snapshot: JsonObject, listen: Boolean, keepHostPlayback: Boolean = false) {
        val timingIntent=listOf(snapshot.text("entry_id"),snapshot.number("seek_revision"),snapshot.flag("playing")).joinToString(":")
        if(!listen || timingIntent!=jamTimingIntent){resetJamRate();jamTimingIntent=timingIntent}
        if(listen) {
            if(jamOriginalOutput==null)jamOriginalOutput=_output.value
            `in`.synthora.musicbox.services.PhonePlaybackOwnership.jamPlayback=true
            if(_output.value!=PlaybackOutput.PHONE)setOutputPreference(PlaybackOutput.PHONE)
        }
        val outputKey = _output.value.name + ":" + echo.serial.value + ":" + _remoteMobileOutput.value.owner
        if (!listen) {
            val audible = if(isAlexa || isRemotePhone) echo.state.value.playing else playbackManager.shouldResumeAfterTrackChange()
            // Return the host's original phone renderer to personal ownership
            // without reinstalling its queue or pausing the current media item.
            val keepLocal = keepHostPlayback && jamWasListening && jamOriginalOutput == PlaybackOutput.PHONE && !isAlexa && !isRemotePhone
            val personal = if (keepLocal) uiState.value else null
            if (keepLocal) {
                try {
                    if (`in`.synthora.musicbox.network.NetworkFeedback.online.value) {
                        withTimeout(4_000) { `in`.synthora.musicbox.services.PhonePlaybackOwnership.claim(echo.serial.value) }
                        serverPlaybackChecked = true
                    } else `in`.synthora.musicbox.services.PhonePlaybackOwnership.forget(allowOffline = true)
                } catch (e: CancellationException) {
                    `in`.synthora.musicbox.services.PhonePlaybackOwnership.forget(allowOffline = true)
                    serverPlaybackChecked = false
                    if (e !is kotlinx.coroutines.TimeoutCancellationException) throw e
                } catch (_: Exception) {
                    `in`.synthora.musicbox.services.PhonePlaybackOwnership.forget(allowOffline = true)
                    serverPlaybackChecked = false
                    _messages.tryEmit("Jam ended. Playback continues on this phone while its connection recovers.")
                }
            } else if (jamWasListening && !isAlexa && !isRemotePhone && audible) playbackManager.pause()
            `in`.synthora.musicbox.services.PhonePlaybackOwnership.jamPlayback=false
            jamOriginalOutput?.let {setOutputPreference(it)}
            jamOriginalOutput=null
            jamWasListening=false; jamAppliedEntry=""; jamAppliedQueue=-1
            if (personal != null) {
                _uiState.update { it.copy(currentTrack=personal.currentTrack, queue=personal.queue, queueIndex=personal.queueIndex,
                    isPlaying=playbackManager.isPlayingFlow.value, position=playbackManager.getCurrentPosition()) }
                viewModelScope.launch { kotlinx.coroutines.yield(); synchronizePhoneQueue() }
            }
            return
        }
        val room = decodeJamSnapshot(snapshot)
        val index=room.index
        if (index !in room.queue.indices) return
        val entry=room.queue[index].uuid
        val actualEntry = if(isAlexa || isRemotePhone) echo.state.value.track?.ytVideoId else playbackManager.snapshot.value.currentId
        val expectedEntry = if(isAlexa || isRemotePhone) room.track?.ytVideoId else entry
        if((!jamWasListening || jamAppliedOutput != outputKey) && actualEntry==expectedEntry &&
            (if(isAlexa || isRemotePhone) echo.state.value.playing else playbackManager.shouldResumeAfterTrackChange())==room.playing &&
            (if(isAlexa || isRemotePhone) echo.state.value.queue.map {it.ytVideoId} else _uiState.value.queue.map {it.ytVideoId})==room.queue.map {it.ytVideoId}) {
            // Preserve a seek received during the handoff; the new output must apply it once.
            if (!jamWasListening) jamSeekRevision=snapshot.number("seek_revision")
            jamWasListening=true;jamAppliedQueue=room.queueVersion;jamAppliedEntry=entry;jamAppliedOutput=outputKey
            jamAppliedPlaying=room.playing
        }
        val seekChanged=jamSeekRevision != snapshot.number("seek_revision")
        val replace = !jamWasListening || jamAppliedOutput != outputKey || jamAppliedEntry != entry || jamAppliedQueue != room.queueVersion
        if (replace) {
            if (isAlexa) echo.followJamQueue(room.queue, index, room.positionMs, room.playing, preserveCurrent=jamAppliedEntry==entry && actualEntry==expectedEntry)
            else if (isRemotePhone) `in`.synthora.musicbox.services.MobileDeviceConnection.control(_remoteMobileOutput.value, "queue", buildJsonObject {
                put("tracks", kotlinx.serialization.json.Json.encodeToJsonElement(kotlinx.serialization.builtins.ListSerializer(Track.serializer()), room.queue))
                put("index", index); put("position_ms", room.positionMs); put("playing", room.playing)
                put("jam_snapshot", snapshot)
            })
            else if(jamWasListening && jamAppliedOutput==outputKey && actualEntry==expectedEntry) {
                val resolved=withContext(Dispatchers.IO) {resolveForPhone(room.queue,-1)}
                playbackManager.replaceUpcoming(resolved,index)
                _uiState.update {it.copy(queue=resolved,queueIndex=index,currentTrack=resolved[index])}
                publishPhoneQueue(resolved,index,playbackManager.getCurrentPosition(),room.playing)
                queueManager.initializeQueue(resolved)
                if(playbackManager.shouldResumeAfterTrackChange()!=room.playing) {
                    if(room.playing) playbackManager.togglePlayPause() else playbackManager.pause()
                }
                if(seekChanged) playbackManager.seekTo(room.positionMs)
            } else phoneSetQueue(room.queue, index, room.positionMs, room.playing, synchronizeQueue=false,deferRadioSeed=true)
            jamAppliedEntry=entry; jamAppliedQueue=room.queueVersion; jamAppliedOutput=outputKey
        } else if (isAlexa) {
            if (jamAppliedPlaying != room.playing) echo.command(if (room.playing) "play" else "pause", refreshAfter=false)
            if (seekChanged) echo.seek(room.positionMs, refreshAfter=false)
        } else if (isRemotePhone) {
            if (jamAppliedPlaying != room.playing) `in`.synthora.musicbox.services.MobileDeviceConnection.control(_remoteMobileOutput.value, if(room.playing) "play" else "pause", buildJsonObject {put("jam_follow",true)})
            if (seekChanged) `in`.synthora.musicbox.services.MobileDeviceConnection.control(_remoteMobileOutput.value, "seek", buildJsonObject { put("position_ms", room.positionMs); put("jam_follow",true) })
        } else {
            if (playbackManager.shouldResumeAfterTrackChange() != room.playing) {
                if (room.playing) playbackManager.togglePlayPause() else playbackManager.pause()
            }
            if (seekChanged) playbackManager.seekTo(room.positionMs)
        }
        jamAppliedEntry=entry
        jamAppliedPlaying=room.playing
        jamSeekRevision=snapshot.number("seek_revision")
        jamWasListening=true
        if(!isAlexa && !isRemotePhone) {
            val desired=when(snapshot.text("repeat")) {"one" -> 1; "all" -> 2; else -> 0}
            repeat(3) {if(playbackManager.repeatModeFlow.value != desired) playbackManager.toggleRepeatMode()}
        }
        if (room.durationMs == 0L) {
            val duration=if(isAlexa || isRemotePhone) echo.state.value.durationMs else playbackManager.getDuration()
            if(duration > 0) JamSession.command("duration", buildJsonObject { put("entry_id", entry); put("duration_ms", duration) })
        }
    }

    // Prepared once per queue change, before opening either the player or its sheet.
    val queueRows = `in`.synthora.musicbox.services.preparedQueueRows(viewModelScope, uiState)

    private fun Track.withLike(liked: Set<String>) =
        if (isFavourite == (ytVideoId in liked)) this else copy(isFavourite = ytVideoId in liked)

    private fun echoUiState(state: EchoState, lyrics: Map<String, Track>): MusicUiState {
        fun Track.withLyrics(): Track {
            val cached = lyrics[ytVideoId] ?: return this
            return copy(
                syncedLyrics = cached.syncedLyrics, plainLyrics = cached.plainLyrics,
                romanizedSyncedLyrics = cached.romanizedSyncedLyrics,
                romanizedPlainLyrics = cached.romanizedPlainLyrics,
                lyricsOffsetMs = cached.lyricsOffsetMs
            )
        }
        val current = state.track?.withLyrics()?.let{if(isAlexa)it.copy(lyricsOffsetMs=state.lyricsControlOffsetMs) else it}
        return MusicUiState(
            currentTrack = current,
            queue = echoQueuePresentation.present(state.queue, active = current),
            queueIndex = state.index,
            isPlaying = (isRemotePhone || state.sharedOutput.mode != "phone") && state.playing,
            isLoading = (isRemotePhone || state.sharedOutput.mode != "phone") && state.loading,
            position = state.livePosition(),
            duration = state.durationMs
        )
    }

    private val isRemotePhone get() = _output.value == PlaybackOutput.REMOTE_PHONE
    private val isAlexa get() = _output.value == PlaybackOutput.ALEXA

    private var hasStartedDeferredStartupWork = false

    fun saveLyricsOffset(track: Track, offsetMs: Long) {
        if(JamSession.active && JamSession.state.value.playback["targets"].objectOrEmpty().values.any{it.jsonPrimitive.content.startsWith("alexa:")}) {
            JamSession.setLyricsOffset(track.uuid,offsetMs);return
        }
        if(isAlexa) {echo.setLyricsControlOffset(track.uuid,offsetMs);return}
        if (isAlexa || isRemotePhone || JamSession.active) {
            val videoId = track.ytVideoId ?: return
            _echoLyrics.update { it + (videoId to (it[videoId] ?: track).copy(lyricsOffsetMs = offsetMs)) }
            return
        }
        viewModelScope.launch(Dispatchers.IO) {
            trackDao.updateLyricsOffset(track.uuid, offsetMs)

            _uiState.update { state ->
                state.copy(
                    currentTrack = if (state.currentTrack?.uuid == track.uuid) {
                        state.currentTrack.copy(lyricsOffsetMs = offsetMs)
                    } else state.currentTrack,
                    queue = state.queue.map { queuedTrack ->
                        if (queuedTrack.uuid == track.uuid) queuedTrack.copy(lyricsOffsetMs = offsetMs)
                        else queuedTrack
                    }
                )
            }
        }
    }

    private fun updateTrackInUiState(updatedTrack: Track) {
        _uiState.update { state ->
            state.copy(
                currentTrack = if (state.currentTrack?.uuid == updatedTrack.uuid) updatedTrack else state.currentTrack,
                queue = state.queue.map { queuedTrack ->
                    if (queuedTrack.uuid == updatedTrack.uuid) updatedTrack else queuedTrack
                }
            )
        }
    }

    fun persistRomanizedLyrics(
        track: Track,
        romanizedSyncedLyrics: String?,
        romanizedPlainLyrics: String?
    ) {
        if (romanizedSyncedLyrics.isNullOrBlank() && romanizedPlainLyrics.isNullOrBlank()) {
            return
        }
        if (isAlexa || isRemotePhone || JamSession.active) {
            val videoId = track.ytVideoId ?: return
            _echoLyrics.update {
                val base = it[videoId] ?: track
                it + (videoId to base.copy(
                    romanizedSyncedLyrics = romanizedSyncedLyrics ?: base.romanizedSyncedLyrics,
                    romanizedPlainLyrics = romanizedPlainLyrics ?: base.romanizedPlainLyrics
                ))
            }
            return
        }

        viewModelScope.launch {
            val updatedTrack = withContext(Dispatchers.IO) {
                val latest = trackDao.getTrackByUuid(track.uuid)?.toTrack() ?: track
                val mergedTrack = latest.copy(
                    romanizedSyncedLyrics = romanizedSyncedLyrics ?: latest.romanizedSyncedLyrics,
                    romanizedPlainLyrics = romanizedPlainLyrics ?: latest.romanizedPlainLyrics
                )

                if (mergedTrack.romanizedSyncedLyrics == latest.romanizedSyncedLyrics &&
                    mergedTrack.romanizedPlainLyrics == latest.romanizedPlainLyrics
                ) {
                    null
                } else {
                    trackDao.insertTrack(mergedTrack.toEntity())
                    mergedTrack
                }
            } ?: return@launch

            queueManager.replaceTrackInQueue(track.uuid, updatedTrack)
            updateTrackInUiState(updatedTrack)
        }
    }

    /** Reorder only upcoming media items; the current track and its position are preserved. */
    private val _queueLoadError = MutableStateFlow<String?>(null)
    val queueLoadError = _queueLoadError.asStateFlow()
    fun refreshQueue() {
        if(JamSession.active){JamSession.refresh();return}
        viewModelScope.launch {
            _queueLoadError.value = null
            try {
                if (!`in`.synthora.musicbox.network.NetworkFeedback.online.value && !isAlexa) return@launch
                if (isRemotePhone) echo.refreshSharedPhone()
                else if (isAlexa) echo.refresh(force = true, stateOnly = true)
                else {
                    if (!sharedPhoneQueueReady) { synchronizePhoneQueue(); phoneQueueSyncJob?.join() }
                    if (!sharedPhoneQueueReady) return@launch
                    val current = _uiState.value.currentTrack ?: return@launch
                    phoneQueueMutex.withLock { queueManager.refreshAlexaQueue(current) }?.let { applyAlexaWindow(it) }
                }
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) { _queueLoadError.value = `in`.synthora.musicbox.network.networkErrorMessage(e) ?: "Couldn't load queue. Try again." }
        }
    }

    private fun applyAlexaWindow(window: QueueManager.AlexaQueueWindow) {
        if (JamSession.active) return
        // While this phone owns output, its edits/order win over delayed remote snapshots.
        if (`in`.synthora.musicbox.services.PhonePlaybackOwnership.token.isNotBlank()) return
        val state = _uiState.value
        val current = state.currentTrack ?: return
        if (current.uuid != window.currentUuid || state.isQueueOperationInProgress || !sharedPhoneQueueReady || phoneQueueSyncJob?.isActive == true) return
        val currentIndex = state.queue.indexOfFirst { it.uuid == current.uuid }
        if (currentIndex < 0) return
        val queue = state.queue.take(currentIndex + 1) + window.tracks
        if (queue.map { it.uuid } == state.queue.map { it.uuid }) return
        playbackManager.replaceUpcoming(queue, currentIndex)
        _uiState.update { it.copy(queue = queue) }
    }

    init {
        // Metadata does not need to wait for Media3, stream resolution, or downloads.
        // Keep the skeleton until this read and device reconciliation both finish.
        viewModelScope.launch {
            try { loadRestoredQueue() }
            finally { restoringSavedQueue.value = false }
        }
        playbackManager.initialize()
        viewModelScope.launch {
            `in`.synthora.musicbox.services.PhonePlaybackOwnership.queueNeedsSync.collect {
                if (!isAlexa && !isRemotePhone && !_isSwitchingOutput.value && signedIn && phoneQueueSyncJob?.isActive != true) synchronizePhoneQueue()
            }
        }
        viewModelScope.launch {
            var previouslyOffline = false
            `in`.synthora.musicbox.network.NetworkFeedback.online.collect { online ->
                if (!online) { previouslyOffline = true; return@collect }
                if (!previouslyOffline) return@collect
                previouslyOffline = false
                if (JamSession.active || !signedIn || isAlexa || _isSwitchingOutput.value || _uiState.value.currentTrack == null) return@collect
                val requestId = playbackRequestId
                try {
                    echo.refresh(stateOnly = true)
                    if (requestId != playbackRequestId || !signedIn) return@collect
                    val latest = echo.state.value
                    if (latest.sharedOutput.mode == "alexa") {
                        adoptRemoteAlexa(latest.sharedOutput)
                    } else if (latest.sharedOutput.mode == "phone" && latest.sharedOutput.owner.isNotBlank() &&
                        latest.sharedOutput.owner != `in`.synthora.musicbox.services.PhonePlaybackOwnership.ownerId && latest.sharedOutput.leaseMs > 0) {
                        onMobileOutput(latest.sharedOutput)
                    } else {
                        val claim = `in`.synthora.musicbox.services.PhonePlaybackOwnership.token
                        if (claim.isNotBlank()) {
                            if (latest.sharedOutput.belongsToPhone(`in`.synthora.musicbox.services.PhonePlaybackOwnership.ownerId, claim)) {
                                val renewed = AlexaBackendApi.phoneOutputRequest("heartbeat",
                                    `in`.synthora.musicbox.services.PhonePlaybackOwnership.ownerId, claim)
                                `in`.synthora.musicbox.services.PhonePlaybackOwnership.accept(renewed)
                            } else { onMobileOutput(latest.sharedOutput); return@collect }
                        } else `in`.synthora.musicbox.services.PhonePlaybackOwnership.claim(echo.serial.value)
                        serverPlaybackChecked = true
                        synchronizePhoneQueue()
                    }
                } catch (e: CancellationException) { throw e }
                catch (_: Exception) { _queueLoadError.value = "Connection restored, but the queue could not sync. Retry." }
            }
        }

        viewModelScope.launch {
            queueManager.alexaQueueWindow.collect { window ->
                if (window != null && signedIn && !isAlexa && !_isSwitchingOutput.value && sharedPhoneQueueReady && phoneQueueSyncJob?.isActive != true) applyAlexaWindow(window)
            }
        }
        viewModelScope.launch {
            `in`.synthora.musicbox.services.PhonePlaybackOwnership.remoteOutput.collect { output ->
                try {
                    if (output != null && signedIn && !_isSwitchingOutput.value) onMobileOutput(output)
                } catch (e: CancellationException) { throw e }
                catch (e: Exception) {
                    Log.e(TAG, "Device ownership update failed", e)
                    _messages.tryEmit("Couldn't update playback output. Retry when connected.")
                }
            }
        }
        // While the phone plays, report its song and position to the server so the shared queue
        // (and the web remote) follow it, and pick up queue edits made elsewhere.
        viewModelScope.launch {
            while (isActive) {
                delay(if (isForeground) 10_000 else 30_000)
                if (!serverPlaybackChecked || `in`.synthora.musicbox.services.PhonePlaybackOwnership.token.isBlank()) continue
                if (signedIn && !isAlexa && !_isSwitchingOutput.value && !sharedPhoneQueueReady && phoneQueueSyncJob?.isActive != true && `in`.synthora.musicbox.network.NetworkFeedback.online.value) {
                    synchronizePhoneQueue(); continue
                }
                if (!signedIn || isAlexa || _isSwitchingOutput.value || !sharedPhoneQueueReady || phoneQueueSyncJob?.isActive == true || _uiState.value.isQueueOperationInProgress || !`in`.synthora.musicbox.network.NetworkFeedback.online.value) continue
                val state = _uiState.value
                val current = state.currentTrack ?: continue
                if (current.ytVideoId.isNullOrBlank()) continue
                val claim = `in`.synthora.musicbox.services.PhonePlaybackOwnership.token
                try {
                    val snapshot = AlexaBackendApi.phoneQueueSnapshot(
                        phoneQueueCheckVersion.takeIf { phoneQueueCheckToken == claim })
                    if (claim != `in`.synthora.musicbox.services.PhonePlaybackOwnership.token || state != _uiState.value) continue
                    val output = `in`.synthora.musicbox.services.sharedPlaybackOutput(snapshot)
                    if (!output.belongsToPhone(`in`.synthora.musicbox.services.PhonePlaybackOwnership.ownerId,
                            `in`.synthora.musicbox.services.PhonePlaybackOwnership.token)) {
                        if (output.mode == "alexa") adoptRemoteAlexa(output, claim)
                        continue
                    }
                    val differs = if (snapshot.containsKey("queue")) withContext(Dispatchers.Default) {
                        snapshot.array("queue").map { it.objectOrEmpty().text("video_id") } != state.queue.map { it.ytVideoId }
                    } else false // A matching queue_version omits the unchanged queue, rather than clearing it.
                    if (claim != `in`.synthora.musicbox.services.PhonePlaybackOwnership.token || state != _uiState.value) continue
                    phoneQueueCheckToken = claim
                    phoneQueueCheckVersion = if (differs) -1 else snapshot["queue_version"]?.toString()?.toLongOrNull() ?: -1
                    if (differs) {
                        synchronizePhoneQueue()
                        continue
                    }
                    // The foreground service reports position/buffering even after the Activity closes.
                    continue
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Log.w(TAG, "Shared queue refresh failed: ${`in`.synthora.musicbox.network.networkErrorMessage(e) ?: e.message}")
                }
            }
        }

        // Observe restored state and update UI with saved queue
        viewModelScope.launch {
            combine(echo.devices, echo.serial, echo.state.map { it.sharedOutput }.distinctUntilChanged(),
                combine(_output, pendingPlayback, _isSwitchingOutput) { output, pending, switching ->
                    output.takeIf { pending?.loading != true && !switching }
                }) { devices, serial, shared, output ->
                if (output == PlaybackOutput.ALEXA) unavailableEchoSerial(devices, shared.serial.ifBlank { serial }) else null
            }.distinctUntilChanged().collect { offline ->
                if (offline != null && signedIn && isForeground) selectIdleForegroundDevice(offline)
            }
        }
        viewModelScope.launch {
            playbackManager.hasRestoredState.collect { hasState ->
                if (hasState) loadRestoredQueue()
            }
        }

        viewModelScope.launch {
            playbackManager.isPlayingFlow.collect { playing ->
                _uiState.update { it.copy(isPlaying = playing) }
            }
        }

        viewModelScope.launch {
            playbackManager.isShuffleEnabledFlow.collect { shuffleEnabled ->
                _uiState.update { it.copy(isShuffleEnabled = shuffleEnabled) }
            }
        }

        viewModelScope.launch {
            playbackManager.repeatModeFlow.collect { mode ->
                _uiState.update { it.copy(repeatMode = mode) }
            }
        }

        viewModelScope.launch {
            combine(combinedState, pendingPlayback) { state, pending -> state to pending }.collect { (state, pending) ->
                if (pending != null && !pending.loading && state.isPlaying &&
                    selectionPresented(state, pending.track.uuid, pending.index) && pendingPlayback.value == pending)
                    pendingPlayback.value = null
            }
        }

        viewModelScope.launch {
            uiState.map { it.currentTrack?.thumbnailUri }.distinctUntilChanged().collect { extractColors(it) }
        }

        // Lyrics for whatever is playing, on the phone or the Echo.
        viewModelScope.launch {
            var lyricsOutput: PlaybackOutput? = null
            var checkedRecording: String? = null
            combine(uiState.map { it.currentTrack }.distinctUntilChanged(), _output,
                `in`.synthora.musicbox.network.NetworkFeedback.online) { track,output,online -> Triple(track,output,online) }
                .collect { (track,output,online) ->
                    if (!online || lyricsOutput != output) {
                        lyricsRefreshJobs.values.toList().forEach { it.cancel() }
                        checkedRecording = null
                    }
                    lyricsOutput=output
                    if(track!=null) lyricsRefreshJobs.filterKeys { it!=track.uuid }.values.toList().forEach { it.cancel() }
                    val recording = track?.ytVideoId
                    val checkExactTiming = recording != null && recording != checkedRecording
                    if (online && track != null && track.title.isNotBlank() && track.title != "Loading…" &&
                        (checkExactTiming || !`in`.synthora.musicbox.utils.hasTimedLyrics(track.syncedLyrics))) {
                        checkedRecording = recording
                        refreshLyrics(track)
                    }
                }
        }

        // Synch UI queue with PlaybackManager source of truth
        // Resolve queue and current song from one Media3 event snapshot, never from an old index.
        viewModelScope.launch {
            playbackManager.snapshot.collectLatest { snapshot ->
                if (snapshot.currentId == null || snapshot.queueIds.isEmpty()) return@collectLatest
                if (`in`.synthora.musicbox.services.PhonePlaybackOwnership.localHandoff &&
                    snapshot.currentId != _uiState.value.currentTrack?.uuid) return@collectLatest
                val old = _uiState.value.queue.associateBy { it.uuid }
                val tracks = withContext(Dispatchers.IO) {
                    val missing = snapshot.queueIds.filter { it !in old }.chunked(500)
                        .flatMap { trackDao.getTracksByUuids(it) }.associate { it.uuid to it.toTrack() }
                    snapshot.resolveTracks(old + missing)
                }
                if (snapshot != playbackManager.snapshot.value ||
                    (`in`.synthora.musicbox.services.PhonePlaybackOwnership.localHandoff && snapshot.currentId != _uiState.value.currentTrack?.uuid)) return@collectLatest
                val previous = _uiState.value
                val state = reconcilePhonePlayback(previous, tracks, snapshot.currentId)
                _uiState.value = state
                if (previous.currentTrack?.uuid != state.currentTrack?.uuid) {
                    state.currentTrack?.let { track -> queueManager.onPlaybackAdvanced(track, tracks.size - state.queueIndex - 1) }
                }
            }
        }

    }

    val downloads = `in`.synthora.musicbox.services.DownloadRepository.get(getApplication())
    val downloadedCollections = downloads.collections
    val downloadedTracks = downloads.tracks
    val downloadProgress = downloads.progress
    fun download(track: Track) = downloads.download(track)
    fun removeDownload(track: Track) = downloads.remove(track)

    fun playDownloaded(tracks: List<Track>, index: Int) {
        if (deferUntilPlaybackTargetReady { playDownloaded(tracks, index) }) return
        if (index !in tracks.indices || _isSwitchingOutput.value) return
        launchPlayback(tracks[index], localOnly = true) {
            downloads.awaitReady()
            val available = withContext(Dispatchers.IO) {
                `in`.synthora.musicbox.services.offlinePlaybackQueue(tracks, index, downloads::localTrack)
            }
            val online = `in`.synthora.musicbox.network.NetworkFeedback.online.value
            if (online && isRemotePhone) {
                _isSwitchingOutput.value = true
                try {
                    val before = AlexaBackendApi.phoneOutputStatus()
                    val selected = `in`.synthora.musicbox.services.MobileDeviceConnection.transfer(
                        `in`.synthora.musicbox.services.PhonePlaybackOwnership.ownerId, before, echo.serial.value)
                    `in`.synthora.musicbox.services.PhonePlaybackOwnership.accept(selected)
                } finally { _isSwitchingOutput.value = false }
            } else if (online && isAlexa) echo.command("pause")
            if (!online) `in`.synthora.musicbox.services.PhonePlaybackOwnership.forget(allowOffline = true)
            setOutputPreference(PlaybackOutput.PHONE)
            updatePolling()
            phoneSetQueue(available.tracks, available.index, synchronizeQueue = online)
        }
    }

    fun startDeferredStartupWork() {
        if (hasStartedDeferredStartupWork) return
        hasStartedDeferredStartupWork = true
        // DownloadManager persists account song downloads across app upgrades.
    }

    // ---------- Account session ----------

    /**
     * Called once the web session is open: loads the Echo list and liked songs, and picks the
     * output. The first time, playback goes to the Echo when one is connected; after that the
     * last choice is kept.
     */
    fun onSignedIn() {
        JamSession.enterPlayback = {
            ++playbackRequestId
            pendingPlaybackJob?.cancel(); phoneQueueSyncJob?.cancel(); playlistBackfillJob?.cancel()
            if (isAlexa) echo.command("pause")
            else if (isRemotePhone) `in`.synthora.musicbox.services.MobileDeviceConnection.control(_remoteMobileOutput.value,"pause", buildJsonObject {put("jam_follow",true)})
            else playbackManager.pause()
            jamWasListening=false; jamAppliedEntry=""; jamAppliedQueue=-1
        }
        JamSession.previewTransport = {action ->
            val ready=jamWasListening && !isAlexa && !isRemotePhone && !_isSwitchingOutput.value &&
                !`in`.synthora.musicbox.services.PhonePlaybackOwnership.preparingSong &&
                `in`.synthora.musicbox.services.PhonePlaybackOwnership.permitsPlayback()
            if(ready) {
                if(action=="pause") playbackManager.pause()
                else if(!playbackManager.shouldResumeAfterTrackChange()) playbackManager.togglePlayPause()
            }
            ready
        }
        JamSession.exitPlayback = { snapshot, keepPlaying -> applyJamPlayback(snapshot, false, keepPlaying) }
        JamSession.applyPlayback = { snapshot, listen ->
            jamApplying.value = listen
            try { applyJamPlayback(snapshot, listen) }
            finally { jamApplying.value = false }
        }
        JamSession.outputStatus = {
            val remote=isAlexa || isRemotePhone
            val state=echo.state.value
            val audio=getApplication<Application>().getSystemService(android.content.Context.AUDIO_SERVICE) as android.media.AudioManager
            val video=if(remote)state.track?.ytVideoId else _uiState.value.currentTrack?.ytVideoId
            buildJsonObject {
                put("kind",if(isAlexa)"alexa" else "phone")
                put("target_id",if(isAlexa)"alexa:"+echo.serial.value else "phone")
                put("video_id",video.orEmpty())
                put("entry_id",if(remote)state.track?.uuid.orEmpty() else playbackManager.snapshot.value.currentId.orEmpty())
                put("seek_revision",jamSeekRevision.coerceAtLeast(0))
                put("playing",if(remote)state.playing else playbackManager.isPlayingFlow.value)
                put("processing",_isSwitchingOutput.value || jamApplying.value || if(remote)state.processing else playbackManager.isBufferingFlow.value || `in`.synthora.musicbox.services.PhonePlaybackOwnership.preparingSong)
                put("confirmed",!_isSwitchingOutput.value && !jamApplying.value && if(remote)state.confirmed else !playbackManager.isBufferingFlow.value && !`in`.synthora.musicbox.services.PhonePlaybackOwnership.preparingSong)
                put("position_ms",if(remote)state.livePosition() else playbackManager.getCurrentPosition())
                put("duration_ms",if(remote)state.durationMs else playbackManager.getDuration().coerceAtLeast(0))
                put("volume",if(remote)state.volume ?: 50 else (audio.getStreamVolume(android.media.AudioManager.STREAM_MUSIC)*100/audio.getStreamMaxVolume(android.media.AudioManager.STREAM_MUSIC).coerceAtLeast(1)))
            }
        }
        JamSession.localCorrection = { position ->
            if(JamSession.active && JamSession.state.value.listen && !isAlexa && !isRemotePhone &&
                !jamApplying.value && playbackManager.isPlayingFlow.value && !playbackManager.isBufferingFlow.value) {
                resetJamRate()
                val drift=position-playbackManager.getCurrentPosition()
                val speed=1f+(drift/5000f).coerceIn(-.02f,.02f)
                playbackManager.setJamPlaybackSpeed(speed)
                val epoch=jamRateEpoch
                jamRateCorrection=viewModelScope.launch {
                    try{delay(5000)}finally{if(epoch==jamRateEpoch)playbackManager.setJamPlaybackSpeed(1f)}
                }
            }
        }
        JamSession.outputDevices = {
            JsonArray(listOf(buildJsonObject {put("id","phone");put("name",android.os.Build.MODEL);put("kind","phone");put("active",!isAlexa && !isRemotePhone);put("online",true)})+
                echo.devices.value.filter{it.controllable}.map{device->buildJsonObject {
                    put("id","alexa:"+device.serial);put("name",device.name);put("kind","alexa");put("online",device.online)
                    put("active",isAlexa && echo.serial.value==device.serial)
                }})
        }
        JamSession.applyLocalVolume = ::setPhoneVolume
        JamSession.applyVolume = {value->
            when {isAlexa->echo.setVolume(value);isRemotePhone->setRemotePhoneVolume(value);else->setPhoneVolume(value)}
        }
        JamSession.applyOutput = { /* Physical Echo outputs are driven by the shared backend. */ }
        JamSession.outputName = { android.os.Build.MODEL }
        JamSession.refresh()
        collectionCache.clear()
        downloads.collections.value.filter { it.title.isBlank() || it.title == "Untitled" }.forEach { refreshDownloadedDetails(it.key) }
        signedIn = true
        deferredPlaybackJob?.cancel()
        playbackTargetRestoration.reset()
        `in`.synthora.musicbox.services.MobileDeviceConnection.start(getApplication(), ::onMobileOutput, ::onMobileCommand)
        serverPlaybackChecked = false
        signInJob?.cancel()
        if (!`in`.synthora.musicbox.network.NetworkFeedback.online.value) {
            // A saved remote selection cannot own playback when this app starts offline.
            `in`.synthora.musicbox.services.PhonePlaybackOwnership.forget(allowOffline = true)
            setOutputPreference(PlaybackOutput.PHONE)
            playbackTargetRestoration.clear()
            updatePolling()
            return
        }
        signInJob = viewModelScope.launch {
            val initialClaim = `in`.synthora.musicbox.services.PhonePlaybackOwnership.token
            val initialRequest = playbackRequestId
            launch { runEcho { AccountRepository.refreshLiked() } }
            try { restorePlaybackTarget() }
            catch (e: CancellationException) { throw e }
            catch (e: BackendAuthException) { _signedOut.tryEmit(Unit); return@launch }
            catch (_: Exception) { /* A Play tap retries reconciliation after a transient failure. */ }
            val hasEcho = try {
                echo.loadDevices()
            } catch (e: CancellationException) {
                throw e
            } catch (e: BackendAuthException) {
                _signedOut.tryEmit(Unit)
                return@launch
            } catch (e: Exception) {
                Log.w(TAG, "Echo list failed: ${`in`.synthora.musicbox.network.networkErrorMessage(e) ?: e.message}")
                false
            }
            if (!outputChosen) setOutputPreference(if (hasEcho) PlaybackOutput.ALEXA else PlaybackOutput.PHONE)
            val latest = echo.state.value.sharedOutput
            if (initialRequest == playbackRequestId && initialClaim == `in`.synthora.musicbox.services.PhonePlaybackOwnership.token && latest.mode == "alexa" && echo.state.value.track != null && echo.devices.value.any { it.online && it.serial == latest.serial }) {
                adoptRemoteAlexa(latest)
            } else if (initialRequest == playbackRequestId && initialClaim == `in`.synthora.musicbox.services.PhonePlaybackOwnership.token && latest.mode == "phone") {
                `in`.synthora.musicbox.services.PhonePlaybackOwnership.restoreIfCurrent(latest)
            }
            serverPlaybackChecked = true
            if (isForeground) selectIdleForegroundDevice()
            updatePolling()
        }
    }

    fun onSignedOut() {
        sleepTimerRequest?.cancel()
        playbackManager.cancelSleepTimer()
        sleepTimerServerBacked = false
        JamSession.clear()
        `in`.synthora.musicbox.services.PhonePlaybackOwnership.jamPlayback=false
        jamOriginalOutput=null
        jamWasListening=false
        deferredPlaybackJob?.cancel()
        playbackTargetRestoration.clear()
        skipLoadingJob?.cancel()
        remoteTransportJob?.cancel()
        remoteTransportPreview.value = null
        transportLoading.value = false
        `in`.synthora.musicbox.services.MobileDeviceConnection.stop()
        collectionCache.clear()
        serverPlaybackChecked = false
        `in`.synthora.musicbox.services.PhonePlaybackOwnership.forget()
        phoneQueueSyncJob?.cancel()
        playlistBackfillJob?.cancel()
        ++playbackRequestId
        pendingPlaybackJob?.cancel()
        pendingPlayback.value = null
        signedIn = false
        outputSwitchRequests.clearPending()
        `in`.synthora.musicbox.services.RemotePlaybackService.stop(getApplication())
        signInJob?.cancel()
        `in`.synthora.musicbox.services.PlaybackCoordinator.clear(getApplication())
        AccountRepository.clear()
        playbackManager.pause()
    }

    /** The app moved to the foreground or background: poll the Echo every 3 s or 10 s. */
    fun setForeground(foreground: Boolean) {
        isForeground = foreground
        `in`.synthora.musicbox.services.MobileDeviceConnection.updateForeground(foreground)
        if (foreground) settingsPrefs.edit { putBoolean("remote_controls_dismissed", false) }
        if (foreground && signedIn && serverPlaybackChecked && !JamSession.active) viewModelScope.launch {
            try {
                val claim = `in`.synthora.musicbox.services.PhonePlaybackOwnership.token
                val requestId = playbackRequestId
                selectIdleForegroundDevice()
                val latest = AlexaBackendApi.phoneOutputStatus()
                if (requestId == playbackRequestId && latest.mode == "alexa") adoptRemoteAlexa(latest, claim)
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) { /* Retain the existing output while offline. */ }
        }
        updatePolling()
    }

    private var idlePhoneSelection = false
    private suspend fun selectIdleForegroundDevice(offlineAlexa: String? = null) {
        if (JamSession.active) return
        if (!isForeground || !signedIn || _isSwitchingOutput.value || pendingPlayback.value?.loading == true || (_output.value == PlaybackOutput.PHONE && playbackManager.shouldResumeAfterTrackChange())) return
        val request = playbackRequestId
        `in`.synthora.musicbox.services.PhonePlaybackOwnership.localHandoff = true
        try {
            val selected = withTimeout(6_000) { `in`.synthora.musicbox.services.MobileDeviceConnection.selectForegroundDefault(
                offlineAlexa ?: if (isAlexa || echo.state.value.sharedOutput.mode == "alexa")
                    unavailableEchoSerial(echo.devices.value, echo.state.value.sharedOutput.serial.ifBlank { echo.serial.value }) else null) } ?: return
            if (request != playbackRequestId || !isForeground) return
            `in`.synthora.musicbox.services.PhonePlaybackOwnership.accept(selected)
            // Restore only metadata. Audio preparation waits for an explicit play action.
            if (_output.value != PlaybackOutput.PHONE) {
                `in`.synthora.musicbox.services.PlaybackService.discardIdlePhoneQueue()
                queueManager.clearQueue()
                playbackManager.release()
                selected.nowPlaying?.let { snapshot ->
                    val state = `in`.synthora.musicbox.services.parseEchoSnapshot(snapshot, android.os.SystemClock.elapsedRealtime(), null, false)
                    _uiState.value = MusicUiState(currentTrack = state.track, queue = state.queue,
                        queueIndex = state.index, position = state.livePosition(), duration = state.durationMs)
                }
                idlePhoneSelection = true
            }
            setOutputPreference(PlaybackOutput.PHONE)
            sharedPhoneQueueReady = true
            updatePolling()
        } catch (_: kotlinx.coroutines.TimeoutCancellationException) { /* Retry on the next foreground visit. */ }
        catch (e: CancellationException) { throw e }
        catch (_: Exception) { /* Keep the existing selection when offline or on older servers. */ }
        finally { `in`.synthora.musicbox.services.PhonePlaybackOwnership.localHandoff = false }
    }

    private suspend fun adoptRemoteAlexa(output: `in`.synthora.musicbox.services.SharedPlaybackOutput, expectedClaim: String? = null) {
        if (JamSession.active) return
        if (_isSwitchingOutput.value) return
        unavailableEchoSerial(echo.devices.value, output.serial.ifBlank { echo.serial.value })?.let { offline ->
            selectIdleForegroundDevice(offline)
            return
        }
        // Unknown/removed devices are not a valid renderer either. Discovery or the
        // next foreground reconciliation can restore an online selection.
        if (echo.devices.value.none { it.online && (output.serial.isBlank() || it.serial == output.serial) }) return
        if (expectedClaim != null && expectedClaim != `in`.synthora.musicbox.services.PhonePlaybackOwnership.token) return
        phoneQueueSyncJob?.cancel()
        playlistBackfillJob?.cancel()
        ++playbackRequestId
        pendingPlaybackJob?.cancel()
        pendingPlayback.value = null
        playbackManager.pause()
        sharedPhoneQueueReady = false
        if (`in`.synthora.musicbox.services.PhonePlaybackOwnership.token.isNotBlank()) {
            try { `in`.synthora.musicbox.services.PhonePlaybackOwnership.releaseTo(output) }
            catch (e: CancellationException) { throw e }
            catch (_: Exception) { /* Phone is already paused; the server lease will expire. */ }
        }
        if (`in`.synthora.musicbox.services.PhonePlaybackOwnership.token.isNotBlank()) return
        if (output.serial.isNotBlank()) echo.select(output.serial, refreshAfter = false)
        setOutputPreference(PlaybackOutput.ALEXA)
        echo.refresh(force = true, stateOnly = true)
        updatePolling()
    }

    private fun updatePolling() {
        if (signedIn && isRemotePhone) {
            // Presence already refreshes the remote phone cursor; avoid a duplicate poller.
            `in`.synthora.musicbox.services.PlaybackCoordinator.observe(getApplication(), "ui", false)
            `in`.synthora.musicbox.services.RemotePlaybackService.start(getApplication(), echo.state.value, isForeground)
        } else if (signedIn && isAlexa && echo.serial.value.isNotBlank()) {
            `in`.synthora.musicbox.services.PlaybackCoordinator.observe(getApplication(), "ui", isForeground, isForeground)
            `in`.synthora.musicbox.services.RemotePlaybackService.start(getApplication(), echo.state.value, isForeground)
        } else {
            `in`.synthora.musicbox.services.PlaybackCoordinator.observe(getApplication(), "ui", false)
            `in`.synthora.musicbox.services.RemotePlaybackService.stop(getApplication())
        }
    }

    private fun setOutputPreference(output: PlaybackOutput) {
        _output.value = output
        settingsPrefs.edit { putString(KEY_OUTPUT, output.name) }
    }

    private val _refreshingDevices = MutableStateFlow(false)
    val refreshingDevices = _refreshingDevices.asStateFlow()
    fun refreshDevices() {
        if(_refreshingDevices.value)return
        _refreshingDevices.value=true
        viewModelScope.launch {
            try {runEcho { echo.loadDevices() };updatePolling()}
            finally {_refreshingDevices.value=false}
        }
    }

    private fun remoteControl(action: String, payload: JsonObject = buildJsonObject {}, requestedTrack: Track? = null, queueIndex: Int? = null) {
        if (requestedTrack != null) {
            launchPlayback(requestedTrack, queueIndex = queueIndex) {
                `in`.synthora.musicbox.services.MobileDeviceConnection.control(_remoteMobileOutput.value, action, payload)
            }
            return
        }
        if (action in setOf("play", "pause", "seek")) { optimisticRemoteTransport(action, payload); return }
        viewModelScope.launch { runEcho {
            `in`.synthora.musicbox.services.MobileDeviceConnection.control(_remoteMobileOutput.value, action, payload)
        } }
    }

    /** Preview locally, then verify receiver state without letting stale polls undo the tap. */
    private fun optimisticRemoteTransport(action: String, payload: JsonObject = buildJsonObject {}) {
        val target = _remoteMobileOutput.value
        if (target.owner.isBlank() || target.handoffPending) {
            _messages.tryEmit("The selected device is unavailable. Choose an online device.")
            return
        }
        val now = android.os.SystemClock.elapsedRealtime()
        val initial = remoteTransportPreview.value?.takeIf { it.owner == target.owner }
            ?.present(uiState.value.copy(position = currentPlaybackProgress().positionMs), now)
            ?: uiState.value.copy(position = currentPlaybackProgress().positionMs)
        val preview = `in`.synthora.musicbox.services.remoteTransportPreview(target.owner, action, initial, now,
            payload["position_ms"]?.toString()?.toLongOrNull()).copy(baselineRevision = echo.state.value.playbackRevision, baselineEpoch = echo.state.value.sharedOutput.epoch)
        val sequence = ++remoteTransportSequence
        remoteTransportJob?.cancel()
        remoteTransportPreview.value = preview
        remoteTransportJob = viewModelScope.launch {
            val delayedFeedback = launch {
                delay(900)
                if (sequence == remoteTransportSequence) remoteTransportPreview.update { it?.copy(waiting = true) }
            }
            suspend fun send(retry: Boolean, receiver: `in`.synthora.musicbox.services.SharedPlaybackOutput = target) {
                remoteTransportMutex.withLock {
                    if (sequence != remoteTransportSequence || !isRemotePhone || _remoteMobileOutput.value.owner != target.owner)
                        throw CancellationException("Remote target changed")
                    if (action == "play" && !retry) {
                        `in`.synthora.musicbox.services.PhonePlaybackOwnership.localHandoff = true
                        try {
                            val selected = `in`.synthora.musicbox.services.MobileDeviceConnection.resume(target)
                            if (selected != null) startTransferredPhone(selected, playOverride = true)
                        } finally { `in`.synthora.musicbox.services.PhonePlaybackOwnership.localHandoff = false }
                    } else `in`.synthora.musicbox.services.MobileDeviceConnection.control(receiver, action, payload)
                }
            }
            try {
                kotlinx.coroutines.withTimeout(12_000) {
                    send(false)
                    var retried = false
                    while (isRemotePhone && _remoteMobileOutput.value.owner == target.owner) {
                        try { echo.refreshSharedPhone() }
                        catch (e: CancellationException) { throw e }
                        catch (e: BackendAuthException) { throw e }
                        catch (_: Exception) { /* A temporary polling failure must not erase the intent. */ }
                        val snapshot = echo.state.value
                        val currentTime = android.os.SystemClock.elapsedRealtime()
                        // The next item can differ under shuffle/radio. Accept the receiver's
                        // settled transition rather than forcing our predicted row back on it.
                        val changed = action in setOf("next", "previous") && snapshot.confirmed && !snapshot.processing &&
                            snapshot.sharedOutput.mode == "phone" && !snapshot.sharedOutput.handoffPending &&
                            snapshot.sharedOutput.owner == target.owner && snapshot.playing == preview.playing &&
                            (preview.baselineRevision < 0 || snapshot.playbackRevision < 0 ||
                                (preview.baselineEpoch.isNotBlank() && snapshot.sharedOutput.epoch != preview.baselineEpoch) ||
                                snapshot.playbackRevision > preview.baselineRevision) &&
                            (snapshot.index != initial.queueIndex || snapshot.track?.ytVideoId != initial.currentTrack?.ytVideoId)
                        if (preview.matches(snapshot, currentTime) || changed) {
                            // The shared snapshot and its presented StateFlow are collected
                            // separately. Keep the preview until presentation catches up,
                            // otherwise clearing it can briefly reveal the previous status.
                            combinedState.first { presented ->
                                presented.isPlaying == snapshot.playing && presented.queueIndex == snapshot.index &&
                                    presented.currentTrack?.ytVideoId == snapshot.track?.ytVideoId &&
                                    kotlin.math.abs(presented.position - snapshot.livePosition()) <= 2_000
                            }
                            break
                        }
                        if (!retried && currentTime - now >= 3_000 && action in setOf("play", "pause", "seek")) {
                            if (action == "seek" && snapshot.track?.ytVideoId != preview.track?.ytVideoId)
                                throw IllegalStateException("The song changed before the seek was confirmed. Try again on the current song.")
                            send(true, snapshot.sharedOutput); retried = true
                        }
                        delay(750)
                    }
                }
                if (sequence == remoteTransportSequence) remoteTransportPreview.value = null
            } catch (e: CancellationException) {
                if (e !is kotlinx.coroutines.TimeoutCancellationException) throw e
                if (sequence == remoteTransportSequence) {
                    val message = "The playback device did not confirm $action. Check its connection and try again."
                    remoteTransportPreview.value = preview.copy(error = message)
                    _messages.tryEmit(message)
                }
            } catch (e: BackendAuthException) {
                if (sequence == remoteTransportSequence) remoteTransportPreview.value = null
                _signedOut.tryEmit(Unit)
            } catch (e: Exception) {
                if (sequence == remoteTransportSequence) {
                    val message = `in`.synthora.musicbox.network.networkErrorMessage(e) ?: e.message ?: "Couldn't control the playback device"
                    remoteTransportPreview.value = preview.copy(error = message)
                    _messages.tryEmit(message)
                }
            } finally {
                delayedFeedback.cancel()
                if (sequence == remoteTransportSequence && remoteTransportPreview.value?.error != null) {
                    // A late acknowledgement heals the error using the normal shared connection.
                    viewModelScope.launch {
                        val acknowledged = kotlinx.coroutines.withTimeoutOrNull(20_000) {
                            echo.state.first { preview.matches(it, android.os.SystemClock.elapsedRealtime()) }
                        }
                        if (acknowledged != null && sequence == remoteTransportSequence) remoteTransportPreview.value = null
                    }
                }
                if (sequence == remoteTransportSequence && (!isRemotePhone || _remoteMobileOutput.value.owner != target.owner))
                    remoteTransportPreview.value = null
            }
        }
    }

    /** Select another online phone without starting the same song on this phone. */
    fun switchToMobile(deviceId: String) {
        deferredPlaybackJob?.cancel()
        ++remoteTransportSequence
        remoteTransportJob?.cancel()
        remoteTransportPreview.value = null
        if (deviceId == `in`.synthora.musicbox.services.PhonePlaybackOwnership.ownerId) { switchOutput(null); return }
        if (_isSwitchingOutput.value) { outputSwitchRequests.request("mobile:$deviceId"); return }
        outputSwitchRequests.request("mobile:$deviceId")
        _isSwitchingOutput.value = true
        ++playbackRequestId
        pendingPlaybackJob?.cancel()
        pendingPlayback.value = null
        playlistBackfillJob?.cancel()
        viewModelScope.launch {
            try {
                JamSession.beginOutputSwitch()
                val before = AlexaBackendApi.phoneOutputStatus()
                val latest = `in`.synthora.musicbox.services.MobileDeviceConnection.transfer(deviceId, before, echo.serial.value)
                _remoteMobileOutput.value = latest
                setOutputPreference(PlaybackOutput.REMOTE_PHONE)
                if (latest.nowPlaying != null) echo.applySharedSnapshot(latest.nowPlaying)
                else echo.refreshSharedPhone() // Older servers omit the handoff snapshot.
                updatePolling()
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) { _messages.tryEmit(`in`.synthora.musicbox.network.networkErrorMessage(e) ?: e.message ?: "Couldn't switch devices") }
            finally {
                _isSwitchingOutput.value = false
                JamSession.endOutputSwitch()
                val next = outputSwitchRequests.finish()
                if (signedIn && next != null) switchOutput(next.serial)
            }
        }
    }

    private suspend fun moveRemotePhoneToThisPhone() {
        // Connect the silent local renderer while the source is still playing.
        playbackManager.initialize()
        val before = AlexaBackendApi.phoneOutputStatus()
        val transferred = `in`.synthora.musicbox.services.MobileDeviceConnection.transfer(`in`.synthora.musicbox.services.PhonePlaybackOwnership.ownerId, before, echo.serial.value)
        startTransferredPhone(transferred)
    }

    private suspend fun startTransferredPhone(output: `in`.synthora.musicbox.services.SharedPlaybackOutput, playOverride: Boolean? = null) {
        if (output.handoffPending || output.owner != `in`.synthora.musicbox.services.PhonePlaybackOwnership.ownerId) return
        _artworkHandoff.update { it + 1 }
        val snapshot = `in`.synthora.musicbox.services.PlaybackDiagnostics.measure(`in`.synthora.musicbox.services.PlaybackDiagnostics.Stage.HANDOFF_STATE) {
            output.nowPlaying ?: AlexaBackendApi.phoneQueueSnapshot()
        }
        val state = withContext(Dispatchers.Default) {
            `in`.synthora.musicbox.services.parseEchoSnapshot(snapshot, android.os.SystemClock.elapsedRealtime(), null, false)
        }
        val track = state.track ?: run { `in`.synthora.musicbox.services.PhonePlaybackOwnership.accept(output); setOutputPreference(PlaybackOutput.PHONE); return }
        val queue = state.queue.ifEmpty { listOf(track) }
        val index = state.index.takeIf { it in queue.indices } ?: 0
        `in`.synthora.musicbox.services.PhonePlaybackOwnership.localHandoff = true
        try {
            `in`.synthora.musicbox.services.PhonePlaybackOwnership.accept(output)
            _uiState.update { it.copy(currentTrack = track, queue = queue, queueIndex = index,
                position = state.positionMs, duration = state.durationMs, isPlaying = false, isLoading = true) }
            setOutputPreference(PlaybackOutput.PHONE)
            // Freeze remote clocks while the destination prepares, without delaying
            // its audio connection on a queue request. The ready report follows this
            // write, so a delayed buffering report cannot overwrite ready playback.
            val preparationReport = viewModelScope.launch {
                try {
                    withTimeoutOrNull(1_500) {
                        AlexaBackendApi.updateQueue("current", requireNotNull(track.ytVideoId), emptyList(),
                            playing = playOverride ?: state.playing, positionMs = state.positionMs,
                            queueIndex = index, buffering = true, expectedToken = output.token,
                            currentEntryId = queue[index].uuid)
                    }
                } catch (e: CancellationException) { throw e }
                catch (_: Exception) { /* The service retries its actual cursor. */ }
            }
            coroutineScope {
                // Stream resolution may outlive the initial transfer lease before a service exists.
                val renewal = launch {
                    while (isActive) {
                        // Renew immediately while media is preparing: the transfer
                        // response may already have spent part of its lease in flight.
                        try {
                            val current = withTimeout(3_000) { AlexaBackendApi.phoneOutputRequest("heartbeat", `in`.synthora.musicbox.services.PhonePlaybackOwnership.ownerId, output.token) }
                            if (!current.belongsToPhone(`in`.synthora.musicbox.services.PhonePlaybackOwnership.ownerId, output.token)) break
                            `in`.synthora.musicbox.services.PhonePlaybackOwnership.accept(current)
                        } catch (_: kotlinx.coroutines.TimeoutCancellationException) { /* Retry while preparing. */ }
                        catch (e: CancellationException) { throw e }
                        catch (_: Exception) { /* The bounded lease still prevents two outputs. */ }
                        delay(2_000)
                    }
                }
                try {
                    phoneSetQueue(queue, index, state.positionMs, play = playOverride ?: state.playing, synchronizeQueue = false)
                    // phoneSetQueue waits for this exact selected item to be READY;
                    // retain the foreground/ownership guards until it returns.
                } finally { renewal.cancel() }

            }
            viewModelScope.launch {
                preparationReport.join()
                if (!`in`.synthora.musicbox.services.PhonePlaybackOwnership.permitsPlayback(output.token) ||
                    playbackManager.snapshot.value.currentId != _uiState.value.currentTrack?.uuid) return@launch
                val current = _uiState.value.currentTrack ?: return@launch
                try {
                    withTimeoutOrNull(1_500) {
                        AlexaBackendApi.updateQueue("current", requireNotNull(current.ytVideoId), emptyList(),
                            playing = playbackManager.shouldResumeAfterTrackChange(), positionMs = playbackManager.getCurrentPosition(),
                            queueIndex = _uiState.value.queueIndex, buffering = playbackManager.isBufferingFlow.value,
                            expectedToken = output.token, currentEntryId = current.uuid)
                    }
                } catch (e: CancellationException) { throw e }
                catch (_: Exception) { /* Periodic cursor reporting recovers. */ }
            }
            updatePolling()
        } finally {
            `in`.synthora.musicbox.services.PhonePlaybackOwnership.localHandoff = false
            `in`.synthora.musicbox.services.PlaybackService.finishPhoneNotificationHandoff()
            updatePolling()
        }
    }

    private var remotePhoneRefreshJob: Job? = null
    private val remoteStateRefresh = `in`.synthora.musicbox.services.RemoteStateRefresh()
    private suspend fun onMobileOutput(output: `in`.synthora.musicbox.services.SharedPlaybackOutput) {
        if (JamSession.active) {
            if(output.handoffPending && `in`.synthora.musicbox.services.PhonePlaybackOwnership.jamPlayback) `in`.synthora.musicbox.services.PhonePlaybackOwnership.releaseTo(output,playing=false)
            return
        }
        if (!signedIn) return
        val ownId = `in`.synthora.musicbox.services.PhonePlaybackOwnership.ownerId
        val claim = `in`.synthora.musicbox.services.PhonePlaybackOwnership.token
        if (claim.isNotBlank() && (output.mode != "phone" || output.owner != ownId)) {
            // Do not wait for the foreground service's next heartbeat to silence the source.
            val stopped = `in`.synthora.musicbox.services.PlaybackService.pausePhoneForHandoff()
            `in`.synthora.musicbox.services.PhonePlaybackOwnership.releaseTo(output, stopped.second, stopped.first)
        }
        // A superseded preparation must release ownership immediately, while a
        // current local preparation still keeps its queue protected.
        if (`in`.synthora.musicbox.services.PhonePlaybackOwnership.localHandoff || _isSwitchingOutput.value) return
        if (output.mode == "phone" && !output.handoffPending &&
            (output.owner.isBlank() || (output.owner == ownId && !playbackTargetRestoration.ready))) {
            // An unowned phone output is local idle state, never a remote target.
            // Reopening restores metadata/valid ownership without resuming a closed task.
            `in`.synthora.musicbox.services.PhonePlaybackOwnership.restoreIfCurrent(output)
            _remoteMobileOutput.value = `in`.synthora.musicbox.services.SharedPlaybackOutput()
            setOutputPreference(PlaybackOutput.PHONE)
            if (!playbackManager.shouldResumeAfterTrackChange()) idlePhoneSelection = true
            if (_uiState.value.currentTrack == null) output.nowPlaying?.let { snapshot ->
                val state = `in`.synthora.musicbox.services.parseEchoSnapshot(snapshot, android.os.SystemClock.elapsedRealtime(), null, false)
                _uiState.update { it.copy(currentTrack = state.track, queue = state.queue, queueIndex = state.index,
                    position = state.livePosition(), duration = state.durationMs) }
            }
            updatePolling()
        } else if (output.mode == "phone" && output.owner == ownId && !output.handoffPending) {
            setOutputPreference(PlaybackOutput.PHONE)
            if (claim != output.token) {
                if (`in`.synthora.musicbox.services.PhonePlaybackOwnership.dismissed(output)) {
                    // Renew control of the idle output, without treating a closed
                    // task's old lease as an instruction to start its saved queue.
                    `in`.synthora.musicbox.services.PhonePlaybackOwnership.accept(output)
                    idlePhoneSelection = true
                    setOutputPreference(PlaybackOutput.PHONE)
                    return
                }
                _isSwitchingOutput.value = true
                viewModelScope.launch {
                    try { startTransferredPhone(output) }
                    catch (e: CancellationException) { throw e }
                    catch (e: Exception) { _messages.tryEmit(e.message ?: "Couldn't start playback on this device") }
                    finally { _isSwitchingOutput.value = false }
                }
            }
        } else if (output.isRemotePhoneOutput(ownId)) {
            // A downloaded track may have continued without a token while offline.
            // On reconnection it must stop before following another phone's ownership.
            playbackManager.pause()
            `in`.synthora.musicbox.services.PhonePlaybackOwnership.forget()
            phoneQueueSyncJob?.cancel()
            playlistBackfillJob?.cancel()
            _remoteMobileOutput.value = output
            setOutputPreference(PlaybackOutput.REMOTE_PHONE)
            echo.phoneDisconnected(output)
            if (remotePhoneRefreshJob?.isActive != true && remoteStateRefresh.needed(output, android.os.SystemClock.elapsedRealtime()))
                remotePhoneRefreshJob = viewModelScope.launch {
                    runEcho {
                        echo.refreshSharedPhone()
                        remoteStateRefresh.completed(output, android.os.SystemClock.elapsedRealtime())
                    }
                }
            updatePolling()
        } else if (`in`.synthora.musicbox.services.shouldFollowAlexa(output, echo.serial.value, isAlexa)) adoptRemoteAlexa(output)
    }

    private suspend fun onMobileCommand(action: String, payload: JsonObject) {
        if (isAlexa || isRemotePhone) return
        if (payload.flag("jam_follow")) {
            when(action) {
                "pause" -> playbackManager.pause()
                "play" -> if(!playbackManager.shouldResumeAfterTrackChange()) playbackManager.togglePlayPause()
                "seek" -> playbackManager.seekTo(payload.number("position_ms"))
            }
            return
        }
        if (action == "queue" && payload["jam_snapshot"] is JsonObject) {
            val room=`in`.synthora.musicbox.services.parseEchoSnapshot(payload["jam_snapshot"].objectOrEmpty(), android.os.SystemClock.elapsedRealtime(), null, false)
            if(room.index in room.queue.indices) phoneSetQueue(room.queue, room.index, room.positionMs, room.playing, deferRadioSeed=true)
            return
        }
        fun tracks(): List<Track> = if (payload["tracks"] != null) kotlinx.serialization.json.Json.decodeFromJsonElement(
            kotlinx.serialization.builtins.ListSerializer(Track.serializer()), requireNotNull(payload["tracks"]))
            else (payload["queue_items"] as? JsonArray)?.map { BrowseParser.item(it.objectOrEmpty()).toTrack() }
                ?: listOfNotNull(payload.takeIf { it.text("video_id").isNotBlank() }?.let { BrowseParser.item(it).toTrack() })
        when (action) {
            "volume" -> setPhoneVolume(payload.number("value").toInt())
            "play" -> if (!playbackManager.shouldResumeAfterTrackChange()) togglePlayPause()
            "pause" -> playbackManager.pause()
            "next" -> skipToNext()
            "previous" -> skipToPrevious()
            "seek" -> seekTo(payload.number("position_ms").coerceAtLeast(0))
            "shuffle" -> toggleShuffle()
            "repeat" -> toggleRepeat()
            "tool" -> runCatching { QueueTool.valueOf(payload.text("tool")) }.getOrNull()?.let(::applyQueueTool)
            "song" -> when {
                payload["track"] != null -> startRadio(kotlinx.serialization.json.Json.decodeFromJsonElement(Track.serializer(), requireNotNull(payload["track"])))
                payload.text("video_id").isNotBlank() -> startRadio(BrowseParser.item(payload).toTrack())
                else -> {
                    val query = payload.text("query")
                    val link = `in`.synthora.musicbox.network.youtubeLink(query)
                    if (link != null) playYoutubeLink(link)
                    else {
                        val result = Backend.get("/alexa/search/", mapOf("q" to query)).objectOrEmpty()
                        val song = (result.array("songs") + result.array("all")).map { BrowseParser.item(it.objectOrEmpty()) }
                            .firstOrNull { it.videoId.isNotBlank() } ?: error("No playable songs found")
                        startRadio(song.toTrack())
                    }
                }
            }
            "next_items", "append" -> {
                if (payload.text("playlist_id").isNotBlank()) queueCollection(BrowseParser.item(buildJsonObject { put("playlistId", payload.text("playlist_id")) }), next = action == "next_items")
                else if (action == "next_items") addNext(tracks()) else addToQueue(tracks())
            }
            "remove" -> {
                val id = payload.text("id")
                val rows = _uiState.value.queue
                val indexed = payload["index"]?.let { rows.getOrNull(payload.number("index").toInt()) }
                val target = indexed?.takeIf { it.uuid == id || it.ytVideoId == id }
                    ?: rows.firstOrNull { it.uuid == id || it.ytVideoId == id }
                target?.let { removeFromQueue(it.uuid) }
            }
            "reorder" -> moveInQueue(payload.number("from").toInt(), payload.number("to").toInt())
            "queue" -> when {
                payload["collection"] != null -> playCollection(BrowseParser.item(payload["collection"].objectOrEmpty(), payload.text("kind")), payload.flag("shuffle"))
                payload["queue_index"] != null -> _uiState.value.queue.getOrNull(payload.number("queue_index").toInt())?.let(::playTrackFromQueue)
                payload.text("playlist_id").isNotBlank() -> {
                    val video = payload.text("target_video_id", "video_id")
                    if (video.isNotBlank() && !payload.flag("shuffle")) {
                        val metadata = Backend.get("/api/track/$video/metadata").objectOrEmpty()
                        val selected = BrowseParser.item(JsonObject(metadata + mapOf("video_id" to JsonPrimitive(video)))).toTrack()
                        playPlaylist(payload.text("playlist_id"), listOf(selected), 0)
                    } else if (payload["tracks"] != null && !payload.flag("shuffle")) {
                        val items = tracks()
                        val index = payload.number("index").toInt()
                        if (index in items.indices) playPlaylist(payload.text("playlist_id"), items, index)
                    } else playCollection(BrowseParser.item(buildJsonObject { put("playlistId", payload.text("playlist_id")); put("title", "Playlist") }), payload.flag("shuffle"))
                }
                else -> {
                    val items = tracks()
                    val index = if (payload["start_index"] != null) payload.number("start_index").toInt() else payload.number("index").toInt()
                    val ordered = if (payload.flag("shuffle")) items.shuffled() else items
                    if (ordered.isNotEmpty()) setQueue(ordered, if (payload.flag("shuffle")) 0 else index.coerceIn(ordered.indices))
                }
            }
        }
    }

    // ---------- Output switching ----------

    /**
     * Play on [serial] (an Echo) or, when null, on this phone. The current queue, song, position
     * and play/pause state move with it.
     */
    fun switchOutput(serial: String?) {
        deferredPlaybackJob?.cancel()
        ++remoteTransportSequence
        remoteTransportJob?.cancel()
        remoteTransportPreview.value = null
        if (serial?.startsWith("mobile:") == true) { switchToMobile(serial.removePrefix("mobile:")); return }
        if (_isSwitchingOutput.value) {
            outputSwitchRequests.request(serial)
            return
        }
        val toPhone = serial == null
        if (toPhone && !isAlexa && !isRemotePhone) return
        if (!toPhone && isAlexa && serial == echo.serial.value) return
        phoneQueueSyncJob?.cancel()
        playlistBackfillJob?.cancel()
        ++playbackRequestId
        pendingPlaybackJob?.cancel()
        pendingPlayback.value = null
        outputSwitchRequests.request(serial)
        _isSwitchingOutput.value = true
        viewModelScope.launch {
            try {
                JamSession.beginOutputSwitch()
                when {
                    toPhone && isRemotePhone -> moveRemotePhoneToThisPhone()
                    toPhone -> moveEchoToPhone()
                    isRemotePhone -> { echo.select(requireNotNull(serial)); echo.command("play"); setOutputPreference(PlaybackOutput.ALEXA); updatePolling() }
                    isAlexa -> {
                        // Echo to another Echo: start the same queue there.
                        val from = echo.state.value
                        val sourceSerial = echo.serial.value
                        if (from.track == null) {
                            echo.select(serial!!, refreshAfter = false)
                            echo.refresh(force = true)
                        } else {
                            transferPlayback(
                                pauseSource = { if (from.playing) echo.command("pause", refreshAfter = false, nativeHandoffPause = true) },
                                startTarget = {
                                    echo.select(serial!!, refreshAfter = false)
                                    moveQueueToEcho(from.queue, from.index, from.track, from.livePosition(), from.playing)
                                },
                                restoreSource = {
                                    echo.select(sourceSerial)
                                    if (from.playing) echo.command("play")
                                },
                                stopTarget = { echo.command("pause") },
                                commit = { updatePolling() }
                            )
                        }
                    }
                    else -> {
                        echo.select(serial!!, refreshAfter = false)
                        movePhoneToEcho()
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: BackendAuthException) {
                _signedOut.tryEmit(Unit)
            } catch (e: Exception) {
                Log.e(TAG, "Output switch failed: ${`in`.synthora.musicbox.network.networkErrorMessage(e) ?: e.message}", e)
                _messages.tryEmit(e.message ?: "Couldn't switch playback")
            } finally {
                _isSwitchingOutput.value = false
                JamSession.endOutputSwitch()
                if (!isAlexa && !sharedPhoneQueueReady) synchronizePhoneQueue()
                val next = outputSwitchRequests.finish()
                if (signedIn && next != null) switchOutput(next.serial)
            }
        }
    }

    private suspend fun moveEchoToPhone() {
        // Binding Media3 need not wait for Amazon to finish pausing the Echo.
        playbackManager.initialize()
        var wasPlaying = echo.state.value.playing
        var claim: `in`.synthora.musicbox.services.SharedPlaybackOutput? = null
        `in`.synthora.musicbox.services.PhonePlaybackOwnership.localHandoff = true
        try { transferPlayback(
            pauseSource = { },
            startTarget = {
                // One authoritative response contains the stopped cursor and current queue.
                // No preliminary Echo poll or second queue fetch is needed, even after voice changes.
                val claimed = AlexaBackendApi.phoneOutputRequest("claim", `in`.synthora.musicbox.services.PhonePlaybackOwnership.ownerId,
                    serial = echo.serial.value, includeState = true)
                claim = claimed
                wasPlaying = claimed.nowPlaying?.flag("playing") ?: wasPlaying
                startTransferredPhone(claimed, playOverride = if (claimed.nowPlaying == null) wasPlaying else null)
            },
            restoreSource = {
                val current = AlexaBackendApi.phoneOutputStatus()
                val owned = claim
                if (wasPlaying && owned != null && current.belongsToPhone(`in`.synthora.musicbox.services.PhonePlaybackOwnership.ownerId, owned.token))
                    echo.command("play", expectedPhoneToken = owned.token)
            },
            stopTarget = { playbackManager.pause() },
            commit = { setOutputPreference(PlaybackOutput.PHONE); updatePolling() }
        ) } finally { `in`.synthora.musicbox.services.PhonePlaybackOwnership.localHandoff = false }
    }

    private suspend fun movePhoneToEcho() {
        val phone = _uiState.value
        var wasPlaying = playbackManager.shouldResumeAfterTrackChange()
        var position = playbackManager.getCurrentPosition()
        val track = phone.currentTrack
        if (track == null) {
            echo.refresh(force = true)
            setOutputPreference(PlaybackOutput.ALEXA)
            updatePolling()
            return
        }
        val originalClaim = `in`.synthora.musicbox.services.PhonePlaybackOwnership.token
        `in`.synthora.musicbox.services.PhonePlaybackOwnership.localHandoff = true
        try { transferPlayback(
            pauseSource = {
                if (originalClaim.isNotBlank() && !`in`.synthora.musicbox.services.PhonePlaybackOwnership.permitsPlayback(originalClaim)) {
                    val renewed = withTimeout(5_000) { AlexaBackendApi.phoneOutputRequest("heartbeat",
                        `in`.synthora.musicbox.services.PhonePlaybackOwnership.ownerId, originalClaim) }
                    check(renewed.belongsToPhone(`in`.synthora.musicbox.services.PhonePlaybackOwnership.ownerId, originalClaim)) {
                        "Playback moved to another device. Refresh and try again."
                    }
                    `in`.synthora.musicbox.services.PhonePlaybackOwnership.accept(renewed)
                }
                val snapshot = `in`.synthora.musicbox.services.PlaybackService.pausePhoneForHandoff(wasPlaying, position)
                wasPlaying = snapshot.first
                position = snapshot.second
            },
            startTarget = { moveQueueToEcho(phone.queue, phone.queueIndex, track, position, wasPlaying, originalClaim) },
            restoreSource = {
                if (signedIn && `in`.synthora.musicbox.services.shouldRestorePhoneSource(originalClaim,
                        `in`.synthora.musicbox.services.PhonePlaybackOwnership.token)) {
                    `in`.synthora.musicbox.services.PhonePlaybackOwnership.claim(echo.serial.value)
                    if (wasPlaying && !playbackManager.shouldResumeAfterTrackChange()) playbackManager.togglePlayPause()
                }
            },
            stopTarget = { echo.command("pause") },
            commit = { setOutputPreference(PlaybackOutput.ALEXA); updatePolling() }
        ) } finally { `in`.synthora.musicbox.services.PhonePlaybackOwnership.localHandoff = false }
    }

    private suspend fun moveQueueToEcho(queue: List<Track>, index: Int, track: Track, positionMs: Long, play: Boolean, expectedPhoneToken: String? = null) {
        val items = queue.ifEmpty { listOf(track) }
        val start = index.takeIf { it in items.indices && items[it].ytVideoId == track.ytVideoId }
            ?: items.indexOfFirst { it.ytVideoId == track.ytVideoId }.coerceAtLeast(0)
        echo.transferQueue(items, start, positionMs, play, expectedPhoneToken, reuseSharedQueue = expectedPhoneToken != null && sharedPhoneQueueReady)
    }

    // ---------- Colors ----------


    private fun extractColors(thumbnailUri: String?) {
        paletteJob?.cancel()
        val revision=++paletteRevision
        if (thumbnailUri == null) {
            _colors.value = null
            return
        }

        paletteJob = viewModelScope.launch(Dispatchers.IO) {
            try {
                val loader = getApplication<Application>().imageLoader
                val request = ImageRequest.Builder(getApplication())
                    .data(thumbnailUri)
                    .size(128)
                    .allowHardware(false) // Palette needs software bitmap
                    .build()

                val result = (loader.execute(request) as? SuccessResult)?.drawable
                val bitmap = (result as? android.graphics.drawable.BitmapDrawable)?.bitmap
                ensureActive()
                if(revision!=paletteRevision) return@launch
                if (bitmap != null) {
                    val palette = Palette.from(bitmap).generate()
                    ensureActive()
                    val vibrant = palette.vibrantSwatch
                    val lightVibrant = palette.lightVibrantSwatch
                    val darkVibrant = palette.darkVibrantSwatch
                    val dominant = palette.dominantSwatch
                    val muted = palette.mutedSwatch

                    // Primary color priority: Vibrant -> Light Vibrant -> Dark Vibrant -> Dominant -> Muted -> Default Purple
                    val primaryInt = vibrant?.rgb
                        ?: lightVibrant?.rgb
                        ?: darkVibrant?.rgb
                        ?: dominant?.rgb
                        ?: muted?.rgb
                        ?: 0xFF6650a4.toInt()

                    // Ensure primary has enough luminance to be visible against a dark background
                    val finalPrimaryInt = if (ColorUtils.calculateLuminance(primaryInt) < 0.15) {
                        lightVibrant?.rgb
                            ?: vibrant?.rgb
                            ?: palette.lightMutedSwatch?.rgb
                            ?: 0xFF6650a4.toInt()
                    } else {
                        primaryInt
                    }
                    val finalOnPrimary = if (ColorUtils.calculateLuminance(finalPrimaryInt) > 0.35) {
                        android.graphics.Color.BLACK
                    } else {
                        vibrant?.bodyTextColor ?: android.graphics.Color.WHITE
                    }

                    val secondaryInt = darkVibrant?.rgb
                        ?: muted?.rgb
                        ?: palette.darkMutedSwatch?.rgb
                        ?: dominant?.rgb
                        ?: 0xFF625b71.toInt()

                    val tertiaryInt = lightVibrant?.rgb
                        ?: palette.lightMutedSwatch?.rgb
                        ?: dominant?.rgb
                        ?: 0xFF7D5260.toInt()

                    _colors.value = ExtractedColors(
                        primary = Color(finalPrimaryInt),
                        secondary = Color(secondaryInt),
                        tertiary = Color(tertiaryInt),
                        background = Color(dominant?.rgb ?: primaryInt),
                        surface = Color.Black,
                        onPrimary = Color(finalOnPrimary),
                        onSecondary = Color.White,
                        onTertiary = Color.White,
                        onBackground = Color.White,
                        onSurface = Color.White
                    )
                } else {
                    _colors.value = null
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e(TAG, "Failed to extract colors", e)
                if(revision==paletteRevision) _colors.value = null
            }
        }
    }

    // ---------- Playback (routed to the Echo or the phone) ----------

    /** Run an Echo request, reporting failures and an expired session. */
    private suspend fun <T> runEcho(block: suspend () -> T): T? = try {
        block()
    } catch (e: CancellationException) {
        throw e
    } catch (e: BackendAuthException) {
        _signedOut.tryEmit(Unit)
        null
    } catch (e: Exception) {
        Log.w(TAG, "Echo request failed: ${`in`.synthora.musicbox.network.networkErrorMessage(e) ?: e.message}")
        _messages.tryEmit(e.message ?: "The Echo didn't respond")
        null
    }

    private fun launchEcho(block: suspend () -> Unit) {
        viewModelScope.launch {
            _echoRequests.update { it + 1 }
            try { runEcho(block) } finally { _echoRequests.update { (it - 1).coerceAtLeast(0) } }
        }
    }

    /** Show the requested song immediately, until local preparation or Echo confirmation finishes. */
    private fun launchPlayback(track: Track, localOnly: Boolean = false, queueIndex: Int? = null, block: suspend () -> Unit) {
        ++remoteTransportSequence
        remoteTransportJob?.cancel()
        remoteTransportPreview.value = null
        val requestId = ++playbackRequestId
        pendingPlaybackJob?.cancel()
        // A new song supersedes any in-flight playlist backfill: its chunks
        // belong to the previous song's queue and must not be appended.
        playlistBackfillJob?.cancel()
        radioJob?.cancel()
        pendingPlayback.value = PendingSelection(track, queueIndex, requestId)
        pendingPlaybackJob = viewModelScope.launch {
            var readyForPresentation = false
            try {
                if (isRemotePhone && !localOnly) {
                    block()
                    val confirmed = withTimeoutOrNull(45_000) {
                        echo.state.first { it.track?.ytVideoId == track.ytVideoId && it.confirmed && it.playing && !it.processing }
                        true
                    }
                    readyForPresentation = confirmed == true
                    if (confirmed != true && requestId == playbackRequestId) `in`.synthora.musicbox.network.NetworkFeedback.notify("The other device hasn't confirmed playback yet")
                } else if (isAlexa && !localOnly) {
                    runEcho {
                        block()
                        val videoId = requireNotNull(track.ytVideoId)
                        readyForPresentation = echo.awaitPlaying(videoId)
                        if (!readyForPresentation && requestId == playbackRequestId) `in`.synthora.musicbox.network.NetworkFeedback.notify("The Echo hasn't confirmed playback yet")
                    }
                } else {
                    `in`.synthora.musicbox.services.PlaybackService.pausePhoneForHandoff()
                    playbackManager.cancelPendingStart()
                    _uiState.update { it.copy(isPlaying = false) }
                    block()
                    val ready = withTimeoutOrNull(45_000) {
                        val expectedId = if (localOnly) _uiState.value.currentTrack?.uuid ?: track.uuid else track.uuid
                        playbackManager.snapshot.first { it.currentId == expectedId }
                        playbackManager.isPlayingFlow.first { it }
                        true
                    }
                    readyForPresentation = ready == true
                    if (ready != true && requestId == playbackRequestId &&
                        playbackManager.isBufferingFlow.value && !playbackManager.isPlayingFlow.value)
                        `in`.synthora.musicbox.network.NetworkFeedback.notify("Playback hasn't started yet. Check the connection or tap play to retry.")
                }
            } catch (e: CancellationException) { throw e }
            catch (e: BackendAuthException) { _signedOut.tryEmit(Unit) }
            catch (e: Exception) {
                val message = `in`.synthora.musicbox.network.networkErrorMessage(e) ?: e.message ?: "Couldn't play this song"
                if (requestId == playbackRequestId) pendingPlayback.value = pendingPlayback.value?.copy(loading = false, error = message)
                _messages.tryEmit(message)
            }
            finally {
                // A cancelled earlier request must not clear the next song's loading state.
                if (requestId == playbackRequestId) {
                    if (readyForPresentation) withTimeoutOrNull(1_500) {
                        presentedPlaybackRequest.first { it == requestId }
                    }
                    if (requestId == playbackRequestId) {
                        if (readyForPresentation) pendingPlayback.value = null
                        else pendingPlayback.value = pendingPlayback.value?.copy(loading = false,
                            error = pendingPlayback.value?.error ?: "Couldn't start this song. Tap play to retry.")
                    }
                }
            }
        }
    }

    /** Play one song; the queue continues with its radio. */
    fun playYoutubeLink(link: `in`.synthora.musicbox.network.YoutubeLink) {
        if (JamSession.active) {
            viewModelScope.launch {
                try {
                    if (!link.videoId.isNullOrBlank()) {
                        val metadata=Backend.get("/api/track/${link.videoId}/metadata").objectOrEmpty()
                        JamSession.tracks("queue", listOf(BrowseParser.item(JsonObject(metadata + mapOf("video_id" to JsonPrimitive(link.videoId)))).toTrack()))
                    } else _messages.tryEmit("Open the playlist and choose Play to add it to Jam")
                } catch(e: CancellationException) { throw e }
                catch(e: Exception) { _messages.tryEmit(e.message ?: "Couldn't load song") }
            }; return
        }
        if (deferUntilPlaybackTargetReady { playYoutubeLink(link) }) return
        val requestId = ++playbackRequestId
        youtubeLinkJob?.cancel()
        pendingPlaybackJob?.cancel()
        link.videoId?.let { video ->
            pendingPlayback.value = PendingSelection(Track("youtube-link:$video", "Loading…", "", durationSec = 0, ytVideoId = video), null, requestId)
        }
        youtubeLinkJob = viewModelScope.launch {
            try {
                if (!isAlexa && !isRemotePhone) {
                    `in`.synthora.musicbox.services.PlaybackService.pausePhoneForHandoff()
                    playbackManager.cancelPendingStart()
                    _uiState.update { it.copy(isPlaying = false) }
                }
                if (link.videoId != null) {
                    val metadata = Backend.get("/api/track/${link.videoId}/metadata").objectOrEmpty()
                    if (requestId != playbackRequestId) return@launch
                    playTrack(BrowseParser.item(JsonObject(metadata + mapOf("video_id" to JsonPrimitive(link.videoId)))).toTrack(AccountRepository.liked.value))
                } else if (link.playlistId != null && requestId == playbackRequestId) {
                    playCollection(BrowseParser.item(buildJsonObject { put("playlistId", link.playlistId); put("title", "YouTube playlist") }))
                }
            } catch (e: CancellationException) { throw e }
            catch (e: BackendAuthException) { if (requestId == playbackRequestId) _signedOut.tryEmit(Unit) }
            catch (e: Exception) {
                if (requestId == playbackRequestId) {
                    val message = `in`.synthora.musicbox.network.networkErrorMessage(e) ?: "Couldn't play this YouTube link"
                    pendingPlayback.value = pendingPlayback.value?.let { it.copy(track = it.track.copy(title = "YouTube track"), loading = false, error = message) }
                    _messages.tryEmit(message)
                }
            }
        }
    }

    fun playTrack(track: Track) {
        if (JamSession.active) { JamSession.tracks("queue", listOf(track)); return }
        if (deferUntilPlaybackTargetReady { playTrack(track) }) return
        if (blockUnavailableAlexaControl()) return
        if (isRemotePhone) { remoteControl("song", buildJsonObject { put("track", kotlinx.serialization.json.Json.encodeToJsonElement(Track.serializer(), track)); put("radio", true) }, requestedTrack = track); return }
        if (isAlexa) {
            launchPlayback(track) { echo.playSong(track, radio = true) }
            return
        }
        launchPlayback(track) { phoneSetQueue(listOf(track), 0) }
    }

    fun startRadio(track: Track) {
        if (JamSession.active) { JamSession.tracks("radio", listOf(track)); return }
        if (deferUntilPlaybackTargetReady { startRadio(track) }) return
        if (!isRemotePhone && uiState.value.currentTrack?.ytVideoId == track.ytVideoId && pendingPlayback.value == null) {
            startRadio()
            return
        }
        if (isRemotePhone) { remoteControl("song", buildJsonObject { put("track", kotlinx.serialization.json.Json.encodeToJsonElement(Track.serializer(), track)); put("radio", true) }, requestedTrack = track); return }
        if (isAlexa) { launchPlayback(track) { echo.playSong(track, radio = true) }; return }
        launchPlayback(track) {
            phoneSetQueue(listOf(track), 0, throwOnFailure = true)
            if (_uiState.value.currentTrack?.ytVideoId == track.ytVideoId) {
                queueManager.initializeQueue(listOf(_uiState.value.currentTrack!!), isRadioMode = true)
            }
        }
    }

    private val collectionCache = object : LinkedHashMap<String, `in`.synthora.musicbox.network.CollectionContent>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, `in`.synthora.musicbox.network.CollectionContent>?) = size > 12
    }
    private val collectionLoadMutex = kotlinx.coroutines.sync.Mutex()
    private suspend fun collectionContent(item: BrowseItem): `in`.synthora.musicbox.network.CollectionContent = collectionLoadMutex.withLock {
        val key = "${item.kind}:${item.id}"
        collectionCache[key]?.takeIf { System.currentTimeMillis() - it.fetchedAtMs < 60_000 }?.let { return@withLock it }
        val path = if (item.kind == "album") "/api/album/${item.id}" else "/api/library/playlists/${item.playlistId.ifBlank { item.id.removePrefix("VL") }}"
        val data = if (item.kind == "album") Backend.get(path).objectOrEmpty() else
            `in`.synthora.musicbox.network.completeCollectionDetails { offset, bulk ->
                Backend.get(path, if (bulk) mapOf("playback" to "1", "limit" to "5000")
                    else mapOf("offset" to offset.toString(), "limit" to "100")).objectOrEmpty()
            }
        parseCollectionContent(item, data).also { collectionCache[key] = it }
    }

    private suspend fun parseCollectionContent(item: BrowseItem, data: JsonObject): `in`.synthora.musicbox.network.CollectionContent {
        val resolved = `in`.synthora.musicbox.network.resolvedCollectionItem(item, data)
        val tracks = withContext(Dispatchers.Default) {
            data.array("tracks").mapNotNull { (it as? JsonObject)?.let(BrowseParser::item) }
                .filter { it.videoId.isNotBlank() }.map { it.toTrack(AccountRepository.liked.value, resolved.image) }
        }
        return `in`.synthora.musicbox.network.CollectionContent(resolved, tracks)
    }
    private suspend fun collectionTracks(item: BrowseItem): List<Track> {
        `in`.synthora.musicbox.services.offlineCollectionTracks(item, downloads.collections.value, downloads.tracks.value)?.let { return it }
        return collectionContent(item).tracks
    }

    /** First browser page of a playlist: enough to start playback at once while
     *  the full list loads in the background. Offline and album collections are
     *  small/local already, so they keep the direct path. */
    private suspend fun collectionFirstPage(item: BrowseItem): List<Track> {
        `in`.synthora.musicbox.services.offlineCollectionTracks(item, downloads.collections.value, downloads.tracks.value)?.let { return it }
        if (item.kind == "album") return collectionTracks(item)
        val path = "/api/library/playlists/${item.playlistId.ifBlank { item.id.removePrefix("VL") }}"
        val data = Backend.get(path, mapOf("offset" to "0", "limit" to "100")).objectOrEmpty()
        return parseCollectionContent(item, data).tracks
    }

    private fun playlistIdOf(item: BrowseItem): String =
        item.playlistId.ifBlank { item.id.removePrefix("VL") }.takeIf { item.kind != "album" }.orEmpty()

    fun refreshDownloadedDetails(key: String) {
        val saved = downloads.collections.value.firstOrNull { it.key == key } ?: return
        if (!`in`.synthora.musicbox.network.NetworkFeedback.online.value) return
        viewModelScope.launch {
            try { downloads.updateCollectionDetails(collectionContent(saved.browseItem()).item) }
            catch (e: CancellationException) { throw e }
            catch (_: Exception) { /* Keep the saved metadata and offline songs if the provider is unavailable. */ }
        }
    }
    fun downloadCollection(item: `in`.synthora.musicbox.network.BrowseItem) {
        viewModelScope.launch {
            try {
                val content = collectionContent(item)
                check(content.tracks.isNotEmpty()) { "This collection has no downloadable songs" }
                downloads.downloadCollection(content.item, content.tracks)
            } catch (e: CancellationException) { throw e }
            catch (e: BackendAuthException) { _signedOut.tryEmit(Unit) }
            catch (e: Exception) { _messages.tryEmit(e.message ?: "Couldn't download collection") }
        }
    }

    /**
     * Play All / shuffle: start the first song at once, fill the rest afterwards.
     *
     * Fetching a very large playlist (and uploading it as one giant queue) before
     * playing anything is what made Play All / shuffle take so long. Instead the
     * first page loads (one small request), its first song plays immediately,
     * and the full list backfills Up Next in the background.
     */
    fun playCollection(item: `in`.synthora.musicbox.network.BrowseItem, shuffle: Boolean = false) {
        if (JamSession.active) {
            viewModelScope.launch {
                try { val tracks=collectionTracks(item); JamSession.tracks("queue", if(shuffle) tracks.shuffled() else tracks) }
                catch(e: CancellationException) { throw e }
                catch(e: Exception) { _messages.tryEmit(e.message ?: "Couldn't load collection") }
            }; return
        }
        if (deferUntilPlaybackTargetReady { playCollection(item, shuffle) }) return
        if (item.raw.flag("offline")) {
            val tracks = `in`.synthora.musicbox.services.offlineCollectionTracks(item, downloads.collections.value, downloads.tracks.value).orEmpty()
            if (tracks.isNotEmpty()) playDownloaded(if (shuffle) tracks.shuffled() else tracks, 0)
            else _messages.tryEmit("This collection has no completed downloads yet")
            return
        }
        if (isRemotePhone) { remoteControl("queue", buildJsonObject { put("collection", item.raw); put("kind", item.kind); put("shuffle", shuffle) }); return }
        viewModelScope.launch {
            _echoRequests.update { it + 1 }
            try {
                // Albums are one small request already; playlists start from the
                // first browser page so the first song needs no bulk fetch.
                val preview = if (shuffle) collectionTracks(item) else collectionFirstPage(item)
                check(preview.isNotEmpty()) { "This collection is empty" }
                if (item.kind == "album") {
                    val ordered = if (shuffle) preview.shuffled() else preview
                    launchPlayback(ordered.first()) { if (isAlexa) echo.playQueue(ordered, 0) else phoneSetQueue(ordered, 0) }
                    return@launch
                }
                val first = if (shuffle) preview.random() else preview.first()
                if (isAlexa) launchPlayback(first) {
                    echo.playSong(first, radio = false, suppressRadio = true)
                    startPlaylistBackfill(playlistIdOf(item), first, shuffle)
                }
                else launchPlayback(first) {
                    phoneSetQueue(listOf(first), 0, deferRadioSeed = true,
                        afterSynchronization = { backfillPhoneQueue(first, playlistIdOf(item), shuffle) })
                }
            } catch (e: CancellationException) { throw e }
            catch (e: BackendAuthException) { _signedOut.tryEmit(Unit) }
            catch (e: Exception) { _messages.tryEmit(e.message ?: "Could not load collection") }
            finally { _echoRequests.update { (it - 1).coerceAtLeast(0) } }
        }
    }

    fun queueCollection(item: `in`.synthora.musicbox.network.BrowseItem, next: Boolean) {
        viewModelScope.launch {
            try {
                val tracks = collectionTracks(item)
                check(tracks.isNotEmpty()) { "This collection has no available songs" }
                if (next) addNext(tracks) else addToQueue(tracks)
            } catch (e: CancellationException) { throw e }
            catch (e: BackendAuthException) { _signedOut.tryEmit(Unit) }
            catch (e: Exception) { _messages.tryEmit(e.message ?: "Could not load collection") }
        }
    }

    /** Mix: replace the upcoming songs with a fresh radio from the current song. */
    fun startRadio() {
        if (JamSession.active) {JamSession.command("radio");return}
        if (deferUntilPlaybackTargetReady { startRadio() }) return
        if (isRemotePhone) { uiState.value.currentTrack?.let { startRadio(it) }; return }
        val current = uiState.value.currentTrack ?: return
        radioJob?.cancel()
        playlistBackfillJob?.cancel()
        val request = playbackRequestId
        val outputAtStart = _output.value
        val serialAtStart = echo.serial.value
        val previous = uiState.value.queue.drop((uiState.value.queueIndex + 1).coerceAtLeast(0)).mapNotNull { it.ytVideoId }
        radioJob = viewModelScope.launch {
            try {
                val seed = requireNotNull(current.ytVideoId)
                val recommendations = withTimeout(20_000) { AlexaBackendApi.getRadio(seed) }
                val choices = recommendations.filter { it.videoId.isNotBlank() && it.videoId != seed && it.videoId != previousRadioExpansionSeed }
                val expansionSeed = choices.filter { it.videoId !in previous }.ifEmpty { choices }.shuffled().firstOrNull()?.videoId
                val related = expansionSeed?.let { candidate ->
                    try { withTimeoutOrNull(8_000) { AlexaBackendApi.getRadio(candidate) }.orEmpty() }
                    catch (e: CancellationException) { throw e }
                    catch (_: Exception) { emptyList() }
                }.orEmpty()
                coroutineContext.ensureActive()
                if (request != playbackRequestId || uiState.value.currentTrack?.uuid != current.uuid || _output.value != outputAtStart ||
                    (isAlexa && echo.serial.value != serialAtStart)) return@launch
                val fresh = `in`.synthora.musicbox.services.freshRadioQueue(seed, recommendations, related, previous)
                check(fresh.isNotEmpty()) { "No radio songs were returned. Try again." }
                previousRadioExpansionSeed = expansionSeed
                val full = listOf(current) + fresh.map { it.toAppTrack(AlexaBackendApi.audioUrl(it.videoId)) }
                if (isAlexa) {
                    runEcho { echo.playQueue(full, 0) }
                    return@launch
                }
                phoneQueueSyncJob?.cancel()
                queueManager.clearQueue()
                withContext(Dispatchers.IO) { trackDao.insertTracks(full.map { it.toEntity() }) }
                coroutineContext.ensureActive()
                if (request != playbackRequestId || _uiState.value.currentTrack?.uuid != current.uuid) return@launch
                playbackManager.keepOnlyCurrentTrack()
                playbackManager.replaceUpcoming(full, 0)
                _uiState.update { it.copy(queue = full, queueIndex = 0) }
                synchronizePhoneQueue()
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) { _messages.tryEmit(`in`.synthora.musicbox.network.networkErrorMessage(e) ?: e.message ?: "Couldn't refresh radio") }
        }
    }

    fun playTrackFromQueue(track: Track, selectedIndex: Int? = null) {
        if (JamSession.active) { JamSession.command("select", buildJsonObject { put("index", selectedIndex ?: uiState.value.queue.indexOfFirst { it.uuid == track.uuid }) }); return }
        if (deferUntilPlaybackTargetReady { playTrackFromQueue(track, selectedIndex) }) return
        if (blockUnavailableAlexaControl()) return
        val index = selectedIndex?.takeIf { uiState.value.queue.getOrNull(it)?.uuid == track.uuid }
            ?: uiState.value.queue.indexOfFirst { it.uuid == track.uuid }
        if (index < 0) return
        if (isRemotePhone) { remoteControl("queue", buildJsonObject { put("queue_index", index) }, requestedTrack = track, queueIndex = index); return }
        if (isAlexa) {
            launchPlayback(track, queueIndex = index) { echo.playQueueIndex(track, index) }
            return
        }
        launchPlayback(track, queueIndex = index) {
            val currentState = _uiState.value
            val queue = currentState.queue
            val trackIndex = queue.indexOfFirst { it.uuid == track.uuid }
            check(trackIndex >= 0) { "This song is no longer in the queue" }
            if (idlePhoneSelection || !playbackManager.seekToQueueEntry(track.uuid)) {
                phoneSetQueue(queue, trackIndex)
                return@launchPlayback
            }
            _uiState.update {
                it.copy(
                    currentTrack = track,
                    queueIndex = trackIndex,
                    position = 0L,
                    isPlaying = playbackManager.isPlayingFlow.value,
                    duration = track.durationSec.toLong() * 1000
                )
            }

            val remainingTracks = queue.drop(trackIndex)
            if (remainingTracks.isNotEmpty()) {
                queueManager.initializeQueue(queue, isRadioMode = false, preserveHistory = true)
                synchronizePhoneQueue()
            }
        }
    }

    /** Play [tracks] (a shelf, album, playlist or list) starting at [startIndex]. */
    fun setQueue(tracks: List<Track>, startIndex: Int = 0) {
        if (JamSession.active) { JamSession.tracks("queue", tracks, startIndex); return }
        if (deferUntilPlaybackTargetReady { setQueue(tracks, startIndex) }) return
        if (blockUnavailableAlexaControl()) return
        if (startIndex !in tracks.indices) return
        if (isRemotePhone) { remoteControl("queue", buildJsonObject { put("tracks", kotlinx.serialization.json.Json.encodeToJsonElement(kotlinx.serialization.builtins.ListSerializer(Track.serializer()), tracks)); put("index", startIndex) }, requestedTrack = tracks[startIndex]); return }
        if (isAlexa) {
            launchPlayback(tracks[startIndex]) { echo.playQueue(tracks, startIndex) }
            return
        }
        launchPlayback(tracks[startIndex]) { phoneSetQueue(tracks, startIndex) }
    }

    /**
     * Tap-a-song in a playlist: play the tapped song at once, fill the rest afterwards.
     *
     * Resolving every page of a large playlist before playing is what delayed the
     * tapped song. The tapped song's metadata is already loaded, so it starts
     * immediately while the remaining songs backfill Up Next in the background.
     */
    fun playPlaylist(playlistId: String, tracks: List<Track>, startIndex: Int = 0) {
        if (JamSession.active) { JamSession.tracks("queue", tracks, startIndex); return }
        if (deferUntilPlaybackTargetReady { playPlaylist(playlistId, tracks, startIndex) }) return
        val selected = tracks.getOrNull(startIndex) ?: return
        if (isRemotePhone) { remoteControl("queue", buildJsonObject { put("playlist_id", playlistId); put("tracks", kotlinx.serialization.json.Json.encodeToJsonElement(kotlinx.serialization.builtins.ListSerializer(Track.serializer()), tracks)); put("index", startIndex) }, requestedTrack = selected); return }
        if (isAlexa) launchPlayback(selected) {
            echo.playSong(selected, radio = false, suppressRadio = true)
            startPlaylistBackfill(playlistId, selected, shuffle = false, selectedIndex = startIndex)
        }
        else launchPlayback(selected) {
            phoneSetQueue(listOf(selected), 0, deferRadioSeed = true,
                afterSynchronization = { backfillPhoneQueue(selected, playlistId, shuffle = false, selectedIndex = startIndex) })
        }
    }

    /**
     * Fill Up Next behind an already-playing fast start. The full playlist fetch
     * runs in the background (playback is already going) and each chunk aborts
     * unless the fast-started song is still current, so a newer tap/switch wins.
     */
    private fun startPlaylistBackfill(playlistId: String, selected: Track, shuffle: Boolean, selectedIndex: Int? = null) {
        if (playlistId.isBlank()) return
        playlistBackfillJob?.cancel()
        val generation = playbackRequestId
        val serverSession = echo.playQueueSession
        playlistBackfillJob = viewModelScope.launch {
            try {
                val item = BrowseParser.item(buildJsonObject {
                    put("playlistId", playlistId); put("title", "Playlist")
                }, "playlists")
                val all = collectionTracks(item)
                coroutineContext.ensureActive()
                val selectedVideo = selected.ytVideoId ?: return@launch
                echo.refresh(force = true, stateOnly = true)
                if (!isAlexa || generation != playbackRequestId) return@launch
                val remainder = playlistRemainder(all, selectedVideo, shuffle, selectedIndex)
                if (remainder.isEmpty()) return@launch
                remainder.chunked(PLAYLIST_BACKFILL_CHUNK).forEachIndexed { chunkIndex, chunk ->
                    coroutineContext.ensureActive()
                    echo.refresh(force = true, stateOnly = true)
                    if (!isAlexa || generation != playbackRequestId) return@launch
                    // First chunk goes right after the playing song, the rest append.
                    echo.queueAdd(chunk, next = false, expectedSession = serverSession)
                }
            } catch (e: CancellationException) { throw e }
            catch (e: BackendAuthException) { _signedOut.tryEmit(Unit) }
            catch (e: Exception) {
                // Playback already started; only the Up Next fill failed.
                Log.w(TAG, "Playlist backfill failed: ${e.javaClass.simpleName}")
                _messages.tryEmit("Playing now. Couldn't load the rest of the playlist.")
            }
        }
    }

    /**
     * Phone-side backfill, chained after the fast-start publish attempt ([afterSynchronization])
     * so the initial install always lands first. Appends locally and to the
     * shared queue in server-sized chunks.
     */
    private suspend fun backfillPhoneQueue(selected: Track, playlistId: String, shuffle: Boolean, selectedIndex: Int? = null) {
        if (playlistId.isBlank()) {
            if (shuffle) synchronizePhoneQueue(startRadio = true)
            return
        }
        val generation = playbackRequestId
        val claim = `in`.synthora.musicbox.services.PhonePlaybackOwnership.token
        try {
            val item = BrowseParser.item(buildJsonObject { put("playlistId", playlistId); put("title", "Playlist") }, "playlists")
            val all = collectionTracks(item)
            coroutineContext.ensureActive()
            val selectedVideo = selected.ytVideoId ?: return
            if (claim.isBlank() || isAlexa || isRemotePhone || generation != playbackRequestId) return
            val remainder = playlistRemainder(all, selectedVideo, shuffle, selectedIndex)
            if (remainder.isEmpty()) { synchronizePhoneQueue(startRadio = true); return }
            sharedPhoneQueueReady = false
            // Fill the complete local playlist first in Binder-safe batches. Server
            // rejection must not discard the unprocessed remainder of a playlist.
            fun stillCurrent() = !isAlexa && !isRemotePhone && generation == playbackRequestId &&
                `in`.synthora.musicbox.services.PhonePlaybackOwnership.permitsPlayback(claim)
            val filled = `in`.synthora.musicbox.services.fillPhonePlaylist(remainder, PLAYLIST_BACKFILL_CHUNK,
                stillCurrent = ::stillCurrent,
                append = { chunk ->
                    val resolved = withContext(Dispatchers.IO) { resolveForPhone(chunk, -1) }
                    coroutineContext.ensureActive()
                    if (!stillCurrent()) throw CancellationException("Playlist output changed during preparation")
                    playbackManager.addToQueue(resolved)
                    _uiState.update { it.copy(queue = it.queue + resolved) }
                },
                publish = {
                    val live = _uiState.value
                    publishPhoneQueue(live.queue, live.queueIndex, playbackManager.getCurrentPosition(),
                        playbackManager.shouldResumeAfterTrackChange())
                })
            if (!filled) return
            sharedPhoneQueueReady = true
            queueManager.initializeQueue(_uiState.value.queue, preserveHistory = true)
        } catch (e: CancellationException) { throw e }
        catch (e: BackendAuthException) { _signedOut.tryEmit(Unit) }
        catch (e: Exception) {
            sharedPhoneQueueReady = false
            Log.w(TAG, "Playlist backfill failed: ${e.javaClass.simpleName}")
            _messages.tryEmit("Playing locally. Retrying playlist synchronization.")
            if (!isAlexa && !isRemotePhone && generation == playbackRequestId) synchronizePhoneQueue()
        }
    }

    private suspend fun publishPhoneQueue(tracks: List<Track>, index: Int, positionMs: Long, playing: Boolean, startRadio: Boolean = false) = phoneQueueMutex.withLock {
        if (JamSession.active) return@withLock
        require(index in tracks.indices)
        require(tracks.size <= 5_000) { "This queue exceeds the server's 5,000-song limit" }
        val seed = requireNotNull(tracks[index].ytVideoId)
        val claim = `in`.synthora.musicbox.services.PhonePlaybackOwnership.token
        var firstPublication = true
        `in`.synthora.musicbox.services.publishPhoneQueueInStages(
            initial = tracks.map(AlexaBackendApi::backendTrack),
            publish = { items ->
                if (!`in`.synthora.musicbox.services.PhonePlaybackOwnership.permitsPlayback(claim))
                    throw CancellationException("Phone queue publication was superseded")
                // Publish before radio lookup so web Play always sees the actual phone song.
                AlexaBackendApi.updateQueue("start", seed, items,
                    if (firstPublication) playing else playbackManager.isPlayingFlow.value,
                    if (firstPublication) positionMs else playbackManager.getCurrentPosition(),
                    queueIndex = index, buffering = playbackManager.isBufferingFlow.value || `in`.synthora.musicbox.services.PhonePlaybackOwnership.preparingSong, expectedToken = claim)
                firstPublication = false
            },
            expand = expand@{ initial ->
                if (!startRadio || tracks.size != 1) return@expand initial
                val radio = try {
                    withTimeoutOrNull(8_000) { AlexaBackendApi.getRadio(seed) }.orEmpty()
                } catch (e: CancellationException) { throw e }
                catch (e: Exception) {
                    Log.w(TAG, "Phone radio unavailable: ${e.javaClass.simpleName}")
                    emptyList()
                }
                coroutineContext.ensureActive()
                val items = (initial + radio.filter { it.videoId != seed }).distinctBy { it.videoId }
                if (items.size <= initial.size) return@expand initial
                if (_uiState.value.currentTrack?.uuid != tracks[index].uuid ||
                    _uiState.value.queue.map { it.uuid } != tracks.map { it.uuid } ||
                    !`in`.synthora.musicbox.services.PhonePlaybackOwnership.permitsPlayback(claim))
                    throw CancellationException("Local queue changed while radio was loading")
                val full = tracks + items.drop(1).map { it.toAppTrack(AlexaBackendApi.audioUrl(it.videoId)) }
                withContext(Dispatchers.IO) { trackDao.insertTracks(full.map { it.toEntity() }) }
                coroutineContext.ensureActive()
                if (!`in`.synthora.musicbox.services.PhonePlaybackOwnership.permitsPlayback(claim))
                    throw CancellationException("Playback moved while radio was loading")
                playbackManager.replaceUpcoming(full, index)
                _uiState.update { it.copy(queue = full) }
                items
            }
        )
    }

    private fun synchronizePhoneQueue(startRadio: Boolean = false) {
        if (JamSession.active) return
        if (isAlexa || isRemotePhone || !signedIn || !serverPlaybackChecked || `in`.synthora.musicbox.services.PhonePlaybackOwnership.token.isBlank() || !`in`.synthora.musicbox.network.NetworkFeedback.online.value) return
        val state = _uiState.value
        if (!`in`.synthora.musicbox.services.canPublishPhoneQueue(
                state.queue.size, state.queueIndex, state.queue.getOrNull(state.queueIndex)?.ytVideoId
            )) return
        sharedPhoneQueueReady = false
        queueManager.clearQueue()
        phoneQueueSyncJob?.cancel()
        val position = playbackManager.getCurrentPosition()
        phoneQueueSyncJob = viewModelScope.launch {
            try {
                publishPhoneQueue(state.queue, state.queueIndex, position, playbackManager.shouldResumeAfterTrackChange(), startRadio)
                sharedPhoneQueueReady = true
                _queueLoadError.value = null
                queueManager.initializeQueue(_uiState.value.queue, preserveHistory = true)
            } catch (e: CancellationException) { throw e }
            catch (e: BackendAuthException) {
                val expired = `in`.synthora.musicbox.network.confirmSessionExpired {
                    Backend.get("/api/account")
                }
                _queueLoadError.value = if (expired) "Your session expired. Sign in again to sync the queue."
                    else "Queue sync rejected at ${e.endpoint ?: "the queue endpoint"} (HTTP ${e.statusCode}). Your login has been kept."
                Log.w(TAG, "Queue sync rejected: endpoint=${e.endpoint}; HTTP ${e.statusCode}; sessionExpired=$expired")
                if (expired) _signedOut.tryEmit(Unit)
            }
            catch (e: Exception) {
                if (e is `in`.synthora.musicbox.network.BackendHttpException && e.statusCode == 409) {
                    _queueLoadError.value = null
                    val latest = runCatching { AlexaBackendApi.phoneOutputStatus() }.getOrNull()
                    if (latest?.mode == "alexa") adoptRemoteAlexa(latest)
                    else if (latest?.belongsToPhone(`in`.synthora.musicbox.services.PhonePlaybackOwnership.ownerId,
                            `in`.synthora.musicbox.services.PhonePlaybackOwnership.token) == true) viewModelScope.launch {
                        delay(300)
                        if (!isAlexa && !_isSwitchingOutput.value) synchronizePhoneQueue()
                    }
                    return@launch
                }
                val detail = `in`.synthora.musicbox.network.networkErrorMessage(e)
                    ?: (e as? `in`.synthora.musicbox.network.BackendHttpException)?.let { "Server error (HTTP ${it.statusCode}). Try again." }
                    ?: "Try again."
                val message = "The shared queue couldn't sync. $detail"
                // Keep diagnostics useful without logging server bodies, URLs or credentials.
                Log.w(TAG, "Shared queue sync failed: ${e.javaClass.simpleName}; $detail")
                if (_queueLoadError.value == null) _messages.tryEmit(message)
                _queueLoadError.value = message
            }
        }
    }

    /**
     * Phone queue: the first song gets a freshly warmed stream from the server, the rest use
     * their proxy URLs. The shared queue on the server is replaced so the Echo and the web
     * remote see the same songs.
     *
     * [deferRadioSeed] publishes just this song with no radio expansion: used for fast
     * playlist starts where the remainder is backfilled right after [afterSynchronization].
     * [afterSynchronization] runs after the initial server publish attempt, including failure,
     * so the local playlist always fills without racing the initial install.
     */
    private suspend fun phoneSetQueue(tracks: List<Track>, startIndex: Int, positionMs: Long = 0, play: Boolean = true, throwOnFailure: Boolean = true, synchronizeQueue: Boolean = true,
        deferRadioSeed: Boolean = false, afterSynchronization: (suspend () -> Unit)? = null) {
        idlePhoneSelection = false
        `in`.synthora.musicbox.services.PhonePlaybackOwnership.beginSongPreparation()
        _uiState.update { it.copy(isLoading = true, error = null) }
        var startupClaim = ""
        try {
            downloads.awaitReady()
            phoneQueueSyncJob?.cancel()
            sharedPhoneQueueReady = !synchronizeQueue
            queueManager.clearQueue()
            phoneQueueSyncJob = `in`.synthora.musicbox.services.DeviceQueueStartup.start(
                scope = viewModelScope,
                prepare = {
                    coroutineScope {
                        val playable = async(Dispatchers.IO) { resolveForPhone(tracks, startIndex) }
                        if (`in`.synthora.musicbox.services.PhonePlaybackOwnership.jamPlayback) {
                            serverPlaybackChecked=true
                        } else if (`in`.synthora.musicbox.network.NetworkFeedback.online.value) {
                            if (`in`.synthora.musicbox.services.PhonePlaybackOwnership.token.isBlank() ||
                                !`in`.synthora.musicbox.services.PhonePlaybackOwnership.permitsPlayback())
                                `in`.synthora.musicbox.services.PhonePlaybackOwnership.claim(echo.serial.value)
                            serverPlaybackChecked = true
                        } else `in`.synthora.musicbox.services.PhonePlaybackOwnership.forget(allowOffline = true)
                        startupClaim = `in`.synthora.musicbox.services.PhonePlaybackOwnership.token
                        // Ownership is required before sound. Queue mirroring is not:
                        // DeviceQueueStartup publishes after installing the player.
                        // An extra awaited paused report added up to 1.5s even for
                        // a fully cached song and duplicated the final queue write.
                        playable.await()
                    }
                },
                play = { playable ->
                    if (!`in`.synthora.musicbox.services.PhonePlaybackOwnership.permitsPlayback(startupClaim))
                        throw CancellationException("Playback moved to another output during preparation")
                    val start = playable[startIndex]
                    playbackManager.setQueue(playable, startIndex,
                        startPositionMs = if (positionMs > 0) positionMs else androidx.media3.common.C.TIME_UNSET,
                        playWhenReady = play)
                    _uiState.update { it.copy(queue = playable, queueIndex = startIndex, currentTrack = start,
                        isPlaying = playbackManager.isPlayingFlow.value, position = positionMs.coerceAtLeast(0), duration = start.durationSec * 1000L) }
                },
                synchronize = sync@{ playable ->
                    if (!synchronizeQueue || !`in`.synthora.musicbox.network.NetworkFeedback.online.value) return@sync
                    publishPhoneQueue(playable, startIndex, positionMs, play, startRadio = !deferRadioSeed && playable.size == 1)
                    sharedPhoneQueueReady = true
                    queueManager.initializeQueue(_uiState.value.queue)
                },
                onSyncError = { error ->
                    Log.w(TAG, "Device playback started but server queue sync failed", error)
                    _messages.tryEmit("Playing on this device. The server queue couldn't sync.")
                },
                afterSynchronization = { afterSynchronization?.invoke() }
            )
            // MediaController commands are asynchronous: queue installation alone is
            // not enough to release ownership/foreground guards in the background.
            playbackManager.awaitReady(requireNotNull(_uiState.value.currentTrack).uuid)
            if (!synchronizeQueue) queueManager.initializeQueue(_uiState.value.queue)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            if (throwOnFailure) throw e
            Log.e(TAG, "Phone playback failed: ${`in`.synthora.musicbox.network.networkErrorMessage(e) ?: e.message}", e)
            _uiState.update { it.copy(error = "Playback failed: ${`in`.synthora.musicbox.network.networkErrorMessage(e) ?: e.message}") }
            _messages.tryEmit("Playback failed: ${`in`.synthora.musicbox.network.networkErrorMessage(e) ?: e.message}")
        } finally {
            `in`.synthora.musicbox.services.PhonePlaybackOwnership.endSongPreparation()
            `in`.synthora.musicbox.services.PlaybackService.finishSongPreparation()
            _uiState.update { it.copy(isLoading = false) }
        }
    }

    private suspend fun resolveForPhone(tracks: List<Track>, startIndex: Int): List<Track> =
        `in`.synthora.musicbox.services.stableQueueEntries(tracks, if (startIndex < 0) _uiState.value.queue.map { it.uuid }.toSet() else emptySet()).mapIndexed { i, track ->
            downloads.localTrack(track) ?: run {
                val videoId = requireNotNull(track.ytVideoId) { "${track.title} can't be played" }
                val online = `in`.synthora.musicbox.network.NetworkFeedback.online.value
                val url = if (`in`.synthora.musicbox.services.PhonePlaybackOwnership.jamPlayback) Backend.baseUrl+"/api/jam/audio/"+videoId+"?wait=1" else if (i == startIndex && online) AlexaBackendApi.getStreamUrl(videoId) else AlexaBackendApi.audioUrl(videoId)
                if (i == startIndex && !online) {
                    val cache = `in`.synthora.musicbox.services.PlaybackService.StreamCacheManager.getCache(getApplication())
                    val length = androidx.media3.datasource.cache.ContentMetadata.getContentLength(cache.getContentMetadata(url))
                    check(length > 0 && cache.isCached(url, 0, length)) { "This song isn't saved offline. Open Downloads or connect to download it." }
                }
                track.copy(localUri = url, isStream = true)
            }
        }.also { resolved ->
            if (resolved.size > 200 && startIndex in resolved.indices) {
                // The selected song must exist before its service callback runs.
                trackDao.insertTracks(listOf(resolved[startIndex].toEntity()))
                viewModelScope.launch(Dispatchers.IO) {
                    try { trackDao.insertTracks(resolved.filterIndexed { index, _ -> index != startIndex }.map { it.toEntity() }) }
                    catch (e: CancellationException) { throw e }
                    catch (e: Exception) { Log.w(TAG, "Background queue metadata save failed: ${e.javaClass.simpleName}") }
                }
            } else trackDao.insertTracks(resolved.map { it.toEntity() })
        }

    private fun cancelPendingYoutubeLink(): Boolean {
        if (youtubeLinkJob?.isActive != true) return false
        ++playbackRequestId
        youtubeLinkJob?.cancel()
        pendingPlayback.value = null
        return true
    }

    fun blockUnavailableAlexaControl(): Boolean {
        if (JamSession.active || !isAlexa || echo.amazonConnected.value != false) return false
        _messages.tryEmit("Sign in to Amazon to control Alexa, or choose another playback device.")
        return true
    }

    fun togglePlayPause() {
        if (JamSession.active && JamSession.state.value.playback.array("selected").isEmpty()) { _messages.tryEmit("Choose a Jam device in Play on");return }
        if (JamSession.active) { JamSession.command(if (JamSession.state.value.playback.flag("playing")) "pause" else "play"); return }
        if (deferUntilPlaybackTargetReady { togglePlayPause() }) return
        if (blockUnavailableAlexaControl()) return
        pendingPlayback.value?.let { selection ->
            if (!selection.loading) {
                if (selection.track.uuid.startsWith("youtube-link:")) {
                    `in`.synthora.musicbox.network.youtubeLink("https://youtu.be/${selection.track.ytVideoId}")?.let(::playYoutubeLink)
                } else if (selection.index != null && uiState.value.queue.any { it.uuid == selection.track.uuid }) playTrackFromQueue(selection.track, selection.index)
                else playTrack(selection.track)
            } else {
                ++playbackRequestId
                pendingPlaybackJob?.cancel()
                youtubeLinkJob?.cancel()
                pendingPlayback.value = selection.copy(requestId = playbackRequestId, loading = false, error = null)
                when {
                    isAlexa -> launchEcho { echo.command("pause") }
                    isRemotePhone -> remoteControl("pause")
                    else -> {
                        viewModelScope.launch { `in`.synthora.musicbox.services.PlaybackService.pausePhoneForHandoff() }
                        playbackManager.cancelPendingStart()
                    }
                }
            }
            return
        }
        if (cancelPendingYoutubeLink()) return
        if (isRemotePhone) { remoteControl(if (remoteTransportPreview.value?.takeIf { it.owner == _remoteMobileOutput.value.owner && it.error == null }?.playing ?: uiState.value.isPlaying) "pause" else "play"); return }
        if (isAlexa) {
            val playing = echo.state.value.playing
            launchEcho { echo.command(if (playing) "pause" else "play") }
            return
        }
        if (idlePhoneSelection && _uiState.value.currentTrack != null) {
            val state = _uiState.value
            val current = requireNotNull(state.currentTrack)
            val queue = state.queue.ifEmpty { listOf(current) }
            val index = state.queueIndex.takeIf { it in queue.indices } ?: 0
            launchPlayback(current) { phoneSetQueue(queue, index, state.position.coerceAtLeast(0)) }
            return
        }
        if (playbackManager.needsPlaybackReload() && _uiState.value.currentTrack != null) {
            val state = _uiState.value
            val current = requireNotNull(state.currentTrack)
            val queue = state.queue.ifEmpty { listOf(current) }
            val index = state.queueIndex.takeIf { it in queue.indices } ?: 0
            launchPlayback(current) { phoneSetQueue(queue, index, playbackManager.getResumePosition(current.uuid, state.position)) }
        } else viewModelScope.launch {
            runEcho {
                if (!playbackManager.isPlayingFlow.value && !`in`.synthora.musicbox.services.PhonePlaybackOwnership.permitsPlayback() &&
                    !`in`.synthora.musicbox.services.PlaybackService.canResumeAvailablePhoneAudio()) {
                    if (`in`.synthora.musicbox.network.NetworkFeedback.online.value) {
                        `in`.synthora.musicbox.services.PhonePlaybackOwnership.claim(echo.serial.value)
                        serverPlaybackChecked = true
                    } else `in`.synthora.musicbox.services.PhonePlaybackOwnership.forget(allowOffline = true)
                }
                playbackManager.togglePlayPause()
                synchronizePhoneQueue()
            }
        }
    }

    fun toggleShuffle() {
        if (JamSession.active) { JamSession.command("shuffle"); return }
        if (deferUntilPlaybackTargetReady { toggleShuffle() }) return
        if (blockUnavailableAlexaControl()) return
        if (isRemotePhone) { remoteControl("shuffle", buildJsonObject {}); return }
        if (isAlexa) {
            launchEcho { echo.shuffle() }
            return
        }
        val enabled = !playbackManager.isShuffleEnabledFlow.value
        playbackManager.setShuffleEnabled(enabled)
        if (enabled) applyQueueTool(QueueTool.SHUFFLE_UPCOMING)
    }

    fun toggleRepeat() {
        if (JamSession.active) { JamSession.command("repeat"); return }
        if (deferUntilPlaybackTargetReady { toggleRepeat() }) return
        if (blockUnavailableAlexaControl()) return
        if (isRemotePhone) { remoteControl("repeat", buildJsonObject {}); return }
        if (isAlexa) return
        playbackManager.toggleRepeatMode()
    }

    fun addNext(track: Track) = addNext(listOf(track))

    /** Insert songs right after the current one. */
    fun addNext(tracks: List<Track>) {
        if (JamSession.active) { JamSession.tracks("next_items", tracks); return }
        if (deferUntilPlaybackTargetReady { addNext(tracks) }) return
        if (isRemotePhone) { remoteControl("next_items", buildJsonObject { put("tracks", kotlinx.serialization.json.Json.encodeToJsonElement(kotlinx.serialization.builtins.ListSerializer(Track.serializer()), tracks)) }); return }
        if (tracks.isEmpty()) return
        if (isAlexa) {
            launchEcho { echo.queueAdd(tracks, next = true); _messages.tryEmit("Added to play next") }
            return
        }
        val current = _uiState.value.currentTrack
        if (current == null || _uiState.value.queueIndex < 0) {
            setQueue(tracks, 0)
            return
        }
        viewModelScope.launch {
            _uiState.update { it.copy(isQueueOperationInProgress = true) }
            try {
                val resolved = withContext(Dispatchers.IO) { resolveForPhone(tracks, -1) }
                val state = _uiState.value
                val insertIndex = (state.queueIndex + 1).coerceAtMost(state.queue.size)
                if (playbackManager.addToQueueAt(resolved, insertIndex)) {
                    val queue = state.queue.toMutableList().apply { addAll(insertIndex, resolved) }
                    _uiState.update { it.copy(queue = queue) }
                    resolved.forEachIndexed { i, track -> queueManager.insertQueueItem(1 + i, track) }
                    _messages.tryEmit("Added to play next")
                }
                synchronizePhoneQueue()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e(TAG, "Play next failed: ${`in`.synthora.musicbox.network.networkErrorMessage(e) ?: e.message}", e)
                _messages.tryEmit("Couldn't add to the queue: ${`in`.synthora.musicbox.network.networkErrorMessage(e) ?: e.message}")
            } finally {
                _uiState.update { it.copy(isQueueOperationInProgress = false) }
            }
        }
    }

    /** Add songs to the end of the queue. */
    fun addToQueue(tracks: List<Track>) {
        if (JamSession.active) { JamSession.tracks("append", tracks); return }
        if (deferUntilPlaybackTargetReady { addToQueue(tracks) }) return
        if (blockUnavailableAlexaControl()) return
        if (isRemotePhone) { remoteControl("append", buildJsonObject { put("tracks", kotlinx.serialization.json.Json.encodeToJsonElement(kotlinx.serialization.builtins.ListSerializer(Track.serializer()), tracks)) }); return }
        if (tracks.isEmpty()) return
        if (isAlexa) {
            launchEcho { echo.queueAdd(tracks, next = false); _messages.tryEmit("Added to queue") }
            return
        }
        val current = _uiState.value.currentTrack
        if (current == null || _uiState.value.queueIndex < 0) {
            setQueue(tracks, 0)
            return
        }
        viewModelScope.launch {
            _uiState.update { it.copy(isQueueOperationInProgress = true) }
            try {
                val resolved = withContext(Dispatchers.IO) { resolveForPhone(tracks, -1) }
                playbackManager.addToQueue(resolved)
                _messages.tryEmit("Added to queue")
                _uiState.update { it.copy(queue = it.queue + resolved) }
                synchronizePhoneQueue()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e(TAG, "Add to queue failed: ${`in`.synthora.musicbox.network.networkErrorMessage(e) ?: e.message}", e)
                _messages.tryEmit("Couldn't add to the queue: ${`in`.synthora.musicbox.network.networkErrorMessage(e) ?: e.message}")
            } finally {
                _uiState.update { it.copy(isQueueOperationInProgress = false) }
            }
        }
    }

    private fun skipRemote(action: String) {
        if (isRemotePhone) { optimisticRemoteTransport(action); return }
        val previous = echo.state.value.track?.ytVideoId
        skipLoadingJob?.cancel()
        transportLoading.value = true
        skipLoadingJob = viewModelScope.launch {
            try {
                if (isRemotePhone) `in`.synthora.musicbox.services.MobileDeviceConnection.control(_remoteMobileOutput.value, action)
                else echo.command(action)
                kotlinx.coroutines.withTimeout(30_000) {
                    echo.state.first { it.track?.ytVideoId != previous && it.playing && it.confirmed && !it.processing }
                }
            } catch (e: kotlinx.coroutines.TimeoutCancellationException) {
                _messages.tryEmit("Playback has not started. Check the selected device and connection.")
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) { _messages.tryEmit(e.message ?: "Couldn't change the song") }
            finally { if (kotlinx.coroutines.currentCoroutineContext().isActive) transportLoading.value = false }
        }
        // A timeout cancels its child scope; completion still clears this request,
        // while a superseded request cannot clear the next request's spinner.
        val current = skipLoadingJob
        current?.invokeOnCompletion { if (skipLoadingJob === current) transportLoading.value = false }
    }

    private fun clearSelectionForNavigation() {
        if (pendingPlayback.value == null) return
        ++playbackRequestId
        pendingPlaybackJob?.cancel()
        youtubeLinkJob?.cancel()
        radioJob?.cancel()
        pendingPlayback.value = null
    }

    fun skipToNext() {
        if (JamSession.active) { JamSession.command("next"); return }
        if (deferUntilPlaybackTargetReady { skipToNext() }) return
        if (blockUnavailableAlexaControl()) return
        clearSelectionForNavigation()
        cancelPendingYoutubeLink()
        if (isRemotePhone || isAlexa) { skipRemote("next"); return }
        if (isAlexa) {
            launchEcho { echo.command("next") }
            return
        }
        playbackManager.skipToNext()
    }

    fun skipToPrevious() {
        if (JamSession.active) { JamSession.command("previous"); return }
        if (deferUntilPlaybackTargetReady { skipToPrevious() }) return
        if (blockUnavailableAlexaControl()) return
        clearSelectionForNavigation()
        cancelPendingYoutubeLink()
        if (isRemotePhone || isAlexa) { skipRemote("previous"); return }
        if (isAlexa) {
            launchEcho { echo.command("previous") }
            return
        }
        playbackManager.skipToPrevious()
    }

    fun seekTo(positionMs: Long) {
        if (JamSession.active) { JamSession.command("seek", buildJsonObject { put("position_ms", positionMs) }); return }
        if (deferUntilPlaybackTargetReady { seekTo(positionMs) }) return
        if (blockUnavailableAlexaControl()) return
        // A failed/new target must never seek the superseded song still in the renderer.
        pendingPlayback.value?.let { if (playbackManager.snapshot.value.currentId != it.track.uuid) return }
        if (isRemotePhone) { remoteControl("seek", buildJsonObject { put("position_ms", positionMs) }); return }
        if (isAlexa) {
            launchEcho { echo.seek(positionMs) }
            return
        }
        playbackManager.seekTo(positionMs)
        _uiState.update { it.copy(position = positionMs) }
    }

    /** Read the live cursor at command time too; transport never depends on a UI subscriber. */
    internal fun currentPlaybackProgress(): `in`.synthora.musicbox.services.PlaybackProgress {
        val state = uiState.value
        if (JamSession.active) return `in`.synthora.musicbox.services.PlaybackProgress(JamSession.positionMs, state.duration)
        if (isAlexa || isRemotePhone) {
            val echoState = echo.state.value
            if (state.currentTrack?.ytVideoId != echoState.track?.ytVideoId)
                return `in`.synthora.musicbox.services.PlaybackProgress(state.position, state.duration)
            val now = android.os.SystemClock.elapsedRealtime()
            val live = state.copy(position = echoState.livePosition(now))
            val shown = remoteTransportPreview.value?.takeIf { isRemotePhone && it.owner == _remoteMobileOutput.value.owner }
                ?.present(live, now) ?: live
            return `in`.synthora.musicbox.services.PlaybackProgress(shown.position, shown.duration)
        }
        val matches = !`in`.synthora.musicbox.services.PhonePlaybackOwnership.localHandoff &&
            playbackManager.snapshot.value.currentId == state.currentTrack?.uuid && !idlePhoneSelection
        return `in`.synthora.musicbox.services.PlaybackProgress(
            if (matches && state.currentTrack != null) playbackManager.getResumePosition(state.currentTrack.uuid, state.position) else state.position,
            if (matches) playbackManager.getDuration().takeIf { it > 0 } ?: state.duration else state.duration)
    }

    internal fun visiblePlaybackProgress(progress: `in`.synthora.musicbox.services.PlaybackProgress) =
        if (progress.trackId == uiState.value.currentTrack?.uuid && progress.output == _output.value.name) progress
        else currentPlaybackProgress()

    private val timedLyricsVisible = MutableStateFlow(false)
    internal fun setTimedLyricsVisible(visible: Boolean) {
        timedLyricsVisible.value = visible
    }

    val playbackProgress = `in`.synthora.musicbox.services.playbackClock(viewModelScope,
        combine(uiState, _output, playbackManager.cursorRevision, timedLyricsVisible) { state, output, revision, lyricsVisible ->
            `in`.synthora.musicbox.services.PlaybackClockState(state.currentTrack?.uuid, output.name,
                state.isPlaying, state.isLoading, state.position, state.duration,
                if (output == PlaybackOutput.PHONE) revision else 0, lyricsVisible)
        }, read = { currentPlaybackProgress() })

    /** Echo volume (0–100), shown by the player's volume slider. */
    val echoVolume: StateFlow<Int?> = echo.state.map { it.volume }
        .stateIn(viewModelScope, SharingStarted.Eagerly, null)

    fun setEchoVolume(volume: Int) = echo.setVolume(volume)

    /** Route physical keys to the selected output; local keys retain Android's normal behavior. */
    fun adjustSelectedDeviceVolume(direction: Int): Boolean {
        if(JamSession.active)return JamSession.adjustVolume(direction)
        if (!signedIn || _output.value == PlaybackOutput.PHONE) return false
        if (_isSwitchingOutput.value) return true
        return `in`.synthora.musicbox.services.RemoteVolumeControl.adjust(getApplication(), direction)
    }

    fun setRemotePhoneVolume(volume: Int) = `in`.synthora.musicbox.services.RemoteVolumeControl.set(getApplication(), volume)

    private fun setPhoneVolume(percent: Int) {
        val audio = getApplication<Application>().getSystemService(android.content.Context.AUDIO_SERVICE) as android.media.AudioManager
        val maximum = audio.getStreamMaxVolume(android.media.AudioManager.STREAM_MUSIC).coerceAtLeast(1)
        audio.setStreamVolume(android.media.AudioManager.STREAM_MUSIC, `in`.synthora.musicbox.services.volumePercentToStreamIndex(percent, maximum), 0)
    }


    fun removeFromQueue(trackId: String, onComplete: ((Boolean) -> Unit)? = null) {
        if (JamSession.active) { JamSession.command("remove", buildJsonObject { put("entry_id", trackId) }); onComplete?.invoke(true); return }
        if (blockUnavailableAlexaControl()) { onComplete?.invoke(false); return }
        if (isRemotePhone) {
            viewModelScope.launch {
                try {
                    val state = uiState.value
                    val index = state.queue.indexOfFirst { it.uuid == trackId }
                    if (index < 0) { onComplete?.invoke(true); return@launch }
                    if (index == state.queueIndex) { onComplete?.invoke(false); return@launch }
                    `in`.synthora.musicbox.services.MobileDeviceConnection.control(_remoteMobileOutput.value, "remove", buildJsonObject {
                        put("id", trackId); put("index", index)
                        state.queue[index].ytVideoId?.let { put("video_id", it) }
                    })
                    onComplete?.invoke(true)
                }
                catch (e: Exception) { onComplete?.invoke(false); _messages.tryEmit(e.message ?: "Couldn't remove song") }
            }
            return
        }
        viewModelScope.launch {
            // Let the optimistic row finish its collapse; the request survives sheet dismissal.
            if (onComplete != null) delay(280)
            val currentState = uiState.value
            val index = currentState.queue.indexOfFirst { it.uuid == trackId }
            if (index < 0) { onComplete?.invoke(true); return@launch }
            if (index == currentState.queueIndex) { onComplete?.invoke(false); return@launch }
            if (isAlexa) {
                try {
                    echo.queueRemove(index, currentState.queue[index].ytVideoId)
                    onComplete?.invoke(true)
                } catch (e: CancellationException) { throw e }
                catch (e: Exception) {
                    onComplete?.invoke(false)
                    if (e is BackendAuthException) _signedOut.tryEmit(Unit)
                    _messages.tryEmit(`in`.synthora.musicbox.network.networkErrorMessage(e) ?: "Couldn't delete the song. It has been restored.")
                }
                return@launch
            }
            _uiState.update { it.copy(isQueueOperationInProgress = true) }
            try {
                if (!playbackManager.removeFromQueue(trackId)) { onComplete?.invoke(false); return@launch }
                queueManager.removeFromQueue(trackId)
                sharedPhoneQueueReady = false
                val newQueue = currentState.queue.toMutableList().apply { removeAt(index) }
                val newIndex = (if (index < currentState.queueIndex) currentState.queueIndex - 1 else currentState.queueIndex)
                    .coerceIn(0, (newQueue.size - 1).coerceAtLeast(0))
                _uiState.update { it.copy(queue = newQueue, queueIndex = newIndex, currentTrack = newQueue.getOrNull(newIndex)) }
                onComplete?.invoke(true)
                synchronizePhoneQueue()
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) { onComplete?.invoke(false); _messages.tryEmit("Couldn't delete the song. Please retry.") }
            finally { _uiState.update { it.copy(isQueueOperationInProgress = false) } }
        }
    }

    fun moveInQueue(fromIndex: Int, toIndex: Int) {
        if (JamSession.active) { JamSession.command("reorder", buildJsonObject { put("from", fromIndex); put("to", toIndex) }); return }
        if (blockUnavailableAlexaControl()) return
        if (isRemotePhone) { remoteControl("reorder", buildJsonObject { put("from", fromIndex); put("to", toIndex) }); return }
        if (isAlexa) {
            launchEcho { echo.queueReorder(fromIndex, toIndex) }
            return
        }
        viewModelScope.launch {
            _uiState.update { it.copy(isQueueOperationInProgress = true) }

            val currentState = _uiState.value
            val currentQueue = currentState.queue
            val currentQueueIndex = currentState.queueIndex

            if (fromIndex !in currentQueue.indices || toIndex !in currentQueue.indices) {
                _uiState.update { it.copy(isQueueOperationInProgress = false) }
                return@launch
            }

            if (playbackManager.moveInQueue(fromIndex, toIndex)) {
                val newQueue = currentQueue.toMutableList().apply { add(toIndex, removeAt(fromIndex)) }
                var newQueueIndex = currentQueueIndex
                if (fromIndex == currentQueueIndex) {
                    newQueueIndex = toIndex
                } else if (currentQueueIndex in (fromIndex + 1)..toIndex) {
                    newQueueIndex = currentQueueIndex - 1
                } else if (currentQueueIndex in toIndex..<fromIndex) {
                    newQueueIndex = currentQueueIndex + 1
                }

                _uiState.update {
                    it.copy(
                        queue = newQueue,
                        queueIndex = newQueueIndex,
                        currentTrack = newQueue.getOrNull(newQueueIndex),
                        isQueueOperationInProgress = false
                    )
                }
                queueManager.initializeQueue(newQueue, preserveHistory = true)
                synchronizePhoneQueue()
            } else {
                _uiState.update { it.copy(isQueueOperationInProgress = false) }
            }
        }
    }

    override fun onCleared() {
        super.onCleared()
        `in`.synthora.musicbox.services.PlaybackCoordinator.observe(getApplication(), "ui", false)
        playbackManager.release()
        queueManager.cleanup()
    }

    /** Like or un-like the song on the YouTube account. */
    fun toggleFavorite(track: Track) {
        val videoId = track.ytVideoId ?: return
        viewModelScope.launch {
            try {
                AccountRepository.setLiked(videoId, !AccountRepository.isLiked(videoId), track)
            } catch (e: CancellationException) {
                throw e
            } catch (e: BackendAuthException) {
                _signedOut.tryEmit(Unit)
            } catch (e: Exception) {
                _messages.tryEmit("Couldn't update the like: ${`in`.synthora.musicbox.network.networkErrorMessage(e) ?: e.message}")
            }
        }
    }

    // Local playback has a monotonic deadline; remote deadlines live on the
    // server so closing this Activity cannot leave an Echo playing all night.
    val sleepTimerRemaining = playbackManager.sleepTimerRemaining
    private var sleepTimerRequest: Job? = null
    private var sleepTimerServerBacked = false

    private fun installSleepTimer(remaining: Long, local: Boolean = !isAlexa && !isRemotePhone && !JamSession.active) {
        val accountId = `in`.synthora.musicbox.services.AccountScope.current(getApplication())?.id
        val playbackToken = `in`.synthora.musicbox.services.PhonePlaybackOwnership.token
        playbackManager.startSleepTimer(((remaining + 59_999) / 60_000).toInt().coerceIn(1, 180), remaining, enforceLocal = local) {
            if (local && !isAlexa && !isRemotePhone && !JamSession.active &&
                playbackToken == `in`.synthora.musicbox.services.PhonePlaybackOwnership.token &&
                accountId == `in`.synthora.musicbox.services.AccountScope.current(getApplication())?.id) {
                ++playbackRequestId
                pendingPlaybackJob?.cancel()
                youtubeLinkJob?.cancel()
                phoneQueueSyncJob?.cancel()
                playlistBackfillJob?.cancel()
                pendingPlayback.value = null
                playbackManager.cancelPendingStart()
                playbackManager.pause()
                synchronizePhoneQueue()
            }
        }
    }

    fun startSleepTimer(minutes: Int) {
        if (minutes == 0) { cancelSleepTimer(); return }
        if (minutes !in 1..180) { _messages.tryEmit("Choose a timer between 1 and 180 minutes."); return }
        if (_isSwitchingOutput.value) { _messages.tryEmit("Wait for the playback device to finish switching."); return }
        val previousRequest = sleepTimerRequest
        val local = !isAlexa && !isRemotePhone && !JamSession.active
        val account = `in`.synthora.musicbox.services.AccountScope.current(getApplication())?.id
        sleepTimerRequest = viewModelScope.launch {
            previousRequest?.join()
            if (account != `in`.synthora.musicbox.services.AccountScope.current(getApplication())?.id) return@launch
            try {
                if (!`in`.synthora.musicbox.network.NetworkFeedback.online.value) {
                    check(!isAlexa && !isRemotePhone && !JamSession.active) { "Connect to the server to set a remote sleep timer." }
                    check(!sleepTimerServerBacked) { "Reconnect to replace the existing server sleep timer." }
                    installSleepTimer(minutes * 60_000L, local)
                } else {
                    val reply = Backend.post("/api/app/sleep-timer/", buildJsonObject { put("minutes", minutes) }).objectOrEmpty()
                    val remaining = reply.number("remaining_ms")
                    if (!signedIn || account != `in`.synthora.musicbox.services.AccountScope.current(getApplication())?.id) return@launch
                    if (remaining <= 0) {
                        playbackManager.cancelSleepTimer()
                        sleepTimerServerBacked = false
                        return@launch
                    }
                    sleepTimerServerBacked = true
                    installSleepTimer(remaining, local && reply.text("playback_output") == "phone" && reply.text("output_owner") == `in`.synthora.musicbox.services.PhonePlaybackOwnership.ownerId)
                }
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) { _messages.tryEmit(`in`.synthora.musicbox.network.networkErrorMessage(e) ?: e.message ?: "Couldn't set sleep timer") }
        }
    }

    fun refreshSleepTimer() {
        if (!`in`.synthora.musicbox.network.NetworkFeedback.online.value || sleepTimerRequest?.isActive == true) return
        sleepTimerRequest = viewModelScope.launch {
            try {
                val reply = Backend.get("/api/app/sleep-timer/").objectOrEmpty()
                val remaining = reply.number("remaining_ms")
                if (remaining > 0) {
                    sleepTimerServerBacked = true
                    installSleepTimer(remaining, reply.text("playback_output") == "phone" && reply.text("output_owner") == `in`.synthora.musicbox.services.PhonePlaybackOwnership.ownerId)
                } else if (sleepTimerServerBacked) {
                    playbackManager.cancelSleepTimer()
                    sleepTimerServerBacked = false
                }
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) { /* Keep an existing local deadline while offline. */ }
        }
    }

    fun cancelSleepTimer() {
        val previousRequest = sleepTimerRequest
        val account = `in`.synthora.musicbox.services.AccountScope.current(getApplication())?.id
        sleepTimerRequest = viewModelScope.launch {
            previousRequest?.join()
            if (account != `in`.synthora.musicbox.services.AccountScope.current(getApplication())?.id) return@launch
            try {
                if (`in`.synthora.musicbox.network.NetworkFeedback.online.value)
                    Backend.post("/api/app/sleep-timer/", buildJsonObject { put("minutes", 0) })
                else check(!sleepTimerServerBacked) { "Reconnect to cancel the server sleep timer." }
                playbackManager.cancelSleepTimer()
                sleepTimerServerBacked = false
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) { _messages.tryEmit(e.message ?: "Couldn't cancel sleep timer") }
        }
    }


    fun refreshLyrics(track: Track) {
        if (lyricsRefreshJobs[track.uuid]?.isActive == true) return
        val isEcho = isAlexa || isRemotePhone || JamSession.active
        lyricsRefreshJobs[track.uuid] = viewModelScope.launch {
            try {
                val result = withContext(Dispatchers.IO) {
                    fetchLyricsWithRetry {
                        val latest = if (isEcho) track else trackDao.getTrackByUuid(track.uuid)?.toTrack() ?: track
                        LyricsApi.searchLyrics(
                            title = latest.title,
                            artist = latest.artist,
                            duration = latest.durationSec,
                            ytVideoId = latest.ytVideoId
                        )
                    }
                } ?: return@launch

                if (isEcho) {
                    val videoId = track.ytVideoId ?: return@launch
                    _echoLyrics.update {
                        val previous=it[videoId] ?: track
                        it + (videoId to previous.withUpdatedLyrics(
                            syncedLyrics = result.syncedLyrics?.takeIf { s -> `in`.synthora.musicbox.utils.hasTimedLyrics(s) } ?: previous.syncedLyrics,
                            plainLyrics = result.plainLyrics?.takeIf { s -> s.isNotBlank() } ?: previous.plainLyrics
                        ))
                    }
                    return@launch
                }

                val updatedTrack = withContext(Dispatchers.IO) {
                    database.withTransaction {
                        val latest = trackDao.getTrackByUuid(track.uuid)?.toTrack() ?: track
                        val refreshedTrack = latest.withUpdatedLyrics(
                            syncedLyrics = result.syncedLyrics?.takeIf { `in`.synthora.musicbox.utils.hasTimedLyrics(it) } ?: latest.syncedLyrics,
                            plainLyrics = result.plainLyrics?.takeIf { it.isNotBlank() } ?: latest.plainLyrics
                        )
                        trackDao.insertTrack(refreshedTrack.toEntity())
                        refreshedTrack
                    }
                }
                queueManager.replaceTrackInQueue(track.uuid, updatedTrack)
                updateTrackInUiState(updatedTrack)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e(TAG, "Failed to refresh lyrics: ${`in`.synthora.musicbox.network.networkErrorMessage(e) ?: e.message}", e)
            } finally {
                if(lyricsRefreshJobs[track.uuid] === coroutineContext[Job]) lyricsRefreshJobs.remove(track.uuid)
            }
        }
    }

    val equalizerBands = playbackManager.audioEffectController.equalizerBands
    val isEqualizerEnabled = playbackManager.audioEffectController.isEqualizerEnabled

    fun toggleEqualizer(enabled: Boolean) {
        playbackManager.audioEffectController.setEqualizerEnabled(enabled)
    }

    fun setEqualizerBand(bandIndex: Int, level: Int) {
        playbackManager.audioEffectController.setEqualizerBandLevel(bandIndex, level)
    }

    fun resetEqualizer() {
        playbackManager.audioEffectController.resetEqualizer()
    }

    fun getEqualizerLevelRange(): Pair<Int, Int> {
        return playbackManager.audioEffectController.getEqualizerBandLevelRange()
    }

    // Volume Booster
    val boosterLevel = playbackManager.audioEffectController.boosterLevel
    val bassLevel = playbackManager.audioEffectController.bassLevel
    fun setBassLevel(level: Int) = playbackManager.audioEffectController.setBassLevel(level)
    val isBoosterEnabled = playbackManager.audioEffectController.isBoosterEnabled

    fun toggleVolumeBooster(enabled: Boolean) {
        playbackManager.audioEffectController.setBoosterEnabled(enabled)
    }

    fun setVolumeBoosterLevel(level: Int) {
        playbackManager.audioEffectController.setBoosterLevel(level)
    }

    // Volume Normalization
    val isNormalizationEnabled = playbackManager.audioEffectController.isNormalizationEnabled

    fun toggleVolumeNormalization(enabled: Boolean) {
        playbackManager.audioEffectController.setNormalizationEnabled(enabled)
    }

    private val _isRomanizedLyricsEnabled = MutableStateFlow(
        settingsPrefs.getBoolean("romanized_lyrics_enabled", false)
    )
    val isRomanizedLyricsEnabled: StateFlow<Boolean> = _isRomanizedLyricsEnabled.asStateFlow()

    private val _isMiniPlayerLyricsEnabled = MutableStateFlow(
        settingsPrefs.getBoolean("miniplayer_lyrics_enabled", true)
    )
    val isMiniPlayerLyricsEnabled: StateFlow<Boolean> = _isMiniPlayerLyricsEnabled.asStateFlow()

    fun toggleRomanizedLyrics() {
        val enabled = !_isRomanizedLyricsEnabled.value
        _isRomanizedLyricsEnabled.value = enabled
        settingsPrefs.edit { putBoolean("romanized_lyrics_enabled", enabled) }
    }

    fun toggleMiniPlayerLyrics(enabled: Boolean) {
        _isMiniPlayerLyricsEnabled.value = enabled
        settingsPrefs.edit { putBoolean("miniplayer_lyrics_enabled", enabled) }
    }

    private val _recommendationCount =
        MutableStateFlow(settingsPrefs.getInt("recommendation_count", 5))
    val recommendationCount: StateFlow<Int> = _recommendationCount.asStateFlow()

    fun setRecommendationCount(count: Int) {
        val clampedCount = count.coerceIn(3, 15)
        _recommendationCount.value = clampedCount
        settingsPrefs.edit { putInt("recommendation_count", clampedCount) }
    }

    private suspend fun loadRestoredQueue() {
        val request = playbackRequestId
        try {
            val prefs = getApplication<Application>().getSharedPreferences(
                "playback_state_prefs",
                android.content.Context.MODE_PRIVATE
            )
            if (!prefs.getBoolean("has_saved_state", false)) return
            val trackIds = prefs.getString("queue_track_ids", "") ?: ""
            val savedIndex = prefs.getInt("queue_start_index", 0)
            val savedPosition = prefs.getLong("playback_position", 0L).coerceAtLeast(0)
            if (trackIds.isEmpty()) return

            val tracks = withContext(Dispatchers.IO) {
                val ids = trackIds.split(",")
                val found = ids.distinct().chunked(500).flatMap { trackDao.getTracksByUuids(it) }
                    .associate { it.uuid to it.toTrack() }
                ids.mapNotNull(found::get)
            }
            if (tracks.isNotEmpty() && request == playbackRequestId && _uiState.value.queue.isEmpty()) {
                val index = savedIndex.coerceIn(tracks.indices)
                val currentTrack = tracks[index]
                _uiState.update {
                    it.copy(
                        queue = tracks,
                        queueIndex = index,
                        currentTrack = currentTrack,
                        position = savedPosition,
                        duration = currentTrack.durationSec * 1000L
                    )
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "Failed to load restored queue: ${`in`.synthora.musicbox.network.networkErrorMessage(e) ?: e.message}", e)
        }
    }

    enum class QueueTool { SHUFFLE_UPCOMING, SORT_UPCOMING, CLEAR_PLAYED }

    /** Power tools for the phone queue. The playing song and its position are untouched. */
    fun applyQueueTool(tool: QueueTool) {
        if (JamSession.active) {
            JamSession.command(when(tool) { QueueTool.SHUFFLE_UPCOMING -> "reshuffle"; QueueTool.SORT_UPCOMING -> "sort"; QueueTool.CLEAR_PLAYED -> "clear_played" }); return
        }
        if (blockUnavailableAlexaControl()) return
        if (isRemotePhone) { remoteControl("tool", buildJsonObject { put("tool", tool.name) }); return }
        if (isAlexa) {
            if (tool == QueueTool.SHUFFLE_UPCOMING) launchEcho { echo.shuffle() }
            return
        }
        val state = _uiState.value
        val current = state.currentTrack ?: return
        val index = state.queueIndex
        val queue = state.queue
        if (index !in queue.indices) return
        val played = queue.take(index)
        val upcoming = queue.drop(index + 1)
        val newQueue = when (tool) {
            QueueTool.SHUFFLE_UPCOMING -> played + current + upcoming.shuffled()
            QueueTool.SORT_UPCOMING -> played + current + upcoming.sortedBy { it.title.lowercase() }
            QueueTool.CLEAR_PLAYED -> listOf(current) + upcoming
        }
        val newIndex = newQueue.indexOfFirst { it.uuid == current.uuid }
        _uiState.update { it.copy(queue = newQueue, queueIndex = newIndex) }
        sharedPhoneQueueReady = false
        playbackManager.replaceUpcoming(newQueue, newIndex)
        synchronizePhoneQueue()
        Toast.makeText(
            getApplication(),
            when (tool) {
                QueueTool.SHUFFLE_UPCOMING -> "Shuffled ${upcoming.size} upcoming songs"
                QueueTool.SORT_UPCOMING -> "Upcoming songs sorted A–Z"
                QueueTool.CLEAR_PLAYED -> "Cleared ${played.size} played songs"
            },
            Toast.LENGTH_SHORT
        ).show()
    }

    /** Save the queue as a new playlist on the YouTube account. */
    fun saveQueueAsPlaylist() {
        val queue = uiState.value.queue.filter { !it.ytVideoId.isNullOrBlank() }
        if (queue.isEmpty()) return
        viewModelScope.launch {
            val name = "Queue " + java.text.SimpleDateFormat("MMM d, HH:mm", java.util.Locale.getDefault()).format(java.util.Date())
            try {
                val created = Backend.post("/api/library/playlists/", JsonObject(mapOf("name" to JsonPrimitive(name)))).objectOrEmpty()
                val playlistId = created.text("playlistId", "playlist_id", "id")
                require(playlistId.isNotBlank()) { "The server didn't return the new playlist" }
                queue.forEach { track ->
                    Backend.post("/api/library/playlists/$playlistId/tracks",
                        JsonObject(mapOf("video_id" to JsonPrimitive(track.ytVideoId!!))))
                }
                _messages.tryEmit("Saved ${queue.size} songs as \"$name\"")
            } catch (e: CancellationException) {
                throw e
            } catch (e: BackendAuthException) {
                _signedOut.tryEmit(Unit)
            } catch (e: Exception) {
                _messages.tryEmit("Couldn't save the playlist: ${`in`.synthora.musicbox.network.networkErrorMessage(e) ?: e.message}")
            }
        }
    }

    companion object {
        private const val TAG = "MusicViewModel"
        private const val KEY_OUTPUT = "playback_output"
        private const val ECHO_PREFIX = "echo:"
        /** Server `extend`/bulk-append sized chunks: small POSTs that stay resumable. */
        internal const val PLAYLIST_BACKFILL_CHUNK = 200
    }
}

internal fun withPendingPlayback(state: MusicUiState, pending: Track?, selectedIndex: Int? = null, loading: Boolean = true, error: String? = null): MusicUiState {
    if (pending == null) return state
    val index = selectedIndex?.takeIf { state.queue.getOrNull(it)?.uuid == pending.uuid }
        ?: state.queue.indexOfFirst { it.uuid == pending.uuid }
    return state.copy(currentTrack = pending, queueIndex = index, position = 0L,
        duration = pending.durationSec * 1000L, isPlaying = false, isLoading = loading, error = error)
}

/**
 * Songs that backfill Up Next behind an already-playing fast start.
 *
 * Ordered mode keeps playlist order after the playing song (no wrap-around,
 * like tapping through a playlist); shuffle mode returns every other song in
 * random order with the playing song kept first by the caller. When the
 * playing song is no longer in the fetched list (playlist edited meanwhile),
 * every other song is returned so Up Next still fills. Pure: unit-tested.
 */
fun playlistRemainder(all: List<Track>, selectedVideoId: String, shuffle: Boolean, selectedIndex: Int? = null): List<Track> {
    val index = selectedIndex?.takeIf { it in all.indices && all[it].ytVideoId == selectedVideoId }
        ?: all.indexOfFirst { it.ytVideoId == selectedVideoId }
    if (shuffle) {
        // Shuffled Up Next is every other song in random order; only the
        // playing occurrence itself is excluded.
        val rest = if (index < 0) all.filter { it.ytVideoId != selectedVideoId }
            else all.filterIndexed { i, _ -> i != index }
        return rest.shuffled()
    }
    return if (index < 0) all.filter { it.ytVideoId != selectedVideoId }
        else all.drop(index + 1)
}

internal fun reconcilePhonePlayback(state: MusicUiState, queue: List<Track>, currentId: String): MusicUiState {
    val index = queue.indexOfFirst { it.uuid == currentId }
    if (index < 0) return state
    val track = queue[index]
    val changed = state.currentTrack?.uuid != currentId
    return state.copy(queue = queue, queueIndex = index, currentTrack = track,
        position = if (changed) 0 else state.position, duration = track.durationSec * 1000L)
}

/** Selection and queue position must agree before an optimistic song can be released. */
internal fun selectionPresented(state: MusicUiState, trackId: String, index: Int?): Boolean {
    if (state.currentTrack?.uuid != trackId) return false
    if (index == null) return true
    val expected = index.takeIf { state.queue.getOrNull(it)?.uuid == trackId }
        ?: state.queue.indexOfFirst { it.uuid == trackId }
    return expected >= 0 && state.queueIndex == expected
}

/** An empty server serial after restart must not strand a saved queue on an offline Echo. */
internal fun unavailableEchoSerial(devices: List<`in`.synthora.musicbox.services.EchoDevice>, selected: String): String? =
    devices.firstOrNull { it.serial == selected && !it.online }?.serial
        ?: devices.takeIf { it.isNotEmpty() && it.none { device -> device.online } }?.first()?.serial
