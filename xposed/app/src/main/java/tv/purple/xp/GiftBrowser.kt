package tv.purple.xp

import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import de.robv.android.xposed.XC_MethodHook
import de.robv.android.xposed.XposedBridge
import de.robv.android.xposed.XposedHelpers
import de.robv.android.xposed.callbacks.XC_LoadPackage.LoadPackageParam
import org.json.JSONObject
import java.lang.ref.WeakReference
import java.lang.reflect.Method
import java.util.Collections
import java.util.WeakHashMap
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit

/**
 * Gift a Sub buttons open the streamer's page in the phone's browser instead of Twitch's in-app
 * purchase flow.
 *
 * Twitch shows gifting in two dialogs, both readable class names, and both are caught as they are
 * shown (DialogFragment.show):
 *  - SubscriptionPagerDialogFragment, the subscribe and gift sheet. Every gift button (player,
 *    chat header, hype train, leaderboard, mod dashboard) ends up opening it on its gift page, and
 *    its arguments carry the channel's login.
 *  - MeowStandardGiftSubscriptionDialogFragment, the gift started from a viewer card. Its
 *    arguments carry the channel id and the chosen viewer, so the channel's login is looked up.
 * Inside an open sheet the gift tab is a third way in, caught where the tab listener reports a
 * selection (an obfuscated class, named per version).
 *
 * The channel always comes from the dialog that was opened, so a viewer card opened for a pane of
 * the two streams screen gifts in that pane's channel. Whenever the page cannot be opened, Twitch's
 * own dialog is shown as if nothing had happened.
 */
object GiftBrowser {

    const val KEY = "gift_in_browser"

    private const val PAGER = "tv.twitch.android.shared.subscriptions.iap.SubscriptionPagerDialogFragment"
    private const val MEOW = "tv.twitch.android.shared.subscriptions.gift.meow.single_gifting.MeowStandardGiftSubscriptionDialogFragment"
    private const val GIFT_PAGE = "GiftPageType"
    private const val FALLBACK_PROBE = "https://example.com"
    private const val LOOKUP_MS = 2500L
    private const val CACHE_MS = 10 * 60 * 1000L
    private const val PRESS_GAP_MS = 1500L

    /** The pager's tab listener: onTabSelected is `c`, the tab's position is its field `d`, and the
     *  listener's own field `b` is the list of page types in tab order. */
    private val TAB_LISTENER get() = TwitchVersion.pick("dc20", "p030")

    /**
     * The three presenters Twitch's theatre can have behind its subscribe and gift buttons (they all
     * implement one interface, g9l in 31.1.2 and xll in 31.7.0): the pager that shows the subscribe
     * and gift tabs inside the screen, the single product sheet, and the one that sends the
     * subscribe flow to a web page. A button press calls their open method with the page type.
     */
    private val PRESENTERS get() = TwitchVersion.pick("zb20,fz10,jx3", "l030,on20,mz3").split(',')
    private val PAGER_PRESENTER get() = PRESENTERS[0]

    /** The router: both versions have a and c taking a page type and a channel. */
    private val ROUTER get() = TwitchVersion.pick("lh20", "c630")

    private const val CHANNEL = "tv.twitch.android.models.subscriptions.SubscriptionChannelModel"
    private const val BUTTON_META = "tv.twitch.android.models.subscriptions.SubscribeButtonTrackingMetadata"
    private const val VIEW_PAGER = "androidx.viewpager.widget.ViewPager"
    /** ViewPager.setCurrentItem(int, boolean), the same obfuscated name in both versions. */
    private const val SET_ITEM = "w"

    // ---------------------------------------------------------------- pure parts

    private val LOGIN = Regex("[a-z0-9_]{2,25}")
    private val PRODUCT = Regex("[A-Za-z0-9_]+")

    /** A Twitch login in the form Twitch uses, or null. Only these characters ever reach a URL. */
    fun cleanLogin(s: String?): String? = s?.trim()?.lowercase(Locale.ROOT)?.takeIf { LOGIN.matches(it) }

