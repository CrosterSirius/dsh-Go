// S3: the Flutter side of the YOYO panel. Dart asks for the panel status and
// for in-process phone tools; the native panel hands back a recorded WAV.
//
// Registered on the process-wide engine (DshFlutterEngine), so the panel works
// while MainActivity is in the background.

package io.github.ccch1mneyyy.dsh_app.voice

import android.content.Context
import android.os.Handler
import android.os.Looper
import io.flutter.embedding.engine.plugins.FlutterPlugin
import io.flutter.plugin.common.MethodCall
import io.flutter.plugin.common.MethodChannel
import io.github.ccch1mneyyy.dsh_app.phone.PhoneControl
import io.github.ccch1mneyyy.dsh_app.phone.a11y.YoyoLog
import io.github.ccch1mneyyy.dsh_app.phone.a11y.YoyoVoiceChannel
import java.util.concurrent.Executors

class YoyoVoicePlugin : FlutterPlugin, MethodChannel.MethodCallHandler {
    private lateinit var appContext: Context
    private var channel: MethodChannel? = null
    private val main = Handler(Looper.getMainLooper())
    private val worker = Executors.newSingleThreadExecutor { r -> Thread(r, "dsh-yoyo-voice") }

    override fun onAttachedToEngine(binding: FlutterPlugin.FlutterPluginBinding) {
        appContext = binding.applicationContext
        val methods = MethodChannel(binding.binaryMessenger, "dsh/yoyo_voice")
        channel = methods
        methods.setMethodCallHandler(this)
        YoyoVoiceChannel.attach(methods)
    }

    override fun onDetachedFromEngine(binding: FlutterPlugin.FlutterPluginBinding) {
        channel?.setMethodCallHandler(null)
        channel = null
        YoyoVoiceChannel.detach()
        worker.shutdownNow()
    }

    override fun onMethodCall(call: MethodCall, result: MethodChannel.Result) {
        when (call.method) {
            "log" -> {
                YoyoLog.write("S3", call.arguments as? String ?: "")
                result.success(null)
            }
            "setPanel" -> {
                val args = call.arguments as? Map<*, *> ?: emptyMap<Any, Any>()
                YoyoVoiceChannel.update(
                    args["status"] as? String ?: "",
                    args["detail"] as? String ?: "",
                    args["phase"] as? String ?: "",
                )
                result.success(null)
            }
            "stopRecording" -> {
                val args = call.arguments as? Map<*, *>
                val session = args?.get("session") as? Number
                if (session == null) result.success(false) else {
                    YoyoVoiceChannel.stopFromDart(session.toInt(), args["deliver"] as? Boolean ?: true)
                    result.success(true)
                }
            }
            "taskModeEnter" -> result.success(YoyoVoiceChannel.enterTaskMode())
            "taskModeExit" -> {
                YoyoVoiceChannel.exitTaskMode()
                result.success(null)
            }
            "listenAgain" -> result.success(YoyoVoiceChannel.listenAgain())
            "endWork" -> {
                PhoneControl.peek()?.endWorkVisualsNow()
                result.success(null)
            }
            "controlVoiceGlow" -> {
                PhoneControl.controlVoiceGlowChanged(call.arguments as? Boolean ?: false)
                result.success(null)
            }
            "runTool" -> runTool(call, result)
            else -> result.notImplemented()
        }
    }

    private fun runTool(call: MethodCall, result: MethodChannel.Result) {
        val args = call.arguments as? Map<*, *>
        val name = args?.get("name") as? String
        val raw = args?.get("args") as? Map<*, *>
        if (name.isNullOrBlank()) {
            result.success(mapOf("ok" to false, "text" to "缺少工具名。"))
            return
        }
        val normalized = normalize(raw ?: emptyMap<Any, Any>())
        val mapped = buildMap {
            if (normalized is Map<*, *>) {
                for ((key, value) in normalized) {
                    if (key is String) put(key, value)
                }
            }
        }
        try {
            worker.execute {
                val out = try {
                    PhoneControl.get(appContext).voiceTool(name, mapped)
                } catch (e: Throwable) {
                    mapOf<String, Any?>("ok" to false, "text" to "手机工具调用失败：${e.javaClass.simpleName}")
                }
                main.post {
                    if (channel != null) result.success(out) else result.error("detached", "语音通道已关闭", null)
                }
            }
        } catch (_: java.util.concurrent.RejectedExecutionException) {
            result.error("detached", "语音通道已关闭", null)
        }
    }

    private fun normalize(value: Any?): Any? = when (value) {
        is Map<*, *> -> buildMap {
            for ((key, item) in value) {
                if (key is String) put(key, normalize(item))
            }
        }
        is List<*> -> value.map { normalize(it) }
        else -> value
    }
}
