package tv.purple.xp

import android.app.Activity
import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.Parcelable
import de.robv.android.xposed.XC_MethodHook
import de.robv.android.xposed.XposedBridge
import de.robv.android.xposed.callbacks.XC_LoadPackage.LoadPackageParam
import java.util.concurrent.ConcurrentHashMap

/**
 * Twitch's own cards and sheets, opened for a two-streams pane's channel: viewer card, emote card,
 * GIF card, chat settings and the main settings screen. They are the same screens the normal chat
 * opens, so anything that changes them carries over. Each call answers false when it could not
 * open, and the pane falls back on what it did before.
 */
internal object DualCards {

    private class Names(
        val activity: String, val fm: String, val route: String, val navigator: String,
        val viewer: String, val emote: String, val chat: String, val gifHost: String, val gifMake: String,
        val rewardsVm: String,
    )

    private val V317 = Names("androidx.fragment.app.r", "androidx.fragment.app.y", "bhr", "B", "mgr", "ker", "ldr", "qpr", "G", "xq9")
    private val V31 = Names("androidx.fragment.app.n", "androidx.fragment.app.u", "o3r", "O", "a3r", "y0r", "zzq", "qgv", "s0", "qm9")

    private fun names() = if (TwitchVersion.atLeast317()) V317 else V31

    private const val FLAG_CHAT_ACTIONS = 0x400
    private const val SETTINGS = "tv.twitch.android.settings.SettingsActivity"
    private const val CODE_SETTINGS = 30

    private val main = Handler(Looper.getMainLooper())
    private val mentions = ConcurrentHashMap<String, (String) -> Unit>()

    private const val FRAGMENT = "androidx.fragment.app.m"
    private const val RECORD = "androidx.fragment.app.a"
    private const val PICKER = "tv.twitch.android.shared.emotes.emotepicker.EmotePickerFragment"
    private const val REWARDS = "tv.twitch.android.feature.theatre.vertical.rewards.CommunityPointsRewardsFragment"
    private const val INFO = "tv.twitch.android.shared.emotes.emotepicker.compose.SimpleChannelInfo"
    private const val STATUS = "tv.twitch.android.models.chat.ChatUserStatus"
    private const val PICK_KEY = "EmotePickerFragment_result"
    private const val SHEET_TAG = "ptv_dual_sheet"
    private const val POINTS_MODEL = "tv.twitch.android.models.communitypoints.CommunityPointsModel"
    private const val REWARD = "tv.twitch.android.models.communitypoints.CommunityPointsReward"
    private const val SETTINGS_CLS = "tv.twitch.android.shared.community.points.core.ChannelSettings"
    private const val CUSTOM_SHEET = "tv.twitch.android.shared.community.points.custom.CommunityPointsCustomFragment"
    private const val CUSTOM_ARGS = "tv.twitch.android.shared.community.points.custom.CommunityPointsCustomFragment\$Arguments"
    private const val CUSTOM_MODEL = "tv.twitch.android.models.communitypoints.RewardFlowCustomModel"
    private const val CUSTOM_ARG_KEY = "CommunityPointsCustomRewardArguments"
    private const val CUSTOM_RESULT_KEY = "CommunityPointsCustomRewardBottomSheetRequestKey"
    private const val CUSTOM_TAG = "ptv_dual_reward"

    /** The picker or rewards panel open inside the two-streams screen, and who gets its picks. */
    @Volatile private var sheet: Any? = null
    @Volatile private var onPick: ((String, String?) -> Unit)? = null
    /** Who is told when a reward is tapped in the rewards panel. */
    @Volatile private var onReward: ((DualRedeem.Pick) -> Unit)? = null
    /** Twitch's own confirm sheet for a streamer's reward, while it is up, and what to do when it closes. */
    @Volatile private var customSheet: Any? = null
    @Volatile private var onCustomClosed: (() -> Unit)? = null

