package io.github.ccch1mneyyy.dsh_app.phone

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import java.util.Locale
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/**
 * 微信盲发的最小系统语音通道：系统 TTS 播报 + 系统 SpeechRecognizer 收音 10 秒。
 *
 * S3 的本地 VAD/STT 由 Dart 引擎的 isolate 持有，Kotlin 手机工具线程拿不到，所以这里走
 * 系统通道兜底；TTS/STT 不可用时由 [WechatSend] 失败关闭，不发送。所有初始化都延迟到
 * 第一次使用，App 启动不碰语音引擎。
 */
internal class AndroidWechatVoice(context: Context) : WechatVoice {
    private val app = context.applicationContext
    private val main = Handler(Looper.getMainLooper())
    private val engineLock = Any()
    private val speakLock = Any()

    @Volatile private var tts: TextToSpeech? = null
    @Volatile private var ttsStatus: Int? = null
    private var starting = false

    override fun speak(text: String): Boolean {
        if (text.isBlank()) return true
        val engine = engine() ?: return false
        synchronized(speakLock) {
            val id = "dsh-wechat-" + UUID.randomUUID()
            val done = CountDownLatch(1)
            val ok = AtomicBoolean(false)
            val listener = object : UtteranceProgressListener() {
                override fun onStart(utteranceId: String?) = Unit
                override fun onDone(utteranceId: String?) {
                    ok.set(true)
                    done.countDown()
                }

                @Deprecated("Deprecated in Java")
                override fun onError(utteranceId: String?) = done.countDown()

                override fun onError(utteranceId: String?, errorCode: Int) = done.countDown()
                override fun onStop(utteranceId: String?, interrupted: Boolean) = done.countDown()
            }
            val registered = mainCall {
                engine.setOnUtteranceProgressListener(listener)
                true
            } == true
            if (!registered) return false
            val queued = mainCall {
                engine.speak(text.take(MAX_SPEAK_CHARS), TextToSpeech.QUEUE_FLUSH, Bundle(), id)
            } == TextToSpeech.SUCCESS
            if (!queued) return false
            return done.await(SPEAK_TIMEOUT_MS, TimeUnit.MILLISECONDS) && ok.get()
        }
    }

