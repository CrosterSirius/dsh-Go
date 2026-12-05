package io.github.ccch1mneyyy.dsh_app.phone

import android.content.Context
import io.flutter.embedding.engine.plugins.FlutterPlugin
import io.flutter.plugin.common.MethodCall
import io.flutter.plugin.common.MethodChannel
import org.json.JSONObject
import java.io.File

/**
 * 把 [DshNotificationLog] 写下的通知记录交给 Dart：MethodChannel `dsh/notification_log`，
 * 方法 `recent`（参数 since 时间戳，返回该时间之后的记录）。Dart 侧做去重、朗读和转发。
 */
class NotificationLogPlugin : FlutterPlugin, MethodChannel.MethodCallHandler {
    private lateinit var context: Context
    private lateinit var channel: MethodChannel

    override fun onAttachedToEngine(binding: FlutterPlugin.FlutterPluginBinding) {
        context = binding.applicationContext
        channel = MethodChannel(binding.binaryMessenger, "dsh/notification_log").also { it.setMethodCallHandler(this) }
    }

    override fun onDetachedFromEngine(binding: FlutterPlugin.FlutterPluginBinding) {
        channel.setMethodCallHandler(null)
    }

    override fun onMethodCall(call: MethodCall, result: MethodChannel.Result) {
        when (call.method) {
            "recent" -> result.success(recent((call.argument<Number>("since") ?: 0L).toLong()))
            else -> result.notImplemented()
        }
    }

    private fun recent(since: Long): List<Map<String, Any?>> {
        val file = File(context.getExternalFilesDir(null) ?: context.filesDir, "dsh-notifications.jsonl")
        if (!file.isFile) return emptyList()
        val out = ArrayList<Map<String, Any?>>()
        runCatching {
            file.forEachLine { line ->
                val trimmed = line.trim()
                if (trimmed.isEmpty()) return@forEachLine
                runCatching {
                    val obj = JSONObject(trimmed)
                    val ts = obj.optLong("ts", 0L)
                    if (ts <= since) return@forEachLine
                    out += mapOf(
                        "ts" to ts,
                        "time" to obj.optString("time"),
                        "pkg" to obj.optString("pkg"),
                        "app" to obj.optString("app"),
                        "title" to obj.optString("title"),
                        "text" to obj.optString("text"),
                    )
                }
            }
        }
        return out.takeLast(200)
    }
}
