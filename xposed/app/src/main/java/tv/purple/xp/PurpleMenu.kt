package tv.purple.xp

import android.app.Dialog
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.net.Uri
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.Window
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.TextView

/**
 * The PurpleTV settings menu, opened from its row in the profile page's settings.
 *
 * The whole tree is declared here as plain data and rendered with plain framework widgets, so it
 * carries no dependency on Twitch's own menu system. That matters: Twitch moved the top-level
 * settings screen to Jetpack Compose in 28.x, and its historic menu model classes
 * (ToggleMenuModel / DropDownMenuModel / SettingsDestination) are fully obfuscated in current
 * builds. Rendering our own screens sidesteps all of that.
 *
 * Labels and summaries mirror the original PurpleTV menu verbatim so the layout is familiar.
 * Entries whose feature isn't implemented yet are marked `done = false`: they still render, but
 * greyed out and inert, so the menu doubles as a visible roadmap. Ad-blocking entries are
 * deliberately omitted entirely, and so is anything that gets around paying: the original's ad
 * proxy and VODHunter (sub-only and deleted VODs) were removed for that reason.
 */
object PurpleMenu {

    // ---------------------------------------------------------------- palette
    private const val BG = 0xFF18181B.toInt()
    private const val BG_ROW = 0xFF1F1F23.toInt()
    private const val PURPLE = 0xFF9146FF.toInt()
    private const val TEXT = 0xFFEFEFF1.toInt()
    private const val TEXT_DIM = 0xFFADADB8.toInt()

    // ---------------------------------------------------------------- model
    sealed class Item {
        abstract val title: String
        abstract val summary: String
        /** false = feature not implemented yet; row renders greyed out and inert. */
        abstract val done: Boolean
    }

    class Toggle(
        override val title: String,
        override val summary: String = "",
        val key: String,
        val def: Boolean = false,
        override val done: Boolean = false
    ) : Item()

    class Drop(
        override val title: String,
        override val summary: String = "",
        val key: String,
        val options: List<String>,
        val def: Int = 0,
        override val done: Boolean = false,
        /** What each option stores, when that is not simply its place in the list. [def] is then
         *  a stored value too. */
        val values: List<Int>? = null
    ) : Item() {
        /** The option for what is stored now. */
        fun current(): Int {
            val v = Settings.getInt(key, def)
            val vs = values ?: return v
            return vs.indexOf(v).takeIf { it >= 0 } ?: vs.indexOf(def).coerceAtLeast(0)
        }

        fun store(which: Int) = Settings.setInt(key, values?.getOrNull(which) ?: which)
    }

    class Slide(
        override val title: String,
        override val summary: String = "",
        val key: String,
        val min: Int,
        val max: Int,
        val def: Int,
        val step: Int = 1,
        override val done: Boolean = false
    ) : Item()

    class Sub(
        override val title: String,
        override val summary: String = "",
        val items: List<Item>,
        override val done: Boolean = true
    ) : Item()

    class Link(
        override val title: String,
        override val summary: String = "",
        val url: String,
        override val done: Boolean = true
    ) : Item()

    /** A row that opens a screen built in code rather than declared here. Needed wherever the
     *  content is dynamic: the keyword list is edited at runtime and can't be a static tree. */
    class Custom(
        override val title: String,
        override val summary: String = "",
        val onClick: (Context) -> Unit,
        override val done: Boolean = true
    ) : Item()

    /** An on/off switch for a setting stored as an Int (0 off, 1 on), for features whose key is an
     *  Int so it can grow more choices later. A Boolean under that key would read as the default. */
    class IntToggle(
        override val title: String,
        override val summary: String = "",
        val key: String,
        val def: Int = 0,
        override val done: Boolean = false
    ) : Item()

    /**
     * A row whose summary is worked out when it is drawn ([describe]), for state that changes: a
     * download, the chosen voice. [onClick] gets a setter for that line. With [live] the line is
     * worked out again every second while the row is on screen, so a download started anywhere
     * (or before the page was opened) shows how far it is.
     */
    class Action(
        override val title: String,
        val describe: (Context) -> String,
        val onClick: (Context, (String) -> Unit) -> Unit,
        val live: Boolean = false,
        override val done: Boolean = true
    ) : Item() {
        override val summary: String get() = ""
    }

    /** A section title inside a page, to group a few rows. */
    class Header(override val title: String) : Item() {
        override val summary: String get() = ""
        override val done: Boolean get() = true
    }

    /** A plain line of explanation, not clickable. */
    class Note(override val summary: String) : Item() {
        override val title: String get() = ""
        override val done: Boolean get() = true
    }

    // ---------------------------------------------------------------- tree
    //
    // Keys reuse the module's existing SharedPreferences names where a feature already works, so
    // nobody's current settings are reset. Not-yet-built entries keep the original PurpleTV keys.

    private val EMOTES = listOf(
        Toggle("BTTV emotes", "Enable support for BetterTTV (BTTV) emotes in the chat",
            Settings.KEY_SRC_BTTV, def = true, done = true),
        Toggle("Support for BTTV WEBP emotes",
            "Enable compatibility for displaying BTTV emotes in WEBP format in the chat",
            EmoteQuality.KEY_BTTV_WEBP, done = true),
        Toggle("FFZ emotes", "Enable support for FrankerFaceZ (FFZ) emotes in the chat",
            Settings.KEY_SRC_FFZ, def = true, done = true),
        Toggle("7TV emotes", "Enable support for 7TV emotes in the chat",
            Settings.KEY_SRC_SEVENTV, def = true, done = true),
        Toggle("7TV global emotes", "Enable support for 7TV global emotes in the chat",
            EmoteRepo.KEY_STV_GLOBAL, def = true, done = true),
        Toggle("Homies emotes", "Enable support for Homies emotes in the chat",
            EmoteRepo.KEY_HOMIES, done = true),
        Toggle("Twitch emotes in suggestions",
            "Include your own Twitch and subscriber emotes in the autocomplete strip",
            Settings.KEY_SRC_TWITCH, def = true, done = true),
        Toggle("Favorite emotes",
            "Pin emotes to a bar in the emote picker. Long-press an emote to add it. In the bar, hold one to drag it into a group or onto the bin",
            PickerFavorites.KEY_ENABLED, def = true, done = true),
        Drop("Favorites bar layout",
            "One row you scroll sideways, or rows that grow as you add favorites, with groups as folders",
            FavBar.KEY_LAYOUT, listOf("One scrolling row", "Grow into rows"), done = true),
        Drop("Favorite groups display",
            "How groups show in the bar. In rows, they can share lines with everything else, each start their own line, or form a folder tree. " +
                "Tabs puts every group on top and shows the open one in the bar below (your other favorites when none is open), in either layout",
            FavBar.KEY_GROUP_STYLE, listOf("Share lines", "Each group on its own line", "Folder tree", "Tabs"), done = true),
        Toggle("7TV, BTTV and FFZ in the emote picker",
            "Adds this channel's and the global 7TV, BTTV and FFZ emotes as sections at the bottom of Twitch's emote picker",
            PickerSections.KEY, def = true, done = true),
        Toggle("Favorites per streamer",
            "Keep a separate favorites bar for each channel. Your shared favorites come back when this is off",
            Favorites.KEY_PER_CHANNEL, done = true),
        Drop("Emotes quality",
            "Adjust the quality of displayed emotes in the chat, which may impact performance",
            EmoteQuality.KEY, listOf("Low", "Medium", "Large"),
            def = EmoteQuality.DEFAULT, done = true)
    )

    private val BADGES = listOf(
        Toggle("Badge info on tap",
            "Tap a badge in chat, chat history or VOD chat replay to see it bigger, its name and where it comes from, and copy its name",
            BadgeInfo.KEY, def = true, done = true),
        Toggle("FFZ badges", "Enable support for FrankerFaceZ (FFZ) badges in the chat",
            BadgeRepo.KEY_FFZ, def = true, done = true),
        Toggle("Chatterino badges", "Enable support for Chatterino badges in the chat",
            BadgeRepo.KEY_CHA, def = true, done = true),
        Toggle("Homies badges", "Enable support for Homies badges in the chat",
            BadgeRepo.KEY_HOMIES, done = true),
        Toggle("BTTV Badges", "Enable support for BetterTTV (BTTV) badges in the chat",
            BadgeRepo.KEY_BTTV, def = true, done = true),
        Toggle("DankChat badges", "Enable support for DankChat badges in the chat",
            BadgeRepo.KEY_DANK, def = true, done = true),
        Toggle("Chatsen badges", "Enable support for Chatsen badges in the chat",
            BadgeRepo.KEY_CHATSEN, def = true, done = true),
        Toggle("7TV badges", "Enable support for 7TV badges in the chat",
            BadgeRepo.KEY_7TV, def = true, done = true)
    )

