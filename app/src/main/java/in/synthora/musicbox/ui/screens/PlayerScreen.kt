package `in`.synthora.musicbox.ui.screens

import `in`.synthora.musicbox.ui.components.blackStatusBarOnScroll

import `in`.synthora.musicbox.ui.components.stableNavigationBarsPadding

import `in`.synthora.musicbox.ui.components.stableStatusBarsPadding

import androidx.compose.material.icons.filled.Radio

import `in`.synthora.musicbox.ui.components.GlassAlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.ModalBottomSheet
import `in`.synthora.musicbox.ui.components.GlassIconButton
import `in`.synthora.musicbox.ui.components.GlassModalBottomSheet
import `in`.synthora.musicbox.ui.theme.GlassBackdrop
import `in`.synthora.musicbox.ui.theme.isGlassDark
import `in`.synthora.musicbox.ui.theme.GlassLevel
import `in`.synthora.musicbox.ui.theme.GlassShapes
import `in`.synthora.musicbox.ui.theme.GlassSurface
import `in`.synthora.musicbox.ui.theme.JUKETheme
import `in`.synthora.musicbox.ui.theme.glassSheetColor
import androidx.compose.ui.draw.alpha
import `in`.synthora.musicbox.ui.theme.GlassCard
import androidx.compose.runtime.setValue
import androidx.compose.runtime.getValue
import android.annotation.SuppressLint
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.border
import androidx.compose.foundation.background
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.basicMarquee
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.material.icons.filled.PlaylistAdd
import androidx.compose.material.icons.outlined.Refresh
import kotlin.math.roundToInt
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.ui.graphics.vector.rememberVectorPainter
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.List
import androidx.compose.material.icons.filled.AddCircle
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.automirrored.filled.VolumeDown
import androidx.compose.material.icons.automirrored.filled.VolumeUp
import androidx.compose.material.icons.outlined.PhoneAndroid
import androidx.compose.material.icons.outlined.Speaker
import androidx.compose.foundation.layout.width
import androidx.compose.material.icons.filled.ThumbUp
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.Share
import androidx.compose.material.icons.outlined.Album
import androidx.compose.material.icons.outlined.Block
import androidx.compose.material.icons.outlined.ThumbUp
import androidx.compose.material.icons.outlined.Lyrics
import androidx.compose.material.icons.outlined.Timer
import androidx.compose.material.icons.outlined.Translate
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.material3.surfaceColorAtElevation
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.blur
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.lifecycle.viewmodel.compose.viewModel
import coil.compose.AsyncImage
import coil.request.ImageRequest
import `in`.synthora.musicbox.R
import `in`.synthora.musicbox.network.BrowseItem
import `in`.synthora.musicbox.network.Backend
import `in`.synthora.musicbox.network.objectOrEmpty
import `in`.synthora.musicbox.network.text
import `in`.synthora.musicbox.models.artistCredits
import `in`.synthora.musicbox.models.Track
import `in`.synthora.musicbox.ui.components.AddToPlaylistDialog
import `in`.synthora.musicbox.ui.components.CreatePlaylistDialog
import `in`.synthora.musicbox.ui.components.PlayerSkeleton
import `in`.synthora.musicbox.ui.components.player.PlayerArtwork
import `in`.synthora.musicbox.ui.components.player.PlayerControls
import `in`.synthora.musicbox.ui.components.player.PlayerProgress
import `in`.synthora.musicbox.ui.components.player.QueueBottomSheetContent
import `in`.synthora.musicbox.utils.LyricsRomanizer
import `in`.synthora.musicbox.utils.rememberJukeHaptics
import `in`.synthora.musicbox.viewmodels.LibraryViewModel
import `in`.synthora.musicbox.viewmodels.MusicViewModel
import `in`.synthora.musicbox.viewmodels.MusicUiState
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

// Re-export LyricLine for compatibility if needed elsewhere,
// though it should ideally be in a model file.
typealias LyricLine = `in`.synthora.musicbox.utils.TimedLyricLine

fun parseSyncedLyrics(syncedLyrics: String, offsetMs: Long = 0L): List<LyricLine> =
    `in`.synthora.musicbox.utils.parseLrc(syncedLyrics,offsetMs)

