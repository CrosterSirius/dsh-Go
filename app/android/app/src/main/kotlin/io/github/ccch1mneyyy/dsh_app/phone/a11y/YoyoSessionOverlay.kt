// SPDX-FileCopyrightText: 2026 CikeSeven
// SPDX-License-Identifier: MIT
//
// S2/S3/S4: the floating panel YOYO leaves behind. It records at most 15 s and
// hands the WAV to Dart; Silero VAD in Dart decides when speech ended. No
// Kotlin energy threshold takes part in that decision.
// No Activity, no full-screen voice page: TYPE_ACCESSIBILITY_OVERLAY so it can
// appear over whatever app YOYO was covering.

package io.github.ccch1mneyyy.dsh_app.phone.a11y

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import java.io.File
import android.os.Looper
import android.os.SystemClock
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.LinearLayout
import android.widget.TextView
import io.github.ccch1mneyyy.dsh_app.voice.WavRecorder
import java.util.concurrent.atomic.AtomicBoolean

internal class YoyoSessionOverlay(private val service: PhoneA11yService) {
    private val main = Handler(Looper.getMainLooper())
    private var root: View? = null
    private var wm: WindowManager? = null
    private var status: TextView? = null
    private var detail: TextView? = null
    private var stop: TextView? = null
    private var bar: LevelBar? = null

    private var recorder: WavRecorder? = null
    private var session = 0
    private var lastLevelAt = 0L
    private val finishing = AtomicBoolean(false)
    private var terminal = false

