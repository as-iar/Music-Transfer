package com.aswin.musictransfer

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.util.AtomicFile
import android.util.Base64
import android.util.Log
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.security.MessageDigest
import java.security.SecureRandom

data class SpotifyState(
    val name: String? = null,
    val matched: Int = 0,
    /** On YouTube Music but not Spotify. */
    val missing: List<Track> = emptyList(),
    /** On Spotify but not YouTube Music. */
    val lost: List<Track> = emptyList(),
    val error: String? = null,
)

/** Official Spotify API, signed in through the browser (PKCE), so this app never sees the password. */
object Spotify {
    const val REDIRECT = "aswin-music-transfer://callback"
    private const val SCOPES = "user-library-read user-library-modify playlist-read-private playlist-modify-private"
    val state = MutableStateFlow(SpotifyState())

    private lateinit var file: AtomicFile
    private lateinit var app: Context
    private val prefs get() = app.getSharedPreferences("spotify", Context.MODE_PRIVATE)
    private var access: String? = null
    private var accessUntil = 0L

    private val mem = Memory()

    val clientId get() = prefs.getString("client", "").orEmpty()
    val connected get() = prefs.contains("refresh")
    /** Daily copying starts only after the first copy was asked for by hand. */
    val auto get() = connected && prefs.getBoolean("auto", false)

    fun open(c: Context) {
        app = c.applicationContext
        file = AtomicFile(File(c.filesDir, "spotify.json"))
        if (file.baseFile.exists()) runCatching {
            val o = JSONObject(String(file.readFully()))
            o.getJSONObject("matches").let { m -> m.keys().forEach { mem.matches[it] = m.getString(it) } }
            o.getJSONObject("lists").let { m -> m.keys().forEach { mem.lists[it] = m.getString(it) } }
            o.getJSONObject("sent").let { m -> m.keys().forEach { k -> val a = m.getJSONArray(k); mem.seen[k] = (0 until a.length()).map(a::getString).toMutableSet() } }
            o.optJSONObject("back")?.let { m -> m.keys().forEach { mem.back[it] = m.getString(it) } }
            o.optJSONObject("snapshots")?.let { m -> m.keys().forEach { mem.snapshots[it] = m.getString(it) } }
            o.optJSONArray("lost").objs().forEach { t -> mem.lost[t.getString("id")] = Track(t.getString("id"), t.getString("title"), t.getString("artists"), "", 0) }
        }
        refreshState(null)
    }

    private fun refreshState(error: String?) {
        val songs = Library.state.value.playlists.filter { !it.removed }.flatMap { p -> p.tracks.filter { !it.removed } }.distinctBy { it.id }
        state.value = SpotifyState(
            if (connected) prefs.getString("name", "Spotify") else null,
            songs.count { !mem.matches[it.id].isNullOrEmpty() }, songs.filter { mem.matches[it.id] == "" }, mem.lost.values.toList(), error,
        )
    }

    private fun save() {
        val out = file.startWrite()
        try {
            out.write(JSONObject().put("matches", JSONObject(mem.matches as Map<*, *>)).put("lists", JSONObject(mem.lists as Map<*, *>))
                .put("sent", JSONObject(mem.seen.mapValues { JSONArray(it.value) }))
                .put("back", JSONObject(mem.back as Map<*, *>)).put("snapshots", JSONObject(mem.snapshots as Map<*, *>))
                .put("lost", JSONArray(mem.lost.values.map { JSONObject().put("id", it.id).put("title", it.title).put("artists", it.artists) })).toString().toByteArray())
            file.finishWrite(out)
        } catch (e: Exception) { file.failWrite(out); throw e }
    }

    // ---- sign in ----

    private fun random(n: Int) = Base64.encodeToString(ByteArray(n).also { SecureRandom().nextBytes(it) }, Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING)
    private fun enc(s: String) = URLEncoder.encode(s, "UTF-8")

