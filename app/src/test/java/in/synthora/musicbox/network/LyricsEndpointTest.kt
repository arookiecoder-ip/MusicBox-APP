package `in`.synthora.musicbox.network

import `in`.synthora.musicbox.utils.parseLrc
import kotlinx.serialization.json.Json
import org.junit.Assert.*
import org.junit.Test

class LyricsEndpointTest {
    @Test fun videoTimingKeepsProviderOffsetsAndMilliseconds() {
        val payload = Json.parseToJsonElement("""
            {"lines":[{"text":"Intro","start_ms":0},{"text":"Next","start_ms":61234},
                       {"text":"Invalid","start_ms":-5},{"text":"Missing"}]}
        """.trimIndent()).objectOrEmpty()
        val lrc = requireNotNull(recordingLyricsAsLrc(payload))
        assertEquals(listOf(0L, 61234L), parseLrc(lrc).map { it.timeMs })
        assertEquals(listOf("Intro", "Next"), parseLrc(lrc).map { it.text })
    }

    @Test fun anAlternateEditCannotProvideTimingWhenDurationDiffers() {
        assertTrue(lyricsDurationMatchesRecording(180.5, 180))
        assertFalse(lyricsDurationMatchesRecording(184.0, 180))
        assertTrue(lyricsDurationMatchesRecording(184.0, null))
    }

    @Test fun officialSearchUsesDocumentedFieldNamesRatherThanTheRetiredProxy() {
        assertEquals("https://lrclib.net/api/search",LRCLIB_SEARCH_URL)
        assertEquals(mapOf("track_name" to "Song","artist_name" to "Artist","album_name" to "Album"),lrclibSearchParameters("Song","Artist","Album"))
    }
    @Test fun missingOptionalMetadataDoesNotSendEmptyArtistOrAlbumFilters() {
        assertEquals(mapOf("track_name" to "Song"),lrclibSearchParameters("Song",""))
    }
    @Test fun officialVideoMetadataDoesNotBlockFindingTheSong() {
        assertEquals("Song",LyricsApi.cleanSongTitle("Artist - Song (Official Music Video)","Artist"))
        assertEquals("Song",LyricsApi.cleanSongTitle("Song [Lyrics] (HD)"))
        assertEquals("Song",LyricsApi.cleanSongTitle("Song (feat. Guest)"))
    }

}