    private val THIRD_PARTY = listOf(
        Sub("Emotes", items = EMOTES),
        Sub("Badges", items = BADGES),
        Toggle("Pronouns", "https://pronouns.alejo.io/", Pronouns.KEY, def = true, done = true)
    )

    private val CHAT = listOf(
        Toggle("Fast emote autocomplete",
            "Suggest emotes as you type, without needing a leading colon",
            Settings.KEY_AUTOCOMPLETE, def = true, done = true),
        Slide("Emote suggestion timeout",
            "How long the suggestion list stays up after you stop typing, in seconds",
            EmoteAutocomplete.KEY_TIMEOUT, min = 2, max = 30,
            def = EmoteAutocomplete.TIMEOUT_DEFAULT, done = true),
        Toggle("Vertical emote suggestions",
            "Show emote suggestions as a scrollable list above the keyboard instead of one row",
            EmoteAutocomplete.KEY_VERTICAL, def = true, done = true),
        Toggle("Pinned suggestions per streamer",
            "Keep separate pinned suggestions for each channel. Your shared pins come back when this is off",
            Pins.KEY_PER_CHANNEL, done = true),
        Drop("Holding an emote in suggestions",
            "What a long press on a suggested emote does",
            Pins.KEY_HOLD, listOf("Pins it to the top of suggestions",
                "Adds it to the favorites bar", "Both: 2 s pins, 5 s adds to favorites"),
            def = Pins.HOLD_DEFAULT, done = true),
        Toggle("Emote stats",
            "Tap an emote in chat to also see who used it most in this chat since you opened it. Twitch's own emote card stays as it is, with the list added under it",
            EmoteStats.KEY, def = true, done = true),
        Toggle("Auto-claim channel points",
            "Claim bonus chests automatically, whether or not the chest is on screen",
            Settings.KEY_AUTO_POINTS, def = true, done = true),
        Toggle("Chat menu button in landscape",
            "Show the three-dots chat menu beside the chat box in landscape too, like in portrait. Shows the next time the chat box updates",
            ChatMenuLandscape.KEY, def = ChatMenuLandscape.DEF, done = true),
        Slide("Landscape chat opacity", "Adjust the opacity of the chat window in landscape mode",
            Settings.KEY_CHAT_OPACITY, min = 0, max = 100, def = 100, done = true),
        Toggle("Alternating Background", "Display chat lines with alternating background colors",
            ChatAppearance.KEY_ALT_BG, done = true),
        Toggle("Vibrate when mentioned",
            "Enable this option to receive a vibration notification when you are mentioned in the chat",
            Mentions.KEY_ENABLED, done = true),
        Toggle("Do not clear chat when commanded to",
            "When a moderator clears chat, keep the messages on your screen. Timeouts and bans of single users still work",
            ChatGuards.KEY_NO_CLEAR, done = true),
        Toggle("Enable Mod Logs",
            "Only for channels where you are a moderator (or your own channel): a line in chat saying who timed out, banned, unbanned or deleted a message from whom, with the reason",
            ModLogs.KEY, def = true, done = true),
        Toggle("Disable Browser link disclaimer",
            "Turn off the display of twitch browser link disclaimers", LinkDisclaimer.KEY_ENABLED,
            done = true),
        Toggle("Hide chat header",
            "Enable this option to hide the chat header at the top of the chat",
            "hide_chat_header", done = true),
        Toggle("Hide message input", "Hide the message input field in the chat",
            "hide_message_input", done = true),
        Toggle("Hide message input on landscape",
            "Enable this option to hide the message input field when the device is in landscape mode",
            "auto_hide_message_input", done = true),
        Toggle("Hide bits button", "Hide the bits button within the message input field",
            "hide_bits_button", done = true),
        Toggle("Hide leaderboards",
            "Enable this option to hide the leaderboard panel at the top of the chat",
            "hide_leaderboards", done = true),
        Toggle("Disable HypeTrain", "Turn off the HypeTrain feature in the chat",
            "disable_hype_train", done = true),
        Toggle("One chat lurker",
            "Activating this option hides the UI for message input and sending in the \"One Chat\" mode",
            "one_chat_lurker", done = true),
        Drop("Timestamp Format", "Choose the preferred format for displaying timestamps",
            ChatLineStyle.KEY_TIMESTAMP, listOf(
                "Default", "12 Hour", "12 Hour with Seconds", "24 Hour", "24 Hour with Seconds",
                "Padded 12 Hour", "Padded 12 Hour with Seconds", "Padded 24 Hour",
                "Padded 24 Hour with Seconds"
            ), done = true),
        Drop("Username display style",
            "Change how usernames are displayed in chat when users have an international display name set",
            ChatLineStyle.KEY_NAME_STYLE,
            listOf("International Name (Username)", "International Name", "Username"),
            done = true),
        Drop("/me Style", "", ChatLineStyle.KEY_ME_STYLE,
            listOf("Disabled", "Colored", "Italic", "Italic + Colored"), done = true),
        // Unlike its neighbours this one is applied at the TextView rather than on the chat-line
        // model: the placeholder does not exist yet when the line is assembled. See
        // ChatLineStyle.reviveDeleted.
        Drop("Deleted messages", "Choose how deleted messages are handled in the chat",
            ChatLineStyle.KEY_DELETED,
            listOf("Default", "Mod", "Strikethrough", "Grey"), done = true),
        Drop("Pinned messages", "Choose the behavior of pinned messages in the chat",
            PinnedChat.KEY, listOf("Default", "Disabled", "30 sec."), done = true),
        Drop("Emote picker backspace", "What the backspace button in the emote picker deletes",
            PickerBackspace.KEY, listOf("Twitch's own", "Whole word or emote", "One letter"), def = PickerBackspace.MODE_WORD, done = true),
        Toggle("Raid card when you arrive with a raid",
            "Twitch moves raiders over a few seconds late, so they miss the raid card in the new chat. This adds it back",
            RaidCard.KEY, def = true, done = true),
        Toggle("Hide Drops notices", "Dismisses the \"Twitch Drops\" banner at the top of chat, like pressing its own Dismiss button",
            PinnedChat.KEY_DROPS, done = true),
        Slide("Chat font size", "Adjust the font size for chat messages",
            ChatAppearance.KEY_FONT_SIZE, min = 8, max = 24,
            def = ChatAppearance.FONT_SIZE_DEFAULT, done = true),
        Slide("Vibration duration",
            "Set the duration of the vibration in milliseconds for chat notifications",
            Mentions.KEY_DURATION, min = 10, max = 1000,
            def = Mentions.DURATION_DEFAULT, step = 10, done = true),
        Slide("Landscape chat width", "Width of the chat beside the video in landscape, in % of the screen",
            ChatTransparency.KEY_CHAT_WIDTH, min = 10, max = 50,
            def = ChatTransparency.CHAT_WIDTH_DEFAULT, done = true),
        Slide("Landscape chat width, expanded",
            "Width of the chat after you swipe it wider (swipe the chat left to expand, right to shrink it again), in %",
            ChatTransparency.KEY_CHAT_WIDTH_WIDE, min = ChatTransparency.CHAT_WIDTH_WIDE_MIN, max = ChatTransparency.CHAT_WIDTH_WIDE_MAX,
            def = ChatTransparency.CHAT_WIDTH_WIDE_DEFAULT, done = true),
        Toggle("Highlight mentions of me",
            "Tint the whole chat row when someone @mentions your account",
            ChatHighlight.KEY_MENTION_ENABLED, done = true),
        Custom("Highlighter",
            "Tint chat rows containing a word, or sent by a given user",
            { HighlightUi.showKeywords(it) }),
        Custom("Blacklist",
            "Hide chat messages containing a word, or sent by a given user",
            { BlacklistUi.show(it) }),
        Custom("Change @mention color",
            "Pick the tint used when you are mentioned",
            { HighlightUi.showMentionColor(it) })
    )