    private fun cleanProduct(s: String?): String? = s?.trim()?.takeIf { PRODUCT.matches(it) }

    /**
     * The page to open for gifting in [login]'s channel, or null when the login is unusable. With the
     * [recipient] and the channel's subscription [product] name known it is the gift checkout with
     * the viewer already filled in; otherwise the channel's gifting screen.
     */
    fun url(login: String?, recipient: String? = null, product: String? = null): String? {
        val l = cleanLogin(login) ?: return null
        val r = cleanLogin(recipient)
        val p = cleanProduct(product)
        return if (r != null && p != null) "https://www.twitch.tv/products/$p?recipient=$r"
        else "https://www.twitch.tv/subs/$l?gift=true"
    }

    class Channel(val login: String, val product: String?)

    private const val FIELDS = "id login subscriptionProducts{name tier}"

    fun lookupBody(idOrLogin: String, byId: Boolean): String {
        val q = if (byId) "query(\$v:ID!){user(id:\$v){$FIELDS}}" else "query(\$v:String!){user(login:\$v){$FIELDS}}"
        return JSONObject().put("query", q).put("variables", JSONObject().put("v", idOrLogin)).toString()
    }

    /** The channel's login and its tier 1 product name out of a lookup reply, or null. */
    fun parseChannel(json: String?): Channel? {
        val user = runCatching { JSONObject(json ?: return null).optJSONObject("data")?.optJSONObject("user") }.getOrNull() ?: return null
        val login = cleanLogin(user.optString("login")) ?: return null
        val list = user.optJSONArray("subscriptionProducts")
        var product: String? = null
        if (list != null) for (i in 0 until list.length()) {
            val o = list.optJSONObject(i) ?: continue
            if (o.optString("tier") == "1000") { product = cleanProduct(o.optString("name")); break }
        }
        return Channel(login, product)
    }

    /**
     * The package to open the page in: the phone's default browser, unless that is Twitch itself or
     * the system chooser ("android"), else the first other candidate.
     */
    fun pickBrowser(default: String?, candidates: List<String>, own: Set<String>): String? {
        fun ok(p: String?) = p != null && p != "android" && p !in own
        return if (ok(default)) default else candidates.firstOrNull { ok(it) }
    }

    // ---------------------------------------------------------------- browser

    private fun twitchPackages(ctx: Context): Set<String> = TWITCH_PKGS + ctx.packageName

