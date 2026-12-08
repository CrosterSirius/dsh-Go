// The one bridge between the floating panel (owned by the accessibility
// service) and the Flutter engine (owned by the app). Both live in the same
// process, but the panel can appear while the app is in the background, so it
// must not assume an Activity is attached.

package io.github.ccch1mneyyy.dsh_app.phone.a11y

import android.os.Handler
import android.os.Looper
import io.flutter.plugin.common.MethodChannel

internal object YoyoVoiceChannel {
    private val main = Handler(Looper.getMainLooper())
    private var channel: MethodChannel? = null
    private var panel: YoyoSessionOverlay? = null

    fun attach(methodChannel: MethodChannel) {
        channel = methodChannel
    }

    fun detach() {
        channel = null
    }

    fun attachPanel(overlay: YoyoSessionOverlay) {
        panel = overlay
    }

    fun detachPanel(overlay: YoyoSessionOverlay) {
        if (panel === overlay) panel = null
    }

    fun enterTaskMode(): Boolean = panel?.enterTaskMode() ?: false

    fun exitTaskMode() { panel?.exitTaskMode() }

    fun listenAgain(): Boolean = panel?.listenAgain() ?: false

    fun update(status: String, detail: String, phase: String) {
        main.post { panel?.setStatus(status, detail, phase) }
    }

    /** 新的唤醒：Dart 侧据此重置“本会话已核验声纹”状态。 */
    fun woken() {
        val methodChannel = channel ?: return
        main.post { methodChannel.invokeMethod("woken", null) }
    }

    fun started(session: Int) {
        val methodChannel = channel ?: return
        main.post { methodChannel.invokeMethod("recordingStarted", mapOf("session" to session)) }
    }

    fun finished(session: Int, reason: String) {
        val methodChannel = channel ?: return
        main.post { methodChannel.invokeMethod("recordingFinished", mapOf("session" to session, "reason" to reason)) }
    }

    fun stopFromDart(session: Int, deliver: Boolean) {
        main.post { panel?.finishFromDart(session, deliver) }
    }

    fun deliverClip(session: Int, wav: ByteArray) {
        val methodChannel = channel
        if (methodChannel == null) {
            main.post { panel?.setStatus("DSH 未就绪", "打开 DSH App 后再唤醒 YOYO。", "error") }
            YoyoLog.write("S3", "clip dropped: no Flutter channel")
            return
        }
        main.post {
            methodChannel.invokeMethod("clip", mapOf("session" to session, "wav" to wav), object : MethodChannel.Result {
                override fun success(result: Any?) {}
                override fun error(code: String, message: String?, details: Any?) {
                    YoyoLog.write("S3", "clip delivery failed: $code $message")
                    panel?.setStatus("发送失败", message ?: "Dart 没有接住录音。", "error")
                }
                override fun notImplemented() {}
            })
        }
    }

    fun cancel(session: Int) {
        val methodChannel = channel ?: return
        main.post { methodChannel.invokeMethod("cancelled", mapOf("session" to session)) }
    }

    /** 用户主动退出这次听：Dart 清掉语音阶段和胶囊，不显示「已停止」。 */
    fun dismiss(session: Int) {
        val methodChannel = channel ?: return
        main.post { methodChannel.invokeMethod("dismissed", mapOf("session" to session)) }
    }

    /** S3 recorder + Silero VAD + local SenseVoice for a WeChat confirmation. */
    fun confirmListen(maxMs: Long, callback: (Map<*, *>?) -> Unit) {
        val methodChannel = channel
        if (methodChannel == null) {
            callback(null)
            return
        }
        main.post {
            methodChannel.invokeMethod("confirmListen", mapOf("maxMs" to maxMs), object : MethodChannel.Result {
                override fun success(result: Any?) {
                    callback(result as? Map<*, *>)
                }

                override fun error(code: String, message: String?, details: Any?) {
                    YoyoLog.write("S6", "wechat confirmation STT failed: $code $message")
                    callback(null)
                }

                override fun notImplemented() {
                    callback(null)
                }
            })
        }
    }
}
