package tv.purple.xp

/**
 * Every video filter, its settings, and the presets used by the stylise filters.
 *
 * Settings live in the module's own store under "vf_<key>_<field>": amount ("a", -100..100 or
 * 0..100), tone range ("lo"/"hi", 0..100), plus filter-specific extras. The six original keys
 * (bright, contrast, clarity, texture, sat, vib) are unchanged, so earlier settings carry over.
 */
object FilterDefs {

    enum class Group(val title: String) {
        LIGHT("Light"), DYNAMIC("Dynamic light"), DETAIL("Detail"), COLOR("Colour"), GRADE("Colour grading"),
        STYLE("Style"), EFFECTS("Effects"),
        GLITCH("Effects: glitch")
    }

    /**
     * @param bipolar slider runs -100..100 around a centre of 0; otherwise 0..100.
     * @param ranged offers a tone range (shadows to highlights).
     * @param colorIcon draws its icon in colour, because it changes colour.
     * @param def the amount until someone moves the slider (only snow starts on).
     */
    class Filter(
        val key: String, val name: String, val group: Group, val help: String,
        val bipolar: Boolean = true, val ranged: Boolean = true, val colorIcon: Boolean = false,
        val def: Int = 0
    )

    val FILTERS = listOf(
        // ---- Light ----
        Filter("exposure", "Exposure", Group.LIGHT,
            "Like opening or closing a camera's aperture: everything gets lighter or darker together, highlights included."),
        Filter("bright", "Brightness", Group.LIGHT,
            "Makes the picture lighter or darker while protecting the brightest parts a little. Handy for dark horror streams."),
        Filter("contrast", "Contrast", Group.LIGHT,
            "Pushes darks darker and lights lighter for more punch. Lower it to soften a harsh picture."),
        Filter("highlights", "Highlights", Group.LIGHT,
            "Brightens or tames only the bright parts, like sky, lamps and white text. Lower it to rescue blown-out areas."),
        Filter("shadows", "Shadows", Group.LIGHT,
            "Lifts or deepens only the dark parts. Raise it to see into dark corners without touching the rest."),
        Filter("gamma", "Gamma", Group.LIGHT,
            "Bends the middle tones lighter or darker while keeping pure black and pure white where they are."),
        Filter("fade", "Fade", Group.LIGHT,
            "Lifts the blacks into a soft, matte, film-like look.", bipolar = false),
        Filter("whites", "Whites", Group.LIGHT,
            "Moves the white point: raise it so the brightest parts reach full white, lower it to pull back whites that are blown out.",
            ranged = false),
        Filter("blacks", "Blacks", Group.LIGHT,
            "Moves the black point: lower it for deep, rich blacks, raise it to lift crushed blacks so you can see into them.",
            ranged = false),
        Filter("dehaze", "Dehaze", Group.LIGHT,
            "Cuts through haze, fog and washed-out glare, bringing back contrast and colour in the hazy parts. Lower it to add a soft haze.",
            ranged = false),
        // ---- Dynamic light: measured from the stream as it plays (see DynLight) ----
        Filter("d_exp", "Dynamic exposure", Group.DYNAMIC,
            "Keeps an eye on how bright the stream is and opens up dark scenes or pulls back washed-out ones, easing in over a moment so it never flickers. The slider is how strongly it corrects.",
            bipolar = false, ranged = false),
        Filter("d_gamma", "Dynamic gamma", Group.DYNAMIC,
            "Bends the middle tones towards a comfortable level as the scene changes: lifts murky dark scenes and deepens washed-out bright ones, while pure black and white stay put.",
            bipolar = false, ranged = false),
        Filter("d_con", "Dynamic contrast", Group.DYNAMIC,
            "Stretches flat, foggy or washed-out scenes to use the full range from dark to light, and backs off when a scene already has plenty of punch.",
            bipolar = false, ranged = false),
        Filter("d_black", "Dynamic black point", Group.DYNAMIC,
            "Finds where the darkest parts of the scene sit and pulls grey, lifted blacks back down to real black, so washed-out streams get their depth back. Crushed blacks get lifted a touch.",
            bipolar = false, ranged = false),
        // ---- Detail ----
        Filter("clarity", "Clarity", Group.DETAIL,
            "Adds contrast between neighbouring areas so shapes and faces stand out, without changing the overall brightness. A lot of it can look crunchy."),
        Filter("mtex", "Texture", Group.DETAIL,
            "Brings out medium-sized detail like skin, fabric, hair and leaves, finer than Clarity and broader than Sharpen. Lower it to smooth skin and soft surfaces."),
        Filter("texture", "Sharpen", Group.DETAIL,
            "Sharpens fine detail like hair, fur and small text. Lower it to smooth out blocky compression noise."),
        Filter("soft", "Soft focus", Group.DETAIL,
            "A dreamy blur that softens the picture. Great with a tone range on the highlights for a glow.",
            bipolar = false),
        // ---- Colour ----
        Filter("temp", "Temperature", Group.COLOR,
            "Warmer (more orange) or cooler (more blue), like a camera's white balance.", colorIcon = true),
        Filter("tint", "Tint", Group.COLOR,
            "Shifts colours towards magenta or green, to fix a green or pink cast.", colorIcon = true),
        Filter("hue", "Hue", Group.COLOR,
            "Spins every colour around the colour wheel: reds become oranges, blues become purples and so on.",
            colorIcon = true),
        Filter("sat", "Saturation", Group.COLOR,
            "Makes every colour stronger or weaker. All the way down is black and white.", colorIcon = true),
        Filter("vib", "Vibrance", Group.COLOR,
            "A gentler saturation: boosts dull colours more than ones that are already strong, so skin tones stay natural.",
            colorIcon = true),
        // ---- Colour grading: the slider is how much of the whole adjustment is used ----
        Filter("hsl", "Colour mixer (HSL)", Group.GRADE,
            "Changes one colour at a time: pick red, orange, yellow, green, aqua, blue, purple or magenta and shift its hue, saturation and brightness. The slider is how much of it is used.",
            bipolar = false, ranged = false, colorIcon = true),
        Filter("curves", "Curves", Group.GRADE,
            "Tone curves like a photo editor: drag points on the curve to brighten or darken any range of tones, for all colours or for red, green and blue alone. The slider is how much of it is used.",
            bipolar = false, ranged = false, colorIcon = true),
        Filter("calib", "Calibration", Group.GRADE,
            "Shifts the hue and saturation of the red, green and blue primaries, which changes every colour made from them, like a camera's colour calibration. Balance warms or cools the shadows.",
            bipolar = false, ranged = false, colorIcon = true),
        Filter("split", "Split toning", Group.GRADE,
            "Tints the shadows with one colour and the highlights with another, like a film grade (teal shadows and orange highlights, for example). Balance moves the split towards shadows or highlights.",
            bipolar = false, ranged = false, colorIcon = true),
        Filter("lut", "LUT", Group.GRADE,
            "Applies a colour look from a .cube LUT file, the kind photo and video editors and LUT packs use. Pick a file once and it stays on this phone. The slider is how much of it is used.",
            bipolar = false, ranged = false, colorIcon = true),
        // ---- Style ----
        Filter("mono", "Monotone", Group.STYLE,
            "Turns the picture into shades of one colour you pick, from black through your colour to white.",
            bipolar = false, colorIcon = true),
        Filter("gmap", "Gradient map", Group.STYLE,
            "Replaces each brightness level with a colour from a gradient, like Photoshop's gradient map. Dark parts take the left colour, bright parts the right.",
            bipolar = false, colorIcon = true),
        Filter("poster", "Posterize", Group.STYLE,
            "Reduces the number of colour steps for a flat, poster or cel-shaded look.", bipolar = false),
        Filter("invert", "Invert", Group.STYLE,
            "Flips colours to their opposites, like a photo negative.", bipolar = false, colorIcon = true),
        // ---- Effects ----
        Filter("ovl", "Overlay", Group.EFFECTS,
            "Lays a texture, your own picture, or a solid colour over the video, mixed in with a blend mode, like a Photoshop layer. The slider is its opacity.",
            bipolar = false),
        Filter("grain", "Noise", Group.EFFECTS,
            "Adds film grain or digital noise. A little can hide compression blockiness.", bipolar = false),
        Filter("bokeh", "Moving bokeh", Group.EFFECTS,
            "Soft, glowing out-of-focus lights that drift slowly across the picture, like fairy lights behind a camera. The slider is how strong they are.",
            bipolar = false, ranged = false, colorIcon = true),
        Filter("snow", "Snow", Group.EFFECTS,
            "Soft snowflakes drift down over the picture, with a thin, glittering layer of snow along the bottom. The slider is how strong it is.",
            bipolar = false, ranged = false, def = SNOW_DEF),
        Filter("glow", "Glow", Group.EFFECTS,
            "Bright parts of the picture bleed a soft light into their surroundings, like a dreamy lens bloom.",
            bipolar = false, ranged = false),
        Filter("vignette", "Vignette", Group.EFFECTS,
            "Darkens the edges to draw your eye to the middle, or lightens them for a faded look.",
            ranged = false),
        Filter("chroma", "Colour fringe", Group.EFFECTS,
            "Splits red and blue slightly apart, like a cheap lens or a glitchy VHS tape.",
            bipolar = false, ranged = false, colorIcon = true),
        Filter("pixel", "Pixelate", Group.EFFECTS,
            "Turns the picture into big square pixels for a retro game look.", bipolar = false, ranged = false),
        // ---- Glitch (all animated; each has its own speed) ----
        Filter("g_shift", "Slice shift", Group.GLITCH,
            "Random horizontal strips of the picture jump sideways, like a broken digital signal.", bipolar = false, ranged = false),
        Filter("g_rgb", "RGB split", Group.GLITCH,
            "Red and blue jump apart and snap back, a jittery colour split.", bipolar = false, ranged = false, colorIcon = true),
        Filter("g_vhs", "VHS tracking", Group.GLITCH,
            "A wobbly old tape: the picture waves gently and a noisy band rolls down the screen.", bipolar = false, ranged = false),
        Filter("g_blocks", "Block corruption", Group.GLITCH,
            "Square chunks of the picture tear out of place and change colour, like a corrupted video file.",
            bipolar = false, ranged = false, colorIcon = true),
        Filter("g_wave", "Wave", Group.GLITCH,
            "The picture ripples side to side like a heat haze or underwater.", bipolar = false, ranged = false),
        Filter("g_shake", "Shake", Group.GLITCH,
            "The whole picture jitters, like a camera being bumped.", bipolar = false, ranged = false),
        Filter("g_flicker", "Flicker", Group.GLITCH,
            "The brightness stutters like a failing light or an old film projector.", bipolar = false, ranged = false),
        Filter("g_static", "Static", Group.GLITCH,
            "Bursts of TV snow flash over the picture.", bipolar = false, ranged = false),
        Filter("g_scan", "Rolling scanlines", Group.GLITCH,
            "Dark lines that roll down the screen like an old monitor being filmed.", bipolar = false, ranged = false),
        Filter("g_swap", "Channel swap", Group.GLITCH,
            "Every so often the colours jump to the wrong channels for a moment.", bipolar = false, ranged = false, colorIcon = true),
        Filter("g_bleed", "Colour bleed", Group.GLITCH,
            "Colours smear sideways like a worn-out cable.", bipolar = false, ranged = false, colorIcon = true)
    )

