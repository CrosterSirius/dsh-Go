package io.github.ccch1mneyyy.dsh_app.phone

import android.app.Notification
import android.os.Bundle
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 把系统通知的**完整标题和正文**追加到 App 外部文件 `files/dsh-notifications.jsonl`。
 *
 * 为什么落文件而不是开新工具：读屏通道（dumpsys notification）常拿不到正文，而通知
 * 使用权能拿到 extras；文件放在外部目录，Android Shell（Shizuku）可以直接 `tail` 读，
 * 服务器和手机端都不用为此改工具schema。只记应用名、标题、正文和时间，不存图片。
 */
class DshNotificationLog : NotificationListenerService() {
    override fun onListenerConnected() {
        write("""{"event":"listener-connected","ts":${System.currentTimeMillis()}}""")
    }

    override fun onNotificationPosted(sbn: StatusBarNotification) {
        runCatching {
            if (sbn.packageName == packageName) return
            val n = sbn.notification ?: return
            val extras: Bundle = n.extras ?: return
            val title = firstOf(extras, Notification.EXTRA_TITLE, Notification.EXTRA_TITLE_BIG)
            val text = firstOf(extras, Notification.EXTRA_TEXT, Notification.EXTRA_BIG_TEXT, Notification.EXTRA_SUB_TEXT)
            val lines = longLines(extras)
            if (title.isEmpty() && text.isEmpty() && lines.isEmpty()) return
            val app = runCatching {
                val info = packageManager.getApplicationInfo(sbn.packageName, 0)
                packageManager.getApplicationLabel(info).toString()
            }.getOrDefault(sbn.packageName)
            val stamp = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss", Locale.US).format(Date(sbn.postTime))
            val json = buildString {
                append('{')
                append("\"ts\":").append(sbn.postTime).append(',')
                append("\"time\":\"").append(stamp).append("\",")
                append("\"pkg\":\"").append(escape(sbn.packageName)).append("\",")
                append("\"app\":\"").append(escape(app)).append("\",")
                append("\"title\":\"").append(escape(title)).append("\",")
                append("\"text\":\"").append(escape(text)).append("\"")
                append(",\"cat\":\"").append(escape(n.category ?: "")).append("\"")
                append(",\"chan\":\"").append(escape(n.channelId ?: "")).append("\"")
                if (lines.isNotEmpty()) {
                    append(",\"lines\":[").append(lines.joinToString(",") { "\"" + escape(it) + "\"" }).append(']')
                }
                append('}')
            }
            write(json)
        }
    }

    private fun firstOf(extras: Bundle, vararg keys: String): String {
        for (key in keys) {
            val value = extras.getCharSequence(key)?.toString()?.trim()
            if (!value.isNullOrEmpty()) return value
        }
        return ""
    }

    private fun longLines(extras: Bundle): List<String> {
        val raw = extras.getCharSequenceArray(Notification.EXTRA_TEXT_LINES) ?: return emptyList()
        return raw.mapNotNull { it?.toString()?.trim() }.filter { it.isNotEmpty() }.take(20)
    }

    private fun write(line: String) {
        runCatching {
            val file = File(getExternalFilesDir(null) ?: filesDir, "dsh-notifications.jsonl")
            if (file.length() > 1_000_000) {
                val keep = file.readLines().takeLast(2000)
                file.writeText(keep.joinToString("\n", postfix = "\n"))
            }
            file.appendText(line + "\n")
        }
    }

    private fun escape(value: String): String = buildString {
        for (ch in value) {
            when (ch) {
                '\\' -> append("\\\\")
                '"' -> append("\\\"")
                '\n' -> append("\\n")
                '\r' -> append("\\r")
                '\t' -> append("\\t")
                else -> if (ch.code >= 0x20) append(ch)
            }
        }
    }
}
