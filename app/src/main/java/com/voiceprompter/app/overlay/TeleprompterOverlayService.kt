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
import android.widget.SeekBar
import android.widget.TextView
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import com.voiceprompter.app.MainActivity
import com.voiceprompter.app.R
import com.voiceprompter.app.data.PrefsManager
import com.voiceprompter.app.speech.OfflineSpeechEngine
import com.voiceprompter.app.speech.ScriptAligner
import com.voiceprompter.app.text.TextAutoFormatter
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * 悬浮提词器核心前台服务：
 * - 自由拖拽移动悬浮窗位置
 * - 右下角自由缩放手柄：随心调整悬浮窗宽度与高度（长短大小）
 * - 顶部叉叉关闭按钮（×）：一键彻底退出并释放麦克风与模型资源
 * - 顶部最小化按钮（—）：收起成侧边停靠小圆点（悬浮球），自动吸边、可上下拖动、点击即刻恢复
 * - 底部「重新开始」按钮：一键回到开头、清空语音流缓冲并重新进入跟读
 * - 底部眼睛按钮：展开/收起透明度滑动条，实时调节悬浮窗透明度
 * - 实时本地语音跟读高亮 + 平滑自动滚屏
 */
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

    private var speechEngine: OfflineSpeechEngine? = null
    private var aligner: ScriptAligner? = null

    private var isMinimized = false
    private var wasListeningBeforeMinimize = false
    private var scrollAnimator: ObjectAnimator? = null

    override fun onCreate() {
        super.onCreate()
        windowManager = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        prefs = PrefsManager(this)
        startForegroundNotification()
        initSpeechEngine()
        showMainOverlay()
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
        speechEngine = OfflineSpeechEngine(
            context = this,
            onPartialResult = { recognized ->
                val result = aligner?.align(recognized) ?: return@OfflineSpeechEngine
                mainHandler.post {
                    renderHighlightedScript(result)
                }
            },
            onStatusChanged = { status ->
                mainHandler.post {
                    tvStatus?.text = status
                }
            }
        )
        speechEngine?.initModelAsync { ok, msg ->
            mainHandler.post {
                tvStatus?.text = msg
                if (ok && !isMinimized) {
                    speechEngine?.startListening()
                    updatePlayPauseIcon(true)
                }
            }
        }
    }

    private fun showMainOverlay() {
        if (overlayView != null) return

        val dm = resources.displayMetrics
        val defaultW = (dm.widthPixels * 0.86f).toInt()
        val defaultH = (dm.heightPixels * 0.30f).toInt()

        val savedW = prefs.overlayWidthPx.takeIf { it >= dp(245) } ?: defaultW
        val savedH = prefs.overlayHeightPx.takeIf { it >= dp(145) } ?: defaultH

        val layoutType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        } else {
            @Suppress("DEPRECATION")
            WindowManager.LayoutParams.TYPE_PHONE
        }

        val params = WindowManager.LayoutParams(
            savedW.coerceAtMost(dm.widthPixels - dp(16)),
            savedH.coerceAtMost((dm.heightPixels * 0.82f).toInt()),
            layoutType,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = prefs.overlayX.coerceIn(0, (dm.widthPixels - savedW).coerceAtLeast(0))
            y = prefs.overlayY.coerceIn(dp(24), (dm.heightPixels - savedH).coerceAtLeast(dp(24)))
        }

        val view = LayoutInflater.from(this).inflate(R.layout.layout_overlay_prompter, null)
        overlayView = view
        overlayParams = params

        val container = view.findViewById<View>(R.id.overlayRoot)
        val dragBar = view.findViewById<View>(R.id.topDragBar)
        val resizeHandle = view.findViewById<View>(R.id.resizeHandle)
        val btnClose = view.findViewById<ImageButton>(R.id.btnClose)
        val btnMinimize = view.findViewById<ImageButton>(R.id.btnMinimize)
        val btnReset = view.findViewById<View>(R.id.btnReset)
        val btnFontMinus = view.findViewById<ImageButton>(R.id.btnFontMinus)
        val btnFontPlus = view.findViewById<ImageButton>(R.id.btnFontPlus)
        val btnAlpha = view.findViewById<ImageButton>(R.id.btnAlpha)
        val layoutAlphaBar = view.findViewById<View>(R.id.layoutAlphaBar)
        val tvAlphaPercent = view.findViewById<TextView>(R.id.tvAlphaPercent)
        val seekOverlayAlpha = view.findViewById<SeekBar>(R.id.seekOverlayAlpha)

        btnPlayPause = view.findViewById(R.id.btnPlayPause)
        tvScript = view.findViewById(R.id.tvOverlayScript)
        tvStatus = view.findViewById(R.id.tvOverlayStatus)
        scrollView = view.findViewById(R.id.overlayScrollView)

        val initialAlpha = prefs.overlayAlpha.coerceIn(0.25f, 1.0f)
        val initialPercent = (initialAlpha * 100f).roundToInt().coerceIn(25, 100)
        container.alpha = initialAlpha
        tvAlphaPercent.text = "透明度 ${initialPercent}%"
        seekOverlayAlpha.max = 75
        seekOverlayAlpha.progress = initialPercent - 25
        tvScript?.textSize = prefs.fontSizeSp

        reloadScript()

        // 1. 顶部拖动条：自由移动悬浮窗
        setupDragToMove(dragBar)

        // 2. 右下角缩放手柄：自由调整宽与高（大小、长短）
        setupResizeHandle(resizeHandle)

        // 3. 叉叉关闭按钮：彻底停止服务并释放资源
        btnClose.setOnClickListener {
            stopSelf()
        }

        // 4. 最小化按钮：收起为侧边停靠小圆点
        btnMinimize.setOnClickListener {
            minimizeToBubble()
        }

        // 5. 语音跟读暂停/继续
        btnPlayPause?.setOnClickListener {
            val engine = speechEngine ?: return@setOnClickListener
            if (engine.isListeningActive()) {
                engine.pauseListening()
                updatePlayPauseIcon(false)
            } else {
                engine.resumeListening()
                updatePlayPauseIcon(true)
            }
        }

        // 6. 重新开始：回到开头、清空语音识别缓冲并立即重新开始跟读
        btnReset.setOnClickListener {
            scrollAnimator?.cancel()
            speechEngine?.resetStream()
            aligner?.reset()
            aligner?.getCurrentResult()?.let { renderHighlightedScript(it, smoothScroll = false) }
            scrollView?.scrollTo(0, 0)
            speechEngine?.resumeListening()
            updatePlayPauseIcon(true)
            tvStatus?.text = "已重新开始，语音跟读中..."
        }

        // 7. 字号调节
        btnFontMinus.setOnClickListener {
            prefs.fontSizeSp = (prefs.fontSizeSp - 2f).coerceAtLeast(14f)
            tvScript?.textSize = prefs.fontSizeSp
        }
        btnFontPlus.setOnClickListener {
            prefs.fontSizeSp = (prefs.fontSizeSp + 2f).coerceAtMost(36f)
            tvScript?.textSize = prefs.fontSizeSp
        }

        // 8. 眼睛按钮：展开/收起透明度调节滑块，滑动实时调节悬浮窗透明度
        btnAlpha.setOnClickListener {
            val showBar = layoutAlphaBar.visibility != View.VISIBLE
            layoutAlphaBar.visibility = if (showBar) View.VISIBLE else View.GONE
            btnAlpha.setColorFilter(
                if (showBar) Color.parseColor("#00E5FF") else Color.WHITE
            )
        }

        seekOverlayAlpha.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                val percent = (25 + progress).coerceIn(25, 100)
                val alphaVal = percent / 100f
                container.alpha = alphaVal
                tvAlphaPercent.text = "透明度 ${percent}%"
                prefs.overlayAlpha = alphaVal
            }

            override fun onStartTrackingTouch(seekBar: SeekBar?) {}
            override fun onStopTrackingTouch(seekBar: SeekBar?) {}
        })

        windowManager.addView(view, params)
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

    /**
     * 渲染口播文本高亮：
     * - 已读部分：柔和暗灰，不干扰视线
     * - 当前朗读行：醒目青绿色高亮底 + 纯白加粗
     * - 停顿符号（▍停顿 / // / ⏸）：琥珀橙色醒目提醒
     */
    private fun renderHighlightedScript(
        result: ScriptAligner.AlignResult,
        smoothScroll: Boolean = true
    ) {
        val textView = tvScript ?: return
        val fullText = aligner?.rawScript ?: return
        val ssb = SpannableStringBuilder(fullText)

        // 1. 先给所有停顿符号上醒目橙黄色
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

        // 2. 当前句背景高亮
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

        // 3. 已读文字变暗，且把已读边界处的最新字用荧光青标出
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

        // 4. 自动平滑滚动，让当前正在念的行稳稳停在悬浮窗上方 1/3 处（靠近前置摄像头）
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
                    val maxY = (dm.heightPixels - params.height).coerceAtLeast(0)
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
            val minW = dp(245)
            val minH = dp(145)
            val maxW = (dm.widthPixels - dp(12)).coerceAtLeast(minW)
            val maxH = (dm.heightPixels * 0.82f).toInt().coerceAtLeast(minH)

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

    /**
     * 最小化为侧边停靠小圆点，并暂停本地识别以彻底释放 CPU 资源
     */
    private fun minimizeToBubble() {
        if (isMinimized) return
        isMinimized = true

        wasListeningBeforeMinimize = speechEngine?.isListeningActive() == true
        if (wasListeningBeforeMinimize) {
            speechEngine?.pauseListening()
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
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = startX
            y = prefs.dockY.coerceIn(dp(60), dm.heightPixels - bubbleSize - dp(60))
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
                    lp.y = (initY + dy).coerceIn(dp(40), dm.heightPixels - bubbleSize - dp(40))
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
        if (wasListeningBeforeMinimize) {
            speechEngine?.resumeListening()
            updatePlayPauseIcon(true)
        }
    }

    private fun updatePlayPauseIcon(playing: Boolean) {
        btnPlayPause?.setImageResource(
            if (playing) android.R.drawable.ic_media_pause else android.R.drawable.ic_media_play
        )
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

    override fun onDestroy() {
        scrollAnimator?.cancel()
        speechEngine?.release()
        speechEngine = null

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
