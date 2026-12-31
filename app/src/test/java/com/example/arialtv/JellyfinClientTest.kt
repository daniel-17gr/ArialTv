package com.example.arialtv

import com.example.arialtv.data.jellyfin.JellyfinClient
import com.example.arialtv.data.model.ConnectionMode
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class JellyfinClientTest {

    @Test
    fun connectionModeResolvesJellyfin() {
        assertEquals(ConnectionMode.JELLYFIN, ConnectionMode.fromId("jellyfin"))
        assertEquals(ConnectionMode.STANDALONE_V3, ConnectionMode.fromId("standalone"))
        assertEquals(ConnectionMode.CUSTOM_BRIDGE, ConnectionMode.fromId("bridge"))
    }

    @Test
    fun normalizeBaseUrlAddsSchemeAndTrimsTrailingSlash() {
        assertEquals("http://192.168.1.50:8096", JellyfinClient.normalizeBaseUrl(" 192.168.1.50:8096/ "))
        assertEquals("https://media.example.com", JellyfinClient.normalizeBaseUrl("https://media.example.com///"))
        assertEquals("", JellyfinClient.normalizeBaseUrl("   "))
    }

    @Test
    fun buildAuthHeaderIncludesTokenWhenPresent() {
        val noToken = JellyfinClient.buildAuthHeader(null)
        assertTrue(noToken.contains("MediaBrowser Client=\"Arial TV\""))
        assertTrue(!noToken.contains("Token="))

        val withToken = JellyfinClient.buildAuthHeader("abc123")
        assertTrue(withToken.contains("Token=\"abc123\""))
    }

    @Test
    fun parseMediaItemExtractsMovieAndSeriesFields() {
        val movieJson = JSONObject(
            """
            {
              "Id": "m-42",
              "Name": "Dune: Part Two",
              "Type": "Movie",
              "ProductionYear": 2024,
              "CommunityRating": 8.6,
              "Overview": "Paul Atreides unites with the Fremen.",
              "Genres": ["Sci-Fi", "Adventure"],
              "BackdropImageTags": ["tag0"]
            }
            """.trimIndent(),
        )
        val parsed = JellyfinClient.parseMediaItem(movieJson, "http://jf.local:8096", "tok123")
        assertNotNull(parsed)
        assertEquals("m-42", parsed!!.id)
        assertEquals("Dune: Part Two", parsed.title)
        assertEquals("2024", parsed.year)
        assertEquals("8.6", parsed.rating)
        assertEquals(1, parsed.subjectType)
        assertEquals("Sci-Fi, Adventure", parsed.genre)
        assertTrue(parsed.posterUrl.startsWith("http://jf.local:8096/Items/m-42/Images/Primary"))
        assertTrue(parsed.backdropUrl.contains("/Images/Backdrop/0"))

        val seriesJson = JSONObject("""{"Id": "s-7", "Name": "Severance", "Type": "Series"}""")
        val series = JellyfinClient.parseMediaItem(seriesJson, "http://jf.local:8096", "tok123")!!
        assertTrue(series.isSeries)
        assertEquals(series.posterUrl, series.backdropUrl)
    }

    @Test
    fun buildPlaybackStreamsCreatesDirectPlayAndAdaptiveHlsTiers() {
        val streams = JellyfinClient.buildPlaybackStreams(
            base = "http://jf.local:8096",
            token = "tok123",
            itemId = "m-42",
            mediaSourceId = "src-1",
            title = "Dune: Part Two",
            sourceResolution = 2160,
            sourceCodec = "hevc",
            season = 0,
            episode = 0,
            durationSeconds = 9900,
            sizeBytes = 12_000_000_000L,
            headers = mapOf("X-Emby-Token" to "tok123"),
        )
        // Direct Play 2160p + 1080p, 720p, 480p HLS fallbacks
        assertEquals(4, streams.size)
        assertEquals(2160, streams[0].resolution)
        assertTrue(streams[0].url.contains("/Videos/m-42/stream?static=true"))
        assertEquals(1080, streams[1].resolution)
        assertTrue(streams[1].url.contains("/Videos/m-42/master.m3u8"))
        assertEquals(720, streams[2].resolution)
        assertEquals(480, streams[3].resolution)
    }

    @Test
    fun parseSubtitleStreamsFiltersTextSubtitles() {
        val mediaStreams = JSONArray(
            """
            [
              {"Type": "Video", "Index": 0, "Height": 1080, "Codec": "hevc"},
              {"Type": "Subtitle", "Index": 2, "Language": "eng", "DisplayTitle": "English (SRT)", "IsTextSubtitleStream": true},
              {"Type": "Subtitle", "Index": 3, "Language": "eng", "DisplayTitle": "English (PGS)", "IsTextSubtitleStream": false}
            ]
            """.trimIndent(),
        )
        val subs = JellyfinClient.parseSubtitleStreams(
            base = "http://jf.local:8096",
            token = "tok123",
            itemId = "m-42",
            mediaSourceId = "src-1",
            mediaStreams = mediaStreams,
        )
        assertEquals(1, subs.size)
        assertEquals("eng", subs[0].languageCode)
        assertEquals("English (SRT)", subs[0].languageName)
        assertTrue(subs[0].url.contains("/Subtitles/2/Stream.vtt?api_key=tok123"))
    }
}
