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
import android.graphics.Path
import android.graphics.LinearGradient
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
    private var bar: RainbowWave? = null
    /** 窗口是否会把触摸吃掉；执行手机操作时必须放行，否则底部输入框/发送键点不到。 */
    private var touchable = true

    private var recorder: WavRecorder? = null
    private val readySound = VoiceReadySound(service)
    private var session = 0
    private var lastLevelAt = 0L
    private val finishing = AtomicBoolean(false)
    private var terminal = false
    private var noAudioRetries = 0
    private var phase = ""
    /** 任务模式：唤醒一次后连续对话，只在耳机下可用，说「任务结束」或点空白退出。 */
    private var taskMode = false
    private var taskModeRelisten: Runnable? = null

    /** The panel is on screen and the microphone is open for this turn. */
    val isLive: Boolean
        get() = root != null && !terminal && (phase == "listening" || phase == "hearing")
    val phaseForLog: String get() = phase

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

        // 底部彩虹波动条：一行状态 + 会呼吸的彩虹波形；不占聊天区域。
        val statusView = TextView(context).apply {
            text = "正在听…"
            setTextColor(Color.parseColor("#DCE6F5"))
            textSize = 12f
            maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.END
        }
        // 细节信息（识别结果/失败原因）不在底部条上展示，保留视图只为兼容既有状态接口。
        val detailView = TextView(context).apply {
            setTextColor(Color.parseColor("#C3CFE2"))
            textSize = 10f
            maxLines = 1
            visibility = View.GONE
        }
        val close = TextView(context).apply {
            text = "停止"
            textSize = 10f
            setTextColor(Color.parseColor("#E6EFFF"))
            setPadding(dp(10), dp(4), dp(10), dp(4))
            background = GradientDrawable().apply {
                setCornerRadius(dp(11).toFloat())
                setColor(0x22FFFFFF)
                setStroke(dp(1), 0x30FFFFFF)
            }
            setOnClickListener { stopAndDismiss() }
        }
        val headRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            setGravity(Gravity.CENTER_VERTICAL)
            addView(statusView, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
            addView(close)
        }
        val wave = RainbowWave(context)

        val panel = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14), dp(8), dp(10), dp(8))
            background = GradientDrawable().apply {
                setCornerRadius(dp(22).toFloat())
                setGradientType(GradientDrawable.LINEAR_GRADIENT)
                setOrientation(GradientDrawable.Orientation.TOP_BOTTOM)
                // 通透的暗玻璃：波形是主角，底色只负责衬出虹彩。
                setColors(intArrayOf(0xC2353B4A.toInt(), 0xB8222731.toInt(), 0xA8141820.toInt()))
                setStroke(dp(1), 0x2EFFFFFF)
            }
            addView(headRow)
            addView(wave, LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                dp(30),
            ).apply { topMargin = dp(4) })
        }

        // 点语音面板不算「点屏幕空白处」，别让它误停手机操控任务。
        panel.setOnTouchListener { _, _ -> OverlayTouchGuard.mark(); false }
        val params = WindowManager.LayoutParams(
            dp(300),
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT,
        ).apply {
            // 贴底放在手势条上方，像系统的小胶囊；聊天内容不被挡住。
            gravity = Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
            y = dp(30)
        }
        // 入场：从底部浮上来，带一点放大，别硬邦邦地出现。
        panel.alpha = 0f
        panel.scaleX = 0.94f
        panel.scaleY = 0.94f
        panel.translationY = dp(18).toFloat()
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
        bar = wave
        YoyoVoiceChannel.attachPanel(this)
        YoyoLog.write("S2", "overlay shown")
        restart()
    }

    private fun restart() {
        cancelHide()
        cancelTaskModeRelisten()
        taskMode = false
        YoyoVoiceChannel.woken()
        stopRecording()
        // 上一轮悠悠的朗读要先停下并让出音频通道，否则这次唤醒录不到声音。
        runCatching { CompanionVoicePlugin.stopForWake() }
        YoyoLog.write("S2", "wake: stopped previous speech")
        AssistantVolume.boost(service)
        if (session > 0 && !terminal) YoyoVoiceChannel.cancel(session)
        terminal = false
        noAudioRetries = 0
        lastLevelAt = 0L
        session = ++nextSession
        finishing.set(false)
        bar?.level = 0f
        setStatus("正在听…", "说完停一下，最多 15 秒。", "listening")
        startRecording()
    }

    private fun startRecording(cue: Boolean = true, attempt: Int = 0) {
        if (service.checkSelfPermission(Manifest.permission.RECORD_AUDIO) !=
            PackageManager.PERMISSION_GRANTED) {
            terminal = true
            setStatus("需要麦克风权限", "在 DSH App 里允许录音后再唤醒 YOYO。", "error")
            YoyoLog.write("MIC", "permission missing session=$session")
            return
        }
        val at = session
        val rec = WavRecorder(
            15,
            { level -> onLevel(level) },
            { requestFinish("limit") },
            { requestError() },
            pcmSource = "yoyo",
            context = service,
        )
        if (!rec.start()) {
            // 隔一段时间第一次唤醒时，麦克风经常还被语音唤醒引擎/音频通道占着，
            // 直接报错就要喊第二遍。这里连续重试几次（每次隔 200~400ms）再放弃。
            if (attempt < 3 && at == session && !terminal) {
                YoyoLog.write("MIC", "start failed attempt=$attempt session=$at, retrying")
                main.postDelayed({
                    if (at == session && !terminal && root != null) {
                        startRecording(cue = cue, attempt = attempt + 1)
                    }
                }, 200L * (attempt + 1))
                return
            }
            terminal = true
            setStatus("麦克风不可用", "没有打开麦克风，稍后再试。", "error")
            YoyoLog.write("MIC", "start failed session=$at attempts=$attempt")
            return
        }
        recorder = rec
        finishing.set(false)
        YoyoLog.write("MIC", "started session=$session rate=${rec.sampleRate}")
        // The PCM frames are now flowing; Dart's Silero VAD decides when speech ends.
        YoyoVoiceChannel.started(session)
        // 任务模式连续听不要每轮都“叮”，只有唤醒那一轮提示。
        if (cue) scheduleReadyCue(session)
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
            // 有声音通道但一帧都没有：多半是唤醒引擎/通话还没把麦克风让出来，
            // 自动重启录音一次，别让老板喊第二遍。
            if (noAudioRetries < 2) {
                noAudioRetries += 1
                YoyoLog.write("MIC", "no audio frames, restart attempt=$noAudioRetries session=$at")
                stopRecording()
                finishing.set(false)
                startRecording(cue = false)
                return@Runnable
            }
            terminal = true
            finishing.set(true)
            stopRecording()
            YoyoLog.write("MIC", "no audio frames after 2.5s session=$at")
            setStatus("麦克风没有声音", "可能被 YOYO 或通话占用，稍后再试。", "error")
            YoyoVoiceChannel.finished(at, "no-audio")
        }.also { main.postDelayed(it, 2_500L) }
    }

    /**
     * 悬浮窗出现后 0.5 秒响提示音。蓝牙/耳机音频通道刚起来时可能会削掉开头一点，
     * 但老板要求尽快提示；如果提示音被吞掉再调大音量或用耳机侧提示。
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

    private fun cancelTaskModeRelisten() {
        taskModeRelisten?.let { main.removeCallbacks(it) }
        taskModeRelisten = null
    }

    /** 耳机（有线/USB/蓝牙）在手才允许任务模式。 */
    private fun headphonesConnected(): Boolean = runCatching {
        val audio = service.getSystemService(android.media.AudioManager::class.java) ?: return false
        audio.getDevices(android.media.AudioManager.GET_DEVICES_OUTPUTS).any { device ->
            when (device.type) {
                android.media.AudioDeviceInfo.TYPE_WIRED_HEADSET,
                android.media.AudioDeviceInfo.TYPE_WIRED_HEADPHONES,
                android.media.AudioDeviceInfo.TYPE_USB_HEADSET,
                android.media.AudioDeviceInfo.TYPE_BLUETOOTH_A2DP,
                android.media.AudioDeviceInfo.TYPE_BLUETOOTH_SCO,
                android.media.AudioDeviceInfo.TYPE_BLE_HEADSET,
                android.media.AudioDeviceInfo.TYPE_BLE_SPEAKER -> true
                else -> false
            }
        }
    }.getOrDefault(false)

    /** 语音说「任务模式」时进入：无耳机直接拒绝。返回是否进入成功。 */
    fun enterTaskMode(): Boolean {
        if (!headphonesConnected()) {
            setStatus("任务模式需要耳机", "戴上耳机再说一次「任务模式」。", "error")
            return false
        }
        taskMode = true
        YoyoLog.write("S2", "task mode on session=$session phase=$phase")
        if (root != null && phase == "listening") {
            setStatus("任务模式 · 请继续说", "说完停一下；说「任务结束」或点屏幕空白退出。", "listening")
        } else {
            YoyoLog.write("S2", "task mode armed, will listen after this turn")
        }
        return true
    }

    fun exitTaskMode(reason: String = "任务模式已结束"): Boolean {
        if (!taskMode) return false
        taskMode = false
        cancelTaskModeRelisten()
        YoyoLog.write("S2", "task mode off reason=$reason")
        if (root != null) {
            stopRecording()
            setStatus(reason, "", "stopped")
        }
        return true
    }

    fun isTaskMode(): Boolean = taskMode

    /**
     * 本轮结束、继续说下一句：开麦继续听，不重新播提示音。
     * 返回 false 表示任务模式已结束或耳机已断开。
     */
    fun listenAgain(): Boolean {
        if (!taskMode) return false
        if (root == null) {
            taskMode = false
            return false
        }
        if (!headphonesConnected()) {
            exitTaskMode("耳机已断开，任务模式结束")
            return false
        }
        if (recorder != null) return true
        cancelHide()
        cancelTaskModeRelisten()
        cancelReadyCue()
        terminal = false
        finishing.set(false)
        session = ++nextSession
        bar?.level = 0f
        setStatus("任务模式 · 请继续说", "说完停一下；说「任务结束」或点屏幕空白退出。", "listening")
        startRecording(cue = false)
        YoyoLog.write("S2", "task mode listen again session=$session")
        return true
    }

    private fun scheduleTaskModeRelisten(delayMs: Long = 2_500L) {
        if (!taskMode) return
        cancelTaskModeRelisten()
        val runnable = Runnable {
            taskModeRelisten = null
            if (taskMode) listenAgain()
        }
        taskModeRelisten = runnable
        main.postDelayed(runnable, delayMs)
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

    /**
     * 用户主动结束这次听（面板上的「停止」或屏幕空白处点按）：停录音、收面板，并让
     * Dart 立刻把胶囊清掉；不显示「已停止」再挂 1.5 秒。
     */
    fun stopAndDismiss() {
        taskMode = false
        cancelTaskModeRelisten()
        YoyoLog.write("S2", "stop+dismiss terminal=$terminal phase=$phase session=$session")
        if (terminal) {
            hide()
            return
        }
        terminal = true
        stopRecording()
        YoyoVoiceChannel.dismiss(session)
        io.github.ccch1mneyyy.dsh_app.notify.LiveActivity.cancelListening(service)
        hide()
    }

    /** 语音面板在执行手机操作时不能挡住屏幕底部的输入框/发送键：切成不可触摸窗口再点。 */
    private fun setTouchable(next: Boolean) {
        if (touchable == next) return
        touchable = next
        val view = root ?: return
        val params = view.layoutParams as? WindowManager.LayoutParams ?: return
        val base = WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN
        params.flags = if (next) base else base or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
        runCatching { wm?.updateViewLayout(view, params) }
        YoyoLog.write("S2", "panel touchable=$next")
    }

    fun setStatus(text: String, detailText: String, phase: String) {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            main.post { setStatus(text, detailText, phase) }
            return
        }
        this.phase = phase
        status?.text = text
        detail?.text = detailText
        detail?.visibility = if (detailText.isBlank() || phase == "listening") View.GONE else View.VISIBLE
        stop?.text = when (phase) {
            "done", "error", "stopped", "learned", "fallback" -> "关闭"
            else -> "停止"
        }
        if (phase == "error") status?.setTextColor(Color.parseColor("#FF9B9B")) else status?.setTextColor(Color.WHITE)
        terminal = phase in TERMINAL_PHASES
        // 执行/识别期间面板不接收触摸，让微信等应用的底部按键能点到；听和结果时可点停止/关闭。
        setTouchable(phase in setOf("listening", "hearing", "done", "learned", "error", "stopped", "fallback"))
        // 波形跟着状态走：听/执行时呼吸，结束后停住压暗。
        bar?.active = !terminal
        if (terminal) bar?.level = 0f
        // The ready cue belongs to the listening moment only; once speech was taken or the
        // turn ended, a late knock would be confusing.
        if (phase != "listening") cancelReadyCue()
        when {
            terminal -> {
                // An error can arrive while the recorder is still open (Dart says "没有听到
                // 说话" just before it asks the native side to stop). Release the microphone
                // here so a finished turn can never keep holding it.
                stopRecording()
                // 任务模式：不结束，等这轮播报说完自动继续听（Dart 通常会提前调用 listenAgain）。
                if (taskMode) scheduleTaskModeRelisten() else scheduleHide(phase)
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
        taskMode = false
        cancelTaskModeRelisten()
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

    /** 底部彩虹波浪条：三条错峰的波浪流动，听的时候起伏大，执行时轻轻呼吸，结束后压暗。 */
    private class RainbowWave(context: Context) : View(context) {
        var level = 0f
            set(value) {
                field = value.coerceIn(0f, 1f)
                invalidate()
            }

        /** 正在听/执行时持续流动；结束后停住并压暗。 */
        var active = false
            set(value) {
                if (field == value) return
                field = value
                if (value) startPulse() else stopPulse()
                invalidate()
            }

        private val rainbowColors = intArrayOf(
            0xFFFF7A8A.toInt(), 0xFFFFC96E.toInt(), 0xFF8FE89A.toInt(),
            0xFF6FC8FF.toInt(), 0xFFB79BFF.toInt(), 0xFFFF7A8A.toInt(),
        )
        private val wavePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeCap = Paint.Cap.ROUND
            strokeJoin = Paint.Join.ROUND
        }
        private val path = Path()
        private var t = 0f
        private val pulse = object : Runnable {
            override fun run() {
                t += 0.09f
                invalidate()
                if (active) postDelayed(this, 33L)
            }
        }

        override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
            super.onSizeChanged(w, h, oldw, oldh)
            // 彩虹按控件宽度铺满，波浪线本身就是虹彩。
            wavePaint.shader = LinearGradient(0f, 0f, w.toFloat(), 0f, rainbowColors, null, Shader.TileMode.CLAMP)
        }

        private fun startPulse() {
            removeCallbacks(pulse)
            post(pulse)
        }

        private fun stopPulse() {
            removeCallbacks(pulse)
        }

        override fun onDetachedFromWindow() {
            removeCallbacks(pulse)
            super.onDetachedFromWindow()
        }

        override fun onDraw(canvas: Canvas) {
            val w = width.toFloat()
            val h = height.toFloat()
            if (w <= 0f || h <= 0f) return
            val cy = h / 2f
            // 让彩虹渐变横跨整个宽度（shader 的局部坐标被缩放到控件宽度）。
            canvas.save()
            canvas.translate(0f, 0f)
            val density = resources.displayMetrics.density
            // 安静时几乎是一条直线（只有极慢的微呼吸），说话/环境声越大起伏越大。
            val speak = if (active) level.coerceIn(0f, 1f) else 0f
            val baseAmp = if (active) h * (0.028f + speak * 0.62f) else h * 0.018f
            val speedScale = if (active) 0.45f + speak * 1.15f else 0.25f
            val strokes = floatArrayOf(2.8f, 2.2f, 1.6f)
            val speeds = floatArrayOf(1.0f, -1.35f, 0.7f)
            val offsets = floatArrayOf(0f, 1.7f, 3.1f)
            val alphas = intArrayOf(if (active) 235 else 110, if (active) 170 else 80, if (active) 120 else 55)
            for (i in 0 until 3) {
                wavePaint.strokeWidth = strokes[i] * density
                wavePaint.alpha = alphas[i]
                val amp = baseAmp * (1f - i * 0.22f)
                val freq = 2.0f + i * 0.55f
                path.reset()
                var x = 0f
                val step = w / 72f
                var first = true
                while (x <= w + step) {
                    val taper = kotlin.math.sin((x / w) * Math.PI.toFloat()).coerceAtLeast(0.15f)
                    val y = cy + kotlin.math.sin((x / w) * freq * 2f * Math.PI.toFloat() + t * speeds[i] * speedScale + offsets[i]) * amp * taper * 0.85f
                    if (first) { path.moveTo(x, y); first = false } else path.lineTo(x, y)
                    x += step
                }
                canvas.drawPath(path, wavePaint)
            }
            canvas.restore()
        }
    }

    companion object {
        private var nextSession = 0
        private val TERMINAL_PHASES = setOf("done", "error", "stopped", "learned", "fallback")

        /** 悬浮窗出来后 0.5 秒就放提示音：老板不用等两秒多。 */
        private const val READY_CUE_DELAY_MS = 500L
    }
}
