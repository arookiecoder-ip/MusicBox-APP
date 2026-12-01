package `in`.synthora.musicbox

import androidx.compose.foundation.layout.*
import androidx.compose.material3.Surface
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.unit.dp
import androidx.media3.common.ForwardingPlayer
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import androidx.test.platform.app.InstrumentationRegistry
import `in`.synthora.musicbox.models.Track
import `in`.synthora.musicbox.network.BrowseParser
import `in`.synthora.musicbox.services.*
import `in`.synthora.musicbox.ui.components.*
import `in`.synthora.musicbox.ui.components.player.QueueBottomSheetContent
import `in`.synthora.musicbox.ui.screens.HomeContent
import `in`.synthora.musicbox.ui.theme.JUKETheme
import `in`.synthora.musicbox.viewmodels.HomeUiState
import `in`.synthora.musicbox.viewmodels.MusicUiState
import kotlinx.serialization.json.*
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test

@UnstableApi
class QueueSelectionRegressionTest {
    @get:Rule val compose = createComposeRule()
    private val songs = (0..2).map { Track("song$it", "Song $it", "Artist", durationSec=180, ytVideoId="video00000$it") }

    @Test fun queueUsesALightSurfaceWithLightThemeText() {
        var dark by mutableStateOf(false)
        compose.setContent {
            JUKETheme(darkTheme = dark) {
                Surface(Modifier.fillMaxWidth().height(360.dp)) {
                    QueueBottomSheetContent(songs[0], songs, 0, MusicUiState(), {}, { _, _ -> }, { _, _ -> }, {})
                }
            }
        }
        val queue = compose.onNodeWithTag("Queue palette background")
        assertTrue(queue.captureToImage().toPixelMap()[2, 10].luminance() > .85f)
        compose.runOnIdle { dark = true }
        assertTrue(queue.captureToImage().toPixelMap()[2, 10].luminance() < .15f)
    }

    @Test fun queueEntrySnapshotCannotAttachThePreviousAggregateTitleToTheNewSong() {
        InstrumentationRegistry.getInstrumentation().runOnMainSync {
            val player=ExoPlayer.Builder(InstrumentationRegistry.getInstrumentation().targetContext).build()
            try {
                player.setMediaItems(songs.map { song -> MediaItem.Builder().setMediaId(song.uuid).setUri("file:///missing-${song.uuid}.wav")
                    .setMediaMetadata(MediaMetadata.Builder().setTitle(song.title).setArtist(song.artist).build()).build() })
                player.seekTo(1,0)
                val lagging=object:ForwardingPlayer(player) {
                    override fun getMediaMetadata(): MediaMetadata = MediaMetadata.Builder().setTitle("Song 0").build()
                }
                val snapshot=phonePlaybackSnapshot(lagging)
                assertEquals("song1",snapshot.currentId)
                assertEquals("Song 1",snapshot.currentMetadata?.title)
                player.pause()
                assertTrue(playQueueEntry(player,1))
                assertTrue(player.playWhenReady)
                player.pause()
                assertTrue(playQueueEntry(player,2))
                assertTrue(player.playWhenReady)
                player.pause()
                assertFalse(playQueueEntry(player,99))
                assertFalse(player.playWhenReady)
            } finally { player.release() }
        }
    }

    @Test fun pullingDownAtTopOfQueueClosesIt() {
        var closed = 0
        compose.setContent { JUKETheme { Surface(Modifier.fillMaxWidth().height(480.dp)) {
            QueueBottomSheetContent(songs[0], songs, 0, MusicUiState(), { closed++ }, { _, _ -> }, { _, _ -> }, {})
        } } }
        compose.onNodeWithTag("Queue rows").performTouchInput { swipeDown() }
        compose.runOnIdle { assertTrue("Pulling down from the top should close the queue", closed > 0) }
    }