    /** Snow starts on, for the holidays, until someone moves its slider. */
    const val SNOW_DEF = 60

    val BOKEH_COLORS = listOf("Rainbow", "Warm", "Cool", "Pink", "Your colour")

    fun index(key: String) = FILTERS.indexOfFirst { it.key == key }

    const val RANGE_HELP =
        "Choose which tones this filter touches, from shadows on the left to highlights on the right. " +
        "For example, brighten only the shadows to see into dark scenes without washing out the rest."

    // ---- stored values ----

    private fun k(i: Int, f: String) = "vf_${FILTERS[i].key}_$f"
    /** The slider's value, whether or not the filter or its section is switched off. */
    fun rawAmount(i: Int): Int {
        val v = Settings.getInt(k(i, "a"), FILTERS[i].def)
        return if (FILTERS[i].bipolar) v.coerceIn(-100, 100) else v.coerceIn(0, 100)
    }

    /** What the filter does right now: its value, or 0 while it or its section is switched off. */
    fun amount(i: Int): Int = if (on(i)) rawAmount(i) else 0

    // ---- on/off switches that keep the value ----

    fun ownOn(i: Int) = !Settings.get(k(i, "off"), false)
    fun setOwnOn(i: Int, on: Boolean) = Settings.set(k(i, "off"), !on)
    fun groupOn(g: Group) = !Settings.get("vf_grp_${g.name}_off", false)
    fun setGroupOn(g: Group, on: Boolean) = Settings.set("vf_grp_${g.name}_off", !on)
    fun on(i: Int) = ownOn(i) && groupOn(FILTERS[i].group)
    fun lo(i: Int) = Settings.getInt(k(i, "lo"), 0).coerceIn(0, 100)
    fun hi(i: Int) = Settings.getInt(k(i, "hi"), 100).coerceIn(0, 100)
    fun setAmount(i: Int, v: Int) = Settings.setInt(k(i, "a"), v)
    fun setRange(i: Int, l: Int, h: Int) { Settings.setInt(k(i, "lo"), l); Settings.setInt(k(i, "hi"), h) }

