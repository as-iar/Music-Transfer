package com.aswin.musictransfer

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.LruCache
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import java.io.File
import java.net.HttpURLConnection
import java.net.URL

/** Cover images: memory, then the app's cache folder, then Google's image servers. Never sends the login. */
object Art {
    private val memory = object : LruCache<String, Bitmap>(48 shl 20) {
        override fun sizeOf(key: String, value: Bitmap) = value.byteCount
    }
    private val slots = Semaphore(6)

    fun cached(url: String): Bitmap? = memory.get(url)

    suspend fun load(c: Context, url: String): Bitmap? = cached(url) ?: withContext(Dispatchers.IO) {
        slots.withPermit {
            runCatching {
                val file = File(File(c.cacheDir, "art").apply { mkdirs() }, YtClient.sha1(url))
                val bytes = if (file.exists()) file.readBytes() else download(url).also {
                    val tmp = File.createTempFile("art", null, file.parentFile)
                    tmp.writeBytes(it); tmp.renameTo(file)
                }
                BitmapFactory.decodeByteArray(bytes, 0, bytes.size)?.also { memory.put(url, it) }
                    ?: run { file.delete(); null }
            }.getOrNull()
        }
    }

    private fun download(url: String): ByteArray {
        val u = URL(url)
        require(u.protocol == "https" && listOf(".ytimg.com", ".googleusercontent.com", ".ggpht.com").any { u.host.endsWith(it) })
        val c = u.openConnection() as HttpURLConnection
        try {
            c.instanceFollowRedirects = false
            c.connectTimeout = 15_000; c.readTimeout = 15_000
            check(c.responseCode == 200 && c.contentLength < 4_000_000)
            return c.inputStream.use { it.readBytes() }
        } finally { c.disconnect() }
    }

    /** The cover's strongest colour, for tinting the page behind it. */
    fun accent(b: Bitmap): Color {
        val small = Bitmap.createScaledBitmap(b, 12, 12, true)
        val hsv = FloatArray(3)
        val px = IntArray(144).also { small.getPixels(it, 0, 12, 0, 0, 12, 12) }
        val best = px.maxBy { android.graphics.Color.colorToHSV(it, hsv); hsv[1] * hsv[2] }
        return Color(best)
    }
}

@Composable
fun rememberArt(url: String): Bitmap? {
    val c = LocalContext.current
    return produceState(Art.cached(url), url) { value = if (url.isBlank()) null else Art.load(c, url) }.value
}

@Composable
fun Cover(url: String, modifier: Modifier) {
    val b = rememberArt(url)
    Box(modifier.background(MaterialTheme.colorScheme.surfaceContainerHighest)) {
        if (b != null) Image(remember(b) { b.asImageBitmap() }, null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
    }
}

fun Playlist.covers(n: Int) = tracks.asSequence().map { it.art }.filter { it.isNotBlank() }.distinct().take(n).toList()

/** Four covers in a square, or one when the list is too short for that. */
@Composable
fun Collage(p: Playlist, modifier: Modifier) {
    val urls = remember(p) { p.covers(4) }
    if (urls.size < 4) Cover(urls.firstOrNull().orEmpty(), modifier)
    else Column(modifier) {
        urls.chunked(2).forEach { pair ->
            Row(Modifier.weight(1f)) { pair.forEach { Cover(it, Modifier.weight(1f).fillMaxHeight()) } }
        }
    }
}
