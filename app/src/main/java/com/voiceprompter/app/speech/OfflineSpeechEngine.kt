package com.voiceprompter.app.speech

import android.annotation.SuppressLint
import android.content.Context
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.Process
import android.util.Log
import com.k2fsa.sherpa.onnx.FeatureConfig
import com.k2fsa.sherpa.onnx.OnlineModelConfig
import com.k2fsa.sherpa.onnx.OnlineRecognizer
import com.k2fsa.sherpa.onnx.OnlineRecognizerConfig
import com.k2fsa.sherpa.onnx.OnlineStream
import com.k2fsa.sherpa.onnx.OnlineTransducerModelConfig
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.sqrt

/**
 * 超轻量端侧流式语音识别引擎（Sherpa-ONNX Zipformer-14M int8）
 *
 * 防录像卡顿四大优化：
 * 1. 仅使用 2 个推理线程（numThreads = 2），不抢占视频硬编码和相机管线；
 * 2. 推理线程降级为 THREAD_PRIORITY_BACKGROUND，优先保证相机与 UI 流畅；
 * 3. 内置零开销 RMS 能量门限静音跳过：没说话时不喂给 ONNX 模型，静音时 CPU 接近 0%；
 * 4. 每 100ms 喂一帧（1600 samples），且支持随时 pause/resume 彻底释放音频与计算占用。
 */
