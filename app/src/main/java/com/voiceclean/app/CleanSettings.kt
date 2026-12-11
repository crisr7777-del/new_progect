package com.voiceclean.app

import android.content.Context

data class CleanSettings(
    val denoise: Float,   // 0..1
    val dereverb: Float,  // 0..1
    val voice: Float,     // 0..1  "close mic" EQ
    val level: Float,     // 0..1  compression
    val loud: Boolean,    // -14 LUFS instead of -16
) {
    val targetLufs: Float get() = if (loud) -14f else -16f

    fun save(ctx: Context, preset: Preset) {
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putFloat("denoise", denoise).putFloat("dereverb", dereverb)
            .putFloat("voice", voice).putFloat("level", level)
            .putBoolean("loud", loud).putString("preset", preset.name)
            .apply()
    }

    companion object {
        private const val PREFS = "settings"

        fun load(ctx: Context): Pair<Preset, CleanSettings> {
            val p = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            val preset = runCatching { Preset.valueOf(p.getString("preset", Preset.HOME.name)!!) }
                .getOrDefault(Preset.HOME)
            if (preset != Preset.CUSTOM) return preset to preset.settings!!.copy(loud = p.getBoolean("loud", true))
            return preset to CleanSettings(
                p.getFloat("denoise", 0.9f), p.getFloat("dereverb", 0.6f),
                p.getFloat("voice", 0.7f), p.getFloat("level", 0.6f), p.getBoolean("loud", true)
            )
        }
    }
}

enum class Preset(val settings: CleanSettings?) {
    HOME(CleanSettings(denoise = 0.92f, dereverb = 0.7f, voice = 0.7f, level = 0.6f, loud = true)),
    STREET(CleanSettings(denoise = 1.0f, dereverb = 0.35f, voice = 0.6f, level = 0.7f, loud = true)),
    SOFT(CleanSettings(denoise = 0.75f, dereverb = 0.3f, voice = 0.45f, level = 0.4f, loud = true)),
    CUSTOM(null),
}
