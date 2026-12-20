package com.aswin.musictransfer

import android.annotation.SuppressLint
import android.os.Build
import android.os.Bundle
import android.text.format.DateUtils
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        if (Library.signedIn()) Library.dropGoogleCookies()
        setContent {
            val dark = isSystemInDarkTheme()
            val colors = when {
                Build.VERSION.SDK_INT >= 31 -> if (dark) dynamicDarkColorScheme(this) else dynamicLightColorScheme(this)
                dark -> darkColorScheme()
                else -> lightColorScheme()
            }
            MaterialTheme(colors) { Root() }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun Root() {
    val ctx = LocalContext.current
    val state by Library.state.collectAsState()
    var signedIn by remember { mutableStateOf(Library.signedIn()) }
    var login by rememberSaveable { mutableStateOf(false) }
    var openId by rememberSaveable { mutableStateOf<String?>(null) }
    val open = state.playlists.firstOrNull { it.id == openId }
    BackHandler(login || open != null) { login = false; openId = null }

    Scaffold(topBar = {
        TopAppBar(
            title = { Text(if (login) "Sign in" else open?.title ?: "Music Transfer", maxLines = 1, overflow = TextOverflow.Ellipsis) },
            navigationIcon = { if (login || open != null) TextButton({ login = false; openId = null }) { Text("Back") } },
        )
    }) { pad ->
        val m = Modifier.padding(pad).fillMaxSize()
        when {
            login -> Login(m) { login = false; signedIn = true; Library.syncNow(ctx) }
            open != null -> Tracks(open, m)
            else -> Home(state, signedIn, m, { login = true }, { Library.signOut(ctx) { signedIn = false } }, { openId = it })
        }
    }
}

@Composable
private fun Home(state: State, signedIn: Boolean, modifier: Modifier, signIn: () -> Unit, signOut: () -> Unit, open: (String) -> Unit) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    val export = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("text/csv")) { uri ->
        if (uri != null) scope.launch {
            val ok = withContext(Dispatchers.IO) {
                runCatching { ctx.contentResolver.openOutputStream(uri, "wt")!!.use { it.write(Library.csv().toByteArray()) } }.isSuccess
            }
            Toast.makeText(ctx, if (ok) "Exported" else "Export failed", Toast.LENGTH_SHORT).show()
        }
    }
    LazyColumn(modifier) {
        item {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text(
                    when {
                        state.progress != null -> state.progress
                        state.syncedAt > 0 -> "YouTube Music, saved " + DateUtils.getRelativeTimeSpanString(state.syncedAt)
                        signedIn -> "Nothing saved yet"
                        else -> "Sign in to YouTube Music to save your liked songs and playlists on this phone. Your login stays in this app."
                    }
                )
                if (state.progress != null) LinearProgressIndicator(Modifier.fillMaxWidth())
                state.error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (!signedIn || state.error?.startsWith("Signed out") == true) Button(signIn) { Text("Sign in") }
                    else Button({ Library.syncNow(ctx) }, enabled = state.progress == null) { Text("Sync now") }
                    if (state.playlists.isNotEmpty()) OutlinedButton({ export.launch("music-library.csv") }) { Text("Export CSV") }
                    if (signedIn) TextButton(signOut, enabled = state.progress == null) { Text("Sign out") }
                }
            }
        }
        items(state.playlists, key = { it.id }) { p ->
            ListItem(
                modifier = Modifier.clickable { open(p.id) },
                headlineContent = { Text(p.title) },
                supportingContent = {
                    val kind = when { p.removed -> "No longer in your library"; p.id == "VLLM" -> null; p.own -> "Yours"; else -> "Saved" }
                    Text(listOfNotNull("${p.tracks.count { !it.removed }} songs", kind).joinToString(", "))
                },
            )
        }
    }
}

@Composable
private fun Tracks(p: Playlist, modifier: Modifier) = LazyColumn(modifier) {
    items(p.tracks) { t ->
        ListItem(
            headlineContent = { Text(t.title) },
            supportingContent = { Text(listOf(t.artists, t.album, if (t.removed) "removed on YouTube Music" else "").filter { it.isNotBlank() }.joinToString(", ")) },
            trailingContent = { if (t.seconds > 0) Text(DateUtils.formatElapsedTime(t.seconds.toLong())) },
        )
    }
}

@SuppressLint("SetJavaScriptEnabled") // Google's sign-in page needs it
@Composable
private fun Login(modifier: Modifier, done: () -> Unit) {
    AndroidView(modifier = modifier.imePadding(), onRelease = { it.destroy() }, factory = { ctx ->
        WebView(ctx).apply {
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            // Google refuses sign-in when the user agent says "wv"
            settings.userAgentString = settings.userAgentString.replace("; wv", "")
            var finished = false
            webViewClient = object : WebViewClient() {
                // This window is for signing in to Google and nothing else
                override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
                    val host = request.url.host.orEmpty()
                    return request.url.scheme != "https" ||
                        listOf("google.com", "google.co.in", "youtube.com").none { host == it || host.endsWith(".$it") }
                }

                override fun onPageFinished(view: WebView, url: String) {
                    if (!finished && url.startsWith(YTM) && Library.signedIn()) {
                        finished = true
                        view.stopLoading()
                        view.clearCache(true)
                        Library.dropGoogleCookies(done)
                    }
                }
            }
            loadUrl("https://accounts.google.com/ServiceLogin?service=youtube&continue=https%3A%2F%2Fmusic.youtube.com%2F")
        }
    })
}
