package tv.purple.xp

import android.content.Context
import android.graphics.Canvas
import android.graphics.ColorFilter
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.graphics.drawable.Drawable
import android.os.SystemClock
import android.text.Layout
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.PopupWindow
import android.widget.TextView
import de.robv.android.xposed.XC_MethodHook
import de.robv.android.xposed.XposedBridge
import de.robv.android.xposed.XposedHelpers
import java.lang.ref.WeakReference
import java.util.Locale

/**
 * A Translate row in the menu Twitch shows on a long press on a chat line (Reply, Copy), for a
 * line the automatic translation left alone. Once a line has a translation, the row reads "Wrong
 * language?" instead and lets you say which language the line is in, then translates it again.
 *
 * The menu is a PopupWindow Twitch fills itself. A long press on a chat row is remembered, and a
 * popup shown right after it, made of rows with a text in each, gets one more row built like its
 * last one.
 */
object ChatLineMenu {

    /** A popup this long after the long press still belongs to it. */
    private const val PRESS_MS = 2_000L
    private const val TAG = "ptv_translate_row"

    private var pressed: WeakReference<TextView>? = null
    private var pressedAt = 0L

    fun install() {
        XposedBridge.hookAllMethods(View::class.java, "performLongClick", object : XC_MethodHook() {
            override fun beforeHookedMethod(param: MethodHookParam) {
                runCatching { onLongPress(param.thisObject as View) }
            }
        })
        val show = object : XC_MethodHook() {
            override fun beforeHookedMethod(param: MethodHookParam) {
                runCatching { onShow(param) }.onFailure { log("CM menu: $it") }
            }
        }
        // Every form: a call from one form to another inside the framework may not reach a hook.
        val n = XposedBridge.hookAllMethods(PopupWindow::class.java, "showAsDropDown", show).size +
            XposedBridge.hookAllMethods(PopupWindow::class.java, "showAtLocation", show).size
        log("CM long-press menu hooks: $n")
    }

    private fun chatIds(ctx: Context): List<Int> =
        listOf("chat_message_item", "chat_message").map { Res.id(ctx, it) }.filter { it != 0 }

    private fun onLongPress(v: View) {
        val ids = chatIds(v.context)
        if (ids.isEmpty()) return
        val tv = (v as? TextView)?.takeIf { it.id in ids } ?: findChatText(v, ids, 3) ?: return
        pressed = WeakReference(tv)
        pressedAt = SystemClock.uptimeMillis()
    }

    private fun findChatText(v: View, ids: List<Int>, depth: Int): TextView? {
        if (v is TextView && v.id in ids) return v
        if (v !is ViewGroup || depth == 0) return null
        for (i in 0 until v.childCount) findChatText(v.getChildAt(i), ids, depth - 1)?.let { return it }
        return null
    }

    private fun onShow(param: XC_MethodHook.MethodHookParam) {
        // Twitch hangs the menu on the chat row it was opened from; with no row, a long press on one just before.
        val anchor = param.args.getOrNull(0) as? View
        val ids = anchor?.let { chatIds(it.context) }.orEmpty()
        val tv = anchor?.takeIf { ids.isNotEmpty() }?.let { findChatText(it, ids, 3) }
            ?: pressed?.get()?.takeIf { SystemClock.uptimeMillis() - pressedAt <= PRESS_MS }
            ?: return
        pressedAt = 0L
        val pw = param.thisObject as PopupWindow
        val content = pw.contentView ?: return
        // Twitch keeps the menu and shows it again for the next line: the row made last time goes.
        content.findViewWithTag<View>(TAG)?.let { old ->
            (old.parent as? ViewGroup)?.removeView(old)
            if (pw.height > 0) pw.height = pw.height - old.height
        }
        val rows = rowsOf(content) ?: return log("CM menu without rows")
        val line = ChatTranslate.lineFor(tv) ?: return log("CM chat line not known")
        val label = if (ChatTranslate.isTranslated(line, tv)) "Wrong language?" else "Translate"
        val row = rowLike(rows.getChildAt(rows.childCount - 1), I18n.t(label)) {
            pw.dismiss()
            if (ChatTranslate.isTranslated(line, tv)) askLanguage(tv, line) else translate(tv, line, null)
        } ?: return
        row.tag = TAG
        rows.addView(row)
        // A menu placed by hand above the line grows upwards by the new row, so it stays on screen.
        row.measure(View.MeasureSpec.makeMeasureSpec(4096, View.MeasureSpec.AT_MOST), View.MeasureSpec.UNSPECIFIED)
        if (pw.height > 0) pw.height = pw.height + row.measuredHeight
        // A menu sized for Twitch's own words widens to fit a longer one ("Wrong language?").
        if (pw.width > 0) {
            content.measure(View.MeasureSpec.UNSPECIFIED, View.MeasureSpec.UNSPECIFIED)
            if (content.measuredWidth > pw.width) pw.width = content.measuredWidth
        }
        if (param.method.name == "showAtLocation" && param.args.size == 4 && param.args[0] is View) {
            val gravity = param.args[1] as Int
            if (gravity and Gravity.VERTICAL_GRAVITY_MASK != Gravity.BOTTOM) param.args[3] = (param.args[3] as Int) - row.measuredHeight
        }
        textIn(row)?.let { fitOnce(it, pw, content) }
        log("CM translate row added (${param.method.name}, ${label.lowercase(Locale.ROOT)})")
    }

