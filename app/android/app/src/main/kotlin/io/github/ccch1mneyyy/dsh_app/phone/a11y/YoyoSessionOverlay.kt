// SPDX-FileCopyrightText: 2026 CikeSeven
// SPDX-License-Identifier: MIT
//
// S2/S3/S4: the floating panel YOYO leaves behind. It records at most 15 s and
// hands the WAV to Dart; Silero VAD in Dart decides when speech ended. No
// Kotlin energy threshold takes part in that decision.
// No Activity, no full-screen voice page: TYPE_ACCESSIBILITY_OVERLAY so it can
// appear over whatever app YOYO was covering.

package io.github.ccch1mneyyy.dsh_app.phone.a11y

import io.github.ccch1mneyyy.dsh_app.companion.CompanionVoicePlugin
import io.github.ccch1mneyyy.dsh_app.voice.AssistantVolume

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RadialGradient
import android.graphics.Shader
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
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import io.github.ccch1mneyyy.dsh_app.voice.VoiceReadySound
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
    private val readySound = VoiceReadySound(service)
    private var session = 0
    private var lastLevelAt = 0L
    private val finishing = AtomicBoolean(false)
    private var terminal = false
    private var phase = ""

    /** The panel is on screen and the microphone is open for this turn. */
    val isLive: Boolean
        get() = root != null && !terminal && (phase == "listening" || phase == "hearing")

    private var hideRunnable: Runnable? = null
    private var wallCapRunnable: Runnable? = null
    private var audioCheckRunnable: Runnable? = null
    private var readyCueRunnable: Runnable? = null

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

        // 玻璃珠头像：小鲸鱼 + 雾蓝渐变 + 细高光边，和设计稿的胶囊头像一套语言。
        val avatar = ImageView(context).apply {
            setImageBitmap(beadBitmap(context))
            scaleType = ImageView.ScaleType.FIT_CENTER
        }
        val title = TextView(context).apply {
            text = "悠悠"
            setTextColor(Color.WHITE)
            textSize = 15f
            typeface = Typeface.DEFAULT_BOLD
            maxLines = 1
        }
        val close = TextView(context).apply {
            text = "停止"
            textSize = 12f
            setTextColor(Color.parseColor("#DCE8FF"))
            setPadding(dp(12), dp(6), dp(12), dp(6))
            background = GradientDrawable().apply {
                setCornerRadius(dp(14).toFloat())
                setColor(0x1FFFFFFF)
                setStroke(dp(1), 0x33FFFFFF)
            }
            setOnClickListener { onStopPressed() }
        }
        val statusView = TextView(context).apply {
            text = "正在听…"
            setTextColor(Color.WHITE)
            textSize = 15f
            maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.END
        }
        val detailView = TextView(context).apply {
            text = "说完停一下，最多 15 秒。"
            setTextColor(Color.parseColor("#B9C6DA"))
            textSize = 11f
            maxLines = 2
            ellipsize = android.text.TextUtils.TruncateAt.END
            setPadding(0, dp(2), 0, 0)
        }
        val row = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            setGravity(Gravity.CENTER_VERTICAL)
            addView(avatar, LinearLayout.LayoutParams(dp(34), dp(34)))
            addView(LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                addView(statusView)
                addView(detailView)
            }, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply { leftMargin = dp(10) })
            addView(close)
        }
        val levelBar = LevelBar(context)

        val panel = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14), dp(12), dp(14), dp(12))
            background = GradientDrawable().apply {
                setCornerRadius(dp(24).toFloat())
                setGradientType(GradientDrawable.LINEAR_GRADIENT)
                setOrientation(GradientDrawable.Orientation.TOP_BOTTOM)
                // 上亮下暗的整块玻璃：中心实、边缘透，靠细边和高光收口。
                setColors(intArrayOf(0xF0393F4E.toInt(), 0xF0202530.toInt(), 0xEB14171E.toInt()))
                setStroke(dp(1), 0x40FFFFFF)
            }
            addView(row)
            addView(levelBar, LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                dp(4),
            ).apply { topMargin = dp(10) })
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
        // 入场：从上方轻轻落下来，带一点放大，别硬邦邦地出现。
        panel.alpha = 0f
        panel.scaleX = 0.92f
        panel.scaleY = 0.92f
        panel.translationY = -dp(14).toFloat()
        val added = runCatching { manager.addView(panel, params) }.isSuccess
        if (!added) {
            YoyoLog.write("S2", "addView failed")
            return
        }
        panel.animate()
            .alpha(1f)
            .scaleX(1f)
            .scaleY(1f)
            .translationY(0f)
            .setDuration(240L)
            .setInterpolator(android.view.animation.DecelerateInterpolator(1.6f))
            .start()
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
        cancelHide()
        stopRecording()
        // 上一轮悠悠的朗读要先停下并让出音频通道，否则这次唤醒录不到声音。
        runCatching { CompanionVoicePlugin.stopForWake() }
        YoyoLog.write("S2", "wake: stopped previous speech")
        AssistantVolume.boost(service)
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
            YoyoLog.write("MIC", "permission missing session=$session")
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
            YoyoLog.write("MIC", "start failed session=$session")
            return
        }
        recorder = rec
        YoyoLog.write("MIC", "started session=$session rate=${rec.sampleRate}")
        // The PCM frames are now flowing; Dart's Silero VAD decides when speech ends.
        YoyoVoiceChannel.started(session)
        // The panel appearing is silent otherwise, and YOYO's exit time is not fixed:
        // this is what tells the person "DSH is listening, speak now". Headphones need a
        // moment before their audio path is ready, so the cue waits a couple of seconds.
        scheduleReadyCue(session)
        scheduleRecordingWatchdogs(rec)
    }

    /**
     * Two independent guards for the native recorder. The recorder's own 15 s cap counts
     * captured samples, so a microphone that stops delivering frames (held by YOYO, a call, or
     * the privacy toggle) would never reach it and the panel would listen forever. The wall
     * clock ends the turn regardless; 2.5 s without a single frame reports the real trouble
     * instead of a silent panel.
     */
    private fun scheduleRecordingWatchdogs(rec: WavRecorder) {
        val at = session
        cancelRecordingTimers()
        wallCapRunnable = Runnable {
            if (at != session || terminal) return@Runnable
            YoyoLog.write("MIC", "wall cap 15.5s session=$at")
            requestFinish("wall")
        }.also { main.postDelayed(it, 15_500L) }
        audioCheckRunnable = Runnable {
            if (at != session || terminal) return@Runnable
            if (recorder !== rec) return@Runnable
            if (rec.capturedSamples > 0L) return@Runnable
            terminal = true
            finishing.set(true)
            stopRecording()
            YoyoLog.write("MIC", "no audio frames after 2.5s session=$at")
            setStatus("麦克风没有声音", "可能被 YOYO 或通话占用，稍后再试。", "error")
            YoyoVoiceChannel.finished(at, "no-audio")
        }.also { main.postDelayed(it, 2_500L) }
    }

    /**
     * Wait a few seconds before the cue: a Bluetooth/headphone audio path wakes on the
     * first sound and would otherwise clip the start of a 0.3 s knock. If the turn has
     * already moved on (the person spoke, the panel went away), the cue is skipped.
     */
    private fun scheduleReadyCue(at: Int) {
        cancelReadyCue()
        val runnable = Runnable {
            readyCueRunnable = null
            if (at != session || terminal || root == null) return@Runnable
            readySound.play()
        }
        readyCueRunnable = runnable
        main.postDelayed(runnable, READY_CUE_DELAY_MS)
    }

    private fun cancelReadyCue() {
        readyCueRunnable?.let { main.removeCallbacks(it) }
        readyCueRunnable = null
    }

    private fun cancelRecordingTimers() {
        wallCapRunnable?.let { main.removeCallbacks(it) }
        wallCapRunnable = null
        audioCheckRunnable?.let { main.removeCallbacks(it) }
        audioCheckRunnable = null
    }

    private fun cancelHide() {
        hideRunnable?.let { main.removeCallbacks(it) }
        hideRunnable = null
    }

    private fun cancelPanelTimers() {
        cancelRecordingTimers()
        cancelHide()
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
            YoyoLog.write("MIC", "capture error session=$at")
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
            cancelRecordingTimers()
            stopRecording()
            YoyoLog.write("MIC", "no speech session=$at")
            setStatus("没有听到说话", "再说一次，或靠近一点。", "error")
            YoyoVoiceChannel.finished(at, "no-speech")
            return
        }
        requestFinish("vad")
    }

    private fun finishRecording(reason: String, at: Int) {
        if (at != session || terminal) return
        cancelRecordingTimers()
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
        YoyoLog.write("S2", "close pressed terminal=$terminal phase=$phase session=$session")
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
        this.phase = phase
        status?.text = text
        detail?.text = detailText
        stop?.text = when (phase) {
            "done", "error", "stopped", "learned", "fallback" -> "关闭"
            else -> "停止"
        }
        if (phase == "error") status?.setTextColor(Color.parseColor("#FF9B9B")) else status?.setTextColor(Color.WHITE)
        terminal = phase in TERMINAL_PHASES
        // The ready cue belongs to the listening moment only; once speech was taken or the
        // turn ended, a late knock would be confusing.
        if (phase != "listening") cancelReadyCue()
        when {
            terminal -> {
                // An error can arrive while the recorder is still open (Dart says "没有听到
                // 说话" just before it asks the native side to stop). Release the microphone
                // here so a finished turn can never keep holding it.
                stopRecording()
                scheduleHide(phase)
            }
            // Sent to the server: the turn keeps running there, but the bar should not stay
            // on screen forever when the answer never comes back.
            phase == "sent" -> scheduleHide(phase)
            else -> cancelHide()
        }
    }

    /**
     * Close the bar by itself once the turn is over. Before this, an error such as
     * "没有听到说话" stayed until the person pressed 关闭 — the panel covered the top of
     * whatever app they moved to, and the next YOYO call looked like it was ignored.
     */
    private fun scheduleHide(phase: String) {
        cancelHide()
        val delayMs = when (phase) {
            // A failed turn is read in a second or two; anything longer feels like the
            // bar is stuck, which is exactly what this auto-hide exists to avoid.
            "error" -> 1_500L
            "stopped" -> 1_500L
            "sent" -> 20_000L
            else -> 8_000L
        }
        val runnable = Runnable {
            hideRunnable = null
            YoyoLog.write("S2", "auto hide phase=$phase session=$session")
            // The turn is already over (or is running on the server): never cancel it from a
            // timer. A new wake-up retires it through the normal recording path.
            hide(cancelSession = false)
        }
        hideRunnable = runnable
        main.postDelayed(runnable, delayMs)
    }

    private fun stopRecording() {
        cancelRecordingTimers()
        finishing.set(true)
        val rec = recorder
        recorder = null
        runCatching { rec?.discard() }
        bar?.level = 0f
    }

    /** Close the bar; a live turn is cancelled unless a camera/screen-off teardown owns it. */
    private fun hide() = hide(cancelSession = !terminal)

    private fun hide(cancelSession: Boolean) {
        AssistantVolume.restore(service)
        if (cancelSession && session > 0) YoyoVoiceChannel.cancel(session)
        cancelPanelTimers()
        cancelReadyCue()
        stopRecording()
        val panel = root
        val manager = wm
        root = null
        wm = null
        status = null
        detail = null
        stop = null
        bar = null
        phase = ""
        if (panel != null && manager != null) {
            // 出场：缩一点、淡出去，再真正移除；不阻塞下一次唤起。
            panel.animate()
                .alpha(0f)
                .scaleX(0.96f)
                .scaleY(0.96f)
                .translationY(-dp(8).toFloat())
                .setDuration(160L)
                .setInterpolator(android.view.animation.DecelerateInterpolator())
                .withEndAction { runCatching { manager.removeView(panel) } }
                .start()
        }
        YoyoVoiceChannel.detachPanel(this)
        YoyoLog.write("S2", "overlay hidden")
    }

    fun destroy() {
        hide()
        readySound.release()
    }

    /** 34dp 玻璃珠：雾蓝径向渐变 + 白色小鲸鱼图标 + 1dp 高光边。 */
    private fun beadBitmap(context: Context): Bitmap {
        val size = dp(34).coerceAtLeast(34)
        val out = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(out)
        val r = size / 2f
        val paint = Paint(Paint.ANTI_ALIAS_FLAG)
        paint.shader = RadialGradient(
            r * 0.72f, r * 0.28f, r,
            intArrayOf(0xFF8FE7DA.toInt(), 0xFF4B7FA8.toInt(), 0xFF1B3347.toInt()),
            floatArrayOf(0f, 0.55f, 1f),
            Shader.TileMode.CLAMP,
        )
        canvas.drawCircle(r, r, r, paint)
        val icon = runCatching { context.getDrawable(io.github.ccch1mneyyy.dsh_app.R.drawable.ic_stat_dsh) }.getOrNull()
        if (icon != null) {
            val inset = (r * 0.42f).toInt()
            icon.setBounds(inset, inset, size - inset, size - inset)
            icon.setTint(Color.WHITE)
            icon.draw(canvas)
        }
        val rim = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = dp(1).toFloat()
            color = 0x80FFFFFF.toInt()
        }
        canvas.drawCircle(r, r, r - rim.strokeWidth / 2f, rim)
        return out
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
        private val TERMINAL_PHASES = setOf("done", "error", "stopped", "learned", "fallback")

        /** A few seconds for the headphone audio path to settle before the cue plays. */
        private const val READY_CUE_DELAY_MS = 2_500L
    }
}