    @Test fun smallPullAtTopOfQueueDoesNotCloseIt() {
        var closed = 0
        compose.setContent { JUKETheme { Surface(Modifier.fillMaxWidth().height(480.dp)) {
            QueueBottomSheetContent(songs[0], songs, 0, MusicUiState(), { closed++ }, { _, _ -> }, { _, _ -> }, {})
        } } }
        compose.onNodeWithTag("Queue rows").performTouchInput {
            down(center); moveBy(Offset(0f, 24f)); up()
        }
        compose.runOnIdle { assertEquals("A small pull must not close the queue", 0, closed) }
    }

    @Test fun stalePreparedRowsCannotReplaceTitlesOrBlockRepeatedTaps() {
        var rows by mutableStateOf(songs)
        var selected by mutableIntStateOf(0)
        var clicks=0
        val stale=PreparedQueueRows.prepare(songs)
        compose.setContent { JUKETheme { Surface(Modifier.fillMaxWidth().height(480.dp)) {
            QueueBottomSheetContent(rows[selected],rows,selected,MusicUiState(),{}, {_,_->}, {_,_->}, {},
                preparedRows=stale,onPlayEntry={_,index-> selected=index;clicks++ })
        } } }
        compose.runOnIdle { rows=songs.map { it.copy(title="Updated ${it.title}") } }
        compose.onNodeWithText("Updated Song 1").assertExists()
        repeat(6) {
            val index=1+it%2
            compose.onNodeWithTag("Queue row song$index").performTouchInput {
                down(center);moveBy(Offset(1f,1f));up()
            }
            compose.onNodeWithTag("Queue row song$index").assertIsSelected()
        }
        compose.runOnIdle { assertEquals(6,clicks) }
        compose.onNodeWithText("Song 0",substring=false).assertDoesNotExist()
    }

    @Test fun speedDialHoldUsesSongActionsAndDismissThenTapStillPlays() {
        val menu=MediaMenuController()
        var plays=0
        compose.setContent { JUKETheme { CompositionLocalProvider(LocalMediaMenu provides menu) {
            HomeContent(HomeUiState(recentTracks=songs,isLoading=false),"",onPlayTracks={_,_->plays++})
        } } }
        compose.onNodeWithTag("Speed dial video000001").performTouchInput { longClick() }
        compose.runOnIdle {
            assertNotNull(menu.track);assertNull(menu.item)
            assertEquals("Song 1",menu.track?.title)
            assertEquals("video000001",menu.track?.ytVideoId)
            assertEquals(0,plays);menu.dismiss()
        }
        compose.onNodeWithTag("Speed dial video000001").performTouchInput { click() }
        compose.runOnIdle { assertEquals(1,plays) }
        val playlist=BrowseParser.item(buildJsonObject { put("playlistId","PLfixture");put("title","Playlist") })
        compose.runOnIdle { menu.show(playlist);assertNotNull(menu.item);assertNull(menu.track) }
    }
    @Test fun updatedCardCallbacksAndNavigationSurviveStateChangesBetweenDownAndUp() {
        var revision by mutableIntStateOf(0)
        var selected by mutableIntStateOf(0)
        var cardResult=-1
        var tabClicks=0
        compose.setContent { JUKETheme { Column {
            val currentRevision=revision
            CompactTrackCard(songs[0],onClick={cardResult=currentRevision})
            GlassNavBar((0..2).map { index -> GlassNavItem("Tab $index",selected==index,
                {selected=index;tabClicks++},icon={}) })
        } } }
        compose.runOnIdle { revision=7 }
        compose.onNodeWithText("Song 0").performTouchInput { click() }
        compose.runOnIdle { assertEquals(7,cardResult) }
        repeat(6) { attempt ->
            val index=1+attempt%2
            compose.onNodeWithText("Tab $index").performTouchInput { down(center) }
            compose.runOnIdle { revision++ }
            compose.onNodeWithText("Tab $index").performTouchInput { up() }
            compose.runOnIdle { assertEquals(index,selected) }
        }
        compose.runOnIdle { assertEquals(6,tabClicks) }
    }

