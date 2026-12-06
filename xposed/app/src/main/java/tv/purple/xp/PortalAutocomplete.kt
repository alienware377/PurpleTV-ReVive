package tv.purple.xp

import org.json.JSONArray
import org.json.JSONObject

/**
 * Emote autocomplete in the message box of Twitch's web chat (Mod View), working like the native
 * one in [EmoteAutocomplete]: a word of two letters or more at the cursor is matched anywhere in
 * the names of 7TV, BTTV and FFZ emotes and, when switched on, your own Twitch emotes. Pinned
 * emotes come first, then third-party ones, then channel emotes, then every other Twitch emote;
 * within each, names that start with the word before names that only contain it. A tap puts the
 * name and a space in place of the word.
 *
 * The page does the matching itself, from the lists sent with the emote set ([contribute]).
 */
object PortalAutocomplete : PortalEmotes.Feature {

    override fun contribute(cfg: JSONObject) {
        val on = Settings.get(Settings.KEY_AUTOCOMPLETE)
        val ac = JSONObject()
            .put("on", on)
            .put("vertical", Settings.get(EmoteAutocomplete.KEY_VERTICAL, true))
            .put("timeout", Settings.getInt(EmoteAutocomplete.KEY_TIMEOUT, EmoteAutocomplete.TIMEOUT_DEFAULT).coerceIn(2, 30))
        if (on) {
            val pins = JSONArray()
            for (n in Pins.all()) pins.put(n)
            ac.put("pins", pins)
            if (Settings.get(Settings.KEY_SRC_TWITCH)) {
                val tw = JSONObject()
                val own = JSONArray()
                for ((n, u) in EmoteRepo.twitch) {
                    tw.put(n, u)
                    if (EmoteRepo.isChannelOwned(n)) own.put(n)
                }
                ac.put("tw", tw).put("own", own)
            }
        }
        cfg.put("ac", ac)
    }

