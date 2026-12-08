package com.voiceprompter.app.speech

import android.annotation.SuppressLint
import android.content.Context
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.AudioRecordingConfiguration
import android.media.MediaRecorder
import android.os.Build
import android.os.Handler
import android.os.Looper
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

class OfflineSpeechEngine(
    private val context: Context,
    private val onPartialResult: (String) -> Unit,
    private val onStatusChanged: (String) -> Unit
) {
    private var recognizer: OnlineRecognizer? = null
    private var workerThread: Thread? = null

    private val isRunning = AtomicBoolean(false)
    private val isPaused = AtomicBoolean(false)
    private val needReconnect = AtomicBoolean(false)

    @Volatile
    private var activeSessionId: Int = -1

    @Volatile
    private var initialized = false

    private val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    private var recordingCallback: AudioManager.AudioRecordingCallback? = null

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
                onReady(true, "离线模型已就绪")
            } catch (e: Throwable) {
                Log.e(TAG, "Failed to initialize sherpa-onnx model", e)
                initialized = false
                onReady(false, "模型加载失败 (${e.message})")
            }
        }.start()
    }

    private fun registerSilencedMonitor() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return
        unregisterSilencedMonitor()
        val cb = object : AudioManager.AudioRecordingCallback() {
            override fun onRecordingConfigChanged(configs: MutableList<AudioRecordingConfiguration>?) {
                val sid = activeSessionId
                if (sid == -1 || configs == null || !isRunning.get() || isPaused.get()) return
                val mine = configs.firstOrNull { it.clientAudioSessionId == sid }
                if (mine != null && mine.isClientSilenced) {
                    needReconnect.set(true)
                }
            }
        }
        recordingCallback = cb
        try {
            audioManager.registerAudioRecordingCallback(cb, Handler(Looper.getMainLooper()))
        } catch (_: Throwable) {}
    }

    private fun unregisterSilencedMonitor() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return
        recordingCallback?.let {
            try {
                audioManager.unregisterAudioRecordingCallback(it)
            } catch (_: Throwable) {}
        }
        recordingCallback = null
    }

    @SuppressLint("MissingPermission")
    private fun createAudioRecord(source: Int): AudioRecord? {
        val minBufSize = AudioRecord.getMinBufferSize(
            SAMPLE_RATE,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        ).coerceAtLeast(CHUNK_SAMPLES * 4)

        return try {
            val rec = AudioRecord(
                source,
                SAMPLE_RATE,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
                minBufSize
            )
            if (rec.state == AudioRecord.STATE_INITIALIZED) {
                rec
            } else {
                rec.release()
                null
            }
        } catch (e: Throwable) {
            Log.e(TAG, "createAudioRecord($source) failed", e)
            null
        }
    }

    fun startListening() {
        if (isRunning.get()) {
            isPaused.set(false)
            onStatusChanged("● 语音跟读中")
            return
        }
        val rec = recognizer ?: run {
            onStatusChanged("模型加载中，请稍候...")
            return
        }

        isRunning.set(true)
        isPaused.set(false)
        needReconnect.set(false)
        registerSilencedMonitor()

        workerThread = Thread({
            Process.setThreadPriority(Process.THREAD_PRIORITY_BACKGROUND)

            val stream: OnlineStream = rec.createStream()
            val shortBuf = ShortArray(CHUNK_SAMPLES)
            val floatBuf = FloatArray(CHUNK_SAMPLES)
            var lastText = ""
            var silenceFrames = 0
            var allZeroFrames = 0
            var lastReconnectMs = 0L

            val sources = intArrayOf(
                MediaRecorder.AudioSource.VOICE_RECOGNITION,
                MediaRecorder.AudioSource.MIC
            )
            var sourceIdx = 0
            var record: AudioRecord? = null

            try {
                while (isRunning.get()) {
                    if (isPaused.get()) {
                        Thread.sleep(100)
                        continue
                    }

                    if (record == null || needReconnect.get()) {
                        val now = System.currentTimeMillis()
                        if (record != null && now - lastReconnectMs < 1500L) {
                            needReconnect.set(false)
                        } else {
                            needReconnect.set(false)
                            lastReconnectMs = now
                            if (record != null) {
                                onStatusChanged("检测到录像抢麦，自动重连...")
                                try { record.stop() } catch (_: Throwable) {}
                                try { record.release() } catch (_: Throwable) {}
                                record = null
                                activeSessionId = -1
                                Thread.sleep(350)
                            }

                            val newRec = createAudioRecord(sources[sourceIdx])
                                ?: createAudioRecord(sources[(sourceIdx + 1) % sources.size])
                            if (newRec == null) {
                                onStatusChanged("麦克风被占用，重试中...")
                                Thread.sleep(1200)
                                continue
                            }
                            try {
                                newRec.startRecording()
                                record = newRec
                                activeSessionId = newRec.audioSessionId
                                allZeroFrames = 0
                                if (!isPaused.get()) {
                                    onStatusChanged("● 语音跟读中")
                                }
                            } catch (e: Throwable) {
                                Log.e(TAG, "startRecording failed", e)
                                try { newRec.release() } catch (_: Throwable) {}
                                sourceIdx = (sourceIdx + 1) % sources.size
                                Thread.sleep(1000)
                                continue
                            }
                        }
                    }

                    val activeRec = record ?: continue
                    val read = activeRec.read(shortBuf, 0, shortBuf.size)
                    if (read <= 0) {
                        needReconnect.set(true)
                        Thread.sleep(100)
                        continue
                    }

                    var sumSq = 0.0
                    var nonZero = false
                    for (i in 0 until read) {
                        val s = shortBuf[i]
                        if (s.toInt() != 0) nonZero = true
                        val v = s / 32768.0f
                        floatBuf[i] = v
                        sumSq += (v * v)
                    }

                    if (!nonZero) {
                        allZeroFrames++
                        if (allZeroFrames >= 16) {
                            allZeroFrames = 0
                            sourceIdx = (sourceIdx + 1) % sources.size
                            needReconnect.set(true)
                        }
                        continue
                    } else {
                        allZeroFrames = 0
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

                    if (isPaused.get()) continue

                    stream.acceptWaveform(
                        samples = if (read == floatBuf.size) floatBuf else floatBuf.copyOf(read),
                        sampleRate = SAMPLE_RATE
                    )
                    while (rec.isReady(stream)) {
                        rec.decode(stream)
                    }

                    val text = rec.getResult(stream).text.trim()
                    if (text.isNotEmpty() && text != lastText && !isPaused.get()) {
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
                unregisterSilencedMonitor()
                activeSessionId = -1
                try { stream.release() } catch (_: Throwable) {}
                try { record?.stop() } catch (_: Throwable) {}
                try { record?.release() } catch (_: Throwable) {}
            }
        }, "VoicePrompter-ASR").apply { start() }
    }

    fun pauseListening() {
        isPaused.set(true)
        onStatusChanged("已暂停跟读（点击中间 ▶ 继续）")
    }

    fun resumeListening() {
        if (!isRunning.get()) {
            startListening()
        } else {
            isPaused.set(false)
            needReconnect.set(true)
            onStatusChanged("● 语音跟读中")
        }
    }

    fun isListeningActive(): Boolean = isRunning.get() && !isPaused.get()

    fun stopListening() {
        isRunning.set(false)
        isPaused.set(false)
        unregisterSilencedMonitor()
        try {
            workerThread?.join(500)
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
        private const val CHUNK_SAMPLES = 1600
        private const val SILENCE_RMS_THRESHOLD = 0.008
    }
}