    fun extraInt(key: String, f: String, def: Int) = Settings.getInt("vf_${key}_$f", def)
    fun setExtraInt(key: String, f: String, v: Int) = Settings.setInt("vf_${key}_$f", v)
    fun extraStr(key: String, f: String, def: String) = Settings.getString("vf_${key}_$f", def)
    fun setExtraStr(key: String, f: String, v: String) = Settings.setString("vf_${key}_$f", v)
    fun extraBool(key: String, f: String, def: Boolean) = Settings.get("vf_${key}_$f", def)
    fun setExtraBool(key: String, f: String, v: Boolean) = Settings.set("vf_${key}_$f", v)

    /**
     * One filter back to how it starts: off, all tones, and its size, speed and target sliders at
     * their defaults. Picked colours, gradients and overlay pictures are choices, so they are kept.
     */
    fun resetFilter(i: Int) {
        val f = FILTERS[i]
        setAmount(i, 0); setRange(i, 0, 100)
        if (!ownOn(i)) setOwnOn(i, true)
        when {
            f.group == Group.DYNAMIC -> {
                setExtraInt(f.key, "target", DynLight.DEF_TARGET[f.key] ?: 50)
                setExtraInt(f.key, "speed", DynLight.DEF_SPEED)
            }
            f.group == Group.GLITCH -> setExtraInt(f.key, "speed", 50)
            f.key == "grain" -> setExtraInt("grain", "size", 2)
            f.key == "vignette" -> setExtraInt("vignette", "size", 50)
            f.key == "bokeh" -> { setExtraInt("bokeh", "size", 45); setExtraInt("bokeh", "density", 45); setExtraInt("bokeh", "speed", 40) }
        }
        for ((field, v) in extraStarts(f.key)) when (v) {
            is Int -> setExtraInt(f.key, field, v)
            is String -> setExtraStr(f.key, field, v)
        }
    }

