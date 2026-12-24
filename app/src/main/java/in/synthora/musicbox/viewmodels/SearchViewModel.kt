package `in`.synthora.musicbox.viewmodels

import android.app.Application
import `in`.synthora.musicbox.utils.SafeLog as Log
import androidx.core.content.edit
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import `in`.synthora.musicbox.analytics.AnalyticsManager
import `in`.synthora.musicbox.models.Track
import `in`.synthora.musicbox.network.ApiClient
import `in`.synthora.musicbox.network.Backend
import `in`.synthora.musicbox.network.BackendAuthException
import `in`.synthora.musicbox.network.BrowseItem
import `in`.synthora.musicbox.network.BrowseParser
import `in`.synthora.musicbox.network.number
import `in`.synthora.musicbox.network.flag
import `in`.synthora.musicbox.network.array
import `in`.synthora.musicbox.network.imageUrl
import `in`.synthora.musicbox.network.objectOrEmpty
import `in`.synthora.musicbox.network.text
import `in`.synthora.musicbox.network.toTrack
import `in`.synthora.musicbox.services.AccountRepository
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.contentType
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonObject
import org.json.JSONObject
import java.util.Locale
import java.util.concurrent.atomic.AtomicLong

internal fun SearchUiState.editQuery(value: String) = copy(
    query = value, isSearching = false, error = null, suggestions = emptyList(),
    isShowingSuggestions = value.isNotBlank()
)

data class SearchUiState(
    val query: String = "",
    val suggestions: List<String> = emptyList(),
    val isShowingSuggestions: Boolean = false,
    val tracks: List<Track> = emptyList(),
    val artists: List<BrowseItem> = emptyList(),
    val topResult: BrowseItem? = null,
    val topArtistTracks: List<Track> = emptyList(),
    val playlists: List<BrowseItem> = emptyList(),
    val albums: List<BrowseItem> = emptyList(),
    val isSearching: Boolean = false,
    val error: String? = null,
    val recentSearches: List<String> = emptyList()
)

data class ArtistDetailUiState(
    val artist: BrowseItem? = null,
    val imageUrl: String = "",
    val subscribers: String = "",
    val description: String = "",
    val topTracks: List<Track> = emptyList(),
    val allTracks: List<Track> = emptyList(),
    val videos: List<Track> = emptyList(),
    val videosBrowseId: String = "",
    val videosLoading: Boolean = false,
    val videosNextOffset: Long = 0,
    val allVideosLoaded: Boolean = false,
    val topSongsBrowseId: String = "",
    val albums: List<BrowseItem> = emptyList(),
    val singles: List<BrowseItem> = emptyList(),
    val playlists: List<BrowseItem> = emptyList(),
    val featured: List<BrowseItem> = emptyList(),
    val additionalShelves: List<`in`.synthora.musicbox.network.BrowseShelf> = emptyList(),
    val related: List<BrowseItem> = emptyList(),
    val subscriptionChannelId: String = "",
    val subscriptionBusy: Boolean = false,
    val allSongsLoaded: Boolean = false,
    val songsNextOffset: Long = 0,
    val albumsHasMore: Boolean = false,
    val singlesHasMore: Boolean = false,
    val songsLoading: Boolean = false,
    val durationsLoading: Boolean = false,
    val isSubscribed: Boolean? = null,
    val isLoading: Boolean = false,
    val error: String? = null
)

/** Search and artist pages, from YouTube Music through the server. */
class SearchViewModel(application: Application) : AndroidViewModel(application) {

    companion object {
        private const val LIVE_SUGGESTION_DEBOUNCE_MS = 100L
        private const val MIN_SUGGESTION_QUERY_LENGTH = 2
        private const val SUGGESTION_CACHE_MAX_ENTRIES = 64
        private const val YT_SUGGESTIONS_URL =
            "https://music.youtube.com/youtubei/v1/music/get_search_suggestions?prettyPrint=false"
        private const val YT_CLIENT_NAME = "WEB_REMIX"
        private const val YT_CLIENT_VERSION = "1.20260421.03.01"
        private const val YT_CLIENT_NAME_HEADER = "67"
    }

    private val searchPrefs =
        application.getSharedPreferences("search_history", android.content.Context.MODE_PRIVATE)

