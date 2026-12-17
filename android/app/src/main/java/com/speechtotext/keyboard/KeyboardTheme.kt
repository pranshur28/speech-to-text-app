package com.speechtotext.keyboard

import android.view.HapticFeedbackConstants

/** Stable preference names. Each surface has its own contrasting ink. */
enum class KeyboardTheme(
    val title: String, val tray: Int, val trayInk: Int,
    val face: Int, val ink: Int, val modifier: Int, val modifierInk: Int,
    val accent: Int, val accentInk: Int,
    val amoled: Boolean = false,
) {
    VINTAGE("Vintage Terminal", 0xff95816f.toInt(), 0xff180e07.toInt(),
        0xfffff0cf.toInt(), 0xff301a10.toInt(), 0xff715a49.toInt(), 0xfffff2d5.toInt(),
        0xffb54207.toInt(), 0xfffff6df.toInt()),
    IBM("IBM Classic", 0xffbdbcb5.toInt(), 0xff282b31.toInt(),
        0xfff5f2e7.toInt(), 0xff22262c.toInt(), 0xff454952.toInt(), 0xfff8f6ee.toInt(),
        0xff375e89.toInt(), 0xffffffff.toInt()),
    MIDNIGHT("Retro Midnight", 0xff19191b.toInt(), 0xffeddfc8.toInt(),
        0xff38383a.toInt(), 0xffffedcd.toInt(), 0xff56504a.toInt(), 0xffffedd2.toInt(),
        0xffffb441.toInt(), 0xff271909.toInt()),
    MATCHA("Matcha Mechanical", 0xffa1b39c.toInt(), 0xff142c1e.toInt(),
        0xfffaf5dc.toInt(), 0xff203a27.toInt(), 0xff657f61.toInt(), 0xffffffff.toInt(),
        0xff1b5039.toInt(), 0xfffffbdc.toInt()),
    ESPRESSO("Espresso", 0xff291912.toInt(), 0xffffe6c7.toInt(),
        0xff52362b.toInt(), 0xffffecd2.toInt(), 0xff805840.toInt(), 0xfffff2da.toInt(),
        0xffe7a562.toInt(), 0xff2b160c.toInt()),
    SYNTH("80s Synthwave", 0xff211631.toInt(), 0xfff6cde4.toInt(),
        0xff46305f.toInt(), 0xffffd6eb.toInt(), 0xffd68ab2.toInt(), 0xff281330.toInt(),
        0xff64e4da.toInt(), 0xff141029.toInt()),
    GRAPHITE("Matte Graphite", 0xff121318.toInt(), 0xff949eb2.toInt(),
        0xff2a2e38.toInt(), 0xfff2f4f8.toInt(), 0xff1d2028.toInt(), 0xffd4dae8.toInt(),
        0xff4f7cff.toInt(), 0xffffffff.toInt()),
    AMOLED_LIME("AMOLED Lime", 0xffa4ff00.toInt()),
    AMOLED_CYAN("AMOLED Cyan", 0xff49e6ff.toInt()),
    AMOLED_VIOLET("AMOLED Violet", 0xffb69aff.toInt()),
    AMOLED_CORAL("AMOLED Coral", 0xffff8075.toInt()),
    AMOLED_AMBER("AMOLED Amber", 0xffffba42.toInt()),
    AMOLED_WHITE("AMOLED White", 0xffffffff.toInt());

    private constructor(title: String, accent: Int) : this(
        title, 0xff000000.toInt(), 0xffd4d4d4.toInt(),
        0xff121212.toInt(), 0xffffffff.toInt(), 0xff292929.toInt(), 0xffffffff.toInt(),
        accent, 0xff000000.toInt(), amoled = true,
    )

    val retro get() = !amoled && this != GRAPHITE
}

enum class TapFeel(val title: String, val effect: Int) {
    LIGHT("Light", HapticFeedbackConstants.CLOCK_TICK),
    STANDARD("Standard", HapticFeedbackConstants.KEYBOARD_TAP),
    FIRM("Firm", HapticFeedbackConstants.VIRTUAL_KEY)
}
