package tv.purple.xp

import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Typeface
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import java.lang.ref.WeakReference
import java.lang.reflect.Method
import kotlin.math.abs
import kotlin.math.max

/**
 * Going back in a live stream, the way Twitch's website lets subscribers: a bar in the live
 * player's controls goes back to any point since the stream began, and a LIVE button comes back.
 *
 * Twitch's own player plays the stream's recording from that point, so its controls, quality menu,
 * filters, captions, the mini player and picture-in-picture all carry on as they are, and the chat
 * stays live. The bar is only there when the website's rule allows it (see [RewindWire]).
 */
object LiveRewind {

    const val KEY = "live_rewind"
    private const val TAG_BAR = "ptv_rewind_bar"
    /** Within this many seconds of the end, the recording gives way to the live stream, as on the website. */
    const val LIVE_GAP_S = 20L
    /** How long one answer about a channel holds. */
    private const val CHECK_MS = 5 * 60_000L
    private const val RETRY_MS = 30_000L

    private val main = Handler(Looper.getMainLooper())

    /** True while we hand Twitch's player the recording, so the address trackers leave it alone. */
    @Volatile var loading = false
        private set

    /** The player now playing the recording, or null while everything is live. */
    @Volatile private var rewoundPlayer: WeakReference<Any>? = null
    /** The channel whose recording is playing. */
    @Volatile var rewoundLogin: String? = null
        private set
    /** A load is under way, so the bar does not start another. */
    @Volatile private var busy = false

    private class Api(val load: Method, val play: Method, val seekTo: Method, val position: Method,
                      val duration: Method, val state: Method)
    @Volatile private var api: Api? = null

    private fun api(p: Any): Api? = api ?: runCatching {
        val c = Class.forName("com.amazonaws.ivs.player.Player", false, p.javaClass.classLoader)
        Api(c.getMethod("load", Uri::class.java), c.getMethod("play"), c.getMethod("seekTo", Long::class.javaPrimitiveType),
            c.getMethod("getPosition"), c.getMethod("getDuration"), c.getMethod("getState"))
    }.onFailure { log("LR player methods: $it") }.getOrNull()?.also { api = it }

    /** The player Twitch shows (see TwoStreams for why the shown one comes first). */
    private fun twitchPlayer(): Any? =
        PlayerStats.shownPlayer()?.takeIf { it !== PbypWatch.player() && !OwnPlayers.isMine(it) }
            ?: RefreshButton.currentPlayer()?.takeIf { !OwnPlayers.isMine(it) }

    private fun rewound(): Any? = rewoundPlayer?.get()

    fun isRewound(): Boolean = rewound() != null

    /** Twitch loaded something into [p] by itself (another channel, its own reload): that is live again. */
    fun twitchLoaded(p: Any) {
        if (rewound() !== p) return
        rewoundPlayer = null
        rewoundLogin = null
        log("LR Twitch loaded its player again, the recording is gone")
    }

    /** [p] is being released: never touched again. */
    fun forget(p: Any) {
        if (rewound() === p) { rewoundPlayer = null; rewoundLogin = null }
    }

    // ---- who may: one answer per channel, asked in the background ----

    private class Check(val login: String, val at: Long, val dvr: RewindWire.Dvr?)
    @Volatile private var check: Check? = null
    @Volatile private var asking: String? = null

    /** The cached answer for [login]; null until it has come in. Asks again when it is old. */
    private fun offered(ctx: Context, login: String): RewindWire.Dvr? {
        val c = check
        val now = SystemClock.uptimeMillis()
        val have = c?.takeIf { it.login == login }
        val stale = have == null || now - have.at > (if (have.dvr == null) RETRY_MS else CHECK_MS)
        if (stale && asking != login) {
            asking = login
            val app = ctx.applicationContext ?: ctx
            Thread({
                val d = runCatching { fetchDvr(app, login) }.getOrNull()
                check = Check(login, SystemClock.uptimeMillis(), d)
                asking = null
                log("LR $login: ${if (d?.vodId != null) "going back offered" else "not offered (${d?.why ?: "no answer"})"}")
                main.post { bars.forEach { it.get()?.refresh() } }
            }, "ptv-rewind-check").apply { isDaemon = true }.start()
        }
        return have?.dvr
    }

    /** What Twitch says about [login]'s stream for this viewer, fetched off the main thread. */
    fun fetchDvr(ctx: Context, login: String): RewindWire.Dvr? {
        val token = runCatching { EmoteRepo.authToken(ctx) }.getOrDefault("")
        if (token.isBlank()) return null
        val body = EmoteRepo.gqlPost(token, RewindWire.dvrBody(login))
        val d = RewindWire.parseDvr(body)
        if (d?.why != "recording" || d.channelId == null) return d
        val archive = RewindWire.parseArchive(EmoteRepo.gqlPost("", RewindWire.archiveBody(login))) ?: return d
        return RewindWire.parseDvr(body, archive)
    }