    /** The viewer card answers through a fragment result under the key it was opened with. */
    fun install(lp: LoadPackageParam) {
        val fm = lp.classLoader.loadClass(names().fm)
        val set = fm.getDeclaredMethod("o0", Bundle::class.java, String::class.java)
        XposedBridge.hookMethod(set, object : XC_MethodHook() {
            override fun beforeHookedMethod(p: MethodHookParam) {
                val key = p.args[1] as? String ?: return
                if (key == CUSTOM_RESULT_KEY) {
                    if (customSheet == null) return
                    p.result = null
                    val b = p.args[0] as? Bundle
                    val redeemed = runCatching {
                        b?.classLoader = lp.classLoader
                        @Suppress("DEPRECATION") b?.getParcelable<Parcelable>(key)?.javaClass?.name?.endsWith("\$Dismiss") == true
                    }.getOrDefault(false)
                    main.post { closeCustom(redeemed) }
                    return
                }
                if (key == PICK_KEY) {
                    val pick = onPick ?: return
                    p.result = null
                    val b = p.args[0] as? Bundle ?: return
                    val action = b.getString("action") ?: return
                    val code = b.getString("emote_code")
                    main.post { pick(action, code) }
                    return
                }
                val to = mentions[key] ?: return
                p.result = null
                val b = p.args[0] as? Bundle ?: return
                runCatching {
                    b.classLoader = lp.classLoader
                    @Suppress("DEPRECATION") val r = b.getParcelable<Parcelable>(key) ?: return
                    if (r.javaClass.simpleName != "MentionInChat\$AppendUsernameAndFocusKeyboard" &&
                        !r.javaClass.name.endsWith("MentionInChat\$AppendUsernameAndFocusKeyboard")) return
                    val who = r.javaClass.getMethod("getUsername").invoke(r) as? String ?: return
                    main.post { to(who) }
                }.onFailure { log("DV card answer failed: $it") }
            }
        })
        // Twitch's rewards panel expects to sit inside its stream screen; here it is its own parent.
        XposedBridge.hookMethod(lp.classLoader.loadClass(FRAGMENT).getMethod("requireParentFragment"), object : XC_MethodHook() {
            override fun beforeHookedMethod(p: MethodHookParam) { if (p.thisObject === sheet) p.result = p.thisObject }
        })
        runCatching { DualBits.install(lp) }.onFailure { log("DB install failed: $it") }
        runCatching { hookRewardTap(lp.classLoader) }.onFailure { log("DV reward tap hook failed: $it") }
        log("DV cards ready")
    }

    /**
     * Twitch's rewards panel turns a tap into a reward-selected effect on its ViewModel and expects the
     * theatre that hosts it to act on that, which it does through the chat's message box, a confirm
     * sheet and an emote picker. Here nothing listens, and the step before it also waits for the
     * sub-only state of Twitch's own chat, so a tap did nothing. Taps in our panel are taken before
     * that step and sent to [onReward]. The ViewModel's click method is the one that takes a reward
     * and the coroutine continuation; a null reward is the coroutine resuming, which is left alone.
     *
     * The ViewModel also filters the list down to what the app's own theatre can handle (rewards
     * that ask for text only show when an experiment is on). Every kind has a sheet in [DualRedeem],
     * so in our panel that filter lets them all through.
     */
    private fun hookRewardTap(cl: ClassLoader) {
        val vm = cl.loadClass(names().rewardsVm)
        val reward = cl.loadClass(REWARD)
        val lazy = cl.loadClass("kotlin.Lazy")
        val click = vm.declaredMethods.firstOrNull {
            it.parameterTypes.size == 2 && it.parameterTypes[0] == reward && it.returnType == Any::class.java
        } ?: error("no reward click method in ${vm.name}")
        val listed = vm.declaredMethods.firstOrNull {
            it.parameterTypes.size == 1 && it.parameterTypes[0] == reward && it.returnType == java.lang.Boolean.TYPE
        }
        if (listed != null) XposedBridge.hookMethod(listed, object : XC_MethodHook() {
            override fun afterHookedMethod(p: MethodHookParam) {
                if (p.result == true || onReward == null) return
                val panel = sheet ?: return
                val r = p.args[0] ?: return
                runCatching {
                    if (DualRedeem.supports(r) && ownsViewModel(panel, p.thisObject, lazy)) p.result = true
                }
            }
        }) else log("DV reward list filter not found in ${vm.name}")
        XposedBridge.hookMethod(click, object : XC_MethodHook() {
            override fun beforeHookedMethod(p: MethodHookParam) {
                val to = onReward ?: return
                val panel = sheet ?: return
                val picked = p.args[0] ?: return
                runCatching {
                    if (!ownsViewModel(panel, p.thisObject, lazy)) return
                    val model = modelOf(p.thisObject)
                    val pick = DualRedeem.Pick(picked, model, settingsOf(p.thisObject, model))
                    p.result = null
                    log("DV reward tap seen: ${picked.javaClass.simpleName}, points data ${if (model != null) "read" else "missing"}")
                    main.post { to(pick) }
                }.onFailure { log("DV reward tap failed: ${it.cause ?: it}") }
            }
        })
    }