    /**
     * Twitch's menu can be a fixed width that fits only its own words. Once the new row is laid
     * out and its text does not fit, the menu and the boxes holding the row grow by what is missing.
     */
    private fun fitOnce(tv: TextView, pw: PopupWindow, content: View) {
        tv.addOnLayoutChangeListener(object : View.OnLayoutChangeListener {
            override fun onLayoutChange(v: View, l: Int, t: Int, r: Int, b: Int, ol: Int, ot: Int, or: Int, ob: Int) {
                if (tv.width <= 0) return
                tv.removeOnLayoutChangeListener(this)
                runCatching {
                    val need = kotlin.math.ceil(Layout.getDesiredWidth(tv.text, tv.paint)).toInt() +
                        tv.totalPaddingLeft + tv.totalPaddingRight
                    val extra = need - tv.width
                    if (extra <= 0) return
                    var v: View? = tv
                    while (v != null) {
                        v.layoutParams?.let { lp -> if (lp.width > 0) { lp.width += extra; v.layoutParams = lp } }
                        if (v === content) break
                        v = v.parent as? View
                    }
                    if (pw.isShowing) pw.update(if (pw.width > 0) pw.width + extra else -1, -1)
                    else if (pw.width > 0) pw.width = pw.width + extra
                    content.requestLayout()
                    log("CM menu widened by $extra px")
                }.onFailure { log("CM widen: $it") }
            }
        })
    }

    /** The group holding the menu's rows: two or more children, each with a text in it. */
    private fun rowsOf(root: View): ViewGroup? {
        val stack = ArrayDeque<View>().apply { add(root) }
        while (stack.isNotEmpty()) {
            val v = stack.removeFirst()
            if (v !is ViewGroup) continue
            if (v.childCount in 2..8 && (0 until v.childCount).all { textIn(v.getChildAt(it)) != null }) return v
            for (i in 0 until v.childCount) stack.add(v.getChildAt(i))
        }
        return null
    }

    private fun textIn(v: View): TextView? {
        if (v is TextView) return v
        if (v !is ViewGroup) return null
        for (i in 0 until v.childCount) textIn(v.getChildAt(i))?.let { return it }
        return null
    }

    /** A new row built like [t], with [text] and a translate icon, that runs [click]. */
    private fun rowLike(t: View, text: String, click: () -> Unit): View? {
        val ctx = t.context
        val tap = View.OnClickListener { click() }
        if (t is TextView) return textLike(t, text).apply { setOnClickListener(tap) }
        if (t !is LinearLayout) return null
        val textColor = textIn(t)?.currentTextColor ?: 0xFFFFFFFF.toInt()
        val row = LinearLayout(ctx).apply {
            orientation = t.orientation
            gravity = t.gravity
            setPadding(t.paddingLeft, t.paddingTop, t.paddingRight, t.paddingBottom)
            minimumHeight = t.minimumHeight
            background = t.background?.constantState?.newDrawable()?.mutate()
            layoutParams = copy(t.layoutParams)
            isClickable = true
            isFocusable = true
            setOnClickListener(tap)
        }
        for (i in 0 until t.childCount) {
            val c = t.getChildAt(i)
            val n: View = when (c) {
                is TextView -> textLike(c, text).apply { setOnClickListener(tap) }
                is ImageView -> ImageView(ctx).apply {
                    val size = maxOf(c.drawable?.intrinsicWidth ?: 0, c.width, (24 * ctx.resources.displayMetrics.density).toInt())
                    setImageDrawable(TranslateIcon(c.imageTintList?.defaultColor ?: textColor, size))
                    scaleType = c.scaleType
                    setPadding(c.paddingLeft, c.paddingTop, c.paddingRight, c.paddingBottom)
                }
                else -> View(ctx)
            }
            n.layoutParams = copy(c.layoutParams)
            n.visibility = c.visibility
            row.addView(n)
        }
        return row
    }

