package tv.purple.xp

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.Drawable
import de.robv.android.xposed.XC_MethodHook
import de.robv.android.xposed.XposedHelpers
import de.robv.android.xposed.callbacks.XC_LoadPackage.LoadPackageParam

/**
 * Twitch emotes in chat that flick through other emotes from the chat.
 *
 * Each Twitch emote in a line is a holder drawable whose picture Glide loads in. When Glide lets
 * go of that load (memory pressure, the screen going away), Twitch's target leaves the picture in
 * the holder and keeps drawing it, while Glide puts its memory back in the pool and decodes the
 * next emote of the same size into it. The holder then shows every emote decoded after it, until
 * the row is drawn again from scratch.
 *
 * The fix: at the moment the load is let go, before the memory is handed back, the holder gets
 * its own copy of what it was showing. An animated emote stays on its current frame until the row
 * is shown again, which loads it fresh.
 */
object StaleEmoteFix {

    // Glide target that fills the emote holder, and the holder's picture field.
    // Glide's onLoadCleared keeps its name in 31.7.0 and is shortened to g in 31.1.2.
    private val TARGET: String get() = TwitchVersion.pick("o8j", "wkj")
    private val CLEARED: String get() = TwitchVersion.pick("g", "onLoadCleared")
    private val HOLDER_FIELD: String get() = TwitchVersion.pick("e", "b")
    private const val PICTURE_FIELD = "d"

    @Volatile private var saved = 0

    fun install(lp: LoadPackageParam) {
        val name = TARGET
        val cls = Names.cls(lp, name) ?: return
        XposedHelpers.findAndHookMethod(cls, CLEARED, Drawable::class.java, object : XC_MethodHook() {
            override fun beforeHookedMethod(param: MethodHookParam) {
                runCatching { keep(param.thisObject) }.onFailure { log("stale emotes: $it") }
            }
        })
        log("stale emotes: hooked $name.$CLEARED")
    }

    private fun keep(target: Any) {
        val holder = XposedHelpers.getObjectField(target, HOLDER_FIELD) as? Drawable ?: return
        val pic = XposedHelpers.getObjectField(holder, PICTURE_FIELD) as? Drawable ?: return
        val copy = snapshot(pic) ?: return
        XposedHelpers.setObjectField(holder, PICTURE_FIELD, copy)
        saved++
        if (saved <= 5 || saved % 50 == 0) log("stale emotes: kept own copy x$saved")
    }

    /** A picture of [d] as it looks now, in memory nobody else will reuse. */
    private fun snapshot(d: Drawable): Drawable? {
        val b = d.bounds
        if (d is BitmapDrawable && d.javaClass == BitmapDrawable::class.java) {
            val src = d.bitmap ?: return null
            if (src.isRecycled) return null
            val out = BitmapDrawable(null as android.content.res.Resources?, src.copy(src.config ?: Bitmap.Config.ARGB_8888, false))
            out.bounds = b
            out.paint.isFilterBitmap = true
            return out
        }
        val w = b.width().takeIf { it > 0 } ?: d.intrinsicWidth
        val h = b.height().takeIf { it > 0 } ?: d.intrinsicHeight
        if (w <= 0 || h <= 0) return null
        val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val c = Canvas(bmp)
        c.translate(-b.left.toFloat(), -b.top.toFloat())
        d.draw(c)
        val out = BitmapDrawable(null as android.content.res.Resources?, bmp)
        out.bounds = b
        return out
    }
}