    /**
     * The panel gets its ViewModel from a lazy field; ours is the one that field holds. The app's build
     * renames the interface's isInitialized, so its two methods are told apart by what they return.
     */
    private fun ownsViewModel(panel: Any, vm: Any, lazy: Class<*>): Boolean {
        val value = lazy.methods.firstOrNull { it.parameterTypes.isEmpty() && it.returnType == Any::class.java } ?: return false
        val ready = lazy.methods.firstOrNull { it.parameterTypes.isEmpty() && it.returnType == java.lang.Boolean.TYPE }
        for (f in panel.javaClass.declaredFields) {
            if (!lazy.isAssignableFrom(f.type)) continue
            f.isAccessible = true
            val l = f.get(panel) ?: continue
            if (ready != null && ready.invoke(l) != true) continue
            if (value.invoke(l) === vm) return true
        }
        return false
    }

    /** The points data the panel is showing, found in the ViewModel's state by its type. */
    private fun modelOf(vm: Any): Any? {
        for (f in vm.javaClass.declaredFields) {
            if (java.lang.reflect.Modifier.isStatic(f.modifiers)) continue
            f.isAccessible = true
            val flow = f.get(vm) ?: continue
            val read = runCatching { flow.javaClass.getMethod("getValue").apply { isAccessible = true } }.getOrNull() ?: continue
            if (read.returnType != Any::class.java) continue
            val state = runCatching { read.invoke(flow) }.getOrNull() ?: continue
            for (g in state.javaClass.declaredFields) {
                if (g.type.name != POINTS_MODEL) continue
                g.isAccessible = true
                return g.get(state)
            }
        }
        return null
    }

    /** Twitch's own channel settings object for that data, from the static helper the ViewModel has for it. */
    private fun settingsOf(vm: Any, model: Any?): Any? {
        if (model == null) return null
        val make = vm.javaClass.declaredMethods.firstOrNull {
            java.lang.reflect.Modifier.isStatic(it.modifiers) && it.parameterTypes.size == 1 &&
                it.parameterTypes[0].name == POINTS_MODEL && it.returnType.name == SETTINGS_CLS
        } ?: return null
        make.isAccessible = true
        return make.invoke(null, model)
    }

    fun forget(key: String) { mentions.remove(key) }

    private fun open(act: Activity, route: Any): Boolean {
        val n = names()
        val cl = act.classLoader
        val nav = act.javaClass.getMethod(n.navigator).invoke(act) ?: return false
        nav.javaClass.getMethod("d", cl.loadClass(n.activity), cl.loadClass(n.route)).invoke(nav, act, route)
        return true
    }

    private inline fun attempt(what: String, block: () -> Boolean): Boolean =
        runCatching(block).onFailure { log("DV $what failed: ${it.cause ?: it}") }.getOrDefault(false)

    fun viewer(act: Activity, key: String, channelId: String, userId: String, login: String, ownId: String,
               isMod: Boolean, isOwner: Boolean, messageId: String, message: String, onMention: (String) -> Unit): Boolean =
        attempt("viewer card") {
            val s = String::class.java
            val z = Boolean::class.javaPrimitiveType
            val c = act.classLoader.loadClass(names().viewer).getConstructor(
                s, s, s, s, z, z, s, s, s, s, Int::class.javaPrimitiveType)
            mentions[key] = onMention
            open(act, c.newInstance(channelId, userId, login, ownId, isMod, isOwner, messageId, "", message, key, FLAG_CHAT_ACTIONS))
        }

