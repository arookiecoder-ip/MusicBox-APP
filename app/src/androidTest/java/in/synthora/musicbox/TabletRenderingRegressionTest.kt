package `in`.synthora.musicbox

import android.graphics.Bitmap
import android.os.Handler
import android.os.HandlerThread
import android.view.FrameMetrics
import androidx.activity.ComponentActivity
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.material3.Surface
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.test.platform.app.InstrumentationRegistry
import `in`.synthora.musicbox.models.Track
import `in`.synthora.musicbox.network.BrowseParser
import `in`.synthora.musicbox.ui.components.FadedArtwork
import `in`.synthora.musicbox.ui.components.artworkBottomFade
import `in`.synthora.musicbox.ui.screens.HomeContent
import `in`.synthora.musicbox.ui.theme.JUKETheme
import `in`.synthora.musicbox.viewmodels.HomeShelf
import `in`.synthora.musicbox.viewmodels.HomeUiState
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import java.io.File
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** Offline fixtures exercise production layout/renderers. Timing artifacts are diagnostic,
 * not a claim that emulator frame times equal a physical tablet's performance. */
class TabletRenderingRegressionTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()
    private fun measure(name: String, action: () -> Unit) {
        val frames = Collections.synchronizedList(mutableListOf<List<Long>>())
        val thread = HandlerThread("frame-metrics").apply { start() }
        val handler = Handler(thread.looper)
        val listener = android.view.Window.OnFrameMetricsAvailableListener { _, frame, _ ->
            frames.add(listOf(frame.getMetric(FrameMetrics.TOTAL_DURATION), frame.getMetric(FrameMetrics.DRAW_DURATION),
                frame.getMetric(FrameMetrics.LAYOUT_MEASURE_DURATION)))
        }
        instrumentation.runOnMainSync { compose.activity.window.addOnFrameMetricsAvailableListener(listener, handler) }
        try {
            action(); instrumentation.waitForIdleSync()
            val drained = CountDownLatch(1); handler.post { drained.countDown() }; drained.await(3, TimeUnit.SECONDS)
            val snapshot = synchronized(frames) { frames.toList() }
            val report = buildJsonObject {
                put("fixture", name); put("width_px", compose.activity.resources.displayMetrics.widthPixels)
                put("height_px", compose.activity.resources.displayMetrics.heightPixels)
                putJsonArray("frames_ns") { snapshot.forEach { row -> add(buildJsonArray { row.forEach { add(it) } }) } }
            }
            File(compose.activity.getExternalFilesDir(null), "performance/$name.json").apply { parentFile?.mkdirs(); writeText(report.toString()) }
            assertTrue("Expected rendered frames for $name", snapshot.isNotEmpty())
        } finally {
            instrumentation.runOnMainSync { compose.activity.window.removeOnFrameMetricsAvailableListener(listener) }
            thread.quitSafely()
        }
    }

    /** Tablet runs publish screenshots next to their frame reports, like the phone sweep. */
    private fun screenshot(name: String) {
        val directory = File(compose.activity.getExternalFilesDir(null), "screenshots").apply { mkdirs() }
        File(directory, "$name.png").outputStream().use {
            compose.onRoot().captureToImage().asAndroidBitmap().compress(Bitmap.CompressFormat.PNG, 100, it)
        }
    }

    @Test fun homeScrollingWithLocalArtworkReportsFrameCosts() {
        val context = instrumentation.targetContext
        val cover = File(context.cacheDir, "performance-cover.png")
        Bitmap.createBitmap(384, 384, Bitmap.Config.ARGB_8888).apply {
            eraseColor(android.graphics.Color.rgb(120, 65, 180))
            cover.outputStream().use { compress(Bitmap.CompressFormat.PNG, 100, it) }; recycle()
        }
        val shelves = (0 until 20).map { shelf ->
            val tracks = (0 until 20).map { index -> Track("$shelf-$index", "Song $shelf/$index", "Artist",
                thumbnailUri = cover.toURI().toString(), durationSec = 180,
                ytVideoId = (shelf * 20 + index).toString().padStart(11, '0')) }
            val items = tracks.map { track -> BrowseParser.item(buildJsonObject {
                put("kind", "song"); put("videoId", track.ytVideoId); put("title", track.title); put("thumbnail", track.thumbnailUri)
            }) }
            HomeShelf("shelf-$shelf", "Shelf $shelf", "songs", items, tracks)
        }
        compose.setContent { JUKETheme { Surface { HomeContent(HomeUiState(shelves = shelves, isLoading = false), "") } } }
        compose.onNodeWithTag("Home feed").assertExists()
        screenshot("tablet-home")
        measure("home-scroll") {
            repeat(5) { compose.onNodeWithTag("Home feed").performTouchInput { swipeUp(durationMillis = 350) }; compose.waitForIdle() }
            repeat(3) { compose.onNodeWithTag("Home feed").performTouchInput { swipeDown(durationMillis = 350) }; compose.waitForIdle() }
        }
    }

    @Test fun ambientRasterMemoryIsBoundedAtTabletResolution() {
        val bitmap = `in`.synthora.musicbox.ui.components.ambientRaster(
            listOf(Color.Red, Color.Green, Color.Blue), Color.Black, 2800, 1752)
        try {
            assertTrue(bitmap.width <= 512 && bitmap.height <= 512)
            assertTrue(bitmap.allocationByteCount <= 512 * 512 * 4)
            assertEquals(255, android.graphics.Color.alpha(bitmap.getPixel(bitmap.width / 2, bitmap.height / 2)))
        } finally { bitmap.recycle() }
    }

    @Test fun playerFadeKeepsTheArtworkAndRevealsTheBackdropWithoutAnOffscreenLayer() {
        val bitmap = Bitmap.createBitmap(1000, 1000, Bitmap.Config.ARGB_8888).apply { eraseColor(android.graphics.Color.RED) }
        var surface by mutableStateOf(Color(0xFFF2F2F7))
        compose.setContent {
            Box(Modifier.fillMaxSize().background(surface)) {
                FadedArtwork(bitmap, Modifier.fillMaxSize().testTag("faded-artwork"))
            }
        }
        for (themeSurface in listOf(Color(0xFFF2F2F7), Color(0xFF101015))) {
            compose.runOnIdle { surface = themeSurface }
            val image = compose.onNodeWithTag("faded-artwork").captureToImage().toPixelMap()
            val x = image.width / 2
            assertTrue("Top of cover stays opaque", image[x, image.height / 4].red > .9f &&
                image[x, image.height / 4].blue < .1f)
            val bottom = image[x, image.height - 2]
            assertTrue("Bottom matches the player surface",
                kotlin.math.abs(bottom.red - themeSurface.red) < .02f &&
                kotlin.math.abs(bottom.green - themeSurface.green) < .02f &&
                kotlin.math.abs(bottom.blue - themeSurface.blue) < .02f)
        }
    }

    @Test fun compareLegacyOffscreenFadeAndSinglePassArtworkAtTabletSize() {
        val bitmap = Bitmap.createBitmap(1200, 1200, Bitmap.Config.ARGB_8888).apply { eraseColor(android.graphics.Color.rgb(150, 70, 190)) }
        var legacy by mutableStateOf(true)
        var frame by mutableIntStateOf(0)
        compose.setContent { Box(Modifier.fillMaxSize().background(Color.Black)) {
            val motion = Modifier.fillMaxSize().graphicsLayer {
                translationY = (20 - frame % 20) * 2f
                if (legacy) alpha = .8f + (frame % 20) / 100f
            }
            if (legacy) Image(bitmap.asImageBitmap(), null, motion.artworkBottomFade(), contentScale = androidx.compose.ui.layout.ContentScale.Crop)
            else FadedArtwork(bitmap, motion)
        } }
        for (old in listOf(true, false)) {
            compose.runOnIdle { legacy = old }
            measure(if (old) "artwork-legacy" else "artwork-single-pass") {
                repeat(30) { compose.runOnIdle { frame++ }; compose.waitForIdle() }
            }
        }
    }
}