    override val script = """
(function () {
  var E = window.__ptvEmotes;
  if (!E || E.ac) return;
  E.ac = true;
  var ED = '[data-a-target="chat-input"],.chat-wysiwyg-input__editor';
  var idx = [], box = null, timer = 0, MAX = 30;
  function active() {
    var a = document.activeElement;
    return a && a.matches && a.matches(ED) ? a : null;
  }
  function isText(ed) { return ed.tagName === 'TEXTAREA' || ed.tagName === 'INPUT'; }
  function build() {
    var c = E.cfg.ac || {}, pins = {}, out = [], n, i;
    var p = c.pins || [];
    for (i = 0; i < p.length; i++) pins[p[i]] = 1;
    for (n in E.raw) out.push({ n: n, l: n.toLowerCase(), u: E.raw[n], g: pins[n] ? 0 : 1, pin: !!pins[n] });
    var own = {}, o = c.own || [];
    for (i = 0; i < o.length; i++) own[o[i]] = 1;
    var tw = c.tw || {};
    for (n in tw) if (!E.raw[n]) out.push({ n: n, l: n.toLowerCase(), u: tw[n], g: pins[n] ? 0 : (own[n] ? 2 : 3), pin: !!pins[n] });
    idx = out;
  }
  function word() {
    var ed = active();
    if (!ed) return null;
    var t, c, a, b, n = null, base = 0;
    if (isText(ed)) {
      t = ed.value; c = ed.selectionStart;
      if (c == null || c !== ed.selectionEnd) return null;
    } else {
      var s = window.getSelection();
      if (!s || !s.rangeCount || !s.isCollapsed) return null;
      n = s.anchorNode;
      if (!n || n.nodeType !== 3 || !ed.contains(n)) return null;
      t = n.data; c = s.anchorOffset;
      var rg = document.createRange();
      rg.setStart(ed, 0); rg.setEnd(n, 0);
      base = rg.toString().length;
    }
    a = c; b = c;
    while (a > 0 && !/\s/.test(t.charAt(a - 1))) a--;
    while (b < t.length && !/\s/.test(t.charAt(b))) b++;
    return { w: t.slice(a, b), n: n, a: a, b: b, c: c, abs: base + a, ed: ed };
  }
  function suggest(w) {
    var p = w.toLowerCase(), r = [], i;
    for (i = 0; i < idx.length; i++) if (idx[i].l.indexOf(p) >= 0) { idx[i].s = idx[i].l.indexOf(p) === 0 ? 0 : 1; r.push(idx[i]); }
    r.sort(function (x, y) {
      return (x.g - y.g) || (x.s - y.s) || (x.l < y.l ? -1 : x.l > y.l ? 1 : 0) || (x.n < y.n ? -1 : x.n > y.n ? 1 : 0);
    });
    return r.slice(0, MAX);
  }
  function hide() {
    clearTimeout(timer);
    if (box && box.parentNode) box.parentNode.removeChild(box);
    box = null;
  }
  function putText(ed, a, b, text) {
    ed.focus();
    ed.setSelectionRange(a, b);
    var before = ed.value;
    if (!document.execCommand('insertText', false, text) || ed.value === before) {
      var set = Object.getOwnPropertyDescriptor(Object.getPrototypeOf(ed), 'value').set;
      set.call(ed, before.slice(0, a) + text + before.slice(b));
      ed.setSelectionRange(a + text.length, a + text.length);
      ed.dispatchEvent(new Event('input', { bubbles: true }));
    }
  }
  // The page's rich message box is a Slate editor. Edits made through its own methods are the ones
  // it accepts: moving the DOM selection under it, or sending it synthetic input events, makes it
  // throw and fall back to a plain text box.
  function slateOf(ed) {
    var key = Object.keys(ed).filter(function (x) { return x.indexOf('__reactFiber') === 0; })[0];
    var f = key && ed[key];
    for (var d = 0; f && d < 80; d++, f = f.return) {
      var p = f.memoizedProps;
      if (p && p.editor && typeof p.editor.insertText === 'function') return p.editor;
    }
    return null;
  }
  function pick(w, name) {
    var ed = w.ed, text = name + ' ';
    if (!ed.isConnected) {
      // The page replaced its rich editor with a plain text box meanwhile.
      var cur = document.querySelector(ED);
      if (!cur || !isText(cur)) return;
      var j = cur.value.indexOf(w.w, w.abs);
      if (j < 0) j = cur.value.lastIndexOf(w.w);
      if (j >= 0) putText(cur, j, j + w.w.length, text);
    } else if (isText(ed)) {
      putText(ed, w.a, w.b, text);
    } else {
      ed.focus();
      var sl = slateOf(ed), i;
      if (sl) {
        for (i = w.b - w.c; i > 0; i--) sl.deleteForward('character');
        for (i = w.c - w.a; i > 0; i--) sl.deleteBackward('character');
        sl.insertText(text);
      } else {
        for (i = w.b - w.c; i > 0; i--) document.execCommand('forwardDelete');
        for (i = w.c - w.a; i > 0; i--) document.execCommand('delete');
        document.execCommand('insertText', false, text);
      }
    }
    hide();
  }
  function show(list, w) {
    var c = E.cfg.ac, vert = c.vertical !== false;
    hide();
    box = document.createElement('div');
    box.id = 'ptv-ac';
    var ed = w.ed, rc = (ed.closest('.chat-wysiwyg-input') || ed).getBoundingClientRect();
    box.style.cssText = 'position:fixed;z-index:2147483647;background:#1f1925;color:#fff;font:13px sans-serif;' +
      'left:' + rc.left + 'px;width:' + rc.width + 'px;bottom:' + (window.innerHeight - rc.top + 6) + 'px;' +
      (vert ? 'max-height:220px;overflow-y:auto;' : 'overflow-x:auto;white-space:nowrap;');
    for (var i = 0; i < list.length; i++) (function (e) {
      var row = document.createElement('div');
      row.style.cssText = vert ? 'display:flex;align-items:center;padding:3px 8px;' : 'display:inline-flex;align-items:center;padding:3px 8px;';
      var im = document.createElement('img');
      im.src = e.u; im.style.cssText = 'height:26px;max-width:80px;margin-right:6px';
      row.appendChild(im);
      if (e.pin) { var pn = document.createElement('span'); pn.textContent = '📌'; pn.style.cssText = 'font-size:10px;margin-right:3px'; row.appendChild(pn); }
      var nm = document.createElement('span');
      nm.textContent = e.n;
      row.appendChild(nm);
      row.addEventListener('mousedown', function (ev) { ev.preventDefault(); });
      row.addEventListener('click', function () { pick(w, e.n); });
      box.appendChild(row);
    })(list[i]);
    document.body.appendChild(box);
    timer = setTimeout(hide, (c.timeout || 12) * 1000);
  }
  function refresh() {
    var c = E.cfg.ac;
    if (!c || !c.on) { hide(); return; }
    var w = word();
    if (!w || w.w.length < 2) { hide(); return; }
    var l = suggest(w.w);
    if (!l.length) { hide(); return; }
    show(l, w);
  }
  var pending = 0;
  function soon() { clearTimeout(pending); pending = setTimeout(refresh, 0); }
  document.addEventListener('input', function (e) { var ed = active(); if (ed && ed.contains(e.target)) soon(); }, true);
  document.addEventListener('selectionchange', function () { if (active()) soon(); });
  document.addEventListener('focusout', function (e) { if (e.target.matches && e.target.matches(ED)) setTimeout(hide, 200); }, true);
  E.listeners.push(function () { build(); });
  build();
})();
"""
}