    // ---- colour grading ----

    /** The colour mixer's colours, at these hues (degrees) around the wheel. */
    val HSL_COLORS = listOf("Red", "Orange", "Yellow", "Green", "Aqua", "Blue", "Purple", "Magenta")
    val HSL_SWATCHES = intArrayOf(0xFFE53935.toInt(), 0xFFFB8C00.toInt(), 0xFFFDD835.toInt(), 0xFF43A047.toInt(),
        0xFF26C6DA.toInt(), 0xFF1E88E5.toInt(), 0xFF8E24AA.toInt(), 0xFFD81B60.toInt())

    /** Calibration's sliders: field, label, and the colours its track runs between. */
    val CALIB_FIELDS = listOf("bal", "rh", "rs", "gh", "gs", "bh", "bs")

    /**
     * The extras of the newer filters at their start values, which a reset writes back. Settings
     * that are choices rather than adjustments (the LUT file) are not here, so a reset keeps them.
     */
    fun extraStarts(key: String): Map<String, Any> = when (key) {
        "hsl" -> (0 until 8).flatMap { listOf("h$it" to 0, "s$it" to 0, "l$it" to 0) }.toMap()
        "calib" -> CALIB_FIELDS.associateWith { 0 }
        "split" -> mapOf("sh" to 200, "ss" to 0, "hh" to 35, "hs" to 0, "bal" to 0)
        "curves" -> ToneCurve.CHANNELS.associateWith { ToneCurve.LINEAR }
        "glow" -> mapOf("size" to 50)
        else -> emptyMap()
    }

