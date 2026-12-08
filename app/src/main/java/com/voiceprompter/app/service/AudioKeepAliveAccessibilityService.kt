package com.voiceprompter.app.service

import android.accessibilityservice.AccessibilityService
import android.view.accessibility.AccessibilityEvent

/**
 * 极简无障碍音频并发豁免服务：
 * 仅用于告知 Android 系统在相机/抖音录视频时允许本提词器并发采集语音。
 * 不读取屏幕内容、不监听输入、不联网。
 */
class AudioKeepAliveAccessibilityService : AccessibilityService() {
    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        // 故意留空，不处理任何界面事件，零开销
    }

    override fun onInterrupt() {
        // 无需处理
    }
}