    private fun textLike(t: TextView, text: String): TextView = TextView(t.context).apply {
        this.text = text
        setTextSize(TypedValue.COMPLEX_UNIT_PX, t.textSize)
        setTextColor(t.textColors)
        typeface = t.typeface
        letterSpacing = t.letterSpacing
        gravity = t.gravity
        includeFontPadding = t.includeFontPadding
        setPadding(t.paddingLeft, t.paddingTop, t.paddingRight, t.paddingBottom)
        minHeight = t.minHeight
        // One line; if the menu still cannot fit it, it ends in "..." rather than losing words.
        isSingleLine = true
        ellipsize = TextUtils.TruncateAt.END
        background = t.background?.constantState?.newDrawable()?.mutate()
        isClickable = true
        isFocusable = true
        layoutParams = copy(t.layoutParams)
        // Twitch's rows draw their icon inside the text, at its start.
        val icon = t.compoundDrawablesRelative[0] ?: t.compoundDrawables[0]
        if (icon != null) {
            val size = icon.bounds.width().takeIf { it > 0 } ?: icon.intrinsicWidth.coerceAtLeast(1)
            val color = t.compoundDrawableTintList?.defaultColor ?: t.currentTextColor
            val ours = TranslateIcon(color, size).apply { setBounds(0, 0, size, size) }
            setCompoundDrawablesRelative(ours, null, null, null)
            compoundDrawablePadding = t.compoundDrawablePadding
        }
    }

    private fun copy(lp: ViewGroup.LayoutParams?): ViewGroup.LayoutParams = when (lp) {
        is LinearLayout.LayoutParams -> LinearLayout.LayoutParams(lp)
        is ViewGroup.MarginLayoutParams -> ViewGroup.MarginLayoutParams(lp)
        null -> ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        else -> ViewGroup.LayoutParams(lp)
    }

    // ---- translating ----

    /**
     * [from] null: the guess, even an unsure one, unless it says the line is already in the
     * language to translate into. With no usable guess, the online service finds the language when
     * it is on; otherwise the line's language is asked for.
     */
    private fun translate(tv: TextView, line: ChatTranslate.Line, from: String?) {
        val ctx = tv.context
        val to = ChatTranslate.target()
        if (!Translator.isReady(ctx, to)) {
            toast(ctx, "Download a translation language first under Captions & translation, or turn on online translation there")
            return
        }
        val text = line.text() ?: return
        val src = from ?: LangGuess.guess(text).lang.takeIf { it != LangGuess.UNKNOWN && it != to }
            ?: OnlineTranslate.AUTO.takeIf { OnlineTranslate.readyInto(ctx, to) }
        if (src == null) { askLanguage(tv, line); return }
        val was = ChatTranslate.plain(tv.text)
        ChatTranslate.translateNow(line, src) { out ->
            if (out != null) ChatTranslate.show(line, out, tv, was)
            else toast(ctx, "Could not translate this line. Try another language, or turn on online translation")
        }
    }

    /** Which language the line is in: a list of the languages the guesser knows, and "Find it for me" with online translation on. */
    private fun askLanguage(tv: TextView, line: ChatTranslate.Line) {
        val ctx = tv.context
        val to = ChatTranslate.target()
        val shown = Locale.forLanguageTag(I18n.shownLang())
        val codes = LangGuess.LANGS.filter { it != to }
            .sortedBy { Locale.forLanguageTag(it).getDisplayLanguage(shown).lowercase(shown) }
        val online = OnlineTranslate.readyInto(ctx, to)
        val names = (if (online) listOf(I18n.t("Find it for me")) else emptyList()) +
            codes.map { c -> Locale.forLanguageTag(c).getDisplayLanguage(shown).replaceFirstChar { it.titlecase(shown) } }
        val all = (if (online) listOf(OnlineTranslate.AUTO) else emptyList()) + codes
        android.app.AlertDialog.Builder(ctx, android.R.style.Theme_Material_Dialog_Alert)
            .setTitle(I18n.t("Which language is this line in?"))
            .setItems(names.toTypedArray()) { _, i -> translate(tv, line, all[i]) }
            .setNegativeButton(I18n.t("Cancel"), null)
            .show()
    }

    /** The usual translate sign: a Chinese character and an "A", in the menu's icon colour. */
    private class TranslateIcon(private val color: Int, private val size: Int) : Drawable() {
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            this.color = this@TranslateIcon.color
            typeface = Typeface.DEFAULT_BOLD
            textAlign = Paint.Align.CENTER
        }

        override fun draw(c: Canvas) {
            val b = bounds
            val h = b.height().toFloat()
            val w = b.width().toFloat()
            paint.textSize = h * 0.55f
            c.drawText("文", b.left + w * 0.32f, b.top + h * 0.52f, paint)
            paint.textSize = h * 0.5f
            c.drawText("A", b.left + w * 0.7f, b.top + h * 0.92f, paint)
        }

        override fun getIntrinsicWidth() = size
        override fun getIntrinsicHeight() = size
        override fun setAlpha(alpha: Int) { paint.alpha = alpha }
        override fun setColorFilter(cf: ColorFilter?) { paint.colorFilter = cf }
        @Deprecated("Deprecated in Java")
        override fun getOpacity() = PixelFormat.TRANSLUCENT
    }
}