    /**
     * The ad-break group at the end of the Player page. None of it blocks, shortens, mutes, covers
     * or resizes the ad: the ad plays in full and still counts for the streamer. These only make
     * the wait easier. Captions and read-aloud for ad breaks are on the Captions & translation
     * page, with the speech-to-text downloads. Declared above [PLAYER], which appends it: object
     * properties are set up in the order they are written.
     */
    private val ADS: List<Item> = listOf(
        Header("During ad breaks"),
        Drop("Ad volume",
            "Turn ads down to 50%, 25%, 15%, 10% or 5% of their normal loudness. Ads are mixed louder than most streams, so 25% sits about level with the stream. The ad still plays in full and still counts for the streamer",
            AdVolume.KEY, AdVolume.OPTIONS, def = AdVolume.DEF, done = true, values = AdVolume.VALUES),
        IntToggle("Bigger live preview during ad breaks",
            "When Twitch keeps the stream going in a small picture during an ad, show it bigger beside the ad, still muted. Classic stream screen only",
            PbypPreview.KEY, def = PbypPreview.DEF, done = true),
        Toggle("Recap after ad breaks",
            "When an ad break of 15 seconds or more ends, a short recap in chat: what the streamer said (when captions were on for the live picture) and what chat did",
            BreakRecap.KEY, def = true, done = true),
    )

    /**
     * The language the streamer speaks, which picks the speech model, for live captions and the
     * ad break captions alike.
     */
    private fun streamLanguage() = Drop("Stream language",
        "The language the streamer speaks, so speech-to-text uses the speech model for it. Each language's model is its own download, under Speech to text below. " +
            "Japanese, Filipino, Lithuanian, English (Twitch slang) and the all-languages model hear a whole sentence at a time, so their captions come a moment later. " +
            "Auto uses the language each channel is set to on Twitch. With the all-languages model downloaded, it also listens to the first few sentences to check, " +
            "then uses that language's own model, or the all-languages model told that language when there is none",
        SttModels.KEY, SttModels.labels(), def = SttModels.DEF, done = true)

    private val TRANSLATE: List<Item> = listOf(
        Header("Made on this phone, nothing is sent anywhere unless you turn on online translation"),
        Toggle("Translate chat",
            "Chat lines in another language get a small translation under them. Needs the download below, or online translation",
            ChatTranslate.KEY, def = false, done = true),
        Toggle("Live captions",
            "Captions over live streams: the stream's own captions when it sends them, otherwise speech to text on this phone (needs the speech-to-text downloads below, for the stream language)",
            LiveCaptions.KEY, def = false, done = true),
        streamLanguage(),
        Toggle("Translate live captions",
            "Show live captions in the language below instead, once it is downloaded or with online translation. Lines already in that language stay as they are",
            LiveCaptions.KEY_TR, def = true, done = true),
        Drop("Live captions look",
            "Lines over the video that come and go, or a box with every line that you can scroll back through. Drag the box by its top edge to put it anywhere, and by its corner to resize it",
            LiveCaptions.KEY_STYLE, listOf("Lines over the video", "Box with history"), def = 0, done = true),
        Slide("Seconds each caption stays",
            "How long a caption line stays on screen at least before the next ones take its place, so there is time to read it (lines look)",
            LiveCaptions.KEY_SECONDS, min = 2, max = 30, def = LiveCaptions.DEF_SECONDS, done = true),
        Custom("Move the live captions",
            "Put them anywhere on the screen, over the chat too, and drag the corner to resize them. Tap here, then go back to the stream",
            { ctx -> moveCaptions(ctx) }),
        Custom("Put the live captions back",
            "Back low in the video at their first size, where they start",
            { ctx -> LiveCaptions.resetPlace(); toast(ctx, "Live captions are back in their first place") }),
        Drop("Translate into", "The language chat and live captions are translated into",
            ChatTranslate.KEY_TO, Translator.languages().map { it.name }, def = ChatTranslate.DEF_TO, done = true),
        Drop("Online translation",
            "Off: chat and live captions are translated on this phone, and nothing is sent anywhere. " +
                "Google or Yandex: each chat or caption line to translate is sent over the internet to that one service only, " +
                "and comes back translated. Often better, and no download needed. If the service does not answer, " +
                "this phone's own translation takes over when it is downloaded",
            OnlineTranslate.KEY, listOf("Off", "Google Translate", "Yandex Translate"), def = OnlineTranslate.OFF, done = true),
        Action("Download the chosen language", { Translator.packLine(it, ChatTranslate.target()) },
            { ctx, set -> downloadTranslate(ctx, set) }, live = true),
        Action("Languages chat is written in", { chatLangsLine(it) },
            { ctx, set -> pickChatLangs(ctx, set) }, live = true),
        Custom("Delete translation files",
            "Removes the translation engine and every language from this phone. You can download them again any time",
            { ctx ->
                TBuilder(ctx, android.R.style.Theme_Material_Dialog_Alert)
                    .setTitle("Delete translation files?")
                    .setMessage(Translator.sizeSummary(ctx))
                    .setPositiveButton("Delete") { _, _ -> Translator.deleteAll(ctx); toast(ctx, "Translation files deleted") }
                    .setNegativeButton("Cancel", null).show()
            }),
        Note("Chat in other languages is translated through English, so it needs the \"into English\" part too; the download takes care of that. " +
            "That general part knows many languages but none of them really well. For the languages you see most in chat, " +
            "\"Languages chat is written in\" adds a model made just for that language, which translates much better (offline pack only). " +
            "Machine translation of chat slang can be rough. " + Translator.credits().replace("\n", " ")),
        Header("Speech to text"),
        Action("Download captions engine", { packSummary(it, model = false) },
            { ctx, set -> downloadPack(ctx, model = false, set = set) }, live = true),
        Action("Download speech model", { packSummary(it, model = true) },
            { ctx, set -> downloadPack(ctx, model = true, set = set) }, live = true),
        Custom("Delete downloaded captions files",
            "Removes the captions engine and every speech model from this phone. You can download them again any time",
            { confirmDeletePacks(it) }),
        Header("During ad breaks"),
        Toggle("Captions during ad breaks",
            "Show what the streamer says under that live picture. Twitch's own captions are used when the streamer sends them, " +
                "otherwise speech-to-text below if you turn it on",
            CaptionHub.KEY, def = true, done = true),
        Toggle("Speech-to-text captions",
            "When the stream has no captions of its own, make them on this phone from the live picture's sound. " +
                "Nothing is sent anywhere. Needs the two downloads above",
            Stt.KEY, def = false, done = true),
        IntToggle("Read captions aloud",
            "Read the captions out with an offline voice of this phone while the small live picture is shown during an ad. " +
                "The ad keeps its own sound and volume",
            ReadAloud.KEY, def = 0, done = true),
        Action("Voice", { voiceSummary(it) }, { ctx, set -> pickVoice(ctx, set) }),
        Slide("Read-aloud volume", "How loud the voice reads, in %",
            ReadAloud.KEY_VOLUME, min = 10, max = 100, def = ReadAloud.DEF_VOLUME, step = 5, done = true),
        Note("Captions and read-aloud only work when Twitch shows the small live picture during an ad. " +
            "Ads that take over the whole player have no live sound to caption.")
    )

    /** The row line for the per chat language downloads: what is there, what is downloading, what chat had lately. */
    private fun chatLangsLine(ctx: Context): String {
        if (!TranslatePacks.supported()) return "Not available on this phone: it needs a 64-bit ARM processor"
        val langs = OpusEngine.CHAT_LANGS
        langs.mapNotNull { TranslatePacks.chatPack(it.code) }.firstOrNull { it.busy.get() }?.let { return "Downloading: ${it.progress}%" }
        val have = langs.filter { TranslatePacks.chatLangReady(ctx, it.code) }.map { it.name }
        val line = if (have.isEmpty())
            "Optional: tick the languages people write in your chats for much better translation from them (about 70 MB each)"
        else "Better translation from ${have.joinToString(", ")}. Tap to add or remove languages"
        val auto = if (AutoChatLangs.on()) ". Auto: on" else ""
        val missed = OpusEngine.missedLangs(ctx).map { Translator.name(it) }
        return if (missed.isEmpty()) line + auto else "$line$auto. Seen in chat lately: ${missed.joinToString(", ")}"
    }