class OfflineSpeechEngine(
    private val context: Context,
    private val onPartialResult: (String) -> Unit,
    private val onStatusChanged: (String) -> Unit
) {
    private var recognizer: OnlineRecognizer? = null
    private var audioRecord: AudioRecord? = null
    private var workerThread: Thread? = null

    private val isRunning = AtomicBoolean(false)
    private val isPaused = AtomicBoolean(false)
    private val pendingReset = AtomicBoolean(false)

    @Volatile
    private var initialized = false

    fun initModelAsync(onReady: (Boolean, String) -> Unit) {
        if (initialized && recognizer != null) {
            onReady(true, "离线语音模型已就绪")
            return
        }
        Thread {
            Process.setThreadPriority(Process.THREAD_PRIORITY_BACKGROUND)
            try {
                onStatusChanged("正在加载轻量中文语音模型...")
                val modelDir = "model"
                val config = OnlineRecognizerConfig(
                    featConfig = FeatureConfig(
                        sampleRate = SAMPLE_RATE,
                        featureDim = 80
                    ),
                    modelConfig = OnlineModelConfig(
                        transducer = OnlineTransducerModelConfig(
                            encoder = "$modelDir/encoder-epoch-99-avg-1.int8.onnx",
                            decoder = "$modelDir/decoder-epoch-99-avg-1.onnx",
                            joiner = "$modelDir/joiner-epoch-99-avg-1.int8.onnx"
                        ),
                        tokens = "$modelDir/tokens.txt",
                        numThreads = 2,
                        debug = false,
                        modelType = "zipformer"
                    ),
                    enableEndpoint = true,
                    decodingMethod = "greedy_search"
                )
                recognizer = OnlineRecognizer(assetManager = context.assets, config = config)
                initialized = true
                onReady(true, "离线模型已就绪（超轻量模式）")
            } catch (e: Throwable) {
                Log.e(TAG, "Failed to initialize sherpa-onnx model", e)
                initialized = false
                onReady(false, "模型加载失败：请确认已按说明打包 model 文件 (${e.message})")
            }
        }.start()
    }

    @SuppressLint("MissingPermission")
    fun startListening() {
        if (isRunning.get()) {
            isPaused.set(false)
            onStatusChanged("语音跟读中...")
            return
        }
        val rec = recognizer ?: run {
            onStatusChanged("模型尚未就绪")
            return
        }

        val minBufSize = AudioRecord.getMinBufferSize(
            SAMPLE_RATE,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        ).coerceAtLeast(CHUNK_SAMPLES * 4)

        val record = try {
            AudioRecord(
                MediaRecorder.AudioSource.VOICE_RECOGNITION,
                SAMPLE_RATE,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
                minBufSize
            )
        } catch (e: Exception) {
            Log.e(TAG, "AudioRecord creation failed", e)
            onStatusChanged("麦克风被占用或未授权")
            return
        }

        if (record.state != AudioRecord.STATE_INITIALIZED) {
            record.release()
            onStatusChanged("麦克风初始化失败")
            return
        }

        audioRecord = record
        isRunning.set(true)
        isPaused.set(false)

        workerThread = Thread({
            Process.setThreadPriority(Process.THREAD_PRIORITY_BACKGROUND)

            val stream: OnlineStream = rec.createStream()
            val shortBuf = ShortArray(CHUNK_SAMPLES)
            val floatBuf = FloatArray(CHUNK_SAMPLES)
            var lastText = ""
            var silenceFrames = 0

            try {
                record.startRecording()
                onStatusChanged("语音跟读中...")

                while (isRunning.get()) {
                    if (pendingReset.compareAndSet(true, false)) {
                        rec.reset(stream)
                        lastText = ""
                        silenceFrames = 0
                    }

                    if (isPaused.get()) {
                        Thread.sleep(120)
                        continue
                    }

                    val read = record.read(shortBuf, 0, shortBuf.size)
                    if (read <= 0) {
                        Thread.sleep(30)
                        continue
                    }

                    // 1. 轻量 RMS 能量检测，静音直接跳过推理以省电防卡顿
                    var sumSq = 0.0
                    for (i in 0 until read) {
                        val v = shortBuf[i] / 32768.0f
                        floatBuf[i] = v
                        sumSq += (v * v)
                    }
                    val rms = sqrt(sumSq / read)

                    if (rms < SILENCE_RMS_THRESHOLD) {
                        silenceFrames++
                        if (silenceFrames > 8) {
                            continue
                        }
                    } else {
                        silenceFrames = 0
                    }

                    // 2. 喂给轻量流式 Zipformer 模型
                    stream.acceptWaveform(
                        samples = if (read == floatBuf.size) floatBuf else floatBuf.copyOf(read),
                        sampleRate = SAMPLE_RATE
                    )
                    while (rec.isReady(stream)) {
                        rec.decode(stream)
                    }

                    val text = rec.getResult(stream).text.trim()
                    if (text.isNotEmpty() && text != lastText) {
                        lastText = text
                        onPartialResult(text)
                    }

                    if (rec.isEndpoint(stream)) {
                        rec.reset(stream)
                        lastText = ""
                    }
                }
            } catch (e: Throwable) {
                Log.e(TAG, "Speech loop error", e)
            } finally {
                try { stream.release() } catch (_: Throwable) {}
                try { record.stop() } catch (_: Throwable) {}
                try { record.release() } catch (_: Throwable) {}
                audioRecord = null
            }
        }, "VoicePrompter-ASR").apply { start() }
    }

    /**
     * 清空当前流式识别缓冲，避免重新开始时被上一句残留识别结果带偏
     */
    fun resetStream() {
        pendingReset.set(true)
    }

    fun pauseListening() {
        isPaused.set(true)
        onStatusChanged("已暂停（低功耗待机）")
    }

    fun resumeListening() {
        if (!isRunning.get()) {
            startListening()
        } else {
            isPaused.set(false)
            onStatusChanged("语音跟读中...")
        }
    }

    fun isListeningActive(): Boolean = isRunning.get() && !isPaused.get()

    fun stopListening() {
        isRunning.set(false)
        isPaused.set(false)
        try {
            workerThread?.join(400)
        } catch (_: InterruptedException) {}
        workerThread = null
    }

    fun release() {
        stopListening()
        try {
            recognizer?.release()
        } catch (_: Throwable) {}
        recognizer = null
        initialized = false
    }

    companion object {
        private const val TAG = "OfflineSpeechEngine"
        private const val SAMPLE_RATE = 16000
        private const val CHUNK_SAMPLES = 1600 // 100ms per chunk
        private const val SILENCE_RMS_THRESHOLD = 0.008
    }
}
