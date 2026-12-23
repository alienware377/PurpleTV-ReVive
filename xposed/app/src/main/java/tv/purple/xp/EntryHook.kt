package tv.purple.xp

import android.app.Application
import android.content.Context
import de.robv.android.xposed.XC_MethodHook
import de.robv.android.xposed.XposedBridge
import de.robv.android.xposed.XposedHelpers
import de.robv.android.xposed.callbacks.XC_LoadPackage.LoadPackageParam

const val TAG = "PurpleXP"
// Host may be the stock package or the renamed coexistence package.
val TWITCH_PKGS = setOf("tv.twitch.android.app", "tv.purple.app")

fun log(msg: String) = XposedBridge.log("[$TAG] $msg")

/** Short toast on the main thread (safe to call from any thread). */
fun toast(ctx: Context, msg: String) {
    android.os.Handler(android.os.Looper.getMainLooper()).post {
        runCatching { android.widget.Toast.makeText(ctx, I18n.t(msg), android.widget.Toast.LENGTH_SHORT).show() }
    }
}

class EntryHook : de.robv.android.xposed.IXposedHookLoadPackage {

    override fun handleLoadPackage(lpparam: LoadPackageParam) {
        if (lpparam.packageName !in TWITCH_PKGS) return
        runCatching { LoaderFix.install() }.onFailure { log("loader fix failed: $it") }
        // Only Twitch's main process: a second process would run every feature again on its own
        // copy of the settings, and its writes could overwrite what the app itself just saved.
        val proc = lpparam.processName
        if (proc != null && proc != lpparam.packageName) {
            // Firebase may register for pushes from any process, so that one fix goes in
            // everywhere, once the app has a context to read the switches with: the kill switch,
            // PurpleTV's master switch and the push fix's own setting all count here too.
            runCatching {
                XposedHelpers.findAndHookMethod(Application::class.java, "attach", Context::class.java, object : XC_MethodHook() {
                    override fun afterHookedMethod(param: MethodHookParam) {
                        val ctx = param.args[0] as? Context ?: return
                        val killed = runCatching {
                            android.provider.Settings.Global.getInt(ctx.contentResolver, "purplexp_disable", 0) == 1
                        }.getOrDefault(false)
                        if (killed) return
                        runCatching { Settings.init(ctx) }
                        if (!Settings.get(Settings.KEY_ENABLED, true)) return
                        runCatching { PushFix.install() }
                        log("process $proc: push fix only")
                    }
                })
            }
            return
        }
        log("loaded into ${lpparam.packageName}, classloader=${lpparam.classLoader}")

        // Confirm injection by hooking Application.attach/onCreate.
        XposedHelpers.findAndHookMethod(
            Application::class.java, "attach", Context::class.java,
            object : XC_MethodHook() {
                override fun afterHookedMethod(param: MethodHookParam) {
                    val ctx = param.args[0] as Context
                    log("Application.attach fired: injection LIVE on Twitch. ctx=$ctx")
                    onTwitchContext(ctx, lpparam, param.thisObject as? Application)
                }
            }
        )
    }

    @Volatile private var featuresWired = false

