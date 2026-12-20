package com.aswin.musictransfer

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

class SpList(val id: String, val title: String, val snapshot: String, val writable: Boolean)

interface SpotifySide {
    suspend fun lists(): List<SpList>
    suspend fun liked(): List<Track>
    /** Null when Spotify won't let apps read this list. */
    suspend fun songs(list: String): List<Track>?
    suspend fun search(q: String): List<Candidate>
    suspend fun like(uris: List<String>)
    suspend fun create(title: String): String
    suspend fun add(list: String, uris: List<String>)
}

interface YouTubeSide {
    suspend fun search(q: String): List<Candidate>
    suspend fun like(id: String)
    suspend fun create(title: String): String
    suspend fun add(list: String, ids: List<String>)
}

class Memory {
    /** YouTube id to Spotify URI, "" meaning looked for and not found. */
    val matches = HashMap<String, String>()
    /** YouTube playlist id to Spotify playlist id. */
    val lists = HashMap<String, String>()
    /** Per YouTube list, the Spotify songs already synced in either direction. */
    val seen = HashMap<String, MutableSet<String>>()
    /** Spotify URI to YouTube id, "" meaning looked for and not found. */
    val back = HashMap<String, String>()
    /** Spotify songs YouTube Music doesn't have, kept so they can be shown. */
    val lost = LinkedHashMap<String, Track>()
    val snapshots = HashMap<String, String>()
}

/**
 * Two-way sync that only ever adds. [Memory.seen] holds every song a pair of lists has had in common,
 * so deleting a song on one side does not make the other side put it back.
 * [yt] is null when YouTube Music is signed out; then only Spotify is written to.
 */
class Engine(private val sp: SpotifySide, private val yt: YouTubeSide?, mem: Memory, private val save: () -> Unit, private val progress: (String) -> Unit) {
    private val matches = mem.matches
    private val lists = mem.lists
    private val seen = mem.seen
    private val back = mem.back
    private val lost = mem.lost
    private val snapshots = mem.snapshots
    val notes = mutableListOf<String>()
    var wroteYouTube = false
        private set

    private suspend fun lookup(t: Track, search: suspend (String) -> List<Candidate>): String {
        for (q in Match.queries(t)) {
            currentCoroutineContext().ensureActive()
            Match.best(t, search(q))?.let { return it.uri }
        }
        return ""
    }

