package app.pupu.watch.core.playback

import app.pupu.watch.core.network.json.Json

/** One sensitive field's rectangle in viewport coordinates (CSS pixels of the site page). */
data class PageMaskRect(val x: Double, val y: Double, val w: Double, val h: Double)

/** What the site page currently reports as sensitive, plus the viewport it was measured in. */
data class PageMaskState(val rects: List<PageMaskRect>, val viewportW: Double, val viewportH: Double)

/**
 * master-spec §62 «защита чувствительного ввода» (plan slice 5 of §122), decision of the user:
 * **mask the fields** — the sent frame gets black rectangles over passwords and payment
 * inputs, and the owner's own view stays untouched (the mask exists only in the outgoing
 * image). The option is toggleable and on by default (`PlayerPreferences.pageMaskInputs`).
 *
 * A frame is a raster: text inside it cannot be filtered after the fact, so the rectangle has
 * to be known **before** the pixels leave the device. [SCRIPT] is injected into the site
 * browser (desktop: CEF message router `M:` push, Android: `PupuMask` JavascriptInterface)
 * and pushes the current rectangles on focus/input/scroll/layout changes plus a 500 ms
 * heartbeat; the host drops any frame captured **before** the newest mask arrived, so a
 * rectangle can never be one generation stale over a moved field.
 *
 * The script and the geometry live in core so both platforms inject the identical script and
 * both verification suites can check it without a browser.
 */
object PageMask {

    /**
     * Injected into the site page. Keep it dependency-free and defensive: it runs on
     * arbitrary third-party sites and must never break them (every entry point is wrapped).
     */
    const val SCRIPT: String = """
(function () {
  try {
    if (window.__pupuMaskInstalled) return;
    window.__pupuMaskInstalled = true;
    function isSensitive(el) {
      if (!el || String(el.tagName || '').toLowerCase() !== 'input') return false;
      var type = String(el.type || '').toLowerCase();
      var ac = String(el.getAttribute('autocomplete') || '').toLowerCase();
      return type === 'password' || ac.indexOf('cc-') === 0 || ac.indexOf('payment-') === 0;
    }
    function collect() {
      var vw = window.innerWidth || 0;
      var vh = window.innerHeight || 0;
      var out = [];
      var nodes = document.querySelectorAll('input');
      for (var i = 0; i < nodes.length; i++) {
        var el = nodes[i];
        if (!isSensitive(el)) continue;
        var r = el.getBoundingClientRect();
        if (!(r.width > 0 && r.height > 0)) continue;
        if (r.right < 0 || r.bottom < 0 || r.left > vw || r.top > vh) continue;
        var cs = window.getComputedStyle(el);
        if (cs.visibility === 'hidden' || cs.display === 'none') continue;
        out.push([Math.round(r.left), Math.round(r.top), Math.round(r.width), Math.round(r.height)]);
      }
      return JSON.stringify({ rects: out, vw: vw, vh: vh });
    }
    function push() {
      try {
        var payload = collect();
        if (typeof cefQuery === 'function') {
          cefQuery({ request: 'M:' + payload, persistent: false, onSuccess: function () {}, onFailure: function () {} });
        }
        if (window.PupuMask && typeof window.PupuMask.push === 'function') window.PupuMask.push(payload);
      } catch (e) {}
    }
    var pending = false;
    function schedule() {
      if (pending) return;
      pending = true;
      setTimeout(function () { pending = false; push(); }, 50);
    }
    window.__pupuMaskPush = push;
    var events = ['focusin', 'focusout', 'input', 'scroll', 'resize', 'load'];
    for (var i = 0; i < events.length; i++) window.addEventListener(events[i], schedule, true);
    try {
      if (window.MutationObserver && document.documentElement) {
        new MutationObserver(schedule).observe(document.documentElement, {
          subtree: true, childList: true, attributes: true,
          attributeFilter: ['style', 'class', 'type', 'autocomplete']
        });
      }
    } catch (e) {}
    setInterval(push, 500);
    push();
  } catch (e) {}
})();
"""

    /**
     * Parses one pushed payload (`{"rects":[[x,y,w,h],…],"vw":…,"vh":…}`); null on anything
     * malformed — a broken push must never crash the capture loop.
     */
    fun parse(payload: String): PageMaskState? {
        val objectValue = runCatching { Json.parseObject(payload) }.getOrNull() ?: return null
        val viewportW = (objectValue["vw"] as? Number)?.toDouble() ?: return null
        val viewportH = (objectValue["vh"] as? Number)?.toDouble() ?: return null
        val rawRects = objectValue["rects"] as? List<*> ?: return null
        val rects = rawRects.mapNotNull { entry ->
            val parts = entry as? List<*> ?: return@mapNotNull null
            if (parts.size < 4) return@mapNotNull null
            val x = (parts[0] as? Number)?.toDouble() ?: return@mapNotNull null
            val y = (parts[1] as? Number)?.toDouble() ?: return@mapNotNull null
            val w = (parts[2] as? Number)?.toDouble() ?: return@mapNotNull null
            val h = (parts[3] as? Number)?.toDouble() ?: return@mapNotNull null
            PageMaskRect(x, y, w, h)
        }
        return PageMaskState(rects, viewportW, viewportH)
    }

    /**
     * Maps viewport coordinates onto the captured image (they normally match — the screenshot
     * is taken at logical resolution — but a HiDPI or scrollbar mismatch must scale the mask
     * instead of shifting it off the field).
     */
    fun scaled(state: PageMaskState, imageWidth: Int, imageHeight: Int): List<PageMaskRect> {
        if (state.rects.isEmpty()) return emptyList()
        val scaleX = if (state.viewportW > 0) imageWidth / state.viewportW else 1.0
        val scaleY = if (state.viewportH > 0) imageHeight / state.viewportH else 1.0
        if (scaleX == 1.0 && scaleY == 1.0) return state.rects
        return state.rects.map { it.copy(x = it.x * scaleX, y = it.y * scaleY, w = it.w * scaleX, h = it.h * scaleY) }
    }
}