    /** Starts [url] in a browser that is not Twitch. False when nothing could be started. */
    @Suppress("DEPRECATION")
    private fun openBrowser(ctx: Context, url: String): Boolean {
        val uri = Uri.parse(url)
        val own = twitchPackages(ctx)
        val pm = ctx.packageManager
        fun start(i: Intent): Boolean = runCatching { ctx.startActivity(i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)); true }.getOrDefault(false)
        val probe = Intent(Intent.ACTION_VIEW, Uri.parse(FALLBACK_PROBE)).addCategory(Intent.CATEGORY_BROWSABLE)
        val default = runCatching { pm.resolveActivity(probe, PackageManager.MATCH_DEFAULT_ONLY)?.activityInfo?.packageName }.getOrNull()
        val candidates = runCatching { pm.queryIntentActivities(probe, 0).mapNotNull { it.activityInfo?.packageName }.distinct() }.getOrDefault(emptyList())
        pickBrowser(default, candidates, own)?.let { pkg ->
            if (start(Intent(Intent.ACTION_VIEW, uri).addCategory(Intent.CATEGORY_BROWSABLE).setPackage(pkg))) return true
        }
        // No browser visible to this app: let the system pick its browser without naming one.
        if (start(Intent.makeMainSelectorActivity(Intent.ACTION_MAIN, Intent.CATEGORY_APP_BROWSER).setData(uri))) return true
        if (start(Intent(Intent.ACTION_VIEW, uri).apply {
                selector = Intent(Intent.ACTION_VIEW).addCategory(Intent.CATEGORY_BROWSABLE).setData(Uri.parse(FALLBACK_PROBE))
            })) return true
        val skip = runCatching {
            pm.queryIntentActivities(Intent(Intent.ACTION_VIEW, uri).addCategory(Intent.CATEGORY_BROWSABLE), 0)
                .mapNotNull { r -> r.activityInfo?.takeIf { it.packageName in own }?.let { ComponentName(it.packageName, it.name) } }
        }.getOrDefault(emptyList())
        val chooser = Intent.createChooser(Intent(Intent.ACTION_VIEW, uri).addCategory(Intent.CATEGORY_BROWSABLE), null)
        if (skip.isNotEmpty()) chooser.putExtra(Intent.EXTRA_EXCLUDE_COMPONENTS, skip.toTypedArray())
        return start(chooser)
    }

    private fun copy(ctx: Context, text: String) {
        runCatching {
            (ctx.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager).setPrimaryClip(ClipData.newPlainText("Username", text))
        }
    }

    private fun say(ctx: Context, msg: String) {
        runCatching { android.widget.Toast.makeText(ctx, I18n.t(msg), android.widget.Toast.LENGTH_LONG).show() }
    }

    // ---------------------------------------------------------------- lookup

    private class Cached(val channel: Channel, val at: Long)
    private val cache = ConcurrentHashMap<String, Cached>()
    private val main = Handler(Looper.getMainLooper())

    private fun cached(id: String): Channel? {
        val c = cache[id] ?: return null
        return if (android.os.SystemClock.elapsedRealtime() - c.at < CACHE_MS) c.channel else null
    }

    /** Looks the channel up off the main thread and calls [done] on it, with null when it took
     *  longer than [LOOKUP_MS] or failed. */
    private fun lookup(ctx: Context, id: String, done: (Channel?) -> Unit) {
        cached(id)?.let { done(it); return }
        val task = FutureTask {
            val reply = EmoteRepo.gqlPost(EmoteRepo.authToken(ctx), lookupBody(id, true))
            parseChannel(reply)
        }
        Thread(task, "ptv-gift-lookup").apply { isDaemon = true; start() }
        Thread {
            val ch = runCatching { task.get(LOOKUP_MS, TimeUnit.MILLISECONDS) }.getOrNull()
            if (ch != null) {
                if (cache.size > 40) cache.clear()
                cache[id] = Cached(ch, android.os.SystemClock.elapsedRealtime())
            } else {
                task.cancel(true)
                log("GS lookup for channel $id gave nothing")
            }
            main.post { done(ch) }
        }.apply { isDaemon = true; start() }
    }

    // ---------------------------------------------------------------- hooks

    private val letThrough = LetThrough()
    private val gate = PressGate(PRESS_GAP_MS, LOOKUP_MS + 3000)
    @Volatile private var pager: WeakReference<Any>? = null
    /** The channel each presenter was last told about, and the last one a pager presenter got. */
    private val channels: MutableMap<Any, Any> = Collections.synchronizedMap(WeakHashMap<Any, Any>())
    @Volatile private var lastPagerChannel: Any? = null

    private fun loginOf(model: Any?): String? =
        runCatching { model?.javaClass?.getMethod("getName")?.invoke(model) as? String }.getOrNull()

    private fun now() = android.os.SystemClock.elapsedRealtime()

    private fun enabled() = Settings.get(KEY, true)

    private fun args(f: Any): Bundle? = runCatching { f.javaClass.getMethod("getArguments").invoke(f) as? Bundle }.getOrNull()

    private fun contextOf(f: Any): Context? =
        runCatching { f.javaClass.getMethod("getActivity").invoke(f) as? Context }.getOrNull() ?: Settings.ctx()

    private fun cancel(p: XC_MethodHook.MethodHookParam) {
        p.result = if ((p.method as? Method)?.returnType == Int::class.javaPrimitiveType) 0 else null
    }

    /**
     * Whether Twitch's dialog can still be shown by a late call: its activity is alive and its
     * fragment manager has not saved its state (which is also true once the activity is stopped).
     * The commit behind show runs on a later frame, so a refusal there cannot be caught here.
     * `W` is the manager's isStateSaved in both supported versions.
     */
    private fun canShow(f: Any): Boolean {
        val act = runCatching { f.javaClass.getMethod("getActivity").invoke(f) as? Activity }.getOrNull() ?: return false
        if (act.isFinishing || act.isDestroyed) return false
        val saved = runCatching {
            val fm = act.javaClass.getMethod("getSupportFragmentManager").invoke(act)!!
            fm.javaClass.getMethod("W").invoke(fm) as Boolean
        }.getOrNull()
        return saved != true
    }

    /** Gives [f] back to Twitch by running the show that was cancelled, if it is still safe to. */
    private fun showAgain(method: Method, f: Any, callArgs: Array<Any?>) {
        letThrough.add(f)
        if (!canShow(f)) { log("GS gift dialog dropped, its screen is gone or saved"); return }
        runCatching { XposedBridge.invokeOriginalMethod(method, f, callArgs) }.onFailure { log("GS fallback show failed: ${it.cause ?: it}") }
    }

    fun install(lp: LoadPackageParam) {
        val cl = lp.classLoader
        val show = object : XC_MethodHook() {
            override fun beforeHookedMethod(p: MethodHookParam) {
                runCatching { onShow(p) }.onFailure { log("GS show hook failed: $it") }
            }
        }
        var hooked = 0
        for (name in listOf("androidx.fragment.app.DialogFragment", "tv.twitch.android.core.fragments.TwitchDialogFragment")) {
            val c = runCatching { cl.loadClass(name) }.getOrNull() ?: continue
            for (m in c.declaredMethods) {
                if ((m.name == "show" || m.name == "showNow") && m.parameterTypes.size == 2 && m.parameterTypes[1] == String::class.java) {
                    XposedBridge.hookMethod(m, show)
                    hooked++
                }
            }
        }
        log("GS dialog show hooks: $hooked")
        runCatching {
            val tabs = cl.loadClass(TAB_LISTENER)
            XposedBridge.hookAllMethods(tabs, "c", object : XC_MethodHook() {
                override fun beforeHookedMethod(p: MethodHookParam) {
                    runCatching { onTab(p) }.onFailure { log("GS tab hook failed: $it") }
                }
            })
            log("GS gift tab hook on ${tabs.name}")
        }.onFailure { log("GS gift tab hook missing (${TAB_LISTENER}): $it") }
        installPresenters(cl)
        installRouter(cl)
    }

    /** Whether [m] has the parameters of the presenters' open method: a page type and three models. */
    private fun isOpenMethod(m: Method): Boolean {
        val t = m.parameterTypes
        return t.size == 4 && Enum::class.java.isAssignableFrom(t[0]) && t[1].name == BUTTON_META &&
            m.returnType == Void.TYPE
    }

    private fun installPresenters(cl: ClassLoader) {
        for (name in PRESENTERS) {
            runCatching {
                val c = cl.loadClass(name)
                var open = 0
                var told = 0
                for (m in c.declaredMethods) {
                    if (isOpenMethod(m)) {
                        XposedBridge.hookMethod(m, object : XC_MethodHook() {
                            override fun beforeHookedMethod(p: MethodHookParam) {
                                runCatching { onPresenterOpen(p, c.name) }.onFailure { log("GS presenter hook failed: $it") }
                            }
                        })
                        open++
                    } else if (m.parameterTypes.size == 1 && m.parameterTypes[0].name == CHANNEL && m.returnType == Void.TYPE) {
                        XposedBridge.hookMethod(m, object : XC_MethodHook() {
                            override fun beforeHookedMethod(p: MethodHookParam) {
                                val model = p.args.getOrNull(0) ?: return
                                p.thisObject?.let { channels[it] = model }
                                if (c.name == PAGER_PRESENTER) lastPagerChannel = model
                            }
                        })
                        told++
                    }
                }
                log("GS presenter ${c.name}: open hooks $open, channel hooks $told")
            }.onFailure { log("GS presenter $name not hooked: $it") }
        }
    }

    /** A press on a subscribe or gift button, before the screen has moved: gift page only. */
    private fun onPresenterOpen(p: XC_MethodHook.MethodHookParam, source: String) {
        if (!enabled()) return
        val page = (p.args.getOrNull(0) as? Enum<*>)?.name ?: return
        if (page != GIFT_PAGE) { log("GS open source=$source page=$page left to Twitch"); return }
        // Only the channel this very presenter holds: another one's could be a different streamer.
        redirect(p, source, page, loginOf(p.thisObject?.let { channels[it] }))
    }

    private fun installRouter(cl: ClassLoader) {
        runCatching {
            val c = cl.loadClass(ROUTER)
            var n = 0
            for (m in c.declaredMethods) {
                val t = m.parameterTypes
                val page = t.indexOfFirst { Enum::class.java.isAssignableFrom(it) }
                val chan = t.indexOfFirst { it.name == CHANNEL }
                if (page < 0 || chan < 0 || m.returnType != Void.TYPE) continue
                XposedBridge.hookMethod(m, object : XC_MethodHook() {
                    override fun beforeHookedMethod(p: MethodHookParam) {
                        runCatching {
                            if (!enabled()) return
                            val name = (p.args[page] as? Enum<*>)?.name ?: return
                            if (name != GIFT_PAGE) return
                            redirect(p, "router.${m.name}", name, loginOf(p.args[chan]))
                        }.onFailure { log("GS router hook failed: $it") }
                    }
                })
                n++
            }
            log("GS router ${c.name}: $n hooks")
        }.onFailure { log("GS router $ROUTER not hooked: $it") }
    }

    /**
     * Opens the channel's gift page in the browser for a call that was about to open Twitch's own
     * screen, and cancels that call. When the login or a browser is missing the call goes on.
     */
    private fun redirect(p: XC_MethodHook.MethodHookParam, source: String, page: String, login: String?) {
        val url = url(login)
        val ctx = Settings.ctx()
        if (url == null || ctx == null) { log("GS open source=$source page=$page channel=${login ?: "?"} no usable channel, left to Twitch"); return }
        if (!gate.begin(now())) { log("GS open source=$source page=$page channel=$login swallowed, one is already open"); p.result = null; return }
        val opened = openBrowser(ctx, url)
        gate.end(now(), opened)
        if (opened) { log("GS open source=$source page=$page channel=$login opened in the browser"); p.result = null }
        else log("GS open source=$source page=$page channel=$login no browser, left to Twitch")
    }

    private fun onShow(p: XC_MethodHook.MethodHookParam) {
        if (!enabled()) return
        val f = p.thisObject ?: return
        if (letThrough.has(f)) return
        when (f.javaClass.name) {
            PAGER -> onPager(p, f)
            MEOW -> onMeow(p, f)
        }
    }

    /** The subscribe and gift sheet. Only its gift page is replaced. */
    private fun onPager(p: XC_MethodHook.MethodHookParam, f: Any) {
        val a = args(f) ?: return
        val gift = (runCatching { a.getSerializable("subscriptionPage") }.getOrNull() as? Enum<*>)?.name == GIFT_PAGE
        if (!gift) { pager = WeakReference(f); return }
        val ctx = contextOf(f)
        val url = url(a.getString("channelName"))
        if (ctx == null || url == null) { log("GS open source=pager-dialog page=Gift channel=${a.getString("channelName") ?: "?"} no usable channel, left to Twitch"); letThrough.add(f); return }
        if (!gate.begin(now())) { cancel(p); return }
        val opened = openBrowser(ctx, url)
        gate.end(now(), opened)
        if (opened) { cancel(p); log("GS open source=pager-dialog page=Gift channel=${a.getString("channelName")} opened in the browser") }
        else { log("GS open source=pager-dialog page=Gift no browser, left to Twitch"); letThrough.add(f) }
    }

    /** The gift started from a viewer card: the channel is only known by its id. */
    private fun onMeow(p: XC_MethodHook.MethodHookParam, f: Any) {
        val a = args(f)
        val ctx = contextOf(f)
        val id = a?.getString("tuidChannelIdString")?.takeIf { s -> s.isNotEmpty() && s.all { it.isDigit() } }
            ?: a?.getInt("channelId", 0)?.takeIf { it > 0 }?.toString()
        if (a == null || ctx == null || id == null) { log("GS viewer card gift has no channel id"); letThrough.add(f); return }
        val recipient = cleanLogin(a.getString("loginUsername"))
        val shown = a.getString("displayName")?.trim()?.takeIf { it.isNotEmpty() && it.length <= 40 } ?: recipient
        if (!gate.begin(now())) { cancel(p); return }
        val known = cached(id)
        if (known != null) {
            val ok = openForViewer(ctx, known, recipient, shown)
            gate.end(now(), ok)
            if (ok) cancel(p) else letThrough.add(f)
            return
        }
        val method = p.method as Method
        val callArgs = p.args
        cancel(p)
        lookup(ctx, id) { ch ->
            val ok = ch != null && openForViewer(ctx, ch, recipient, shown)
            gate.end(now(), ok)
            if (!ok) { log("GS viewer card gift left to Twitch"); showAgain(method, f, callArgs) }
        }
    }

    /** Opens the page for a gift from a viewer card, and copies the viewer's name when there is one. */
    private fun openForViewer(ctx: Context, ch: Channel, recipient: String?, shown: String?): Boolean {
        val url = url(ch.login, recipient, ch.product) ?: return false
        if (!openBrowser(ctx, url)) return false
        log("GS open source=viewer-card page=Gift channel=${ch.login} recipient=${recipient ?: "?"} opened in the browser")
        if (recipient != null) {
            copy(ctx, recipient)
            say(ctx, if (url.contains("/products/")) "Gift for $shown. Their name is copied too, in case you need it"
            else "Copied $recipient. Tap Gift a specific viewer and paste it")
        }
        return true
    }

    /** The gift tab inside a subscribe sheet, whether it is a dialog or sits in the screen. */
    private fun onTab(p: XC_MethodHook.MethodHookParam) {
        if (!enabled()) return
        val tab = p.args.getOrNull(0) ?: return
        val pos = XposedHelpers.getIntField(tab, "d")
        val types = XposedHelpers.getObjectField(p.thisObject, "b") as? List<*> ?: return
        if ((types.getOrNull(pos) as? Enum<*>)?.name != GIFT_PAGE) return
        val sheet = pager?.get()?.takeIf { runCatching { it.javaClass.getMethod("isAdded").invoke(it) as Boolean }.getOrDefault(false) }
        val login = if (sheet != null) args(sheet)?.getString("channelName") else loginOf(lastPagerChannel)
        val url = url(login)
        val ctx = Settings.ctx()
        if (url == null || ctx == null) { log("GS open source=gift-tab page=Gift channel=${login ?: "?"} no usable channel, left to Twitch"); return }
        if (!gate.begin(now())) { log("GS open source=gift-tab page=Gift channel=$login swallowed"); p.result = null; return }
        val opened = openBrowser(ctx, url)
        gate.end(now(), opened)
        if (!opened) { log("GS open source=gift-tab page=Gift channel=$login no browser, left to Twitch"); return }
        p.result = null
        log("GS open source=gift-tab page=Gift channel=$login opened in the browser, back to the subscribe tab")
        val back = types.indexOfFirst { (it as? Enum<*>)?.name != GIFT_PAGE }
        val view = runCatching { XposedHelpers.getObjectField(p.thisObject, "a") }.getOrNull()
        main.post { runCatching { showTab(view, back) }.onFailure { log("GS tab revert failed: $it") } }
    }

    /** Puts the sheet's pager back on [index], the page that was showing before the gift tab was tapped. */
    private fun showTab(view: Any?, index: Int) {
        if (view == null || index < 0) return
        val field = view.javaClass.declaredFields.firstOrNull { it.type.name == VIEW_PAGER } ?: return
        field.isAccessible = true
        val pager = field.get(view) ?: return
        pager.javaClass.getMethod(SET_ITEM, Int::class.javaPrimitiveType, Boolean::class.javaPrimitiveType).invoke(pager, index, false)
    }
}
