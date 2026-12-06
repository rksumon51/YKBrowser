package com.yk.browser.web

import android.content.Context
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import com.yk.browser.data.AdBlockPrefs
import java.io.ByteArrayInputStream
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread

/**
 * Built-in ad blocker.
 *
 * Blocked requests are answered with a harmless "200 OK" stand-in (empty script that defines the
 * usual ad globals, a 1x1 gif, empty html ...) instead of a network error, so a site that tests
 * "did my ad script load?" sees a normal answer. The page-side half is ADSHIELD_JS below.
 */
object AdBlocker {
    @Volatile var enabled: Boolean = true
    @Volatile private var domains: HashSet<String>? = null
    val blockedCount = AtomicInteger(0)

    private val GIF = android.util.Base64.decode(
        "R0lGODlhAQABAIAAAAAAAP///yH5BAEAAAAALAAAAAABAAEAAAIBRAA7", android.util.Base64.DEFAULT)

    fun init(context: Context) {
        enabled = AdBlockPrefs.isEnabled(context)
        if (domains != null) return
        val app = context.applicationContext
        thread(name = "adblock-load") {
            try {
                val set = HashSet<String>(160_000)
                app.assets.open("adblock_domains.txt").bufferedReader().useLines { lines ->
                    lines.forEach { l -> if (l.isNotEmpty()) set.add(l) }
                }
                domains = set
            } catch (e: Exception) {
                // No list -> nothing is blocked; browsing still works.
            }
        }
    }

    fun refreshEnabled(context: Context) {
        enabled = AdBlockPrefs.isEnabled(context)
    }

    /** host, then each parent domain (a.b.c.com -> b.c.com -> c.com); never the bare TLD. */
    fun isBlocked(host: String): Boolean {
        val d = domains ?: return false
        var h = host.lowercase()
        while (true) {
            if (d.contains(h)) return true
            val i = h.indexOf('.')
            if (i < 0) return false
            h = h.substring(i + 1)
            if (!h.contains('.')) return false
        }
    }

    /** Returns a stand-in response if this request should be blocked, else null. */
    fun check(request: WebResourceRequest): WebResourceResponse? {
        if (!enabled || request.isForMainFrame) return null
        val host = request.url.host ?: return null
        if (!isBlocked(host)) return null
        blockedCount.incrementAndGet()
        return stub(request)
    }

    private fun stub(request: WebResourceRequest): WebResourceResponse {
        val path = (request.url.path ?: "").lowercase()
        val accept = (request.requestHeaders["Accept"] ?: "").lowercase()
        val origin = request.requestHeaders["Origin"]
        val headers = HashMap<String, String>()
        headers["Cache-Control"] = "no-store"
        if (origin != null) {
            headers["Access-Control-Allow-Origin"] = origin
            headers["Access-Control-Allow-Credentials"] = "true"
        } else {
            headers["Access-Control-Allow-Origin"] = "*"
        }
        val (mime, body) = when {
            path.endsWith(".js") || accept.contains("javascript") ->
                "application/javascript" to JS_STUB.toByteArray()
            path.endsWith(".gif") || path.endsWith(".png") || path.endsWith(".jpg") ||
                path.endsWith(".jpeg") || path.endsWith(".webp") || path.endsWith(".svg") ||
                path.endsWith(".ico") || accept.startsWith("image/") ->
                "image/gif" to GIF
            path.endsWith(".css") || accept.startsWith("text/css") ->
                "text/css" to ByteArray(0)
            accept.contains("text/html") ->
                "text/html" to "<!DOCTYPE html><html><head></head><body></body></html>".toByteArray()
            accept.contains("json") ->
                "application/json" to "{}".toByteArray()
            else -> "text/plain" to ByteArray(0)
        }
        return WebResourceResponse(mime, "utf-8", 200, "OK", headers, ByteArrayInputStream(body))
    }
}

