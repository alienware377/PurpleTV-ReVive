package tv.purple.xp

import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.drawable.Drawable
import android.text.style.ImageSpan

/**
 * A picture centred on the line's text, sized and placed exactly like the span Twitch uses for its
 * own chat emotes and badges, so ours sit level with theirs. The picture keeps its own bounds. A
 * plain ImageSpan with baseline alignment stands the picture on the baseline, which draws it
 * higher than Twitch's. ImageSpan's own centring needs API 29.
 */
open class CenteredImageSpan(d: Drawable) : ImageSpan(d) {

    override fun getSize(paint: Paint, text: CharSequence?, start: Int, end: Int, fm: Paint.FontMetricsInt?): Int {
        val b = drawable.bounds
        if (fm != null) {
            val p = paint.fontMetricsInt
            val centre = (p.descent - p.ascent) / 2 + p.ascent
            val half = (b.bottom - b.top) / 2
            fm.ascent = centre - half
            fm.top = fm.ascent
            fm.descent = centre + half
            fm.bottom = fm.descent
        }
        return b.right
    }

    override fun draw(canvas: Canvas, text: CharSequence?, start: Int, end: Int, x: Float,
                      top: Int, y: Int, bottom: Int, paint: Paint) {
        val d = drawable
        val p = paint.fontMetricsInt
        val b = d.bounds
        canvas.save()
        canvas.translate(x, (y + p.descent - (p.descent - p.ascent) / 2 - (b.bottom - b.top) / 2).toFloat())
        d.draw(canvas)
        canvas.restore()
    }
}