    fun emote(act: Activity, emoteId: String, channelId: String, channelName: String, messageId: String?, userId: String?): Boolean =
        attempt("emote card") {
            val cl = act.classLoader
            val s = String::class.java
            val meta = cl.loadClass("tv.twitch.android.models.emotecard.EmoteCardTrackingMetadata")
                .getConstructor(s, s, s, s, s).newInstance(channelId, channelName, "chat", messageId.orEmpty(), userId.orEmpty())
            val modes = cl.loadClass("tv.twitch.android.shared.one.chat.pub.ChatModeMetadata")
            val mode = modes.enumConstants!!.first { (it as Enum<*>).name == "OneChatCompact" }
            val c = cl.loadClass(names().emote).getConstructor(s, meta.javaClass, s, modes)
            open(act, c.newInstance(emoteId, meta, "chat", mode))
        }

    fun gif(act: Activity, id: String, url: String, title: String, messageId: String?, userId: String?,
            login: String?, display: String?, channelId: String?): Boolean =
        attempt("GIF card") {
            val n = names()
            val s = String::class.java
            val f = act.classLoader.loadClass(n.gifHost).getMethod(n.gifMake, s, s, s, s, s, s, s, s)
                .invoke(null, id, url, title, messageId.orEmpty(), userId.orEmpty(), login.orEmpty(), display.orEmpty(), channelId.orEmpty())!!
            val fmCls = act.classLoader.loadClass(n.fm)
            f.javaClass.getMethod("show", fmCls, s).invoke(f, fragmentManager(act), "gif_card")
            true
        }

    fun chatSettings(act: Activity, channelId: String, isMod: Boolean): Boolean =
        attempt("chat settings") {
            val z = Boolean::class.javaPrimitiveType
            val c = act.classLoader.loadClass(names().chat)
                .getConstructor(Int::class.javaPrimitiveType, String::class.java, z, z, z)
            open(act, c.newInstance(8, channelId, isMod, true, false))
        }

    private fun fragmentManager(act: Activity): Any {
        val c = act.classLoader.loadClass(names().fm)
        // 31.1.2's getter is declared with a subclass of the manager as its type.
        return act.javaClass.methods.first { it.parameterCount == 0 && c.isAssignableFrom(it.returnType) }.invoke(act)!!
    }

    private fun record(act: Activity): Any {
        val fm = fragmentManager(act)
        return act.classLoader.loadClass(RECORD).getConstructor(act.classLoader.loadClass(names().fm)).newInstance(fm)
    }

    internal fun channelInfo(cl: ClassLoader, id: String, login: String, display: String): android.os.Parcelable {
        val first: Any = if (TwitchVersion.atLeast317()) TwitchVersion.channelIdArg(cl, id) ?: error("bad channel id") else id.toInt()
        val c = cl.loadClass(INFO).declaredConstructors.first { it.parameterTypes.size == 7 }.apply { isAccessible = true }
        return c.newInstance(first, login, display, null, false, false, false) as android.os.Parcelable
    }

    internal fun show(act: Activity, containerId: Int, f: Any, args: Bundle) {
        val cl = act.classLoader
        args.classLoader = cl
        f.javaClass.getMethod("setArguments", Bundle::class.java).invoke(f, args)
        sheet = f
        val r = record(act)
        val base = cl.loadClass(RECORD)
        base.getMethod("h", Int::class.javaPrimitiveType, cl.loadClass(FRAGMENT), String::class.java, Int::class.javaPrimitiveType)
            .invoke(r, containerId, f, SHEET_TAG, 1)
        base.getMethod("e").invoke(r)
    }

    /** Twitch's emote picker inside [containerId]. Picks go to [pick] as (action, emote code). */
    fun openEmotes(act: Activity, containerId: Int, channelId: String, login: String, display: String,
                   pick: (String, String?) -> Unit): Boolean = attempt("emote picker") {
        closeSheet(act)
        val cl = act.classLoader
        val f = cl.loadClass(PICKER).getConstructor().newInstance()
        onPick = pick
        show(act, containerId, f, Bundle().apply { putParcelable("EmotePickerFragment_args", channelInfo(cl, channelId, login, display)) })
        true
    }

