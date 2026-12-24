package `in`.synthora.musicbox.ui.screens

import `in`.synthora.musicbox.ui.components.stableStatusBarsPadding

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import `in`.synthora.musicbox.models.Track
import `in`.synthora.musicbox.network.*
import `in`.synthora.musicbox.ui.components.*
import `in`.synthora.musicbox.viewmodels.MusicViewModel
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.JsonObject

@Composable
fun HistoryScreen(music: MusicViewModel, onBack: () -> Unit, bottomPadding: Dp) {
    val context = androidx.compose.ui.platform.LocalContext.current
    var tracks by remember { mutableStateOf<List<Track>>(emptyList()) }
    var pendingCount by remember { mutableIntStateOf(0) }
    var loading by remember { mutableStateOf(true) }
    var error by remember { mutableStateOf<String?>(null) }
    var retry by remember { mutableIntStateOf(0) }
    LaunchedEffect(retry) {
        loading = true; error = null
        try {
            val rows = `in`.synthora.musicbox.services.LocalListeningHistory.history(context)
            pendingCount = rows.count { (it as? JsonObject)?.flag("pending") == true }
            tracks = rows
                .mapNotNull { (it as? JsonObject)?.let(BrowseParser::item) }
                .filter { it.videoId.isNotBlank() }.map { it.toTrack() }
        } catch (e: CancellationException) { throw e }
        catch (e: Exception) { error = networkErrorMessage(e) ?: e.message ?: "Couldn't load history" }
        finally { loading = false }
    }
    Box(Modifier.fillMaxSize()) {
        if (error != null && tracks.isEmpty()) ConnectionErrorState(error.orEmpty(), { retry++ },
            Modifier.fillMaxSize().padding(bottom = bottomPadding))
        else LazyColumn(Modifier.fillMaxSize().stableStatusBarsPadding(), contentPadding = PaddingValues(top = 60.dp, bottom = bottomPadding + 16.dp)) {
            item { Text("History", Modifier.padding(horizontal = 20.dp, vertical = 12.dp), style = MaterialTheme.typography.headlineMedium) }
            if (pendingCount > 0 || error != null) item {
                TextButton(onClick = { retry++ }, enabled = !loading) {
                    Text(when {
                        error != null -> "History unavailable. Retry"
                        pendingCount == tracks.size -> "Showing pending listens only. Retry"
                        pendingCount == 1 -> "One listen is waiting to sync. Retry"
                        else -> "$pendingCount listens are waiting to sync. Retry"
                    })
                }
            }
            if (loading && tracks.isEmpty()) item { Box(Modifier.padding(horizontal = 20.dp)) { DiscoverySkeleton(moods = false) } }
            itemsIndexed(tracks, key = { index, track -> "$index:${track.ytVideoId}" }) { index, track ->
                SwipeToAddNextContainer(onAddNext = { music.addNext(track) }, onAddToQueue = { music.addToQueue(listOf(track)) }) {
                    FlatTrackRow(track.thumbnailUri, track.title, track.artist,
                        if (track.durationSec > 0) "%d:%02d".format(track.durationSec / 60, track.durationSec % 60) else "",
                        onClick = { music.setQueue(tracks, index) }, modifier = Modifier.padding(horizontal = 20.dp), track = track)
                }
            }
            if (!loading && error == null && tracks.isEmpty()) item { Text("Nothing played yet", Modifier.padding(20.dp)) }
        }
        DetailBackButton(onBack, Modifier.align(Alignment.TopStart))
    }
}
