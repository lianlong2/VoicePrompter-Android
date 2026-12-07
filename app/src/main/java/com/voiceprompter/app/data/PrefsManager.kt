package com.voiceprompter.app.data

import android.content.Context

class PrefsManager(context: Context) {
    private val prefs = context.getSharedPreferences("voice_prompter_prefs", Context.MODE_PRIVATE)

    var scriptText: String
        get() = prefs.getString(KEY_SCRIPT, DEFAULT_SCRIPT) ?: DEFAULT_SCRIPT
        set(value) = prefs.edit().putString(KEY_SCRIPT, value).apply()

    var maxCharsPerLine: Int
        get() = prefs.getInt(KEY_MAX_CHARS, 14)
        set(value) = prefs.edit().putInt(KEY_MAX_CHARS, value.coerceIn(8, 24)).apply()

    var pauseStyle: Int
        get() = prefs.getInt(KEY_PAUSE_STYLE, 0) // 0: ▍停顿, 1: //, 2: ⏸
        set(value) = prefs.edit().putInt(KEY_PAUSE_STYLE, value).apply()

    var autoFormatEnabled: Boolean
        get() = prefs.getBoolean(KEY_AUTO_FORMAT, true)
        set(value) = prefs.edit().putBoolean(KEY_AUTO_FORMAT, value).apply()

    var fontSizeSp: Float
        get() = prefs.getFloat(KEY_FONT_SIZE, 20f)
        set(value) = prefs.edit().putFloat(KEY_FONT_SIZE, value.coerceIn(14f, 36f)).apply()

    var overlayAlpha: Float
        get() = prefs.getFloat(KEY_ALPHA, 0.84f)
        set(value) = prefs.edit().putFloat(KEY_ALPHA, value.coerceIn(0.35f, 0.98f)).apply()

    var overlayWidthPx: Int
        get() = prefs.getInt(KEY_OVERLAY_W, 0)
        set(value) = prefs.edit().putInt(KEY_OVERLAY_W, value).apply()

    var overlayHeightPx: Int
        get() = prefs.getInt(KEY_OVERLAY_H, 0)
        set(value) = prefs.edit().putInt(KEY_OVERLAY_H, value).apply()

    var overlayX: Int
        get() = prefs.getInt(KEY_OVERLAY_X, 24)
        set(value) = prefs.edit().putInt(KEY_OVERLAY_X, value).apply()

    var overlayY: Int
        get() = prefs.getInt(KEY_OVERLAY_Y, 120)
        set(value) = prefs.edit().putInt(KEY_OVERLAY_Y, value).apply()

    var dockOnRight: Boolean
        get() = prefs.getBoolean(KEY_DOCK_RIGHT, true)
        set(value) = prefs.edit().putBoolean(KEY_DOCK_RIGHT, value).apply()

    var dockY: Int
        get() = prefs.getInt(KEY_DOCK_Y, 320)
        set(value) = prefs.edit().putInt(KEY_DOCK_Y, value).apply()

    companion object {
        private const val KEY_SCRIPT = "script_text"
        private const val KEY_MAX_CHARS = "max_chars_per_line"
        private const val KEY_PAUSE_STYLE = "pause_style"
        private const val KEY_AUTO_FORMAT = "auto_format"
        private const val KEY_FONT_SIZE = "font_size_sp"
        private const val KEY_ALPHA = "overlay_alpha"
        private const val KEY_OVERLAY_W = "overlay_w"
        private const val KEY_OVERLAY_H = "overlay_h"
        private const val KEY_OVERLAY_X = "overlay_x"
        private const val KEY_OVERLAY_Y = "overlay_y"
        private const val KEY_DOCK_RIGHT = "dock_right"
        private const val KEY_DOCK_Y = "dock_y"

        private val DEFAULT_SCRIPT =
            "大家好，今天教你用手机一镜到底录口播，再也不用死记硬背台词了。\n" +
                "其实很多人拍视频卡壳，不是因为表达不好，而是因为提词器滚动速度跟不上自己的说话节奏，导致眼神乱飘、越念越慌。\n" +
                "现在这款离线提词器会自动听你说话，你念到哪一句它就高亮跟到哪一句；长句子还会自动帮你分行，遇到该换气的地方加上明显停顿符号，录起口播来自然又流畅。"
    }
}