@SuppressLint("ConfigurationScreenWidthHeight")
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun PlayerScreen(
    musicViewModel: MusicViewModel,
    libraryViewModel: LibraryViewModel = viewModel(),
    onDismiss: () -> Unit,
    onNavigateToArtist: (String) -> Unit,
    onNavigateToAlbum: (String) -> Unit,
    onNavigateToArtistByName: (String) -> Unit = {}
) {
    BackHandler(onBack = onDismiss)

    val coroutineScope = androidx.compose.runtime.rememberCoroutineScope()
    var showAudioLanguages by remember { mutableStateOf(false) }
    val playerContext = LocalContext.current
    fun openArtist(artist: `in`.synthora.musicbox.models.ArtistCredit) {
        if (!artist.id.isNullOrBlank()) onNavigateToArtist(artist.id)
        else coroutineScope.launch {
            try {
                val id = Backend.get("/api/artist/resolve/", mapOf("name" to artist.name))
                    .objectOrEmpty().text("channel_id", "artist_id", "id")
                check(id.isNotBlank()) { "Artist not found" }
                onNavigateToArtist(id)
            } catch (e: kotlinx.coroutines.CancellationException) { throw e }
            catch (e: Exception) { android.widget.Toast.makeText(playerContext, e.message ?: "Artist not found", android.widget.Toast.LENGTH_SHORT).show() }
        }
    }
    val presentation = remember(musicViewModel) {
        musicViewModel.uiState.map { it.copy(position = 0L, queue = emptyList(), queueIndex = -1) }.distinctUntilChanged()
    }
    val uiState by presentation.collectAsStateWithLifecycle(initialValue = remember(musicViewModel) { musicViewModel.uiState.value.copy(position = 0L, queue = emptyList(), queueIndex = -1) })
    val currentTrack = uiState.currentTrack
    var showQueue by remember { mutableStateOf(false) }
    LaunchedEffect(showQueue) { if (showQueue) musicViewModel.refreshQueue() }
    var showLyrics by remember { mutableStateOf(false) }
    var showArtists by remember { mutableStateOf(false) }
    var showSleepTimerDialog by remember { mutableStateOf(false) }
    var showOutputSheet by remember { mutableStateOf(false) }
    val jamState by `in`.synthora.musicbox.viewmodels.JamSession.state.collectAsStateWithLifecycle()
    val jamSelectedIds=(jamState.playback["selected"] as? kotlinx.serialization.json.JsonArray)?.map{it.toString().trim('"')}.orEmpty()
    val jamSelectedOutputs=jamState.outputs.filter{it.id in jamSelectedIds}
    val output by musicViewModel.output.collectAsStateWithLifecycle()
    val isSwitching by musicViewModel.isSwitchingOutput.collectAsStateWithLifecycle()
    val echoVolume by musicViewModel.echoVolume.collectAsStateWithLifecycle()
    val mobileDevices by musicViewModel.mobileDevices.collectAsStateWithLifecycle()
    val remoteMobileOutput by musicViewModel.remoteMobileOutput.collectAsStateWithLifecycle()
    val amazonConnected by musicViewModel.echo.amazonConnected.collectAsStateWithLifecycle()
    val echoDevices by musicViewModel.echo.devices.collectAsStateWithLifecycle()
    val echoSerial by musicViewModel.echo.serial.collectAsStateWithLifecycle()
    val isAlexa = output == `in`.synthora.musicbox.viewmodels.PlaybackOutput.ALEXA
    val offlineAudio = currentTrack?.localUri?.let { it.startsWith("file:") || it.startsWith("content:") } == true
    val phoneStream = output == `in`.synthora.musicbox.viewmodels.PlaybackOutput.PHONE &&
        !jamState.active && !offlineAudio && !currentTrack?.ytVideoId.isNullOrBlank()
    var languageRetry by remember { mutableIntStateOf(0) }
    var languageFailed by remember(currentTrack?.ytVideoId, phoneStream) { mutableStateOf(false) }
    var availableAudioLanguages by remember(currentTrack?.ytVideoId, phoneStream) {
        mutableStateOf<`in`.synthora.musicbox.network.AlexaBackendApi.AudioLanguages?>(null)
    }
    LaunchedEffect(currentTrack?.ytVideoId, phoneStream, languageRetry) {
        showAudioLanguages = false
        languageFailed = false
        val video = currentTrack?.ytVideoId ?: return@LaunchedEffect
        if (!phoneStream) return@LaunchedEffect
        try {
            availableAudioLanguages = `in`.synthora.musicbox.network.AlexaBackendApi.audioLanguages(video)
                .let { it.copy(tracks = it.tracks.distinctBy { language -> language.id }) }
        } catch (e: kotlinx.coroutines.CancellationException) { throw e }
        catch (_: Exception) { availableAudioLanguages = null; languageFailed = true }
    }
    val romanizeLyrics by musicViewModel.isRomanizedLyricsEnabled.collectAsStateWithLifecycle()
    val sleepTimerRemaining by musicViewModel.sleepTimerRemaining.collectAsStateWithLifecycle()
    val haptic = rememberJukeHaptics()

    var showAddToPlaylistDialog by remember { mutableStateOf<Track?>(null) }
    var showNewPlaylistDialog by remember { mutableStateOf(false) }
    var editablePlaylists by remember { mutableStateOf<List<BrowseItem>?>(null) }

    // Fetch the account's editable playlists when the dialog opens
    var playlistLoadError by remember { mutableStateOf<String?>(null) }
    var playlistRetry by remember { mutableStateOf(0) }
    LaunchedEffect(showAddToPlaylistDialog, playlistRetry) {
        playlistLoadError = null
        editablePlaylists = null
        if (showAddToPlaylistDialog != null) {
            editablePlaylists = try {
                libraryViewModel.editablePlaylists()
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                playlistLoadError = `in`.synthora.musicbox.network.networkErrorMessage(e) ?: e.message ?: "Couldn't load playlists"
                null
            }
        }
    }

    val configuration = LocalConfiguration.current
    val screenWidth = configuration.screenWidthDp.dp
    configuration.screenHeightDp.dp
    val isTablet = minOf(configuration.screenWidthDp, configuration.screenHeightDp) >= 600
    val tabletLandscape = isTablet && configuration.orientation == android.content.res.Configuration.ORIENTATION_LANDSCAPE
    // Render the already observed queue immediately; reconcile in the background.
    LaunchedEffect(tabletLandscape) { if (tabletLandscape) musicViewModel.refreshQueue() }
    val shareSong = `in`.synthora.musicbox.ui.components.rememberShareAction()



    if (currentTrack == null) {
        if (uiState.isLoading) {
            Box(
                modifier = Modifier
                    .fillMaxSize(),
                contentAlignment = Alignment.Center
            ) {
                PlayerSkeleton()
            }
        } else {
            Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                Text("No track playing")
            }
        }
        return
    }

    var romanizedTrack by remember(
        currentTrack.uuid,
        romanizeLyrics,
        currentTrack.syncedLyrics,
        currentTrack.plainLyrics,
        currentTrack.romanizedSyncedLyrics,
        currentTrack.romanizedPlainLyrics
    ) { mutableStateOf<Track?>(null) }

    LaunchedEffect(
        currentTrack.uuid,
        currentTrack.syncedLyrics,
        currentTrack.plainLyrics,
        currentTrack.romanizedSyncedLyrics,
        currentTrack.romanizedPlainLyrics,
        romanizeLyrics, showLyrics
    ) {
        if (!romanizeLyrics || !showLyrics) {
            romanizedTrack = null
            return@LaunchedEffect
        }

        // A saved result that still has non-Latin lines came from a failed request: redo it.
        val complete = LyricsRomanizer::isFullyRomanized
        // Failed lines (offline, rate-limited, network blocked in background) are retried a few
        // times; successful lines are cached in memory, so a retry only re-asks for the failures.
        for (attempt in 0..3) {
            if (attempt > 0) delay(5_000L * attempt)
            val romanizedSynced = currentTrack.romanizedSyncedLyrics?.takeIf {
                LyricsRomanizer.isValidSyncedRomanization(currentTrack.syncedLyrics.orEmpty(), it)
            }
                ?: currentTrack.syncedLyrics?.let { LyricsRomanizer.romanizeSyncedLyrics(it) }
            val romanizedPlain = currentTrack.romanizedPlainLyrics?.takeIf(complete)
                ?: currentTrack.plainLyrics?.let { LyricsRomanizer.romanizeText(it) }
            romanizedTrack = currentTrack.copy(
                syncedLyrics = romanizedSynced ?: currentTrack.syncedLyrics,
                plainLyrics = romanizedPlain ?: currentTrack.plainLyrics,
                romanizedSyncedLyrics = romanizedSynced,
                romanizedPlainLyrics = romanizedPlain
            )

            val allDone = romanizedSynced?.let(complete) != false && romanizedPlain?.let(complete) != false
            if (!allDone) continue
            // Only a complete result is saved, so one bad fetch can't stick to the track forever.
            if (romanizedSynced != currentTrack.romanizedSyncedLyrics ||
                romanizedPlain != currentTrack.romanizedPlainLyrics
            ) {
                musicViewModel.persistRomanizedLyrics(
                    track = currentTrack,
                    romanizedSyncedLyrics = romanizedSynced,
                    romanizedPlainLyrics = romanizedPlain
                )
            }
            break
        }
    }

    val displayTrack = if (romanizeLyrics) romanizedTrack ?: currentTrack else currentTrack

    val stableQueueTrack = remember(currentTrack) { currentTrack }
    val darkPlayer = isGlassDark()
    val queueContent: @Composable () -> Unit = {
        val queuePresentation = remember(musicViewModel) {
            musicViewModel.uiState.map { Triple(it.queue, it.queueIndex, it.currentTrack) }.distinctUntilChanged()
        }
        val queueState by queuePresentation.collectAsStateWithLifecycle(
            initialValue = remember(musicViewModel) { musicViewModel.uiState.value.let { Triple(it.queue, it.queueIndex, it.currentTrack) } })
        val prepared by musicViewModel.queueRows.collectAsStateWithLifecycle()
        val preparingRows = queueState.first.isNotEmpty() && prepared.tracks != queueState.first
        val rec by musicViewModel.recStatus.collectAsStateWithLifecycle()
        val queueError by musicViewModel.queueLoadError.collectAsStateWithLifecycle()
        // The queue does not display the playback clock. Keep its inputs stable
        // while progress updates so visible rows are not rebuilt every tick.
        val queueUiState = remember(uiState.isPlaying, uiState.isLoading, uiState.isQueueOperationInProgress, uiState.extractedColors, preparingRows) {
            MusicUiState(isPlaying = uiState.isPlaying, isLoading = uiState.isLoading || preparingRows, isQueueOperationInProgress = uiState.isQueueOperationInProgress, extractedColors = uiState.extractedColors)
        }
            Box(Modifier.alpha(if (isAlexa && amazonConnected == false) .4f else 1f)) {
            QueueBottomSheetContent(
                statusText = when {
                    rec.reserve > 0 -> "${rec.reserve} more songs ready from the radio"
                    else -> null
                },
                error = queueError, onRetry = musicViewModel::refreshQueue,
                currentTrack = queueState.third ?: stableQueueTrack,
                queue = queueState.first,
                queueIndex = queueState.second,
                uiState = queueUiState,
                onClose = { showQueue = false }, showClose = !tabletLandscape,
                onMoveTrack = { from, to -> musicViewModel.moveInQueue(from, to) },
                onRemoveTrack = { id, complete -> musicViewModel.removeFromQueue(id, complete) },
                onPlayTrack = { track -> musicViewModel.playTrackFromQueue(track) },
                preparedRows = prepared.takeIf { queueState.first.isNotEmpty() },
                onPlayEntry = { track, index -> musicViewModel.playTrackFromQueue(track, index) },
                onShuffleUpcoming = { musicViewModel.applyQueueTool(`in`.synthora.musicbox.viewmodels.MusicViewModel.QueueTool.SHUFFLE_UPCOMING) },
                onSortUpcoming = { musicViewModel.applyQueueTool(`in`.synthora.musicbox.viewmodels.MusicViewModel.QueueTool.SORT_UPCOMING) },
                onClearPlayed = { musicViewModel.applyQueueTool(`in`.synthora.musicbox.viewmodels.MusicViewModel.QueueTool.CLEAR_PLAYED) },
                onSaveAsPlaylist = { musicViewModel.saveQueueAsPlaylist() }
            )
            }
    }

    // Present the shell immediately; use a short, controlled entrance instead of the
    // sheet's full-height spring. Retain swipe-to-dismiss and nested-sheet behavior.
    val playerDensity = androidx.compose.ui.platform.LocalDensity.current
    val playerSheet = remember(playerDensity) {
        androidx.compose.material3.SheetState(skipPartiallyExpanded = true,
            density = playerDensity, initialValue = androidx.compose.material3.SheetValue.Expanded)
    }
    val entrance = remember { androidx.compose.animation.core.Animatable(0f) }
    LaunchedEffect(Unit) {
        entrance.animateTo(1f, androidx.compose.animation.core.tween(200,
            easing = androidx.compose.animation.core.FastOutSlowInEasing))
    }
    // Modal Sheet for Player
    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = playerSheet,
        sheetMaxWidth = androidx.compose.ui.unit.Dp.Unspecified,
        containerColor = Color.Transparent, // Transparent to show the ambient glass backdrop
        contentColor = MaterialTheme.colorScheme.onSurface,
        modifier = Modifier.fillMaxSize(),
        // The sheet reserves the navigation-bar inset by default, which left a strip at the bottom
        // where the screen behind (mini player, tab bar) showed through. The backdrop must reach the
        // screen edge; the content already pads itself with safeDrawingPadding below.
        contentWindowInsets = { WindowInsets(0, 0, 0, 0) },
        shape = androidx.compose.ui.graphics.RectangleShape,
        dragHandle = null
    ) {
        `in`.synthora.musicbox.utils.ObserveWindowFrameTimings("player")
        Box(modifier = Modifier.fillMaxSize().blackStatusBarOnScroll().graphicsLayer {
            translationY = (1f - entrance.value) * 48.dp.toPx()
        }) {
            if (darkPlayer) {
                `in`.synthora.musicbox.ui.components.AnimatedAmbientBackdrop(
                    uiState.extractedColors?.let { listOf(it.background, it.secondary, it.tertiary) }.orEmpty(),
                    Modifier.fillMaxSize(), baseColor = GlassBackdrop.color(true)
                )
            } else {
                Box(Modifier.matchParentSize().background(MaterialTheme.colorScheme.surface))
            }
            // Content — fully responsive, adapts to screen height
            BoxWithConstraints(
                modifier = Modifier
                    .fillMaxSize()
                    .stableNavigationBarsPadding()
            ) {
                val compact = maxHeight < 680.dp
                `in`.synthora.musicbox.ui.components.player.ResponsivePlayerLayout(artwork = {
                    Column(Modifier.fillMaxSize()) {
                        Box(Modifier.weight(1f).fillMaxWidth()) {
                            JUKETheme(darkTheme = true) {
                                ClockedPlayerArtwork(displayTrack, showLyrics, musicViewModel, tabletLandscape) { showLyrics = !showLyrics }
                                Box(Modifier.align(Alignment.TopCenter).stableStatusBarsPadding().padding(horizontal = 20.dp)) {
                                    PlayerHeader(
                                        onDismiss = onDismiss,
                                        onShowSleepTimer = { showSleepTimerDialog = true },
                                        onNavigateToAlbum = { currentTrack.albumId?.let(onNavigateToAlbum) },
                                        onRefreshLyrics = { musicViewModel.refreshLyrics(currentTrack) },
                                        onToggleRomanizedLyrics = { musicViewModel.toggleRomanizedLyrics() },
                                        isRomanizedLyricsEnabled = romanizeLyrics,
                                        showMenuOption = true,
                                        isAlbumAvailable = currentTrack.albumId != null,
                                        track = currentTrack,
                                        onAddToPlaylist = { showAddToPlaylistDialog = currentTrack },
                                        onToggleLyrics = { showLyrics = !showLyrics },
                                        showLyrics = showLyrics,
                                        audioLanguageAvailable = !phoneStream || languageFailed || (availableAudioLanguages?.tracks?.size ?: 0) > 1,
                                        onAudioLanguage = {
                                            when {
                                                !phoneStream -> `in`.synthora.musicbox.network.NetworkFeedback.notify(
                                                    "Audio language requires streaming on this phone outside a Jam.")
                                                languageFailed -> {
                                                    languageRetry++
                                                    `in`.synthora.musicbox.network.NetworkFeedback.notify("Retrying audio language lookup…")
                                                }
                                                else -> showAudioLanguages = true
                                            }
                                        }
                                    )
                                }
                            }
                        }
                        if (!showLyrics) {
                            PlayerBannerMetadata(currentTrack, compact, onArtistClick = { showArtists = true })
                        }
                    }
                }, controls = {
                    Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(horizontal = 20.dp)) {
                        Row(Modifier.fillMaxWidth().padding(top = 8.dp).border(1.dp, MaterialTheme.colorScheme.outlineVariant, androidx.compose.foundation.shape.RoundedCornerShape(8.dp)).padding(vertical = 4.dp), horizontalArrangement = Arrangement.SpaceEvenly) {
                            PlayerAction(icon = rememberVectorPainter(if (currentTrack.isFavourite) Icons.Filled.ThumbUp else Icons.Outlined.ThumbUp),
                                label = if (currentTrack.isFavourite) "Unlike" else "Like", active = currentTrack.isFavourite, iconSize = 24.dp) { musicViewModel.toggleFavorite(currentTrack) }
                            PlayerAction(icon = rememberVectorPainter(androidx.compose.material.icons.Icons.Filled.Radio), label = "Radio", iconSize = 24.dp) { musicViewModel.startRadio() }
                            PlayerAction(icon = rememberVectorPainter(if (if(jamState.active)jamSelectedOutputs.any{it.kind=="alexa"} else isAlexa) Icons.Outlined.Speaker else Icons.Outlined.PhoneAndroid), label = if(jamState.active) (if(jamSelectedOutputs.size>1) "Jam devices" else jamSelectedOutputs.firstOrNull()?.name ?: "Play on") else if (isAlexa) "Alexa" else mobileDevices.firstOrNull { it.id == remoteMobileOutput.owner }?.name?.takeIf { output == `in`.synthora.musicbox.viewmodels.PlaybackOutput.REMOTE_PHONE } ?: "Phone", active = output != `in`.synthora.musicbox.viewmodels.PlaybackOutput.PHONE, jamActive = jamState.active, iconSize = 24.dp) { showOutputSheet = true }
                            if (tabletLandscape) PlayerAction(icon = rememberVectorPainter(Icons.Default.Share), label = "Share", iconSize = 24.dp) {
                                currentTrack.ytVideoId?.let { shareSong("Share ${currentTrack.title}", "https://music.youtube.com/watch?v=$it") }
                            } else PlayerAction(icon = rememberVectorPainter(Icons.AutoMirrored.Filled.List), label = "Queue", iconSize = 24.dp) { showQueue = true }
                        }
                        ClockedPlayerProgress(uiState, musicViewModel, Modifier.padding(top = 10.dp))
                        PlayerControls(uiState = uiState, musicViewModel = musicViewModel, isLarge = tabletLandscape,
                            modifier = Modifier.padding(top = 8.dp), playButtonSize = if (compact) 60.dp else 72.dp, buttonSize = 48.dp, iconSize = 32.dp, smallIconSize = 24.dp, onSaveToPlaylist = { showAddToPlaylistDialog = currentTrack })
                        Spacer(Modifier.height(16.dp))
                        if(jamState.active) JamVolumeControls(jamState)
                        else if (isAlexa) EchoVolumeRow(volume = echoVolume, enabled = echoSerial.isNotBlank(), onVolumeChange = musicViewModel::setEchoVolume)
                        else if (output == `in`.synthora.musicbox.viewmodels.PlaybackOutput.REMOTE_PHONE)
                            EchoVolumeRow(volume = mobileDevices.firstOrNull { it.id == remoteMobileOutput.owner }?.volume,
                                enabled = mobileDevices.any { it.id == remoteMobileOutput.owner }, onVolumeChange = musicViewModel::setRemotePhoneVolume)
                        else if (output == `in`.synthora.musicbox.viewmodels.PlaybackOutput.PHONE) PhoneVolumeRow()
                        Spacer(Modifier.height(8.dp))
                    }
                }, queue = queueContent)
            }
        }
    }

    `in`.synthora.musicbox.ui.components.RemoteVolumeFeedback()

    if (showArtists) {
        `in`.synthora.musicbox.ui.components.ArtistPickerSheet(currentTrack.artistCredits(), onDismiss = { showArtists = false }) { artist ->
            showArtists = false
            openArtist(artist)
        }
    }

    // Queue Sheet
    if (showQueue) {
        val queueSheet = remember(playerDensity) {
            androidx.compose.material3.SheetState(skipPartiallyExpanded = true,
                density = playerDensity, initialValue = androidx.compose.material3.SheetValue.Expanded)
        }
        val queueEntrance = remember { androidx.compose.animation.core.Animatable(0f) }
        LaunchedEffect(Unit) {
            queueEntrance.animateTo(1f, androidx.compose.animation.core.tween(160,
                easing = androidx.compose.animation.core.FastOutSlowInEasing))
        }
        ModalBottomSheet(
            shape = androidx.compose.ui.graphics.RectangleShape,
            containerColor = Color.Transparent,
            contentWindowInsets = { WindowInsets(0, 0, 0, 0) },
            onDismissRequest = { showQueue = false },
            sheetState = queueSheet,
            modifier = Modifier.fillMaxWidth(),
            dragHandle = null
        ) {
            Box(Modifier.fillMaxWidth()
                .height(androidx.compose.ui.platform.LocalConfiguration.current.screenHeightDp.dp * 0.75f)
                .graphicsLayer {
                    alpha = queueEntrance.value
                    translationY = (1f - queueEntrance.value) * 24.dp.toPx()
                }) {
            queueContent()
            }
        }
    }

    // Output picker: this phone or an Echo
    if (showOutputSheet) {
        JUKETheme(darkTheme=true) { ModalBottomSheet(
            onDismissRequest = { showOutputSheet = false },
            sheetState = rememberModalBottomSheetState(skipPartiallyExpanded=true),
            containerColor=MaterialTheme.colorScheme.surfaceContainerHigh,tonalElevation=0.dp,shape=androidx.compose.ui.graphics.RectangleShape
        ) {
            OutputPickerContent(
                isAlexa = isAlexa,
                devices = echoDevices,
                mobileDevices = mobileDevices,
                ownDeviceId = `in`.synthora.musicbox.services.PhonePlaybackOwnership.ownerId,
                selectedMobileId = if (output == `in`.synthora.musicbox.viewmodels.PlaybackOutput.PHONE) `in`.synthora.musicbox.services.PhonePlaybackOwnership.ownerId else remoteMobileOutput.owner.takeIf { output == `in`.synthora.musicbox.viewmodels.PlaybackOutput.REMOTE_PHONE },
                onSelectMobile = { id -> showOutputSheet = false; musicViewModel.switchToMobile(id) },
                selectedSerial = echoSerial,
                busy = isSwitching,
                onSelectPhone = { showOutputSheet = false; musicViewModel.switchOutput(null) },
                onSelectEcho = { serial -> showOutputSheet = false; musicViewModel.switchOutput(serial) },
                onRefresh = { musicViewModel.refreshDevices() },
                refreshingDevices = musicViewModel.refreshingDevices.collectAsStateWithLifecycle().value
            )
        } }
    }

    // Sleep Timer Dialog
    LaunchedEffect(showSleepTimerDialog) { if (showSleepTimerDialog) musicViewModel.refreshSleepTimer() }
    if (showSleepTimerDialog) {
        SleepTimerDialog(
            currentTimerRemaining = sleepTimerRemaining,
            onDismiss = { showSleepTimerDialog = false },
            onSetTimer = { minutes ->
                if (minutes > 0) musicViewModel.startSleepTimer(minutes)
                else musicViewModel.cancelSleepTimer()
                showSleepTimerDialog = false
            },
            onCancelTimer = {
                musicViewModel.cancelSleepTimer()
                showSleepTimerDialog = false
            }
        )
    }

    if (showAudioLanguages && currentTrack != null && (availableAudioLanguages?.tracks?.size ?: 0) > 1) {
        AudioLanguageSheet(currentTrack, requireNotNull(availableAudioLanguages),
            onDismiss = { showAudioLanguages = false },
            onSelect = { language ->
                val latest = musicViewModel.uiState.value.currentTrack
                if (latest?.uuid == currentTrack.uuid) {
                    val source = `in`.synthora.musicbox.network.AlexaBackendApi.languageAudioUrl(requireNotNull(currentTrack.ytVideoId), language.id)
                    val replaced = musicViewModel.playbackManager.replaceTrackInQueue(currentTrack.uuid,
                        currentTrack.copy(localUri = source, isStream = true))
                    if (!replaced) `in`.synthora.musicbox.network.NetworkFeedback.notify("Couldn't change audio language. Try again.")
                }
                showAudioLanguages = false
            })
    }

    showAddToPlaylistDialog?.let { track ->
        AddToPlaylistDialog(
            playlists = editablePlaylists,
            error = playlistLoadError,
            onRetry = { playlistRetry++ },
            tracks = listOf(track),
            onDismiss = { showAddToPlaylistDialog = null },
            onAddToPlaylist = { playlist ->
                libraryViewModel.addTracksToPlaylist(playlist, listOf(track))
                showAddToPlaylistDialog = null
            },
            onCreatePlaylist = { showNewPlaylistDialog = true }
        )
    }

    if (showNewPlaylistDialog) {
        CreatePlaylistDialog(
            onDismiss = { showNewPlaylistDialog = false },
            onCreate = { name ->
                libraryViewModel.createPlaylist(name, listOfNotNull(showAddToPlaylistDialog))
                showNewPlaylistDialog = false
                showAddToPlaylistDialog = null
            }
        )
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun PlayerHeader(
    onDismiss: () -> Unit, onShowSleepTimer: () -> Unit, onNavigateToAlbum: () -> Unit,
    onRefreshLyrics: () -> Unit, onToggleRomanizedLyrics: () -> Unit,
    isRomanizedLyricsEnabled: Boolean, showMenuOption: Boolean, isAlbumAvailable: Boolean,
    track: Track? = null,
    onAddToPlaylist: () -> Unit = {}, onToggleLyrics: () -> Unit = {}, showLyrics: Boolean = false,
    audioLanguageAvailable: Boolean = false,
    onAudioLanguage: () -> Unit = {}
) {
    val mediaMenu = `in`.synthora.musicbox.ui.components.LocalMediaMenu.current
    var showMenu by remember { mutableStateOf(false) }
    Row(Modifier.fillMaxWidth().padding(top = 8.dp), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
        IconButton(onClick = onDismiss) { Icon(Icons.Default.KeyboardArrowDown, "Close player") }
        if (showLyrics) IconButton(onClick = onToggleLyrics) { Icon(Icons.Default.Close, "Hide lyrics") }
        else if (showMenuOption) IconButton(onClick = {
            if (track != null && mediaMenu != null) {
                val extras = listOfNotNull(
                    `in`.synthora.musicbox.ui.components.ExtraSongOption(Icons.Outlined.Timer, "Sleep timer", onShowSleepTimer),
                    if (audioLanguageAvailable) `in`.synthora.musicbox.ui.components.ExtraSongOption(Icons.Outlined.Translate, "Audio language", onAudioLanguage) else null,
                    `in`.synthora.musicbox.ui.components.ExtraSongOption(Icons.Outlined.Lyrics, "Lyrics", onToggleLyrics),
                    `in`.synthora.musicbox.ui.components.ExtraSongOption(Icons.Outlined.Refresh, "Refresh lyrics", onRefreshLyrics),
                    `in`.synthora.musicbox.ui.components.ExtraSongOption(Icons.Outlined.Translate, if (isRomanizedLyricsEnabled) "Romanized lyrics: On" else "Romanized lyrics: Off", onToggleRomanizedLyrics)
                )
                mediaMenu.show(track, extras = extras, playerOnly = true)
            } else showMenu = true
        }) { Icon(Icons.Default.MoreVert, "Song options") }
        else Spacer(Modifier.size(48.dp))
    }
    if (showMenu) {
        ModalBottomSheet(sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true), onDismissRequest = { showMenu = false }, shape = androidx.compose.ui.graphics.RectangleShape,
            containerColor = `in`.synthora.musicbox.ui.theme.glassSheetColor()) {
            Column(Modifier.fillMaxWidth().testTag("Player options").verticalScroll(rememberScrollState()).padding(bottom = 8.dp)) {
                track?.let { `in`.synthora.musicbox.ui.components.MusicMenuHeader(it.title, it.artist, it.thumbnailUri) }
                fun run(action: () -> Unit) { showMenu = false; action() }
                `in`.synthora.musicbox.ui.components.MusicMenuOption(Icons.Outlined.Lyrics, if (showLyrics) "Hide lyrics" else "Lyrics") { run(onToggleLyrics) }
                `in`.synthora.musicbox.ui.components.MusicMenuOption(Icons.Outlined.Timer, "Sleep timer") { run(onShowSleepTimer) }
                if (audioLanguageAvailable) `in`.synthora.musicbox.ui.components.MusicMenuOption(Icons.Outlined.Translate, "Audio language") { run(onAudioLanguage) }
                if (isAlbumAvailable) `in`.synthora.musicbox.ui.components.MusicMenuOption(Icons.Outlined.Album, "Go to album") { run(onNavigateToAlbum) }
                `in`.synthora.musicbox.ui.components.MusicMenuOption(Icons.Outlined.Refresh, "Refresh lyrics") { run(onRefreshLyrics) }
                `in`.synthora.musicbox.ui.components.MusicMenuOption(Icons.Outlined.Translate, if (isRomanizedLyricsEnabled) "Romanized lyrics: On" else "Romanized lyrics: Off") { run(onToggleRomanizedLyrics) }
            }
        }
    }
}