    @Test fun intermediatePlaybackFramesNeverShowAInsideBRow() {
        val context=InstrumentationRegistry.getInstrumentation().targetContext
        fun image(name:String,color:Int):String {
            val file=java.io.File(context.cacheDir,"queue-$name-${System.nanoTime()}.png")
            val bitmap=android.graphics.Bitmap.createBitmap(32,32,android.graphics.Bitmap.Config.ARGB_8888)
            bitmap.eraseColor(color)
            file.outputStream().use { bitmap.compress(android.graphics.Bitmap.CompressFormat.PNG,100,it) }
            bitmap.recycle()
            return android.net.Uri.fromFile(file).toString()
        }
        val a=songs[0].copy(thumbnailUri=image("a",android.graphics.Color.RED))
        val b=songs[1].copy(thumbnailUri=image("b",android.graphics.Color.BLUE))
        val canonical=listOf(a,b)
        val known=canonical.associateBy { it.uuid }
        val presenter=TrackQueuePresentation()
        var snapshot by mutableStateOf(PhonePlaybackSnapshot(canonical.map { it.uuid },a.uuid,a))
        var remote by mutableStateOf(false)
        val emissions=mutableListOf<List<Track>>()
        compose.setContent { JUKETheme { Surface(Modifier.fillMaxWidth().height(420.dp)) {
            val resolved=if(remote) canonical else snapshot.resolveTracks(known)
            val rows=presenter.present(resolved,active=snapshot.currentMetadata)
            val index=canonical.indexOfFirst { it.uuid==snapshot.currentId }
            SideEffect { emissions += rows }
            QueueBottomSheetContent(canonical[index],rows,index,MusicUiState(),{}, {_,_->}, {_,_->}, {})
        } } }
        fun assertBlue() {
            val pixels=compose.onNodeWithTag("Queue artwork ${b.uuid}",useUnmergedTree=true).captureToImage().toPixelMap()
            val color=pixels[5.coerceAtMost(pixels.width-1),5.coerceAtMost(pixels.height-1)]
            assertTrue("B must retain its blue artwork, got $color",color.blue>color.red+.2f)
        }
        compose.waitUntil(7000) {
            val pixels=compose.onNodeWithTag("Queue artwork ${b.uuid}",useUnmergedTree=true).captureToImage().toPixelMap()
            val c=pixels[5.coerceAtMost(pixels.width-1),5.coerceAtMost(pixels.height-1)]
            c.blue>c.red+.2f
        }
        // Stop the clock so assertions inspect the intermediate frame rather than
        // letting a settled final B update hide the transient corrupt row.
        compose.mainClock.autoAdvance=false
        for (remoteMode in listOf(false,true)) {
            compose.runOnIdle { remote=remoteMode }
            repeat(4) { attempt ->
                val current=if(attempt%2==0)b else a
                val prior=if(attempt%2==0)a else b
                compose.runOnIdle { snapshot=PhonePlaybackSnapshot(canonical.map { it.uuid },current.uuid,
                    prior.copy(uuid=current.uuid,ytVideoId=current.ytVideoId)) }
                compose.mainClock.advanceTimeByFrame()
                compose.onNodeWithTag("Queue row ${b.uuid}").assert(hasAnyDescendant(hasText("Song 1",substring=false)))
                assertBlue()
                compose.runOnIdle { snapshot=PhonePlaybackSnapshot(canonical.map { it.uuid },current.uuid,current) }
                compose.mainClock.advanceTimeByFrame()
                assertBlue()
            }
        }
        compose.runOnIdle {
            assertTrue(emissions.isNotEmpty())
            assertTrue(emissions.all { rows -> rows.map { it.title }==canonical.map { it.title } &&
                rows.map { it.thumbnailUri }==canonical.map { it.thumbnailUri } })
        }
        compose.mainClock.autoAdvance=true
    }

