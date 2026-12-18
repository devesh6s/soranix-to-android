package com.soranix.app

import android.annotation.SuppressLint
import android.graphics.Bitmap
import android.graphics.Color
import android.os.Bundle
import android.view.Gravity
import android.view.WindowManager
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import androidx.appcompat.app.AppCompatActivity

class MainActivity : AppCompatActivity() {

    private lateinit var rootView: FrameLayout
    private lateinit var webView: WebView
    private lateinit var desktopBridge: DesktopBridge
    private lateinit var ytmManager: YtmManager
    private var wakeLock: android.os.PowerManager.WakeLock? = null

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        // Enable Chrome remote debugging (chrome://inspect) for debug builds.
        // This lets you inspect BOTH the main UI WebView and the hidden YouTube Music WebView
        // from Chrome on a connected computer via USB debugging.
        if (BuildConfig.DEBUG) {
            WebView.setWebContentsDebuggingEnabled(true)
        }

        // Keep screen on during playback
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        // Root layout: FrameLayout so we can add the hidden YTM WebView as a sibling
        rootView = FrameLayout(this)
        rootView.setBackgroundColor(Color.BLACK)

        // Main WebView: loads the Soranix web UI from assets
        webView = WebView(this)
        webView.setBackgroundColor(Color.BLACK)
        webView.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            databaseEnabled = true
            allowFileAccess = true
            allowContentAccess = true
            mediaPlaybackRequiresUserGesture = false
            mixedContentMode = WebSettings.MIXED_CONTENT_ALWAYS_ALLOW
            cacheMode = WebSettings.LOAD_DEFAULT
            useWideViewPort = true
            loadWithOverviewMode = true
        }

        // DesktopBridge: JavaScriptInterface exposed as "Android"
        desktopBridge = DesktopBridge(this, webView)
        webView.addJavascriptInterface(desktopBridge, "Android")

        // YtmManager: manages the hidden YouTube Music WebView
        ytmManager = YtmManager(this, webView)
        desktopBridge.setYtmManager(ytmManager)

        // WebViewClient: start the hidden YTM WebView once the main page has loaded
        webView.webViewClient = object : WebViewClient() {
            override fun onPageStarted(view: WebView?, url: String?, favicon: Bitmap?) {
                super.onPageStarted(view, url, favicon)
            }

            override fun onPageFinished(view: WebView?, url: String?) {
                super.onPageFinished(view, url)
                // The window.desktop shim loads from assets/android-shim.js as a
                // <script> before app.js (see index.html). Injecting it here in
                // onPageFinished was always too late: boot() -> chooseService()
                // ran first, saw no window.desktop.ytm, and fell back to Spotify.
                // Initialize the hidden YTM WebView
                ytmManager.initialize()

                // Wire up YTM state changes to the MediaService (for Android Auto)
                ytmManager.onStateChanged = { state ->
                    // Keep-alive: hold a partial wake lock while playing so background audio survives
                    val playing = state.optInt("ps", 0) == 1
                    val pm = getSystemService(POWER_SERVICE) as android.os.PowerManager
                    if (playing) {
                        if (wakeLock == null) wakeLock = pm.newWakeLock(android.os.PowerManager.PARTIAL_WAKE_LOCK, "soranix:play")
                        if (wakeLock?.isHeld != true) wakeLock?.acquire(6 * 60 * 60 * 1000L)
                    } else if (wakeLock?.isHeld == true) {
                        wakeLock?.release()
                    }
                    val intent = android.content.Intent(this@MainActivity, MediaService::class.java)
                    intent.action = "com.soranix.app.YTM_STATE"
                    intent.putExtra("state", state.toString())
                    startService(intent)
                }
            }

            override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
                // Keep all navigation within the WebView
                return false
            }
        }

        // Add the main WebView to the root layout
        rootView.addView(webView, FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT,
            FrameLayout.LayoutParams.MATCH_PARENT
        ))

        setContentView(rootView)

        // Load the web UI
        webView.loadUrl("file:///android_asset/index.html")
    }

    override fun onDestroy() {
        super.onDestroy()
        ytmManager.destroy()
        webView.destroy()
    }

    override fun onBackPressed() {
        if (webView.canGoBack()) {
            webView.goBack()
        } else {
            super.onBackPressed()
        }
    }

}