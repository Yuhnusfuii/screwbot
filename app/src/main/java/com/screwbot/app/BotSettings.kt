package com.screwbot.app

import android.content.Context
import com.screwbot.core.bot.BotEngine

/** Persistent user settings (SharedPreferences). */
class BotSettings(context: Context) : BotEngine.Tuning {
    private val prefs = context.applicationContext.getSharedPreferences("bot_settings", Context.MODE_PRIVATE)

    /** Pause between tapping a screw and tapping its new hole. */
    override var tapGapMs: Long
        get() = prefs.getLong(KEY_GAP, BotEngine.DEFAULT_TAP_GAP_MS)
        set(v) = prefs.edit().putLong(KEY_GAP, v).apply()

    /** Phones are slower than the computer this was measured on. The clock of a level only starts with the first move. */
    override val rehearseMs get() = 60_000L

    /** Draws what was detected over the game. Costs time: it has to be hidden for every screenshot. */
    var debugOverlay: Boolean
        get() = prefs.getBoolean(KEY_DEBUG, false)
        set(v) = prefs.edit().putBoolean(KEY_DEBUG, v).apply()

    private companion object {
        const val KEY_GAP = "tap_gap_ms"
        const val KEY_DEBUG = "debug_overlay"
    }
}
