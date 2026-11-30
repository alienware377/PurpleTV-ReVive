package tv.purple.xp

import android.content.Context
import android.os.SystemClock
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit

/**
 * Twitch tells the account the moment a bonus chest appears: a "claim-available" event on the
 * "community-points-user-v1.<own user id>" PubSub topic, the one the app itself listens to. This
 * passes each one to [onClaim], so the chest is claimed at once instead of at the next poll.
 *
 * The connection is only held while [ChannelPoints] has a channel being watched, and is closed two
 * minutes after the last one. Connection work runs on one private thread; [onClaim] is called on it
 * and must not block.
 */
internal object PointsPubSub {

    private const val URL = "wss://pubsub-edge.twitch.tv/v1"
    private const val PING_EVERY_S = 240L
    private const val PONG_WAIT_S = 20L
    private const val IDLE_CLOSE_S = 120L
    private const val REFUSED_WAIT_MS = 5 * 60_000L
    private const val ASK_AGAIN_MS = 60_000L
    private val BACKOFF_S = longArrayOf(1, 2, 4, 8, 16, 30, 60)

    @Volatile var onClaim: ((PointsLogic.Push) -> Unit)? = null

    private val loop = Executors.newSingleThreadScheduledExecutor { r ->
        Thread(r, "ptv-points-pubsub").apply { isDaemon = true }
    }

    // --- loop thread only ---
    private var appCtx: Context? = null
    private var topic: String? = null
    private var wanted = false
    private var ws: WebSocket? = null
    private var gen = 0
    private var failures = 0
    private var blockedUntil = 0L
    private var lastNote = ""
    private var askedToken = ""
    private var askedId = ""
    private var askedAt = 0L
    private var retry: ScheduledFuture<*>? = null
    private var pinger: ScheduledFuture<*>? = null
    private var pongWait: ScheduledFuture<*>? = null
    private var idleClose: ScheduledFuture<*>? = null

    /** Called each round by the claimer: [on] while a channel is being watched. */
    fun want(ctx: Context, on: Boolean) {
        val app = ctx.applicationContext ?: ctx
        loop.execute {
            safe {
                appCtx = app
                wanted = on
                if (on) {
                    idleClose?.cancel(false); idleClose = null
                    val want = topicFor(app)
                    if (ws != null && want != topic) close()
                    if (ws == null && retry == null) connect(want)
                } else if (idleClose == null && (ws != null || retry != null)) {
                    idleClose = loop.schedule({ safe { idleClose = null; if (!wanted) close() } }, IDLE_CLOSE_S, TimeUnit.SECONDS)
                }
            }
        }
    }

    private fun topicFor(ctx: Context): String? {
        val uid = accountId(ctx)
        return if (uid.isBlank()) null else "community-points-user-v1.$uid"
    }

    /**
     * The account's id: what Twitch keeps on the device, else asked from Twitch once per token and
     * remembered. A failed ask is repeated at most once a minute. Loop thread only.
     */
    private fun accountId(ctx: Context): String {
        val stored = runCatching { EmoteRepo.ownUserId(ctx) }.getOrDefault("")
        if (stored.isNotBlank()) return stored
        val token = runCatching { EmoteRepo.authToken(ctx) }.getOrDefault("")
        if (token.isBlank()) return ""
        val now = SystemClock.elapsedRealtime()
        if (token == askedToken) {
            if (askedId.isNotEmpty() || now - askedAt < ASK_AGAIN_MS) return askedId
        }
        askedToken = token; askedId = ""; askedAt = now
        val reply = EmoteRepo.gqlPostStatus(token, JSONObject().put("query", PointsLogic.CURRENT_USER_QUERY).toString())
        askedId = PointsLogic.parseCurrentUser(reply.code, reply.body)
        if (askedId.isEmpty()) note("account id not found on the device or from Twitch yet (${if (reply.code > 0) "HTTP ${reply.code}" else reply.error ?: "no answer"})")
        return askedId
    }

