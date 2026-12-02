package `in`.synthora.musicbox.services

import android.content.SharedPreferences
import android.os.SystemClock
import `in`.synthora.musicbox.utils.SafeLog as Log
import `in`.synthora.musicbox.models.Track
import `in`.synthora.musicbox.network.Backend
import `in`.synthora.musicbox.network.AlexaBackendApi
import `in`.synthora.musicbox.network.BackendAuthException
import `in`.synthora.musicbox.network.BrowseParser
import `in`.synthora.musicbox.network.array
import `in`.synthora.musicbox.network.flag
import `in`.synthora.musicbox.network.metadata
import `in`.synthora.musicbox.network.number
import `in`.synthora.musicbox.network.objectOrEmpty
import `in`.synthora.musicbox.network.text
import `in`.synthora.musicbox.network.toTrack
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

data class EchoDevice(val serial: String, val name: String, val online: Boolean, val controllable: Boolean = true)

/**
 * Echo playback through the server's web-remote endpoints: device list, now-playing polling
 * (every 3 s while the app is open, 10 s in the background, like the web remote), transport,
 * volume and the shared queue.
 */
class EchoController(
    private val scope: CoroutineScope,
    private val prefs: SharedPreferences,
    private val onError: (String) -> Unit,
    private val onSignedOut: () -> Unit,
    private val read: suspend (String, Map<String, String>) -> JsonElement = Backend::get,
    private val write: suspend (String, JsonObject) -> JsonElement = Backend::post,
    private val snapshotDispatcher: kotlinx.coroutines.CoroutineDispatcher = kotlinx.coroutines.Dispatchers.Default,
    private val events: (String) -> kotlinx.coroutines.flow.Flow<JsonObject> = Backend::playbackEvents
) {
    private val _devices = MutableStateFlow<List<EchoDevice>>(emptyList())
    val devices: StateFlow<List<EchoDevice>> = _devices.asStateFlow()

    private val _serial = MutableStateFlow(prefs.getString(KEY_SERIAL, "").orEmpty())
    val serial: StateFlow<String> = _serial.asStateFlow()

    private val _alexaAccessEnabled = MutableStateFlow(false)
    val alexaAccessEnabled: StateFlow<Boolean> = _alexaAccessEnabled.asStateFlow()

    private fun applyAccess(enabled: Boolean) {
        _alexaAccessEnabled.value = enabled
        AmazonAccess.update(enabled)
        if (!enabled) {
            _devices.value = emptyList()
            _amazonConnected.value = null
            setSerial("")
        }
    }

    /** Amazon session on the server: null until known. */
    private val _amazonConnected = MutableStateFlow<Boolean?>(null)
    val amazonConnected: StateFlow<Boolean?> = _amazonConnected.asStateFlow()

    private val _state = MutableStateFlow(EchoState())
    val state: StateFlow<EchoState> = _state.asStateFlow()
    fun setLyricsControlOffset(entry:String,offset:Long) {
        _state.update{if(it.track?.uuid==entry && it.sharedOutput.mode!="phone")it.copy(lyricsControlOffsetMs=offset) else it}
    }


    private var pollJob: Job? = null
    private var eventJob: Job? = null
    private var eventGeneration = 0L
    private val snapshotLock = Mutex()
    private var eventConnected = false
    private var retainEvents = false
    internal fun hasLiveEvents(): Boolean = eventConnected && SystemClock.elapsedRealtime() - lastEventAt < 45_000
    internal fun observeEvents(active: Boolean) {
        retainEvents = active
        if (active) startEvents()
        else if (pollJob?.isActive != true) { eventJob?.cancel(); eventJob = null; eventConnected = false }
    }
    private var lastEventAt = 0L
    private val eventOrder = PlaybackEventOrder()
    private var lastErrorId = ""

    private fun startEvents() {
        if (eventJob?.isActive == true) return
        val generation = ++eventGeneration
        eventJob = scope.launch {
            var failures = 0
            while (isActive) {
                val selected = _serial.value
                var retryAfter = 0L
                var unsupported = false
                try {
                    events(selected).collect { envelope ->
                        if (generation != eventGeneration || selected != _serial.value) return@collect
                        val snapshot = envelope["state"] as? JsonObject ?: return@collect
                        if (selected == _serial.value && apply(snapshot)) {
                            eventConnected = true
                            lastEventAt = SystemClock.elapsedRealtime()
                            failures = 0
                            MobileDeviceConnection.acceptPlaybackEvent(snapshot)
                            handleStateSideEffects(snapshot)
                        }
                    }
                } catch (e: CancellationException) { throw e }
                catch (e: BackendAuthException) {
                    // Older servers reject unknown event routes with 401, even
                    // for a valid owner cookie. An optional channel cannot
                    // establish that the account session itself has expired.
                    if (eventSessionExpired(generation)) {
                        onSignedOut()
                        return@launch
                    }
                    unsupported = true
                }
                catch (e: Exception) {
                    val http = e as? `in`.synthora.musicbox.network.BackendHttpException
                    unsupported = http?.statusCode in listOf(404, 405, 426)
                    retryAfter = http?.retryAfterMs ?: 0
                } finally { if (generation == eventGeneration) eventConnected = false }
                failures++
                delay(eventReconnectDelay(failures, unsupported, retryAfter) + kotlin.random.Random.nextLong(0, 500))
            }
        }
    }

    private suspend fun eventSessionExpired(generation: Long): Boolean {
        val epoch = mutationEpoch
        return try {
            withTimeoutOrNull(5_000) { read("/api/account", emptyMap()) }
            false
        } catch (e: CancellationException) {
            throw e
        } catch (e: BackendAuthException) {
            generation == eventGeneration && epoch == mutationEpoch
        } catch (_: Exception) {
            // Offline, proxy errors and timeouts do not revoke a saved login.
            false
        }
    }

    private fun handleStateSideEffects(np: JsonObject) {
        val message = np["playback_error"].objectOrEmpty().text("message")
        val errorId = np.text("playback_error_id")
        if (message.isNotBlank() && (errorId.isBlank() || errorId != lastErrorId)) {
            lastErrorId = errorId
            onError(message)
        }
        if (np["liked_version"] is JsonPrimitive) {
            val version = np.number("liked_version")
            if (version != likedVersion) {
                likedVersion = version
                scope.launch { safely { AccountRepository.refreshLiked() } }
            }
        }
    }

    private var pollingForeground = false
    private val pollLock = Mutex()
    private val transportLock = Mutex()
    private var seekIntent = 0L
    private var pendingSeek: EchoSeekPreview? = null
    private var transportIntent = 0L
    private var transportConfirmationJob: Job? = null
    private var lastVolumeRefresh = 0L
    private var likedVersion: Long? = null
    private var mutationEpoch = 0L
    private var refreshedAt = 0L
    // Monotonic play-intent sequence: lets the server drop a superseded switch
    // that arrives out of order instead of playing stale tracks in turn.
    var playQueueSession = ""
        private set
    private var playIntentSeq = prefs.getLong("play_intent_seq", 0L)
    private val intentClient = prefs.getString("play_intent_client", null) ?: java.util.UUID.randomUUID().toString().also {
        prefs.edit().putString("play_intent_client", it).apply()
    }
    private fun nextPlayIntent(): Long {
        playIntentSeq = maxOf(System.currentTimeMillis(), playIntentSeq + 1)
        prefs.edit().putLong("play_intent_seq", playIntentSeq).apply()
        return playIntentSeq
    }

    // Keep the local volume preview while Amazon reports its previous value.
    private var volumeJob: Job? = null
    private var volumeGraceUntil = 0L
    private var volumeSeq = 0

    val selectedDevice: EchoDevice? get() = _devices.value.firstOrNull { it.serial == _serial.value }

    /** Load the Echo list and the current now-playing in one request. */
    suspend fun loadDevices(): Boolean {
        val epoch = mutationEpoch
        val saved = _serial.value
        val init = read("/alexa/init/", if (saved.isNotBlank()) mapOf("serial" to saved) else emptyMap()).objectOrEmpty()
        if (epoch != mutationEpoch) return false
        applyAccess(init.flag("alexa_access_enabled"))
        if (!_alexaAccessEnabled.value) return false
        val loggedIn = init["status"].objectOrEmpty().flag("logged_in")
        _amazonConnected.value = loggedIn
        val list = init.array("devices").map { it.objectOrEmpty() }.map {
            EchoDevice(it.text("serial"), it.text("name").ifBlank { it.text("serial") }, it.flag("online"), !it.flag("logged_out"))
        }.filter { it.serial.isNotBlank() }
        _devices.value = list
        val online = list.filter { it.online }
        val chosen = online.firstOrNull { it.serial == saved }?.serial ?: online.firstOrNull { it.serial == init.text("serial") }?.serial ?: online.firstOrNull()?.serial.orEmpty()
        if (chosen != _serial.value) setSerial(chosen)
        init["now_playing"]?.let { np -> if (np is JsonObject) apply(np) }
        return list.any { it.online }
    }

    /** Refresh presence without changing playback, artwork or the selected output. */
    suspend fun refreshDeviceStatus() {
        val epoch = mutationEpoch
        val access = read("/api/account", emptyMap()).objectOrEmpty()
        if (epoch != mutationEpoch) return
        applyAccess(access.flag("alexa_access_enabled"))
        if (!_alexaAccessEnabled.value) return
        val response = read("/alexa/devices/", emptyMap()).objectOrEmpty()
        if (epoch != mutationEpoch) return
        response["amazon_connected"]?.let { _amazonConnected.value = response.flag("amazon_connected") }
        _devices.value = response.array("devices").map { it.objectOrEmpty() }.map {
            EchoDevice(it.text("serial"), it.text("name").ifBlank { it.text("serial") }, it.flag("online"), !it.flag("logged_out"))
        }.filter { it.serial.isNotBlank() }
    }

    fun select(serial: String, refreshAfter: Boolean = true) {
        if (serial == _serial.value) return
        setSerial(serial)
        _state.value = EchoState()
        if (refreshAfter) scope.launch { safely { refresh(force = true) } }
    }

    private fun setSerial(serial: String) {
        pendingSeek = null
        seekIntent++
        transportIntent++
        transportConfirmationJob?.cancel()
        mutationEpoch++
        refreshedAt = 0L
        volumeJob?.cancel()
        volumeSeq++
        volumeGraceUntil = 0L
        lastVolumeRefresh = 0L
        eventJob?.cancel(); eventJob = null; eventConnected = false
        eventOrder.reset()
        _serial.value = serial
        if (retainEvents || pollJob?.isActive == true) startEvents()
        prefs.edit().putString(KEY_SERIAL, serial).apply()
    }

    /** Poll now-playing while the app is visible ([foreground]) or slower in the background. */
    fun startPolling(foreground: Boolean) {
        val resumed = foreground && !pollingForeground
        pollingForeground = foreground
        if (resumed && pollJob?.isActive == true) scope.launch { safely { refresh(force = true) } }
        startEvents()
        if (pollJob?.isActive == true) return
        pollJob = scope.launch {
            val changes=kotlinx.coroutines.channels.Channel<Unit>(kotlinx.coroutines.channels.Channel.CONFLATED)
            val presence=launch { MobileDeviceConnection.changes.collect { changes.trySend(Unit) } }
            try {
            var failures = 0
            var lastPresenceRefresh = 0L
            while (isActive) {
                changes.tryReceive()
                try {
                    val liveEvents = eventConnected && SystemClock.elapsedRealtime() - lastEventAt < 45_000
                    if (!liveEvents) refresh()
                    val presenceNow = android.os.SystemClock.elapsedRealtime()
                    val presenceInterval = if (selectedDevice?.online == false) 5_000L else 30_000L
                    if (pollingForeground && presenceNow - lastPresenceRefresh >= presenceInterval) {
                        lastPresenceRefresh = presenceNow
                        safely { refreshDeviceStatus() }
                    }
                    failures = 0
                } catch (e: CancellationException) {
                    throw e
                } catch (e: BackendAuthException) {
                    onSignedOut()
                    return@launch
                } catch (e: Exception) {
                    failures++
                    Log.w(TAG, "Now-playing poll failed")
                }
                val interval=if (eventConnected && SystemClock.elapsedRealtime() - lastEventAt < 45_000) 30_000L else remotePollDelayMs(pollingForeground, _state.value.playing, _state.value.processing, failures,MobileDeviceConnection.hasLivePresence())
                if(failures>0) delay(interval) else withTimeoutOrNull(interval) { changes.receive() }
            }
            } finally { presence.cancel();changes.close() }
        }
    }

    fun stopPolling() {
        if (!retainEvents) { eventJob?.cancel(); eventJob = null; eventConnected = false }
        pollJob?.cancel()
        pollJob = null
        pollingForeground = false
    }

    /** One now-playing poll (and a volume read every 15 s). */
    suspend fun refresh(force: Boolean = false, stateOnly: Boolean = false) {
        val serial = _serial.value.ifBlank { return }
        if (!force && SystemClock.elapsedRealtime() - refreshedAt < 200) return
        val np = pollLock.withLock {
            val epoch = mutationEpoch
            val response = read("/alexa/now_playing/", mapOf("serial" to serial, "queue_version" to _state.value.queueVersion.toString())).objectOrEmpty()
            if (serial != _serial.value || epoch != mutationEpoch) null
            else {
                val accepted = apply(response)
                // Decoding suspends. A command or sign-out can invalidate the
                // poll while apply() is off-thread, including its side effects.
                if (!accepted || serial != _serial.value || epoch != mutationEpoch) null
                else response.also { refreshedAt = SystemClock.elapsedRealtime() }
            }
        } ?: return
        if (serial != _serial.value) return
        if (!stateOnly) handleStateSideEffects(np)
        if (stateOnly) return
        val now = SystemClock.elapsedRealtime()
        if (force || now - lastVolumeRefresh > (if (_state.value.playing && pollingForeground) 15_000 else 60_000)) {
            lastVolumeRefresh = now
            val epoch = mutationEpoch
            // Volume/account refresh must never hold up playback confirmation.
            val readSequence = volumeSeq
            scope.launch { safely {
                val volume = read("/alexa/volume/", mapOf("serial" to serial)).objectOrEmpty()
                val value = (volume["volume"] as? JsonPrimitive)?.intOrNull
                if (epoch == mutationEpoch && serial == _serial.value && readSequence == volumeSeq && value != null && SystemClock.elapsedRealtime() >= volumeGraceUntil) {
                    _state.update { it.copy(volume = value.coerceIn(0, 100)) }
                }
            } }
        }
    }

    private suspend fun apply(np: JsonObject): Boolean = snapshotLock.withLock { applySnapshot(np) }

    private suspend fun applySnapshot(np: JsonObject): Boolean {
        val epoch = mutationEpoch
        val serverEpoch = np.text("event_epoch")
        val serverRevision = np.number("event_revision")
        if (!eventOrder.accepts(serverEpoch, serverRevision)) return false
        val now = SystemClock.elapsedRealtime()
        val previous = _state.value
        val preserveVolume = now < volumeGraceUntil
        val parsed = kotlinx.coroutines.withContext(snapshotDispatcher) {
            parseEchoSnapshot(np, now, previous.volume, preserveVolume, previous.queue, previous)
        }
        if (epoch != mutationEpoch || !eventOrder.accepts(serverEpoch, serverRevision)) return false
        if (parsed.sharedOutput.olderThan(MobileDeviceConnection.output.value)) return false
        if (!parsed.supersedes(previous)) return false
        // A pause, close or volume preview during decoding wins over this response.
        val preview = pendingSeek
        val reconciled = preview?.reconcile(parsed, now) ?: parsed
        val accepted = _state.compareAndSet(previous, reconciled)
        if (accepted) {
            eventOrder.accepted(serverEpoch, serverRevision)
            np["alexa_access_enabled"]?.let { applyAccess(np.flag("alexa_access_enabled")) }
            np["amazon_connected"]?.let { if (it.toString() != "null") _amazonConnected.value = np.flag("amazon_connected") }
            val shared = parsed.sharedOutput
            if (_alexaAccessEnabled.value && shared.mode == "alexa" && np["remote_control_available"]?.toString() == "false" && parsed.playing && shared.serial.isNotBlank()) {
                val known = _devices.value.firstOrNull { it.serial == shared.serial }
                _devices.value = _devices.value.filter { it.serial != shared.serial } + EchoDevice(shared.serial, known?.name ?: "Alexa", true, false)
            } else if (shared.mode == "phone") {
                _devices.value = _devices.value.filter { it.controllable }
            }
        }
        if (accepted && preview != null && reconciled === parsed && pendingSeek === preview)
            pendingSeek = null
        return accepted
    }

    suspend fun applySharedSnapshot(snapshot: JsonObject) { apply(snapshot) }

    suspend fun refreshSharedPhone() {
        val epoch = mutationEpoch
        val np = read("/alexa/now_playing/", mapOf("serial" to "phone",
            "queue_version" to _state.value.queueVersion.toString())).objectOrEmpty()
        if (epoch == mutationEpoch) apply(np)
    }

    fun phoneDisconnected(output: SharedPlaybackOutput) {
        val now = SystemClock.elapsedRealtime()
        _state.update { old -> old.withDisconnectedPhone(output, now) }
    }

    private fun requireSerial(): String =
        _serial.value.ifBlank { throw IllegalStateException("Choose an Echo device first") }

    private suspend fun send(path: String, body: JsonObject) { sendReply(path,body) }

    private suspend fun sendReply(path: String, body: JsonObject):JsonElement {
        mutationEpoch++
        refreshedAt = 0
        try { return write(path, body) }
        finally { mutationEpoch++; refreshedAt = 0 }
    }

    suspend fun command(action: String, refreshAfter: Boolean = true, expectedPhoneToken: String? = null, nativeHandoffPause: Boolean = false) {
        pendingSeek = null
        seekIntent++
        val previous = _state.value
        val transport = action == "play" || action == "pause"
        val intent = if (transport) ++transportIntent else transportIntent
        // Update before acquiring the lock: even three rapid taps must each
        // reverse the latest requested direction, not the last HTTP response.
        if (transport) _state.update {
            val now = SystemClock.elapsedRealtime()
            it.copy(playing = action == "play", positionMs = it.livePosition(now),
                anchoredAt = now, clockAdjustmentDurationMs = 0, processing = true, confirmed = false)
        }
        transportLock.withLock {
            // Keep an in-flight Amazon request ordered, but drop obsolete queued taps.
            if (transport && intent != transportIntent) return@withLock
            if (transport) {
                transportConfirmationJob?.cancel()
                val targetSerial = _serial.value
                transportConfirmationJob = scope.launch {
                    withTimeoutOrNull(4_000) {
                        repeat(8) {
                            delay(250)
                            if (intent != transportIntent || _serial.value != targetSerial) return@withTimeoutOrNull
                            safely { refresh(force = true, stateOnly = true) }
                            if (transportStateSettled(_state.value, action == "play")) return@withTimeoutOrNull
                        }
                    }
                }
            }
            try {
                send("/alexa/command/", buildJsonObject {
                    put("serial", requireSerial()); put("action", action)
                    if (action == "pause" && nativeHandoffPause) put("native_handoff", true)
                    if (expectedPhoneToken != null) {
                        put("output_owner", PhonePlaybackOwnership.ownerId); put("output_token", expectedPhoneToken)
                        put("phone_paused", true)
                    }
                })
            } catch (e: Exception) {
                if (transport && intent == transportIntent) {
                    _state.update { current ->
                        if (transportStateSettled(current, action == "play")) current
                        else previous.copy(volume = current.volume)
                    }
                }
                throw e
            } finally {
                if (refreshAfter && (!transport || intent == transportIntent)) {
                    if (transport) scope.launch { safely { refresh(force = true, stateOnly = true) } }
                    else refreshSoon()
                }
            }
        }
    }

    suspend fun seek(positionMs: Long, refreshAfter: Boolean = true, expectedPhoneToken: String? = null) {
        val serial = requireSerial()
        val previous = _state.value
        val position = positionMs.coerceIn(0, if (previous.durationMs > 0) (previous.durationMs - 1_000).coerceAtLeast(0) else Long.MAX_VALUE)
        val intent = ++seekIntent
        val now = SystemClock.elapsedRealtime()
        pendingSeek = EchoSeekPreview(previous, position, Long.MAX_VALUE)
        _state.value = previous.copy(positionMs = position, anchoredAt = now, clockAdjustmentDurationMs = 0,
            processing = previous.playing, confirmed = !previous.playing)
        transportLock.withLock {
            if (intent != seekIntent || serial != _serial.value) return@withLock
            try {
                send("/alexa/seek/", buildJsonObject {
                    put("serial", serial); put("position_ms", position)
                    // New servers acknowledge the fenced/coalesced intent without
                    // holding later scrubs behind Amazon's spoken-command round trip.
                    put("async", true)
                    previous.track?.ytVideoId?.let { put("video_id", it) }
                    if (previous.index >= 0) put("expected_queue_index", previous.index)
                    if (expectedPhoneToken != null) {
                        put("output_owner", PhonePlaybackOwnership.ownerId); put("output_token", expectedPhoneToken)
                        put("phone_paused", true)
                    }
                })
                if (intent == seekIntent && serial == _serial.value)
                    pendingSeek = pendingSeek?.copy(until = SystemClock.elapsedRealtime() + 8_000)
            } catch (e: Exception) {
                if (intent == seekIntent && serial == _serial.value) {
                    val unconfirmed = pendingSeek != null
                    pendingSeek = null
                    if (unconfirmed) _state.update {
                        if (it.track?.ytVideoId == previous.track?.ytVideoId && it.index == previous.index)
                            it.copy(positionMs = previous.livePosition(), anchoredAt = SystemClock.elapsedRealtime(),
                                clockAdjustmentDurationMs = 0, playing = previous.playing,
                                confirmed = previous.confirmed, processing = previous.processing)
                        else it
                    }
                }
                throw e
            } finally {
                if (refreshAfter && intent == seekIntent && serial == _serial.value) refreshSoon()
            }
        }
    }

    /** Send the first change immediately and keep only the latest pending value. */
    fun setVolume(volume: Int) {
        val serial = _serial.value.ifBlank { return }
        val target = volume.coerceIn(0, 100)
        val sending = volumeJob?.isActive == true
        if (sending && _state.value.volume == target) return
        volumeSeq++
        volumeGraceUntil = Long.MAX_VALUE
        _state.update { it.copy(volume = target) }
        if (sending) return

        volumeJob = scope.launch {
            while (_serial.value == serial && prefs.getString("playback_output", "PHONE") == "ALEXA") {
                val seq = volumeSeq
                val value = _state.value.volume ?: break
                try {
                    write("/alexa/command/", buildJsonObject {
                        put("serial", serial); put("action", "volume"); put("value", value)
                    })
                    if (seq == volumeSeq) {
                        volumeGraceUntil = SystemClock.elapsedRealtime() + VOLUME_GRACE_MS
                        return@launch
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    if (_serial.value != serial) return@launch
                    if (seq == volumeSeq) {
                        volumeGraceUntil = 0
                        onError(e.message ?: "Couldn't change the volume")
                        lastVolumeRefresh = 0
                        scope.launch { safely { refresh(force = true) } }
                        return@launch
                    }
                }
            }
            if (_serial.value == serial) volumeGraceUntil = 0
        }
    }

    /** Replace the Echo queue with [tracks] and start at [index]. */
    suspend fun playQueue(tracks: List<Track>, index: Int) {
        val playable = tracks.filter { !it.ytVideoId.isNullOrBlank() }
        val start = tracks.getOrNull(index)
        require(playable.isNotEmpty()) { "Nothing to play" }
        val seq = nextPlayIntent()
        send("/alexa/play_queue/", buildJsonObject {
            put("serial", requireSerial())
            put("queue_items", JsonArray(playable.map { it.metadata() }))
            put("start_index", playable.indexOf(start).coerceAtLeast(0))
            put("suppress_radio", playable.size > 1)
            put("intent_seq", seq)
            put("intent_client", intentClient)
            // The app never reads this response body (state arrives via polling).
            put("brief_response", true)
        })
        refreshSoon()
    }

    /** Install the paused shared cursor, then use the same Resume path as the web player. */
    suspend fun transferQueue(tracks: List<Track>, index: Int, positionMs: Long, playing: Boolean, expectedPhoneToken: String? = null, reuseSharedQueue: Boolean = false) {
        val playable = tracks.filter { !it.ytVideoId.isNullOrBlank() }
        val selected = tracks.getOrNull(index)
        require(playable.isNotEmpty()) { "Nothing to play" }
        val targetIndex = playable.indexOf(selected).coerceAtLeast(0)
        val videoId = requireNotNull(playable[targetIndex].ytVideoId)
        var transferred = false
        if (expectedPhoneToken != null && reuseSharedQueue) {
            try {
                send("/api/app/devices/", pausedEchoHandoff(PhonePlaybackOwnership.ownerId, expectedPhoneToken,
                    requireSerial(), videoId, playable[targetIndex].uuid, positionMs, playing))
                transferred = true
            } catch (error: `in`.synthora.musicbox.network.BackendHttpException) {
                // Older servers reject the new action before changing ownership.
                if (error.statusCode != 400 && error.statusCode != 404) throw error
            }
        }
        if (!transferred) startTransferredAlexaQueue(playing,
            installPaused = {
                check(expectedPhoneToken == null || PhonePlaybackOwnership.permitsPlayback(expectedPhoneToken)) { "A newer phone play superseded this switch." }
                AlexaBackendApi.updateQueue(if (reuseSharedQueue) "current" else "start", videoId,
                    if (reuseSharedQueue) emptyList() else playable.map(AlexaBackendApi::backendTrack),
                    playing = false, positionMs = positionMs.coerceAtLeast(0), queueIndex = targetIndex,
                    buffering = false, expectedToken = expectedPhoneToken ?: PhonePlaybackOwnership.token,
                    currentEntryId = playable[targetIndex].uuid)
            },
            resume = { command("play", refreshAfter = false, expectedPhoneToken = expectedPhoneToken) },
            keepPaused = { seek(positionMs, refreshAfter = false, expectedPhoneToken = expectedPhoneToken) })
        if (playing) {
            check(awaitPlaying(videoId)) {
                "The Echo did not confirm playback. Playback stayed on the original device."
            }
        } else refresh(stateOnly = true)
    }

    /** Jam follows the account's selected Echo, never a phone ownership lease. */
    suspend fun followJamQueue(tracks: List<Track>, index: Int, positionMs: Long, playing: Boolean, preserveCurrent: Boolean) {
        require(index in tracks.indices) { "Choose a song in the Jam queue" }
        val serial=requireSerial()
        val output=read("/api/app/output/",emptyMap()).objectOrEmpty()
        check(output.text("playback_output")=="alexa" && output.text("output_serial")==serial) { "Playback output changed. Refresh devices." }
        val current=_state.value
        val keep=preserveCurrent && current.track?.ytVideoId==tracks[index].ytVideoId
        if(!playing && current.playing) command("pause",refreshAfter=false)
        val continuing=keep && (current.playing || current.processing)
        val replace=playing && !continuing
        val reply=sendReply("/api/app/queue/",buildJsonObject {
            put("action","start");put("after",requireNotNull(tracks[index].ytVideoId))
            put("tracks",JsonArray(tracks.map { kotlinx.serialization.json.Json.encodeToJsonElement(AlexaBackendApi.BackendTrack.serializer(),AlexaBackendApi.backendTrack(it)) }))
            put("queue_index",index);put("position_ms",if(keep) current.livePosition() else positionMs)
            put("playing",continuing && playing);put("alexa_serial",serial);put("start_playback",replace)
            put("output_token",output.text("output_token"));put("command_id",java.util.UUID.randomUUID().toString())
        }).objectOrEmpty()
        if(_serial.value!=serial) throw CancellationException("Selected output changed during Jam queue update")
        if(replace) {
            // An accepted trigger is pending, not proof the Echo is already audible.
            _state.update { it.copy(track=tracks[index],queue=tracks,index=index,positionMs=positionMs,
                anchoredAt=SystemClock.elapsedRealtime(),clockAdjustmentDurationMs=0,
                playing=true,confirmed=false,processing=true) }
            if(!reply.flag("alexa_scheduled")) command("play",refreshAfter=false)
        }
    }

    /** Play one song; the server keeps the queue going with its radio ([radio] forces a new one).
     *  [suppressRadio] leaves the queue as just this song: used for fast playlist
     *  starts where the remainder is backfilled right after (see MusicViewModel). */
    suspend fun playSong(track: Track, radio: Boolean, suppressRadio: Boolean = false) {
        val seq = nextPlayIntent()
        playQueueSession = java.util.UUID.randomUUID().toString()
        send("/alexa/play_queue/", JsonObject(track.metadata() + mapOf(
            "queue_session_id" to JsonPrimitive(playQueueSession),
            "serial" to JsonPrimitive(requireSerial()),
            "force_radio" to JsonPrimitive(radio),
            "new_queue" to JsonPrimitive(true),
            "suppress_radio" to JsonPrimitive(suppressRadio),
            "intent_seq" to JsonPrimitive(seq),
            "intent_client" to JsonPrimitive(intentClient)
        )))
        refreshSoon()
    }

    /** Jump to a song already in the Echo queue. */
    suspend fun playQueueIndex(track: Track, index: Int) {
        val seq = nextPlayIntent()
        send("/alexa/play_queue/", JsonObject(track.metadata() + mapOf(
            "serial" to JsonPrimitive(requireSerial()),
            "queue_index" to JsonPrimitive(index),
            "intent_seq" to JsonPrimitive(seq),
            "intent_client" to JsonPrimitive(intentClient)
        )))
        refreshSoon()
    }

    suspend fun playPlaylist(playlistId: String) {
        val seq = nextPlayIntent()
        send("/alexa/play_queue/", buildJsonObject {
            put("serial", requireSerial()); put("playlist_id", playlistId)
            put("intent_seq", seq)
            put("intent_client", intentClient)
        })
        refreshSoon()
    }

    suspend fun queueAdd(tracks: List<Track>, next: Boolean, expectedSession: String? = null) {
        val playable = tracks.filter { !it.ytVideoId.isNullOrBlank() }
        if (playable.isEmpty()) return
        val body = if (playable.size == 1) JsonObject(playable.single().metadata() + mapOf(
            "serial" to JsonPrimitive(requireSerial()),
            "position" to JsonPrimitive(if (next) "next" else "last")
        )) else buildJsonObject {
            put("serial", requireSerial())
            put("position", if (next) "next" else "last")
            put("queue_items", JsonArray(playable.map { it.metadata() }))
        }
        send("/alexa/queue_add/", if (expectedSession == null) body else JsonObject(body + ("expected_queue_session" to JsonPrimitive(expectedSession))))
        refreshSoon()
    }

    suspend fun queueRemove(index: Int, videoId: String?) {
        send("/alexa/queue_remove/", buildJsonObject {
            put("serial", requireSerial()); put("index", index)
            videoId?.let { put("video_id", it) }
        })
        refreshSoon()
    }

    suspend fun queueReorder(from: Int, to: Int) = pollLock.withLock {
        val serial = requireSerial()
        val previous = _state.value
        if (from !in previous.queue.indices || to !in previous.queue.indices || from == to) return@withLock
        val moved = previous.queue.toMutableList().apply { add(to, removeAt(from)) }
        _state.update { it.copy(queue = moved, index = queueIndexAfterMove(previous.index, from, to)) }
        try {
            send("/alexa/queue_reorder/", buildJsonObject {
                put("serial", serial); put("from_index", from); put("to_index", to)
            })
            refreshSoon()
        } catch (e: Exception) {
            _state.update { if (it.queue == moved) it.copy(queue = previous.queue, index = previous.index) else it }
            throw e
        }
    }

    suspend fun shuffle() {
        send("/alexa/shuffle_queue/", buildJsonObject { put("serial", requireSerial()) })
        refreshSoon()
    }

    /** Wait until the Echo confirms it is playing [videoId] (used when moving playback to it). */
    suspend fun awaitPlaying(videoId: String, timeoutMs: Long = 45_000): Boolean =
        withTimeoutOrNull(timeoutMs) {
            var confirmed = false
            while (!confirmed) {
                refresh(stateOnly = true)
                val s = _state.value
                check(s.sharedOutput.mode != "phone") { "Playback moved to a phone before the Echo confirmed." }
                check(s.playing || s.processing || s.track?.ytVideoId != videoId) {
                    "The Echo stopped before confirming playback. Retry the switch."
                }
                confirmed = s.confirmedOnAlexa(videoId)
                if (!confirmed) delay(250)
            }
            true
        } ?: false

    private fun refreshSoon() {
        scope.launch {
            delay(300)
            safely { refresh() }
        }
    }

    private suspend fun safely(block: suspend () -> Unit) {
        try {
            block()
        } catch (e: CancellationException) {
            throw e
        } catch (e: BackendAuthException) {
            onSignedOut()
        } catch (e: Exception) {
            Log.w(TAG, "Echo refresh failed: ${e.message}")
        }
    }

    fun clear() {
        mutationEpoch++
        refreshedAt = 0L
        retainEvents = false
        stopPolling()
        pendingSeek = null
        seekIntent++
        transportIntent++
        transportConfirmationJob?.cancel()
        volumeJob?.cancel()
        volumeSeq++
        volumeGraceUntil = 0
        lastVolumeRefresh = 0
        likedVersion = null
        lastErrorId = ""
        eventOrder.reset()
        _devices.value = emptyList()
        _alexaAccessEnabled.value = false
        AmazonAccess.update(false)
        _amazonConnected.value = null
        _state.value = EchoState()
    }

    companion object {
        private const val TAG = "EchoController"
        private const val KEY_SERIAL = "echo_serial"
        private const val VOLUME_GRACE_MS = 4_000L
    }
}
