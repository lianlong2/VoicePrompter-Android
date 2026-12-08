package com.voiceprompter.app.service

import android.accessibilityservice.AccessibilityService
import android.content.Intent
import android.view.accessibility.AccessibilityEvent
import com.voiceprompter.app.speech.OfflineSpeechEngine

class AudioKeepAliveAccessibilityService : AccessibilityService() {

    private var speechEngine: OfflineSpeechEngine? = null

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        // 不读取任何屏幕内容
    }

    override fun onInterrupt() {}

    fun startSpeechCapture(
        onPartialResult: (String) -> Unit,
        onStatusChanged: (String) -> Unit,
        onReady: (Boolean, String) -> Unit
    ) {
        stopSpeechCapture()
        val engine = OfflineSpeechEngine(
            context = this,
            onPartialResult = onPartialResult,
            onStatusChanged = onStatusChanged
        )
        speechEngine = engine
        engine.initModelAsync { ok, msg ->
            onReady(ok, if (ok) "$msg · 无障碍并发" else msg)
            if (ok) {
                engine.startListening()
            }
        }
    }

    fun pauseSpeechCapture() {
        speechEngine?.pauseListening()
    }

    fun resumeSpeechCapture() {
        speechEngine?.resumeListening()
    }

    fun stopSpeechCapture() {
        speechEngine?.release()
        speechEngine = null
    }

    override fun onUnbind(intent: Intent?): Boolean {
        stopSpeechCapture()
        instance = null
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        stopSpeechCapture()
        instance = null
        super.onDestroy()
    }

    companion object {
        @Volatile
        var instance: AudioKeepAliveAccessibilityService? = null
            private set

        fun isRunning(): Boolean = instance != null
    }
}