    private fun note(text: String) {
        if (text == lastNote) return
        lastNote = text
        log("CP push: $text")
    }

    private fun connect(want: String?) {
        if (SystemClock.elapsedRealtime() < blockedUntil) return
        if (want == null) { note("no account id yet, polling only"); return }
        topic = want
        retry = null
        val my = ++gen
        ws = runCatching { EmoteRepo.webSocket(URL, Conn(my)) }.onFailure { note("connect failed: ${it.javaClass.simpleName}") }.getOrNull()
        if (ws == null) { dropped(my); return }
        if (pinger == null)
            pinger = loop.scheduleWithFixedDelay({ safe { ping() } }, PING_EVERY_S, PING_EVERY_S, TimeUnit.SECONDS)
    }

    private fun close() {
        gen++
        retry?.cancel(false); retry = null
        pinger?.cancel(false); pinger = null
        pongWait?.cancel(false); pongWait = null
        idleClose?.cancel(false); idleClose = null
        runCatching { ws?.close(1000, null) }
        ws = null
        failures = 0
    }

    private fun listen() {
        val s = ws ?: return
        val t = topic ?: return
        val token = appCtx?.let { c -> runCatching { EmoteRepo.authToken(c) }.getOrDefault("") }.orEmpty()
        val data = JSONObject().put("topics", JSONArray().put(t))
        if (token.isNotBlank()) data.put("auth_token", token)
        s.send(JSONObject().put("type", "LISTEN").put("nonce", "ptv${System.nanoTime()}").put("data", data).toString())
    }

    private fun ping() {
        val s = ws ?: return
        val my = gen
        s.send("{\"type\":\"PING\"}")
        pongWait?.cancel(false)
        pongWait = loop.schedule({ safe { if (my == gen) restart(my) } }, PONG_WAIT_S, TimeUnit.SECONDS)
    }

    private fun restart(my: Int) {
        if (my != gen) return
        runCatching { ws?.cancel() }
        dropped(my)
    }

    private fun dropped(my: Int) {
        if (my != gen) return
        gen++
        ws = null
        pongWait?.cancel(false); pongWait = null
        if (!wanted || retry != null) return
        val wait = BACKOFF_S[failures.coerceAtMost(BACKOFF_S.size - 1)]
        failures++
        retry = loop.schedule({ safe { retry = null; if (ws == null && wanted) connect(appCtx?.let { topicFor(it) }) } }, wait, TimeUnit.SECONDS)
    }

    private fun frame(my: Int, text: String) {
        if (my != gen) return
        val o = runCatching { JSONObject(text) }.getOrNull() ?: return
        when (o.optString("type")) {
            "PONG" -> { pongWait?.cancel(false); pongWait = null }
            "RECONNECT" -> restart(my)
            "RESPONSE" -> {
                failures = 0
                val error = o.optString("error")
                if (error.isEmpty()) note("listening for bonus chests")
                else {
                    note("Twitch refused the listen ($error), polling only")
                    blockedUntil = SystemClock.elapsedRealtime() + REFUSED_WAIT_MS
                    close()
                }
            }
            "MESSAGE" -> {
                val data = o.optJSONObject("data") ?: return
                if (data.optString("topic") != topic) return
                val push = PointsLogic.parsePush(data.optString("message")) ?: return
                onClaim?.invoke(push)
            }
        }
    }

    private class Conn(private val my: Int) : WebSocketListener() {
        override fun onOpen(webSocket: WebSocket, response: Response) {
            loop.execute { safe { if (my == gen) listen() } }
        }
        override fun onMessage(webSocket: WebSocket, text: String) { loop.execute { safe { frame(my, text) } } }
        override fun onClosed(webSocket: WebSocket, code: Int, reason: String) { loop.execute { safe { dropped(my) } } }
        override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) { loop.execute { safe { dropped(my) } } }
    }

    private inline fun safe(block: () -> Unit) {
        try { block() } catch (t: Throwable) { log("CP push error: ${t.javaClass.simpleName}") }
    }
}