    fun signIn(c: Context, clientId: String) {
        val verifier = random(48); val st = random(16)
        prefs.edit().putString("client", clientId).putString("verifier", verifier).putString("state", st).apply()
        val challenge = Base64.encodeToString(MessageDigest.getInstance("SHA-256").digest(verifier.toByteArray()), Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING)
        c.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("https://accounts.spotify.com/authorize?response_type=code&client_id=${enc(clientId)}" +
            "&scope=${enc(SCOPES)}&redirect_uri=${enc(REDIRECT)}&state=$st&code_challenge_method=S256&code_challenge=$challenge")))
    }

    /** Blocking. Any app can open our link, so it only counts if it carries the state from our own sign-in. */
    fun finishSignIn(uri: Uri) {
        val verifier = prefs.getString("verifier", null) ?: return
        if (uri.getQueryParameter("state") != prefs.getString("state", null)) return
        prefs.edit().remove("verifier").remove("state").commit()
        try {
            val code = uri.getQueryParameter("code") ?: throw IOException("Spotify sign-in was cancelled")
            token("grant_type=authorization_code&code=${enc(code)}&redirect_uri=${enc(REDIRECT)}&client_id=${enc(clientId)}&code_verifier=$verifier")
            val me = request("GET", "/me", null, access!!)
            if (me.code != 200) { forget(); throw IOException(explain(me)) }
            prefs.edit().putString("name", me.json?.optString("display_name")?.takeIf { it.isNotBlank() && it != "null" } ?: "Spotify").commit()
            refreshState(null)
        } catch (e: Exception) { refreshState(e.message) }
    }

    private fun forget() { access = null; prefs.edit().remove("refresh").remove("name").commit() }

    fun disconnect() { forget(); prefs.edit().remove("auto").commit(); refreshState(null) }

    @Synchronized
    private fun token(form: String) {
        val r = http("POST", "https://accounts.spotify.com/api/token", form.toByteArray(), mapOf("Content-Type" to "application/x-www-form-urlencoded"))
        if (r.code != 200) {
            if (r.json?.optString("error") == "invalid_grant") { forget(); throw IOException("Spotify sign-in expired. Connect again.") }
            throw IOException("Spotify sign-in failed: ${r.json?.optString("error_description")?.ifBlank { null } ?: "HTTP ${r.code}"}")
        }
        access = r.json!!.getString("access_token")
        accessUntil = System.currentTimeMillis() + (r.json.getLong("expires_in") - 60) * 1000
        r.json.optString("refresh_token").ifBlank { null }?.let { prefs.edit().putString("refresh", it).commit() }
    }

    private fun refresh() {
        val old = prefs.getString("refresh", null) ?: throw IOException("Connect Spotify first")
        token("grant_type=refresh_token&refresh_token=${enc(old)}&client_id=${enc(clientId)}")
    }

    // ---- http ----

    private class ApiError(val code: Int, message: String) : IOException(message)
    private class Reply(val code: Int, val json: JSONObject?, val retryAfter: Long?)

    private fun http(method: String, url: String, body: ByteArray?, headers: Map<String, String>): Reply {
        val c = URL(url).openConnection() as HttpURLConnection
        try {
            c.requestMethod = method; c.connectTimeout = 20_000; c.readTimeout = 30_000; c.instanceFollowRedirects = false
            headers.forEach(c::setRequestProperty)
            if (body != null) { c.doOutput = true; c.outputStream.use { it.write(body) } }
            val text = (if (c.responseCode < 400) c.inputStream else c.errorStream)?.bufferedReader()?.use { it.readText() }.orEmpty()
            return Reply(c.responseCode, runCatching { JSONObject(text) }.getOrNull(), c.getHeaderField("Retry-After")?.toLongOrNull())
        } finally { c.disconnect() }
    }

    private fun request(method: String, path: String, body: JSONObject?, token: String) = http(method, "https://api.spotify.com/v1$path",
        body?.toString()?.toByteArray() ?: if (method == "PUT") ByteArray(0) else null,
        mapOf("Authorization" to "Bearer $token", "Content-Type" to "application/json"))

    private fun explain(r: Reply): String {
        val msg = r.json?.optJSONObject("error")?.optString("message")?.ifBlank { null }
        return "Spotify said no (${r.code})" + (msg?.let { ": $it" } ?: if (r.code == 403) ". New Premium can take a while to reach the developer site." else "")
    }

    private suspend fun api(method: String, path: String, body: JSONObject? = null): JSONObject {
        var renewed = false; var waits = 0
        while (true) {
            currentCoroutineContext().ensureActive()
            if (access == null || System.currentTimeMillis() > accessUntil) refresh()
            val r = request(method, path, body, access!!)
            when {
                r.code in 200..299 -> return r.json ?: JSONObject()
                r.code == 401 && !renewed -> { renewed = true; access = null }
                r.code == 429 -> {
                    val quota = r.json?.optJSONObject("error")?.optString("reason") == "QUOTA_EXCEEDED"
                    val wait = r.retryAfter ?: 2
                    if (quota || wait > 60 || ++waits > 4) throw IOException("Spotify's request limit was reached. Progress is saved, try again" +
                        (r.retryAfter?.let { " in about ${(it / 60).coerceAtLeast(1)} min." } ?: " later."))
                    delay(wait * 1000)
                }
                else -> throw ApiError(r.code, explain(r))
            }
        }
    }

    private fun JSONArray?.objs() = this?.let { a -> (0 until a.length()).mapNotNull { a.optJSONObject(it) } }.orEmpty()

    // ---- syncing ----

    private fun track(o: JSONObject?): Track? = o?.takeIf { it.optString("type") == "track" && !it.optBoolean("is_local") && it.optString("uri").startsWith("spotify:track:") }
        ?.let { Track(it.getString("uri"), it.getString("name"), it.optJSONArray("artists").objs().joinToString(" & ") { a -> a.optString("name") }, "", it.optInt("duration_ms") / 1000) }

    private suspend fun pages(path: String): List<JSONObject> {
        val out = mutableListOf<JSONObject>()
        var offset = 0
        do {
            val page = api("GET", "$path?limit=50&offset=$offset")
            out += page.optJSONArray("items").objs()
            offset += 50
        } while (offset < page.optInt("total"))
        return out
    }

    private object Remote : SpotifySide {
        override suspend fun lists(): List<SpList> {
            val me = api("GET", "/me").getString("id")
            return pages("/me/playlists").map {
                SpList(it.getString("id"), it.optString("name").ifBlank { "Untitled" }, it.optString("snapshot_id"),
                    it.optJSONObject("owner")?.optString("id") == me)
            }
        }
        override suspend fun liked() = pages("/me/tracks").mapNotNull { track(it.optJSONObject("track") ?: it.optJSONObject("item")) }
        override suspend fun songs(list: String) = try {
            pages("/playlists/$list/items").mapNotNull { track(it.optJSONObject("item") ?: it.optJSONObject("track")) }
        } catch (e: ApiError) {
            if (e.code == 404 || e.code == 403) null else throw e // Spotify's own mixes are closed to apps
        }
        override suspend fun search(q: String) = api("GET", "/search?type=track&limit=10&q=${enc(q)}").optJSONObject("tracks")?.optJSONArray("items").objs().map { c ->
            Candidate(c.getString("uri"), c.getString("name"), c.optJSONArray("artists").objs().map { it.optString("name") }, c.optInt("duration_ms") / 1000)
        }.also { delay(100) }
        override suspend fun like(uris: List<String>) { api("PUT", "/me/library?uris=${enc(uris.joinToString(","))}") }
        override suspend fun create(title: String): String = api("POST", "/me/playlists", JSONObject().put("name", title).put("public", false)
            .put("description", "Copied from YouTube Music")).getString("id")
        override suspend fun add(list: String, uris: List<String>) { api("POST", "/playlists/$list/items", JSONObject().put("uris", JSONArray(uris))) }
    }

    /** Returns true if anything was added to YouTube Music. [yt] is null when that is signed out. */
    suspend fun sync(playlists: List<Playlist>, byHand: Boolean, yt: YtClient?, progress: (String) -> Unit): Boolean {
        if (byHand) prefs.edit().putBoolean("auto", true).commit()
        refreshState(null)
        try {
            val side = yt?.let { c -> object : YouTubeSide {
                override suspend fun search(q: String) = c.search(q).also { delay(250) }
                override suspend fun like(id: String) { c.like(id); delay(400) }
                override suspend fun create(title: String) = c.create(title)
                override suspend fun add(list: String, ids: List<String>) = c.add(list, ids)
            } }
            val engine = Engine(Remote, side, mem, ::save, progress)
            engine.run(playlists, byHand)
            refreshState(engine.notes.joinToString("\n").ifBlank { null })
            return engine.wroteYouTube
        } catch (e: Exception) {
            runCatching { save() }
            refreshState(if (e is kotlin.coroutines.cancellation.CancellationException) null else e.message ?: e.javaClass.simpleName)
            throw e
        }
    }
}