/** Served in place of a blocked ad script: defines the globals sites check for, does nothing else. */
private const val JS_STUB = """
(function(w){
  try {
    w.adsbygoogle = w.adsbygoogle || [];
    try { w.adsbygoogle.loaded = true; } catch(e){}
    w.canRunAds = true;
    w.isAdBlockActive = false;
    var g = w.googletag = w.googletag || {};
    g.cmd = g.cmd || [];
    g.apiReady = true;
    g.pubadsReady = true;
    var c = new Proxy(function(){}, {
      get: function(t, k){ return k === 'then' ? undefined : c; },
      apply: function(){ return c; }
    });
    g.cmd.push = function(f){ try { if (f) f(); } catch(e){} return 0; };
    ['defineSlot','defineOutOfPageSlot','pubads','companionAds','enableServices','display',
     'destroySlots','sizeMapping','setTargeting','addService'].forEach(function(n){
      if (!g[n]) g[n] = function(){ return c; };
    });
  } catch(e){}
})(window);
"""

/**
 * Injected before any page script runs (androidx.webkit document-start script).
 *  1. Bait defence: a site's "is an ad blocker hiding my fake ad?" test sees a visible, sized element.
 *  2. Wall remover: removes full-screen "please turn off your ad blocker" overlays and unlocks scrolling.
 *  3. window.open without a user tap is ignored (stops background pop-ups).
 */
