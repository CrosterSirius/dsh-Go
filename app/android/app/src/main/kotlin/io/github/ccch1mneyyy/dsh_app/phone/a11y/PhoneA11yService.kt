// SPDX-FileCopyrightText: 2026 CikeSeven
// SPDX-License-Identifier: MIT
// See THIRD_PARTY_NOTICES.md.
// Local changes: registers into PhoneRegistry; stops the task on screen off, interrupt and
// unbind through ControlListener; debug-only probe.

package io.github.ccch1mneyyy.dsh_app.phone.a11y

import android.accessibilityservice.AccessibilityService
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ApplicationInfo
import android.content.res.Configuration
import android.hardware.display.DisplayManager
import android.os.Build
import android.accessibilityservice.GestureDescription
import android.graphics.Path
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.util.Log
import android.view.Display
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import io.github.ccch1mneyyy.dsh_app.phone.PhoneRegistry
import io.github.ccch1mneyyy.dsh_app.phone.PhoneTasks

/** The control's own overlay windows mark their touches here, so the blank-screen stop ignores them. */
internal object OverlayTouchGuard {
    @Volatile private var at = 0L

    fun mark() { at = SystemClock.uptimeMillis() }

    fun recent(now: Long = SystemClock.uptimeMillis()): Boolean = now - at < 700L
}

/**
 * DSH's accessibility service (same process as the app). While connected it is the MAIN
 * [io.github.ccch1mneyyy.dsh_app.phone.PhoneDriver] and the overlay
 * [io.github.ccch1mneyyy.dsh_app.phone.UserGate]. The tree is read when the bridge calls
 * the driver; input callbacks observe the focused window without reading its text.
 */
class PhoneA11yService : AccessibilityService() {
    internal val clock = EventClock()
    internal val eventTexts = EventTexts()
    internal val focusInputObservation = FocusInputObservation()
    private var focusInputMethod: FocusInputMethod33? = null
    private var focusInputRetired = false

    @android.annotation.TargetApi(33)
    override fun onCreateInputMethod(): android.accessibilityservice.InputMethod =
        FocusInputMethod33(this, focusInputObservation).also {
            focusInputMethod = it
            if (destroyed || focusInputRetired) focusInputObservation.retire()
        }

    @android.annotation.TargetApi(33)
    internal fun captureFocusInput(): FocusCapturedInput33? {
        check(android.os.Looper.myLooper() == android.os.Looper.getMainLooper())
        if (destroyed || instance !== this || PhoneRegistry.mainDriver !== driver || driver == null) return null
        return focusInputMethod?.capture()
    }
    private var overlay: ControlOverlay? = null
    private var driver: MainScreenDriver? = null
    private var companionScreens: CompanionScreenSampler? = null
    @Volatile internal var companionActivityAt = Long.MIN_VALUE
        private set
    /** A blank tap on the person's screen stops the phone task; content clicks cancel this. */
    private var blankTapToken = 0

    internal fun companionScreenSample(control: io.github.ccch1mneyyy.dsh_app.phone.PhoneControl,
        excluded: Set<String>, current: () -> Boolean, sampleId: String, image: Boolean = false): Map<String, Any?> =
        companionScreens?.sample(control, excluded, current, sampleId, image) ?: mapOf("status" to "disconnected")

    internal fun companionScreenFinish(sampleId: String) { companionScreens?.finish(sampleId) }

    internal fun companionForegroundPackage(): String? = companionScreens?.foregroundPackage()