    @Test fun queueTapSurvivesPlaybackAndEditingFlagsChangingWhileFingerIsDown() {
        var selected by mutableIntStateOf(0)
        var busy by mutableStateOf(false)
        var clicks=0
        compose.setContent { JUKETheme { Surface(Modifier.fillMaxWidth().height(480.dp)) {
            QueueBottomSheetContent(songs[selected],songs,selected,MusicUiState(isQueueOperationInProgress=busy),{}, {_,_->}, {_,_->}, {},
                onPlayEntry={_,index->selected=index;clicks++})
        } } }
        // State must change during a short tap. Auto-advancing until the new
        // 700ms palette animation is idle would turn the held finger into a long press.
        compose.mainClock.autoAdvance=false
        try {
            repeat(6) { attempt ->
                val row=compose.onNodeWithTag("Queue row song1")
                row.performTouchInput { down(center) }
                compose.runOnIdle { busy=!busy;selected=if(attempt%2==0) 1 else 0 }
                compose.mainClock.advanceTimeByFrame()
                row.performTouchInput { moveBy(Offset(1f,1f));up() }
                compose.mainClock.advanceTimeByFrame()
                compose.runOnIdle { assertEquals(attempt+1,clicks); assertEquals(1,selected) }
                compose.mainClock.advanceTimeBy(800)
            }
        } finally { compose.mainClock.autoAdvance=true }
    }

    @Test fun playlistDownloadBadgeSurvivesCompletionCancellationAndRestartBetweenFrames() {
        val progress = (0..2).map { mutableStateOf<Int?>(25) }
        val downloaded = (0..2).map { mutableStateOf(false) }
        compose.setContent { JUKETheme { Column {
            progress.forEachIndexed { index, value ->
                Box(Modifier.size(40.dp).testTag("download-$index")) {
                    DownloadStateBadge(downloaded[index].value, value.value)
                }
            }
        } } }
        compose.mainClock.autoAdvance=false
        repeat(12) { step ->
            compose.runOnIdle {
                progress.forEachIndexed { index, value ->
                    value.value=when((step+index)%4) { 0->null;1-> -1;2->100;else->70 }
                    downloaded[index].value=value.value==null
                }
                androidx.compose.runtime.snapshots.Snapshot.sendApplyNotifications()
            }
            // Semantics are queried while the preceding frame can still be attached.
            (0..2).forEach { compose.onNodeWithTag("download-$it").fetchSemanticsNode() }
            compose.mainClock.advanceTimeByFrame()
        }
        compose.runOnIdle { progress.forEach { it.value=null };downloaded.forEach { it.value=true } }
        compose.mainClock.advanceTimeByFrame()
        compose.onAllNodesWithContentDescription("Downloaded").assertCountEquals(3)
    }

