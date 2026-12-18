# Soranix → Android: one-shot reproduction guide

This document reproduces, end to end, the Android port of **Soranix** (an Electron/Winamp-style desktop
music client) as a **WebView-wrapped Android app**, including every bug found and fixed in the session,
the gotchas, and the lessons learned. macOS/desktop build steps are intentionally skipped.

The finished project lives in `soranix-android/` (Gradle, Kotlin). Everything below is what it takes to
recreate it from a clean Soranix checkout.

---

## 0. Architecture in one paragraph

Soranix's desktop UI is a single web page (`index.html` + `app.js` + `ytm.js` + …) that talks to a native
layer through `window.desktop` (provided by Electron's `preload.js`, ~60 IPC methods). The Android port
keeps that web UI **unchanged** and wraps it in a `WebView`. A second, **hidden** `WebView` loads
`music.youtube.com` and injects `ytm-bridge.js` (exposing `window.__sx`), which is the actual audio engine
and data source. The main UI calls `window.desktop.ytm(fn, args)`; on Android that is routed to the hidden
WebView and the result is sent back. Playback state feeds an Android Auto `MediaSession`.

Key files (all under `app/src/main/`):
- `assets/index.html` — the web UI entry (loads the shim **before** app scripts).
- `assets/android-shim.js` — defines `window.desktop` for Android + first-run presets + EQ spread.
- `assets/ytm-bridge.js` — injected into the hidden YTM WebView; exposes `window.__sx`.
- `assets/ytm.js`, `app.js`, `style.css`, … — the copied desktop web UI.
- `kotlin/.../MainActivity.kt` — hosts the main WebView, wires the bridge + YTM manager.
- `kotlin/.../DesktopBridge.kt` — the `@JavascriptInterface` ("Android") object.
- `kotlin/.../YtmManager.kt` — manages the hidden YTM WebView + bridge + sign-in + EQ sink.
- `kotlin/.../MediaService.kt` — `MediaBrowserServiceCompat` + `MediaSessionCompat` (Auto + background).

---

## 1. Prerequisites

- Android SDK (`$ANDROID_HOME`, e.g. `~/Library/Android/sdk`) with platform-tools + build-tools.
- JDK 18 (`/usr/libexec/java_home -v 18` on macOS; any JDK 17+ elsewhere).
- Gradle wrapper (AGP 8.4.0, Kotlin 1.9.24, Gradle 8.7). `compileSdk 34`, `minSdk 26`, `targetSdk 34`.
  (Device may be newer, e.g. API 37 — forward-compatible.)
- `androidx.media:media:1.7.0`, `appcompat`, `coroutines`, `play-services-cast-framework`.
- ADB for wireless install (Android 11+ pairing).

> **Gotcha (AGP 8.x):** `BuildConfig` is not generated unless you add `buildFeatures { buildConfig = true }`.

> **Gotcha (androidx.media packages):** `MediaBrowserServiceCompat` is in `androidx.media`, but
> `MediaSessionCompat`, `PlaybackStateCompat`, `MediaBrowserCompat`, `MediaMetadataCompat`,
> `MediaDescriptionCompat` are in `android.support.v4.media[.session]`. Mixing them up = unresolved refs.

---

## 2. Get the web UI from a Soranix checkout

Clone the Soranix desktop repo and copy its renderer web assets into `app/src/main/assets/`:
`index.html`, `app.js`, `ytm.js`, `style.css`, `skin.js`, `versions.js`, `spf.js`, `local.js`, `chat.js`,
`import-dl.js`, `navidrome.js`, `eq-frame.js`, `ytm-bridge.js`, `ytm-preload.js`, `vendor/`, `skins/`,
`icons/`, `manifest.json`.

> **Gotcha:** copy **every** script `index.html` references, not just a few. Missing `ytm.js`/`skin.js`
> causes `YT is not defined` / `SKIN is not defined` at runtime.

---

## 3. Scaffold the Android app

- `AndroidManifest.xml`: `MainActivity` (LAUNCHER + MEDIA_BUTTON), `MediaService`
  (`android.media.browse.MediaBrowserService` intent, `foregroundServiceType="mediaPlayback"`),
  permissions `INTERNET`, `FOREGROUND_SERVICE_MEDIA_PLAYBACK`, `WAKE_LOCK`, `POST_NOTIFICATIONS`,
  and `<meta-data android:name="com.android.media.session.enabled" android:value="true"/>`.
- `MainActivity.onCreate`: enable `WebView.setWebContentsDebuggingEnabled(true)` (debug only), keep-screen-on,
  create the main WebView (JS + DOM storage + file access + `mediaPlaybackRequiresUserGesture=false`),
  `addJavascriptInterface(DesktopBridge, "Android")`, create `YtmManager`, and in `onPageFinished` call
  `ytmManager.initialize()` and wire `onStateChanged` → broadcast to `MediaService`.

---

## 4. The `window.desktop` shim — MUST load before app scripts

`index.html` loads `android-shim.js` as a classic `<script>` **before** `app.js`:

```html
<script src="android-shim.js"></script>
<script>if (window.desktop) document.documentElement.classList.add('desktop');</script>
```

The shim defines `window.desktop` (platform `'android'`, `ytm(fn,args)` → `Android.ytmAsync(...)`,
`onYtm`, `getDisplays: () => []`, ~50 stubs) and sets a **first-run preset**:

```js
if (localStorage.getItem('spotamp.service') == null) {
  localStorage.setItem('spotamp.service', JSON.stringify('ytm'));
  localStorage.setItem('spotamp.serviceAsk', JSON.stringify(false));
}
```

> **Gotcha (the Spotify-login bug):** `boot()` runs during page parse and calls `chooseService()`, which
> checks `window.desktop?.ytm`. If the shim is injected later (e.g. in `onPageFinished`), `chooseService()`
> sees no shim and falls back to **Spotify**, showing the "Connect your Spotify account" dialog. Loading the
> shim as an early `<script>` + the preset makes the app start in YouTube Music mode. **YouTube Music only —
> never add Spotify login paths.**

---

## 5. Hidden YouTube Music WebView + bridge

`YtmManager.initialize()` creates a 1×1 off-screen WebView, loads `music.youtube.com`, and on
`onPageFinished` (+2s) injects `ytm-bridge.js`. The bridge exposes `window.__sx` with
`hello/state/frame/play/pause/seek/vol/next/prev/load/search/home/liked/playlists/playlist/account/...`.

> **Gotcha:** the hidden WebView needs its **own** `@JavascriptInterface` sink (see §6) — the main
> WebView's `Android` object is not visible inside the hidden WebView.

---

## 6. The async result bridge (the two critical fixes)

**Fix A — threading.** `@JavascriptInterface` methods run on the **JavaBridge** thread, but WebView methods
must run on the thread that created the WebView (main). Any `evaluateJavascript` from that thread throws
`checkThread`. Post to the main looper.

**Fix B — `evaluateJavascript` does NOT await Promises.** The bridge functions are async. Serializing a
returned Promise yields garbage. Deliver the result back through a native callback when the Promise settles:

```kotlin
// DesktopBridge
@JavascriptInterface fun ytmAsync(fn: String, argsJson: String, callbackId: String) {
    val manager = ytmManager ?: run { sendCallback(callbackId, err("still loading")); return }
    if (fn == "login") { manager.showForSignIn(callbackId); return }
    manager.execute(fn, argsJson, callbackId)
}
@JavascriptInterface fun ytmResult(callbackId: String, resultJson: String) { sendCallback(callbackId, resultJson) }
```

```kotlin
// YtmManager.execute — post to main; JS calls Android.ytmResult when the Promise settles
handler.post {
  web.evaluateJavascript(
    "(function(){try{var p=window.__sx['$fn']($args);if(p&&p.then){p.then(function(v){Android.ytmResult('$cb',JSON.stringify({ok:true,data:v??null}))},function(e){Android.ytmResult('$cb',JSON.stringify({ok:false,error:String(e&&e.message||e)}))});}else{Android.ytmResult('$cb',JSON.stringify({ok:true,data:p??null}))}}catch(e){Android.ytmResult('$cb',JSON.stringify({ok:false,error:String(e&&e.message||e)}))}})()", null)
}
```

And expose the sink on the hidden WebView: `web.addJavascriptInterface(YtmJsBridge(), "Android")` where
`YtmJsBridge.ytmResult(cb, json) = sendCallback(cb, json)`.

> **Gotcha:** `evaluateJavascript` returns a **JSON-encoded** value (a JS string arrives wrapped in quotes).
> Compare/parse accordingly; don't compare raw `r == "true"` against a string result.

> **Gotcha:** without Fix B, `hello`/`account` never return real data → `YT.ready` never set → blank library
> and "already signed in" not detected.

---

## 7. Sign-in

`ytm.js` calls `ytCall('login')`. On Android, intercept `login` in `DesktopBridge` and call
`YtmManager.showForSignIn(callbackId)`: bring the hidden WebView on-screen (full-size) so the user can
complete Google sign-in, poll `window.__sx.hello().signedIn`; when true, hide it, reload, and send
`window.__ytmEvent('login-done')` to the main UI.

> **Gotcha:** poll with a **boolean** return (`return !!h.signedIn`), not a string, or the compare fails.
> **Limitation:** Google sign-in inside a WebView is version-dependent; core YTM (Discover/search/play)
> works signed-out.

---

## 8. Equalizer

The desktop EQ sends state via `window.desktop.setEq(EQS)`; the Android shim's `setEq` was a no-op. Fix:
shim `setEq` forwards to the hidden WebView (`Android.ytmAsync('eqSet', …)`), and `ytm-bridge.js` applies a
**Web Audio 10-band + preamp chain** on the YTM `<video>` element (its media is an MSE blob = same-origin, so
Web Audio can process it without silencing).

> **Gotcha:** Web Audio **cannot** filter cross-origin media; it only works here because YTM's `<video>` is
> same-origin (MSE blob). If YouTube swaps the element, re-wire on the next EQ change.

---

## 9. Android Auto / background playback

`MediaService` = `MediaBrowserServiceCompat` + active `MediaSessionCompat` (play/pause/next/prev/seek),
foreground notification + `AudioFocus` (stream-based API), `START_STICKY`. `MainActivity` holds a
`PARTIAL_WAKE_LOCK` while playing.

> **Gotcha:** `NotificationChannel.setAudioAttributes` may not resolve on some SDKs — omit it (optional).
> **Limitation:** background audio from a WebView is best-effort; Chrome may still suspend the hidden
> element on some versions. The robust fix is service-owned playback (not implemented).

---

## 10. Mobile stacked layout (CSS)

Add `html.stack` (set in `index.html`) and CSS that turns the floating Winamp windows into full-width panels:
`#desktop` = flex column; `.win` = static/100% width; library `flex:1`; upper panels `flex:0 0 auto`
(size to content, no dead space). Spread the EQ sliders at runtime (MutationObserver on `#eqz-body` setting
`.vs`/`.eqlbl` left to even percentages). Keep the marquee clear of the time display
(`.marquee{left:95px}`).

> **Gotcha:** the Winamp skin is fixed-pixel/absolute; "stretch" only works via overrides, and some internals
> (player/EQ) stay left-anchored.

---

## 11. Build & install (wireless ADB)

```bash
export ANDROID_HOME=$HOME/Library/Android/sdk
export JAVA_HOME=$(/usr/libexec/java_home -v 18)
./gradlew assembleDebug --no-daemon
# Pair (Android 11+): on phone, Developer options → Wireless debugging → "Pair device with pairing code"
adb pair <phone-ip>:<pairing-port> <code>
adb connect <phone-ip>:<connect-port>
adb install -r app/build/outputs/apk/debug/app-debug.apk
adb shell am force-stop com.soranix.app
adb shell am start -n com.soranix.app/.MainActivity
```

> **Gotcha:** pairing code is one-time; re-pair if the connection drops. `install -r` keeps app data
> (localStorage), which preserves the first-run preset logic.

---

## 12. Verify

- Logcat: `YtmManager: Bridge injected: true` and `Bridge hello: {"hasPlayer":true,"signedIn":…}`.
- `grep -c checkThread` should be **0** (no threading violations).
- Screenshot via device storage (avoid stdout corruption):
  `adb shell screencap -p /sdcard/s.png && adb pull /sdcard/s.png .`
- Confirm: no "Connect your Spotify account" dialog; Discover/search/play work; sign-in flow opens.

> **Gotcha:** on a Fold/multi-display device, `screencap` without `-d` defaults to the first display and may
> capture the wrong screen; capture via `/sdcard` + `pull` to avoid the stdout warning corrupting the PNG.

---

## 13. Gotchas & lessons learned (condensed)

1. **Load `window.desktop` before app scripts** or `chooseService()` falls back to Spotify.
2. **`@JavascriptInterface` = JavaBridge thread**; post WebView calls to main.
3. **`evaluateJavascript` doesn't await Promises** — deliver results via a native callback.
4. **Hidden WebView needs its own JS sink**; the main `Android` object isn't visible there.
5. **`evaluateJavascript` returns JSON-encoded values** — account for quotes when comparing.
6. **Race:** first view open runs before the bridge is ready — open after `YT.ready`.
7. **Copy all referenced web assets** or you get `X is not defined`.
8. **AGP 8.x needs `buildConfig = true`**; **androidx.media package split**.
9. **Winamp skin is fixed-pixel** — mobile layout needs CSS overrides + runtime spread.
10. **Wireless ADB pairing** is one-time per code; multi-display `screencap` needs `-d` or sdcard+pull.
11. **Web Audio EQ only works on same-origin media** (YTM MSE blob), not cross-origin.
12. **Background WebView audio is best-effort**; foreground service + focus + wake lock help but aren't a
    guarantee on all versions.

## 14. Known limitations

- Google sign-in in a WebView is version-dependent; signed-out core works.
- Player/EQ controls remain left-anchored within full-width panels (fixed skin).
- Background playback may still suspend on some devices/versions.
- Sign-in/playlist-editing bridge functions beyond the listed set are not implemented.