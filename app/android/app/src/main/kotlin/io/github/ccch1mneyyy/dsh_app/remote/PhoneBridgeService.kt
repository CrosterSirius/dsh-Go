// SPDX-FileCopyrightText: 2026 CikeSeven
// SPDX-License-Identifier: MIT
package io.github.ccch1mneyyy.dsh_app.remote

import android.app.AlarmManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import io.github.ccch1mneyyy.dsh_app.MainActivity
import io.github.ccch1mneyyy.dsh_app.R
import io.github.ccch1mneyyy.dsh_app.phone.a11y.YoyoLog
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONObject
import java.util.Base64
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * 原生通道：手机主动连服务器的 WebSocket 长连接，把手机工具网关（本地 8787 的 MCP HTTP）
 * 发布到服务器桥接（服务器 127.0.0.1:8796）。与旧的 Flutter/SSH 反向隧道并存：
 * 桥接优先走这条原生连接，连不上时自动回退旧 SSH 隧道。
 *
 * 为什么用原生：旧通道的 SSH 在 Flutter 引擎里，荣耀把引擎冻住通道就断；这个服务是
 * 前台服务 + 唤醒锁 + 心跳 + 断线重连 + 15 分钟闹钟自检，不依赖 Flutter 引擎。
 */
class PhoneBridgeService : Service() {
    private val http = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(200, TimeUnit.SECONDS)
        .writeTimeout(60, TimeUnit.SECONDS)
        .pingInterval(20, TimeUnit.SECONDS)
        .build()
    private val relay = OkHttpClient.Builder()
        .connectTimeout(5, TimeUnit.SECONDS)
        .readTimeout(200, TimeUnit.SECONDS)
        .build()
    private val workers = Executors.newFixedThreadPool(4)
    private val main = Handler(Looper.getMainLooper())
    private var ws: WebSocket? = null
    private var retry = 0
    private var wake: PowerManager.WakeLock? = null

