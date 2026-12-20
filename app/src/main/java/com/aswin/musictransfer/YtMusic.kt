package com.aswin.musictransfer

import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

data class Track(
    val id: String, val title: String, val artists: String, val album: String, val seconds: Int,
    /** No longer in the playlist on YouTube Music, kept here so nothing is ever lost. */
    val removed: Boolean = false,
    /** Cover image URL, blank if there is none. */
    val art: String = "",
)

data class Playlist(
    val id: String, val title: String, val subtitle: String, val own: Boolean, val tracks: List<Track>,
    val removed: Boolean = false,
)

class SignedOut : IOException("Signed out of YouTube Music. Sign in again.")

const val YTM = "https://music.youtube.com"

/** Every value stored under [key], anywhere in the tree. YouTube moves wrappers around often; leaf names are stable. */
fun find(node: Any?, key: String): List<Any> = buildList {
    fun walk(n: Any?) {
        when (n) {
            is JSONObject -> n.keys().forEach { k -> val v = n.get(k); if (k == key) add(v); walk(v) }
            is JSONArray -> for (i in 0 until n.length()) walk(n.get(i))
        }
    }
    walk(node)
}

private fun JSONArray.objects() = (0 until length()).mapNotNull { optJSONObject(it) }

private fun runs(o: Any?): List<JSONObject> = (o as? JSONObject)?.optJSONArray("runs")?.objects().orEmpty()
private fun text(o: Any?) = runs(o).joinToString("") { it.optString("text") }

object YtParse {
    fun loggedIn(root: JSONObject) = find(root, "serviceTrackingParams").flatMap { (it as JSONArray).objects() }
        .flatMap { it.optJSONArray("params")?.objects().orEmpty() }
        .any { it.optString("key") == "logged_in" && it.optString("value") == "1" }

    /** Only the playlist itself: pages also carry a "suggested songs" shelf that must not leak in. */
    private fun rows(root: JSONObject): JSONArray? {
        (find(root, "musicPlaylistShelfRenderer").firstOrNull() as? JSONObject)?.let { return it.optJSONArray("contents") }
        (find(root, "musicPlaylistShelfContinuation").firstOrNull() as? JSONObject)?.let { return it.optJSONArray("contents") }
        return find(root, "continuationItems").firstOrNull() as? JSONArray
    }

    fun tracks(root: JSONObject): List<Track> = rows(root)?.objects().orEmpty()
        .mapNotNull { it.optJSONObject("musicResponsiveListItemRenderer") }
        .mapNotNull { row ->
            val cols = row.optJSONArray("flexColumns")?.objects().orEmpty()
                .map { it.optJSONObject("musicResponsiveListItemFlexColumnRenderer")?.optJSONObject("text") }
            val title = text(cols.getOrNull(0))
            if (title.isBlank()) return@mapNotNull null
            val artists = text(cols.getOrNull(1))
            val album = cols.drop(2).firstOrNull { c ->
                find(c, "browseId").any { it.toString().startsWith("MPRE") }
            }?.let(::text).orEmpty()
            val time = text((find(row.optJSONArray("fixedColumns"), "text").firstOrNull()))
            val id = row.optJSONObject("playlistItemData")?.optString("videoId")?.ifBlank { null }
                ?: find(row, "videoId").firstOrNull()?.toString()
                ?: "$title|$artists" // greyed-out songs have no video id
            Track(id, title, artists, album, seconds(time), art = art(row))
        }

    /** Largest cover offered; Google's resizable ones are asked for at 320px. */
    private fun art(row: JSONObject): String = find(row.optJSONObject("thumbnail"), "thumbnails")
        .flatMap { (it as JSONArray).objects() }.maxByOrNull { it.optInt("width") }?.optString("url").orEmpty()
        .replace(Regex("=w\\d+-h\\d+"), "=w320-h320")

    /** Results of a songs-only search. The second column reads "Artist & Artist • Album • 3:45". */
    fun songs(root: JSONObject): List<Candidate> = find(find(root, "musicShelfRenderer").firstOrNull(), "musicResponsiveListItemRenderer").mapNotNull { n ->
        val row = n as JSONObject
        val cols = row.optJSONArray("flexColumns")?.objects().orEmpty()
            .map { it.optJSONObject("musicResponsiveListItemFlexColumnRenderer")?.optJSONObject("text") }
        val id = row.optJSONObject("playlistItemData")?.optString("videoId").orEmpty()
        val parts = text(cols.getOrNull(1)).split(" • ")
        if (id.isBlank() || parts.isEmpty()) null
        else Candidate(id, text(cols.getOrNull(0)), parts[0].split(", ", " & "), seconds(parts.last()))
    }