@Composable
private fun PhoneVolumeRow() {
    val context = LocalContext.current
    val audio = remember(context) { context.getSystemService(android.content.Context.AUDIO_SERVICE) as android.media.AudioManager }
    val maximum = audio.getStreamMaxVolume(android.media.AudioManager.STREAM_MUSIC).coerceAtLeast(1)
    var volume by remember { mutableIntStateOf(audio.getStreamVolume(android.media.AudioManager.STREAM_MUSIC)) }
    DisposableEffect(context, audio) {
        val observer = object : android.database.ContentObserver(android.os.Handler(android.os.Looper.getMainLooper())) {
            override fun onChange(selfChange: Boolean) { volume = audio.getStreamVolume(android.media.AudioManager.STREAM_MUSIC) }
        }
        context.contentResolver.registerContentObserver(android.provider.Settings.System.CONTENT_URI, true, observer)
        onDispose { context.contentResolver.unregisterContentObserver(observer) }
    }
    EchoVolumeRow(volume = (volume * 100f / maximum).toInt(), onVolumeChange = { percent ->
        volume = (percent * maximum / 100f).roundToInt().coerceIn(0, maximum)
        audio.setStreamVolume(android.media.AudioManager.STREAM_MUSIC, volume, 0)
    })
}

@Composable
fun SleepTimerDialog(
    currentTimerRemaining: Long?,
    onDismiss: () -> Unit,
    onSetTimer: (Int) -> Unit,
    onCancelTimer: () -> Unit
) {
    var sliderValue by remember {
        mutableFloatStateOf(currentTimerRemaining?.let { it / 60000f } ?: 30f)
    }

    GlassAlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Sleep timer") },
        text = {
            Column(
                verticalArrangement = Arrangement.spacedBy(16.dp),
                modifier = Modifier.fillMaxWidth()
            ) {
                if (currentTimerRemaining != null) {
                    val minutes = (currentTimerRemaining / 1000 / 60).toInt()
                    val seconds = ((currentTimerRemaining / 1000) % 60).toInt()

                    GlassCard(
                        modifier = Modifier.fillMaxWidth(),
        accent = MaterialTheme.colorScheme.primaryContainer) {
                        Column(
                            modifier = Modifier.padding(16.dp),
                            horizontalAlignment = Alignment.CenterHorizontally
                        ) {
                            Text(
                                "Scheduled playback will pause in:",
                                style = MaterialTheme.typography.bodyMedium
                            )
                            Spacer(modifier = Modifier.height(8.dp))
                            Text(
                                String.format(
                                    java.util.Locale.getDefault(),
                                    "%02d:%02d",
                                    minutes,
                                    seconds
                                ),
                                style = MaterialTheme.typography.headlineMedium,
                                color = MaterialTheme.colorScheme.primary
                            )
                        }
                    }
                } else {
                    Text(
                        if (sliderValue > 0) "${sliderValue.toInt()} minutes" else "Timer off",
                        style = MaterialTheme.typography.headlineSmall,
                        color = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.fillMaxWidth(),
                        textAlign = TextAlign.Center
                    )
                    Text("Pauses the selected output, including Alexa. In a Jam, pauses shared playback.",
                        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    `in`.synthora.musicbox.ui.components.player.ExpandableTrackSlider(
                        value = (sliderValue - 1f) / 179f,
                        label = "Sleep timer duration",
                        onValueChange = { sliderValue = (1f + it * 179f).roundToInt().toFloat() },
                        onValueChangeFinished = { sliderValue = (1f + it * 179f).roundToInt().toFloat() },
                        modifier = Modifier.fillMaxWidth()
                    )
                }
            }
        },
        confirmButton = {
            if (currentTimerRemaining != null) {
                TextButton(onClick = onCancelTimer) { Text("Cancel Timer") }
            } else {
                TextButton(
                    onClick = { onSetTimer(sliderValue.toInt()) },
                    enabled = sliderValue > 0
                ) { Text("Set Timer") }
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text(if (currentTimerRemaining != null) "Close" else "Cancel")
            }
        }
    )
}

