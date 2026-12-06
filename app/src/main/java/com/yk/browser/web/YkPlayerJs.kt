package com.yk.browser.web

import android.webkit.JavascriptInterface

/**
 * Bridge between the page's video elements and YKBrowser's own player.
 * The script (YK_PLAYER_JS) runs at document-start in EVERY frame (main + iframes),
 * hooks play(), watches Shadow DOM / new <video> nodes, sniffs media URLs
 * (fetch/XHR + hls.js/dash.js/shaka/video.js hooks) and asks the app to play
 * the same stream natively. Only the TOP frame talks to YKPlayer directly;
 * child frames report up through a postMessage chain.
 * If the app cannot resolve a playable URL, play() returns false and the
 * site's player keeps going (with a few retries, the manifest may arrive late).
 */
class YkPlayerJs(
    private val resolve: (src: String) -> String?,
    private val onPlay: (url: String, startSec: Double, title: String,
                         l: Double, t: Double, w: Double, h: Double, dpr: Double) -> Unit,
    private val onRect: (l: Double, t: Double, w: Double, h: Double, dpr: Double) -> Unit,
    private val onStop: () -> Unit,
    private val onMedia: (url: String, kind: String, pageUrl: String) -> Unit,
    private val onLog: (msg: String) -> Unit
) {
    @JavascriptInterface
    fun play(src: String, title: String, startSec: Double,
             l: Double, t: Double, w: Double, h: Double, dpr: Double): Boolean {
        val url = resolve(src) ?: return false
        onPlay(url, startSec, title, l, t, w, h, dpr)
        return true
    }

    @JavascriptInterface
    fun rect(l: Double, t: Double, w: Double, h: Double, dpr: Double) {
        onRect(l, t, w, h, dpr)
    }

    @JavascriptInterface
    fun stop() {
        onStop()
    }

    @JavascriptInterface
    fun media(url: String, kind: String, pageUrl: String) {
        onMedia(url, kind, pageUrl)
    }

    @JavascriptInterface
    fun log(msg: String) {
        onLog(msg)
    }
}

/**
 * Injected at document-start in every frame (WebViewCompat.addDocumentStartJavaScript,
 * with an onPageStarted/onPageFinished evaluateJavascript fallback). Guarded so it
 * installs once per document. NOTE: this raw string must not contain a dollar-sign
 * character (Kotlin raw strings forbid it); JS dollar is spelled out via
 * String.fromCharCode(36) if ever needed — the script below simply never uses it.
 */
