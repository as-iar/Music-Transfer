package com.aswin.musictransfer

import android.annotation.SuppressLint
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.compose.foundation.layout.imePadding
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.viewinterop.AndroidView

@SuppressLint("SetJavaScriptEnabled") // Google's sign-in page needs it
@Composable
fun Login(modifier: Modifier, done: () -> Unit) {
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
