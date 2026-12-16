package tv.purple.xp

import android.content.Context
import android.net.ConnectivityManager
import android.os.SystemClock
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.util.UUID

/**
 * Online translation, off unless picked in settings: the line to translate is sent to the one
 * service picked (Google Translate or Yandex Translate, through the free addresses their own
 * apps and pages use) and nowhere else. Asked before the phone's own models. When it does not
 * answer, it rests for a while and the phone's own models take over when they are downloaded.
 */
object OnlineTranslate : Translator.Engine {

    const val KEY = "tr_online"
    const val OFF = 0
    const val GOOGLE = 1
    const val YANDEX = 2
    /** As the language to translate from: the service finds it itself. */
    const val AUTO = "auto"

    private const val CONNECT_MS = 4_000
    private const val READ_MS = 6_000
    /** How long it rests after the service failed or said no. */
    private const val REST_MS = 2 * 60_000L
    /** Google turns away Android's own HTTP name ("Dalvik/...") with "too many requests". */
    private const val AGENT = "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Mobile Safari/537.36"

    @Volatile private var restUntil = 0L
    @Volatile private var saidRest = false
    /** Yandex wants an id per app install; a new one each run is enough. */
    private val yandexId by lazy { UUID.randomUUID().toString().replace("-", "") + "-0-0" }

    override val id = "online"

    fun service(): Int = Settings.getInt(KEY, OFF)

    override fun targets(): Set<String> = Translator.LANGUAGES.map { it.code }.toSet()

    override fun ready(ctx: Context, from: String, to: String): Boolean = readyInto(ctx, to)

    override fun readyInto(ctx: Context, to: String): Boolean =
        service() != OFF && SystemClock.uptimeMillis() >= restUntil && online(ctx)

    private fun online(ctx: Context): Boolean = runCatching {
        (ctx.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager).activeNetwork != null
    }.getOrDefault(true)

    override fun translate(ctx: Context, text: String, from: String, to: String, cancel: () -> Boolean): String? {
        val s = service()
        if (s == OFF || cancel()) return null
        return try {
            val out = when (s) {
                GOOGLE -> google(text, from, to)
                YANDEX -> yandex(text, from, to)
                else -> null
            }
            if (out != null) saidRest = false
            out
        } catch (t: Throwable) {
            rest(t.javaClass.simpleName + (t.message?.let { ": $it" } ?: ""))
            null
        }
    }

    override fun unload() {}

    private fun rest(why: String) {
        restUntil = SystemClock.uptimeMillis() + REST_MS
        if (!saidRest) { saidRest = true; log("TR online ${name(service())} not answering ($why), resting ${REST_MS / 1000} s") }
    }

    fun name(s: Int): String = when (s) { GOOGLE -> "Google"; YANDEX -> "Yandex"; else -> "off" }

    // ---- Google ----

    /** Google's names where they differ from ours. */
    private fun googleCode(c: String): String = when (c) { "zh" -> "zh-CN"; "he" -> "iw"; else -> c }

    private fun google(text: String, from: String, to: String): String? {
        val url = "https://translate.googleapis.com/translate_a/single?client=gtx&dt=t" +
            "&sl=" + enc(googleCode(from)) + "&tl=" + enc(googleCode(to))
        return parseGoogle(post(url, "q=" + enc(text)))
    }

    /** The translated text from Google's answer: the first part of each piece, joined. */
    fun parseGoogle(body: String?): String? {
        val parts = runCatching { JSONArray(body ?: return null).optJSONArray(0) }.getOrNull() ?: return null
        val sb = StringBuilder()
        for (i in 0 until parts.length()) {
            val p = parts.optJSONArray(i) ?: continue
            val s = p.opt(0) as? String ?: continue
            sb.append(s)
        }
        return sb.toString().trim().ifEmpty { null }
    }

    // ---- Yandex ----

    private fun yandex(text: String, from: String, to: String): String? {
        val url = "https://translate.yandex.net/api/v1/tr.json/translate?srv=android&id=" + enc(yandexId)
        return parseYandex(post(url, "text=" + enc(text) + "&lang=" + enc(if (from == AUTO) to else "$from-$to")))
    }

    fun parseYandex(body: String?): String? {
        val o = runCatching { JSONObject(body ?: return null) }.getOrNull() ?: return null
        if (o.optInt("code") != 200) return null
        val a = o.optJSONArray("text") ?: return null
        val sb = StringBuilder()
        for (i in 0 until a.length()) sb.append(a.optString(i))
        return sb.toString().trim().ifEmpty { null }
    }

    // ---- the request ----

    private fun post(url: String, form: String): String {
        val c = URL(url).openConnection() as HttpURLConnection
        try {
            c.connectTimeout = CONNECT_MS
            c.readTimeout = READ_MS
            c.requestMethod = "POST"
            c.doOutput = true
            c.setRequestProperty("Content-Type", "application/x-www-form-urlencoded; charset=UTF-8")
            c.setRequestProperty("User-Agent", AGENT)
            c.outputStream.use { it.write(form.toByteArray(Charsets.UTF_8)) }
            val code = c.responseCode
            if (code != 200) error("HTTP $code")
            return c.inputStream.use { it.readBytes().toString(Charsets.UTF_8) }
        } finally {
            c.disconnect()
        }
    }

    private fun enc(s: String): String = URLEncoder.encode(s, "UTF-8")
}