    internal fun companionScreenCurrent(control: io.github.ccch1mneyyy.dsh_app.phone.PhoneControl,
        excluded: Set<String>, packageName: String, requireIdle: Boolean): Boolean =
        companionScreens?.permitsCurrent(control, excluded, packageName, requireIdle) == true
    private var probe: A11yProbe? = null
    private val yoyoWatch = YoyoVoiceWatch()
    private var yoyoOverlay: YoyoSessionOverlay? = null
    private val mainHandler = Handler(Looper.getMainLooper())
    private var lastYoyoHit = 0L
    private var yoyoHitAt = 0L
    private var yoyoBackTries = 0
    private var yoyoPanelShown = false
    private var yoyoPanelAt = 0L
    private var yoyoHitToken = 0
    /** The window we last dismissed; its closing animation keeps reporting for a moment. */
    private var yoyoDismissedId = -1
    private var yoyoDismissedAt = 0L
    /** Re-open the panel for this hit, or only dismiss YOYO because a recording is already live. */
    private var yoyoShowPanel = true
    private var yoyoBackRounds = 0
    private var yoyoCloseTarget = -1
    private var yoyoLastHitWindow = -1
    private val yoyoBackIntervalMs = 80L
    private val yoyoBackMaxTries = 10
    private val yoyoGhostMs = 2_500L
    private val yoyoSettleMs = 300L
    private val yoyoBackMaxRounds = 2
    private var receiverRegistered = false
    private var overlayContext: Context? = null
    private var destroyed = false

    /** A dedicated manager whose default token comes from the live accessibility connection. */
    internal fun overlayWindowContext(): Context = overlayContext ?: run {
        val context = if (Build.VERSION.SDK_INT >= 30) {
            val display = getSystemService(DisplayManager::class.java).getDisplay(Display.DEFAULT_DISPLAY)
            // AccessibilityService's display/window wrappers obtain getOverlayWindowToken(displayId).
            // An application-derived window context cannot supply that accessibility token.
            createDisplayContext(display).createWindowContext(WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY, null)
        } else this
        context.also { overlayContext = it }
    }

    internal fun invalidateOverlayWindowContext() { overlayContext = null }

    /** User-initiated display captures must omit the service's own controls too. */
    internal fun hideControlOverlayForPetScreenshot(hide: Boolean) { overlay?.hideForCapture(hide) }