    fun showFromHit() {
        if (root != null) {
            restart()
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
            setGravity(Gravity.CENTER_VERTICAL)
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
            text = "停止"
            textSize = 12f
            setTextColor(Color.parseColor("#B8C4D0"))
            setPadding(dp(12), dp(4), dp(4), dp(4))
            setOnClickListener { onStopPressed() }
        }
        header.addView(whale)
        header.addView(title, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        header.addView(close)

        val statusView = TextView(context).apply {
            text = "正在听…"
            setTextColor(Color.WHITE)
            textSize = 13f
            maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.END
            setPadding(0, dp(6), 0, 0)
        }
        val detailView = TextView(context).apply {
            text = "说完停一下，最多 15 秒。"
            setTextColor(Color.parseColor("#B8C4D0"))
            textSize = 11f
            maxLines = 3
            ellipsize = android.text.TextUtils.TruncateAt.END
            setPadding(0, dp(3), 0, 0)
        }
        val levelBar = LevelBar(context)

        val panel = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14), dp(10), dp(14), dp(12))
            background = GradientDrawable().apply {
                setCornerRadius(dp(18).toFloat())
                setColor(Color.parseColor("#E61A222C"))
            }
            addView(header)
            addView(statusView)
            addView(detailView)
            addView(levelBar, LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                dp(6),
            ).apply { topMargin = dp(8) })
        }

        val params = WindowManager.LayoutParams(
            dp(300),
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
        detail = detailView
        stop = close
        bar = levelBar
        YoyoVoiceChannel.attachPanel(this)
        YoyoLog.write("S2", "overlay shown")
        restart()
    }

    private fun restart() {
        stopRecording()
        if (session > 0 && !terminal) YoyoVoiceChannel.cancel(session)
        terminal = false
        lastLevelAt = 0L
        session = ++nextSession
        finishing.set(false)
        bar?.level = 0f
        setStatus("正在听…", "说完停一下，最多 15 秒。", "listening")
        startRecording()
    }

    private fun startRecording() {
        if (service.checkSelfPermission(Manifest.permission.RECORD_AUDIO) !=
            PackageManager.PERMISSION_GRANTED) {
            terminal = true
            setStatus("需要麦克风权限", "在 DSH App 里允许录音后再唤醒 YOYO。", "error")
            YoyoLog.write("MIC", "permission missing")
            return
        }
        val rec = WavRecorder(
            15,
            { level -> onLevel(level) },
            { requestFinish("limit") },
            { requestError() },
            pcmSource = "yoyo",
        )
        if (!rec.start()) {
            terminal = true
            setStatus("麦克风不可用", "没有打开麦克风，稍后再试。", "error")
            YoyoLog.write("MIC", "start failed")
            return
        }
        recorder = rec
        YoyoLog.write("MIC", "started session=$session rate=${rec.sampleRate}")
        // The PCM frames are now flowing; Dart's Silero VAD decides when speech ends.
        YoyoVoiceChannel.started(session)
    }

    private fun onLevel(level: Double) {
        val now = SystemClock.uptimeMillis()
        if (now - lastLevelAt < 50L) return
        lastLevelAt = now
        main.post { bar?.level = level.toFloat() }
    }

    private fun requestFinish(reason: String) {
        val at = session
        if (!finishing.compareAndSet(false, true)) return
        main.post { finishRecording(reason, at) }
    }

    private fun requestError() {
        val at = session
        main.post {
            if (terminal || at != session) return@post
            terminal = true
            finishing.set(true)
            stopRecording()
            setStatus("麦克风出错", "没有录到完整声音，再说一次。", "error")
            YoyoVoiceChannel.finished(session, "error")
        }
    }

    /** Dart's VAD ended the turn, or found no speech at all. */
    fun finishFromDart(at: Int, deliver: Boolean) {
        if (at != session || terminal) return
        if (!deliver) {
            terminal = true
            finishing.set(true)
            stopRecording()
            setStatus("没有听到说话", "再说一次，或靠近一点。", "error")
            YoyoVoiceChannel.finished(at, "no-speech")
            return
        }
        requestFinish("vad")
    }

    private fun finishRecording(reason: String, at: Int) {
        if (at != session || terminal) return
        val rec = recorder
        recorder = null
        if (rec == null) return
        val wav = runCatching { rec.finish() }.getOrNull()
        bar?.level = 0f
        YoyoLog.write("MIC", "finished session=$session reason=$reason bytes=${wav?.size ?: 0}")
        if (wav == null || wav.isEmpty()) {
            terminal = true
            setStatus("没有录到声音", "再说一次。", "error")
            YoyoVoiceChannel.finished(at, "empty")
            return
        }
        runCatching {
            val dir = service.getExternalFilesDir(null) ?: service.filesDir
            File(dir, "last-yoyo.wav").writeBytes(wav)
            YoyoLog.write("MIC", "debug clip saved: ${dir.absolutePath}/last-yoyo.wav")
        }
        setStatus("识别中…", "正在把这段录音转成文字。", "recognizing")
        YoyoVoiceChannel.finished(at, reason)
        YoyoVoiceChannel.deliverClip(at, wav)
    }

    private fun onStopPressed() {
        if (terminal) {
            hide()
            return
        }
        terminal = true
        stopRecording()
        YoyoVoiceChannel.cancel(session)
        hide()
    }

    fun setStatus(text: String, detailText: String, phase: String) {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            main.post { setStatus(text, detailText, phase) }
            return
        }
        status?.text = text
        detail?.text = detailText
        stop?.text = when (phase) {
            "done", "error", "stopped", "learned", "fallback" -> "关闭"
            else -> "停止"
        }
        if (phase == "error") status?.setTextColor(Color.parseColor("#FF9B9B")) else status?.setTextColor(Color.WHITE)
        terminal = phase in setOf("done", "error", "stopped", "learned", "fallback")
    }

    private fun stopRecording() {
        finishing.set(true)
        val rec = recorder
        recorder = null
        runCatching { rec?.discard() }
        bar?.level = 0f
    }

    private fun hide() {
        if (session > 0 && !terminal) YoyoVoiceChannel.cancel(session)
        stopRecording()
        val panel = root
        val manager = wm
        root = null
        wm = null
        status = null
        detail = null
        stop = null
        bar = null
        if (panel != null && manager != null) runCatching { manager.removeView(panel) }
        YoyoVoiceChannel.detachPanel(this)
        YoyoLog.write("S2", "overlay hidden")
    }

    fun destroy() {
        hide()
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

    companion object {
        private var nextSession = 0
    }
}