    override fun listen(timeoutMs: Long): WechatListenResult {
        if (app.checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED)
            return WechatListenResult(null, "没有麦克风权限")
        if (!SpeechRecognizer.isRecognitionAvailable(app))
            return WechatListenResult(null, "系统语音识别不可用")

        val done = CountDownLatch(1)
        val transcript = AtomicReference<String?>(null)
        val failure = AtomicReference<String?>(null)
        val recognizer = AtomicReference<SpeechRecognizer?>(null)
        val released = AtomicBoolean(false)

        fun release() {
            if (!released.compareAndSet(false, true)) return
            main.post {
                recognizer.getAndSet(null)?.let {
                    runCatching { it.cancel() }
                    runCatching { it.destroy() }
                }
            }
        }

        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            putExtra(RecognizerIntent.EXTRA_LANGUAGE, "zh-CN")
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_PREFERENCE, "zh-CN")
            putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 3)
            putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, false)
            putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS, 1_200L)
            putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_POSSIBLY_COMPLETE_SILENCE_LENGTH_MILLIS, 900L)
            putExtra(RecognizerIntent.EXTRA_CALLING_PACKAGE, app.packageName)
        }
        main.post {
            if (released.get()) return@post
            try {
                val speech = SpeechRecognizer.createSpeechRecognizer(app)
                recognizer.set(speech)
                if (released.get()) {
                    runCatching { speech.destroy() }
                    return@post
                }
                speech.setRecognitionListener(object : RecognitionListener {
                    override fun onReadyForSpeech(params: Bundle?) = Unit
                    override fun onBeginningOfSpeech() = Unit
                    override fun onRmsChanged(rmsdB: Float) = Unit
                    override fun onBufferReceived(buffer: ByteArray?) = Unit
                    override fun onEndOfSpeech() = Unit
                    override fun onPartialResults(partialResults: Bundle?) = Unit
                    override fun onEvent(eventType: Int, params: Bundle?) = Unit
                    override fun onResults(results: Bundle?) {
                        val list = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                        transcript.set(list?.firstOrNull { it.isNotBlank() }?.trim())
                        done.countDown()
                    }

                    override fun onError(error: Int) {
                        failure.set(errorText(error))
                        done.countDown()
                    }
                })
                if (!released.get()) speech.startListening(intent)
            } catch (_: Throwable) {
                failure.set("系统语音识别启动失败")
                done.countDown()
            }
        }
        val finished = done.await(timeoutMs.coerceAtLeast(1_000L), TimeUnit.MILLISECONDS)
        release()
        val heard = transcript.get()
        return when {
            !finished -> WechatListenResult(null, "超时")
            heard.isNullOrBlank() -> WechatListenResult(null, failure.get() ?: "没有听清")
            else -> WechatListenResult(heard)
        }
    }

    /** 懒初始化系统 TTS；只在第一次播报时创建。 */
    private fun engine(): TextToSpeech? {
        synchronized(engineLock) {
            tts?.let { if (ttsStatus == TextToSpeech.SUCCESS) return it }
            if (starting) return null
            starting = true
            try {
                val done = CountDownLatch(1)
                var created: TextToSpeech? = null
                main.post {
                    try {
                        created = TextToSpeech(app) { code ->
                            ttsStatus = code
                            done.countDown()
                        }
                    } catch (_: Throwable) {
                        done.countDown()
                    }
                }
                if (!done.await(INIT_TIMEOUT_MS, TimeUnit.MILLISECONDS)) {
                    main.post { runCatching { created?.shutdown() } }
                    return null
                }
                val engine = created ?: return null
                if (ttsStatus != TextToSpeech.SUCCESS) {
                    runCatching { engine.shutdown() }
                    return null
                }
                val chinese = mainCall {
                    engine.isLanguageAvailable(Locale.SIMPLIFIED_CHINESE) >= TextToSpeech.LANG_AVAILABLE &&
                        engine.setLanguage(Locale.SIMPLIFIED_CHINESE) >= TextToSpeech.LANG_AVAILABLE
                } ?: false
                if (!chinese) {
                    runCatching { engine.shutdown() }
                    return null
                }
                tts = engine
                return engine
            } finally {
                starting = false
            }
        }
    }

    private fun <T> mainCall(block: () -> T): T? {
        if (Looper.myLooper() == Looper.getMainLooper()) return runCatching(block).getOrNull()
        val done = CountDownLatch(1)
        var result: T? = null
        main.post {
            try {
                result = block()
            } catch (_: Throwable) {
                // 调用方按 null 处理。
            } finally {
                done.countDown()
            }
        }
        if (!done.await(INIT_TIMEOUT_MS, TimeUnit.MILLISECONDS)) return null
        return result
    }

    private fun errorText(code: Int): String = when (code) {
        SpeechRecognizer.ERROR_AUDIO -> "录音出错"
        SpeechRecognizer.ERROR_CLIENT -> "语音识别客户端出错"
        SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> "没有麦克风权限"
        SpeechRecognizer.ERROR_NETWORK -> "语音识别网络不可用"
        SpeechRecognizer.ERROR_NETWORK_TIMEOUT -> "语音识别网络超时"
        SpeechRecognizer.ERROR_NO_MATCH -> "没有听清"
        SpeechRecognizer.ERROR_RECOGNIZER_BUSY -> "语音识别忙"
        SpeechRecognizer.ERROR_SERVER -> "语音识别服务出错"
        SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> "没有听到说话"
        else -> "语音识别失败（$code）"
    }

    private companion object {
        const val INIT_TIMEOUT_MS = 8_000L
        const val SPEAK_TIMEOUT_MS = 20_000L
        const val MAX_SPEAK_CHARS = 300
    }
}