    /** True when the filter is on or its tone range was narrowed. */
    fun changed(i: Int) = rawAmount(i) != 0 || lo(i) != 0 || hi(i) != 100 || !ownOn(i)

    fun resetAll() {
        for (i in FILTERS.indices) resetFilter(i)
        for (g in Group.values()) if (!groupOn(g)) setGroupOn(g, true)
    }

    // ---- gradient maps ----

    class Gradient(val name: String, val colors: IntArray)

    val GRADIENTS = listOf(
        Gradient("Noir", intArrayOf(0xFF000000.toInt(), 0xFF3A3A3A.toInt(), 0xFFFFFFFF.toInt())),
        Gradient("Sepia", intArrayOf(0xFF1E1208.toInt(), 0xFF7A5230.toInt(), 0xFFF2E3C6.toInt())),
        Gradient("Sunset", intArrayOf(0xFF1B0B3A.toInt(), 0xFF8E2A6E.toInt(), 0xFFF06B3B.toInt(), 0xFFFFD27A.toInt())),
        Gradient("Cyberpunk", intArrayOf(0xFF0B0630.toInt(), 0xFF6A12B8.toInt(), 0xFFFF2E9A.toInt(), 0xFF35F0FF.toInt())),
        Gradient("Vaporwave", intArrayOf(0xFF241047.toInt(), 0xFFB4489E.toInt(), 0xFF5CE1E6.toInt(), 0xFFFFF0FA.toInt())),
        Gradient("Ocean", intArrayOf(0xFF02101F.toInt(), 0xFF0B4F7A.toInt(), 0xFF39B4C8.toInt(), 0xFFE6FFFB.toInt())),
        Gradient("Forest", intArrayOf(0xFF07140B.toInt(), 0xFF2F5A2A.toInt(), 0xFFA8C46B.toInt(), 0xFFF4F7DC.toInt())),
        Gradient("Infrared", intArrayOf(0xFF000000.toInt(), 0xFF7A0010.toInt(), 0xFFFF5A1F.toInt(), 0xFFFFF27A.toInt())),
        Gradient("Thermal", intArrayOf(0xFF000020.toInt(), 0xFF2B1BB8.toInt(), 0xFFC21FB0.toInt(), 0xFFFF4A1A.toInt(), 0xFFFFE15A.toInt(), 0xFFFFFFFF.toInt())),
        Gradient("Night vision", intArrayOf(0xFF000800.toInt(), 0xFF0E5A12.toInt(), 0xFF7DFF6A.toInt(), 0xFFE9FFE0.toInt())),
        Gradient("Duotone purple", intArrayOf(0xFF1A0B2E.toInt(), 0xFFFF8FD8.toInt())),
        Gradient("Golden hour", intArrayOf(0xFF2A1406.toInt(), 0xFFB5652A.toInt(), 0xFFFFC879.toInt(), 0xFFFFF4DC.toInt())),
        Gradient("Mint", intArrayOf(0xFF07211C.toInt(), 0xFF2E8C76.toInt(), 0xFFB8F5DC.toInt())),
        Gradient("Custom", intArrayOf(0xFF140A26.toInt(), 0xFFFFB3DE.toInt()))
    )