    private val _uiState = MutableStateFlow(
        SearchUiState(
            recentSearches = loadRecentSearches()
        )
    )
    val uiState: StateFlow<SearchUiState> = _uiState.asStateFlow()

    private val _artistDetailState = MutableStateFlow(ArtistDetailUiState())
    val artistDetailState: StateFlow<ArtistDetailUiState> = _artistDetailState.asStateFlow()

    private val _signedOut = MutableSharedFlow<Unit>(extraBufferCapacity = 1)
    val signedOut: SharedFlow<Unit> = _signedOut.asSharedFlow()

    private var searchJob: Job? = null
    private var artistJob: Job? = null
    private var songsJob: Job? = null
    private var durationJob: Job? = null
    private val suggestionRequestNonce = AtomicLong(0L)
    private val warmupRequestNonce = AtomicLong(0L)
    private val suggestionPrefixCache =
        LinkedHashMap<String, List<String>>(SUGGESTION_CACHE_MAX_ENTRIES)

    /** Another account must not inherit this phone's recent searches. */
    fun clearAccountData() {
        resetToDiscovery()
        suggestionPrefixCache.clear()
        searchPrefs.edit().clear().apply()
        _uiState.update { it.copy(recentSearches = emptyList()) }
    }

    fun updateQuery(query: String) {
        // Skip duplicate consecutive input values (distinctUntilChanged behavior).
        if (query == _uiState.value.query) return

        // Typing always puts us in suggestion mode
        _uiState.value = _uiState.value.editQuery(query)

        searchJob?.cancel()
        val requestNonce = suggestionRequestNonce.incrementAndGet()

        if (query.length >= MIN_SUGGESTION_QUERY_LENGTH) {
            // Serve an immediate best-effort prefix hit while a fresh request is in-flight.
            getCachedSuggestions(query)?.let { cached ->
                _uiState.value = _uiState.value.copy(
                    suggestions = cached
                )
            }

            searchJob = viewModelScope.launch {
                delay(LIVE_SUGGESTION_DEBOUNCE_MS) // Fast debounce for near-immediate typing suggestions
                if (requestNonce != suggestionRequestNonce.get()) return@launch
                fetchSuggestions(query, requestNonce)
            }
        } else if (query.isNotBlank()) {
            // For short inputs, keep typing mode active but avoid remote calls.
            _uiState.value = _uiState.value.copy(
                suggestions = emptyList()
            )
        } else {
            // Clear everything when the field is emptied
            _uiState.value = _uiState.value.copy(
                suggestions = emptyList(),
                isShowingSuggestions = false,
                tracks = emptyList(),
                artists = emptyList(),
                playlists = emptyList(),
                albums = emptyList(), topResult = null, topArtistTracks = emptyList()
            )
        }
    }

    fun warmSuggestionsConnection() {
        // Run exactly once per process to warm DNS/TLS/HTTP connection for suggestion endpoint.
        if (!warmupRequestNonce.compareAndSet(0L, 1L)) return

        viewModelScope.launch {
            try {
                val warmupPayload = """
                    {
                        "input": "a",
                        "context": {
                            "client": {
                                "clientName": "WEB_REMIX",
                                "clientVersion": "1.20260414.05.00",
                                "hl": "en-US",
                                "gl": "US"
                            }
                        }
                    }
                """.trimIndent()

                ApiClient.httpClient.post(YT_SUGGESTIONS_URL) {
                    header("Referer", "https://music.youtube.com/")
                    header("X-Origin", "https://music.youtube.com")
                    contentType(ContentType.Application.Json)
                    setBody(warmupPayload)
                }.bodyAsText()

                Log.d("SearchViewModel", "YT suggestions warm-up completed")
            } catch (e: Exception) {
                Log.w("SearchViewModel", "YT suggestions warm-up failed", e)
            }
        }
    }

    private fun normalizeSuggestionKey(query: String): String {
        return query.trim().lowercase(Locale.ROOT)
    }

