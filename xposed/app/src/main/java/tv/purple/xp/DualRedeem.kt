package tv.purple.xp

import android.app.Activity
import android.app.Dialog
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.Looper
import android.text.InputFilter
import android.text.InputType
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.Window
import android.view.WindowManager
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import java.text.NumberFormat
import java.util.concurrent.Executors

/**
 * What happens after a reward is tapped in a two-streams pane. Twitch's own screen hands that to
 * the theatre it lives in (a confirm sheet, the chat's message box, an emote picker), and none of
 * those exist on the two-streams screen. A streamer's reward with no text goes to Twitch's own
 * confirm sheet; everything else gets a small sheet here that asks first and sends nothing until
 * Redeem is pressed. The mutations are the app's own ([RewardCalls]) and always carry the pane's
 * channel.
 */
internal object DualRedeem {

    /** The pane a reward was tapped in, and what its chat knows about the viewer. */
    class Pane(val channelId: String, val login: String, val display: String,
               val subscribed: Boolean, val subsOnly: Boolean?)

    /** The tapped reward, the panel's points data and Twitch's settings object for the channel, as Twitch's own classes. */
    class Pick(val reward: Any, val model: Any?, val settings: Any?)

    private val main = Handler(Looper.getMainLooper())
    /** The sheet on screen, so a second tap while it is up does not stack another. */
    private var current: Dialog? = null
    private val pool = Executors.newFixedThreadPool(3) { r -> Thread(r, "ptv-dual-redeem").apply { isDaemon = true } }

    private const val BG = 0xFF1F1F23.toInt()
    private const val FIELD = 0xFF0E0E10.toInt()
    private const val TEXT = 0xFFEFEFF1.toInt()
    private const val DIM = 0xFFADADB8.toInt()
    private const val ACCENT = 0xFF9146FF.toInt()
    private const val BAD = 0xFFFF7A7A.toInt()
    private const val GOOD = 0xFF6FE39B.toInt()
    private const val COLUMNS = 5
    private const val MESSAGE_MAX = 500

    private val titles = mapOf(
        RewardCalls.Kind.SUB_MODE_MESSAGE to ("Send a Message in Sub-Only Mode" to "Send one message while chat is in sub-only mode"),
        RewardCalls.Kind.HIGHLIGHT to ("Highlight My Message" to "Your message shows up highlighted in chat"),
        RewardCalls.Kind.RANDOM_EMOTE to ("Unlock a Random Sub Emote" to "Unlocks a random emote from this channel"),
        RewardCalls.Kind.CHOSEN_EMOTE to ("Choose an Emote to Unlock" to "Pick the emote you want to unlock"),
        RewardCalls.Kind.MODIFIED_EMOTE to ("Modify a Single Emote" to "Pick an emote, then how it looks"),
    )

    // ---- reading Twitch's models (their class names are readable, so the getters are called by name) ----

    private fun Any.get(name: String): Any? = runCatching { javaClass.getMethod(name).invoke(this) }.getOrNull()

    private class Sub(val id: String, val name: String, val disabled: Boolean)
    private class Emote(val id: String, val name: String, val subs: List<Sub>)

    private fun emotesOf(model: Any?, modified: Boolean): List<Emote> {
        val list = model?.get("getEmoteVariants") as? List<*> ?: return emptyList()
        return list.mapNotNull { v ->
            if (v == null || v.get("isUnlockable") != true) return@mapNotNull null
            val e = v.get("getEmote") ?: return@mapNotNull null
            val id = e.get("getId") as? String ?: return@mapNotNull null
            val subs = (v.get("getEmoteVariant") as? List<*>).orEmpty().mapNotNull { m ->
                val em = m?.get("getEmoteModel") ?: return@mapNotNull null
                Sub(em.get("getId") as? String ?: return@mapNotNull null,
                    (m.get("getTitle") as? String) ?: (em.get("getToken") as? String).orEmpty(),
                    m.get("isDisabled") == true)
            }
            if (modified && subs.isEmpty()) null else Emote(id, e.get("getToken") as? String ?: "", subs)
        }
    }

