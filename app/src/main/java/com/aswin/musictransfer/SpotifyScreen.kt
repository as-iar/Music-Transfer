package com.aswin.musictransfer

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

private fun Context.web(url: String) { runCatching { startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url))) } }

@Composable
fun SpotifyScreen(library: State, modifier: Modifier) {
    val ctx = LocalContext.current
    val s by Spotify.state.collectAsState()
    var id by rememberSaveable { mutableStateOf(Spotify.clientId) }
    val busy = library.progress != null
    val muted = MaterialTheme.colorScheme.onSurfaceVariant
    LazyColumn(modifier.imePadding(), contentPadding = PaddingValues(20.dp), verticalArrangement = Arrangement.spacedBy(16.dp)) {
        s.error?.let { item { Text(it, color = MaterialTheme.colorScheme.error) } }
        if (s.name == null) {
            item { Text("Connect Spotify", fontFamily = Display, fontSize = 32.sp, lineHeight = 36.sp) }
            item { Text("Spotify wants every app registered by someone with Premium. You do this once.", color = muted) }
            item {
                Step("1. Create an app on Spotify's developer site", "Any name and description work. Choose Web API if it asks.")
                OutlinedButton({ ctx.web("https://developer.spotify.com/dashboard") }) { Text("Open developer site") }
            }
            item {
                Step("2. Paste this as the Redirect URI", Spotify.REDIRECT)
                OutlinedButton({
                    ctx.getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText("Redirect URI", Spotify.REDIRECT))
                }) { Text("Copy redirect URI") }
            }
            item {
                Step("3. Copy the app's Client ID here", "Not the client secret. This app never needs it.")
                OutlinedTextField(id, { id = it.trim() }, Modifier.fillMaxWidth(), label = { Text("Client ID") }, singleLine = true)
            }
            item {
                Button({ Spotify.signIn(ctx, id) }, Modifier.fillMaxWidth().height(56.dp), enabled = Regex("[0-9a-zA-Z]{32}").matches(id)) {
                    Text("Connect", fontSize = 16.sp)
                }
            }
        } else {
            item {
                Text(s.name!!, fontFamily = Display, fontSize = 32.sp, lineHeight = 36.sp)
                Text(library.progress ?: if (s.matched > 0) "${s.matched} songs found on Spotify" else "Connected", color = muted)
            }
            item {
                Button({ Library.syncNow(ctx, spotify = true) }, Modifier.fillMaxWidth().height(56.dp), enabled = !busy) {
                    Text(if (busy) "Working" else "Sync both ways", fontSize = 16.sp)
                }
                Text("Liked songs and playlists go from YouTube Music to Spotify and from Spotify to YouTube Music. Songs are only added, never removed. After this it runs daily.",
                    Modifier.padding(top = 8.dp), color = muted, fontSize = 14.sp)
            }
            if (s.missing.isNotEmpty()) item {
                Text("${s.missing.size} not found on Spotify", fontFamily = Display, fontSize = 22.sp)
                Text("No confident match. Tap one to search Spotify yourself.", color = muted)
            }
            items(s.missing, key = { it.id }) { t ->
                Column(Modifier.fillMaxWidth().clickable { ctx.web("https://open.spotify.com/search/" + Uri.encode(Match.queries(t).firstOrNull() ?: t.title)) }) {
                    Text(t.title, fontWeight = FontWeight.Medium)
                    Text(t.artists, color = muted, fontSize = 14.sp)
                }
            }
            if (s.lost.isNotEmpty()) item {
                Text("${s.lost.size} not found on YouTube Music", fontFamily = Display, fontSize = 22.sp)
                Text("No confident match. Tap one to search YouTube Music yourself.", color = muted)
            }
            items(s.lost, key = { it.id }) { t ->
                Column(Modifier.fillMaxWidth().clickable { ctx.web("$YTM/search?q=" + Uri.encode(Match.queries(t).firstOrNull() ?: t.title)) }) {
                    Text(t.title, fontWeight = FontWeight.Medium)
                    Text(t.artists, color = muted, fontSize = 14.sp)
                }
            }
            item { TextButton({ Spotify.disconnect() }, enabled = !busy) { Text("Disconnect") } }
        }
    }
}

@Composable
private fun Step(title: String, detail: String) {
    Text(title, fontSize = 18.sp, fontWeight = FontWeight.SemiBold)
    Text(detail, Modifier.padding(top = 2.dp, bottom = 8.dp), color = MaterialTheme.colorScheme.onSurfaceVariant)
}
