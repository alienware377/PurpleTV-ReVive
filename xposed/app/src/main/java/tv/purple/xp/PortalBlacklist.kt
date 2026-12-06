package tv.purple.xp

import org.json.JSONArray
import org.json.JSONObject

/**
 * The chat blacklist in Twitch's web chat (Mod View): lines from a listed user, or holding a listed
 * word, phrase, emote or link, are hidden, matched the way [Blacklist] matches them on the native
 * chat. The terms are the same list, so editing it in the PurpleTV menu changes this chat too.
 */
object PortalBlacklist : PortalEmotes.Feature {

    override fun contribute(cfg: JSONObject) {
        val terms = JSONArray()
        for (t in Blacklist.terms()) terms.put(JSONObject().put("t", t.type.code).put("w", t.word))
        cfg.put("bl", terms)
    }

    override val script = """
(function () {
  var E = window.__ptvEmotes;
  if (!E || E.bl) return;
  E.bl = true;
  var SPLIT = /[\s,.!?-]+/, rules = null;
  function esc(s) { return s.replace(/[.*+?^|()\[\]{}\\\/-]/g, '\\$&').replace(/[$]/g, '\\$&'); }
  function phrase(list, ic) {
    list = list.filter(function (w) { return w.split(SPLIT).some(function (x) { return x; }); });
    if (!list.length) return null;
    try {
      return new RegExp('(?<![\\p{L}\\p{N}_])(?:' + list.map(esc).join('|') + ')(?![\\p{L}\\p{N}_])', ic ? 'iu' : 'u');
    } catch (e) { return null; }
  }
  function build() {
    var terms = E.cfg.bl || [], users = {}, exact = {}, any = {}, sens = [], ins = [], n = 0;
    for (var i = 0; i < terms.length; i++) {
      var w = terms[i].w, t = terms[i].t;
      if (!w || !w.trim()) continue;
      n++;
      if (t === 'U') users[w.trim().toLowerCase()] = 1;
      else if (SPLIT.test(w)) (t === 'S' ? sens : ins).push(w);
      else if (t === 'S') exact[w] = 1;
      else any[w.toLowerCase()] = 1;
    }
    rules = n ? { users: users, exact: exact, any: any, phrases: [phrase(sens, false), phrase(ins, true)].filter(Boolean) } : null;
  }
  function hit(line) {
    if (!rules) return false;
    if (rules.users[E.userOf(line)]) return true;
    var text = E.textOf(line), parts = text.split(SPLIT), i;
    for (i = 0; i < parts.length; i++) {
      var w = parts[i];
      if (w && (rules.exact[w] || rules.any[w.toLowerCase()])) return true;
    }
    for (i = 0; i < rules.phrases.length; i++) if (rules.phrases[i].test(text)) return true;
    return false;
  }
  function check(line) {
    var h = hit(line);
    if (h && !line.__ptvBl) { line.__ptvBl = 1; line.__ptvBlDisp = line.style.display; line.style.display = 'none'; }
    else if (!h && line.__ptvBl) { line.__ptvBl = 0; line.style.display = line.__ptvBlDisp || ''; }
  }
  E.listeners.push(build);
  E.onLine(check);
  build();
})();
"""
}