    private fun emoteUrl(id: String) = "https://static-cdn.jtvnw.net/emoticons/v2/$id/default/dark/${EmoteQuality.twitch}"

    private class Facts(val reward: Any, val kind: RewardCalls.Kind, val custom: Boolean) {
        val id: String = reward.get("getId") as? String ?: ""
        val title: String? = reward.get("getTitle") as? String
        val prompt: String? = reward.get("getPrompt") as? String
        val cost: Int = (reward.get("getCost") as? Int) ?: 0
        val pricing: String? = when ((reward.get("getPricingType") as? Enum<*>)?.name) {
            "TYPE_BITS" -> "BITS"
            "TYPE_POINTS" -> "POINTS"
            else -> null
        }
        val bitsCost: Int? = (reward.get("getBitsCost") as? Number)?.toInt()
    }

    private fun factsOf(reward: Any): Facts {
        val custom = reward.javaClass.name.endsWith("CommunityPointsReward\$Custom")
        val type = (reward.get("getType") as? Enum<*>)?.name
        val kind = RewardCalls.kindOf(custom, custom && reward.get("isUserInputRequired") == true, type)
        return Facts(reward, kind, custom)
    }

    /** True for the rewards this file can redeem, which is all the kinds Twitch has. */
    fun supports(reward: Any): Boolean = factsOf(reward).kind != RewardCalls.Kind.OTHER

    private fun balanceOf(pane: Pane, model: Any?): Int? =
        (model?.get("getBalance") as? Int) ?: ChannelPoints.balance(pane.login)

    // ---- entry ----

    /** A reward was tapped in [pane]. [done] runs after a redemption that went through. */
    fun start(act: Activity, pane: Pane, pick: Pick, done: () -> Unit) {
        runCatching {
            val f = factsOf(pick.reward)
            val balance = balanceOf(pane, pick.model)
            val free = pick.model?.get("getCanRedeemRewardsForFree") == true
            val emotes = if (f.kind == RewardCalls.Kind.RANDOM_EMOTE || f.kind == RewardCalls.Kind.CHOSEN_EMOTE || f.kind == RewardCalls.Kind.MODIFIED_EMOTE)
                emotesOf(pick.model, f.kind == RewardCalls.Kind.MODIFIED_EMOTE).size.takeIf { pick.model != null } else null
            val r = pick.reward
            val problem = RewardCalls.problem(RewardCalls.State(
                kind = f.kind, cost = f.cost, pointsReward = f.pricing != "BITS", balance = balance, canRedeemFree = free,
                enabled = r.get("isEnabled") != false,
                paused = r.get("isPaused") == true,
                inStock = r.get("isInStock") != false,
                cooldownEnds = r.get("getCoolDownExpiration") as? String,
                subscribed = pane.subscribed, subsOnly = pane.subsOnly, emotesLeft = emotes))
            log("DV points tap channel=${pane.login} kind=${f.kind} cost=${f.cost} balance=$balance problem=${problem ?: "none"}")
            if (problem != null) { toast(act, problem); return }
            if (current?.isShowing == true) return
            if (f.kind == RewardCalls.Kind.CUSTOM && DualCards.openCustomReward(act, pane.channelId, pane.display, pick.reward, pick.settings, done)) {
                log("DV points Twitch confirm sheet opened for ${pane.login}")
                return
            }
            Sheet(act, pane, pick, f, balance, done).show()
        }.onFailure {
            log("DV points start failed: ${it.cause ?: it}")
            toast(act, "Could not open this")
        }
    }

    // ---- the sheet ----

    private class Sheet(val act: Activity, val pane: Pane, val pick: Pick, val f: Facts, val balance: Int?, val done: () -> Unit) {
        private val kind = f.kind
        private val density = act.resources.displayMetrics.density
        private fun dp(v: Int) = (v * density + 0.5f).toInt()