    /**
     * A tick list of the chat languages that have their own into English model. Ticking downloads
     * (after a confirm with the size, like every other download here), unticking deletes.
     */
    private fun pickChatLangs(ctx: Context, set: (String) -> Unit) {
        if (!TranslatePacks.supported()) { toast(ctx, "Translation needs a phone with a 64-bit ARM processor"); return }
        if (Translator.downloading()) { toast(ctx, "Translation files are already downloading"); return }
        val langs = OpusEngine.CHAT_LANGS
        val had = BooleanArray(langs.size) { TranslatePacks.chatLangReady(ctx, langs[it].code) }
        // Languages chat had lately start ticked, as a suggestion; nothing happens until OK.
        val missed = OpusEngine.missedLangs(ctx)
        // The first row is Auto; the languages follow, one place further down.
        val ticked = BooleanArray(langs.size + 1) { if (it == 0) AutoChatLangs.on() else had[it - 1] || langs[it - 1].code in missed }
        val labels = (listOf("Auto: download a language by itself once chat keeps using it (Wi-Fi only)") + langs.mapIndexed { i, l ->
            val p = TranslatePacks.chatPack(l.code)
            when {
                had[i] -> "${l.name} (downloaded)"
                p != null -> "${l.name} (${(p.bytes + 500_000) / 1_000_000} MB)"
                else -> l.name
            }
        }).toTypedArray()
        val fresh = { set(chatLangsLine(ctx)) }
        TBuilder(ctx, android.R.style.Theme_Material_Dialog_Alert)
            .setTitle("Languages chat is written in")
            .setMultiChoiceItems(labels, ticked) { _, which, on -> ticked[which] = on }
            .setPositiveButton("OK") { _, _ ->
                Settings.set(AutoChatLangs.KEY, ticked[0])
                val add = langs.indices.filter { ticked[it + 1] && !had[it] }.map { langs[it].code }
                val remove = langs.indices.filter { !ticked[it + 1] && had[it] }.map { langs[it].code }
                if (remove.isNotEmpty()) {
                    TranslatePacks.deleteChatLangs(ctx, remove)
                    toast(ctx, "Removed: ${remove.joinToString(", ") { Translator.name(it) }}")
                }
                if (add.isNotEmpty()) confirmChatLangs(ctx, add, fresh)
                fresh()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun confirmChatLangs(ctx: Context, add: List<String>, fresh: () -> Unit) {
        val names = add.joinToString(", ") { Translator.name(it) }
        val mb = (TranslatePacks.chatLangBytes(ctx, add) + 500_000) / 1_000_000
        TBuilder(ctx, android.R.style.Theme_Material_Dialog_Alert)
            .setTitle("Download better translation from $names?")
            .setMessage("$mb MB download. Chat lines in these languages are then translated into English with a model made " +
                "just for that language, instead of the general one. From PurpleTV ReVive's GitHub releases (${TranslatePins.TAG_3}), " +
                "checked before it is used. Use Wi-Fi if your mobile data is limited.\n\n" + Translator.credits())
            .setPositiveButton("Download") { _, _ ->
                TranslatePacks.downloadChatLangs(ctx, add, { fresh() }) { ok, msg ->
                    // Lines translated before through the general model are translated again with the new one.
                    if (ok) { Translator.clearCache(); ChatTranslate.clearCache() }
                    AdTime.toast(msg); fresh()
                }
                fresh()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun downloadTranslate(ctx: Context, set: (String) -> Unit) {
        val lang = ChatTranslate.target()
        val name = Translator.name(lang)
        if (!TranslatePacks.supported()) { toast(ctx, "Translation needs a phone with a 64-bit ARM processor"); return }
        if (Translator.downloading()) { toast(ctx, "Translation files are already downloading"); return }
        // Every part this language's download brings, not "can translate something": with only a
        // chat language's own model there, the general into English model is still missing.
        if (TranslatePacks.packsFor(lang).all { SttPacks.ready(ctx, it) }) { toast(ctx, "$name is already downloaded and checked"); return }
        TBuilder(ctx, android.R.style.Theme_Material_Dialog_Alert)
            .setTitle("Download $name?")
            .setMessage(Translator.packLine(ctx, lang) + ". From PurpleTV ReVive's GitHub releases (${TranslatePins.TAG}), " +
                "checked before it is used. Use Wi-Fi if your mobile data is limited.\n\n" + Translator.credits())
            .setPositiveButton("Download") { _, _ ->
                val fresh = { set(Translator.packLine(ctx, lang)) }
                Translator.download(ctx, lang, { fresh() }) { _, msg -> AdTime.toast(msg); fresh() }
                fresh()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private val PLAYER = listOf(
        Toggle("Hide \"Mature content\"",
            "Enabling this option removes the UI elements associated with the mature content warning",
            ViewHider.KEY_MATURE, done = true),
        Toggle("Use the classic stream screen",
            "Twitch 31.5 and newer open live streams on phones in a new screen that PurpleTV cannot reach (no 7TV, BTTV or FFZ emotes, badges or chat tweaks there). This keeps the classic one. Tablets always use it",
            ClassicTheatre.KEY, def = true, done = true),
        Toggle("Use the whole screen in fullscreen",
            "On phones with a camera hole, let the landscape player use the strip beside the hole instead of leaving it black, so the video sits in the middle of the screen and zooming fills it",
            CutoutFill.KEY, def = true, done = true),
        Toggle("Always fullscreen",
            "Hide the status bar everywhere in Twitch, so the player can also use the top of the screen in portrait. Swipe down from the top edge to see it for a moment",
            AlwaysFullscreen.KEY, done = true),
        Toggle("Disable low latency",
            "Live streams play a few seconds further behind, but stutter and rebuffer less on a weak connection. Applies from the next stream you open.",
            PlayerStats.KEY_NO_LOW_LATENCY, done = true),
        Toggle("Turn off autoplay", "When a video or clip ends, don't play the next one by itself. The Up next card stays so you can still tap it",
            ChatGuards.KEY_NO_AUTOPLAY, done = true),
        Toggle("Show stats button",
            "A button in the player controls that shows quality, bitrate, frame rate, delay behind live, buffer and dropped frames over the video",
            PlayerStats.KEY_STATS, done = true),
        Toggle("Go back in live streams",
            "A bar in the live player's controls goes back to any moment since the stream began, and LIVE comes back, like on Twitch's website. Twitch offers it on Affiliate and Partner channels to viewers with Turbo or an ad-free subscription to the channel",
            LiveRewind.KEY, def = true, done = true),
        Toggle("Show refresh button",
            "Enable the display of a refresh button, allowing you to manually refresh the stream",
            RefreshButton.KEY, def = true, done = true),
        Toggle("Show clip and save button",
            "A button in the live player that makes a Twitch clip of the last moments and saves it as a video in Movies/PurpleTV on your phone. The clip is a normal Twitch clip, so it also shows on the channel",
            ClipSave.KEY, def = true, done = true),
        Toggle("Show two streams button",
            "A button in the live player that opens a second live channel beside this one, each with its own chat, and keeps both playing in picture-in-picture when you leave the app",
            TwoStreams.KEY, def = true, done = true),
        Toggle("Stacked chats",
            "In a tall window, two streams puts each stream directly above its own full-width chat. Off shows both streams on top and the two chats side by side below them",
            TwoStreamsRoot.KEY_STACKED, def = false, done = true),
        Toggle("Keep the stream up in settings",
            "Opening Twitch settings puts the stream in picture-in-picture, adds a settings button to the chat settings sheet, and brings the stream back when you leave settings",
            SettingsPip.KEY, def = true, done = true),
        Toggle("Gift subs in the browser",
            "Gift a Sub buttons open the streamer's subs page in your phone's browser instead of Twitch's in-app purchase. Gifting from a chat member's card also copies their name. Subscribe works as before",
            GiftBrowser.KEY, def = true, done = true),
        Slide("Two streams chat size", "Makes the chats on the two streams screen smaller so more fits, in %",
            TwoStreamsRoot.KEY_CHAT_SIZE, min = 60, max = 100, def = TwoStreamsRoot.CHAT_SIZE_DEF, step = 5, done = true),
        Toggle("Hide Unfollow button", "", "hide_unfollow_button", done = true),
        Toggle("Hide \"Follow/Subscribe\" button", "", "hide_fsb", done = true),
        Toggle("Hide \"Create clip button\"", "", "hide_player_create_clip_button", done = true),
        Toggle("Hide \"Share button\" for Live streams", "", "hide_player_live_share_button",
            done = true),
        Toggle("Disable chromecast", "", "disable_cast", done = true),
        Toggle("Show video filters button",
            "A button in the player controls with brightness, contrast, clarity, texture, saturation and vibrance for lives and VODs",
            VideoFilters.KEY_BUTTON, def = true, done = true),
        Slide("Player forward seek", "How far the VOD forward button jumps, in seconds", VodSeek.KEY_FWD,
            min = 5, max = 120, def = 30, step = 5, done = true),
        Slide("Player backward seek", "How far the VOD back button jumps, in seconds", VodSeek.KEY_BACK,
            min = 5, max = 120, def = 10, step = 5, done = true)
    ) + ADS

    private val GESTURES = listOf(
        Toggle("Volume gesture control",
            "Swipe up or down on the right half of the landscape player to change the volume",
            PlayerGestures.KEY_VOLUME, done = true),
        Toggle("Brightness gesture control",
            "Swipe up or down on the left half of the landscape player to change the brightness",
            PlayerGestures.KEY_BRIGHTNESS, done = true)
    )

    private val VIEW = listOf(
        Toggle("Twitch Stories", "Show the row of Twitch Stories at the top of Home. Turn off to hide it",
            ViewHider.KEY_STORIES, def = true, done = true),
        Toggle("Hide Browse (search) tab", "Removes \"Browse\", the magnifying glass, from the navigation bar",
            ViewHider.KEY_BROWSE, done = true),
        Toggle("Open Home on Following",
            "Home starts on the Following tab instead of Live",
            HomeTabs.KEY_DEFAULT_FOLLOWING, def = true, done = true),
        Toggle("Hide Live & Clips tabs on Home",
            "Removes the Live and Clips tabs and keeps you on Following",
            HomeTabs.KEY, done = true),
        Toggle("Hide \"Categories\" on Following", "Removes the followed categories row from the Following page",
            FollowingSections.KEY_GAMES, done = true),
        Toggle("Hide \"Continue Watching\" on Following", "Removes the videos you started from the Following page",
            FollowingSections.KEY_RESUME, done = true),
        Toggle("Hide \"Offline Channels\" on Following", "Removes your offline channels from the Following page",
            FollowingSections.KEY_OFFLINE, done = true),
        Toggle("Show timer button", "A sleep timer (clock button) in the player controls that closes Twitch, or only pauses the stream, after a chosen time",
            SleepTimer.KEY, def = SleepTimer.DEF, done = true),
        Toggle("Hide \"Create\" (plus) button", "Removes the plus button from the navigation bar, in portrait and landscape",
            "hide_create_button", done = true)
    )

    private val DEV = listOf(
        Toggle("Fix push notifications",
            "Lets a patched Twitch register for push notifications, which it otherwise cannot because it is signed with a different key",
            PushFix.KEY, def = true, done = true)
    )

    private val INFO = listOf(
        Drop("App language", "The language of PurpleTV's own menus and messages. Twitch's own text follows the phone",
            I18n.KEY, I18n.LANGS.map { it.second }, def = 0, done = true),
        Link("Source code", "github.com/alienware377/PurpleTV-ReVive",
            "https://github.com/alienware377/PurpleTV-ReVive"),
        Link("Report an issue", "Bug reports and feature requests",
            "https://github.com/alienware377/PurpleTV-ReVive/issues"),
        Link("7TV", "7tv.app", "https://7tv.app"),
        Link("BetterTTV", "betterttv.com", "https://betterttv.com"),
        Link("FrankerFaceZ", "frankerfacez.com", "https://frankerfacez.com"),
        // The speech-to-text downloads. The model's licence (CC-BY-SA) asks for this credit. The
        // licence files inside the packs sit in Twitch's private storage, where nobody can open
        // them, so the release page that carries them (and the source links) is linked here.
        Link("sherpa-onnx", "The speech-to-text engine, by k2-fsa, Apache-2.0, with ONNX Runtime (MIT). " +
            "It includes espeak-ng (GPL-3.0)",
            "https://github.com/k2-fsa/sherpa-onnx"),
        Link("Kroko ASR by Banafo, CC-BY-SA", "The English, Spanish, German and French speech models for speech-to-text captions, " +
            "converted for sherpa-onnx by csukuangfj",
            "https://huggingface.co/Banafo/Kroko-ASR"),
        Link("CC BY-SA 4.0", "The licence of the Kroko speech models",
            PackPins.MODEL_LICENCE_URL),
        Link("Vosk by Alpha Cephei, Apache-2.0", "The Russian speech model (small streaming), converted for sherpa-onnx by csukuangfj",
            "https://huggingface.co/alphacep/vosk-model-small-streaming-ru"),
        Link("Korean streaming Zipformer by johnBamma, Apache-2.0", "The Korean speech model, converted for sherpa-onnx by k2-fsa",
            "https://huggingface.co/johnBamma/icefall-asr-ksponspeech-pruned-transducer-stateless7-streaming-2024-06-12"),
        Link("Chinese streaming Zipformer CTC by k2-fsa, Apache-2.0", "The Chinese speech model (small)",
            "https://huggingface.co/csukuangfj/icefall-streaming-zipformer-small-ctc-zh-2025-04-01"),
        Link("ReazonSpeech k2 v2 by Reazon Human Interaction Lab, Apache-2.0", "The Japanese speech model",
            "https://huggingface.co/reazon-research/reazonspeech-k2-v2"),
        Link("Omnilingual ASR by Meta, Apache-2.0", "The many-language speech model behind Filipino, Lithuanian and Auto, " +
            "converted for sherpa-onnx by csukuangfj",
            "https://github.com/facebookresearch/omnilingual-asr"),
        Link("GigaAM by Sber, MIT", "The Russian speech model, converted for sherpa-onnx by csukuangfj",
            "https://github.com/salute-developers/GigaAM"),
        Link("Whisper by OpenAI, MIT", "The speech model behind Auto (converted for sherpa-onnx by csukuangfj) and, trained further on Twitch chat speech, English (Twitch slang)",
            "https://github.com/openai/whisper"),
        Link("Silero VAD by the Silero Team, MIT", "Finds where each sentence starts and ends for the Japanese and many-language models",
            "https://github.com/snakers4/silero-vad"),
        Link("Captions downloads: licences and source", "The full licence texts of the engine and the English speech model, " +
            "and where their source is",
            PackPins.RELEASE_PAGE),
        Link("More speech models: licences and source", "The licence texts and sources of the speech models for other stream languages",
            SttModels.RELEASE_PAGE2),
        Link("Whole sentence speech models: licences and source", "The licence texts and sources of the Japanese and many-language speech models",
            SttModels.RELEASE_PAGE3),
        Link("Auto speech model: licences and source", "The licence texts and source of Whisper base",
            SttModels.RELEASE_PAGE4),
        Link("English (Twitch slang) speech model: licences and source", "The licence texts, source and training data of Whisper base.en trained further",
            SttModels.RELEASE_PAGE5),
        Link("Russian speech model: licences and source", "The licence texts and source of GigaAM",
            SttModels.RELEASE_PAGE6)
    )

    private val UPDATES = listOf(
        Toggle("Check for updates",
            "Look for a new PurpleTV ReVive version on GitHub when Twitch starts, a few times a day at most, " +
                "and show what changed",
            UpdateChecker.KEY, def = true, done = true),
        Custom("Check for updates now",
            "You have PurpleTV ReVive " + BuildConfig.VERSION_NAME.substringBefore("-twitch") +
                " on Twitch " + TwitchVersion.name + ". It is made for Twitch " + TwitchVersion.SUPPORTED + ".",
            { UpdateChecker.checkNow(it) })
    )

    /** The master switch, and the only row shown while it is off. */
    private val MASTER = Toggle("PurpleTV enabled",
        "Turn this off to get the stock Twitch app back. Everything else stays as you set it. " +
            "Restart the Twitch app for the change to take effect.",
        Settings.KEY_ENABLED, def = true, done = true)

    private val ROOT = listOf(
        MASTER,
        Sub("Third Party Services", items = THIRD_PARTY),
        Sub("Chat", items = CHAT),
        Sub("Captions & translation", items = TRANSLATE),
        Sub("Player", items = PLAYER),
        Sub("Gestures", items = GESTURES),
        Sub("View", items = VIEW),
        Sub("Dev", items = DEV),
        Custom("Sync settings across devices",
            "Keep your PurpleTV settings the same on all your devices, through one small file in your Google Drive. No sign-in needed",
            { SettingsSync.show(it) }),
        Custom("Show tips again",
            "Bring back the one-time tips you closed, like the video filters and pinned suggestions tips",
            { ctx ->
                for (k in TIP_KEYS) Settings.set(k, false)
                toast(ctx, "Tips will show again")
                ViewHider.reapply()
            }),
        Sub("Updates", items = UPDATES),
        Sub("Info", items = INFO)
    )

    /** Every "closed for good" tip, so they can all be brought back at once. */
    private val TIP_KEYS = listOf(VideoFilters.KEY_TIP, Pins.KEY_TIP_DISMISSED, EmoteHooks.KEY_LINK_TIP, DeletedTip.KEY, FavBar.KEY_TIP, DualTip.KEY)

    // ---------------------------------------------------------------- entry point

    /**
     * While the master switch is off, none of the features are wired, so showing their rows would
     * offer settings that do nothing. The screen collapses to the switch itself, which is also
     * the only way back, since every other entry point into this menu belongs to a feature that is
     * currently not running.
     */
    /** The Chat page on its own, for the deleted-message tip. */
    fun showChat(ctx: Context) = showScreen(ctx, "Chat", CHAT)

    fun show(ctx: Context) = showScreen(
        ctx, "PurpleTV Settings",
        if (Settings.get(Settings.KEY_ENABLED, true)) ROOT else listOf(MASTER)
    )

    /** Menu pages open now, so a row can close them all and show the stream again. */
    private val openPages = ArrayList<java.lang.ref.WeakReference<Dialog>>()

    private fun closeAll() {
        for (d in openPages.mapNotNull { it.get() }) runCatching { d.dismiss() }
        openPages.clear()
    }

    /** The settings page in front of [a], if one is open. */
    fun topPage(a: android.app.Activity): Dialog? = openPages.asReversed().firstNotNullOfOrNull { ref ->
        ref.get()?.takeIf { it.isShowing && (it.ownerActivity == null || it.ownerActivity === a) }
    }

    /** Closes the menu; back on the stream, the live captions show with a handle to drag them by. */
    private fun moveCaptions(ctx: Context) {
        if (!LiveCaptions.startMove()) { toast(ctx, "Turn live captions on first, then move them from here"); return }
        closeAll()
        toast(ctx, "Go back to the stream and drag the captions by their handle, then tap Done")
    }

    private fun showScreen(ctx: Context, title: String, items: List<Item>) {
        val dlg = Dialog(ctx, android.R.style.Theme_Material_NoActionBar)
        dlg.requestWindowFeature(Window.FEATURE_NO_TITLE)
        openPages.add(java.lang.ref.WeakReference(dlg))
        dlg.setOnDismissListener {
            openPages.removeAll { it.get() == null || it.get() === dlg }
            InAppUpdate.pagesChanged()
        }

        val root = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(BG)
            layoutDirection = if (I18n.rtl()) View.LAYOUT_DIRECTION_RTL else View.LAYOUT_DIRECTION_LTR
        }
        // Newer Twitch draws edge to edge, so keep the page clear of the status and navigation bars.
        root.setOnApplyWindowInsetsListener { v, insets ->
            if (android.os.Build.VERSION.SDK_INT >= 30) {
                val i = insets.getInsets(android.view.WindowInsets.Type.systemBars() or android.view.WindowInsets.Type.displayCutout())
                v.setPadding(i.left, i.top, i.right, i.bottom)
            } else @Suppress("DEPRECATION") {
                v.setPadding(insets.systemWindowInsetLeft, insets.systemWindowInsetTop, insets.systemWindowInsetRight, insets.systemWindowInsetBottom)
            }
            insets
        }
        root.addView(header(ctx, title) { dlg.dismiss() })

        val list = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }
        for (item in items) list.addView(row(ctx, item))
        if (items.isEmpty()) {
            list.addView(TextView(ctx).apply {
                text = "Not implemented yet"
                setTextColor(TEXT_DIM)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
                setPadding(dp(ctx, 16f), dp(ctx, 24f), dp(ctx, 16f), dp(ctx, 24f))
            })
        }
        root.addView(ScrollView(ctx).apply { addView(list) },
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))

        dlg.setContentView(root)
        dlg.window?.setLayout(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
        dlg.show()
        InAppUpdate.pagesChanged()
    }

    private fun header(ctx: Context, title: String, onBack: () -> Unit): View =
        LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(BG_ROW)
            setPadding(dp(ctx, 8f), dp(ctx, 12f), dp(ctx, 16f), dp(ctx, 12f))
            addView(TextView(ctx).apply {
                text = "←"
                setTextColor(TEXT)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 20f)
                setPadding(dp(ctx, 8f), 0, dp(ctx, 12f), 0)
                setOnClickListener { onBack() }
            })
            addView(TextView(ctx).apply {
                text = I18n.t(title)
                setTextColor(TEXT)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 18f)
                typeface = android.graphics.Typeface.DEFAULT_BOLD
            })
        }

    /** Build one settings row. Rows for unimplemented features are dimmed and inert. */
    private fun row(ctx: Context, item: Item): View {
        if (item is Header) return TextView(ctx).apply {
            text = I18n.t(item.title)
            setTextColor(PURPLE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            typeface = android.graphics.Typeface.DEFAULT_BOLD
            setPadding(dp(ctx, 16f), dp(ctx, 20f), dp(ctx, 16f), dp(ctx, 4f))
        }
        if (item is Note) return TextView(ctx).apply {
            text = I18n.t(item.summary)
            setTextColor(TEXT_DIM)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setPadding(dp(ctx, 16f), dp(ctx, 8f), dp(ctx, 16f), dp(ctx, 16f))
        }
        val box = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(ctx, 16f), dp(ctx, 12f), dp(ctx, 16f), dp(ctx, 12f))
        }
        val titleRow = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val titleView = TextView(ctx).apply {
            text = I18n.t(item.title)
            setTextColor(TEXT)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
        }
        titleRow.addView(titleView,
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))

