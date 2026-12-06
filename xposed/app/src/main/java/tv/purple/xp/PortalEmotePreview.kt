package tv.purple.xp

import org.json.JSONArray
import org.json.JSONObject

/**
 * Tapping a 7TV, BTTV or FFZ emote in Twitch's web chat (Mod View) opens the same card as in the
 * native chat: the emote large, its name, which service it is from and whether it is a global or
 * this channel's own emote, and who uploaded it. Twitch's own emotes keep opening Twitch's card.
 * The emote's page link of the native card is left out: a link opened from the page would take
 * over the whole Mod View screen.
 */
object PortalEmotePreview : PortalEmotes.Feature {

    override fun contribute(cfg: JSONObject) {
        val tip = JSONObject()
        val pending = EmoteRepo.channelPending()
        for (n in EmoteRepo.map.keys) {
            if (!EmoteRepo.enabled(n) || (pending && n in EmoteRepo.chNames)) continue
            val (svc, by, global) = EmoteRepo.infoOf(n) ?: continue
            tip.put(n, JSONArray().put(svc).put(by.orEmpty()).put(global))
        }
        cfg.put("tip", tip)
    }

    override val script = """
(function () {
  var E = window.__ptvEmotes;
  if (!E || E.tip) return;
  E.tip = true;
  var card = null;
  function close() { if (card && card.parentNode) card.parentNode.removeChild(card); card = null; }
  function line(text, size, color, pad) {
    var d = document.createElement('div');
    d.textContent = text;
    d.style.cssText = 'font-size:' + size + 'px;color:' + color + ';padding-top:' + pad + 'px';
    return d;
  }
  function open(name, url) {
    close();
    var info = (E.cfg.tip || {})[name];
    card = document.createElement('div');
    card.style.cssText = 'position:fixed;left:0;top:0;right:0;bottom:0;z-index:2147483647;background:rgba(0,0,0,.5);' +
      'display:flex;align-items:center;justify-content:center;font-family:sans-serif';
    var box = document.createElement('div');
    box.style.cssText = 'background:#1f1925;border-radius:16px;padding:20px;text-align:center;max-width:80%';
    var im = document.createElement('img');
    im.src = url; im.alt = name;
    im.style.cssText = 'height:140px;max-width:100%;object-fit:contain';
    box.appendChild(im);
    box.appendChild(line(name, 16, '#fff', 10));
    if (info) {
      box.appendChild(line(info[0] + (info[2] ? ' global emote' : ' channel emote'), 13, '#bf94ff', 6));
      if (info[1]) box.appendChild(line('Uploaded by ' + info[1], 13, '#adadb8', 2));
    }
    card.appendChild(box);
    card.addEventListener('click', close);
    document.body.appendChild(card);
  }
  document.addEventListener('click', function (e) {
    var t = e.target;
    if (!t || t.tagName !== 'IMG' || !t.closest || !t.closest('.ptv-emote-line')) return;
    e.preventDefault(); e.stopPropagation();
    open(t.alt, t.src);
  }, true);
})();
"""
}
