package com.soranix.app

import android.webkit.JavascriptInterface
import android.webkit.WebView

/**
 * JavaScript interface exposed as "Android" in the main WebView.
 * The web UI calls Android.ytmAsync(fn, argsJson, callbackId) to control
 * the hidden YouTube Music WebView. Results are sent back via
 * window.__androidCallback(callbackId, resultJson).
 */
class DesktopBridge(
    private val activity: MainActivity,
    private val webView: WebView
) {
    private var ytmManager: YtmManager? = null

    fun setYtmManager(manager: YtmManager) {
        this.ytmManager = manager
    }

    /**
     * Called from JS: Android.ytmAsync(fn, argsJson, callbackId)
     * Evaluates the corresponding window.__sx.<fn>(...args) in the hidden YTM WebView
     * and sends the result back to the main WebView via window.__androidCallback.
     */
    @JavascriptInterface
    fun ytmAsync(fn: String, argsJson: String, callbackId: String) {
        val manager = ytmManager ?: run {
            // YTM not ready yet — send an error back
            sendCallback(callbackId, """{"ok":false,"error":"YouTube Music is still loading"}""")
            return
        }
        // Sign-in is a native operation: bring the hidden YTM WebView on-screen so the
        // user can complete Google sign-in there (the bridge itself has no login fn).
        if (fn == "login") { manager.showForSignIn(callbackId); return }
        manager.execute(fn, argsJson, callbackId)
    }

    /**
     * Called from JS (Android.ytmResult) when an async window.__sx.<fn>() Promise
     * settles, carrying the JSON result. Forwards it to the main WebView's
     * window.__androidCallback so the original ytm() promise resolves.
     */
    @JavascriptInterface
    fun ytmResult(callbackId: String, resultJson: String) {
        sendCallback(callbackId, resultJson)
    }

    /**
     * Send a result back to the main WebView's JS.
     */
    private fun sendCallback(callbackId: String, resultJson: String) {
        val js = "window.__androidCallback && window.__androidCallback('$callbackId', ${escapeJs(resultJson)})"
        webView.post {
            webView.evaluateJavascript(js, null)
        }
    }

    /**
     * Escape a JSON string for safe embedding in a JS string literal.
     */
    private fun escapeJs(s: String): String {
        return "\"" + s
            .replace("\\", "\\\\")
            .replace("\"", "\\\"")
            .replace("\n", "\\n")
            .replace("\r", "\\r")
            .replace("\t", "\\t") + "\""
    }
}