package tv.purple.xp

import android.os.Handler
import android.os.Looper
import android.webkit.WebView
import android.webkit.WebViewClient
import de.robv.android.xposed.XC_MethodHook
import de.robv.android.xposed.XposedBridge
import org.json.JSONObject
import java.lang.reflect.Method
import java.util.Collections
import java.util.WeakHashMap

/**
 * 7TV, BTTV and FFZ emotes in the chats Twitch draws in a web page.
 *
 * Mod View is a portal: the chat there is Twitch's web chat in a WebView, so the spans put on the
 * native chat lines never reach it. Once a Twitch page has loaded, a small script is run in it
 * that swaps each known emote word in a message's text for the picture, and it is given the
 * current emote list again whenever a channel's emotes publish.
 */
object PortalEmotes {

    private val hooked = HashSet<Method>()
    private val views = Collections.newSetFromMap(WeakHashMap<WebView, Boolean>())
    private val main = Handler(Looper.getMainLooper())
    @Volatile private var pushQueued = false

    fun install() {
        XposedBridge.hookAllMethods(WebView::class.java, "setWebViewClient", object : XC_MethodHook() {
            override fun afterHookedMethod(param: MethodHookParam) {
                (param.args.firstOrNull() as? WebViewClient)?.let { runCatching { hookClient(it.javaClass) } }
            }
        })
        EmoteRepo.addPickerListener { queuePush() }
        log("PE portal emote hook installed")
    }

    /** The client's own onPageFinished, or the base one when it has none. */
    private fun hookClient(cls: Class<*>) {
        var c: Class<*>? = cls
        while (c != null) {
            val m = runCatching { c!!.getDeclaredMethod("onPageFinished", WebView::class.java, String::class.java) }.getOrNull()
            if (m != null) {
                synchronized(hooked) { if (!hooked.add(m)) return }
                XposedBridge.hookMethod(m, object : XC_MethodHook() {
                    override fun afterHookedMethod(param: MethodHookParam) {
                        val view = param.args[0] as? WebView ?: return
                        runCatching { onPage(view, param.args[1] as? String) }.onFailure { log("PE page error: $it") }
                    }
                })
                return
            }
            c = c.superclass
        }
    }

    private fun onPage(view: WebView, url: String?) {
        val host = runCatching { android.net.Uri.parse(url).host }.getOrNull() ?: return
        if (host != "localhost" && host != "twitch.tv" && !host.endsWith(".twitch.tv")) return
        synchronized(views) { views.add(view) }
        log("PE page loaded on $host: emotes sent to the page")
        push(view)
        poll()
    }

    /**
     * Test aid (DEV_WEB): `--es js CODE` or `--es b64 BASE64` runs a script in the Twitch page on
     * screen and logs what it returns; `--es op debug` turns on WebView debugging until restart.
     */
    fun dev(i: android.content.Intent) {
        if (i.getStringExtra("op") == "debug") { WebView.setWebContentsDebuggingEnabled(true); log("PE dev: web debugging on"); return }
        val code = i.getStringExtra("b64")?.let { String(android.util.Base64.decode(it, android.util.Base64.DEFAULT), Charsets.UTF_8) }
            ?: i.getStringExtra("js") ?: return
        val all = synchronized(views) { views.toList() }
        val v = all.firstOrNull { it.isShown } ?: all.lastOrNull() ?: run { log("PE dev: no page"); return }
        main.post {
            v.evaluateJavascript(code) { r ->
                val out = r ?: "null"
                var n = 0
                while (n * 3000 < out.length) { log("PE dev[$n]: " + out.substring(n * 3000, minOf(out.length, (n + 1) * 3000))); n++ }
                if (out.isEmpty()) log("PE dev: empty")
            }
        }
    }

    private fun queuePush() {
        if (pushQueued) return
        pushQueued = true
        main.postDelayed({
            pushQueued = false
            val all = synchronized(views) { views.toList() }
            for (v in all) if (v.isAttachedToWindow) push(v)
        }, 600)
    }

    private fun push(view: WebView) {
        val names = JSONObject()
        val pending = EmoteRepo.channelPending()
        for ((n, u) in EmoteRepo.map) {
            if (!EmoteRepo.enabled(n)) continue
            // While a channel loads, the set still holds the previous channel's own emotes.
            if (pending && n in EmoteRepo.chNames) continue
            names.put(n, u)
        }
        val cfg = JSONObject()
        for (f in FEATURES) runCatching { f.contribute(cfg) }.onFailure { log("PE ${f.javaClass.simpleName} config error: $it") }
        val scripts = FEATURES.joinToString("\n") { it.script }
        val json = { o: JSONObject -> o.toString().replace(Char(0x2028).toString(), "").replace(Char(0x2029).toString(), "") }
        view.evaluateJavascript(SCRIPT + scripts + "\nwindow.__ptvEmotes.set(" + json(names) + "," + json(cfg) + ");", null)
        lastRev = Settings.rev
    }

    /** One chat feature in the page: its script, and the settings and data it needs from us. */
    interface Feature {
        val script: String
        fun contribute(cfg: JSONObject)
    }

    private val FEATURES: List<Feature> = listOf(PortalAutocomplete, PortalBlacklist, PortalHighlight, PortalEmotePreview)

    @Volatile private var lastRev = 0
    private var polling = false