/** Echo volume slider with immediate local feedback. */
@Composable
internal fun EchoVolumeRow(volume: Int?, enabled: Boolean = true, onVolumeChange: (Int) -> Unit) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Icon(Icons.AutoMirrored.Filled.VolumeDown, contentDescription = null,
            tint = MaterialTheme.colorScheme.onSurfaceVariant)
        `in`.synthora.musicbox.ui.components.player.ExpandableTrackSlider(
            value = (volume ?: 50) / 100f,
            label = "Volume",
            enabled = enabled,
            onValueChange = { onVolumeChange((it * 100).toInt()) },
            onValueChangeFinished = { onVolumeChange((it * 100).toInt()) },
            modifier = Modifier.weight(1f).padding(horizontal = 8.dp)
        )
        Icon(Icons.AutoMirrored.Filled.VolumeUp, contentDescription = null,
            tint = MaterialTheme.colorScheme.onSurfaceVariant)
        Text("${volume ?: "—"}", style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.width(32.dp), textAlign = TextAlign.End)
    }
}

@Composable
internal fun OutputPickerContent(
    isAlexa: Boolean,
    devices: List<`in`.synthora.musicbox.services.EchoDevice>,
    mobileDevices: List<`in`.synthora.musicbox.services.MobileAudioDevice>,
    ownDeviceId: String,
    selectedMobileId: String?,
    onSelectMobile: (String) -> Unit,
    selectedSerial: String,
    busy: Boolean,
    onSelectPhone: () -> Unit,
    onSelectEcho: (String) -> Unit,
    onRefresh: () -> Unit,
    refreshingDevices:Boolean=false
) {
    val contextForOutputPicker = androidx.compose.ui.platform.LocalContext.current
    Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(bottom = 32.dp)) {
        val jamModel: `in`.synthora.musicbox.viewmodels.JamViewModel = androidx.lifecycle.viewmodel.compose.viewModel()
        val jam by jamModel.state.collectAsStateWithLifecycle()
        val refreshingJam by jamModel.refreshing.collectAsStateWithLifecycle()
        PlayOnHeader(refreshingDevices || refreshingJam) {onRefresh();jamModel.refresh()}
        if(jam.active) JamDeviceList(jam,jamModel::configure,jamModel::selectDevice)
        else {
        OutputRow(
            icon = Icons.Outlined.PhoneAndroid, title = "This phone", detail = null,
            selected = selectedMobileId == ownDeviceId, enabled = !busy, onClick = onSelectPhone
        )
        mobileDevices.filter { it.id != ownDeviceId }.forEach { device ->
            OutputRow(icon = Icons.Outlined.PhoneAndroid, title = device.name, detail = "Online",
                selected = selectedMobileId == device.id, enabled = !busy, onClick = { onSelectMobile(device.id) })
        }
        devices.filter { it.online }.forEach { device ->
            OutputRow(
                icon = Icons.Outlined.Speaker, title = device.name + if (!device.controllable) " (logged out)" else "",
                detail = if (!device.controllable) "Sign in to control" else if (device.online) null else "Offline",
                selected = isAlexa && device.serial == selectedSerial,
                enabled = device.online, readOnly = !device.controllable,
                onClick = { if (device.controllable) onSelectEcho(device.serial) else android.widget.Toast.makeText(contextForOutputPicker, "Sign in to Amazon to control Alexa.", android.widget.Toast.LENGTH_SHORT).show() }
            )
        }
        }
        HorizontalDivider(Modifier.padding(horizontal = 24.dp, vertical = 8.dp))
        JamSettings()
        if (busy) {
            androidx.compose.material3.LinearProgressIndicator(Modifier.fillMaxWidth().padding(horizontal = 24.dp))
        }
    }
}

