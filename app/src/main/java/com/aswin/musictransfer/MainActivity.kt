package com.aswin.musictransfer

import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapShader
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Shader
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.text.format.DateUtils
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.*
import androidx.compose.animation.core.animateIntAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.*
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.Font
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.math.floor

internal val Display = FontFamily(Font(R.font.archivo_black))

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        spotifyReturn(intent)
        if (Library.signedIn()) {
            Library.dropGoogleCookies()
            // Libraries saved before covers existed need one sync to pick them up
            if (Library.state.value.playlists.none { it.covers(1).isNotEmpty() }) Library.syncNow(this)
        }
        setContent {
            val dark = isSystemInDarkTheme()
            val colors = when {
                Build.VERSION.SDK_INT >= 31 -> if (dark) dynamicDarkColorScheme(this) else dynamicLightColorScheme(this)
                dark -> darkColorScheme()
                else -> lightColorScheme()
            }
            MaterialTheme(colors) { Surface(Modifier.fillMaxSize()) { Root() } }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        spotifyReturn(intent)
    }

    private fun spotifyReturn(i: Intent?) {
        val uri = i?.data?.takeIf { it.scheme == "aswin-music-transfer" } ?: return
        lifecycleScope.launch(Dispatchers.IO) { Spotify.finishSignIn(uri) }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun Root() {
    val ctx = LocalContext.current
    val state by Library.state.collectAsState()
    var signedIn by remember { mutableStateOf(Library.signedIn()) }
    var screen by rememberSaveable { mutableStateOf("home") } // "home", "login", "spotify" or a playlist id
    val homeScroll = rememberLazyListState()
    BackHandler(screen != "home") { screen = "home" }

    AnimatedContent(screen, label = "screen", transitionSpec = {
        val dir = if (targetState == "home") -1 else 1
        (fadeIn(tween(220)) + slideInHorizontally(tween(300)) { dir * it / 6 }) togetherWith
            (fadeOut(tween(160)) + slideOutHorizontally(tween(300)) { -dir * it / 6 })
    }) { s ->
        val p = state.playlists.firstOrNull { it.id == s }
        when {
            s == "login" -> Scaffold(topBar = {
                TopAppBar(title = { Text("Sign in") }, navigationIcon = { Back { screen = "home" } })
            }) { pad -> Login(Modifier.padding(pad).fillMaxSize()) { screen = "home"; signedIn = true; Library.syncNow(ctx) } }
            s == "spotify" -> Scaffold(topBar = {
                TopAppBar(title = { Text("Spotify") }, navigationIcon = { Back { screen = "home" } })
            }) { pad -> SpotifyScreen(state, Modifier.padding(pad).fillMaxSize()) }
            p != null -> Tracks(p) { screen = "home" }
            else -> Home(state, signedIn, homeScroll, { screen = "login" }, { Library.signOut(ctx) { signedIn = false } }, { screen = it })
        }
    }
}

@Composable
private fun Back(go: () -> Unit) = IconButton(go) { Icon(painterResource(R.drawable.ic_back), "Back") }

@Composable
private fun Home(state: State, signedIn: Boolean, scroll: LazyListState, signIn: () -> Unit, signOut: () -> Unit, open: (String) -> Unit) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    val syncing = state.progress != null
    val spotify by Spotify.state.collectAsState()
    val export = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("text/csv")) { uri ->
        if (uri != null) scope.launch {
            val ok = withContext(Dispatchers.IO) {
                runCatching { ctx.contentResolver.openOutputStream(uri, "wt")!!.use { it.write(Library.csv().toByteArray()) } }.isSuccess
            }
            Toast.makeText(ctx, if (ok) "Exported" else "Export failed", Toast.LENGTH_SHORT).show()
        }
    }
    LazyColumn(Modifier.fillMaxSize(), scroll, contentPadding = WindowInsets.navigationBars.asPaddingValues()) {
        item { Hero(state, signedIn) }
        item {
            Column(Modifier.padding(horizontal = 20.dp), verticalArrangement = Arrangement.spacedBy(16.dp)) {
                state.error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
                val needsLogin = !signedIn || state.error?.startsWith("Signed out") == true
                Button(
                    { if (needsLogin) signIn() else Library.syncNow(ctx) },
                    Modifier.fillMaxWidth().height(56.dp), enabled = !syncing,
                ) { Text(if (needsLogin) "Sign in to YouTube Music" else if (syncing) "Syncing" else "Sync now", fontSize = 16.sp) }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Service("YT Music", Color(0xFFFF0033), if (signedIn) "Connected" else "Signed out", signedIn, Modifier.weight(1f))
                    Service("Spotify", Color(0xFF1DB954), if (spotify.name != null) "Connected" else "Tap to connect", spotify.name != null, Modifier.weight(1f)) { open("spotify") }
                    Service("Apple Music", Color(0xFFFA2D48), "Not added yet", false, Modifier.weight(1f))
                }
            }
        }
        if (state.playlists.isNotEmpty()) item {
            Text("Playlists", Modifier.padding(start = 20.dp, top = 32.dp, bottom = 8.dp), fontFamily = Display, fontSize = 22.sp)
        }
        items(state.playlists, key = { it.id }) { p ->
            Row(
                Modifier.animateItem().fillMaxWidth().clickable { open(p.id) }.padding(horizontal = 20.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(16.dp),
            ) {
                Collage(p, Modifier.size(76.dp).clip(RoundedCornerShape(14.dp)))
                Column(Modifier.weight(1f)) {
                    Text(p.title, fontSize = 18.sp, fontWeight = FontWeight.SemiBold, maxLines = 2, overflow = TextOverflow.Ellipsis)
                    Text(describe(p), color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
        }
        item {
            Row(Modifier.padding(horizontal = 8.dp, vertical = 20.dp)) {
                if (state.playlists.isNotEmpty()) TextButton({ export.launch("music-library.csv") }) { Text("Export CSV") }
                if (signedIn) TextButton(signOut, enabled = !syncing) { Text("Sign out") }
            }
        }
    }
}

private fun describe(p: Playlist): String {
    val n = p.tracks.count { !it.removed }
    val kind = when { p.removed -> "no longer in your library"; p.id == "VLLM" -> null; p.own -> "yours"; else -> "saved" }
    return listOfNotNull(if (n == 1) "1 song" else "$n songs", kind).joinToString(", ")
}

@Composable
private fun Service(name: String, color: Color, status: String, on: Boolean, modifier: Modifier, tap: (() -> Unit)? = null) {
    Column(
        modifier.clip(RoundedCornerShape(16.dp)).background(MaterialTheme.colorScheme.surfaceContainerHigh)
            .clickable(enabled = tap != null) { tap?.invoke() }.padding(12.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Box(Modifier.size(12.dp).alpha(if (on) 1f else .45f).background(color, CircleShape))
        Text(name, fontSize = 14.sp, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
        Text(status, fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

/** Your own covers drifting past behind the song count. They speed up while a sync is running. */
@Composable
private fun Hero(state: State, signedIn: Boolean) {
    val bg = MaterialTheme.colorScheme.surface
    val total = remember(state.playlists) {
        state.playlists.filter { !it.removed }.flatMap { p -> p.tracks.filter { !it.removed } }.distinctBy { it.id }.size
    }
    val shown by animateIntAsState(total, tween(900), label = "count")
    Box(Modifier.fillMaxWidth().height(430.dp)) {
        CoverWall(state.playlists, state.progress != null, Modifier.matchParentSize())
        Box(Modifier.matchParentSize().background(Brush.verticalGradient(0f to bg.copy(alpha = .55f), .25f to Color.Transparent, .42f to bg.copy(alpha = .5f), .78f to bg)))
        Column(Modifier.align(Alignment.BottomStart).padding(start = 20.dp, end = 20.dp, bottom = 20.dp)) {
            if (total > 0) {
                Text("$shown", fontFamily = Display, fontSize = 88.sp, lineHeight = 88.sp)
                Text("songs saved on this phone", fontSize = 20.sp, fontWeight = FontWeight.SemiBold)
            } else Text("Your music, wherever you go next", fontFamily = Display, fontSize = 36.sp, lineHeight = 40.sp)
            Text(
                when {
                    state.progress != null -> state.progress
                    state.syncedAt > 0 -> "Synced " + DateUtils.getRelativeTimeSpanString(state.syncedAt, System.currentTimeMillis(), 0)
                    signedIn -> "Ready for the first sync"
                    else -> "Your login stays in this app"
                },
                Modifier.padding(top = 4.dp), color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

@Composable
private fun CoverWall(playlists: List<Playlist>, fast: Boolean, modifier: Modifier) {
    val ctx = LocalContext.current
    val density = LocalDensity.current
    val tile = with(density) { 112.dp.toPx() }
    val gap = with(density) { 10.dp.toPx() }
    val radius = with(density) { 16.dp.toPx() }
    val urls = remember(playlists) { playlists.flatMap { it.covers(30) }.distinct().take(30) }
    val covers = remember { mutableStateListOf<ImageBitmap>() }
    LaunchedEffect(urls) {
        val loaded = urls.mapNotNull { u -> Art.load(ctx, u)?.let { b -> withContext(Dispatchers.Default) { rounded(b, tile.toInt(), radius) } } }
        if (loaded.isNotEmpty() || urls.isEmpty()) { covers.clear(); covers.addAll(loaded) }
    }
    val drift = remember { mutableFloatStateOf(0f) }
    val still = remember { Settings.Global.getFloat(ctx.contentResolver, Settings.Global.ANIMATOR_DURATION_SCALE, 1f) == 0f }
    val target by rememberUpdatedState(with(density) { (if (fast) 150.dp else 14.dp).toPx() })
    if (!still) LaunchedEffect(Unit) {
        var last = withFrameNanos { it }
        var speed = target
        while (true) withFrameNanos { now ->
            val dt = ((now - last) / 1e9f).coerceAtMost(.1f); last = now
            speed += (target - speed) * (dt * 2.5f).coerceAtMost(1f)
            drift.floatValue += speed * dt
        }
    }
    val c = MaterialTheme.colorScheme
    val blanks = listOf(c.primaryContainer, c.tertiaryContainer, c.secondaryContainer, c.primary, c.surfaceContainerHighest)
    Canvas(modifier.clip(androidx.compose.ui.graphics.RectangleShape)) {
        val step = tile + gap
        val n = if (covers.isEmpty()) blanks.size else covers.size
        for (row in 0..3) {
            // neighbouring rows run opposite ways at slightly different speeds
            val off = (drift.floatValue * (1f - row * .12f) * (if (row % 2 == 0) 1 else -1) + row * step * .4f).mod(n * step)
            var k = floor(off / step).toInt()
            while (k * step - off < size.width) {
                val at = Offset(k * step - off, row * step - tile * .25f)
                val i = (k + row * 7).mod(n)
                if (covers.isEmpty()) drawRoundRect(blanks[i], at, Size(tile, tile), CornerRadius(radius))
                else drawImage(covers[i], at)
                k++
            }
        }
    }
}

private fun rounded(b: Bitmap, px: Int, radius: Float): ImageBitmap {
    val scale = px / minOf(b.width, b.height).toFloat()
    val shader = BitmapShader(b, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP)
    shader.setLocalMatrix(Matrix().apply { setScale(scale, scale); postTranslate((px - b.width * scale) / 2, (px - b.height * scale) / 2) })
    val out = Bitmap.createBitmap(px, px, Bitmap.Config.ARGB_8888)
    android.graphics.Canvas(out).drawRoundRect(0f, 0f, px.toFloat(), px.toFloat(), radius, radius,
        Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG).apply { this.shader = shader })
    return out.asImageBitmap()
}

@Composable
private fun Tracks(p: Playlist, back: () -> Unit) {
    val ctx = LocalContext.current
    val lead = rememberArt(p.covers(1).firstOrNull().orEmpty())
    val surface = MaterialTheme.colorScheme.surface
    val tint by animateColorAsState(lead?.let { lerp(surface, Art.accent(it), .45f) } ?: surface, tween(500), label = "tint")
    Box {
        LazyColumn(Modifier.fillMaxSize(), contentPadding = WindowInsets.navigationBars.asPaddingValues()) {
            item {
                Column(
                    Modifier.fillMaxWidth().background(Brush.verticalGradient(listOf(tint, surface)))
                        .statusBarsPadding().padding(start = 20.dp, end = 20.dp, top = 64.dp, bottom = 16.dp),
                ) {
                    Collage(p, Modifier.size(200.dp).clip(RoundedCornerShape(24.dp)))
                    Text(p.title, Modifier.padding(top = 20.dp), fontFamily = Display, fontSize = 36.sp, lineHeight = 40.sp)
                    Text(describe(p), Modifier.padding(top = 4.dp), color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
            items(p.tracks) { t ->
                Row(
                    Modifier.fillMaxWidth()
                        .clickable(enabled = "|" !in t.id, onClickLabel = "Play in YouTube Music") {
                            runCatching { ctx.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("$YTM/watch?v=${t.id}"))) }
                        }
                        .alpha(if (t.removed) .55f else 1f).padding(horizontal = 20.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(14.dp),
                ) {
                    Cover(t.art, Modifier.size(52.dp).clip(RoundedCornerShape(10.dp)))
                    Column(Modifier.weight(1f)) {
                        Text(t.title, fontWeight = FontWeight.Medium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        Text(if (t.removed) "Removed on YouTube Music" else t.artists, fontSize = 14.sp,
                            color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                    if (t.seconds > 0) Text(DateUtils.formatElapsedTime(t.seconds.toLong()), fontSize = 13.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
        }
        Box(Modifier.statusBarsPadding().padding(8.dp).clip(CircleShape).background(surface.copy(alpha = .7f))) { Back(back) }
    }
}