        var valueView: TextView? = null
        when (item) {
            is Toggle -> titleRow.addView(android.widget.Switch(ctx).apply {
                isChecked = Settings.get(item.key, item.def)
                isEnabled = item.done
                setOnCheckedChangeListener { _, v ->
                    Settings.set(item.key, v)
                    if (item.key == Settings.KEY_ENABLED) {
                        // Hooks are installed once, at startup, so this cannot take effect until
                        // the app is started again. Say so rather than letting it look broken.
                        toast(ctx, if (v) "PurpleTV on. Restart the Twitch app"
                                   else "PurpleTV off. Restart the Twitch app")
                        return@setOnCheckedChangeListener
                    }
                    // The format is baked into each BTTV url at fetch time, like quality is.
                    if (item.key == EmoteQuality.KEY_BTTV_WEBP || item.key == EmoteRepo.KEY_HOMIES)
                        EmoteRepo.refetch()
                    // Both take effect on the live chat behind the menu.
                    ViewHider.reapply()
                    ChatAppearance.reapply()
                    HomeTabs.reapply()
                    // Switching a badge source on for the first time has to fetch its manifest;
                    // switching one off is free (forUser filters on the toggle every render).
                    if (v) {
                        if (item.key == Pronouns.KEY) Pronouns.loadAsync() else BadgeRepo.refresh()
                    }
                    // 7TV's badges come over a live socket, which switching off should also close.
                    if (!v && item.key == BadgeRepo.KEY_7TV) SevenTvBadges.sync()
                    if (item.key == AlwaysFullscreen.KEY || item.key == CutoutFill.KEY) AlwaysFullscreen.refresh()
                    // The user's own switch: speech to text may put its hooks in now (see Stt.maybeHook).
                    AdBreakSettings.changed(item.key, byUser = true)
                    if (item.key == Stt.KEY && v) sttNeedsDownloads(ctx)
                }
            })
            is IntToggle -> titleRow.addView(android.widget.Switch(ctx).apply {
                isChecked = Settings.getInt(item.key, item.def) != 0
                isEnabled = item.done
                setOnCheckedChangeListener { _, v ->
                    Settings.setInt(item.key, if (v) 1 else 0)
                    AdBreakSettings.changed(item.key, byUser = true)
                }
            })
            is Sub -> titleRow.addView(TextView(ctx).apply {
                text = "›"
                setTextColor(TEXT_DIM)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 20f)
            })
            is Link -> titleRow.addView(TextView(ctx).apply {
                text = "↗"
                setTextColor(TEXT_DIM)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
            })
            is Drop -> valueView = TextView(ctx).apply {
                text = I18n.t(item.options.getOrElse(item.current()) { "" })
                setTextColor(if (item.done) PURPLE else TEXT_DIM)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            }.also { titleRow.addView(it) }
            is Slide -> valueView = TextView(ctx).apply {
                text = Settings.getInt(item.key, item.def).toString()
                setTextColor(if (item.done) PURPLE else TEXT_DIM)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            }.also { titleRow.addView(it) }
            is Custom, is Action -> titleRow.addView(TextView(ctx).apply {
                text = "›"
                setTextColor(TEXT_DIM)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 20f)
            })
            // Drawn above and returned early; listed so this stays exhaustive.
            is Header, is Note -> {}
        }
        box.addView(titleRow)

        // An Action works its summary out now; a failure there must not break the page.
        val summary = if (item is Action) runCatching { item.describe(ctx) }.getOrDefault("") else item.summary
        var summaryView: TextView? = null
        if (summary.isNotBlank() || item is Action) {
            val sv = TextView(ctx).apply {
                text = I18n.t(summary)
                setTextColor(TEXT_DIM)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                setPadding(0, dp(ctx, 3f), dp(ctx, 40f), 0)
            }
            box.addView(sv)
            summaryView = sv
            if (item is Action && item.live) keepFresh(ctx, sv, item)
        }

        // A slider needs its track inline, under the label.
        if (item is Slide) {
            box.addView(SeekBar(ctx).apply {
                max = (item.max - item.min) / item.step
                progress = (Settings.getInt(item.key, item.def) - item.min) / item.step
                isEnabled = item.done
                setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                    override fun onProgressChanged(sb: SeekBar, p: Int, fromUser: Boolean) {
                        val v = item.min + p * item.step
                        valueView?.text = v.toString()
                        if (!fromUser) return
                        // The sliders with a visible effect behind the menu save on every step, so
                        // it can be watched while dragging. The others save once the finger lifts:
                        // each save also writes the sync times and schedules a sync.
                        if (live || !tracking) save(v)
                    }
                    private var tracking = false
                    private val live = item.key == Settings.KEY_CHAT_OPACITY || item.key == ChatTransparency.KEY_CHAT_WIDTH ||
                        item.key == ChatTransparency.KEY_CHAT_WIDTH_WIDE || item.key == ChatAppearance.KEY_FONT_SIZE
                    private fun save(v: Int) {
                        if (Settings.getInt(item.key, item.def) == v && !live) return
                        Settings.setInt(item.key, v)
                        if (item.key == Settings.KEY_CHAT_OPACITY || item.key == ChatTransparency.KEY_CHAT_WIDTH ||
                            item.key == ChatTransparency.KEY_CHAT_WIDTH_WIDE) ChatTransparency.reapply()
                        if (item.key == ChatAppearance.KEY_FONT_SIZE) ChatAppearance.reapply()
                        AdBreakSettings.changed(item.key)
                    }
                    override fun onStartTrackingTouch(sb: SeekBar) { tracking = true }
                    override fun onStopTrackingTouch(sb: SeekBar) {
                        tracking = false
                        save(item.min + sb.progress * item.step)
                    }
                })
            })
        }

        if (!item.done) {
            box.alpha = 0.38f
            box.setOnClickListener { toast(ctx, "\"${item.title}\" isn't implemented yet") }
        } else when (item) {
            is Sub -> box.setOnClickListener { showScreen(ctx, item.title, item.items) }
            is Link -> box.setOnClickListener {
                runCatching {
                    ctx.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(item.url))
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                }.onFailure { toast(ctx, "Couldn't open link") }
            }
            is Drop -> box.setOnClickListener { pickOption(ctx, item, valueView) }
            is Custom -> box.setOnClickListener { item.onClick(ctx) }
            is Action -> box.setOnClickListener {
                val sv = summaryView
                runCatching { item.onClick(ctx) { s -> sv?.text = I18n.t(s) } }
                    .onFailure { log("menu ${item.title} failed: $it"); toast(ctx, "That did not work, sorry") }
            }
            else -> {}
        }
        return box
    }

    private fun pickOption(ctx: Context, item: Drop, valueView: TextView?) {
        val cur = item.current()
        TBuilder(ctx, android.R.style.Theme_Material_Dialog_Alert)
            .setTitle(item.title)
            .setSingleChoiceItems(item.options.toTypedArray(), cur) { d, which ->
                item.store(which)
                valueView?.text = I18n.t(item.options[which])
                // An ad playing right now takes the new level at once.
                if (item.key == AdVolume.KEY) AdVolume.refresh()
                AdBreakSettings.changed(item.key)
                // Quality is baked into each CDN url at fetch time, so re-download at the new size.
                if (item.key == EmoteQuality.KEY && which != cur) {
                    EmoteRepo.refetch()
                    toast(ctx, "Re-downloading emotes at ${item.options[which].lowercase()} quality")
                }
                d.dismiss()
            }
            .show()
    }

    // ---------------------------------------------------------------- ad-break helpers

    /**
     * Speech-to-text was just switched on: say what is still missing, if anything. With Auto any
     * speech model will do here, as for the hooks: the one a channel needs is named in the caption
     * box once the channel is known.
     */
    private fun sttNeedsDownloads(ctx: Context) {
        when {
            !SttPacks.supported() -> toast(ctx, "Speech-to-text needs a phone with a 64-bit ARM processor")
            !SttPacks.hookReady(ctx) ->
                toast(ctx, "Now download the captions engine and the speech model below")
        }
    }

    /** Re-work an [Action]'s summary every second while it is on screen, and stop when it is not. */
    private fun keepFresh(ctx: Context, v: TextView, item: Action) {
        val tick = object : Runnable {
            override fun run() {
                if (!v.isAttachedToWindow) return
                runCatching { I18n.t(item.describe(ctx)) }.onSuccess { if (v.text.toString() != it) v.text = it }
                v.postDelayed(this, 1000L)
            }
        }
        v.addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
            override fun onViewAttachedToWindow(x: View) { x.removeCallbacks(tick); x.postDelayed(tick, 1000L) }
            override fun onViewDetachedFromWindow(x: View) { x.removeCallbacks(tick) }
        })
    }

    private fun mb(b: Long) = (b + 500_000) / 1_000_000

    /** What a download row says: what the pack is, its sizes, and whether it is there or how far. */
    private fun packSummary(ctx: Context, model: Boolean): String {
        if (model && SttModels.auto()) return autoSummary(ctx)
        return (if (model) SttModels.offered(SttModels.chosen()).let { "${it.what.replaceFirstChar { c -> c.uppercase() }}, for the stream language above. ${shortCredit(it)}. " }
         else "sherpa-onnx ${PackPins.SHERPA_VERSION}, by k2-fsa (Apache-2.0), includes espeak-ng (GPL-3.0). ") +
            SttPacks.packLine(ctx, model)
    }

    /**
     * The speech model row with Auto, where each stream gets its own language's model: which are
     * downloaded, what the all-languages model is for, and a tap to download a language
     * ([pickLanguage]). While one downloads, how far it is.
     */
    private fun autoSummary(ctx: Context): String {
        if (!SttPacks.supported()) return "Not available on this phone: it needs a 64-bit ARM processor"
        SttPacks.MODEL_PACKS.firstOrNull { it.busy.get() }?.let { p ->
            return if (p.progress < 90) "Downloading: ${p.progress}%" else "Checking and unpacking: ${p.progress}%"
        }
        // Each name on its own through I18n, since the list as a whole is no known text. The short
        // name for the all-languages model: the sentence after the list says what it is for.
        val have = speechDownloads().filter {
            SttPacks.ready(ctx, SttPacks.modelPack(it.first())) || SttPacks.ready(ctx, SttPacks.modelPack(SttModels.offered(it.first())))
        }
            .joinToString(", ") { downloadName(it, short = true) }.ifEmpty { I18n.t("none yet") }
        return "Auto: each stream uses the speech model for its language. Downloaded: ${have}. " +
            "The all-languages model (Whisper base) finds a stream's language as it starts, and hears languages that have no model of their own. " +
            "Tap to download a language"
    }

    /** Every speech model download once, the all-languages model first; languages that share one are listed together. */
    private fun speechDownloads(): List<List<SttModel>> =
        SttModels.ALL.groupBy { it.asset }.values.sortedBy { if (it.first() === SttModels.WHISPER) 0 else 1 }

    /**
     * A download's name in the list, already in the language PurpleTV is shown in. The
     * all-languages model says what it is for, unless [short].
     */
    private fun downloadName(ms: List<SttModel>, short: Boolean = false): String = when {
        ms.first() !== SttModels.WHISPER -> ms.joinToString(", ") { I18n.t(it.label) }
        short -> I18n.t("All languages (Whisper base)")
        else -> I18n.t("All languages (Whisper base): finds each stream's language, and hears languages without a model of their own")
    }

    /**
     * Auto's "Download a language": every speech model with its size, or that it is downloaded
     * or downloading. A tap asks first with its size and licence, as for a language picked above,
     * and downloads it the same way, checked against its pins.
     */
    private fun pickLanguage(ctx: Context, set: (String) -> Unit) {
        if (!SttPacks.supported()) { toast(ctx, "Speech-to-text needs a phone with a 64-bit ARM processor"); return }
        val all = speechDownloads()
        val rows = all.map { ms ->
            val p = SttPacks.modelPack(SttModels.offered(ms.first()))
            val name = downloadName(ms)
            when {
                p.busy.get() -> "$name (downloading ${p.progress}%)"
                SttPacks.ready(ctx, p) -> "$name (downloaded)"
                else -> "$name (${mb(p.bytes)} MB)"
            }
        }.toTypedArray()
        TBuilder(ctx, android.R.style.Theme_Material_Dialog_Alert)
            .setTitle("Download a language")
            .setItems(rows) { _, which -> downloadPack(ctx, model = true, set = set, pick = all[which].first()) }
            .setNegativeButton("Cancel", null)
            .show()
    }

    /** The model's credit up to its first address, for a one line summary. */
    private fun shortCredit(m: SttModel): String =
        m.credit.substringBefore(" (").trim() + " (" + m.licence + ")"

    /**
     * Each pack is its own download, started only after the user agrees to its size. The files
     * come from the captions-pack release of PurpleTV ReVive on GitHub and are checked against
     * their pinned SHA-256 before anything is used.
     */
    private fun downloadPack(ctx: Context, model: Boolean, set: (String) -> Unit, pick: SttModel? = null) {
        // With Auto the row offers every language instead, and comes back here with the one tapped.
        if (model && pick == null && SttModels.auto()) { pickLanguage(ctx, set); return }
        val m = SttModels.offered(pick ?: SttModels.chosen())
        val what = if (model) m.what else "captions engine"
        val pack = if (model) SttPacks.modelPack(m) else SttPacks.ENGINE
        if (!SttPacks.supported()) { toast(ctx, "Speech-to-text needs a phone with a 64-bit ARM processor"); return }
        if (pack.busy.get()) { toast(ctx, "The $what is already downloading"); return }
        if (SttPacks.ready(ctx, pack)) {
            toast(ctx, "The $what is already downloaded and checked"); return
        }
        val bytes = if (model) m.bytes else PackPins.ENGINE_BYTES
        val unpacked = if (model) m.unpackedBytes else PackPins.ENGINE_UNPACKED_BYTES
        val tag = if (model) m.tag else PackPins.TAG
        // Plain text in a dialog, so the addresses are written out. Licences and source: the release page.
        val credit = if (model) "\n\n" + m.credit + ". Licence and source: " +
                         (when (m.tag) {
                             PackPins.TAG -> PackPins.RELEASE_PAGE
                             SttModels.TAG3 -> SttModels.RELEASE_PAGE3
                             SttModels.TAG4 -> SttModels.RELEASE_PAGE4
                             SttModels.TAG5 -> SttModels.RELEASE_PAGE5
                             SttModels.TAG6 -> SttModels.RELEASE_PAGE6
                             else -> SttModels.RELEASE_PAGE2
                         }) +
                         (if (m.kind == SttModel.Kind.OMNILINGUAL_CTC) "\n\nIt needs a lot of memory while captions run (about 400 MB more), " +
                             "so it suits phones with 8 GB or more." else "")
                     else "\n\nsherpa-onnx by k2-fsa (Apache-2.0) with ONNX Runtime (MIT); it includes espeak-ng (GPL-3.0). " +
                         "Licences and source: ${PackPins.RELEASE_PAGE}"
        TBuilder(ctx, android.R.style.Theme_Material_Dialog_Alert)
            .setTitle("Download the $what?")
            .setMessage("About ${mb(bytes)} MB from PurpleTV ReVive's GitHub releases ($tag). " +
                "It takes ${mb(unpacked)} MB on this phone and is checked before it is used. " +
                "Use Wi-Fi if your mobile data is limited." + credit)
            .setPositiveButton("Download") { _, _ ->
                val fresh = { set(packSummary(ctx, model)) }
                // The download ends on its own time, maybe in the middle of an ad: the toast then
                // waits until the ad is over (the row's own summary already shows the result).
                val done = { _: Boolean, msg: String -> AdTime.toast(msg); fresh() }
                if (model) SttPacks.downloadModel(ctx, { fresh() }, done, m)
                else SttPacks.downloadEngine(ctx, { fresh() }, done)
                fresh()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun confirmDeletePacks(ctx: Context) {
        TBuilder(ctx, android.R.style.Theme_Material_Dialog_Alert)
            .setTitle("Delete the captions files?")
            .setMessage("The captions engine and every speech model are removed from this phone, and a download " +
                "that is running stops. Speech-to-text works again once the engine and the stream language's model are downloaded again.")
            .setPositiveButton("Delete") { _, _ ->
                SttPacks.deleteAll(ctx)
                toast(ctx, "Captions files deleted")
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    /** Names of the voices from the last list shown, so the row can name the one picked. */
    private val voiceNames = HashMap<String, String>()

    private fun voiceSummary(ctx: Context): String {
        val pkg = Settings.getString(ReadAloud.KEY_ENGINE, "")
        val name = if (pkg.isEmpty()) "Phone's default voice" else voiceNames[pkg] ?: appLabel(ctx, pkg) ?: pkg
        val now = if (ReadAloud.on()) " (${ReadAloud.status()})" else ""
        return "$name$now. Offline voices only. Classic voices like eSpeak NG or RHVoice can be installed " +
            "from the Play Store or F-Droid, and show up here when you open this list again"
    }

    /** An app's name, when Android lets Twitch see that app. */
    private fun appLabel(ctx: Context, pkg: String): String? = runCatching {
        val pm = ctx.packageManager
        pm.getApplicationLabel(pm.getApplicationInfo(pkg, 0)).toString()
    }.getOrNull()?.takeIf { it.isNotBlank() }

    /** The installed offline voices, with "Test voice" to hear the one in use. */
    private fun pickVoice(ctx: Context, set: (String) -> Unit) {
        val list = runCatching { ReadAloud.engines(ctx) }.getOrNull().orEmpty()
            .ifEmpty { listOf("" to "Phone's default voice") }
        for ((p, l) in list) if (p.isNotEmpty()) voiceNames[p] = l
        val cur = Settings.getString(ReadAloud.KEY_ENGINE, "")
        val at = list.indexOfFirst { it.first == cur }.coerceAtLeast(0)
        TBuilder(ctx, android.R.style.Theme_Material_Dialog_Alert)
            .setTitle("Voice for read-aloud")
            .setSingleChoiceItems(list.map { it.second }.toTypedArray(), at) { d, which ->
                val pkg = list[which].first
                if (pkg != cur) {
                    Settings.setString(ReadAloud.KEY_ENGINE, pkg)
                    AdBreakSettings.changed(ReadAloud.KEY_ENGINE)
                }
                set(voiceSummary(ctx))
                d.dismiss()
            }
            .setNeutralButton("Test voice") { _, _ -> runCatching { ReadAloud.test() } }
            .setNegativeButton("Close", null)
            .show()
    }

    private fun dp(ctx: Context, v: Float): Int =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v, ctx.resources.displayMetrics).toInt()
}

/**
 * Ad-break settings take effect at once, from the menu, DevBridge and sync alike: the preview
 * places itself again, read-aloud picks up a new voice or stops, and speech to text hooks, loads
 * or unloads to match (it runs only when its own switch is on and someone uses the text: the
 * caption box or read-aloud). Its own small object, so DevBridge and sync can call it without
 * setting up the whole menu tree. Each step guarded, so a failure never breaks the caller.
 */
object AdBreakSettings {
    /**
     * [byUser]: a switch the user just changed in the menu, or a test command. Only then may speech
     * to text put its IVS hooks in, outside any ad; sync never passes it (see Stt.maybeHook).
     */
    fun changed(key: String, byUser: Boolean = false) {
        if (key.startsWith("pbyp_")) runCatching { PbypPreview.reapply() }
        if (key.startsWith("read_aloud")) runCatching { ReadAloud.refresh() }
        if (key == Stt.KEY || key == CaptionHub.KEY || key == ReadAloud.KEY || key == SttModels.KEY || key == LiveCaptions.KEY ||
            key.startsWith("dev_stt_"))
            runCatching { Stt.refresh(hookNow = byUser) }
        // Read-aloud picks a voice for the stream language.
        if (key == SttModels.KEY) runCatching { ReadAloud.refresh() }
    }

    /** After sync loaded other devices' values: any of them may have changed. */
    fun changedAll() {
        changed(PbypPreview.KEY)
        changed(ReadAloud.KEY)
    }
}
