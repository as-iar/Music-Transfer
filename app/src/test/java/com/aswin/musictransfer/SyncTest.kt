package com.aswin.musictransfer

import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

/** Runs the real sync logic against two pretend services. Song "a" is y:a on YouTube and spotify:track:a on Spotify. */
class SyncTest {
    private val names = mapOf("a" to "Alpha", "b" to "Bravo", "c" to "Charlie", "d" to "Delta", "e" to "Echo", "f" to "Foxtrot")
    private fun y(k: String) = Track("y:$k", names[k]!!, "Band", "", 200)
    private fun s(k: String) = Track("spotify:track:$k", names[k]!!, "Band", "", 201)

    private inner class World {
        val yt = linkedMapOf("VLLM" to mutableListOf<String>())
        val ytOwn = mutableMapOf("VLLM" to true)
        val spLiked = mutableListOf<String>()
        val sp = linkedMapOf<String, MutableList<String>>()
        val spMine = mutableSetOf<String>()
        val closed = mutableSetOf<String>()
        val onlySpotify = mutableSetOf<String>()
        val mem = Memory()
        var searches = 0
        var notes = listOf<String>()

        fun hits(q: String, prefix: String) = names.filter { q.contains(it.value.lowercase()) }.map { Candidate(prefix + it.key, it.value, listOf("Band"), 200) }

        fun sync(byHand: Boolean = true, signedIn: Boolean = true) = runBlocking {
            val spSide = object : SpotifySide {
                override suspend fun lists() = sp.map { SpList(it.key, it.key, it.value.toString(), it.key in spMine) }
                override suspend fun liked() = spLiked.map(::s)
                override suspend fun songs(list: String) = if (list in closed) null else sp[list]!!.map(::s)
                override suspend fun search(q: String) = hits(q, "spotify:track:").also { searches++ }
                override suspend fun like(uris: List<String>) { uris.forEach { spLiked.add(0, it.last().toString()) } }
                override suspend fun create(title: String) = "sp-$title".also { sp[it] = mutableListOf(); spMine += it }
                override suspend fun add(list: String, uris: List<String>) { check(list in spMine); sp[list]!! += uris.map { it.last().toString() } }
            }
            val ytSide = object : YouTubeSide {
                override suspend fun search(q: String) = hits(q, "y:").filter { it.uri.last().toString() !in onlySpotify }.also { searches++ }
                override suspend fun like(id: String) { yt["VLLM"]!!.add(0, id.last().toString()) }
                override suspend fun create(title: String) = "VL$title".also { yt[it] = mutableListOf(); ytOwn[it] = true }
                override suspend fun add(list: String, ids: List<String>) { check(ytOwn[list] == true); yt[list]!! += ids.map { it.last().toString() } }
            }
            val lib = yt.map { (id, v) -> Playlist(id, id.removePrefix("VL"), "", ytOwn[id]!!, v.map(::y)) }
            val e = Engine(spSide, if (signedIn) ytSide else null, mem, {}, {})
            e.run(lib, byHand); notes = e.notes
        }
    }

    @Test fun likesMergeBothWaysThenSettle() = World().run {
        yt["VLLM"]!! += listOf("a", "b"); spLiked += listOf("b", "c", "d")
        sync()
        assertEquals(listOf("c", "d", "a", "b"), yt["VLLM"])
        assertEquals(listOf("a", "b", "c", "d"), spLiked)
        val before = searches
        repeat(3) { sync(byHand = it % 2 == 0) }
        assertEquals(4, yt["VLLM"]!!.size); assertEquals(4, spLiked.size)
        assertEquals("settled syncs must not search again", before, searches)
    }

    @Test fun deletedSongsDoNotComeBack() = World().run {
        yt["VLLM"]!! += listOf("a", "b"); spLiked += "c"
        sync()
        yt["VLLM"]!!.remove("c"); spLiked.remove("a")
        sync(); sync(byHand = false)
        assertEquals(listOf("a", "b"), yt["VLLM"]); assertEquals(setOf("b", "c"), spLiked.toSet())
    }

    @Test fun playlistsCrossOverOnceAndKeepSyncing() = World().run {
        yt["VLGym"] = mutableListOf("a"); ytOwn["VLGym"] = true
        sp["mine"] = mutableListOf("b"); spMine += "mine"
        sp["friend"] = mutableListOf("c") // saved from someone else
        sync(); sync(); sync(byHand = false)
        assertEquals(setOf("VLLM", "VLGym", "VLmine", "VLfriend"), yt.keys)
        assertEquals(setOf("mine", "friend", "sp-Gym"), sp.keys)
        sp["friend"]!! += "d"; sp["sp-Gym"]!! += "e"; yt["VLmine"]!! += "f"
        yt["VLfriend"]!! += "a" // must not be pushed into a playlist that isn't ours
        sync(byHand = false); sync(byHand = false)
        assertEquals(listOf("c", "a", "d"), yt["VLfriend"]); assertEquals(listOf("c", "d"), sp["friend"])
        assertEquals(listOf("a", "e"), yt["VLGym"]); assertEquals(listOf("a", "e"), sp["sp-Gym"])
        assertEquals(listOf("b", "f"), yt["VLmine"]); assertEquals(listOf("b", "f"), sp["mine"])
    }

    @Test fun savedYouTubePlaylistIsNeverWrittenTo() = World().run {
        yt["VLTheirs"] = mutableListOf("a"); ytOwn["VLTheirs"] = false
        sync(); sp["sp-Theirs"]!! += "b"; sync()
        assertEquals(listOf("a"), yt["VLTheirs"])
    }

    @Test fun deletedPlaylistsStayDeleted() = World().run {
        sp["mine"] = mutableListOf("b"); spMine += "mine"
        sync(); yt.remove("VLmine"); sync(); sync(byHand = false)
        assertFalse("VLmine" in yt)
    }

    @Test fun songsYouTubeLacksAreListedAndRetriedOnlyByHand() = World().run {
        onlySpotify += "c"; spLiked += "c"
        sync(); assertEquals(setOf("spotify:track:c"), mem.lost.keys)
        onlySpotify.clear()
        sync(byHand = false); assertTrue(yt["VLLM"]!!.isEmpty())
        sync(); assertEquals(listOf("c"), yt["VLLM"]); assertTrue(mem.lost.isEmpty())
    }

    @Test fun signedOutOfYouTubeLosesNothing() = World().run {
        spLiked += "c"; sp["mine"] = mutableListOf("b"); spMine += "mine"
        sync(signedIn = false); sync(byHand = false)
        assertEquals(listOf("c"), yt["VLLM"]); assertEquals(listOf("b"), yt["VLmine"])
    }

    @Test fun closedSpotifyPlaylistIsReportedNotFatal() = World().run {
        sp["mix"] = mutableListOf("a"); closed += "mix"; spLiked += "c"
        sync(); assertEquals(1, notes.size); assertEquals(listOf("c"), yt["VLLM"])
    }
}
