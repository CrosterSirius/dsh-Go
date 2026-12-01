// SPDX-FileCopyrightText: 2026 CikeSeven
// SPDX-License-Identifier: MIT
//
// S2 spike: a minimal floating panel (TYPE_ACCESSIBILITY_OVERLAY, no Activity, no full-screen
// voice page) that appears after YOYO is dismissed with BACK. It shows a placeholder whale,
// a microphone level bar and a close button. The real whale-girl UI and ASR land in S4.

package io.github.ccch1mneyyy.dsh_app.phone.a11y

import android.Manifest
import android.accessibilityservice.AccessibilityService
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.LinearLayout
import android.widget.TextView
import kotlin.math.abs
import kotlin.math.sqrt

internal class YoyoSessionOverlay(private val service: AccessibilityService) {
    private val main = Handler(Looper.getMainLooper())
    private var root: View? = null
    private var wm: WindowManager? = null
    private var status: TextView? = null
    private var bar: LevelBar? = null

    @Volatile private var micRunning = false
    private var micThread: Thread? = null
    private var record: AudioRecord? = null

    fun showFromHit() {
        show()
    }

    private fun show() {
        if (root != null) {
            status?.text = "再次唤醒"
            startMic()
            return
        }
        val context = service.overlayWindowContext()
        val manager = context.getSystemService(WindowManager::class.java)
        if (manager == null) {
            YoyoLog.write("S2", "window manager unavailable")
            return
        }

        val header = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val whale = TextView(context).apply {
            text = "🐋"
            textSize = 20f
        }
        val title = TextView(context).apply {
            text = " DSH 语音"
            setTextColor(Color.WHITE)
            textSize = 14f
            typeface = Typeface.DEFAULT_BOLD
        }
        val close = TextView(context).apply {
            text = "×"
            textSize = 20f
            setTextColor(Color.parseColor("#B8C4D0"))
            setPadding(dp(12), 0, 0, 0)
            setOnClickListener { hide() }
        }
        header.addView(whale)
        header.addView(title, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        header.addView(close)

        val statusView = TextView(context).apply {
            text = "正在听…"
            setTextColor(Color.parseColor("#B8C4D0"))
            textSize = 12f
            setPadding(0, dp(4), 0, 0)
        }
        val levelBar = LevelBar(context)

        val panel = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14), dp(10), dp(14), dp(12))
            background = GradientDrawable().apply {
                cornerRadius = dp(18).toFloat()
                setColor(Color.parseColor("#E61A222C"))
            }
            addView(header)
            addView(statusView)
            addView(levelBar, LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                dp(6),
            ).apply { topMargin = dp(8) })
        }

        val params = WindowManager.LayoutParams(
            dp(280),
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
            y = dp(80)
        }
        val added = runCatching { manager.addView(panel, params) }.isSuccess
        if (!added) {
            YoyoLog.write("S2", "addView failed")
            return
        }
        root = panel
        wm = manager
        status = statusView
        bar = levelBar
        YoyoLog.write("S2", "overlay shown")
        startMic()
    }

    private fun hide() {
        stopMic()
        val panel = root
        val manager = wm
        root = null
        wm = null
        status = null
        bar = null
        if (panel != null && manager != null) runCatching { manager.removeView(panel) }
        YoyoLog.write("S2", "overlay hidden")
    }

    fun destroy() {
        hide()
    }

    private fun startMic() {
        if (micRunning) return
        if (service.checkSelfPermission(Manifest.permission.RECORD_AUDIO) !=
            PackageManager.PERMISSION_GRANTED) {
            status?.text = "需要麦克风权限"
            YoyoLog.write("MIC", "permission missing")
            return
        }
        val min = AudioRecord.getMinBufferSize(
            16000,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT,
        )
        if (min <= 0) {
            status?.text = "麦克风不可用"
            YoyoLog.write("MIC", "bad min buffer $min")
            return
        }
        val audio = runCatching {
            AudioRecord(
                MediaRecorder.AudioSource.MIC,
                16000,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
                maxOf(min, 3200),
            )
        }.getOrNull()
        if (audio == null || audio.state != AudioRecord.STATE_INITIALIZED) {
            audio?.release()
            status?.text = "麦克风初始化失败"
            YoyoLog.write("MIC", "init failed")
            return
        }
        val started = runCatching { audio.startRecording() }.isSuccess &&
            audio.recordingState == AudioRecord.RECORDSTATE_RECORDING
        if (!started) {
            audio.release()
            status?.text = "麦克风启动失败"
            YoyoLog.write("MIC", "start failed")
            return
        }
        record = audio
        micRunning = true
        status?.text = "正在听…"
        micThread = Thread({ micLoop(audio) }, "dsh-yoyo-mic").also { it.start() }
        YoyoLog.write("MIC", "started")
    }

    private fun micLoop(audio: AudioRecord) {
        val buffer = ShortArray(1600)
        var lastLevel = -1f
        val start = System.currentTimeMillis()
        while (micRunning && System.currentTimeMillis() - start < 12_000) {
            val n = runCatching { audio.read(buffer, 0, buffer.size) }.getOrDefault(-1)
            if (n > 0) {
                var sum = 0.0
                for (i in 0 until n) {
                    val v = buffer[i] / 32768.0
                    sum += v * v
                }
                val rms = sqrt(sum / n).toFloat()
                val level = (rms * 12f).coerceIn(0f, 1f)
                if (abs(level - lastLevel) > 0.03f) {
                    lastLevel = level
                    main.post {
                        bar?.level = level
                        status?.text = "麦克风 ${(level * 100).toInt()}%"
                    }
                }
            } else {
                Thread.sleep(40)
            }
        }
        if (micRunning) {
            micRunning = false
            runCatching { audio.stop() }
            runCatching { audio.release() }
            if (record === audio) record = null
            main.post {
                bar?.level = 0f
                status?.text = "麦克风测试完成"
            }
            YoyoLog.write("MIC", "12s capture complete")
        }
    }

    private fun stopMic() {
        micRunning = false
        val thread = micThread
        micThread = null
        runCatching { record?.stop() }
        runCatching { record?.release() }
        record = null
        if (thread != null && thread !== Thread.currentThread()) runCatching { thread.join(500) }
    }

    private fun dp(value: Int): Int =
        (value * service.resources.displayMetrics.density).toInt()

    private class LevelBar(context: Context) : View(context) {
        var level = 0f
            set(value) {
                field = value.coerceIn(0f, 1f)
                invalidate()
            }

        private val bg = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#33404E")
        }
        private val fg = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#7EE0D0")
        }

        override fun onDraw(canvas: Canvas) {
            val w = width.toFloat()
            val h = height.toFloat()
            val r = h / 2f
            canvas.drawRoundRect(0f, 0f, w, h, r, r, bg)
            if (level > 0f) canvas.drawRoundRect(0f, 0f, w * level, h, r, r, fg)
        }
    }
}