    fun seconds(t: String): Int = t.split(":").fold(0) { acc, p -> acc * 60 + (p.trim().toIntOrNull() ?: return 0) }

    /** "500 tracks" in the page header, used to notice a truncated read. */
    fun expectedCount(root: JSONObject): Int? = find(root, "secondSubtitle").firstNotNullOfOrNull {
        Regex("([\\d,]+) (?:tracks?|songs?)").find(text(it))?.groupValues?.get(1)?.replace(",", "")?.toInt()
    }

    fun isOwn(root: JSONObject) = find(root, "musicEditablePlaylistDetailHeaderRenderer").isNotEmpty()

    /** Library grid: your playlists and the ones you saved from others, with no tracks yet. */
    fun library(root: JSONObject): List<Playlist> = find(root, "musicTwoRowItemRenderer").mapNotNull { n ->
        val o = n as JSONObject
        val id = o.optJSONObject("navigationEndpoint")?.optJSONObject("browseEndpoint")?.optString("browseId").orEmpty()
        // VLSE is "Episodes for later" (podcasts), VLLM is liked songs, which is fetched on its own
        if (!id.startsWith("VL") || id == "VLSE" || id == "VLLM") null
        else Playlist(id, text(o.optJSONObject("title")), text(o.optJSONObject("subtitle")), false, emptyList())
    }

    /** Next page as (query string, body token). YouTube uses both styles depending on the page. */
    fun next(root: JSONObject, scope: Any? = rows(root)): Pair<String, String?>? {
        val new = find(scope, "continuationItemRenderer").firstOrNull()
            ?.let { find(it, "continuationCommand").firstOrNull() as? JSONObject }?.optString("token")
        if (!new.isNullOrBlank()) return "" to new
        val shelf = listOf("musicPlaylistShelfRenderer", "musicPlaylistShelfContinuation", "gridRenderer", "gridContinuation")
            .firstNotNullOfOrNull { find(root, it).firstOrNull() as? JSONObject }
        val old = (find(shelf?.optJSONArray("continuations"), "nextContinuationData").firstOrNull() as? JSONObject)
            ?.optString("continuation")
        return if (old.isNullOrBlank()) null else "&ctoken=$old&continuation=$old&type=next" to null
    }

    /** Current list first, then anything we knew about that has since vanished, flagged. */
    fun merge(old: List<Playlist>, new: List<Playlist>): List<Playlist> {
        val before = old.associateBy { it.id }
        val ids = new.map { it.id }.toSet()
        return new.map { p ->
            val have = p.tracks.map { it.id }.toSet()
            p.copy(tracks = p.tracks + before[p.id]?.tracks.orEmpty().filter { it.id !in have }.map { it.copy(removed = true) })
        } + old.filter { it.id !in ids }.map { it.copy(removed = true) }
    }
}

class YtClient(private val cookies: () -> String?, private val saveCookie: (String) -> Unit) {
    private val version = "1." + SimpleDateFormat("yyyyMMdd", Locale.US)
        .apply { timeZone = TimeZone.getTimeZone("UTC") }.format(Date()) + ".01.00"

    private fun browse(query: String = "", fill: JSONObject.() -> Unit) =
        post("browse", query, fill).also { if (!YtParse.loggedIn(it)) throw SignedOut() }