    /** Settings changed in the menu reach the page within a couple of seconds. */
    private fun poll() {
        if (polling) return
        polling = true
        val tick = object : Runnable {
            override fun run() {
                val all = synchronized(views) { views.filter { it.isAttachedToWindow } }
                if (all.isEmpty()) { polling = false; return }
                if (Settings.rev != lastRev) for (v in all) runCatching { push(v) }
                main.postDelayed(this, 1500)
            }
        }
        main.postDelayed(tick, 1500)
    }

    /**
     * Defines window.__ptvEmotes once. The original text node stays in the page, hidden, with the
     * picture version put next to it, so the page's own renderer can keep updating the text.
     */
    private const val SCRIPT = """
(function () {
  var w = window;
  if (w.__ptvEmotes) return;
  var map = Object.create(null), ver = 0;
  var SEL = '.text-fragment,[data-a-target="chat-message-text"]', CLS = 'ptv-emote-line';
  function drop(el) {
    var n = el.__ptvNode;
    if (n && n.parentNode) n.parentNode.removeChild(n);
    if (n) el.style.display = el.__ptvDisp || '';
    el.__ptvNode = null;
  }
  function fix(el) {
    if (el.children.length) return;
    var t = el.textContent, key = ver + '|' + t;
    if (el.__ptvKey === key && (!el.__ptvNode || el.__ptvNode.parentNode)) return;
    var parts = t.split(/(\s+)/), hit = false, i;
    for (i = 0; i < parts.length; i++) if (map[parts[i]]) { hit = true; break; }
    drop(el);
    el.__ptvKey = key;
    if (!hit || !el.parentNode) return;
    var out = document.createElement('span');
    out.className = CLS;
    for (i = 0; i < parts.length; i++) {
      var p = parts[i], u = map[p];
      if (u) {
        var im = document.createElement('img');
        im.src = u; im.alt = p; im.title = p;
        im.style.cssText = 'height:28px;vertical-align:middle;margin:-5px 0';
        out.appendChild(im);
      } else out.appendChild(document.createTextNode(p));
    }
    el.__ptvDisp = el.style.display;
    el.style.display = 'none';
    el.parentNode.insertBefore(out, el.nextSibling);
    el.__ptvNode = out;
  }
  var LINE = '[data-a-target="chat-line-message"]', lineFns = [];
  function runLine(l) { for (var i = 0; i < lineFns.length; i++) try { lineFns[i](l); } catch (e) {} }
  function scan(root) {
    if (root.nodeType !== 1 || (root.classList && root.classList.contains(CLS))) return;
    if (root.matches(SEL)) fix(root);
    var l = root.querySelectorAll(SEL), i;
    for (i = 0; i < l.length; i++) fix(l[i]);
    if (root.matches(LINE)) runLine(root);
    l = root.querySelectorAll(LINE);
    for (i = 0; i < l.length; i++) runLine(l[i]);
  }
  function near(node) {
    var e = node.nodeType === 1 ? node : node.parentElement;
    return e && e.closest ? e.closest(SEL) : null;
  }
  function lineOf(node) {
    var e = node.nodeType === 1 ? node : node.parentElement;
    return e && e.closest ? e.closest(LINE) : null;
  }
  new MutationObserver(function (ms) {
    var touched = [];
    for (var i = 0; i < ms.length; i++) {
      var m = ms[i], e = near(m.target);
      if (e) fix(e);
      var ln = lineOf(m.target);
      if (ln && touched.indexOf(ln) < 0) touched.push(ln);
      for (var j = 0; j < m.addedNodes.length; j++) scan(m.addedNodes[j]);
      for (var k = 0; k < m.removedNodes.length; k++) {
        var r = m.removedNodes[k];
        if (r.nodeType === 1 && r.__ptvNode && r.__ptvNode.parentNode) r.__ptvNode.parentNode.removeChild(r.__ptvNode);
      }
    }
    for (var t = 0; t < touched.length; t++) runLine(touched[t]);
  }).observe(document.documentElement, { childList: true, subtree: true, characterData: true });
  w.__ptvEmotes = {
    raw: {}, cfg: {}, listeners: [],
    onLine: function (fn) { lineFns.push(fn); },
    userOf: function (l) { return (l.getAttribute('data-a-user') || '').toLowerCase(); },
    textOf: function (l, noEmotes) {
      var out = [], n, body = l.querySelector('[data-a-target="chat-line-message-body"]') || l;
      var tw = document.createTreeWalker(body, NodeFilter.SHOW_TEXT | NodeFilter.SHOW_ELEMENT, null);
      while ((n = tw.nextNode())) {
        if (n.nodeType === 3) { if (!(n.parentElement && n.parentElement.closest('.' + CLS))) out.push(n.data); }
        else if (!noEmotes && n.tagName === 'IMG' && !n.closest('.' + CLS) && n.alt) out.push(' ' + n.alt + ' ');
      }
      return out.join(' ');
    },
    set: function (m, c) {
      map = Object.create(null);
      for (var k in m) map[k] = m[k];
      this.raw = m; this.cfg = c || {};
      ver++;
      scan(document.documentElement);
      for (var i = 0; i < this.listeners.length; i++) try { this.listeners[i](); } catch (e) {}
      var all = document.querySelectorAll(LINE);
      for (i = 0; i < all.length; i++) runLine(all[i]);
    }
  };
})();
"""
}
