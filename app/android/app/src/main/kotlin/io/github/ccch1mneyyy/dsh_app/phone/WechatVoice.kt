package io.github.ccch1mneyyy.dsh_app.phone

import android.content.Context
import android.media.AudioManager
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import io.github.ccch1mneyyy.dsh_app.phone.a11y.YoyoVoiceChannel
import java.util.Locale
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 微信盲发的语音通道：系统 TTS 播报，收音交给 Dart 的 S3 链路
 * （`WavRecorder` + Silero VAD + 本地 SenseVoice），不在 Kotlin 侧另开一套
 * SpeechRecognizer。TTS/STT 不可用时由 [WechatSend] 失败关闭，不发送。
 * 所有初始化都延迟到第一次使用，App 启动不碰语音引擎。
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
        // 播报前把媒体音量顶上去（播报完恢复）：静音/小音量时也能听见提醒。
        val audio = runCatching { app.getSystemService(Context.AUDIO_SERVICE) as AudioManager }.getOrNull()
        val previousVolume = audio?.let { runCatching { it.getStreamVolume(AudioManager.STREAM_MUSIC) }.getOrNull() }
        runCatching {
            audio ?: return@runCatching
            val max = audio.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
            val target = (max * 0.85f).toInt().coerceAtLeast(1)
            if (audio.getStreamVolume(AudioManager.STREAM_MUSIC) < target) {
                audio.setStreamVolume(AudioManager.STREAM_MUSIC, target, 0)
            }
        }
        try {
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
        } finally {
            // 恢复播报前的音量，不永久改老板的手机设置。
            if (previousVolume != null) runCatching {
                audio?.setStreamVolume(AudioManager.STREAM_MUSIC, previousVolume, 0)
            }
        }
    }

    override fun listen(timeoutMs: Long): WechatListenResult {
        var answer: Map<*, *>? = null
        val done = CountDownLatch(1)
        YoyoVoiceChannel.confirmListen(timeoutMs) { result ->
            answer = result
            done.countDown()
        }
        if (!runCatching { done.await(timeoutMs + 15_000, TimeUnit.MILLISECONDS) }.getOrDefault(false)) {
            return WechatListenResult(null, "语音确认超时")
        }
        val text = answer?.get("text") as? String
        if (!text.isNullOrBlank()) return WechatListenResult(text)
        val failure = when (val code = answer?.get("failure") as? String) {
            "microphone_permission" -> "没有麦克风权限"
            "voice_timeout" -> "超时"
            "voice_no_speech" -> "没有听清"
            "voice_stt_unavailable" -> "本机语音识别不可用"
            else -> code ?: "本机语音识别不可用"
        }
        return WechatListenResult(null, failure)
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

    private companion object {
        const val INIT_TIMEOUT_MS = 8_000L
        const val SPEAK_TIMEOUT_MS = 20_000L
        const val MAX_SPEAK_CHARS = 300
    }
}
