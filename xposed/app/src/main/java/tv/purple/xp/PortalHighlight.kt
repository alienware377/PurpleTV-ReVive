package tv.purple.xp

import org.json.JSONArray
import org.json.JSONObject

/**
 * Highlights in Twitch's web chat (Mod View): a line that mentions you, or has a highlighted
 * word or sender, gets the colour set in the menu, matched the way [ChatHighlight] matches them on
 * the native chat. The keywords and colours are the same list, and the mention colour follows the
 * same switch.
 */
object PortalHighlight : PortalEmotes.Feature {

    private fun css(argb: Int): String =
        "rgba(${(argb shr 16) and 0xFF},${(argb shr 8) and 0xFF},${argb and 0xFF},${"%.2f".format(java.util.Locale.US, ((argb ushr 24) and 0xFF) / 255f)})"

    override fun contribute(cfg: JSONObject) {
        val hl = JSONObject()
        if (Settings.get(ChatHighlight.KEY_MENTION_ENABLED, false)) {
            val self = Settings.ctx()?.let { EmoteRepo.ownLogin(it) }.orEmpty()
            if (self.isNotBlank()) hl.put("self", self.lowercase())
            hl.put("mention", css(Settings.getInt(ChatHighlight.KEY_MENTION_COLOR, ChatHighlight.MENTION_COLOR_DEFAULT)))
        }
        val words = JSONArray()
        for (k in ChatHighlight.keywords()) {
            val t = when (k.type) {
                ChatHighlight.Type.USERNAME -> "U"; ChatHighlight.Type.SENSITIVE -> "S"; else -> "I"
            }
            words.put(JSONObject().put("t", t).put("w", k.word).put("c", css(k.color)))
        }
        hl.put("words", words)
        cfg.put("hl", hl)
    }

    override val script = """
(function () {
  var E = window.__ptvEmotes;
  if (!E || E.hl) return;
  E.hl = true;
  var W = '[\\p{L}\\p{N}_]', rules = null;
  function esc(s) { return s.replace(/[.*+?^|()\[\]{}\\\/-]/g, '\\$&').replace(/[$]/g, '\\$&'); }
  function build() {
    var c = E.cfg.hl || {}, words = c.words || [], users = {}, exact = {}, any = {}, phrases = [], n = 0, i;
    for (i = 0; i < words.length; i++) {
      var w = (words[i].w || '').trim(), t = words[i].t, col = words[i].c;
      if (!w) continue;
      n++;
      if (t === 'U') { if (!users[w.toLowerCase()]) users[w.toLowerCase()] = col; }
      else if (/\s/.test(w)) {
        try {
          phrases.push([new RegExp('(?<!' + W + ')' + w.split(/\s+/).map(esc).join('\\s+') + '(?!' + W + ')', t === 'S' ? 'u' : 'iu'), col]);
        } catch (e) {}
      }
      else if (t === 'S') { if (!exact[w]) exact[w] = col; }
      else if (!any[w.toLowerCase()]) any[w.toLowerCase()] = col;
    }
    var mention = null;
    if (c.self && c.mention) {
      try { mention = [new RegExp('(?<!' + W + ')@?' + esc(c.self) + '(?!' + W + ')', 'iu'), c.mention]; } catch (e) {}
    }
    rules = (n || mention) ? { users: users, exact: exact, any: any, phrases: phrases, mention: mention } : null;
  }
  function color(line) {
    if (!rules) return null;
    var text = E.textOf(line, true), i;
    if (rules.mention && rules.mention[0].test(text)) return rules.mention[1];
    var u = rules.users[E.userOf(line)];
    if (u) return u;
    var raws = text.split(/\s+/);
    for (i = 0; i < raws.length; i++) {
      var raw = raws[i];
      if (!raw) continue;
      var bare = raw.replace(/^[^\p{L}\p{N}_]+|[^\p{L}\p{N}_]+${'$'}/gu, '');
      var tries = bare && bare !== raw ? [raw, bare] : [raw];
      for (var j = 0; j < tries.length; j++) {
        if (rules.exact[tries[j]]) return rules.exact[tries[j]];
        if (rules.any[tries[j].toLowerCase()]) return rules.any[tries[j].toLowerCase()];
      }
    }
    for (i = 0; i < rules.phrases.length; i++) if (rules.phrases[i][0].test(text)) return rules.phrases[i][1];
    return null;
  }
  function paint(line) {
    var c = color(line);
    if (c) {
      if (line.__ptvHl === undefined) line.__ptvHlBg = line.style.background;
      line.__ptvHl = c;
      line.style.background = c;
    } else if (line.__ptvHl !== undefined) {
      line.style.background = line.__ptvHlBg || '';
      line.__ptvHl = undefined;
    }
  }
  E.listeners.push(build);
  E.onLine(paint);
  build();
})();
"""
}
