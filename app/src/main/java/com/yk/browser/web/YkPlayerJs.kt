package com.yk.browser.web

import android.webkit.JavascriptInterface

/**
 * Bridge between the page's video elements and YKBrowser's own player.
 * The script (YK_PLAYER_JS) pauses the site's player when the person presses play and asks the
 * app to play the same stream natively. If the app cannot resolve a playable URL (DRM, or a blob:
 * stream with no sniffed m3u8/mp4), play() returns false and the site's player keeps going.
 */
class YkPlayerJs(
    private val resolve: (src: String) -> String?,
    private val onPlay: (url: String, startSec: Double, title: String,
                         l: Double, t: Double, w: Double, h: Double, dpr: Double) -> Unit,
    private val onRect: (l: Double, t: Double, w: Double, h: Double, dpr: Double) -> Unit,
    private val onStop: () -> Unit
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
}

/** Injected after every page load (guarded so it installs once per document). */
const val YK_PLAYER_JS = """
(function(){
  if (window.__ykInstalled) return;
  window.__ykInstalled = true;
  var active = null, timer = null, raf = 0;
  function vSrc(v){
    var s = v.currentSrc || v.src || '';
    if (!s) { var so = v.querySelector('source[src]'); if (so) s = so.src; }
    return s || '';
  }
  function cleanup(){
    if (active) { try { active.muted = false; } catch(e){} }
    active = null;
    if (timer) { clearInterval(timer); timer = null; }
  }
  function stopNative(){ try { YKPlayer.stop(); } catch(e){} cleanup(); }
  function push(){
    if (!active) return;
    if (!document.documentElement.contains(active)) { stopNative(); return; }
    var r = active.getBoundingClientRect();
    if (r.width < 10 || r.height < 10) { stopNative(); return; }
    try { YKPlayer.rect(r.left, r.top, r.width, r.height, window.devicePixelRatio || 1); } catch(e){}
  }
  function schedule(){
    if (raf) return;
    raf = requestAnimationFrame(function(){ raf = 0; push(); });
  }
  window.__ykRelease = function(){ cleanup(); };
  window.__ykFail = function(){
    if (!active) return;
    var v = active;
    v.__ykIgnore = true;
    cleanup();
    try { v.muted = false; v.play(); } catch(e){}
  };
  function takeover(v){
    if (active || v.__ykIgnore || v.loop) return;
    var ua = navigator.userActivation;
    if (ua && !ua.isActive) return;
    var r = v.getBoundingClientRect();
    if (r.width < 180 || r.height < 100) return;
    var ok = false;
    try {
      ok = YKPlayer.play(vSrc(v), document.title || '', v.currentTime || 0,
                         r.left, r.top, r.width, r.height, window.devicePixelRatio || 1);
    } catch(e){}
    if (!ok) return;
    active = v;
    v.pause();
    v.muted = true;
    timer = setInterval(push, 250);
  }
  document.addEventListener('play', function(e){
    var v = e.target;
    if (!v || v.tagName !== 'VIDEO') return;
    if (active && v === active) { v.pause(); return; }
    takeover(v);
  }, true);
  window.addEventListener('scroll', schedule, true);
  window.addEventListener('resize', schedule);
})();
"""