@Composable
private fun OutputRow(
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    title: String,
    detail: String?,
    selected: Boolean,
    enabled: Boolean,
    readOnly: Boolean = false,
    onClick: () -> Unit
) {
    ListItem(
        headlineContent = {
            Text(
                title,
                color = if (selected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface,
                fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal
            )
        },
        supportingContent = detail?.let { { Text(it) } },
        leadingContent = {
            Icon(icon, contentDescription = null, tint = if (selected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant)
        },
        trailingContent = {
            if (selected) Icon(Icons.Default.Check, contentDescription = "Selected", tint = MaterialTheme.colorScheme.primary)
        },
        colors = androidx.compose.material3.ListItemDefaults.colors(containerColor = Color.Transparent),
        modifier = Modifier.fillMaxWidth().alpha(if (enabled && !readOnly) 1f else 0.4f).clickable(enabled = enabled, onClick = onClick)
    )
}

@Composable
internal fun PlayerAction(
    icon: androidx.compose.ui.graphics.painter.Painter,
    label: String,
    iconSize: androidx.compose.ui.unit.Dp,
    active: Boolean = false,
    jamActive: Boolean = false,
    onClick: () -> Unit
) {
    val tint = when {
        jamActive -> if (isGlassDark()) Color(0xFF66BB6A) else Color(0xFF276B2D)
        active -> MaterialTheme.colorScheme.primary
        else -> MaterialTheme.colorScheme.onSurface.copy(alpha = 0.75f)
    }
    Column(
        horizontalAlignment = Alignment.CenterHorizontally,
        modifier = Modifier
            .heightIn(min = 48.dp)
            .widthIn(min = 64.dp)
            .clip(RoundedCornerShape(12.dp))
            .clickable(onClick = onClick)
            .padding(vertical = 6.dp)
    ) {
        Icon(icon, if(jamActive) "$label · Jam active" else label, tint = tint, modifier = Modifier.size(iconSize))
        Spacer(Modifier.height(2.dp))
        Text(label, style = MaterialTheme.typography.labelSmall, color = tint, maxLines = 1)
    }
}

/** The track details share the controls surface so their contrast is independent of the cover. */
@Composable
internal fun PlayerBannerMetadata(track: Track, compact: Boolean, onArtistClick: () -> Unit, modifier: Modifier = Modifier) {
    Column(modifier.fillMaxWidth().padding(start = 20.dp, end = 20.dp, bottom = 12.dp)) {
        Text(track.title, style = if (compact) MaterialTheme.typography.titleLarge else MaterialTheme.typography.headlineSmall,
            color = MaterialTheme.colorScheme.onSurface, fontWeight = FontWeight.Bold, maxLines = 2, overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis)
        Text(track.artist, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 1, overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
            modifier = Modifier.fillMaxWidth().clickable(onClick = onArtistClick).padding(vertical = 4.dp))
    }
}

/** Playback clocks redraw lyrics/progress, never the whole tablet player and queue. */
@Composable
private fun ClockedPlayerArtwork(track: Track, lyrics: Boolean,
    music: MusicViewModel, tablet: Boolean, toggleLyrics: () -> Unit) {
    val queuePresentation = remember(music) {
        music.uiState.map { it.queue to it.queueIndex }.distinctUntilChanged()
    }
    val queue by queuePresentation.collectAsStateWithLifecycle(
        initialValue = remember(music) { music.uiState.value.let { it.queue to it.queueIndex } })
    val position = if (lyrics && !track.syncedLyrics.isNullOrBlank()) {
        DisposableEffect(music) {
            music.setTimedLyricsVisible(true)
            onDispose { music.setTimedLyricsVisible(false) }
        }
        val progress by music.playbackProgress.collectAsStateWithLifecycle()
        music.visiblePlaybackProgress(progress).positionMs
    } else 0L
    PlayerArtwork(queue = queue.first, queueIndex = queue.second, currentTrack = track,
        currentPosition = position, showLyrics = lyrics, musicViewModel = music,
        isTablet = tablet, onToggleLyrics = toggleLyrics)
}

@Composable
private fun ClockedPlayerProgress(state: MusicUiState, music: MusicViewModel, modifier: Modifier) {
    val cachedProgress by music.playbackProgress.collectAsStateWithLifecycle()
    val progress = music.visiblePlaybackProgress(cachedProgress)
    PlayerProgress(currentPosition = progress.positionMs, uiState = state.copy(position = progress.positionMs, duration = progress.durationMs.takeIf { it > 0 } ?: state.duration), musicViewModel = music, modifier = modifier)
}

@Composable
internal fun PlayOnHeader(refreshing:Boolean,onRefresh:()->Unit) {
    Row(Modifier.fillMaxWidth().padding(start=24.dp,end=12.dp,bottom=4.dp),verticalAlignment=Alignment.CenterVertically) {
        Text("Play on",Modifier.weight(1f),style=MaterialTheme.typography.titleLarge,fontWeight=FontWeight.Bold)
        IconButton(onClick=onRefresh,enabled=!refreshing) {
            if(refreshing)CircularProgressIndicator(Modifier.size(22.dp).semantics{contentDescription="Refreshing devices"},strokeWidth=2.dp,color=MaterialTheme.colorScheme.primary)
            else Icon(Icons.Outlined.Refresh,"Refresh devices",tint=MaterialTheme.colorScheme.primary)
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun AudioLanguageSheet(track: Track,
    languages: `in`.synthora.musicbox.network.AlexaBackendApi.AudioLanguages,
    onDismiss: () -> Unit,
    onSelect: (`in`.synthora.musicbox.network.AlexaBackendApi.AudioLanguage) -> Unit) {
    val sheet = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val sheetScope = androidx.compose.runtime.rememberCoroutineScope()
    var selecting by remember { mutableStateOf(false) }
    val selected = `in`.synthora.musicbox.network.selectedAudioLanguage(track.localUri)
        ?: languages.selected.ifBlank { languages.tracks.firstOrNull { it.original }?.id.orEmpty() }
    ModalBottomSheet(onDismissRequest = onDismiss,
        sheetState = sheet,
        shape = androidx.compose.ui.graphics.RectangleShape,
        containerColor = `in`.synthora.musicbox.ui.theme.glassSheetColor()) {
        Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).stableNavigationBarsPadding().padding(bottom = 16.dp)) {
            Text("Audio language", Modifier.padding(horizontal = 24.dp, vertical = 8.dp),
                style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold)
            Text(track.title, Modifier.padding(horizontal = 24.dp, vertical = 4.dp),
                style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            languages.tracks.forEach { language ->
                androidx.compose.material3.ListItem(
                    headlineContent = { Text(language.label) },
                    supportingContent = { Text(if (language.original) "Original audio" else if (language.autoDubbed) "AI generated" else "Alternate audio") },
                    leadingContent = { androidx.compose.material3.RadioButton(selected = language.id == selected, onClick = null) },
                    modifier = Modifier.fillMaxWidth().selectable(selected = language.id == selected,
                        enabled = !selecting, role = androidx.compose.ui.semantics.Role.RadioButton) {
                        selecting = true
                        sheetScope.launch { sheet.hide(); onSelect(language) }
                    },
                    colors = androidx.compose.material3.ListItemDefaults.colors(containerColor = Color.Transparent))
            }
        }
    }
}