const val ADSHIELD_JS = """
(function(){
  if (window.__ykAdShield) return;
  window.__ykAdShield = true;

  // ---------- 1. bait defence ----------
  var BAIT = /(^|[\s_-])(ad|ads|adv|advert|adverts|advertisement|adsbox|adbanner|banner|banner_ad|bannerad|sponsor|sponsored|textad|text-ad|adsbygoogle|googlead|google-ad|doubleclick|adslot|ad-slot|adframe|adcontainer|ad-container|adblock|pub_300x250|pub_728x90)([\s_-]|$)/i;
  function isBait(el){
    try {
      var c = el.className;
      if (c && c.baseVal !== undefined) c = c.baseVal;
      return BAIT.test(c || '') || BAIT.test(el.id || '');
    } catch(e){ return false; }
  }
  ['offsetHeight','offsetWidth','clientHeight','clientWidth'].forEach(function(p){
    var d = Object.getOwnPropertyDescriptor(HTMLElement.prototype, p) ||
            Object.getOwnPropertyDescriptor(Element.prototype, p);
    if (!d || !d.get) return;
    Object.defineProperty(HTMLElement.prototype, p, {
      configurable: true, enumerable: d.enumerable,
      get: function(){
        var v = d.get.call(this);
        if (v === 0 && isBait(this)) return p.indexOf('Height') > -1 ? 51 : 301;
        return v;
      }
    });
  });
  var gbcr = Element.prototype.getBoundingClientRect;
  Element.prototype.getBoundingClientRect = function(){
    var r = gbcr.call(this);
    if (r.width === 0 && r.height === 0 && isBait(this)) return new DOMRect(r.x, r.y, 300, 50);
    return r;
  };
  var gcs = window.getComputedStyle;
  window.getComputedStyle = function(el, ps){
    var cs = gcs.call(window, el, ps);
    if (el && el.nodeType === 1 && isBait(el)) {
      return new Proxy(cs, { get: function(t, k){
        if (k === 'display') { var a = t.display; return a === 'none' ? 'block' : a; }
        if (k === 'visibility') { var b = t.visibility; return b === 'hidden' ? 'visible' : b; }
        if (k === 'getPropertyValue') return function(n){
          var v = t.getPropertyValue(n);
          if (n === 'display' && v === 'none') return 'block';
          if (n === 'visibility' && v === 'hidden') return 'visible';
          return v;
        };
        var x = t[k];
        return typeof x === 'function' ? x.bind(t) : x;
      }});
    }
    return cs;
  };

  // ---------- 2. "turn off your ad blocker" wall remover ----------
  var WALL = /(ad[\s-]?block|adblocker|ads?[\s-]?blocker|disable (your )?ad|turn off (your )?ad|brave shields|private dns|\u0985\u09CD\u09AF\u09BE\u09A1[\s]?\u09AC\u09CD\u09B2\u0995|\u098F\u09A1[\s]?\u09AC\u09CD\u09B2\u0995|\u0985\u09CD\u09AF\u09BE\u09A1\u09AC\u09CD\u09B2\u0995|\u09AC\u09BF\u099C\u09CD\u099E\u09BE\u09AA\u09A8[\s]?\u09AC\u09CD\u09B2\u0995)/i;
  function floating(el){
    var p = gcs.call(window, el).position;
    return p === 'fixed' || p === 'absolute' || p === 'sticky';
  }
  function visibleBig(el){
    var cs = gcs.call(window, el);
    if (cs.display === 'none' || cs.visibility === 'hidden') return false;
    var r = gbcr.call(el);
    return r.width >= window.innerWidth * 0.6 && r.height >= window.innerHeight * 0.3;
  }
  function unlock(){
    [document.documentElement, document.body].forEach(function(n){
      if (!n) return;
      n.style.setProperty('overflow', 'auto', 'important');
      n.style.setProperty('position', 'static', 'important');
      n.style.setProperty('pointer-events', 'auto', 'important');
      n.style.setProperty('filter', 'none', 'important');
    });
    if (document.body) {
      for (var i = 0; i < document.body.children.length; i++) {
        document.body.children[i].style.setProperty('filter', 'none', 'important');
      }
    }
  }
  function checkNode(el){
    if (!el || el.nodeType !== 1 || el === document.body || el === document.documentElement) return;
    var tag = el.tagName;
    if (tag === 'SCRIPT' || tag === 'STYLE' || tag === 'LINK' || tag === 'META') return;
    var txt = (el.textContent || '').slice(0, 3000);
    if (!WALL.test(txt) || txt.length > 2800) return;
    var top = null, t = el;
    while (t && t !== document.body && t !== document.documentElement) {
      if (floating(t)) top = t;
      t = t.parentElement;
    }
    if (top && visibleBig(top)) { top.remove(); unlock(); }
  }
  var queue = new Set(), timer = null;
  function flush(){
    timer = null;
    queue.forEach(function(n){ try { checkNode(n); } catch(e){} });
    queue.clear();
  }
  function enqueue(n){
    queue.add(n);
    if (!timer) timer = setTimeout(flush, 250);
  }
  function scanAll(){
    try {
      var all = document.querySelectorAll('div,section,aside,dialog,form');
      for (var i = 0; i < all.length && i < 3000; i++) {
        var e = all[i];
        if (floating(e) && visibleBig(e)) enqueue(e);
      }
    } catch(e){}
  }
  var mo = new MutationObserver(function(muts){
    for (var i = 0; i < muts.length; i++) {
      var m = muts[i];
      if (m.type === 'childList') {
        for (var j = 0; j < m.addedNodes.length; j++) enqueue(m.addedNodes[j]);
      } else if (m.type === 'attributes') {
        enqueue(m.target);
      }
    }
  });
  function startObserver(){
    var root = document.documentElement;
    if (!root) return false;
    mo.observe(root, { childList: true, subtree: true, attributes: true, attributeFilter: ['style', 'class'] });
    return true;
  }
  if (!startObserver()) {
    var wait = setInterval(function(){ if (startObserver()) clearInterval(wait); }, 30);
  }
  document.addEventListener('DOMContentLoaded', function(){
    scanAll();
    setTimeout(scanAll, 1200);
    setTimeout(scanAll, 3000);
  });

  // ---------- 3. no pop-ups without a tap (a tap up to 8 s ago still counts) ----------
  var lastTap = 0;
  ['pointerdown','touchstart','click','keydown'].forEach(function(t){
    window.addEventListener(t, function(){ lastTap = Date.now(); }, true);
  });
  var wo = window.open;
  window.open = function(){
    var ua = navigator.userActivation;
    if (!(ua && ua.isActive) && Date.now() - lastTap > 8000) return null;
    return wo.apply(window, arguments);
  };
})();
"""