        private val dialog = Dialog(act, android.R.style.Theme_DeviceDefault_Dialog_NoActionBar)
        private val status = TextView(act)
        private val redeem = TextView(act)
        private val cancel = TextView(act)
        private var input: EditText? = null
        private var picker: FrameLayout? = null
        private val needsText = RewardCalls.needsText(kind)
        private val emotes: List<Emote> = if (kind == RewardCalls.Kind.CHOSEN_EMOTE || kind == RewardCalls.Kind.MODIFIED_EMOTE)
            emotesOf(pick.model, kind == RewardCalls.Kind.MODIFIED_EMOTE) else emptyList()

        /** The emote id to send once one is picked. */
        private var chosen: String? = null
        private var chosenBase: Emote? = null
        private var busy = false
        private var finished = false
        private var tx = RewardCalls.newTransactionId()

        fun show() {
            dialog.requestWindowFeature(Window.FEATURE_NO_TITLE)
            dialog.setContentView(build())
            dialog.window?.apply {
                setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
                setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
                setGravity(Gravity.BOTTOM)
                setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE or
                    (if (needsText) WindowManager.LayoutParams.SOFT_INPUT_STATE_VISIBLE else WindowManager.LayoutParams.SOFT_INPUT_STATE_HIDDEN))
            }
            dialog.setCanceledOnTouchOutside(false)
            dialog.setOnCancelListener { log("DV points sheet closed without redeeming (${pane.login})") }
            dialog.setOnDismissListener { if (current === dialog) current = null }
            current = dialog
            dialog.show()
            if (kind == RewardCalls.Kind.CHOSEN_EMOTE || kind == RewardCalls.Kind.MODIFIED_EMOTE) showEmotes()
        }