    private fun post(endpoint: String, query: String = "", fill: JSONObject.() -> Unit): JSONObject {
        val cookie = cookies() ?: throw SignedOut()
        val sid = cookieValue(cookie, "SAPISID") ?: cookieValue(cookie, "__Secure-3PAPISID") ?: throw SignedOut()
        val now = System.currentTimeMillis() / 1000
        val body = JSONObject().put("context", JSONObject().put("client", JSONObject()
            .put("clientName", "WEB_REMIX").put("clientVersion", version).put("hl", "en").put("gl", "IN")))
        body.fill()
        val c = URL("$YTM/youtubei/v1/$endpoint?alt=json$query").openConnection() as HttpURLConnection
        try {
            c.connectTimeout = 20_000; c.readTimeout = 30_000
            c.requestMethod = "POST"; c.doOutput = true
            c.setRequestProperty("Content-Type", "application/json")
            c.setRequestProperty("Origin", YTM)
            c.setRequestProperty("X-Origin", YTM)
            // first Google account / main channel only; add a picker if brand channels are needed
            c.setRequestProperty("X-Goog-AuthUser", "0")
            c.setRequestProperty("User-Agent", "Mozilla/5.0 (Windows NT 10.0; Win64; x64; rv:88.0) Gecko/20100101 Firefox/88.0")
            c.setRequestProperty("Cookie", cookie)
            c.setRequestProperty("Authorization", "SAPISIDHASH ${now}_${sha1("$now $sid $YTM")}")
            c.outputStream.use { it.write(body.toString().toByteArray()) }
            if (c.responseCode == 401 || c.responseCode == 403) throw SignedOut()
            if (c.responseCode != 200) throw IOException("YouTube Music returned HTTP ${c.responseCode}")
            // Google rotates session cookies; keep the new ones or the login dies early
            c.headerFields.filterKeys { it.equals("Set-Cookie", true) }.values.flatten().forEach(saveCookie)
            return JSONObject(c.inputStream.bufferedReader().use { it.readText() })
        } finally { c.disconnect() }
    }

    private fun pages(id: String, scope: (JSONObject) -> Any?): List<JSONObject> {
        val out = mutableListOf(browse { put("browseId", id) })
        while (true) {
            val (query, token) = YtParse.next(out.last(), scope(out.last())) ?: return out
            if (out.size >= 200) throw IOException("List is longer than 20,000 songs")
            Thread.sleep(250)
            out += browse(query) { if (token != null) put("continuation", token) }
        }
    }

    fun library() = pages("FEmusic_liked_playlists") { it }.flatMap { YtParse.library(it) }.distinctBy { it.id }

    /** Second value: how many songs YouTube claims the list has, if it says. */
    fun load(p: Playlist): Pair<Playlist, Int?> {
        val pages = pages(p.id) { root -> find(root, "musicPlaylistShelfRenderer").firstOrNull() ?: find(root, "continuationItems").firstOrNull() }
        val tracks = pages.flatMap { YtParse.tracks(it) }
        val claimed = YtParse.expectedCount(pages[0])
        if (tracks.isEmpty() && (claimed ?: 0) > 0) throw IOException("Could not read \"${p.title}\"")
        return p.copy(own = p.own || YtParse.isOwn(pages[0]), tracks = tracks) to claimed
    }

    fun search(q: String): List<Candidate> =
        YtParse.songs(post("search") { put("query", q).put("params", "EgWKAQIIAWoMEA4QChADEAQQCRAF") }) // songs only

    fun like(videoId: String) { post("like/like") { put("target", JSONObject().put("videoId", videoId)) } }

    /** Returns the library id, "VL" included. */
    fun create(title: String): String {
        val r = post("playlist/create") { put("title", title.replace(Regex("[<>]"), "")).put("description", "Copied from Spotify").put("privacyStatus", "PRIVATE") }
        return "VL" + r.optString("playlistId").ifBlank { throw IOException("YouTube Music did not create \"$title\"") }
    }

    fun add(playlistId: String, videoIds: List<String>) {
        val r = post("browse/edit_playlist") {
            put("playlistId", playlistId.removePrefix("VL")).put("actions", JSONArray(videoIds.map {
                JSONObject().put("action", "ACTION_ADD_VIDEO").put("addedVideoId", it).put("dedupeOption", "DEDUPE_OPTION_SKIP")
            }))
        }
        if (r.optString("status") != "STATUS_SUCCEEDED") throw IOException("YouTube Music refused to add songs to a playlist")
    }

    companion object {
        fun cookieValue(cookie: String, name: String) =
            cookie.split(";").map { it.trim() }.firstOrNull { it.startsWith("$name=") }?.substringAfter("=")

        fun sha1(s: String) = MessageDigest.getInstance("SHA-1").digest(s.toByteArray()).joinToString("") { "%02x".format(it) }
    }
}