    // ---- the bar ----

    private val bars = ArrayList<WeakReference<RewindBar>>()

    /** From each ViewHider pass: add, place or hide the bar in the live player's controls. */
    fun attach(root: View) {
        val ctx = root.context
        val holderId = Res.id(ctx, "embedded_collapsible_overlay")
        if (holderId == 0) return
        val holders = ArrayList<ViewGroup>()
        collect(root, holderId, holders)
        if (holders.isEmpty()) return
        val on = Settings.get(KEY, true)
        val login = RefreshButton.liveLogin()?.lowercase()
        val live = RefreshButton.liveShown() || isRewound()
        val dvr = if (on && live && login != null) offered(ctx, login) else null
        val show = on && login != null && live && dvr?.vodId != null && !TwoStreams.isOpen()
        val controlsId = Res.id(ctx, "bottom_overlay_controls")
        for (h in holders) {
            var bar = h.findViewWithTag<RewindBar>(TAG_BAR)
            if (!show || login == null || dvr == null) { bar?.visibility = View.GONE; continue }
            if (bar == null) {
                bar = RewindBar(h.context)
                h.addView(bar, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(h.context, 40f), Gravity.BOTTOM))
                bars.removeAll { it.get() == null }
                bars.add(WeakReference(bar))
            }
            // Just above Twitch's own bottom row (live time, volume, fullscreen).
            val below = (h.parent as? ViewGroup)?.findViewById<View>(controlsId)?.takeIf { it.visibility == View.VISIBLE }?.height ?: 0
            val lp = bar.layoutParams as FrameLayout.LayoutParams
            if (lp.bottomMargin != below) { lp.bottomMargin = below; bar.layoutParams = lp }
            bar.bind(login, dvr)
            if (bar.visibility != View.VISIBLE) bar.visibility = View.VISIBLE
        }
    }

    private fun collect(v: View, id: Int, out: MutableList<ViewGroup>) {
        if (v is TwoStreamsRoot) return
        if (v.id == id && v is ViewGroup && (v.parent as? ViewGroup)?.let { Res.isPlayerBar(it) } == true) { out.add(v); return }
        if (v is ViewGroup) for (i in 0 until v.childCount) collect(v.getChildAt(i), id, out)
    }

    // ---- going back and coming back ----

    /**
     * Twitch's player plays [login]'s recording from [atSec] seconds after the stream began, or
     * when that is null, [behindSec] before the end of the recording. Call on the main thread.
     */
    fun goBack(ctx: Context, login: String, atSec: Long?, behindSec: Long, done: (Boolean, String) -> Unit) {
        if (busy) { done(false, "busy"); return }
        busy = true
        val app = ctx.applicationContext ?: ctx
        Thread({
            val dvr = fetchDvr(app, login)
            val vod = dvr?.vodId
            if (vod == null) { main.post { busy = false; done(false, dvr?.why ?: "no answer") }; return@Thread }
            val token = runCatching { EmoteRepo.authToken(app) }.getOrDefault("")
            val pass = RewindWire.parseVodToken(EmoteRepo.gqlPost(token, RewindWire.vodTokenBody(vod)))
            if (pass == null) { main.post { busy = false; done(false, "no pass") }; return@Thread }
            val backend = RefreshButton.lastLiveUri()?.let { runCatching { Uri.parse(it).getQueryParameter("player_backend") }.getOrNull() }
            val url = RewindWire.vodUrl(vod, pass.first, pass.second, System.currentTimeMillis(), backend)
            main.post { start(login, Uri.parse(url), atSec, behindSec) { ok, why -> busy = false; done(ok, why) } }
        }, "ptv-rewind").apply { isDaemon = true }.start()
    }

    private fun start(login: String, uri: Uri, atSec: Long?, behindSec: Long, done: (Boolean, String) -> Unit) {
        val p = twitchPlayer() ?: run { done(false, "no player"); return }
        val a = api(p) ?: run { done(false, "no player methods"); return }
        loading = true
        val ok = try {
            a.load.invoke(p, uri)
            a.play.invoke(p)
            true
        } catch (t: Throwable) {
            log("LR load failed: $t")
            false
        } finally {
            loading = false
        }
        if (!ok) { done(false, "load failed"); return }
        rewoundPlayer = WeakReference(p)
        rewoundLogin = login
        val t0 = SystemClock.uptimeMillis()
        // The length is only known once the recording's list is read; then the seek goes in.
        main.post(object : Runnable {
            override fun run() {
                if (rewound() !== p) { done(false, "replaced"); return }
                val st = runCatching { (a.state.invoke(p) as? Enum<*>)?.name }.getOrNull()
                val dur = runCatching { a.duration.invoke(p) as Long }.getOrDefault(-1L)
                if ((st == "READY" || st == "PLAYING" || st == "BUFFERING") && dur > 0) {
                    val end = dur - 2_000L
                    val target = (atSec?.let { it * 1000L } ?: (dur - behindSec * 1000L)).coerceIn(0L, max(0L, end))
                    runCatching { a.seekTo.invoke(p, target) }.onFailure { log("LR seek failed: $it") }
                    log("LR $login: recording ${dur / 1000} s long, playing from ${target / 1000} s")
                    done(true, "ok")
                    return
                }
                if (SystemClock.uptimeMillis() - t0 > 15_000) { log("LR gave up waiting: state $st, length $dur"); done(false, "timeout"); return }
                main.postDelayed(this, 150)
            }
        })
    }

    /** Moves within the recording already playing. */
    fun seek(sec: Long) {
        val p = rewound() ?: return
        val a = api(p) ?: return
        runCatching { a.seekTo.invoke(p, max(0L, sec) * 1000L) }.onFailure { log("LR seek failed: $it") }
    }

    /**
     * Back to live: Twitch's player gets its live address again while it is still good, else a
     * fresh one made the way Twitch makes its own, else the stream is opened anew.
     */
    fun backToLive(ctx: Context) {
        val p = rewound()
        val login = rewoundLogin
        rewoundPlayer = null
        rewoundLogin = null
        if (p == null || login == null) return
        if (RefreshButton.reloadLive(p)) { log("LR back to live"); return }
        val app = ctx.applicationContext ?: ctx
        Thread({
            val token = runCatching { EmoteRepo.authToken(app) }.getOrDefault("")
            val access = EmoteRepo.gqlPost(token, DualUsher.tokenBody(login))?.let { DualUsher.parseAccess(it, login) }
            main.post {
                val a = api(p)
                val ok = access != null && access.forbidden == null && a != null && runCatching {
                    val url = DualUsher.usherUrl(RefreshButton.lastLiveUri(), login, access, System.currentTimeMillis(),
                        java.util.UUID.randomUUID().toString().replace("-", ""), "")
                    a.load.invoke(p, Uri.parse(url))
                    a.play.invoke(p)
                }.onFailure { log("LR live again failed: $it") }.isSuccess
                if (ok) { log("LR back to live with a fresh pass"); return@post }
                runCatching {
                    app.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("twitch://stream/$login"))
                        .setPackage(app.packageName).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                    log("LR back to live by opening $login again")
                }.onFailure { log("LR could not go back to live: $it") }
            }
        }, "ptv-rewind-live").apply { isDaemon = true }.start()
    }

    /** Where the recording is and how long it is, in seconds, or null while live. */
    fun where(): Pair<Long, Long>? {
        val p = rewound() ?: return null
        val a = api(p) ?: return null
        val pos = runCatching { a.position.invoke(p) as Long }.getOrNull() ?: return null
        val dur = runCatching { a.duration.invoke(p) as Long }.getOrNull() ?: return null
        return pos / 1000 to dur / 1000
    }

    private fun dp(ctx: Context, v: Float): Int =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v, ctx.resources.displayMetrics).toInt()

    /** 1:02:03 or 2:03. */
    fun clock(sec: Long): String {
        val s = max(0L, sec)
        val h = s / 3600
        val m = (s % 3600) / 60
        val r = s % 60
        return if (h > 0) "%d:%02d:%02d".format(h, m, r) else "%d:%02d".format(m, r)
    }

    /**
     * DevBridge DEV_REWIND ("LR" lines), each with --es op:
     *   probe [--es login L]     whether going back is offered on L (default: the stream on screen), and why not
     *   back --ei s N            Twitch's player plays the recording N seconds before its end
     *   at --ei s N              the same, N seconds after the stream began
     *   live                     back to the live stream
     *   where                    position and length of the recording playing
     */
    fun dev(i: Intent, ctx: Context) {
        if (Looper.myLooper() != Looper.getMainLooper()) { main.post { dev(i, ctx) }; return }
        val login = i.getStringExtra("login") ?: RefreshButton.liveLogin()
        when (i.getStringExtra("op") ?: "probe") {
            "probe" -> {
                if (login == null) { log("LR probe: no live stream on screen"); return }
                val app = ctx.applicationContext ?: ctx
                Thread({
                    val d = fetchDvr(app, login)
                    log("LR probe $login: ${if (d == null) "no answer" else "going back ${if (d.vodId != null) "offered (${d.vodId}, turbo ${d.turbo}, ad-free sub ${d.adFreeSub})" else "not offered (${d.why})"}, " +
                        "channel ${d.channelId}, up ${d.streamStartMs?.let { (System.currentTimeMillis() - it) / 1000 } ?: "?"} s"}")
                }, "ptv-rewind-probe").apply { isDaemon = true }.start()
            }
            "back", "at" -> {
                if (login == null) { log("LR back: no live stream on screen"); return }
                val s = i.getIntExtra("s", 60).toLong()
                val at = if (i.getStringExtra("op") == "at") s else null
                goBack(ctx, login, at, s) { ok, why -> log("LR back: ${if (ok) "playing" else "failed ($why)"}") }
            }
            "live" -> backToLive(ctx)
            "where" -> log("LR where: ${where()?.let { "${it.first} s of ${it.second} s" } ?: "live"}")
            else -> log("LR dev: unknown op")
        }
    }
}

