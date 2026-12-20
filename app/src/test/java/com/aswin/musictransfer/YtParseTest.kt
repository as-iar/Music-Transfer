package com.aswin.musictransfer

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

/** p1/p2 are real, trimmed responses for a public 500-song playlist. */
class YtParseTest {
    private fun json(n: String) = JSONObject(javaClass.getResource("/$n.json")!!.readText())

    @Test fun readsBothPages() {
        for (n in listOf("p1", "p2")) {
            val t = YtParse.tracks(json(n))
            println(t)
            assertEquals(3, t.size)
            assertTrue(t.all { it.title.isNotBlank() && it.artists.isNotBlank() && it.seconds > 0 && it.id.length == 11 })
            assertNotNull(YtParse.next(json(n))!!.second)
        }
        assertEquals(500, YtParse.expectedCount(json("p1")))
        assertFalse(YtParse.loggedIn(json("p1")))
        assertFalse(YtParse.isOwn(json("p1")))
    }

    @Test fun coverArt() {
        val row = """{"musicResponsiveListItemRenderer":{"flexColumns":[{"musicResponsiveListItemFlexColumnRenderer":{"text":{"runs":[{"text":"Song"}]}}}],
            "thumbnail":{"musicThumbnailRenderer":{"thumbnail":{"thumbnails":[{"url":"https://lh3.googleusercontent.com/a=w60-h60-l90-rj","width":60},
            {"url":"https://lh3.googleusercontent.com/a=w120-h120-l90-rj","width":120}]}}}}}"""
        val t = YtParse.tracks(JSONObject("""{"musicPlaylistShelfRenderer":{"contents":[$row]}}"""))
        assertEquals("https://lh3.googleusercontent.com/a=w320-h320-l90-rj", t.single().art)
    }

    @Test fun songSearchFindsSpotifySong() {
        val found = YtParse.songs(json("s1"))
        assertEquals(Candidate("0LuignGmX_0", "Somewhere Only We Know", listOf("Keane"), 238), found.first())
        assertEquals("0LuignGmX_0", Match.best(Track("spotify:track:1", "Somewhere Only We Know", "Keane", "", 237), found)!!.uri)
        assertNull(Match.best(Track("spotify:track:2", "Somewhere Only We Know", "Lily Allen", "", 207), found))
    }

    @Test fun libraryGrid() {
        fun item(id: String) = """{"musicTwoRowItemRenderer":{"title":{"runs":[{"text":"$id"}]},"navigationEndpoint":{"browseEndpoint":{"browseId":"$id"}}}}"""
        val root = JSONObject("""{"gridRenderer":{"items":[${listOf("VLLM", "VLSE", "VLPLmine", "MPREalbum").joinToString(",") { item(it) }}],
            "continuations":[{"nextContinuationData":{"continuation":"abc"}}]}}""")
        assertEquals(listOf("VLPLmine"), YtParse.library(root).map { it.id })
        assertEquals("&ctoken=abc&continuation=abc&type=next" to null, YtParse.next(root, root))
    }

    @Test fun mergeNeverLosesSongs() {
        fun t(id: String) = Track(id, id, "a", "", 1)
        fun p(id: String, vararg s: String) = Playlist(id, id, "", true, s.map(::t))
        val m = YtParse.merge(listOf(p("A", "1", "2"), p("B", "9")), listOf(p("A", "2", "3")))
        assertEquals(listOf("2", "3", "1"), m[0].tracks.map { it.id })
        assertEquals(listOf("1"), m[0].tracks.filter { it.removed }.map { it.id })
        assertTrue(m[1].removed)
        // a song that comes back is no longer flagged
        assertFalse(YtParse.merge(m, listOf(p("A", "1")))[0].tracks.first { it.id == "1" }.removed)
    }

    @Test fun helpers() {
        assertEquals(241, YtParse.seconds("4:01")); assertEquals(3723, YtParse.seconds("1:02:03")); assertEquals(0, YtParse.seconds(""))
        assertEquals("x=y", YtClient.cookieValue("A=1; SAPISID=x=y; B=2", "SAPISID"))
    }
}