    /** The gradient currently chosen for the gradient map, with custom colours applied. */
    fun currentGradient(): IntArray = currentGradientFor(extraInt("gmap", "preset", 3))

    fun currentGradientFor(index: Int): IntArray {
        val g = GRADIENTS[index.coerceIn(0, GRADIENTS.size - 1)]
        if (g.name != "Custom") return g.colors
        return intArrayOf(extraInt("gmap", "c1", g.colors[0]), extraInt("gmap", "c2", g.colors[1]))
    }

    fun monoColor() = extraInt("mono", "color", 0xFFA970FF.toInt())

    // ---- blend modes, in Photoshop's order ----

    val BLEND_MODES = listOf(
        "Normal", "Dissolve",
        "Darken", "Multiply", "Color Burn", "Linear Burn", "Darker Color",
        "Lighten", "Screen", "Color Dodge", "Linear Dodge (Add)", "Lighter Color",
        "Overlay", "Soft Light", "Hard Light", "Vivid Light", "Linear Light", "Pin Light", "Hard Mix",
        "Difference", "Exclusion", "Subtract", "Divide",
        "Hue", "Saturation", "Color", "Luminosity"
    )

    /** Where Photoshop draws a divider line in its blend list, by index of the first of a group. */
    val BLEND_GROUP_STARTS = setOf(2, 7, 12, 19, 23)

    val BLEND_HELP = mapOf(
        "Normal" to "Just lays the layer on top.",
        "Dissolve" to "Scatters random pixels of the layer over the video, more as opacity rises.",
        "Darken" to "Keeps whichever is darker, the video or the layer.",
        "Multiply" to "Darkens like stacking two slides. White in the layer does nothing.",
        "Color Burn" to "Darkens with strong contrast and saturation.",
        "Linear Burn" to "Darkens more evenly than Color Burn.",
        "Darker Color" to "Keeps whichever colour is darker overall.",
        "Lighten" to "Keeps whichever is lighter.",
        "Screen" to "Lightens like two projectors on one screen. Black in the layer does nothing.",
        "Color Dodge" to "Brightens with strong glow and saturation.",
        "Linear Dodge (Add)" to "Adds the layer's light to the video.",
        "Lighter Color" to "Keeps whichever colour is lighter overall.",
        "Overlay" to "Adds contrast: darks get darker, lights get lighter. Mid grey does nothing.",
        "Soft Light" to "A gentler Overlay, like shining a soft light on the video.",
        "Hard Light" to "A harsher Overlay driven by the layer.",
        "Vivid Light" to "Burns or dodges strongly depending on the layer.",
        "Linear Light" to "Like Vivid Light but steadier.",
        "Pin Light" to "Swaps in the layer only where it is much lighter or darker.",
        "Hard Mix" to "Reduces everything to bold primary colours.",
        "Difference" to "Subtracts colours for a trippy, inverted look.",
        "Exclusion" to "A softer, greyer Difference.",
        "Subtract" to "Removes the layer's colour from the video.",
        "Divide" to "Brightens by dividing the video by the layer.",
        "Hue" to "Takes only the layer's hue.",
        "Saturation" to "Takes only the layer's colour strength.",
        "Color" to "Takes the layer's hue and colour strength, keeping the video's brightness. Great for tinting.",
        "Luminosity" to "Takes only the layer's brightness."
    )
}
