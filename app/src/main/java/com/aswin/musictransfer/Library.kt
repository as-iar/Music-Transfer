package com.aswin.musictransfer

import android.app.Application
import android.content.Context
import android.util.AtomicFile
import android.util.Log
import android.webkit.CookieManager
import android.webkit.WebStorage
import androidx.work.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.concurrent.TimeUnit
import kotlin.coroutines.cancellation.CancellationException

data class State(
    val playlists: List<Playlist> = emptyList(),
    val syncedAt: Long = 0,
    val progress: String? = null,
    val error: String? = null,
)

class App : Application() {
    override fun onCreate() {
        super.onCreate()
        Library.open(this)
        Spotify.open(this)
        val net = Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build()
        WorkManager.getInstance(this).enqueueUniquePeriodicWork("daily", ExistingPeriodicWorkPolicy.KEEP,
            PeriodicWorkRequestBuilder<SyncWorker>(1, TimeUnit.DAYS).setConstraints(net).setInitialDelay(1, TimeUnit.DAYS).build())
    }
}

/** The master copy: one JSON file in the app's private storage. */
object Library {
    val state = MutableStateFlow(State())
    private lateinit var file: AtomicFile

    fun open(c: Context) {
        file = AtomicFile(File(c.filesDir, "library.json"))
        if (file.baseFile.exists()) state.value = try {
            decode(String(file.readFully()))
        } catch (e: Exception) {
            file.baseFile.copyTo(File(c.filesDir, "library.broken.json"), overwrite = true)
            State(error = "Saved library could not be read. A copy was kept.")
        }
    }

    fun signedIn() = CookieManager.getInstance().getCookie(YTM)?.let { YtClient.cookieValue(it, "SAPISID") } != null

    /**
     * Signing in also leaves cookies for the whole Google account (Gmail, Drive...).
     * Keep only YouTube's, so the rest isn't sitting in this app. Main thread only.
     */
    fun dropGoogleCookies(done: () -> Unit = {}) {
        val jar = CookieManager.getInstance()
        if (jar.getCookie("https://accounts.google.com") == null && jar.getCookie("https://www.google.com") == null) return done()
        val keep = jar.getCookie(YTM)?.split(";")?.map { it.trim() }.orEmpty()
        jar.removeAllCookies {
            keep.filter { "=" in it && !it.startsWith("__Host-") }.forEach {
                jar.setCookie(YTM, "$it; Domain=.youtube.com; Path=/; Secure; HttpOnly; Max-Age=31536000")
            }
            jar.flush()
            WebStorage.getInstance().deleteAllData()
            done()
        }
    }

    fun signOut(c: Context, done: () -> Unit) {
        WorkManager.getInstance(c).cancelUniqueWork("now")
        WebStorage.getInstance().deleteAllData()
        CookieManager.getInstance().run { removeAllCookies { flush(); done() } }
    }

    /** [spotify] also syncs with Spotify, even if the daily sync isn't switched on yet. */
    fun syncNow(c: Context, spotify: Boolean = false) {
        WorkManager.getInstance(c).enqueueUniqueWork("now", ExistingWorkPolicy.KEEP, OneTimeWorkRequestBuilder<SyncWorker>()
            .setInputData(workDataOf("spotify" to spotify)).build())
    }

    @Synchronized
    fun save(playlists: List<Playlist>, error: String?) {
        val s = State(playlists, System.currentTimeMillis(), null, error)
        val out = file.startWrite()
        try { out.write(encode(s).toByteArray()); file.finishWrite(out) } catch (e: Exception) { file.failWrite(out); throw e }
        state.value = s
    }

    private fun encode(s: State) = JSONObject().put("syncedAt", s.syncedAt).put("playlists", JSONArray(s.playlists.map { p ->
        JSONObject().put("id", p.id).put("title", p.title).put("subtitle", p.subtitle).put("own", p.own).put("removed", p.removed)
            .put("tracks", JSONArray(p.tracks.map { t ->
                JSONObject().put("id", t.id).put("title", t.title).put("artists", t.artists).put("album", t.album)
                    .put("seconds", t.seconds).put("removed", t.removed).put("art", t.art)
            }))
    })).toString()