        private fun text(t: String, sp: Float, color: Int, bold: Boolean = false) = TextView(act).apply {
            this.text = I18n.t(t)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, sp)
            setTextColor(color)
            if (bold) typeface = Typeface.DEFAULT_BOLD
        }

        private fun rounded(color: Int, radius: Int, stroke: Int = 0, strokeColor: Int = 0) = GradientDrawable().apply {
            setColor(color)
            cornerRadius = dp(radius).toFloat()
            if (stroke > 0) setStroke(dp(stroke), strokeColor)
        }

        private fun build(): View {
            val root = LinearLayout(act).apply {
                orientation = LinearLayout.VERTICAL
                background = rounded(BG, 14)
                setPadding(dp(16), dp(16), dp(16), dp(14))
            }
            val head = f.title?.takeIf { it.isNotBlank() }
                ?.let { t -> text("", 17f, TEXT, true).apply { text = t } }
                ?: text(titles[kind]?.first ?: "Reward", 17f, TEXT, true)
            root.addView(head)
            titles[kind]?.second?.let { root.addView(text(it, 13f, DIM), lp(top = 2)) }
            f.prompt?.takeIf { it.isNotBlank() }?.let { root.addView(TextView(act).apply {
                text = it; setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f); setTextColor(DIM) }, lp(top = 6)) }

            val facts = LinearLayout(act).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
            facts.addView(text("Cost", 12f, DIM))
            val bits = f.pricing == "BITS"
            facts.addView(if (bits) text("", 14f, TEXT, true).apply { text = "${f.bitsCost ?: f.cost} ${I18n.t("Bits")}" } else pointsText(f.cost), lp(left = 6))
            facts.addView(View(act), LinearLayout.LayoutParams(0, 1, 1f))
            if (balance != null && !bits) {
                facts.addView(text("Balance", 12f, DIM))
                facts.addView(pointsText(balance), lp(left = 6))
            }
            root.addView(facts, lp(top = 10))

            if (needsText) {
                val et = EditText(act).apply {
                    hint = I18n.t("Type your message here")
                    setHintTextColor(0xFF6E6E78.toInt())
                    setTextColor(TEXT)
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
                    background = rounded(FIELD, 8)
                    setPadding(dp(10), dp(8), dp(10), dp(8))
                    minLines = 2
                    maxLines = 5
                    gravity = Gravity.TOP or Gravity.START
                    inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
                    filters = arrayOf(InputFilter.LengthFilter(MESSAGE_MAX))
                }
                input = et
                root.addView(et, lp(top = 10))
            }
            if (kind == RewardCalls.Kind.CHOSEN_EMOTE || kind == RewardCalls.Kind.MODIFIED_EMOTE) {
                picker = FrameLayout(act)
                root.addView(picker, lp(top = 10))
            }

            status.apply { setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f); visibility = View.GONE }
            root.addView(status, lp(top = 8))

            val buttons = LinearLayout(act).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.END }
            cancel.apply {
                text = I18n.t("Cancel"); setTextColor(TEXT); setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
                typeface = Typeface.DEFAULT_BOLD; gravity = Gravity.CENTER
                background = rounded(0xFF3A3A3D.toInt(), 8)
                setPadding(dp(18), dp(10), dp(18), dp(10))
                setOnClickListener { if (!busy) { dialog.cancel() } }
            }
            redeem.apply {
                text = I18n.t("Redeem"); setTextColor(Color.WHITE); setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
                typeface = Typeface.DEFAULT_BOLD; gravity = Gravity.CENTER
                background = rounded(ACCENT, 8)
                setPadding(dp(22), dp(10), dp(22), dp(10))
                setOnClickListener { onRedeem() }
            }
            buttons.addView(cancel)
            buttons.addView(redeem, lp(left = 10))
            root.addView(buttons, lp(top = 12))
            updateRedeem()

            val outer = FrameLayout(act).apply { setPadding(dp(10), 0, dp(10), dp(10)); addView(root) }
            return ScrollView(act).apply { isFillViewport = false; addView(outer) }
        }

        private fun lp(top: Int = 0, left: Int = 0) = LinearLayout.LayoutParams(
            if (left > 0) ViewGroup.LayoutParams.WRAP_CONTENT else ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            topMargin = dp(top); leftMargin = dp(left)
        }

        private fun pointsText(n: Int) = TextView(act).apply {
            text = NumberFormat.getIntegerInstance().format(n)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            setTextColor(TEXT)
            typeface = Typeface.DEFAULT_BOLD
            compoundDrawablePadding = dp(4)
            setCompoundDrawables(DualIcons.Points().apply { setBounds(0, 0, dp(20), dp(20)) }, null, null, null)
            gravity = Gravity.CENTER_VERTICAL
        }

        private fun say(msg: String, good: Boolean = false) {
            status.text = I18n.t(msg)
            status.setTextColor(if (good) GOOD else BAD)
            status.visibility = View.VISIBLE
        }

        private fun updateRedeem() {
            val ready = !busy && !finished && (chosenNeeded().not() || chosen != null)
            redeem.isEnabled = ready
            redeem.alpha = if (ready) 1f else 0.45f
        }

        private fun chosenNeeded() = kind == RewardCalls.Kind.CHOSEN_EMOTE || kind == RewardCalls.Kind.MODIFIED_EMOTE

        // ---- emote picking ----

        private fun showEmotes() {
            val host = picker ?: return
            host.removeAllViews()
            chosen = null
            chosenBase = null
            updateRedeem()
            if (emotes.isEmpty()) { say("Could not load the emotes"); return }
            val col = LinearLayout(act).apply { orientation = LinearLayout.VERTICAL }
            col.addView(text(if (kind == RewardCalls.Kind.MODIFIED_EMOTE) "Choose an emote" else "Choose an Emote to Unlock", 13f, DIM))
            col.addView(grid(emotes.map { Cell(it.id, it.name, false) }) { id ->
                val e = emotes.first { it.id == id }
                if (kind == RewardCalls.Kind.MODIFIED_EMOTE) showLooks(e) else { chosen = e.id; updateRedeem() }
            }, lp(top = 6))
            host.addView(col)
        }

        private fun showLooks(base: Emote) {
            val host = picker ?: return
            host.removeAllViews()
            chosenBase = base
            chosen = null
            updateRedeem()
            val col = LinearLayout(act).apply { orientation = LinearLayout.VERTICAL }
            val head = LinearLayout(act).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
            head.addView(text("Back", 13f, ACCENT, true).apply {
                setPadding(0, dp(4), dp(12), dp(4))
                setOnClickListener { if (!busy) showEmotes() }
            })
            head.addView(text("Choose how it looks", 13f, DIM))
            col.addView(head)
            col.addView(grid(base.subs.map { Cell(it.id, it.name, it.disabled) }) { id -> chosen = id; updateRedeem() }, lp(top = 6))
            host.addView(col)
        }

        private class Cell(val id: String, val name: String, val disabled: Boolean)

        private fun grid(cells: List<Cell>, onPick: (String) -> Unit): View {
            val views = HashMap<String, View>()
            val body = LinearLayout(act).apply { orientation = LinearLayout.VERTICAL }
            var row: LinearLayout? = null
            cells.forEachIndexed { i, c ->
                if (i % COLUMNS == 0) {
                    row = LinearLayout(act).apply { orientation = LinearLayout.HORIZONTAL }
                    body.addView(row, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
                }
                val cell = LinearLayout(act).apply {
                    orientation = LinearLayout.VERTICAL
                    gravity = Gravity.CENTER_HORIZONTAL
                    setPadding(dp(2), dp(4), dp(2), dp(4))
                    background = rounded(Color.TRANSPARENT, 8)
                    alpha = if (c.disabled) 0.35f else 1f
                }
                val img = ImageView(act).apply { scaleType = ImageView.ScaleType.FIT_CENTER }
                cell.addView(img, LinearLayout.LayoutParams(dp(44), dp(44)))
                if (c.name.isNotEmpty()) cell.addView(TextView(act).apply {
                    text = c.name; setTextSize(TypedValue.COMPLEX_UNIT_SP, 10f); setTextColor(DIM)
                    gravity = Gravity.CENTER; maxLines = 1; ellipsize = android.text.TextUtils.TruncateAt.END
                })
                if (!c.disabled) cell.setOnClickListener {
                    if (busy) return@setOnClickListener
                    views.values.forEach { it.background = rounded(Color.TRANSPARENT, 8) }
                    cell.background = rounded(0x33FFFFFF, 8, 2, ACCENT)
                    onPick(c.id)
                }
                views[c.id] = cell
                row!!.addView(cell, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
                load(c.id, img)
            }
            val last = row
            if (last != null) for (k in last.childCount until COLUMNS) last.addView(View(act), LinearLayout.LayoutParams(0, 1, 1f))
            val scroller = ScrollView(act)
            scroller.addView(body)
            val maxH = (act.resources.displayMetrics.heightPixels * 0.34f).toInt()
            return object : FrameLayout(act) {
                override fun onMeasure(w: Int, h: Int) {
                    super.onMeasure(w, View.MeasureSpec.makeMeasureSpec(maxH, View.MeasureSpec.AT_MOST))
                }
            }.apply { addView(scroller) }
        }

        private fun load(id: String, into: ImageView) {
            pool.execute {
                val d: Drawable? = runCatching { EmoteRepo.loadPreviewUrl(emoteUrl(id)) }.getOrNull()
                if (d != null) main.post { into.setImageDrawable(d); (d as? android.graphics.drawable.Animatable)?.start() }
            }
        }

        // ---- the press ----

        private fun onRedeem() {
            if (busy || finished) return
            val message = input?.text?.toString()?.trim()
            if (needsText && message.isNullOrEmpty()) { say("Type your message first"); return }
            if (chosenNeeded() && chosen == null) { say("Pick one first"); return }
            val op = RewardCalls.opOf(kind) ?: return
            val body = inputFor(message)
            busy = true
            dialog.setCancelable(false)
            redeem.text = I18n.t("Redeeming...")
            status.visibility = View.GONE
            updateRedeem()
            hideKeyboard()
            log("DV points confirm channel=${pane.login} kind=$kind cost=${f.cost}")
            pool.execute {
                val token = runCatching { EmoteRepo.authToken(act) }.getOrDefault("")
                val answer = if (token.isBlank()) null
                else runCatching { send(token, op, body) }.getOrDefault(RewardCalls.Answer.Unknown)
                main.post { settle(answer) }
            }
        }

        private fun inputFor(message: String?) = when (kind) {
            RewardCalls.Kind.CUSTOM, RewardCalls.Kind.CUSTOM_TEXT ->
                RewardCalls.customInput(pane.channelId, f.cost, f.id, f.title.orEmpty(), tx, f.prompt, message, f.pricing, f.bitsCost)
            RewardCalls.Kind.SUB_MODE_MESSAGE, RewardCalls.Kind.HIGHLIGHT ->
                RewardCalls.messageInput(pane.channelId, f.cost, message.orEmpty(), tx)
            RewardCalls.Kind.RANDOM_EMOTE -> RewardCalls.randomInput(pane.channelId, f.cost, tx)
            else -> RewardCalls.emoteInput(pane.channelId, f.cost, chosen.orEmpty(), tx)
        }

        private fun send(token: String, op: RewardCalls.Op, input: org.json.JSONObject): RewardCalls.Answer {
            var a = RewardCalls.parse(op, EmoteRepo.gqlPost(token, RewardCalls.body(op, input, false)))
            if (a is RewardCalls.Answer.NeedsQuery) a = RewardCalls.parse(op, EmoteRepo.gqlPost(token, RewardCalls.body(op, input, true)))
            return a
        }

        private fun settle(answer: RewardCalls.Answer?) {
            busy = false
            dialog.setCancelable(true)
            redeem.text = I18n.t("Redeem")
            when (answer) {
                null -> { log("DV points result none: no token"); say("Sign in to Twitch to redeem rewards") }
                is RewardCalls.Answer.Done -> {
                    log("DV points result done kind=$kind channel=${pane.login} balance=${answer.balance}")
                    finished = true
                    answer.balance?.let { ChannelPoints.noteBalance(pane.login, it) }
                    toast(act, if (kind == RewardCalls.Kind.RANDOM_EMOTE || kind == RewardCalls.Kind.CHOSEN_EMOTE || kind == RewardCalls.Kind.MODIFIED_EMOTE)
                        "Emote unlocked" else "Reward redeemed")
                    runCatching { dialog.dismiss() }
                    done()
                }
                is RewardCalls.Answer.Refused -> {
                    log("DV points result refused kind=$kind channel=${pane.login} code=${answer.code}")
                    if (answer.code != "DUPLICATE_TRANSACTION" && answer.code != "TRANSACTION_IN_PROGRESS") tx = RewardCalls.newTransactionId()
                    say(RewardCalls.refusal(answer.code))
                }
                is RewardCalls.Answer.Failed -> {
                    log("DV points result failed kind=$kind channel=${pane.login} why=${answer.why.take(120)}")
                    tx = RewardCalls.newTransactionId()
                    say(if (answer.why.contains("integrity", ignoreCase = true)) "Twitch wants a check this module can not do, redeem it in the Twitch app"
                        else "Could not redeem this")
                }
                else -> {
                    log("DV points result unknown kind=$kind channel=${pane.login}")
                    say("No answer from Twitch, check your points before trying again")
                }
            }
            updateRedeem()
        }

        private fun hideKeyboard() {
            val v = input ?: return
            runCatching { (act.getSystemService(android.content.Context.INPUT_METHOD_SERVICE) as InputMethodManager).hideSoftInputFromWindow(v.windowToken, 0) }
        }
    }
}