    override fun onCreate() {
        super.onCreate()
        startForeground(NOTIFICATION_ID, notification("手机通道连接中…"))
        wake = (getSystemService(Context.POWER_SERVICE) as PowerManager)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "$packageName:bridge").apply {
                setReferenceCounted(false)
                acquire()
            }
        // 本服务也可能被开机/更新广播单独拉起（此时 Flutter 引擎还没启动，
        // 手机工具网关 8787 尚未绑定）。这里确保 PhoneControl 单例存在，
        // 它会在 init 里把网关绑上，桥接才有东西可转发。
        runCatching {
            io.github.ccch1mneyyy.dsh_app.phone.PhoneControl.get(this)
            YoyoLog.write("BRIDGE", "PhoneControl ensured")
        }.onFailure {
            YoyoLog.write("BRIDGE", "PhoneControl init failed: \${it.javaClass.simpleName}")
        }
        scheduleWatchdog()
        connect()
        YoyoLog.write("BRIDGE", "service started")
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (ws == null) connect()
        return START_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        ws?.cancel()
        ws = null
        main.removeCallbacksAndMessages(null)
        wake?.let { if (it.isHeld) it.release() }
        wake = null
        YoyoLog.write("BRIDGE", "service destroyed")
        super.onDestroy()
    }

    private fun connect() {
        if (ws != null) return
        val request = Request.Builder()
            .url(BRIDGE_URL)
            .header("X-Bridge-Token", BRIDGE_TOKEN)
            .header("X-Device", DEVICE_LABEL)
            .build()
        ws = http.newWebSocket(request, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                retry = 0
                YoyoLog.write("BRIDGE", "ws open")
                updateNotification("手机通道已连接")
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                handle(text)
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                YoyoLog.write("BRIDGE", "ws failure: ${t.javaClass.simpleName}")
                if (ws === webSocket) ws = null
                scheduleReconnect()
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                YoyoLog.write("BRIDGE", "ws closed code=$code")
                if (ws === webSocket) ws = null
                scheduleReconnect()
            }
        })
    }

    private fun scheduleReconnect() {
        retry = (retry + 1).coerceAtMost(6)
        val delay = (3_000L shl (retry - 1)).coerceAtMost(60_000L)
        updateNotification("手机通道重连中…")
        main.postDelayed({ connect() }, delay)
    }

    private fun handle(text: String) {
        val data = try { JSONObject(text) } catch (_: Throwable) { return }
        when (data.optString("type")) {
            "http" -> {
                val id = data.optString("id")
                val method = data.optString("method", "GET")
                val path = data.optString("path", "/mcp")
                val headers = data.optJSONObject("headers")
                val bodyText = data.optString("body", "")
                workers.execute { relayRequest(id, method, path, headers, bodyText) }
            }
            "pong" -> Unit
        }
    }

    private fun relayRequest(id: String, method: String, path: String, headers: JSONObject?, bodyB64: String) {
        try {
            // 保险：网关可能还没起来（进程刚被广播拉起），每次转发前确认一次。
            runCatching { io.github.ccch1mneyyy.dsh_app.phone.PhoneControl.get(this) }
            val bodyBytes = if (bodyB64.isEmpty()) ByteArray(0) else Base64.getDecoder().decode(bodyB64)
            val builder = Request.Builder().url(GATEWAY_URL + path)
            headers?.let { h ->
                for (key in h.keys()) {
                    val lower = key.lowercase()
                    if (lower == "host" || lower == "content-length" || lower == "connection" ||
                        lower == "transfer-encoding" || lower == "authorization") {
                        if (lower != "authorization") continue
                    }
                    runCatching { builder.header(key, h.optString(key)) }
                }
            }
            val requestBody = if (bodyBytes.isEmpty()) null
                else bodyBytes.toRequestBody("application/json".toMediaType())
            builder.method(method, requestBody)
            relay.newCall(builder.build()).execute().use { response ->
                val respBytes = response.body?.bytes() ?: ByteArray(0)
                val respHeaders = JSONObject()
                for ((k, v) in response.headers) {
                    val lower = k.lowercase()
                    if (lower == "content-length" || lower == "transfer-encoding" || lower == "connection") continue
                    respHeaders.put(k, v)
                }
                val out = JSONObject()
                    .put("type", "http-result")
                    .put("id", id)
                    .put("status", response.code)
                    .put("headers", respHeaders)
                    .put("body", Base64.getEncoder().encodeToString(respBytes))
                ws?.send(out.toString())
            }
        } catch (t: Throwable) {
            val err = JSONObject()
                .put("type", "http-error")
                .put("id", id)
                .put("error", "${t.javaClass.simpleName}: ${t.message}")
            ws?.send(err.toString())
        }
    }

    private fun scheduleWatchdog() {
        runCatching {
            val alarm = getSystemService(Context.ALARM_SERVICE) as AlarmManager
            val intent = Intent(this, WatchReceiver::class.java).setAction(ACTION_WATCHDOG)
            val pending = PendingIntent.getBroadcast(
                this, 4302, intent,
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
            )
            alarm.setAndAllowWhileIdle(
                AlarmManager.ELAPSED_REALTIME_WAKEUP,
                SystemClock.elapsedRealtime() + 15 * 60_000L,
                pending,
            )
        }
    }

    private fun notification(text: String): Notification {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            nm.createNotificationChannel(
                NotificationChannel(CHANNEL, getString(R.string.phone_reminder_channel), NotificationManager.IMPORTANCE_LOW),
            )
        }
        val open = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val b = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) Notification.Builder(this, CHANNEL)
        else @Suppress("DEPRECATION") Notification.Builder(this)
        return b.setSmallIcon(R.drawable.ic_stat_dsh)
            .setContentTitle("DSH Go 手机通道")
            .setContentText(text)
            .setContentIntent(open)
            .setOngoing(true)
            .build()
    }

    private fun updateNotification(text: String) {
        runCatching {
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            nm.notify(NOTIFICATION_ID, notification(text))
        }
    }

    /** 15 分钟自检：服务被杀后由系统闹钟拉起来重新连。 */
    class WatchReceiver : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            YoyoLog.write("BRIDGE", "watchdog fired")
            start(context)
        }
    }

    companion object {
        private const val BRIDGE_URL = "wss://wb.chengyousmart.com/phone-bridge"
        private const val BRIDGE_TOKEN = "9f68d36be0f9b143fbdf85a2276c3dd79b240df6eaf16a51"
        private const val GATEWAY_URL = "http://127.0.0.1:8787"
        private const val DEVICE_LABEL = "dsh-go-android"
        private const val CHANNEL = "dsh-phone-bridge"
        private const val NOTIFICATION_ID = 4302
        const val ACTION_WATCHDOG = "io.github.ccch1mneyyy.dsh_app.PHONE_BRIDGE_WATCH"

        fun start(context: Context) {
            runCatching {
                val intent = Intent(context, PhoneBridgeService::class.java)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) context.startForegroundService(intent)
                else context.startService(intent)
            }
        }
    }
}