    @Test fun realServiceQueueTapPlaysAfterPauseAndKeepsOrdinaryPausedSeekingPaused() {
        val instrumentation=InstrumentationRegistry.getInstrumentation()
        val context=instrumentation.targetContext
        val prefs=context.getSharedPreferences("music_settings_prefs",android.content.Context.MODE_PRIVATE)
        val savedOutput=prefs.getString("playback_output",null)
        prefs.edit().putString("playback_output","PHONE").commit()
        val audio=java.io.File(context.cacheDir,"queue-service-${System.nanoTime()}.wav").apply {
            writeBytes(PlaybackStreamRegressionTest.AudioServer.audioSample())
        }
        try {
            androidx.test.core.app.ActivityScenario.launch(MainActivity::class.java).use {
                lateinit var future:com.google.common.util.concurrent.ListenableFuture<androidx.media3.session.MediaController>
                instrumentation.runOnMainSync {
                    future=androidx.media3.session.MediaController.Builder(context,androidx.media3.session.SessionToken(context,
                        android.content.ComponentName(context,PlaybackService::class.java))).buildAsync()
                }
                val controller=future.get(20,java.util.concurrent.TimeUnit.SECONDS)
                val manager=PlaybackManager.getInstance(context)
                fun waitFor(id:String,playing:Boolean) {
                    val deadline=android.os.SystemClock.elapsedRealtime()+10_000
                    while(android.os.SystemClock.elapsedRealtime()<deadline) {
                        var matches=false
                        instrumentation.runOnMainSync { matches=controller.currentMediaItem?.mediaId==id && controller.isPlaying==playing }
                        if(matches) return
                        android.os.SystemClock.sleep(25)
                    }
                    fail("Renderer did not reach $id playing=$playing")
                }
                try {
                    instrumentation.runOnMainSync {
                        PhonePlaybackOwnership.forget(allowOffline=true)
                        PhonePlaybackOwnership.beginSongPreparation()
                        manager.setQueue(songs.take(2).map { song -> song.copy(localUri=audio.toURI().toString(),isStream=false) })
                    }
                    try { waitFor(songs[0].uuid,true) }
                    finally { instrumentation.runOnMainSync { PhonePlaybackOwnership.endSongPreparation() } }
                    repeat(4) { attempt ->
                        val target=songs[(attempt+1)%2]
                        kotlinx.coroutines.runBlocking {
                            PlaybackService.pausePhoneForHandoff()
                            kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Main) { manager.cancelPendingStart() }
                            assertTrue(manager.seekToQueueEntry(target.uuid))
                        }
                        waitFor(target.uuid,true)
                        instrumentation.runOnMainSync { controller.pause() }
                        waitFor(target.uuid,false)
                        instrumentation.runOnMainSync { manager.seekTo(200) }
                        waitFor(target.uuid,false)
                    }
                    assertFalse(kotlinx.coroutines.runBlocking { manager.seekToQueueEntry("removed-entry") })
                    val model=(context.applicationContext as JukeApplication).playbackModel()
                    fun shell(command:String) {
                        android.os.ParcelFileDescriptor.AutoCloseInputStream(instrumentation.uiAutomation.executeShellCommand(command)).use { it.readBytes() }
                    }
                    fun waitForState(description:String, condition:()->Boolean) {
                        val deadline=android.os.SystemClock.elapsedRealtime()+10_000
                        while(android.os.SystemClock.elapsedRealtime()<deadline) {
                            if(condition())return
                            android.os.SystemClock.sleep(25)
                        }
                        fail(description)
                    }
                    try {
                        waitForState("Model did not observe A") { model.uiState.value.currentTrack?.uuid==songs[0].uuid }
                        shell("svc wifi disable")
                        shell("svc data disable")
                        waitForState("Emulator network did not disconnect") {
                            `in`.synthora.musicbox.network.NetworkFeedback.refresh(context)
                            !`in`.synthora.musicbox.network.NetworkFeedback.online.value
                        }
                        instrumentation.runOnMainSync { controller.play() }
                        waitFor(songs[0].uuid, true)
                        instrumentation.runOnMainSync { controller.pause() }
                        waitFor(songs[0].uuid, false)
                        // A paused seek and a new subscriber must retain the real cursor
                        // without resuming audio or adding a paused/background timer.
                        val clockScope=CoroutineScope(SupervisorJob()+Dispatchers.Main.immediate)
                        try {
                            var clockJob=clockScope.launch { model.playbackProgress.collect {} }
                            instrumentation.runOnMainSync { manager.seekTo(1_200);controller.pause() }
                            waitForState("Paused seek did not update progress") {
                                model.playbackProgress.value.positionMs in 1_100L..1_350L && !model.uiState.value.isPlaying
                            }
                            kotlinx.coroutines.runBlocking { clockJob.cancelAndJoin() }
                            android.os.SystemClock.sleep(350)
                            val reopened=java.util.concurrent.CopyOnWriteArrayList<PlaybackProgress>()
                            clockJob=clockScope.launch { model.playbackProgress.collect { reopened += it } }
                            waitForState("Paused progress was lost when reopening") { reopened.isNotEmpty() }
                            assertTrue("Reopened paused player briefly reset to zero",reopened.all { it.positionMs in 1_100L..1_350L })
                            instrumentation.runOnMainSync { assertFalse(controller.isPlaying) }
                            kotlinx.coroutines.runBlocking { clockJob.cancelAndJoin() }
                        } finally { clockScope.cancel() }
                        val audioManager=context.getSystemService(android.media.AudioManager::class.java)
                        val activityManager = context.getSystemService(android.app.ActivityManager::class.java)
                        @Suppress("DEPRECATION")
                        fun phoneServiceIsForeground() = activityManager.getRunningServices(Int.MAX_VALUE).any {
                            it.service.className == PlaybackService::class.java.name && it.foreground
                        }
                        fun mode(value:Int) {
                            instrumentation.runOnMainSync { audioManager.mode=value }
                            waitForState("Audio mode did not change") { audioManager.mode==value }
                        }
                        assertTrue(kotlinx.coroutines.runBlocking { manager.seekToQueueEntry(songs[0].uuid) })
                        waitFor(songs[0].uuid,true)
                        waitForState("Playback service never entered the foreground", ::phoneServiceIsForeground)
                        val focusRequest=android.media.AudioFocusRequest.Builder(android.media.AudioManager.AUDIOFOCUS_GAIN_TRANSIENT)
                            .setAudioAttributes(android.media.AudioAttributes.Builder().setUsage(android.media.AudioAttributes.USAGE_VOICE_COMMUNICATION).build())
                            .setOnAudioFocusChangeListener({},android.os.Handler(android.os.Looper.getMainLooper())).build()
                        try {
                            instrumentation.runOnMainSync { assertEquals(android.media.AudioManager.AUDIOFOCUS_REQUEST_GRANTED,audioManager.requestAudioFocus(focusRequest)) }
                            waitFor(songs[0].uuid,false) // Focus is lost before the modem reports call mode.
                            mode(android.media.AudioManager.MODE_IN_COMMUNICATION)
                            instrumentation.runOnMainSync { audioManager.abandonAudioFocusRequest(focusRequest) }
                            android.os.SystemClock.sleep(700)
                            instrumentation.runOnMainSync { assertFalse("Focus gain while call is active must not resume",controller.isPlaying) }
                            assertTrue("Call pause demoted the foreground playback service", phoneServiceIsForeground())
                            // MODE_NORMAL can precede the call's final audio buffers.
                            val lingering = android.media.MediaPlayer()
                            try {
                                instrumentation.runOnMainSync {
                                    lingering.setDataSource(audio.absolutePath)
                                    lingering.isLooping = true
                                    lingering.prepare()
                                    lingering.start()
                                }
                                waitForState("Lingering audio did not become active") { audioManager.isMusicActive }
                                mode(android.media.AudioManager.MODE_NORMAL)
                                android.os.SystemClock.sleep(1_600)
                                instrumentation.runOnMainSync {
                                    assertFalse("Playback must wait for the call audio route to settle", controller.isPlaying)
                                }
                                waitFor(songs[0].uuid, true)
                                assertTrue("Resumed playback lost its foreground service", phoneServiceIsForeground())
                                instrumentation.runOnMainSync { lingering.stop() }
                            } finally { instrumentation.runOnMainSync { lingering.release() } }
                            waitFor(songs[0].uuid,true)
                            // Several OEM focus-loss callbacks can arrive just after hang-up.
                            val lateFocus = android.media.AudioFocusRequest.Builder(android.media.AudioManager.AUDIOFOCUS_GAIN)
                                .setAudioAttributes(android.media.AudioAttributes.Builder().setUsage(android.media.AudioAttributes.USAGE_MEDIA).build())
                                .setOnAudioFocusChangeListener({}, android.os.Handler(android.os.Looper.getMainLooper())).build()
                            try {
                                repeat(2) {
                                    instrumentation.runOnMainSync { assertEquals(android.media.AudioManager.AUDIOFOCUS_REQUEST_GRANTED, audioManager.requestAudioFocus(lateFocus)) }
                                    waitFor(songs[0].uuid, false)
                                    instrumentation.runOnMainSync { audioManager.abandonAudioFocusRequest(lateFocus) }
                                    waitFor(songs[0].uuid, true)
                                }
                                android.os.SystemClock.sleep(1_200)
                                instrumentation.runOnMainSync { assertTrue("Post-call resume must remain playing", controller.isPlaying) }
                            } finally { instrumentation.runOnMainSync { audioManager.abandonAudioFocusRequest(lateFocus) } }
                        } finally { instrumentation.runOnMainSync { audioManager.abandonAudioFocusRequest(focusRequest) } }
                        mode(android.media.AudioManager.MODE_IN_COMMUNICATION)
                        waitFor(songs[0].uuid,false)
                        assertTrue(kotlinx.coroutines.runBlocking { manager.seekToQueueEntry(songs[0].uuid) })
                        waitFor(songs[0].uuid,true) // Explicit Play is allowed during the call.
                        instrumentation.runOnMainSync { controller.pause() }
                        waitFor(songs[0].uuid,false)
                        mode(android.media.AudioManager.MODE_NORMAL)
                        android.os.SystemClock.sleep(700)
                        instrumentation.runOnMainSync { assertFalse("Explicit pause must prevent call-end resume",controller.playWhenReady) }
                        assertTrue(kotlinx.coroutines.runBlocking { manager.seekToQueueEntry(songs[0].uuid) })
                        mode(android.media.AudioManager.MODE_IN_COMMUNICATION)
                        waitFor(songs[0].uuid,false)
                        val missing=Track("offline-requested-b","Requested B","Artist",durationSec=200,ytVideoId="offline0001")
                        instrumentation.runOnMainSync { model.playTrack(missing) }
                        fun failedB() = model.uiState.value.let { it.currentTrack?.uuid==missing.uuid && !it.isLoading && it.error!=null }
                        waitForState("Failed B reverted to A") { failedB() }
                        mode(android.media.AudioManager.MODE_NORMAL)
                        android.os.SystemClock.sleep(700)
                        instrumentation.runOnMainSync { assertFalse(controller.isPlaying);manager.seekTo(400) }
                        android.os.SystemClock.sleep(200)
                        assertTrue("Late A cursor update replaced the selected B",failedB())
                        instrumentation.runOnMainSync { model.togglePlayPause() }
                        waitForState("Retry failed to retain B") { failedB() }
                        instrumentation.runOnMainSync { assertFalse(controller.isPlaying);model.playTrackFromQueue(songs[0],0) }
                        waitFor(songs[0].uuid,true)
                        waitForState("A queue tap remained presented as paused") { model.uiState.value.currentTrack?.uuid==songs[0].uuid && model.uiState.value.isPlaying }
                    } finally {
                        instrumentation.runOnMainSync {
                            context.getSystemService(android.media.AudioManager::class.java).mode=android.media.AudioManager.MODE_NORMAL
                            model.onSignedOut()
                        }
                        shell("svc wifi enable")
                        shell("svc data enable")
                        `in`.synthora.musicbox.network.NetworkFeedback.refresh(context)
                    }
                } finally {
                    instrumentation.runOnMainSync { controller.stop();controller.clearMediaItems();controller.release();manager.release() }
                }
            }
        } finally {
            audio.delete()
            prefs.edit().apply { if(savedOutput==null)remove("playback_output") else putString("playback_output",savedOutput) }.commit()
        }
    }

}
