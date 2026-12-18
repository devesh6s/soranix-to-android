/* Soranix Android — desktop API shim.
 * Loaded as a classic <script> BEFORE app.js (see index.html), so window.desktop
 * exists by the time boot() -> chooseService() runs. (Injected from onPageFinished
 * it was always too late: chooseService() saw no window.desktop.ytm and fell back
 * to Spotify mode, which is where the "Connect your Spotify account" page came from.)
 *
 * The real desktop app gets this API from Electron's preload.js. On Android the
 * ytm() method routes to the hidden YouTube Music WebView via the "Android"
 * JavaScriptInterface (DesktopBridge.ytmAsync); everything else is a safe stub. */
(function() {
    if (window.desktop) return;

    var pendingCallbacks = {};
    var callbackCounter = 0;

    window.__androidCallback = function(id, resultJson) {
        var cb = pendingCallbacks[id];
        if (cb) {
            delete pendingCallbacks[id];
            try {
                var parsed = (typeof resultJson === 'string') ? JSON.parse(resultJson) : resultJson;
                if (parsed.ok) cb.resolve(parsed.data);
                else cb.reject(new Error(parsed.error || 'Unknown error'));
            } catch(e) {
                cb.reject(e);
            }
        }
    };

    window.__ytmEvent = function(eventJson) {
        try {
            var event = (typeof eventJson === 'string') ? JSON.parse(eventJson) : eventJson;
            if (window.desktop._onYtmCb) window.desktop._onYtmCb(event);
        } catch(e) {}
    };

    window.desktop = {
        platform: 'android',
        canSpanDisplays: false,

        ytm: function(fn, args) {
            return new Promise(function(resolve, reject) {
                var id = 'cb_' + (++callbackCounter);
                pendingCallbacks[id] = { resolve: resolve, reject: reject };
                try {
                    Android.ytmAsync(fn, JSON.stringify(args || []), id);
                } catch(e) {
                    delete pendingCallbacks[id];
                    reject(e);
                }
            });
        },
        onYtm: function(cb) { window.desktop._onYtmCb = cb; },

        sc: function() { return Promise.resolve(null); },
        scapi: function() { return Promise.resolve(null); },
        ndapi: function() { return Promise.resolve(null); },
        spw: function() { return Promise.resolve(null); },
        onSpw: function() {},
        lf: function() { return Promise.resolve(null); },
        onLf: function() {},
        dl: function() { return Promise.resolve(null); },
        onDl: function() {},

        minimize: function() {},
        quit: function() {},
        close: function() {},
        getDisplays: function() { return Promise.resolve([]); },
        onDisplays: function() {},
        onLayerShown: function() {},
        onFullscreenExit: function() {},
        playerRect: function() {},
        layerShape: function() {},
        openLogin: function() {},
        setBalance: function() {},
        setDuck: function() {},
        setOnTop: function() {},
        taskbarSong: function() {},
        songPopup: function() {},
        audioOut: function() { return Promise.resolve(''); },
        startupSound: function() { return Promise.resolve(''); },
        setEq: function(s) {
          // Forward the equalizer state to the hidden YouTube Music WebView, where an in-page
          // Web Audio EQ is applied to its own <video> element (the main UI cannot reach it).
          try { if (window.Android) window.Android.ytmAsync('eqSet', JSON.stringify([s || {}]), 'eq'); } catch (e) {}
          return Promise.resolve(true);
        },
        audioStats: function() { return Promise.resolve(null); },
        limusicLyrics: function() { return Promise.resolve(null); },
        ytComments: function() { return Promise.resolve(null); },
        ytCommentsMore: function() { return Promise.resolve(null); },
        ytLikeComment: function() { return Promise.resolve(null); },
        ytDeleteComment: function() { return Promise.resolve(null); },
        ytPostComment: function() { return Promise.resolve(null); },
        ytSubscribe: function() { return Promise.resolve(null); },
        netease: function() { return Promise.resolve(null); },
        globalKeys: function() { return Promise.resolve(false); },
        onThumbCmd: function() {},
        tray: function() { return Promise.resolve(null); },
        skins: function() { return Promise.resolve(null); },
        presets: function() { return Promise.resolve(null); },
        resolveLink: function(u) { return Promise.resolve(u); },
        lrclibPublish: function() { return Promise.resolve(null); },
        captureTarget: function() { return Promise.resolve(null); },
        startLink: function() { return Promise.resolve(null); },
        linkWatch: function() { return Promise.resolve(false); },
        linkNotify: function() { return Promise.resolve(null); },
        spotifyLinks: function() { return Promise.resolve(false); },
        onLink: function() {},
        filePath: function() { return ''; },
        appVersion: function() { return Promise.resolve('1.0.0'); },
        onUpdate: function() {},
        checkUpdate: function() {},
        installUpdate: function() {},
        updateProgress: function() { return Promise.resolve(null); },
        discord: function() { return Promise.resolve(null); },
        lastfm: function() { return Promise.resolve(null); },
        spotifyEmbed: function() { return Promise.resolve(null); },
        gpu: function() { return Promise.resolve(null); },
        onGpu: function() {},
        update: function() { return Promise.resolve(null); },

        _onYtmCb: null,
        _androidVersion: '1.0.0'
    };

    /* YouTube Music is this build's service (no Spotify). Preset it on the first
     * run only, in the exact format the app's LS wrapper writes (JSON.stringify
     * under the "spotamp." prefix), so chooseService() returns 'ytm' straight away
     * instead of asking. A later switch through the logo / Settings sticks: this
     * never overwrites an existing choice. */
    try {
        if (localStorage.getItem('spotamp.service') == null) {
            localStorage.setItem('spotamp.service', JSON.stringify('ytm'));
            localStorage.setItem('spotamp.serviceAsk', JSON.stringify(false));
        }
    } catch (e) { /* storage not ready: the Choose-your-music dialog is the fallback */ }
})();
// Android stacked layout: spread the equalizer sliders + labels across the full panel width
(function(){
  function spread(){
    var body = document.getElementById('eqz-body');
    if (!body) return;
    var vs = body.querySelectorAll('.vs');
    var labels = body.querySelectorAll('.eqlbl');
    var n = vs.length; if (!n) return;
    for (var i=0;i<n;i++){
      var pct = ((i+0.5)/n)*100;
      vs[i].style.left = 'calc(' + pct.toFixed(2) + '% - 7px)';
      if (labels[i]) labels[i].style.left = pct.toFixed(2) + '%';
    }
  }
  var start = function(){
    var b = document.getElementById('eqz-body');
    if (b && !b.__spreadObs) { b.__spreadObs = true; new MutationObserver(spread).observe(b,{childList:true,subtree:true}); }
    spread();
  };
  if (document.readyState === 'loading') document.addEventListener('DOMContentLoaded', start); else start();
  window.addEventListener('resize', spread);
})();