    /**
     * Twitch's channel points rewards inside [containerId]. [viewer] is the signed-in account's display
     * name, whether it moderates and whether it owns the channel, as the pane's chat knows them. A tap
     * on a reward goes to [onTap].
     */
    fun openPoints(act: Activity, containerId: Int, channelId: String, login: String, display: String,
                   viewer: Triple<String, Boolean, Boolean>?, onTap: (DualRedeem.Pick) -> Unit): Boolean =
        attempt("channel points") {
            closeSheet(act)
            val cl = act.classLoader
            val f = cl.loadClass(REWARDS).getConstructor().newInstance()
            val status = cl.loadClass(STATUS).getConstructor(String::class.java, Boolean::class.javaPrimitiveType, Boolean::class.javaPrimitiveType)
                .newInstance(viewer?.first ?: display, viewer?.second ?: false, viewer?.third ?: false)
            onReward = onTap
            show(act, containerId, f, Bundle().apply {
                putParcelable("CommunityPointsRewardsChannel", channelInfo(cl, channelId, login, display))
                putString("ChatViewScreenName", "theater_mode")
                putString("ChatViewSubScreen", "chat")
                when (status) {
                    is android.os.Parcelable -> putParcelable("CommunityPointsRewardsUserStatus", status)
                    is java.io.Serializable -> putSerializable("CommunityPointsRewardsUserStatus", status)
                }
            })
            true
        }

    /**
     * Twitch's own confirm sheet for a streamer's reward that asks for no text, the one its theatre
     * shows, for the pane's channel. False when it could not be opened, so the caller falls back.
     * [closed] runs when the sheet is done after a redeem or a close with its X, to reload the panel.
     */
    fun openCustomReward(act: Activity, channelId: String, display: String, reward: Any, settings: Any?, closed: () -> Unit): Boolean =
        attempt("reward sheet") {
            if (settings == null) return@attempt false
            closeCustom(false)
            val cl = act.classLoader
            val tuid = TwitchVersion.channelIdArg(cl, channelId) ?: error("bad channel id")
            val flow = cl.loadClass(CUSTOM_MODEL).declaredConstructors.first {
                it.parameterTypes.size == 4 && it.parameterTypes[2].isInstance(reward)
            }.apply { isAccessible = true }.newInstance(tuid, display, reward, RewardCalls.newTransactionId())
            val args = cl.loadClass(CUSTOM_ARGS).declaredConstructors.first {
                it.parameterTypes.size == 2 && it.parameterTypes[0] == flow.javaClass
            }.apply { isAccessible = true }.newInstance(flow, settings) as Parcelable
            val f = cl.loadClass(CUSTOM_SHEET).getConstructor().newInstance()
            val bundle = Bundle().apply { classLoader = cl; putParcelable(CUSTOM_ARG_KEY, args) }
            f.javaClass.getMethod("setArguments", Bundle::class.java).invoke(f, bundle)
            f.javaClass.getMethod("show", cl.loadClass(names().fm), String::class.java).invoke(f, fragmentManager(act), CUSTOM_TAG)
            customSheet = f
            onCustomClosed = closed
            true
        }

    /** Takes Twitch's confirm sheet down; [reload] when the panel behind it should load again. */
    fun closeCustom(reload: Boolean) {
        val f = customSheet ?: return
        customSheet = null
        log("DV reward sheet closed, panel reload=$reload")
        runCatching { f.javaClass.getMethod("dismissAllowingStateLoss").invoke(f) }
            .onFailure { log("DV reward sheet close failed: ${it.cause ?: it}") }
        val then = onCustomClosed
        onCustomClosed = null
        if (reload) then?.invoke()
    }

    fun closeSheet(act: Activity?) {
        onPick = null
        onReward = null
        closeCustom(false)
        val f = sheet ?: return
        sheet = null
        if (act == null) return
        runCatching {
            val cl = act.classLoader
            val r = record(act)
            val base = cl.loadClass(RECORD)
            base.getMethod("i", cl.loadClass(FRAGMENT)).invoke(r, f)
            base.getMethod("e").invoke(r)
        }.onFailure { log("DV sheet close failed: ${it.cause ?: it}") }
    }

    /** Twitch's main settings screen, the one behind Profile and the cog. */
    fun settings(act: Activity): Boolean = attempt("settings") {
        act.startActivityForResult(Intent(act, act.classLoader.loadClass(SETTINGS)), CODE_SETTINGS)
        true
    }
}