    suspend fun run(playlists: List<Playlist>, byHand: Boolean) {
        progress("Reading Spotify")
        val theirs = sp.lists().associateBy { it.id }

        // Songs on the Spotify side of each list, only for lists that changed since last time
        val songsOf = HashMap<String, List<Track>>()
        songsOf["VLLM"] = sp.liked()
        for (l in theirs.values) if (byHand || snapshots[l.id] != l.snapshot) {
            progress("Reading ${l.title}")
            val found = sp.songs(l.id)
            if (found != null) songsOf[l.id] = found else notes += "${l.title}: Spotify doesn't let apps read this playlist"
        }

        val live = playlists.filter { !it.removed }
        fun theirSongs(p: Playlist) = if (p.id == "VLLM") songsOf["VLLM"] else lists[p.id]?.let { songsOf[it] }

        // Same song already on both sides: pair them up without searching
        for (p in live) {
            val there = theirSongs(p) ?: continue
            val uris = there.map { it.id }.toSet()
            val open = p.tracks.filter { !it.removed && matches[it.id] !in uris }
                .map { Candidate(it.id, it.title, it.artists.split(", ", " & "), it.seconds) }.toMutableList()
            val paired = p.tracks.mapNotNull { matches[it.id] }.toSet()
            for (s in there) if (s.id !in paired) Match.best(s, open)?.let { matches[it.uri] = s.id; open.remove(it) }
        }

        val songs = live.flatMap { p -> p.tracks.filter { !it.removed } }.distinctBy { it.id }
        val todo = songs.filter { matches[it.id].let { m -> m == null || (byHand && m == "") } }
        todo.forEachIndexed { i, t ->
            progress("Finding ${i + 1} of ${todo.size} on Spotify")
            matches[t.id] = lookup(t, sp::search)
            if (i % 20 == 19) save()
        }
        save()

        /** Adds what is new in [there] to the YouTube list [id]. [here] is what that list has now. */
        suspend fun toYouTube(title: String, liked: Boolean, id: suspend () -> String, there: List<Track>, here: List<Track>, done: MutableSet<String>) {
            val client = yt ?: return
            val have = here.filter { !it.removed }.map { it.id }.toMutableSet()
            done += have.mapNotNull { matches[it] }.filter { m -> there.any { it.id == m } }
            val fresh = there.distinctBy { it.id }.filter { it.id !in done && (byHand || back[it.id] != "") }
            val batch = mutableListOf<Pair<String, String>>()
            suspend fun flush() {
                if (batch.isEmpty()) return
                val list = id()
                if (liked) batch.forEach { client.like(it.second) }
                else client.add(list, batch.map { it.second })
                wroteYouTube = true
                batch.forEach { (uri, video) -> done += uri; matches[video] = uri }
                batch.clear(); save()
            }
            // one search per song, so a huge library takes several runs; progress is saved as it goes
            val order = if (liked) fresh.reversed() else fresh // newest like ends up on top
            order.forEachIndexed { i, t ->
                progress("$title: ${i + 1} of ${order.size} to YouTube Music")
                val video = back[t.id]?.ifEmpty { null } ?: lookup(t, client::search).also { back[t.id] = it }
                when {
                    video == "" -> lost[t.id] = t
                    video in have -> { done += t.id; matches[video] = t.id }
                    else -> { lost.remove(t.id); have += video; batch += t.id to video }
                }
                if (batch.size >= (if (liked) 10 else 50)) flush()
            }
            flush(); save()
        }

        for (p in live) {
            progress("Syncing ${p.title}")
            val done = seen.getOrPut(p.id) { mutableSetOf() }
            var target = lists[p.id]
            if (target != null && target !in theirs) {
                if (!byHand) continue // deleted on Spotify: leave it deleted unless asked
                target = null; lists.remove(p.id); done.clear()
            }
            val there = theirSongs(p).orEmpty()
            if (there.isNotEmpty()) {
                if (p.own) toYouTube(p.title, p.id == "VLLM", { p.id }, there, p.tracks, done)
                // Signed out of YouTube Music: leave these unmarked so they still go over later
                if (yt != null || !p.own) done += there.map { it.id }.filter { back[it] != "" }
            }
            val uris = p.tracks.filter { !it.removed }.mapNotNull { matches[it.id]?.ifEmpty { null } }.distinct()
                .filter { u -> u !in done && there.none { it.id == u } }
            if (p.id == "VLLM") {
                for (part in uris.reversed().chunked(40)) {
                    sp.like(part)
                    done += part; save()
                }
            } else if (target == null || theirs[target]!!.writable) {
                if (uris.isNotEmpty()) {
                    val to = target ?: sp.create(p.title).also { lists[p.id] = it; save() }
                    for (part in uris.chunked(100)) {
                        sp.add(to, part)
                        done += part; save()
                    }
                }
            }
        }

        // Spotify playlists with no partner yet, yours and the ones saved from others
        val created = mutableSetOf<String>()
        if (yt != null) for (l in theirs.values) {
            val there = songsOf[l.id] ?: continue
            if (l.id in lists.values || there.isEmpty()) continue
            var made: String? = null
            val done = mutableSetOf<String>()
            toYouTube(l.title, false, { made ?: yt.create(l.title).also { made = it; lists[it] = l.id; seen[it] = done; save() } }, there, emptyList(), done)
            created += l.id
        }
        // A playlist deleted on YouTube Music stays deleted there
        // Remember versions only for lists fully handled, so the rest are read again next time
        val handled = live.mapNotNull { lists[it.id] }.toSet() + created
        if (yt != null) theirs.values.forEach { if (it.id in songsOf && it.id in handled) snapshots[it.id] = it.snapshot }
        save()
    }
}
