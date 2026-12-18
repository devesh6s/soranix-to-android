package com.soranix.app

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.Gravity
import android.view.ViewGroup
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import kotlinx.coroutines.*
import org.json.JSONArray
import org.json.JSONObject

/**
 * Manages the hidden YouTube Music WebView.
 *
 * The desktop Soranix uses a hidden BrowserWindow loading music.youtube.com
 * with ytm-bridge.js injected. This does the same with a second WebView that
 * is attached to the window (so audio can play) but sized 1x1 and positioned
 * off-screen so the user never sees it.
 *
 * The main page calls window.desktop.ytm(fn, args) which routes here via
 * DesktopBridge.ytmAsync(). We evaluate window.__sx.<fn>(...args) in this
 * WebView and send the JSON result back to the main WebView.
 */
class YtmManager(
    private val context: Context,
    private val mainWebView: WebView
) {
    companion object {
        private const val TAG = "YtmManager"
        private const val YTM_URL = "https://music.youtube.com"
        private const val STATE_POLL_INTERVAL_MS = 2000L
    }

    private var ytmWebView: WebView? = null
    private var bridgeInjected = false
    private var pageReady = false
    private val handler = Handler(Looper.getMainLooper())
    private var scope: CoroutineScope? = null
    private var pollingJob: Job? = null
    private var lastStateJson: String = ""

    // Callback for when the YTM page is ready
    var onReady: (() -> Unit)? = null

    // Callback for state changes (for Android Auto MediaSession)
    var onStateChanged: ((JSONObject) -> Unit)? = null

    /**
     * Initialize the hidden YTM WebView. Called after the main page loads.
     * Adds the WebView to the activity's content view (1x1, off-screen)
     * so it's attached to a window and can play audio.
     */
    @SuppressLint("SetJavaScriptEnabled")
    fun initialize() {
        if (ytmWebView != null) return

        scope = CoroutineScope(Dispatchers.Main + SupervisorJob())

        // Create the hidden WebView
        val web = WebView(context)
        // The hidden WebView has no DesktopBridge, so expose a small JS->native sink as
        // "Android" so the injected page can call Android.ytmResult(cbId, json) when an
        // async window.__sx.<fn>() Promise settles; it forwards to the main WebView.
        web.addJavascriptInterface(YtmJsBridge(), "Android")
        web.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            databaseEnabled = true
            allowFileAccess = false
            mediaPlaybackRequiresUserGesture = false
            mixedContentMode = WebSettings.MIXED_CONTENT_ALWAYS_ALLOW
            cacheMode = WebSettings.LOAD_DEFAULT
            // Allow Widevine DRM for premium content
            userAgentString = userAgentString.replace("Mobile", "") + " SoranixAndroid/1.0"
        }

        web.webViewClient = object : WebViewClient() {
            override fun onPageStarted(view: WebView?, url: String?, favicon: Bitmap?) {
                super.onPageStarted(view, url, favicon)
                pageReady = false
                bridgeInjected = false
            }

            override fun onPageFinished(view: WebView?, url: String?) {
                super.onPageFinished(view, url)
                Log.d(TAG, "YTM page finished: $url")
                pageReady = true
                // Inject the ytm-bridge.js after the page loads
                handler.postDelayed({
                    injectBridge(view ?: return@postDelayed)
                }, 2000) // Wait 2s for YouTube Music's JS to initialize
            }

            override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
                // Keep all navigation within the WebView
                return false
            }
        }

        // Size it 1x1 and position off-screen so it's attached but invisible
        val layoutParams = FrameLayout.LayoutParams(1, 1)
        layoutParams.gravity = Gravity.TOP or Gravity.START
        layoutParams.leftMargin = -1000
        layoutParams.topMargin = -1000

        // Add to the activity's content view (as a sibling of the main WebView)
        val root = mainWebView.parent as? ViewGroup
        root?.addView(web, layoutParams)

        ytmWebView = web

        // Load YouTube Music
        web.loadUrl(YTM_URL)

        // Start polling the playback state for Android Auto
        startStatePolling()
    }

    /**
     * Inject ytm-bridge.js into the YTM WebView.
     * Reads the file from assets and evaluates it.
     */
    private fun injectBridge(web: WebView) {
        if (bridgeInjected) return
        try {
            val bridgeJs = context.assets.open("ytm-bridge.js").bufferedReader().readText()
            web.evaluateJavascript(bridgeJs) { result ->
                Log.d(TAG, "Bridge injected: $result")
                bridgeInjected = true
                // Verify the bridge is working
                web.evaluateJavascript("window.__sx ? window.__sx.hello() : 'no bridge'") { hello ->
                    Log.d(TAG, "Bridge hello: $hello")
                    handler.post {
                        onReady?.invoke()
                    }
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "Failed to inject bridge", e)
        }
    }

    /**
     * Execute a window.__sx.<fn>(...args) call in the YTM WebView.
     * Sends the result back to the main WebView via window.__androidCallback.
     *
     * @param fn The function name (e.g., "play", "pause", "search", "state")
     * @param argsJson JSON array of arguments (e.g., '["query"]' or '[]')
     * @param callbackId The callback ID to send the result back to
     */
    fun execute(fn: String, argsJson: String, callbackId: String) {
        val web = ytmWebView
        if (web == null) {
            sendCallback(callbackId, """{"ok":false,"error":"YTM WebView not initialized"}""")
            return
        }
        if (!pageReady || !bridgeInjected) {
            sendCallback(callbackId, """{"ok":false,"error":"YouTube Music is still loading"}""")
            return
        }

        // Build the JS expression:
        // (async () => { try { const r = await window.__sx.fn(...args); return JSON.stringify({ok:true,data:r}); } catch(e) { return JSON.stringify({ok:false,error:e.message}); } })()
        val argsArray = try {
            JSONArray(argsJson)
        } catch (e: Exception) {
            JSONArray()
        }

        // Build the args spread: e.g., "query", 123, {a:1}
        val argsSpread = (0 until argsArray.length()).joinToString(", ") { i ->
            val v = argsArray.get(i)
            when {
                v is String -> "'${v.replace("'", "\\'")}'"
                v is Number -> v.toString()
                v is Boolean -> v.toString()
                else -> "JSON.parse(${escapeForJs(v.toString())})"
            }
        }

        // The bridge functions are async (return Promises). WebView.evaluateJavascript()
        // does NOT await Promises — it serializes the returned Promise object
        // immediately. So the result is delivered back through the native callback
        // Android.ytmResult() when the Promise settles, not via evaluateJavascript's
        // own (synchronous) callback.
        val js = """
            (function(){
                try {
                    if (!window.__sx) { Android.ytmResult('$callbackId', JSON.stringify({ok:false,error:'Bridge not ready'})); return; }
                    var fn = window.__sx['$fn'];
                    if (typeof fn !== 'function') { Android.ytmResult('$callbackId', JSON.stringify({ok:false,error:'Unknown function: $fn'})); return; }
                    var p = fn.call(window.__sx${if (argsSpread.isNotEmpty()) ", $argsSpread" else ""});
                    if (p && typeof p.then === 'function') {
                        p.then(function(v){ Android.ytmResult('$callbackId', JSON.stringify({ok:true,data:(v===undefined?null:v)})); },
                                function(e){ Android.ytmResult('$callbackId', JSON.stringify({ok:false,error:(e&&e.message)||String(e)})); });
                    } else {
                        Android.ytmResult('$callbackId', JSON.stringify({ok:true,data:(p===undefined?null:p)}));
                    }
                } catch(e) {
                    Android.ytmResult('$callbackId', JSON.stringify({ok:false,error:(e&&e.message)||String(e)}));
                }
            })()
        """.trimIndent()

        // WebView methods must run on the thread that created the WebView (main).
        handler.post { web.evaluateJavascript(js, null) }
    }

    /**
     * Send a result back to the main WebView.
     */
    private fun sendCallback(callbackId: String, resultJson: String) {
        val js = "window.__androidCallback && window.__androidCallback('$callbackId', $resultJson)"
        handler.post {
            mainWebView.evaluateJavascript(js, null)
        }
    }

    /**
     * Escape a string for safe embedding in JS.
     */
    private fun escapeForJs(s: String): String {
        return "\"" + s
            .replace("\\", "\\\\")
            .replace("\"", "\\\"")
            .replace("\n", "\\n")
            .replace("\r", "\\r")
            .replace("\t", "\\t") + "\""
    }

    /**
     * Start polling the YTM playback state every 2 seconds.
     * When the state changes, notify the listener (for Android Auto).
     */
    private fun startStatePolling() {
        pollingJob = scope?.launch {
            while (isActive) {
                delay(STATE_POLL_INTERVAL_MS)
                val web = ytmWebView ?: continue
                if (!pageReady || !bridgeInjected) continue

                try {
                    web.evaluateJavascript(
                        "(async()=>{try{if(!window.__sx)return'null';const s=await window.__sx.state();return JSON.stringify(s);}catch(e){return'null';}})()"
                    ) { result ->
                        if (result != null && result != "null" && result != "\"null\"") {
                            try {
                                // Unwrap the JSON-encoded string
                                val stateStr = JSONObject("""{"v":$result}""").getString("v")
                                val state = JSONObject(stateStr)
                                val stateJson = state.toString()
                                if (stateJson != lastStateJson) {
                                    lastStateJson = stateJson
                                    handler.post {
                                        onStateChanged?.invoke(state)
                                    }
                                }
                            } catch (e: Exception) {
                                // Ignore parse errors
                            }
                        }
                    }
                } catch (e: Exception) {
                    Log.e(TAG, "State polling error", e)
                }
            }
        }
    }

    /**
     * Send a YTM event to the main WebView (for onYtm callbacks).
     */
    fun sendEvent(eventJson: String) {
        val js = "window.__ytmEvent && window.__ytmEvent(${escapeForJs(eventJson)})"
        handler.post {
            mainWebView.evaluateJavascript(js, null)
        }
    }

    // --- Google sign-in: bring the hidden YTM WebView on-screen so the user can log in ---
    private var signInActive = false
    private var signInCallbackId: String? = null

    fun showForSignIn(callbackId: String) {
        val web = ytmWebView
        if (web == null) {
            sendCallback(callbackId, """{"ok":false,"error":"YTM WebView not initialized"}""")
            return
        }
        signInCallbackId = callbackId
        signInActive = true
        handler.post {
            val lp = web.layoutParams as? FrameLayout.LayoutParams
            if (lp != null) {
                lp.width = ViewGroup.LayoutParams.MATCH_PARENT
                lp.height = ViewGroup.LayoutParams.MATCH_PARENT
                lp.leftMargin = 0
                lp.topMargin = 0
                web.layoutParams = lp
            }
            (web.parent as? ViewGroup)?.bringChildToFront(web)
            web.visibility = android.view.View.VISIBLE
        }
        pollSignIn()
    }

    private fun pollSignIn() {
        if (!signInActive) return
        // evaluateJavascript must run on the main thread (pollSignIn can be reached
        // from the JavaBridge thread via showForSignIn).
        handler.post {
            val web = ytmWebView
            if (web == null || !pageReady || !bridgeInjected) {
                handler.postDelayed({ pollSignIn() }, 1500)
                return@post
            }
            web.evaluateJavascript(
                "(async()=>{try{if(!window.__sx)return null;const h=await window.__sx.hello();return !!h.signedIn;}catch(e){return null;}})()"
            ) { r ->
                if (!signInActive) return@evaluateJavascript
                if (r == "true") { finishSignIn(); return@evaluateJavascript }
                handler.postDelayed({ pollSignIn() }, 1500)
            }
        }
    }

    private fun finishSignIn() {
        signInActive = false
        val cb = signInCallbackId
        signInCallbackId = null
        handler.post {
            val web = ytmWebView
            if (web != null) {
                val lp = web.layoutParams as? FrameLayout.LayoutParams
                if (lp != null) {
                    lp.width = 1
                    lp.height = 1
                    lp.leftMargin = -1000
                    lp.topMargin = -1000
                    web.layoutParams = lp
                }
                web.loadUrl(YTM_URL)   // reload so the signed-in session takes effect
            }
            mainWebView.evaluateJavascript("window.__ytmEvent && window.__ytmEvent('login-done')", null)
        }
        if (cb != null) sendCallback(cb, """{"ok":true}""")
    }

    /** JS->native sink exposed as "Android" inside the hidden YTM WebView. */
    private inner class YtmJsBridge {
        @android.webkit.JavascriptInterface
        fun ytmResult(callbackId: String, resultJson: String) {
            sendCallback(callbackId, resultJson)
        }
    }

    fun destroy() {
        pollingJob?.cancel()
        scope?.cancel()
        ytmWebView?.let {
            (it.parent as? ViewGroup)?.removeView(it)
            it.destroy()
        }
        ytmWebView = null
    }

    val isReady: Boolean get() = pageReady && bridgeInjected
}