    private fun onTwitchContext(ctx: Context, lpparam: LoadPackageParam, app: Application? = null) {
        if (featuresWired) return
        featuresWired = true
        // Runtime kill-switch for isolation testing (toggle without rebuilding, no root):
        //   adb shell settings put global purplexp_disable 1   (then restart app) -> all hooks off
        //   adb shell settings put global purplexp_disable 0
        val disabled = runCatching {
            android.provider.Settings.Global.getInt(ctx.contentResolver, "purplexp_disable", 0) == 1
        }.getOrDefault(false)
        if (disabled) { log("DISABLED via purplexp_disable=1, no features wired"); return }
        runCatching { TwitchVersion.init(ctx) }
        runCatching { Settings.init(ctx) }.onFailure { log("settings init failed: $it") }
        runCatching { DevBridge.install(app ?: ctx) }.onFailure { log("dev bridge failed: $it") }

        // Master switch. Off means the app must behave like stock Twitch, so nothing below is
        // wired, but the settings entry still is, otherwise the only way back would be to
        // reinstall. That screen shows just the one switch while we are off.
        if (!Settings.get(Settings.KEY_ENABLED, true)) {
            log("PurpleTV is switched OFF, wiring the settings entry only")
            runCatching { SettingsEntry.install(lpparam) }
                .onFailure { log("settings entry failed: $it") }
            return
        }

        log("Twitch context ready; wiring features")
        runCatching { StallSampler.start() }
        runCatching { EmoteRepo.loadGlobalsAsync() }.onFailure { log("emote fetch wire failed: $it") }
        runCatching { EmoteRepo.harvestTwitchAsync(ctx) }.onFailure { log("twitch harvest wire failed: $it") }
        runCatching { EmoteRepo.loadTwitchGlobalAsync() }.onFailure { log("twitch global wire failed: $it") }
        runCatching { EmoteRepo.loadPersonalEmotesAsync(ctx) }.onFailure { log("personal emotes wire failed: $it") }
        runCatching { BadgeRepo.loadAsync() }.onFailure { log("badge fetch wire failed: $it") }
        runCatching { Pronouns.loadAsync() }.onFailure { log("pronoun wire failed: $it") }
        runCatching { PushFix.install() }.onFailure { log("push fix failed: $it") }
        runCatching { EmoteHooks.install(lpparam) }.onFailure { log("emote hooks failed: $it") }
        runCatching { ChatBuffer.install(lpparam) }.onFailure { log("chat buffer failed: $it") }
        runCatching { StaleEmoteFix.install(lpparam) }.onFailure { log("stale emote fix failed: $it") }
        runCatching { ChatLineMenu.install() }.onFailure { log("chat line menu failed: $it") }
        runCatching { Channels.install(lpparam) }.onFailure { log("channel probe failed: $it") }
        runCatching { ScreenChannels.install(lpparam) }.onFailure { log("screen channels failed: $it") }
        runCatching { PortalEmotes.install() }.onFailure { log("portal emotes failed: $it") }
        runCatching { EmoteAutocomplete.install(lpparam) }.onFailure { log("autocomplete failed: $it") }
        runCatching { GlVideoFilter.install() }.onFailure { log("GL filter install failed: $it") }
        runCatching { FrequentEmotes.install(lpparam) }.onFailure { log("frequent emotes failed: $it") }
        runCatching { FollowerEmoteFix.install(lpparam) }.onFailure { log("follower emote fix failed: $it") }
        runCatching { RefreshButton.install(lpparam) }.onFailure { log("refresh button failed: $it") }
        runCatching { TwoStreams.install(lpparam) }.onFailure { log("two streams failed: $it") }
        runCatching { VodSeek.install(lpparam) }.onFailure { log("vod seek failed: $it") }
        runCatching { PickerSections.install(lpparam) }.onFailure { log("picker sections failed: $it") }
        runCatching { PickerSend.install() }.onFailure { log("picker send failed: $it") }
        runCatching { PickerBackspace.install(lpparam) }.onFailure { log("picker backspace failed: $it") }
        runCatching { ChatMenuLandscape.install(lpparam) }.onFailure { log("chat menu in landscape failed: $it") }
        runCatching { ClassicTheatre.install(lpparam) }.onFailure { log("classic theatre failed: $it") }
        runCatching { LiveCaptions.install() }.onFailure { log("live captions failed: $it") }
        runCatching { BreakRecap.install() }.onFailure { log("break recap failed: $it") }
        runCatching { EmoteStats.install() }.onFailure { log("emote stats failed: $it") }
        runCatching { ModLogs.install(lpparam) }.onFailure { log("mod logs failed: $it") }
        runCatching { ChatGuards.install(lpparam) }.onFailure { log("chat guards failed: $it") }
        runCatching { PlayerStats.install(lpparam) }.onFailure { log("player stats failed: $it") }
        runCatching { AudioFilters.install() }.onFailure { log("audio filters failed: $it") }
        runCatching { AdVolume.install(lpparam) }.onFailure { log("ad volume failed: $it") }
        // Picture-by-Picture ad breaks: the bigger live preview first, since it keeps PbypWatch
        // (the break state the other three listen to), then the captions it shows, read-aloud,
        // and speech to text, which only hooks the player's sound when its option is on and both
        // downloads are there. Each on its own, so one failing leaves the others working.
        runCatching { PbypPreview.install(lpparam) }.onFailure { log("pbyp preview failed: $it") }
        runCatching { CaptionHub.install(lpparam) }.onFailure { log("captions failed: $it") }
        runCatching { ReadAloud.install() }.onFailure { log("read aloud failed: $it") }
        runCatching { Stt.install(lpparam) }.onFailure { log("speech to text failed: $it") }
        runCatching { RaidCard.install(lpparam) }.onFailure { log("raid card failed: $it") }
        runCatching { GiftBrowser.install(lpparam) }.onFailure { log("gift browser failed: $it") }
        // The Application itself, so it watches screens from the very first one.
        runCatching { InAppUpdate.install(app ?: ctx) }.onFailure { log("in-app update failed: $it") }
        runCatching { (app ?: ctx.applicationContext as? Application)?.let { SettingsSync.install(it) } }
            .onFailure { log("settings sync failed: $it") }
        runCatching { UpdateChecker.schedule() }.onFailure { log("update check failed: $it") }
        runCatching { PickerFavorites.install(lpparam) }.onFailure { log("picker favorites failed: $it") }
        runCatching { ChatTransparency.install(lpparam) }.onFailure { log("chat transparency failed: $it") }
        runCatching { ChannelPoints.install(ctx) }.onFailure { log("channel points failed: $it") }
        runCatching { SettingsEntry.install(lpparam) }.onFailure { log("settings entry failed: $it") }
        runCatching { ViewHider.install(lpparam) }.onFailure { log("view hider failed: $it") }
        runCatching { HomeTabs.install(lpparam) }.onFailure { log("home tabs failed: $it") }
        runCatching { ChatAppearance.install(lpparam) }.onFailure { log("chat appearance failed: $it") }
        runCatching { LinkDisclaimer.install(lpparam) }.onFailure { log("link disclaimer failed: $it") }
        runCatching { PlayerGestures.install(lpparam) }.onFailure { log("player gestures failed: $it") }
        runCatching { CutoutFill.install(lpparam) }.onFailure { log("cutout fill failed: $it") }
        runCatching { AlwaysFullscreen.install(lpparam) }.onFailure { log("always fullscreen failed: $it") }
    }
}