    private fun getCachedSuggestions(query: String): List<String>? {
        val key = normalizeSuggestionKey(query)
        var bestPrefix: String? = null

        for (cachedKey in suggestionPrefixCache.keys) {
            if (key.startsWith(cachedKey) && (bestPrefix == null || cachedKey.length > bestPrefix.length)) {
                bestPrefix = cachedKey
            }
        }

        val prefix = bestPrefix ?: return null
        val source = suggestionPrefixCache[prefix] ?: return null
        return source.filter { it.startsWith(query, ignoreCase = true) }
    }

    private fun putCachedSuggestions(query: String, suggestions: List<String>) {
        val key = normalizeSuggestionKey(query)
        suggestionPrefixCache.remove(key)
        suggestionPrefixCache[key] = suggestions

        while (suggestionPrefixCache.size > SUGGESTION_CACHE_MAX_ENTRIES) {
            val oldestKey = suggestionPrefixCache.keys.firstOrNull() ?: break
            suggestionPrefixCache.remove(oldestKey)
        }
    }

    private suspend fun fetchSuggestions(query: String, requestNonce: Long) {
        try {
            val locale = Locale.getDefault()
            val languageTag = locale.toLanguageTag().ifBlank { "en-US" }
            val region = locale.country.ifBlank { "US" }
            val payload = """
                {
                    "input": ${JSONObject.quote(query)},
                    "context": {
                        "client": {
                            "clientName": "$YT_CLIENT_NAME",
                            "clientVersion": "$YT_CLIENT_VERSION",
                            "hl": "$languageTag",
                            "gl": "$region",
                            "platform": "DESKTOP"
                        }
                    }
                }
            """.trimIndent()

            val response = ApiClient.httpClient.post(YT_SUGGESTIONS_URL) {
                header("Accept", "*/*")
                header("Accept-Language", "$languageTag,en;q=0.9")
                header("Referer", "https://music.youtube.com/")
                header("Origin", "https://music.youtube.com")
                header("X-Origin", "https://music.youtube.com")
                header("x-youtube-client-name", YT_CLIENT_NAME_HEADER)
                header("x-youtube-client-version", YT_CLIENT_VERSION)
                contentType(ContentType.Application.Json)
                setBody(payload)
            }
            val responseBody = response.bodyAsText()

            val json = JSONObject(responseBody)
            val results = mutableListOf<String>()
            val contents = json.optJSONArray("contents")

            if (contents != null) {
                for (i in 0 until contents.length()) {
                    val sectionContents = contents.getJSONObject(i)
                        .optJSONObject("searchSuggestionsSectionRenderer")
                        ?.optJSONArray("contents") ?: continue

                    for (j in 0 until sectionContents.length()) {
                        val suggestionRenderer = sectionContents.getJSONObject(j)
                            .optJSONObject("searchSuggestionRenderer")

                        val runs = suggestionRenderer
                            ?.optJSONObject("suggestion")
                            ?.optJSONArray("runs")
                        if (runs != null) {
                            val textBuilder = StringBuilder()
                            for (k in 0 until runs.length()) {
                                textBuilder.append(runs.getJSONObject(k).optString("text", ""))
                            }
                            val text = textBuilder.toString().trim()
                            if (text.isNotEmpty()) results.add(text)
                        }
                    }
                }
            }

            // Drop stale responses if a newer query was typed while this request was in-flight.
            if (requestNonce != suggestionRequestNonce.get()) return
            if (_uiState.value.query != query || !_uiState.value.isShowingSuggestions) return

            putCachedSuggestions(query, results)

            _uiState.value = _uiState.value.copy(
                suggestions = results
            )
        } catch (e: CancellationException) { throw e
        } catch (e: Exception) {
            if (requestNonce != suggestionRequestNonce.get() || _uiState.value.query != query) return
            Log.e("SearchViewModel", "Failed to fetch suggestions", e)
            _uiState.value = _uiState.value.copy(
                suggestions = emptyList()
            )
        }
    }

    fun resetToDiscovery() {
        searchJob?.cancel()
        suggestionRequestNonce.incrementAndGet()
        _uiState.value = _uiState.value.copy(query = "", suggestions = emptyList(), isShowingSuggestions = false,
            tracks = emptyList(), artists = emptyList(), playlists = emptyList(), albums = emptyList(), topResult = null,
            topArtistTracks = emptyList(), isSearching = false, error = null)
    }