const val YK_PLAYER_JS = """
(function(){
  if (window.__ykInstalled) return;
  window.__ykInstalled = true;
  var isTop = (window === window.top);
  var active = null, rectTimer = null, scanTimer = null, scanTicks = 0;
  var awaitingPlay = null, pendingPlaySource = null, retryTimer = null;
  var origPlay = HTMLMediaElement.prototype.play;
  var origAttachShadow = Element.prototype.attachShadow;
  // Dollar-sign (regex end anchor) spelled out: raw strings must not contain it.
  var DOLLAR = String.fromCharCode(36);
  var AD_RE = new RegExp('(^|[-_ ])(ad|ads|advert|sponsor|preroll|ima|googima|adsbygoogle)([-_ ]|' + DOLLAR + ')', 'i');
  var SEG_RE = new RegExp('\\.(ts|m4s|aac|vtt|webvtt|key|jpg|jpeg|png|gif|webp|css|js)(\\?|#|' + DOLLAR + ')', 'i');

  function log(m){ try { YKPlayer.log(m); } catch(e){} }
  function absUrl(u){
    try { return new URL(u, location.href).href; } catch(e){ return u || ''; }
  }
  function vSrc(v){
    var s = v.currentSrc || v.src || '';
    if (!s) { var so = v.querySelector('source[src]'); if (so) s = so.src; }
    return s || '';
  }
  function kindFromUrl(u){
    var p = (u || '').split('?')[0].toLowerCase();
    if (p.indexOf('.m3u8') !== -1) return 'hls_media';
    if (p.indexOf('.mpd') !== -1) return 'dash';
    return 'file';
  }
  function reportMedia(u, kind){
    if (!u) return;
    var full = absUrl(u);
    if (!full || full.indexOf('http') !== 0) return;
    if (SEG_RE.test(full.split('?')[0])) return;
    if (isTop) { try { YKPlayer.media(full, kind, location.href); } catch(e){} }
    else { try { parent.postMessage({__yk: 1, t: 'media', url: full, kind: kind, pageUrl: location.href}, '*'); } catch(e){} }
  }

  // ---------- frame lookup (for translating child-frame rects) ----------
  function eachFrame(root, fn){
    var list = root.querySelectorAll('iframe');
    for (var i = 0; i < list.length; i++) {
      if (fn(list[i])) return list[i];
      try { if (list[i].contentDocument) { var r = eachFrame(list[i].contentDocument, fn); if (r) return r; } } catch(e){}
    }
    var all = root.querySelectorAll('*');
    for (var j = 0; j < all.length; j++) {
      var sr = all[j].shadowRoot;
      if (sr) { var r2 = eachFrame(sr, fn); if (r2) return r2; }
    }
    return null;
  }
  function findFrame(srcWin){
    return eachFrame(document, function(f){ return f.contentWindow === srcWin; });
  }
  function broadcastDown(msg){
    eachFrame(document, function(f){
      try { f.contentWindow.postMessage(msg, '*'); } catch(e){}
      return false;
    });
  }

  // ---------- takeover ----------
  function cleanup(){
    active = null;
    awaitingPlay = null;
    if (rectTimer) { clearInterval(rectTimer); rectTimer = null; }
    if (retryTimer) { clearTimeout(retryTimer); retryTimer = null; }
  }
  function stopNative(){
    if (isTop) { try { YKPlayer.stop(); } catch(e){} }
    else { try { parent.postMessage({__yk: 1, t: 'stop'}, '*'); } catch(e){} }
    cleanup();
  }
  function pushRect(){
    if (!active) return;
    if (!document.documentElement.contains(active)) { stopNative(); return; }
    var r = active.getBoundingClientRect();
    if (r.width < 10 || r.height < 10) { stopNative(); return; }
    var arr = [r.left, r.top, r.width, r.height];
    if (isTop) { try { YKPlayer.rect(r.left, r.top, r.width, r.height, window.devicePixelRatio || 1); } catch(e){} }
    else { try { parent.postMessage({__yk: 1, t: 'rect', r: arr}, '*'); } catch(e){} }
  }
  function scheduleRect(){
    if (typeof requestAnimationFrame === 'function') {
      requestAnimationFrame(function(){ pushRect(); });
    } else { pushRect(); }
  }
  function applyPlayed(v, ok){
    if (!ok) {
      var n = (v.__ykRetries || 0) + 1;
      v.__ykRetries = n;
      log('takeover skipped: no_source retry ' + n + '/5');
      if (n <= 5) {
        retryTimer = setTimeout(function(){ consider(v); }, 3000);
      }
      return;
    }
    v.__ykRetries = 0;
    active = v;
    try { v.pause(); } catch(e){}
    try { v.muted = true; } catch(e){}
    // Stop the site forcing playback again while YK Player owns the video.
    try {
      v.__ykOrigPlay = v.play;
      v.play = function(){ return Promise.resolve(); };
    } catch(e){}
    if (rectTimer) clearInterval(rectTimer);
    rectTimer = setInterval(pushRect, 250);
    log('takeover ok: ' + vSrc(v).substring(0, 120));
  }
  function requestPlay(v, r){
    var src = vSrc(v);
    var msg = {__yk: 1, t: 'play', src: src, title: document.title || '',
      startSec: v.currentTime || 0, r: [r.left, r.top, r.width, r.height]};
    if (isTop) {
      var ok = false;
      try {
        ok = YKPlayer.play(src, document.title || '', v.currentTime || 0,
          r.left, r.top, r.width, r.height, window.devicePixelRatio || 1);
      } catch(e){}
      applyPlayed(v, !!ok);
    } else {
      awaitingPlay = v;
      try { parent.postMessage(msg, '*'); } catch(e){}
    }
  }
  function isAdEl(v){
    var el = v, n = 0;
    while (el && n < 7) {
      var c = '';
      try { c = (typeof el.className === 'string') ? el.className : ''; } catch(e){}
      var id = '';
      try { id = el.id || ''; } catch(e){}
      if (AD_RE.test(c) || AD_RE.test(id)) return true;
      el = el.parentElement;
      n++;
    }
    return false;
  }
  function consider(v){
    if (!v || v.tagName !== 'VIDEO') return;
    if (active || v.__ykIgnore || active === v) return;
    var r = v.getBoundingClientRect();
    if (r.width < 160 || r.height < 90) { return; }
    if (r.bottom <= 0 || r.right <= 0 || r.top >= window.innerHeight || r.left >= window.innerWidth) {
      log('takeover skipped: offscreen'); return;
    }
    if (v.muted && v.loop) { log('takeover skipped: muted loop'); return; }
    var d = v.duration;
    if (isFinite(d) && d < 15) { log('takeover skipped: short clip'); return; }
    if (isAdEl(v)) { log('takeover skipped: ad'); return; }
    requestPlay(v, r);
  }
  window.__ykRelease = function(timeSec){
    var t = (typeof timeSec === 'number') ? timeSec : 0;
    if (active) {
      var v = active;
      try { if (v.__ykOrigPlay) v.play = v.__ykOrigPlay; } catch(e){}
      try { v.muted = false; } catch(e){}
      try { if (t > 0) v.currentTime = t; } catch(e){}
      try { v.pause(); } catch(e){}
    }
    cleanup();
    broadcastDown({__yk: 1, t: 'release', time: t});
    log('released at ' + t + 's');
  };
  window.__ykFail = function(){
    if (active) {
      var v = active;
      v.__ykIgnore = true;
      try { if (v.__ykOrigPlay) v.play = v.__ykOrigPlay; } catch(e){}
      cleanup();
      try { v.muted = false; v.play(); } catch(e){}
    }
    broadcastDown({__yk: 1, t: 'fail'});
    log('failed, back to site player');
  };

  // ---------- incoming postMessage chain ----------
  window.addEventListener('message', function(e){
    var d = e.data;
    if (!d || d.__yk !== 1) return;
    if (d.t === 'play' || d.t === 'rect' || d.t === 'stop' || d.t === 'media') {
      if (isTop) {
        if (d.t === 'play') {
          var ok = false;
          try {
            ok = YKPlayer.play(d.src || '', d.title || '', d.startSec || 0,
              d.r[0], d.r[1], d.r[2], d.r[3], window.devicePixelRatio || 1);
          } catch(err){}
          try { e.source.postMessage({__yk: 1, t: 'played', ok: !!ok}, '*'); } catch(err2){}
        } else if (d.t === 'rect') {
          try { YKPlayer.rect(d.r[0], d.r[1], d.r[2], d.r[3], window.devicePixelRatio || 1); } catch(err){}
        } else if (d.t === 'stop') {
          try { YKPlayer.stop(); } catch(err){}
        } else if (d.t === 'media') {
          try { YKPlayer.media(d.url, d.kind, d.pageUrl || location.href); } catch(err){}
        }
      } else {
        if (d.t === 'play') pendingPlaySource = e.source;
        if (d.r) {
          var f = findFrame(e.source);
          if (f) {
            var fr = f.getBoundingClientRect();
            d.r = [d.r[0] + fr.left + (f.clientLeft || 0),
                   d.r[1] + fr.top + (f.clientTop || 0), d.r[2], d.r[3]];
          }
        }
        try { parent.postMessage(d, '*'); } catch(err){}
      }
    } else if (d.t === 'played') {
      if (pendingPlaySource) {
        try { pendingPlaySource.postMessage(d, '*'); } catch(err){}
        pendingPlaySource = null;
      } else if (awaitingPlay) {
        var v = awaitingPlay;
        awaitingPlay = null;
        applyPlayed(v, !!d.ok);
      }
    } else if (d.t === 'release') {
      if (active) {
        var v2 = active;
        try { if (v2.__ykOrigPlay) v2.play = v2.__ykOrigPlay; } catch(err){}
        try { v2.muted = false; } catch(err){}
        try { if (d.time > 0) v2.currentTime = d.time; } catch(err){}
        try { v2.pause(); } catch(err){}
      }
      cleanup();
      broadcastDown(d);
    } else if (d.t === 'fail') {
      if (active) {
        var v3 = active;
        v3.__ykIgnore = true;
        try { if (v3.__ykOrigPlay) v3.play = v3.__ykOrigPlay; } catch(err){}
        cleanup();
        try { v3.muted = false; v3.play(); } catch(err){}
      }
      broadcastDown(d);
    }
  });

  // ---------- video discovery ----------
  function onMediaEvent(e){
    var v = e.target;
    if (!v || v.tagName !== 'VIDEO') return;
    if (active && v === active) { try { v.pause(); } catch(err){} return; }
    consider(v);
  }
  function watchRoot(root){
    try {
      root.addEventListener('play', onMediaEvent, true);
      root.addEventListener('playing', onMediaEvent, true);
      root.addEventListener('loadedmetadata', onMediaEvent, true);
    } catch(e){}
  }
  function scanVideos(){
    var vids = document.querySelectorAll('video');
    for (var i = 0; i < vids.length; i++) {
      var v = vids[i];
      if (!v.paused && v.readyState >= 2) consider(v);
    }
    var all = document.querySelectorAll('*');
    for (var j = 0; j < all.length; j++) {
      var sr = all[j].shadowRoot;
      if (sr) {
        var sv = sr.querySelectorAll('video');
        for (var k = 0; k < sv.length; k++) {
          if (!sv[k].paused && sv[k].readyState >= 2) consider(sv[k]);
        }
      }
    }
    tryHookLibs();
  }
  function scanTick(){
    scanTicks++;
    scanVideos();
    if (scanTicks === 30 && scanTimer) {
      clearInterval(scanTimer);
      scanTimer = setInterval(scanTick, 3000);
    }
  }
  watchRoot(document);
  Element.prototype.attachShadow = function(init){
    var root = origAttachShadow.apply(this, arguments);
    watchRoot(root);
    return root;
  };
  HTMLMediaElement.prototype.play = function(){
    var p;
    try { p = origPlay.apply(this, arguments); }
    catch(e){ return Promise.reject(e); }
    var v = this;
    setTimeout(function(){ consider(v); }, 0);
    setTimeout(function(){ consider(v); }, 800);
    return p;
  };
  var mo = new MutationObserver(function(muts){
    for (var i = 0; i < muts.length; i++) {
      var m = muts[i];
      if (m.type === 'attributes' && m.target.tagName === 'SOURCE') {
        var pv = m.target.parentElement;
        if (pv && pv.tagName === 'VIDEO') consider(pv);
      }
      if (m.addedNodes) {
        for (var j = 0; j < m.addedNodes.length; j++) {
          var n = m.addedNodes[j];
          if (!n || n.nodeType !== 1) continue;
          if (n.tagName === 'VIDEO') consider(n);
          else if (n.querySelectorAll) {
            var nv = n.querySelectorAll('video');
            for (var k = 0; k < nv.length; k++) consider(nv[k]);
          }
        }
      }
    }
  });
  try { mo.observe(document.documentElement, {childList: true, subtree: true, attributes: true, attributeFilter: ['src']}); } catch(e){}
  window.addEventListener('scroll', scheduleRect, true);
  window.addEventListener('resize', scheduleRect);
  scanTimer = setInterval(scanTick, 1000);
  scanVideos();

  // ---------- media URL sniffing (fetch / XHR) ----------
  function sniffBodyText(ct, url, text){
    if (!text) return;
    var head = text.substring(0, 200);
    if (head.indexOf('#EXTM3U') === 0) {
      reportMedia(url, head.indexOf('#EXT-X-STREAM-INF') !== -1 ? 'hls_master' : 'hls_media');
    } else if (head.indexOf('<MPD') !== -1) {
      reportMedia(url, 'dash');
    }
  }
  function inspectFetchResponse(u, resp){
    try {
      var ct = '';
      try { ct = resp.headers.get('content-type') || ''; } catch(e){}
      ct = ct.toLowerCase();
      var url = (typeof u === 'string') ? u : ((u && u.url) || '');
      if (ct.indexOf('mpegurl') !== -1 || ct.indexOf('application/vnd.apple.mpegurl') !== -1) {
        reportMedia(url, 'hls_media'); return;
      }
      if (ct.indexOf('dash+xml') !== -1) { reportMedia(url, 'dash'); return; }
      if (ct.indexOf('video/') === 0 || ct.indexOf('audio/') === 0) {
        reportMedia(url, kindFromUrl(url)); return;
      }
      var hint = /m3u8|playlist|manifest|master|index|stream|hls/i.test(url);
      if (hint || ct.indexOf('text/plain') === 0 || ct.indexOf('octet-stream') !== -1) {
        try {
          resp.clone().text().then(function(t){ sniffBodyText(ct, url, t); }).catch(function(){});
        } catch(e){}
      }
    } catch(e){}
  }
  if (window.fetch) {
    var origFetch = window.fetch;
    window.fetch = function(){
      var u = arguments[0];
      var p = origFetch.apply(this, arguments);
      try {
        p.then(function(resp){ inspectFetchResponse(u, resp); }).catch(function(){});
      } catch(e){}
      return p;
    };
  }
  var origXhrOpen = XMLHttpRequest.prototype.open;
  var origXhrSend = XMLHttpRequest.prototype.send;
  XMLHttpRequest.prototype.open = function(method, url){
    this.__ykUrl = url;
    return origXhrOpen.apply(this, arguments);
  };
  XMLHttpRequest.prototype.send = function(){
    var xhr = this;
    try {
      xhr.addEventListener('load', function(){
        try {
          var ct = (xhr.getResponseHeader('Content-Type') || '').toLowerCase();
          var url = xhr.__ykUrl || xhr.responseURL || '';
          if (ct.indexOf('mpegurl') !== -1) { reportMedia(url, 'hls_media'); return; }
          if (ct.indexOf('dash+xml') !== -1) { reportMedia(url, 'dash'); return; }
          if (ct.indexOf('video/') === 0 || ct.indexOf('audio/') === 0) {
            reportMedia(url, kindFromUrl(url)); return;
          }
          var hint = /m3u8|playlist|manifest|master|index|stream|hls/i.test(url);
          if (hint || ct.indexOf('text/plain') === 0 || ct.indexOf('octet-stream') !== -1) {
            var t = '';
            try { t = xhr.responseText || ''; } catch(e){}
            sniffBodyText(ct, url, t);
          }
        } catch(e){}
      });
    } catch(e){}
    return origXhrSend.apply(this, arguments);
  };

  // ---------- library hooks (hls.js / dash.js / shaka / video.js) ----------
  function hookHlsClass(cls){
    if (!cls || !cls.prototype || cls.prototype.__ykHooked) return;
    cls.prototype.__ykHooked = true;
    var orig = cls.prototype.loadSource;
    if (typeof orig !== 'function') return;
    cls.prototype.loadSource = function(u){
      reportMedia(u, 'hls_media');
      return orig.apply(this, arguments);
    };
  }
  function hookDash(){
    try {
      var dj = window.dashjs;
      if (dj && dj.MediaPlayer && dj.MediaPlayer.prototype && !dj.MediaPlayer.prototype.__ykHooked) {
        dj.MediaPlayer.prototype.__ykHooked = true;
        var orig = dj.MediaPlayer.prototype.attachSource;
        if (typeof orig === 'function') {
          dj.MediaPlayer.prototype.attachSource = function(u){
            reportMedia(u, kindFromUrl(u));
            return orig.apply(this, arguments);
          };
        }
      }
    } catch(e){}
  }
  function hookShaka(){
    try {
      var sh = window.shaka;
      if (sh && sh.Player && sh.Player.prototype && !sh.Player.prototype.__ykHooked) {
        sh.Player.prototype.__ykHooked = true;
        var orig = sh.Player.prototype.load;
        if (typeof orig === 'function') {
          sh.Player.prototype.load = function(u){
            reportMedia(u, kindFromUrl(u));
            return orig.apply(this, arguments);
          };
        }
      }
    } catch(e){}
  }
  function hookVideojs(){
    try {
      var vjs = window.videojs;
      if (typeof vjs === 'function' && !vjs.__ykHooked) {
        vjs.__ykHooked = true;
        var origVjs = vjs;
        var wrapped = function(){
          var p = origVjs.apply(this, arguments);
          try {
            if (p && typeof p.src === 'function' && !p.__ykHooked) {
              p.__ykHooked = true;
              var origSrc = p.src;
              p.src = function(){
                var a = arguments[0];
                if (a) {
                  var u = (typeof a === 'string') ? a : (a.src || '');
                  if (u) reportMedia(u, kindFromUrl(u));
                }
                return origSrc.apply(this, arguments);
              };
            }
          } catch(e){}
          return p;
        };
        wrapped.__ykHooked = true;
        try {
          Object.defineProperty(window, 'videojs', {
            configurable: true,
            get: function(){ return wrapped; },
            set: function(v){ wrapped.__ykOrig = v; }
          });
        } catch(e2){ window.videojs = wrapped; }
      }
    } catch(e){}
  }
  function tryHookLibs(){
    try {
      if (window.Hls) hookHlsClass(window.Hls);
    } catch(e){}
    hookDash();
    hookShaka();
    hookVideojs();
  }
  tryHookLibs();
  try {
    var hv = window.Hls;
    Object.defineProperty(window, 'Hls', {
      configurable: true,
      get: function(){ return hv; },
      set: function(v){ hv = v; hookHlsClass(v); }
    });
  } catch(e){}
})();
"""
