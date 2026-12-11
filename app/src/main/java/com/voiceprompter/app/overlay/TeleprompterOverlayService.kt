package com.voiceprompter.app.overlay

import android.animation.ObjectAnimator
import android.animation.ValueAnimator
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.text.Spannable
import android.text.SpannableStringBuilder
import android.text.style.BackgroundColorSpan
import android.text.style.ForegroundColorSpan
import android.text.style.StyleSpan
import android.view.Gravity
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.view.animation.DecelerateInterpolator
import android.widget.ImageButton
import android.widget.ScrollView
import android.widget.TextView
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import com.voiceprompter.app.MainActivity
import com.voiceprompter.app.R
import com.voiceprompter.app.data.PrefsManager
import com.voiceprompter.app.service.AudioKeepAliveAccessibilityService
import com.voiceprompter.app.speech.OfflineSpeechEngine
import com.voiceprompter.app.speech.ScriptAligner
import com.voiceprompter.app.text.TextAutoFormatter
import kotlin.math.abs

class TeleprompterOverlayService : Service() {

    private lateinit var windowManager: WindowManager
    private lateinit var prefs: PrefsManager
    private val mainHandler = Handler(Looper.getMainLooper())

    private var overlayView: View? = null
    private var overlayParams: WindowManager.LayoutParams? = null

    private var dockBubbleView: View? = null
    private var dockParams: WindowManager.LayoutParams? = null

    private var tvScript: TextView? = null
    private var tvStatus: TextView? = null
    private var scrollView: ScrollView? = null
    private var btnPlayPause: ImageButton? = null

    private var fallbackSpeechEngine: OfflineSpeechEngine? = null
    private var usingAccessibilityCapture = false
    private var aligner: ScriptAligner? = null

    private var isUserPlaying = true
    private var isMinimized = false
    private var wasPlayingBeforeMinimize = true
    private var scrollAnimator: ObjectAnimator? = null