    fun search(query: String) {
        val trimmedQuery = query.trim()
        val searchNonce = suggestionRequestNonce.incrementAndGet()
        searchJob?.cancel()
        // Flip out of suggestion mode immediately so results can render
        _uiState.value = _uiState.value.copy(
            isShowingSuggestions = false,
            suggestions = emptyList(),
            query = trimmedQuery, isSearching = false, error = null
        )
        if (trimmedQuery.isBlank()) {
            _uiState.value = _uiState.value.copy(
                tracks = emptyList(),
                artists = emptyList(),
                playlists = emptyList(),
                albums = emptyList(), topResult = null, topArtistTracks = emptyList()
            )
            return
        }

        AnalyticsManager.getInstance(getApplication()).trackSearchQuery(trimmedQuery)
        saveRecentSearch(trimmedQuery)

        searchJob = viewModelScope.launch {
            _uiState.value = _uiState.value.copy(isSearching = true, error = null)
            try {
                val result = Backend.get("/alexa/search/", mapOf("q" to trimmedQuery)).objectOrEmpty()
                if (searchNonce != suggestionRequestNonce.get()) return@launch
                val liked = AccountRepository.liked.value
                fun rows(key: String) = result.array(key).mapNotNull { (it as? JsonObject)?.let { raw -> BrowseParser.item(raw, key) } }
                val all = rows("all")
                val songs = `in`.synthora.musicbox.network.searchSongItems(all, rows("songs"), trimmedQuery)
                val hero = `in`.synthora.musicbox.network.relevantSearchHero(all, songs, trimmedQuery)
                val heroIndex = all.indexOf(hero)
                val preview = if (hero?.kind == "artist") all.drop(heroIndex + 1).takeWhile { it.kind == "track" }
                    .filter { `in`.synthora.musicbox.network.isAudioSearchItem(it) }.take(3).map { it.toTrack(liked) } else emptyList()
                _uiState.value = _uiState.value.copy(
                    tracks = songs.filter { it.videoId.isNotBlank() }.map { it.toTrack(liked) },
                    topResult = hero, topArtistTracks = preview,
                    artists = `in`.synthora.musicbox.network.searchKindItems(all, rows("artists"), "artist"),
                    albums = `in`.synthora.musicbox.network.searchKindItems(all, rows("albums"), "album"),
                    playlists = `in`.synthora.musicbox.network.searchKindItems(all, rows("playlists"), "playlist"),
                    isSearching = false
                )
                if (hero?.kind == "artist") {
                    try {
                        val artist = Backend.get("/api/artist/${hero.id}").objectOrEmpty()
                        val topSongs = artist.array("topSongs").mapNotNull { (it as? JsonObject)?.let(BrowseParser::item) }
                            .filter { it.videoId.isNotBlank() }.take(3).map { it.toTrack(liked) }
                        if (searchNonce == suggestionRequestNonce.get() && _uiState.value.query == trimmedQuery && _uiState.value.topResult?.id == hero.id) {
                            _uiState.value = _uiState.value.copy(topArtistTracks = topSongs.ifEmpty { preview })
                        }
                    } catch (e: CancellationException) { throw e }
                    catch (_: Exception) { /* Keep the successful search when artist enrichment is unavailable. */ }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: BackendAuthException) {
                if (searchNonce != suggestionRequestNonce.get()) return@launch
                _uiState.value = _uiState.value.copy(isSearching = false)
                _signedOut.tryEmit(Unit)
            } catch (e: Exception) {
                if (searchNonce != suggestionRequestNonce.get()) return@launch
                val noResults = e.message?.contains("no results", ignoreCase = true) == true
                _uiState.value = _uiState.value.copy(
                    isSearching = false,
                    tracks = emptyList(), artists = emptyList(), albums = emptyList(), playlists = emptyList(), topResult = null,
                    error = if (noResults) null else e.message ?: "Search failed"
                )
            }
        }
    }

    private fun loadRecentSearches(): List<String> {
        val json = searchPrefs.getString("recent_searches", null) ?: return emptyList()
        return try {
            json.split("|||")
        } catch (e: Exception) {
            emptyList()
        }
    }

    private fun saveRecentSearch(query: String) {
        val trimmed = query.trim()
        if (trimmed.isBlank()) return
        val current = loadRecentSearches().toMutableList()
        current.remove(trimmed) // remove duplicate
        current.add(0, trimmed) // add to front
        val updated = current.take(15) // keep only last 15
        searchPrefs.edit { putString("recent_searches", updated.joinToString("|||")) }
        _uiState.value = _uiState.value.copy(recentSearches = updated)
    }

    fun removeRecentSearch(query: String) {
        val current = loadRecentSearches().toMutableList()
        current.remove(query)
        searchPrefs.edit { putString("recent_searches", current.joinToString("|||")) }
        _uiState.value = _uiState.value.copy(recentSearches = current)
    }

    /** Open an artist page. [artist] carries the channel id and what is already known. */
    fun loadArtistDetails(artist: BrowseItem) {
        songsJob?.cancel()
        durationJob?.cancel()
        videosJob?.cancel()
        artistJob?.cancel()
        _artistDetailState.value = ArtistDetailUiState(artist = artist, imageUrl = artist.image, isLoading = true)
        artistJob = viewModelScope.launch {
            try {
                val data = Backend.get("/api/artist/${artist.id}").objectOrEmpty()
                val info = data["artist"].objectOrEmpty()
                val liked = AccountRepository.liked.value
                fun releases(key: String) = `in`.synthora.musicbox.network.artistCollectionItems(data, key)
                val name = info.text("name").ifBlank { artist.title }
                _artistDetailState.value = ArtistDetailUiState(
                    artist = artist.copy(title = name),
                    imageUrl = imageUrl(info["thumbnails"]).ifBlank { artist.image },
                    subscribers = info.text("subscribers"),
                    subscriptionChannelId = info.text("canonicalChannelId", "channelId", "channel_id").ifBlank { artist.id },
                    description = info.text("description"),
                    topTracks = data.array("topSongs").mapNotNull { (it as? JsonObject)?.let(BrowseParser::item) }
                        .filter { it.videoId.isNotBlank() }.map { it.toTrack(liked) },
                    videos = `in`.synthora.musicbox.network.artistVideoItems(data).map { it.toTrack(liked) },
                    videosBrowseId = info["videos"].objectOrEmpty().text("browseId", "playlistId"),
                    topSongsBrowseId = data.text("topSongsBrowseId"),
                    albums = releases("albums"),
                    singles = releases("singles"),
                    playlists = releases("playlists"),
                    featured = releases("featured"),
                    additionalShelves = `in`.synthora.musicbox.network.artistAdditionalShelves(data),
                    albumsHasMore = info["albums"].objectOrEmpty().text("params").isNotBlank(),
                    singlesHasMore = info["singles"].objectOrEmpty().text("params").isNotBlank(),
                    related = data.array("related").mapNotNull { (it as? JsonObject)?.let { row -> BrowseParser.item(row, "related") } }.filter { it.id.isNotBlank() },
                    isSubscribed = null,
                    isLoading = false
                )
                loadAllArtistSongs()
                if (_artistDetailState.value.topSongsBrowseId.isBlank()) enrichPreviewDurations(artist.id)
                val subscribed = subscribedArtists()?.contains(_artistDetailState.value.subscriptionChannelId.ifBlank { artist.id })
                _artistDetailState.update { it.copy(isSubscribed = subscribed) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: BackendAuthException) {
                _artistDetailState.update { it.copy(isLoading = false) }
                _signedOut.tryEmit(Unit)
            } catch (e: Exception) {
                _artistDetailState.update { it.copy(isLoading = false, error = `in`.synthora.musicbox.network.networkErrorMessage(e) ?: e.message ?: "Failed to load artist") }
            }
        }
    }

    private var videosJob: Job? = null
    private var videosRequest=0L
    fun loadAllArtistVideos() {
        val state=_artistDetailState.value
        val artist=state.artist ?: return
        if(state.videosLoading || state.allVideosLoaded || state.videosBrowseId.isBlank()) return
        val request=++videosRequest
        videosJob?.cancel()
        _artistDetailState.update { it.copy(videosLoading=true,error=null) }
        videosJob=viewModelScope.launch {
            try {
                val data=Backend.get("/api/library/playlists/${state.videosBrowseId}",mapOf("offset" to state.videosNextOffset.toString(),"limit" to "30")).objectOrEmpty()
                val rows=data.array("tracks").mapNotNull { it as? JsonObject }.map(BrowseParser::item)
                    .filter { it.videoId.isNotBlank() }.map { it.copy(id=it.videoId,kind="track").toTrack(AccountRepository.liked.value) }
                if(_artistDetailState.value.artist?.id==artist.id && request==videosRequest) _artistDetailState.update { it.copy(
                    videos=(it.videos+rows).distinctBy { row->row.ytVideoId },
                    videosNextOffset=data.number("next_offset").takeIf { n->n>state.videosNextOffset } ?: state.videosNextOffset+rows.size,
                    allVideosLoaded=!data.flag("has_more") || rows.isEmpty()) }
            } catch(e:CancellationException) { throw e }
            catch(e:BackendAuthException) { _signedOut.tryEmit(Unit) }
            catch(e:Exception) { if(_artistDetailState.value.artist?.id==artist.id && request==videosRequest) _artistDetailState.update { it.copy(error=e.message ?: "Could not load artist videos") } }
            finally { if(_artistDetailState.value.artist?.id==artist.id && request==videosRequest) _artistDetailState.update { it.copy(videosLoading=false) } }
        }
    }

    fun loadAllArtistSongs() {
        val state = _artistDetailState.value
        val artist = state.artist ?: return
        if (state.songsLoading || state.allSongsLoaded || state.topSongsBrowseId.isBlank()) return
        _artistDetailState.update { it.copy(songsLoading = true, error = null) }
        songsJob = viewModelScope.launch {
            try {
                val data = Backend.get("/api/library/playlists/${state.topSongsBrowseId}",
                    mapOf("offset" to state.songsNextOffset.toString(), "limit" to "30")).objectOrEmpty()
                val songs = data.array("tracks").mapNotNull { (it as? JsonObject)?.let(BrowseParser::item) }
                    .filter { it.videoId.isNotBlank() }.map { it.toTrack(AccountRepository.liked.value) }
                if (_artistDetailState.value.artist?.id != artist.id) return@launch
                _artistDetailState.update { current ->
                    val loaded = (current.allTracks + songs).distinctBy { it.ytVideoId }
                    val durations = loaded.filter { it.durationSec > 0 }.associateBy { it.ytVideoId }
                    current.copy(allTracks = loaded,
                        topTracks = current.topTracks.map { track -> durations[track.ytVideoId]?.let { track.copy(durationSec = it.durationSec) } ?: track },
                        songsNextOffset = data.number("next_offset").takeIf { it > state.songsNextOffset } ?: state.songsNextOffset + songs.size,
                        allSongsLoaded = !data.flag("has_more") || songs.isEmpty())
                }

            } catch (e: CancellationException) { throw e }
            catch (e: BackendAuthException) { _signedOut.tryEmit(Unit) }
            catch (e: Exception) { _artistDetailState.update { it.copy(error = `in`.synthora.musicbox.network.networkErrorMessage(e) ?: e.message ?: "Could not load artist songs") } }
            finally {
                if (_artistDetailState.value.artist?.id == artist.id) {
                    _artistDetailState.update { it.copy(songsLoading = false) }
                    if (state.songsNextOffset == 0L) enrichPreviewDurations(artist.id)
                }
            }
        }
    }

    private fun enrichPreviewDurations(artistId: String) {
        val missing = _artistDetailState.value.topTracks.take(5).filter { it.durationSec <= 0 }
        if (missing.isEmpty()) return
        durationJob?.cancel()
        _artistDetailState.update { it.copy(durationsLoading = true) }
        durationJob = viewModelScope.launch {
            try {
                for (track in missing) {
                    if (_artistDetailState.value.artist?.id != artistId) break
                    val seconds = try {
                        val metadata = Backend.get("/api/track/${track.ytVideoId}/metadata").objectOrEmpty()
                        (metadata.number("duration_ms") / 1000).toInt()
                    } catch (e: CancellationException) { throw e }
                    catch (e: BackendAuthException) { _signedOut.tryEmit(Unit); break }
                    catch (_: Exception) {
                        try {
                            val result = Backend.get("/alexa/search/", mapOf("q" to track.ytVideoId.orEmpty())).objectOrEmpty()
                            (result.array("songs") + result.array("all")).mapNotNull { (it as? JsonObject)?.let(BrowseParser::item) }
                                .firstOrNull { it.videoId == track.ytVideoId && it.durationMs > 0 }?.durationMs?.div(1000)?.toInt() ?: 0
                        } catch (e: CancellationException) { throw e }
                        catch (_: Exception) { 0 }
                    }
                    if (seconds > 0 && _artistDetailState.value.artist?.id == artistId) _artistDetailState.update { current ->
                        current.copy(topTracks = current.topTracks.map { if (it.ytVideoId == track.ytVideoId) it.copy(durationSec = seconds) else it })
                    }
                }
            } finally {
                if (_artistDetailState.value.artist?.id == artistId) _artistDetailState.update { it.copy(durationsLoading = false) }
            }
        }
    }

    fun loadArtistDetailsById(artistId: String, name: String = "") {
        loadArtistDetails(BrowseItem(artistId, "artist", name, "", "", "", "", 0, artistId, "", false, JsonObject(emptyMap())))
    }

    /** Resolve an artist by name (songs from a radio may carry only the name), then open it. */
    fun loadArtistDetailsByName(name: String) {
        videosJob?.cancel()
        artistJob?.cancel()
        _artistDetailState.value = ArtistDetailUiState(isLoading = true)
        artistJob = viewModelScope.launch {
            try {
                val id = Backend.get("/api/artist/resolve/", mapOf("name" to name)).objectOrEmpty()
                    .text("channel_id", "artist_id", "id")
                if (id.isBlank()) {
                    _artistDetailState.update { it.copy(isLoading = false, error = "Artist not found") }
                } else {
                    loadArtistDetailsById(id, name)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _artistDetailState.update { it.copy(isLoading = false, error = `in`.synthora.musicbox.network.networkErrorMessage(e) ?: e.message ?: "Artist not found") }
            }
        }
    }

    private suspend fun subscribedArtists(): Set<String>? = try {
        Backend.get("/api/subscribed_artists/").objectOrEmpty().array("artists")
            .map { it.objectOrEmpty().text("channel_id", "browseId", "id") }.filter { it.isNotBlank() }.toSet()
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        null
    }

    /** Subscribe to or unsubscribe from the artist on YouTube Music. */
    fun toggleSubscription() {
        val state = _artistDetailState.value
        val artist = state.artist ?: return
        if (state.subscriptionBusy) return
        if (state.isSubscribed == null) {
            viewModelScope.launch {
                _artistDetailState.update { it.copy(subscriptionBusy = true) }
                val ids = subscribedArtists()
                if (_artistDetailState.value.artist?.id == artist.id) _artistDetailState.update {
                    it.copy(subscriptionBusy = false, isSubscribed = ids?.contains(it.subscriptionChannelId.ifBlank { artist.id }),
                        error = if (ids == null) "Couldn't read subscriptions. Check your connection and retry." else null)
                }
            }
            return
        }
        val channelId = state.subscriptionChannelId.ifBlank { artist.id }
        val subscribe = state.isSubscribed != true
        viewModelScope.launch {
            _artistDetailState.update { it.copy(isSubscribed = subscribe, subscriptionBusy = true) }
            try {
                val body = JsonObject(mapOf("channel_id" to kotlinx.serialization.json.JsonPrimitive(channelId)))
                if (subscribe) Backend.post("/api/subscribed_artists/", body) else Backend.delete("/api/subscribed_artists/", body, mapOf("channel_id" to channelId))
                AccountRepository.subscriptionAccepted(artist.copy(id = channelId), subscribe)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _artistDetailState.update { if (it.artist?.id == artist.id) it.copy(isSubscribed = !subscribe, error = e.message) else it }
            } finally {
                _artistDetailState.update { if (it.artist?.id == artist.id) it.copy(subscriptionBusy = false) else it }
            }
        }
    }

    fun clearError() {
        _uiState.value = _uiState.value.copy(error = null)
    }

    fun clearArtistDetail() {
        songsJob?.cancel()
        durationJob?.cancel()
        videosJob?.cancel()
        artistJob?.cancel()
        _artistDetailState.value = ArtistDetailUiState()
    }
}
