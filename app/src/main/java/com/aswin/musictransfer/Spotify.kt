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
    val missing: List<Track> = emptyList(),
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

    /** YouTube id to Spotify URI, "" meaning looked for and not found. */
    private val matches = HashMap<String, String>()
    /** YouTube playlist id to Spotify playlist id. */
    private val lists = HashMap<String, String>()
    /** What was already copied per list, so a song you delete on Spotify is not put back. */
    private val sent = HashMap<String, MutableSet<String>>()

    val clientId get() = prefs.getString("client", "").orEmpty()
    val connected get() = prefs.contains("refresh")
    /** Daily copying starts only after the first copy was asked for by hand. */
    val auto get() = connected && prefs.getBoolean("auto", false)

    fun open(c: Context) {
        app = c.applicationContext
        file = AtomicFile(File(c.filesDir, "spotify.json"))
        if (file.baseFile.exists()) runCatching {
            val o = JSONObject(String(file.readFully()))
            o.getJSONObject("matches").let { m -> m.keys().forEach { matches[it] = m.getString(it) } }
            o.getJSONObject("lists").let { m -> m.keys().forEach { lists[it] = m.getString(it) } }
            o.getJSONObject("sent").let { m -> m.keys().forEach { k -> val a = m.getJSONArray(k); sent[k] = (0 until a.length()).map(a::getString).toMutableSet() } }
        }
        refreshState(null)
    }

    private fun refreshState(error: String?) {
        val songs = Library.state.value.playlists.filter { !it.removed }.flatMap { p -> p.tracks.filter { !it.removed } }.distinctBy { it.id }
        state.value = SpotifyState(
            if (connected) prefs.getString("name", "Spotify") else null,
            songs.count { !matches[it.id].isNullOrEmpty() }, songs.filter { matches[it.id] == "" }, error,
        )
    }

    private fun save() {
        val out = file.startWrite()
        try {
            out.write(JSONObject().put("matches", JSONObject(matches as Map<*, *>)).put("lists", JSONObject(lists as Map<*, *>))
                .put("sent", JSONObject(sent.mapValues { JSONArray(it.value) })).toString().toByteArray())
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
                else -> throw IOException(explain(r))
            }
        }
    }

    private fun JSONArray?.objs() = this?.let { a -> (0 until a.length()).mapNotNull { a.optJSONObject(it) } }.orEmpty()

    // ---- copying ----

    private suspend fun search(t: Track): String {
        for (q in Match.queries(t)) {
            val found = api("GET", "/search?type=track&limit=10&q=${enc(q)}").optJSONObject("tracks")?.optJSONArray("items").objs().map { c ->
                Candidate(c.getString("uri"), c.getString("name"), c.optJSONArray("artists").objs().map { it.optString("name") }, c.optInt("duration_ms") / 1000)
            }
            delay(100)
            Match.best(t, found)?.let { return it.uri }
        }
        return ""
    }

    /** Adds only; nothing on Spotify is ever removed. [byHand] also retries songs that were not found before. */
    suspend fun copy(playlists: List<Playlist>, byHand: Boolean, progress: (String) -> Unit) {
        if (byHand) prefs.edit().putBoolean("auto", true).commit()
        refreshState(null)
        try {
            val live = playlists.filter { !it.removed }
            val songs = live.flatMap { p -> p.tracks.filter { !it.removed } }.distinctBy { it.id }
            val todo = songs.filter { matches[it.id].let { m -> m == null || (byHand && m == "") } }
            todo.forEachIndexed { i, t ->
                progress("Finding ${i + 1} of ${todo.size} on Spotify")
                matches[t.id] = search(t)
                if (i % 20 == 19) save()
            }
            save()
            Log.i("MusicTransfer", "spotify: ${songs.count { !matches[it.id].isNullOrEmpty() }} of ${songs.size} matched")

            val mine = HashSet<String>()
            var offset = 0
            do {
                val page = api("GET", "/me/playlists?limit=50&offset=$offset")
                mine += page.optJSONArray("items").objs().map { it.getString("id") }
                offset += 50
            } while (offset < page.optInt("total"))

            for ((n, p) in live.withIndex()) {
                progress("Copying ${p.title}")
                val done = sent.getOrPut(p.id) { mutableSetOf() }
                val uris = p.tracks.filter { !it.removed }.mapNotNull { matches[it.id]?.ifEmpty { null } }.distinct()
                if (p.id == "VLLM") {
                    // Oldest first, so the newest like ends up on top as it does on YouTube Music
                    for (part in uris.filter { it !in done }.reversed().chunked(40)) {
                        api("PUT", "/me/library?uris=${enc(part.joinToString(","))}")
                        done += part; save()
                    }
                } else {
                    var target = lists[p.id]
                    if (target != null && target !in mine) {
                        if (!byHand) continue // deleted on Spotify: leave it deleted unless asked
                        target = null; done.clear()
                    }
                    if (uris.none { it !in done }) continue
                    if (target == null) {
                        target = api("POST", "/me/playlists", JSONObject().put("name", p.title).put("public", false)
                            .put("description", "Copied from YouTube Music")).getString("id")
                        lists[p.id] = target; save()
                    } else {
                        // A copy cut off halfway may have added songs we did not record
                        var at = 0
                        do {
                            val page = api("GET", "/playlists/$target/items?limit=50&offset=$at")
                            page.optJSONArray("items").objs().forEach { row -> (row.optJSONObject("item") ?: row.optJSONObject("track"))?.optString("uri")?.let { done += it } }
                            at += 50
                        } while (at < page.optInt("total"))
                    }
                    for (part in uris.filter { it !in done }.chunked(100)) {
                        api("POST", "/playlists/$target/items", JSONObject().put("uris", JSONArray(part)))
                        done += part; save()
                    }
                }
                Log.i("MusicTransfer", "spotify: list ${n + 1} has ${uris.size} copied")
            }
            save()
            refreshState(null)
        } catch (e: Exception) {
            runCatching { save() }
            refreshState(if (e is kotlin.coroutines.cancellation.CancellationException) null else e.message ?: e.javaClass.simpleName)
            throw e
        }
    }
}