    override fun onCreate() {
        super.onCreate()
        windowManager = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        prefs = PrefsManager(this)
        startForegroundNotification()
        showMainOverlay()
        initSpeechEngine()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                stopSelf()
                return START_NOT_STICKY
            }
            ACTION_UPDATE_SCRIPT -> {
                reloadScript()
                if (isMinimized) restoreFromBubble()
            }
        }
        return START_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun startForegroundNotification() {
        val channelId = "voice_prompter_channel"
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                channelId,
                "口播提词器运行中",
                NotificationManager.IMPORTANCE_LOW
            )
            nm.createNotificationChannel(channel)
        }
        val openIntent = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val notification: Notification = NotificationCompat.Builder(this, channelId)
            .setContentTitle("悬浮提词器运行中")
            .setContentText("本地离线语音跟读就绪，点击返回编辑稿件")
            .setSmallIcon(R.drawable.ic_launcher_prompter)
            .setContentIntent(openIntent)
            .setOngoing(true)
            .build()

        val fgType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
        } else {
            0
        }
        ServiceCompat.startForeground(this, NOTIFICATION_ID, notification, fgType)
    }

    private fun initSpeechEngine() {
        val onPartial: (String) -> Unit = { recognized ->
            if (isUserPlaying) {
                val result = aligner?.align(recognized)
                if (result != null) {
                    mainHandler.post { renderHighlightedScript(result) }
                }
            }
        }
        val onStatus: (String) -> Unit = { status ->
            mainHandler.post { tvStatus?.text = status }
        }

        val accService = AudioKeepAliveAccessibilityService.instance
        if (accService != null) {
            usingAccessibilityCapture = true
            accService.startSpeechCapture(
                onPartialResult = onPartial,
                onStatusChanged = onStatus,
                onReady = { ok, msg ->
                    mainHandler.post {
                        tvStatus?.text = msg
                        if (ok && !isUserPlaying) {
                            accService.pauseSpeechCapture()
                        }
                        updatePlayPauseUi(isUserPlaying && ok)
                    }
                }
            )
        } else {
            usingAccessibilityCapture = false
            fallbackSpeechEngine = OfflineSpeechEngine(
                context = this,
                onPartialResult = onPartial,
                onStatusChanged = onStatus
            )
            fallbackSpeechEngine?.initModelAsync { ok, msg ->
                mainHandler.post {
                    tvStatus?.text = if (ok) "已就绪（建议开无障碍防抢麦）" else msg
                    if (ok && isUserPlaying && !isMinimized) {
                        fallbackSpeechEngine?.startListening()
                    }
                    updatePlayPauseUi(isUserPlaying && ok)
                }
            }
        }
    }

    private fun pauseCapture() {
        if (usingAccessibilityCapture) {
            AudioKeepAliveAccessibilityService.instance?.pauseSpeechCapture()
        } else {
            fallbackSpeechEngine?.pauseListening()
        }
    }

    private fun resumeCapture() {
        if (usingAccessibilityCapture) {
            AudioKeepAliveAccessibilityService.instance?.resumeSpeechCapture()
        } else {
            fallbackSpeechEngine?.resumeListening()
        }
    }

    private fun showMainOverlay() {
        if (overlayView != null) return

        val dm = resources.displayMetrics
        val defaultW = (dm.widthPixels * 0.88f).toInt()
        val defaultH = (dm.heightPixels * 0.30f).toInt()

        val savedW = prefs.overlayWidthPx.takeIf { it >= dp(264) } ?: defaultW
        val savedH = prefs.overlayHeightPx.takeIf { it >= dp(150) } ?: defaultH

        val layoutType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        } else {
            @Suppress("DEPRECATION")
            WindowManager.LayoutParams.TYPE_PHONE
        }

        val params = WindowManager.LayoutParams(
            savedW.coerceAtMost(dm.widthPixels - dp(8)),
            savedH.coerceAtMost((dm.heightPixels * 0.85f).toInt()),
            layoutType,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = prefs.overlayX.coerceIn(0, (dm.widthPixels - savedW).coerceAtLeast(0))
            y = prefs.overlayY.coerceIn(0, (dm.heightPixels - savedH).coerceAtLeast(0))
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                layoutInDisplayCutoutMode =
                    WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            }
        }

        val view = LayoutInflater.from(this).inflate(R.layout.layout_overlay_prompter, null)
        overlayView = view
        overlayParams = params

        val container = view.findViewById<View>(R.id.overlayRoot)
        val topDragBar = view.findViewById<View>(R.id.topDragBar)
        val bottomDragBar = view.findViewById<View>(R.id.bottomDragBar)
        val resizeHandle = view.findViewById<View>(R.id.resizeHandle)
        val btnClose = view.findViewById<ImageButton>(R.id.btnClose)
        val btnMinimize = view.findViewById<ImageButton>(R.id.btnMinimize)
        val btnAlpha = view.findViewById<ImageButton>(R.id.btnAlpha)
        val btnFontMinus = view.findViewById<TextView>(R.id.btnFontMinus)
        val btnFontPlus = view.findViewById<TextView>(R.id.btnFontPlus)

        btnPlayPause = view.findViewById(R.id.btnPlayPause)
        tvScript = view.findViewById(R.id.tvOverlayScript)
        tvStatus = view.findViewById(R.id.tvOverlayStatus)
        scrollView = view.findViewById(R.id.overlayScrollView)

        container.alpha = prefs.overlayAlpha
        tvScript?.textSize = prefs.fontSizeSp
        updatePlayPauseUi(isUserPlaying)

        reloadScript()

        // 顶部状态条 + 底部整栏空白处均可拖动整个悬浮窗
        setupDragToMove(topDragBar)
        setupDragToMove(bottomDragBar)
        setupResizeHandle(resizeHandle)

        // 底部：关闭（×）与 最小化（—）
        btnClose.setOnClickListener { stopSelf() }
        btnMinimize.setOnClickListener { minimizeToBubble() }

        // 底部：眼睛透明度按钮
        btnAlpha.setOnClickListener { v ->
            animateTap(v)
            val next = when {
                prefs.overlayAlpha > 0.85f -> 0.68f
                prefs.overlayAlpha > 0.60f -> 0.45f
                else -> 0.92f
            }
            prefs.overlayAlpha = next
            container.alpha = next
            tvStatus?.text = "透明度：${(next * 100).toInt()}%"
        }

        // 底部中间：大号开始/暂停按钮
        btnPlayPause?.setOnClickListener { v ->
            animateTap(v)
            isUserPlaying = !isUserPlaying
            updatePlayPauseUi(isUserPlaying)
            if (isUserPlaying) {
                resumeCapture()
                tvStatus?.text = "● 语音跟读中"
            } else {
                pauseCapture()
                tvStatus?.text = "已暂停跟读（点击 ▶ 继续）"
            }
        }

        // 底部：字号减小（−）
        btnFontMinus.setOnClickListener { v ->
            animateTap(v)
            val newSize = (prefs.fontSizeSp - 2f).coerceAtLeast(14f)
            prefs.fontSizeSp = newSize
            tvScript?.textSize = newSize
            tvStatus?.text = "字号：${newSize.toInt()}"
        }

        // 底部：字号放大（+）
        btnFontPlus.setOnClickListener { v ->
            animateTap(v)
            val newSize = (prefs.fontSizeSp + 2f).coerceAtMost(40f)
            prefs.fontSizeSp = newSize
            tvScript?.textSize = newSize
            tvStatus?.text = "字号：${newSize.toInt()}"
        }

        windowManager.addView(view, params)
    }

    private fun animateTap(view: View) {
        view.animate().cancel()
        view.scaleX = 0.86f
        view.scaleY = 0.86f
        view.animate().scaleX(1f).scaleY(1f).setDuration(130).start()
    }

    private fun updatePlayPauseUi(playing: Boolean) {
        val btn = btnPlayPause ?: return
        if (playing) {
            btn.setBackgroundResource(R.drawable.bg_play_btn_active)
            btn.setImageResource(R.drawable.ic_pause_bars)
            btn.contentDescription = "暂停语音跟读"
        } else {
            btn.setBackgroundResource(R.drawable.bg_play_btn_paused)
            btn.setImageResource(R.drawable.ic_play_arrow)
            btn.contentDescription = "开始语音跟读"
        }
    }

    private fun reloadScript() {
        val raw = prefs.scriptText
        val finalScript = if (prefs.autoFormatEnabled) {
            TextAutoFormatter.format(
                rawInput = raw,
                maxCharsPerLine = prefs.maxCharsPerLine,
                style = TextAutoFormatter.PauseStyle.fromId(prefs.pauseStyle),
                insertPauseMarkers = true
            )
        } else {
            raw
        }
        aligner = ScriptAligner(finalScript)
        aligner?.getCurrentResult()?.let { renderHighlightedScript(it, smoothScroll = false) }
    }

    private fun renderHighlightedScript(
        result: ScriptAligner.AlignResult,
        smoothScroll: Boolean = true
    ) {
        val textView = tvScript ?: return
        val fullText = aligner?.rawScript ?: return
        val ssb = SpannableStringBuilder(fullText)

        for (token in TextAutoFormatter.ALL_PAUSE_TOKENS) {
            var idx = fullText.indexOf(token)
            while (idx >= 0) {
                ssb.setSpan(
                    ForegroundColorSpan(Color.parseColor("#FFB300")),
                    idx,
                    (idx + token.length).coerceAtMost(fullText.length),
                    Spannable.SPAN_EXCLUSIVE_EXCLUSIVE
                )
                ssb.setSpan(
                    StyleSpan(Typeface.BOLD),
                    idx,
                    (idx + token.length).coerceAtMost(fullText.length),
                    Spannable.SPAN_EXCLUSIVE_EXCLUSIVE
                )
                idx = fullText.indexOf(token, idx + token.length)
            }
        }

        if (result.rawHighlightEnd > result.rawHighlightStart) {
            ssb.setSpan(
                BackgroundColorSpan(Color.parseColor("#5500E5FF")),
                result.rawHighlightStart,
                result.rawHighlightEnd,
                Spannable.SPAN_EXCLUSIVE_EXCLUSIVE
            )
            ssb.setSpan(
                StyleSpan(Typeface.BOLD),
                result.rawHighlightStart,
                result.rawHighlightEnd,
                Spannable.SPAN_EXCLUSIVE_EXCLUSIVE
            )
        }

        if (result.rawReadEndIndex > 0) {
            val dimEnd = result.rawReadEndIndex.coerceAtMost(fullText.length)
            ssb.setSpan(
                ForegroundColorSpan(Color.parseColor("#70FFFFFF")),
                0,
                dimEnd,
                Spannable.SPAN_EXCLUSIVE_EXCLUSIVE
            )
            val cursorStart = (dimEnd - 2).coerceAtLeast(result.rawHighlightStart)
            if (dimEnd > cursorStart) {
                ssb.setSpan(
                    ForegroundColorSpan(Color.parseColor("#00E5FF")),
                    cursorStart,
                    dimEnd,
                    Spannable.SPAN_EXCLUSIVE_EXCLUSIVE
                )
            }
        }

        textView.text = ssb

        val sv = scrollView ?: return
        textView.post {
            val layout = textView.layout ?: return@post
            val offset = result.rawReadEndIndex.coerceIn(0, fullText.length)
            val line = layout.getLineForOffset(offset)
            val lineTop = layout.getLineTop(line)
            val targetY = (lineTop - sv.height / 3).coerceAtLeast(0)

            if (smoothScroll) {
                scrollAnimator?.cancel()
                scrollAnimator = ObjectAnimator.ofInt(sv, "scrollY", sv.scrollY, targetY).apply {
                    duration = 260
                    interpolator = DecelerateInterpolator()
                    start()
                }
            } else {
                sv.scrollTo(0, targetY)
            }
        }
    }

    private fun setupDragToMove(dragHandle: View) {
        var initX = 0
        var initY = 0
        var touchX = 0f
        var touchY = 0f

        dragHandle.setOnTouchListener { _, event ->
            val params = overlayParams ?: return@setOnTouchListener false
            val view = overlayView ?: return@setOnTouchListener false
            val dm = resources.displayMetrics

            when (event.action) {
                MotionEvent.ACTION_DOWN -> {
                    initX = params.x
                    initY = params.y
                    touchX = event.rawX
                    touchY = event.rawY
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val maxX = (dm.widthPixels - params.width).coerceAtLeast(0)
                    val maxY = (dm.heightPixels - dp(54)).coerceAtLeast(0)
                    params.x = (initX + (event.rawX - touchX).toInt()).coerceIn(0, maxX)
                    params.y = (initY + (event.rawY - touchY).toInt()).coerceIn(0, maxY)
                    windowManager.updateViewLayout(view, params)
                    true
                }
                MotionEvent.ACTION_UP -> {
                    prefs.overlayX = params.x
                    prefs.overlayY = params.y
                    true
                }
                else -> false
            }
        }
    }

    private fun setupResizeHandle(handle: View) {
        var initW = 0
        var initH = 0
        var touchX = 0f
        var touchY = 0f

        handle.setOnTouchListener { _, event ->
            val params = overlayParams ?: return@setOnTouchListener false
            val view = overlayView ?: return@setOnTouchListener false
            val dm = resources.displayMetrics
            val minW = dp(264)
            val minH = dp(150)
            val maxW = (dm.widthPixels - dp(8)).coerceAtLeast(minW)
            val maxH = (dm.heightPixels * 0.85f).toInt().coerceAtLeast(minH)

            when (event.action) {
                MotionEvent.ACTION_DOWN -> {
                    initW = params.width
                    initH = params.height
                    touchX = event.rawX
                    touchY = event.rawY
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    params.width = (initW + (event.rawX - touchX).toInt()).coerceIn(minW, maxW)
                    params.height = (initH + (event.rawY - touchY).toInt()).coerceIn(minH, maxH)
                    windowManager.updateViewLayout(view, params)
                    true
                }
                MotionEvent.ACTION_UP -> {
                    prefs.overlayWidthPx = params.width
                    prefs.overlayHeightPx = params.height
                    true
                }
                else -> false
            }
        }
    }

    private fun minimizeToBubble() {
        if (isMinimized) return
        isMinimized = true

        wasPlayingBeforeMinimize = isUserPlaying
        if (wasPlayingBeforeMinimize) {
            pauseCapture()
        }

        overlayView?.visibility = View.GONE
        showDockBubble()
    }

    private fun showDockBubble() {
        if (dockBubbleView != null) {
            dockBubbleView?.visibility = View.VISIBLE
            return
        }

        val dm = resources.displayMetrics
        val bubbleSize = dp(46)
        val layoutType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        } else {
            @Suppress("DEPRECATION")
            WindowManager.LayoutParams.TYPE_PHONE
        }

        val startX = if (prefs.dockOnRight) dm.widthPixels - bubbleSize else 0
        val params = WindowManager.LayoutParams(
            bubbleSize,
            bubbleSize,
            layoutType,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = startX
            y = prefs.dockY.coerceIn(0, dm.heightPixels - bubbleSize)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                layoutInDisplayCutoutMode =
                    WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            }
        }

        val bubble = LayoutInflater.from(this).inflate(R.layout.layout_overlay_bubble, null)
        dockBubbleView = bubble
        dockParams = params

        var initX = 0
        var initY = 0
        var downX = 0f
        var downY = 0f
        var moved = false

        bubble.setOnTouchListener { _, event ->
            val lp = dockParams ?: return@setOnTouchListener false
            when (event.action) {
                MotionEvent.ACTION_DOWN -> {
                    initX = lp.x
                    initY = lp.y
                    downX = event.rawX
                    downY = event.rawY
                    moved = false
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = (event.rawX - downX).toInt()
                    val dy = (event.rawY - downY).toInt()
                    if (abs(dx) > dp(5) || abs(dy) > dp(5)) moved = true
                    lp.x = (initX + dx).coerceIn(0, dm.widthPixels - bubbleSize)
                    lp.y = (initY + dy).coerceIn(0, dm.heightPixels - bubbleSize)
                    windowManager.updateViewLayout(bubble, lp)
                    true
                }
                MotionEvent.ACTION_UP -> {
                    if (!moved) {
                        restoreFromBubble()
                    } else {
                        val snapRight = (lp.x + bubbleSize / 2) >= dm.widthPixels / 2
                        val targetX = if (snapRight) dm.widthPixels - bubbleSize else 0
                        prefs.dockOnRight = snapRight
                        prefs.dockY = lp.y
                        animateBubbleSnap(bubble, lp, lp.x, targetX)
                    }
                    true
                }
                else -> false
            }
        }

        windowManager.addView(bubble, params)
    }

    private fun animateBubbleSnap(
        bubble: View,
        lp: WindowManager.LayoutParams,
        fromX: Int,
        toX: Int
    ) {
        ValueAnimator.ofInt(fromX, toX).apply {
            duration = 200
            interpolator = DecelerateInterpolator()
            addUpdateListener { anim ->
                if (dockBubbleView != null) {
                    lp.x = anim.animatedValue as Int
                    try {
                        windowManager.updateViewLayout(bubble, lp)
                    } catch (_: Throwable) {}
                }
            }
            start()
        }
    }

    private fun restoreFromBubble() {
        isMinimized = false
        dockBubbleView?.visibility = View.GONE
        overlayView?.visibility = View.VISIBLE
        isUserPlaying = wasPlayingBeforeMinimize
        updatePlayPauseUi(isUserPlaying)
        if (isUserPlaying) {
            resumeCapture()
        }
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

    override fun onDestroy() {
        scrollAnimator?.cancel()
        if (usingAccessibilityCapture) {
            AudioKeepAliveAccessibilityService.instance?.stopSpeechCapture()
        }
        fallbackSpeechEngine?.release()
        fallbackSpeechEngine = null

        overlayView?.let {
            try { windowManager.removeView(it) } catch (_: Throwable) {}
        }
        overlayView = null

        dockBubbleView?.let {
            try { windowManager.removeView(it) } catch (_: Throwable) {}
        }
        dockBubbleView = null

        super.onDestroy()
    }

    companion object {
        const val ACTION_UPDATE_SCRIPT = "com.voiceprompter.app.ACTION_UPDATE_SCRIPT"
        const val ACTION_STOP = "com.voiceprompter.app.ACTION_STOP"
        private const val NOTIFICATION_ID = 1001
    }
}