    private fun decode(s: String): State {
        fun JSONArray.objs() = (0 until length()).map { getJSONObject(it) }
        val o = JSONObject(s)
        return State(o.getJSONArray("playlists").objs().map { p ->
            Playlist(p.getString("id"), p.getString("title"), p.getString("subtitle"), p.getBoolean("own"),
                p.getJSONArray("tracks").objs().map { t ->
                    Track(t.getString("id"), t.getString("title"), t.getString("artists"), t.getString("album"), t.getInt("seconds"), t.getBoolean("removed"), t.optString("art"))
                }, p.getBoolean("removed"))
        }, o.getLong("syncedAt"))
    }

    fun csv(): String {
        fun q(s: Any) = "\"" + s.toString().replace("\"", "\"\"") + "\""
        return "Playlist,Title,Artist,Album,Seconds,YouTube ID,Still in playlist\r\n" + state.value.playlists.flatMap { p ->
            p.tracks.map { t -> listOf(p.title, t.title, t.artists, t.album, t.seconds, t.id, if (t.removed || p.removed) "no" else "yes").joinToString(",", transform = ::q) }
        }.joinToString("\r\n")
    }
}

class SyncWorker(c: Context, p: WorkerParameters) : CoroutineWorker(c, p) {
    override suspend fun doWork(): Result = withContext(Dispatchers.IO) {
        // A run Android cut short continues as a normal one, so it doesn't repeat every failed search
        val byHand = inputData.getBoolean("spotify", false) && runAttemptCount == 0
        val read = if (!Library.signedIn()) Result.success() else readYouTube()
        if (read == Result.success() && (if (byHand) Spotify.connected else Spotify.auto)) syncSpotify(byHand) else read
    }

    private fun youTube() = CookieManager.getInstance().let { jar -> YtClient({ jar.getCookie(YTM) }, { jar.setCookie(YTM, it) }) }

    private suspend fun syncSpotify(byHand: Boolean): Result {
        fun show(s: String?) { Library.state.value = Library.state.value.copy(progress = s) }
        return try {
            show("Connecting to Spotify")
            val added = Spotify.sync(Library.state.value.playlists, byHand, if (Library.signedIn()) youTube() else null, ::show)
            if (added) readYouTube() else Result.success()
        } catch (e: CancellationException) { throw e } catch (e: Exception) {
            Log.w("MusicTransfer", "spotify sync failed", e)
            Result.failure()
        } finally { show(null) }
    }

    private suspend fun readYouTube(): Result = withContext(Dispatchers.IO) {
        fun show(s: String?) { Library.state.value = Library.state.value.copy(progress = s, error = null) }
        val jar = CookieManager.getInstance()
        try {
            show("Reading your library")
            val yt = youTube()
            val lists = listOf(Playlist("VLLM", "Liked songs", "", true, emptyList())) + yt.library()
            val old = Library.state.value.playlists
            val problems = mutableListOf<String>()
            val fresh = lists.mapIndexedNotNull { i, p ->
                ensureActive()
                show("${i + 1} of ${lists.size}: ${p.title}")
                try {
                    val (full, claimed) = yt.load(p)
                    Log.i("MusicTransfer", "list ${i + 1}: read ${full.tracks.size}, header says $claimed, own=${full.own}")
                    if (claimed != null && full.tracks.size < claimed) problems += "${p.title}: read ${full.tracks.size} of $claimed songs"
                    full
                } catch (e: SignedOut) { throw e } catch (e: CancellationException) { throw e } catch (e: Exception) {
                    Log.w("MusicTransfer", "list ${i + 1} failed", e)
                    problems += "${p.title}: ${e.message}"
                    old.firstOrNull { it.id == p.id } // keep the last good copy
                }
            }
            jar.flush()
            Library.save(YtParse.merge(old, fresh), problems.joinToString("\n").ifBlank { null })
            Result.success()
        } catch (e: CancellationException) {
            show(null); throw e
        } catch (e: Exception) {
            Log.w("MusicTransfer", "sync failed", e)
            Library.state.value = Library.state.value.copy(progress = null, error = e.message ?: e.javaClass.simpleName)
            Result.failure()
        }
    }
}
