package tv.purple.xp

import android.os.Bundle
import android.view.View
import de.robv.android.xposed.XC_MethodHook
import de.robv.android.xposed.XposedBridge
import de.robv.android.xposed.XposedHelpers
import de.robv.android.xposed.callbacks.XC_LoadPackage.LoadPackageParam
import java.lang.ref.WeakReference

/**
 * Channel emotes for the creator and moderator screens.
 *
 * Live chat learns its channel from the chat connection key (see Channels). Stream Manager shows
 * the chat of your own channel and Mod View the one being moderated, and neither is a watched
 * stream, so the channel to load has to come from the screen itself. Both fragments and the Mod View
 * channel model are R8-kept classes, the same in 31.1.2 and 31.7.0.
 */
object ScreenChannels {

    private const val STREAM_MANAGER = "tv.twitch.android.feature.stream.manager.StreamManagerFragment"
    private const val MOD_VIEW = "tv.twitch.android.feature.mod.view.ModDashboardFragment"
    private const val MOD_CHANNEL = "tv.twitch.android.feature.mod.view.model.ChannelInfo"
    private const val CHANNEL_INFO = "tv.twitch.android.models.channel.ChannelInfo"

    /** The channel Mod View built last, and the Mod View screen while it is on show. */
    @Volatile private var modId: String? = null
    @Volatile private var modLogin: String? = null
    @Volatile private var modScreen: WeakReference<View>? = null

    fun install(lp: LoadPackageParam) {
        Names.cls(lp, STREAM_MANAGER)?.let { cls ->
            hookScreen(cls) { fragment, _ -> streamManagerChannel(fragment) }
        }
        Names.cls(lp, MOD_VIEW)?.let { cls ->
            hookScreen(cls) { _, view ->
                if (view != null) modScreen = WeakReference(view)
                applyMod()
            }
        }
        Names.cls(lp, MOD_CHANNEL)?.let { cls ->
            XposedBridge.hookAllConstructors(cls, object : XC_MethodHook() {
                override fun afterHookedMethod(param: MethodHookParam) {
                    runCatching {
                        val o = param.thisObject
                        val id = idOf(o, "tuid", "id") ?: return
                        modId = id
                        modLogin = runCatching { XposedHelpers.getObjectField(o, "login") as? String }.getOrNull()
                        if (modScreen?.get()?.isAttachedToWindow == true) applyMod()
                    }.onFailure { log("SC mod channel read error: $it") }
                }
            })
        }
        log("SC screen channel hooks installed")
    }

    /** Runs [then] after the fragment shows its view and each time it resumes. */
    private fun hookScreen(cls: Class<*>, then: (Any, View?) -> Unit) {
        val hook = object : XC_MethodHook() {
            override fun afterHookedMethod(param: MethodHookParam) {
                runCatching { then(param.thisObject, param.args.firstOrNull() as? View) }
                    .onFailure { log("SC ${cls.simpleName} error: $it") }
            }
        }
        runCatching { cls.getDeclaredMethod("onViewCreated", View::class.java, Bundle::class.java) }
            .getOrNull()?.let { XposedBridge.hookMethod(it, hook) }
        runCatching { cls.getDeclaredMethod("onResume") }.getOrNull()?.let { XposedBridge.hookMethod(it, hook) }
    }

    private fun streamManagerChannel(fragment: Any) {
        val info = fragment.javaClass.declaredFields
            .firstOrNull { it.type.name == CHANNEL_INFO }
            ?.let { f -> f.isAccessible = true; f.get(fragment) } ?: return
        val id = idOf(info, "getTuid", "getId", viaMethod = true) ?: return
        val name = runCatching { XposedHelpers.callMethod(info, "getName") as? String }.getOrNull()
        log("SC stream manager channel: id=$id name=$name")
        Channels.onScreenChannel(id, name)
    }

    private fun applyMod() {
        val id = modId ?: return
        log("SC mod view channel: id=$id name=$modLogin")
        Channels.onScreenChannel(id, modLogin)
    }

    /** The numeric channel id of a channel model: a Tuid in 31.7.0, an Int in 31.1.2. */
    private fun idOf(o: Any, vararg names: String, viaMethod: Boolean = false): String? {
        for (n in names) {
            val v = runCatching {
                if (viaMethod) XposedHelpers.callMethod(o, n) else XposedHelpers.getObjectField(o, n)
            }.getOrNull() ?: continue
            val s = v.toString()
            if (s.isNotBlank() && s != "0" && s.all { it.isDigit() }) return s
        }
        return null
    }
}