/**
 * The bar itself: a "30 seconds back" button, the stream from its start to now with a thumb to
 * drag, and a LIVE button. While live the thumb sits at the end and LIVE is red; once gone back,
 * the time behind live shows and LIVE takes the player back.
 */
@SuppressLint("ViewConstructor")
internal class RewindBar(ctx: Context) : View(ctx) {

    private val main = Handler(Looper.getMainLooper())
    private var login = ""
    private var dvr: RewindWire.Dvr? = null
    private val d = resources.displayMetrics.density
    private val track = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0x66FFFFFF; strokeWidth = 3 * d; strokeCap = Paint.Cap.ROUND }
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = FilterIcons.PURPLE; strokeWidth = 3 * d; strokeCap = Paint.Cap.ROUND }
    private val thumb = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE }
    private val text = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        textSize = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, 12f, resources.displayMetrics)
        typeface = Typeface.DEFAULT_BOLD
    }
    private val pill = Paint(Paint.ANTI_ALIAS_FLAG)
    private val icon = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE; style = Paint.Style.STROKE; strokeWidth = 2 * d; strokeCap = Paint.Cap.ROUND }
    private val bubble = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xE60E0E10.toInt() }
    private var dragging = false
    private var dragX = 0f
    private var downX = 0f
    private var downOn = 0
    private val slop = android.view.ViewConfiguration.get(ctx).scaledTouchSlop
    private var waiting = false

    private val tick = object : Runnable {
        override fun run() {
            if (!isAttachedToWindow) return
            invalidate()
            main.postDelayed(this, 500)
        }
    }

    init {
        tag = "ptv_rewind_bar"
        contentDescription = I18n.t("Go back in the stream")
    }

    fun bind(l: String, info: RewindWire.Dvr) {
        login = l
        dvr = info
    }

    fun refresh() = invalidate()

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        main.post(tick)
    }

    override fun onDetachedFromWindow() {
        main.removeCallbacks(tick)
        super.onDetachedFromWindow()
    }

    // ---- what the bar shows, in seconds since the stream began ----

    private fun uptime(): Long = dvr?.streamStartMs?.let { (System.currentTimeMillis() - it) / 1000 } ?: 0L

    private fun rewoundHere(): Boolean = LiveRewind.rewoundLogin == login && LiveRewind.isRewound()

    /** The bar's far end and where the thumb is. */
    private fun span(): Pair<Long, Long> {
        val w = if (rewoundHere()) LiveRewind.where() else null
        val up = max(uptime(), 1L)
        if (w == null) return up to up
        return max(w.second, up) to w.first
    }

    private val backW get() = height.toFloat()
    private val liveLabel = I18n.t("LIVE")
    private val liveW get() = max(48 * d, text.measureText(liveLabel) + 18 * d)
    private val trackL get() = backW + 8 * d
    private val trackR get() = width - liveW - 10 * d

    private fun xOf(sec: Long, end: Long): Float = trackL + (trackR - trackL) * (sec.toFloat() / end).coerceIn(0f, 1f)
    private fun secOf(x: Float, end: Long): Long = (((x - trackL) / (trackR - trackL)).coerceIn(0f, 1f) * end).toLong()

    override fun onDraw(c: Canvas) {
        val h = height.toFloat()
        val cy = h / 2
        val (end, at) = span()
        val rewound = rewoundHere()
        // 30 seconds back: an arrow turning left, around "30".
        val r = h * 0.3f
        val cx = backW / 2
        c.drawArc(RectF(cx - r, cy - r, cx + r, cy + r), 200f, 270f, false, icon)
        val ax = cx + r * Math.cos(Math.toRadians(200.0)).toFloat()
        val ay = cy + r * Math.sin(Math.toRadians(200.0)).toFloat()
        c.drawPath(Path().apply { moveTo(ax - 3.5f * d, ay - 3f * d); lineTo(ax, ay); lineTo(ax + 3.5f * d, ay - 2.5f * d) }, icon)
        text.textAlign = Paint.Align.CENTER
        val size = text.textSize
        text.textSize = size * 0.75f
        c.drawText("30", cx, cy + text.textSize / 3, text)
        text.textSize = size
        // The stream, from its start to now.
        val tx = if (dragging) dragX else xOf(at, end)
        c.drawLine(trackL, cy, trackR, cy, track)
        c.drawLine(trackL, cy, tx, cy, fill)
        c.drawCircle(tx, cy, (if (dragging) 8 else 6) * d, thumb)
        // LIVE: red while live, a grey button once gone back.
        val pl = width - liveW
        pill.color = if (rewound || waiting) 0xCC53535F.toInt() else 0xFFEB0400.toInt()
        c.drawRoundRect(RectF(pl, cy - 11 * d, width - 2 * d, cy + 11 * d), 4 * d, 4 * d, pill)
        c.drawText(liveLabel, pl + (liveW - 2 * d) / 2, cy + text.textSize / 3, text)
        // While dragging or gone back: how far behind live.
        val behind = when {
            dragging -> uptime() - secOf(dragX, end)
            rewound -> uptime() - at
            else -> -1L
        }
        if (behind > 0) {
            val label = "-" + LiveRewind.clock(behind)
            val tw = text.measureText(label) + 12 * d
            if (dragging) {
                val bx = (tx - tw / 2).coerceIn(trackL, max(trackL, trackR - tw))
                val by = cy - 30 * d
                c.drawRoundRect(RectF(bx, by, bx + tw, by + 20 * d), 4 * d, 4 * d, bubble)
                c.drawText(label, bx + tw / 2, by + 14.5f * d, text)
            } else {
                text.textAlign = Paint.Align.RIGHT
                c.drawText(label, trackR, cy - 10 * d, text)
                text.textAlign = Paint.Align.CENTER
            }
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(ev: MotionEvent): Boolean {
        when (ev.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                downX = ev.x
                downOn = when {
                    ev.x < backW + 4 * d -> 1
                    ev.x > width - liveW - 4 * d -> 3
                    else -> 2
                }
                // Twitch's player would otherwise take a drag here as a pull down or a tap to hide the controls.
                parent?.requestDisallowInterceptTouchEvent(true)
                if (downOn == 2) { dragging = true; dragX = ev.x.coerceIn(trackL, trackR); invalidate() }
                return true
            }
            MotionEvent.ACTION_MOVE -> if (dragging) { dragX = ev.x.coerceIn(trackL, trackR); invalidate() }
            MotionEvent.ACTION_UP -> {
                val was = downOn
                downOn = 0
                if (dragging) {
                    dragging = false
                    val (end, _) = span()
                    goTo(secOf(dragX, end), end)
                } else if (abs(ev.x - downX) < slop) when (was) {
                    1 -> back30()
                    3 -> if (rewoundHere()) LiveRewind.backToLive(context)
                }
                invalidate()
            }
            MotionEvent.ACTION_CANCEL -> { dragging = false; downOn = 0; invalidate() }
        }
        return true
    }

    /** Dropped at [sec]: the recording plays from there, or the live stream when that is the end. */
    private fun goTo(sec: Long, end: Long) {
        val rewound = rewoundHere()
        val nearEnd = sec >= max(end, uptime()) - LiveRewind.LIVE_GAP_S
        when {
            nearEnd && rewound -> LiveRewind.backToLive(context)
            nearEnd -> {}
            rewound -> LiveRewind.seek(sec)
            else -> start(sec, 0L)
        }
    }

    private fun back30() {
        val w = if (rewoundHere()) LiveRewind.where() else null
        if (w != null) LiveRewind.seek(w.first - 30)
        else start(uptime() - 30, 30)
    }

    private fun start(at: Long?, behind: Long) {
        waiting = true
        invalidate()
        LiveRewind.goBack(context, login, at, behind) { ok, why ->
            waiting = false
            invalidate()
            if (!ok) {
                log("LR could not go back: $why")
                toast(context, "Could not go back in this stream")
            }
        }
    }
}
