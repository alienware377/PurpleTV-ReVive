package tv.purple.xp

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.Drawable
import de.robv.android.xposed.XC_MethodHook
import de.robv.android.xposed.XposedHelpers
import de.robv.android.xposed.callbacks.XC_LoadPackage.LoadPackageParam
import java.lang.ref.WeakReference

/**
 * Twitch emotes in chat that flick through other emotes from the chat.
 *
 * Each Twitch emote in a line is a holder drawable whose picture Glide loads in. Glide owns that
 * picture's memory and puts it back in its pool once it thinks nobody uses it, then decodes the
 * next emotes (often the frames of animated ones) into it. Twitch's holder keeps drawing it, so
 * the emote shows every picture decoded there after it, until the row is drawn again from scratch.
 *
 * The fix: a still emote gets its own copy the moment it loads, so the holder never draws memory
 * Glide can hand out again. Lines showing the same picture share one copy. An animated emote
 * cannot be copied that way; it gets a copy of its current frame when Glide lets go of the load,
 * before the memory is handed back, and stays on that frame until the row is shown again.
 */
object StaleEmoteFix {

    // Glide target that fills the emote holder, and the holder's picture field.
    // Glide's callbacks keep their names in 31.7.0 and are shortened in 31.1.2.
    private val TARGET: String get() = TwitchVersion.pick("o8j", "wkj")
    private val READY: String get() = TwitchVersion.pick("f", "onResourceReady")
    private val CLEARED: String get() = TwitchVersion.pick("g", "onLoadCleared")
    private val HOLDER_FIELD: String get() = TwitchVersion.pick("e", "b")
    private const val PICTURE_FIELD = "d"

    /** A picture that is ours alone, never Glide's. */
    private class Own(b: Bitmap) : BitmapDrawable(null as android.content.res.Resources?, b)

    private const val URL_FIELD = "a"

    /** Emote url and drawn size -> our one copy of it, held by the lines that show it. Main thread only. */
    private val shared = HashMap<String, WeakReference<Bitmap>>()
    private var sweepAt = 0

    private fun shrink(src: Bitmap, w: Int, h: Int): Bitmap? {
        if (sweepAt++ % 200 == 0) shared.values.removeAll { it.get() == null }
        val soft = if (src.config == Bitmap.Config.HARDWARE) src.copy(Bitmap.Config.ARGB_8888, false) ?: return null else src
        if (w == soft.width && h == soft.height) return if (soft === src) src.copy(Bitmap.Config.ARGB_8888, false) else soft
        val out = Bitmap.createScaledBitmap(soft, w, h, true)
        if (soft !== src && out !== soft) soft.recycle()
        return if (out === src) src.copy(Bitmap.Config.ARGB_8888, false) else out
    }

    @Volatile private var readyCopies = 0
    @Volatile private var clearCopies = 0

    fun install(lp: LoadPackageParam) {
        val name = TARGET
        val cls = Names.cls(lp, name) ?: return
        val ready = cls.declaredMethods.firstOrNull { it.name == READY && it.parameterTypes.size == 2 && it.parameterTypes[0] == Any::class.java }
        if (ready != null) {
            de.robv.android.xposed.XposedBridge.hookMethod(ready, object : XC_MethodHook() {
                override fun afterHookedMethod(param: MethodHookParam) {
                    runCatching { onReady(param.thisObject) }.onFailure { log("stale emotes: $it") }
                }
            })
        } else log("stale emotes: no $name.$READY")
        XposedHelpers.findAndHookMethod(cls, CLEARED, Drawable::class.java, object : XC_MethodHook() {
            override fun beforeHookedMethod(param: MethodHookParam) {
                runCatching { onCleared(param.thisObject) }.onFailure { log("stale emotes: $it") }
            }
        })
        log("stale emotes: hooked $name.$READY and $name.$CLEARED")
    }

    private fun holderOf(target: Any): Drawable? = XposedHelpers.getObjectField(target, HOLDER_FIELD) as? Drawable

    private fun onReady(target: Any) {
        val holder = holderOf(target) ?: return
        val pic = XposedHelpers.getObjectField(holder, PICTURE_FIELD) as? Drawable ?: return
        if (pic is Own || pic.javaClass != BitmapDrawable::class.java) return
        val src = (pic as BitmapDrawable).bitmap ?: return
        if (src.isRecycled) return
        // Drawn at its bounds, so keep it at that size: Glide hands over much larger pictures.
        val bw = pic.bounds.width().takeIf { it > 0 } ?: src.width
        val bh = pic.bounds.height().takeIf { it > 0 } ?: src.height
        val w = minOf(bw, src.width)
        val h = minOf(bh, src.height)
        val url = XposedHelpers.getObjectField(holder, URL_FIELD) as? String ?: return
        val key = "$url|$w|$h"
        val copy = shared[key]?.get()?.takeIf { !it.isRecycled }
            ?: shrink(src, w, h)?.also { shared[key] = WeakReference(it) } ?: return
        val out = Own(copy)
        out.bounds = pic.bounds
        out.paint.isFilterBitmap = true
        XposedHelpers.setObjectField(holder, PICTURE_FIELD, out)
        readyCopies++
        if (readyCopies <= 3 || readyCopies % 500 == 0) log("stale emotes: own copy on load x$readyCopies")
    }

    private fun onCleared(target: Any) {
        val holder = holderOf(target) ?: return
        val pic = XposedHelpers.getObjectField(holder, PICTURE_FIELD) as? Drawable ?: return
        if (pic is Own) return
        val copy = snapshot(pic) ?: return
        XposedHelpers.setObjectField(holder, PICTURE_FIELD, copy)
        clearCopies++
        if (clearCopies <= 3 || clearCopies % 200 == 0) log("stale emotes: kept frame on clear x$clearCopies")
    }

    /** A picture of [d] as it looks now, in memory nobody else will reuse. */
    private fun snapshot(d: Drawable): Drawable? {
        val b = d.bounds
        if (d is BitmapDrawable && d.javaClass == BitmapDrawable::class.java) {
            val src = d.bitmap ?: return null
            if (src.isRecycled) return null
            val out = Own(src.copy(src.config ?: Bitmap.Config.ARGB_8888, false) ?: return null)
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
        val out = Own(bmp)
        out.bounds = b
        return out
    }
}