    private val screenOff = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            // l10n:keep agent stop reason
            if (intent.action == Intent.ACTION_SCREEN_OFF) stopAll("屏幕关闭了", PhoneTasks.StopSource.SCREEN_OFF)
        }
    }

    override fun onServiceConnected() {
        if (destroyed) return
        super.onServiceConnected()
        // Re-init can reuse this service object. Retire the old driver/handler before publishing
        // the new one; coordinate starts are on this same main queue and check exact publication.
        instance?.takeIf { it !== this }?.teardown("无障碍连接已更换") // l10n:keep agent stop reason
        if (driver != null) teardown("无障碍连接已更换") // l10n:keep agent stop reason
        if (focusInputRetired) {
            if (Build.VERSION.SDK_INT >= 33) focusInputMethod?.reconnect()
            focusInputRetired = false
        }
        invalidateOverlayWindowContext()
        val o = ControlOverlay(this)
        val d = MainScreenDriver(this, o)
        overlay = o
        driver = d
        companionScreens = CompanionScreenSampler(this, o)
        instance = this
        PhoneRegistry.mainDriver = d
        PhoneRegistry.overlayGate = o
        try {
            val filter = IntentFilter(Intent.ACTION_SCREEN_OFF)
            if (Build.VERSION.SDK_INT >= 33) registerReceiver(screenOff, filter, Context.RECEIVER_NOT_EXPORTED) else registerReceiver(screenOff, filter)
            receiverRegistered = true
        } catch (e: Exception) { Log.w(TAG, "screen-off receiver", e) }
        if (applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE != 0) probe = A11yProbe(this, d, o).also { it.register() }
        Log.i(TAG, "accessibility service connected")
        yoyoWatch.init(this)
        yoyoOverlay = YoyoSessionOverlay(this)
        YoyoLog.write("S2", "overlay ready")
        PhoneRegistry.controlListener?.onAccessibilityChanged(true)
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event != null) eventTexts.record(event)
        if (event != null) yoyoWatch.record(this, event)?.let { onYoyoVoiceHit(it) }
        clock.tick(event?.packageName, event?.eventType)

        if (event != null && event.eventType in setOf(AccessibilityEvent.TYPE_VIEW_CLICKED,
                AccessibilityEvent.TYPE_VIEW_TEXT_CHANGED, AccessibilityEvent.TYPE_VIEW_SCROLLED,
                AccessibilityEvent.TYPE_TOUCH_INTERACTION_START)) companionActivityAt = android.os.SystemClock.uptimeMillis()
        if (event != null) {
            if (event.eventType == AccessibilityEvent.TYPE_TOUCH_INTERACTION_START) {
                maybeStopOnBlankTap(event)
            } else if (event.eventType in setOf(
                    AccessibilityEvent.TYPE_VIEW_CLICKED,
                    AccessibilityEvent.TYPE_VIEW_TEXT_CHANGED,
                    AccessibilityEvent.TYPE_VIEW_SCROLLED,
                    AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED,
                )) {
                // A real content interaction, not a blank tap: cancel a pending stop.
                blankTapToken++
            }
        }
        // A keyboard coming or going moves the control clear of it.
        if (event?.eventType == AccessibilityEvent.TYPE_WINDOWS_CHANGED) overlay?.onWindowsChanged()
        // Readable images need source/local revalidation; unreadable images retire on a window event.
        // Only an identified control window is exempt; switching to DSH itself is still a transition.
        if (event != null && invalidatesVisual(event.eventType) {
            overlay?.ownsWindow(event.windowId) == true
        }) driver?.windowChanged()
    }

    /**
     * 手机操控跑着时，点屏幕空白处 = 停止当前任务（老板 2026-12-07）。只认用户手指：
     * DSH 自己注入的手势（InjectGuard）和点悬浮条/卡片（OverlayTouchGuard）不算；
     * 点到 App 内容（VIEW_CLICKED/TEXT/SCROLL/窗口切换）会取消这次待停。
     */
    private fun maybeStopOnBlankTap(event: AccessibilityEvent) {
        if (injectGuard.active() || OverlayTouchGuard.recent()) return
        val pkg = event.packageName?.toString()
        // DSH 自己的悬浮窗 / 系统通知栏不算空白屏幕。
        if (pkg == packageName || pkg == "com.android.systemui") return
        val control = io.github.ccch1mneyyy.dsh_app.phone.PhoneControl.peek() ?: return
        val live = control.liveTask() ?: return
        if (overlay?.ownsWindow(event.windowId) == true) return
        Log.i(TAG, "blank tap candidate pkg=$pkg task=${live.id}")
        val token = ++blankTapToken
        val taskId = live.id
        mainHandler.postDelayed({
            if (token != blankTapToken) return@postDelayed
            if (injectGuard.active() || OverlayTouchGuard.recent()) return@postDelayed
            val c = io.github.ccch1mneyyy.dsh_app.phone.PhoneControl.peek() ?: return@postDelayed
            val task = c.liveTask() ?: return@postDelayed
            if (task.id != taskId) return@postDelayed
            Log.i(TAG, "blank tap stop task=$taskId")
            c.stopShownTask("你点了屏幕空白处", taskId)
        }, 450L)
    }

    /**
     * S2: YOYO's voice overlay appeared. YOYO swallows BACK for roughly the first half second
     * while its window settles, so one BACK at hit time is lost. Retry every 80 ms (up to
     * 1.2 s), checking the window before each attempt and stopping the moment it is gone.
     *
     * A re-opened YOYO is composed of more than one window: the first one can vanish while its
     * parent shows up ~100 ms later. The old code judged that late window a ghost for 1.5 s and
     * then waited for the next accessibility event, which left YOYO on screen for seconds. A hit
     * now belongs to the window that is actually active, and a 300 ms settle re-check catches a
     * parent that appears after the first window closed.
     *
     * With the microphone panel already listening, a new YOYO only gets dismissed: restarting
     * the recording here would throw away what the person is in the middle of saying.
     * Never opens a full-screen voice Activity.
     */
    private fun onYoyoVoiceHit(hit: YoyoVoiceHit) {
        val now = SystemClock.uptimeMillis()
        val live = yoyoOverlay?.isLive == true
        // The window we just dismissed keeps reporting while it animates away.
        if (hit.windowId == yoyoDismissedId && now - yoyoDismissedAt < yoyoGhostMs) {
            YoyoLog.write("S2", "ghost hit win=${hit.windowId} ignored live=$live")
            return
        }
        if (hit.windowId == yoyoLastHitWindow && now - lastYoyoHit < 800L) return
        lastYoyoHit = now
        yoyoLastHitWindow = hit.windowId
        yoyoHitAt = now
        yoyoBackTries = 0
        yoyoBackRounds = 0
        yoyoPanelShown = false
        yoyoShowPanel = !live
        yoyoCloseTarget = hit.windowId
        val token = ++yoyoHitToken
        YoyoLog.write(
            "S2",
            "hit win=${hit.windowId} live=$live show=$yoyoShowPanel -> BACK retry every ${yoyoBackIntervalMs}ms",
        )
        mainHandler.postDelayed({ yoyoBackStep(token) }, 0L)
    }

    /** One BACK attempt; stops at the first sign YOYO is gone. */
    private fun yoyoBackStep(token: Int) {
        if (token != yoyoHitToken || yoyoPanelShown) return
        val active = activeYoyoWindowId()
        if (active == null) return yoyoSettle(token)
        yoyoCloseTarget = active
        if (yoyoBackTries >= yoyoBackMaxTries) {
            // The last BACKs may still be closing YOYO; let it settle before a touch lands.
            mainHandler.postDelayed({ yoyoTapFallback(token) }, 200L)
            return
        }
        yoyoBackTries++
        YoyoLog.write("S2", "BACK#$yoyoBackTries +${SystemClock.uptimeMillis() - yoyoHitAt}ms win=$active")
        performGlobalAction(GLOBAL_ACTION_BACK)
        mainHandler.postDelayed({ yoyoBackStep(token) }, yoyoBackIntervalMs)
    }

    /** BACK never landed: tap blank space above YOYO's content, then check again. */
    private fun yoyoTapFallback(token: Int) {
        if (token != yoyoHitToken || yoyoPanelShown) return
        val active = activeYoyoWindowId()
        if (active == null) return yoyoSettle(token)
        yoyoCloseTarget = active
        val metrics = resources.displayMetrics
        val tapX = metrics.widthPixels / 2f
        val tapY = metrics.heightPixels * 0.12f
        YoyoLog.write("S2", "BACK no effect after $yoyoBackTries tries -> tap blank x=$tapX y=$tapY")
        tapAt(tapX, tapY)
        mainHandler.postDelayed({ yoyoSettle(token) }, 200L)
    }

    /**
     * YOYO reports gone. Give the window stack 300 ms, then look again: a second window of the
     * same YOYO can become active right after the first one closed. One more BACK round closes
     * it before the microphone opens, so the recorder never starts while YOYO still holds it.
     */
    private fun yoyoSettle(token: Int) {
        mainHandler.postDelayed({
            if (token != yoyoHitToken || yoyoPanelShown) return@postDelayed
            val active = activeYoyoWindowId()
            if (active != null) {
                if (yoyoBackRounds < yoyoBackMaxRounds) {
                    yoyoBackRounds++
                    yoyoBackTries = 0
                    yoyoCloseTarget = active
                    YoyoLog.write("S2", "yoyo window came back after settle win=$active round=$yoyoBackRounds")
                    yoyoBackStep(token)
                } else {
                    YoyoLog.write("S2", "yoyo still active after $yoyoBackRounds rounds; keeping flow")
                    yoyoPanel(token, "settle-timeout")
                }
                return@postDelayed
            }
            yoyoPanel(token, "closed")
        }, yoyoSettleMs)
    }

    /** YOYO is gone (or was tapped away); show the mic panel once for this hit. */
    private fun yoyoPanel(token: Int, how: String) {
        if (token != yoyoHitToken || yoyoPanelShown) return
        yoyoPanelShown = true
        yoyoPanelAt = SystemClock.uptimeMillis()
        yoyoDismissedId = yoyoCloseTarget
        yoyoDismissedAt = yoyoPanelAt
        YoyoLog.write("S2", "yoyo $how after ${yoyoPanelAt - yoyoHitAt}ms show=$yoyoShowPanel")
        if (yoyoShowPanel) {
            yoyoOverlay?.showFromHit()
        } else if (yoyoOverlay?.isLive == true) {
            YoyoLog.write("S2", "live recording kept; YOYO dismissed only")
        } else {
            // The panel disappeared between the hit and the close (auto-hide): start fresh.
            yoyoOverlay?.showFromHit()
        }
    }

    /** One short tap; the service declares canPerformGestures. */
    private fun tapAt(x: Float, y: Float) {
        val path = Path().apply { moveTo(x, y) }
        val gesture = GestureDescription.Builder()
            .addStroke(GestureDescription.StrokeDescription(path, 0L, 60L))
            .build()
        runCatching { dispatchGesture(gesture, null, null) }
    }

    /** The active magicvoice window, if YOYO is still on screen. */
    private fun activeYoyoWindowId(): Int? = runCatching {
        windows.firstOrNull { w ->
            w.isActive && runCatching { w.root?.packageName }.getOrNull() == YoyoVoiceWatch.MAGICVOICE_PACKAGE
        }?.id
    }.getOrNull()

    /**
     * The system requests feedback interruption, not cancellation of the phone task.
     * We own no ongoing speech or vibration feedback; keep task ownership and actions intact.
     * Screen off, explicit stop and service teardown retain their separate stop paths.
     */
    override fun onInterrupt() {
        Log.i(TAG, "accessibility feedback interrupted; phone task unchanged")
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        overlay?.onConfigurationChanged()
    }

    override fun onUnbind(intent: Intent?): Boolean {
        // l10n:keep agent stop reason
        teardown("无障碍服务已关闭")
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        destroyed = true
        // l10n:keep agent stop reason
        teardown("无障碍服务已停止")
        super.onDestroy()
    }

    /** Commit the ambient fence before cancelling prompts, whose STOP reply is not a user choice. */
    internal fun stopAll(reason: String, source: PhoneTasks.StopSource =
        PhoneTasks.StopSource.ENVIRONMENT) {
        try {
            PhoneRegistry.controlListener?.onStopAllRequested(reason, source)
        } finally {
            driver?.abort()
            overlay?.stopAll()
        }
    }

    private fun teardown(reason: String) {
        focusInputObservation.retire()
        focusInputRetired = true
        if (instance !== this && driver == null) return
        val d = driver
        val o = overlay
        if (PhoneRegistry.mainDriver === d) PhoneRegistry.mainDriver = null
        if (PhoneRegistry.overlayGate === o) PhoneRegistry.overlayGate = null
        if (instance === this) instance = null
        invalidateOverlayWindowContext()
        try {
            PhoneRegistry.controlListener?.onStopAllRequested(reason)
        } finally {
            d?.abort()
            o?.destroy()
            d?.close()
            companionScreens?.close()
            companionScreens = null
            yoyoHitToken++
            yoyoOverlay?.destroy()
            yoyoOverlay = null
            probe?.unregister()
            probe = null
            if (receiverRegistered) { runCatching { unregisterReceiver(screenOff) }; receiverRegistered = false }
            driver = null
            overlay = null
            Log.i(TAG, "accessibility service gone: $reason")
            PhoneRegistry.controlListener?.onAccessibilityChanged(false)
        }
    }

    companion object {
        private const val TAG = "DshA11y"

        internal fun invalidatesVisual(eventType: Int, ownOverlay: () -> Boolean): Boolean =
            (eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED ||
                eventType == AccessibilityEvent.TYPE_WINDOWS_CHANGED) && !ownOverlay()

        /** The connected service, if any. */
        @Volatile var instance: PhoneA11yService? = null
            private set

        fun isConnected(): Boolean = instance != null

        fun component(context: Context) = ComponentName(context.packageName, PhoneA11yService::class.java.name)

        /** Whether the person switched the service on in system settings (it may not be bound yet). */
        fun isEnabled(context: Context): Boolean {
            val list = try {
                Settings.Secure.getString(context.contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES)
            } catch (_: Exception) { null } ?: return false
            val me = component(context)
            return list.split(':').any { entry -> ComponentName.unflattenFromString(entry.trim()) == me }
        }
    }
}
