// SPDX-FileCopyrightText: 2026 CikeSeven
// SPDX-License-Identifier: MIT
//
// S1/S2 spike: observe YOYO / MagicVoice window metadata only. No reading of window content.
// S1 writes every magicvoice window event to a file; S2 reports the *active* YOYO voice
// window (LensTouch is excluded), so PhoneA11yService can send BACK and show the floating panel.

package io.github.ccch1mneyyy.dsh_app.phone.a11y

import android.accessibilityservice.AccessibilityService
import android.content.Context
import android.os.SystemClock
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityWindowInfo

/**
 * One real YOYO voice overlay sighting. [windowId] is the id of the window that is actually
 * active, not the id of the child event that carried the notification: YOYO composes its
 * overlay out of several windows, and a child event can arrive while the parent is still up.
 */
internal data class YoyoVoiceHit(val windowId: Int, val className: String)

internal class YoyoVoiceWatch {
    private var lastAt = 0L
    private var lastKey = ""

    fun init(context: Context) {
        YoyoLog.init(context)
        YoyoLog.write("S1", "watcher ready")
    }

    /** Returns the active YOYO voice overlay, or null for noise / LensTouch / a still-opening shell. */
    fun record(service: AccessibilityService, event: AccessibilityEvent): YoyoVoiceHit? {
        val pkg = event.packageName?.toString().orEmpty()
        if (!pkg.contains("magicvoice", ignoreCase = true)) return null

        val now = SystemClock.uptimeMillis()
        val cls = event.className?.toString().orEmpty()
        val key = "$pkg/$cls/${event.eventType}/${event.windowId}"
        // Window events arrive in bursts; keep one line per ~30 ms/identical signature.
        if (key == lastKey && now - lastAt < 30) return null
        lastKey = key
        lastAt = now

        val windows = runCatching { service.windows }.getOrNull().orEmpty()
        val summary = windows.joinToString(" || ") { w ->
            val root = runCatching { w.root }.getOrNull()
            "id=${w.id} type=${w.type} active=${w.isActive} focused=${w.isFocused} " +
                "title=${w.title} rootPkg=${root?.packageName} rootCls=${root?.className}"
        }
        val delay = now - event.eventTime
        val active = windows.firstOrNull { w ->
            w.isActive && runCatching { w.root?.packageName }.getOrNull() == MAGICVOICE_PACKAGE
        }
        var hit = isYoyoVoice(event, summary)
        // 双指识屏打开的是「YOYO 智能体」的普通 Activity（type=1，标题带 YOYO），
        // 语音唤醒只有系统浮层、没有这个 Activity。有这个窗口就不是语音唤醒。
        val yoyoUiOpen = windows.any { w ->
            w.type == AccessibilityWindowInfo.TYPE_APPLICATION &&
                (w.title?.toString()?.contains("YOYO", ignoreCase = true) == true ||
                    runCatching { w.root?.packageName }.getOrNull() == MAGICVOICE_PACKAGE)
        }
        if (hit && yoyoUiOpen) {
            YoyoLog.write("S2", "magicvoice app window (YOYO 智能体) is open; not a voice wake")
            hit = false
        }
        // 文件扫描 / 双指识屏也跑在 magicvoice 里：只有「系统级、无标题、FrameLayout」
        // 的那个窗口才是 YOYO 语音浮层，别把它俩当成唤醒。
        val activeType = active?.type
        val activeTitle = active?.title?.toString().orEmpty()
        val activeRootCls = runCatching { active?.root?.className?.toString() }.getOrNull().orEmpty()
        val looksLikeVoiceOverlay = activeType == AccessibilityWindowInfo.TYPE_SYSTEM &&
            activeTitle.isEmpty() &&
            (activeRootCls.isEmpty() || activeRootCls.endsWith("FrameLayout"))
        if (hit && !looksLikeVoiceOverlay) {
            YoyoLog.write(
                "S2",
                "magicvoice window is not the voice overlay: type=$activeType title=$activeTitle rootCls=$activeRootCls",
            )
            hit = false
        }

        YoyoLog.write(
            "S1",
            "evt=${event.eventType} pkg=$pkg cls=$cls winId=${event.windowId} " +
                "eventTime=${event.eventTime} now=$now delayMs=$delay hit=$hit " +
                "active=${active?.id ?: -1} windows=[$summary]",
        )
        if (!hit || active == null) return null
        YoyoLog.write("S2", "yoyo voice overlay candidate cls=$cls winId=${event.windowId} active=${active.id}")
        return YoyoVoiceHit(active.id, cls)
    }

    private fun isYoyoVoice(event: AccessibilityEvent, summary: String): Boolean {
        val text = "${event.className} $summary".lowercase()
        // LensTouch / camera assistant shares the magicvoice package; never take it over.
        if (text.contains("lenstouch") || text.contains("lens touch") || text.contains("camera")) return false
        if (text.contains("scanner") || text.contains("scan") || text.contains("vision") || text.contains("识屏") || text.contains("扫描")) return false
        // The YOYO voice overlay is a magicvoice system window and active. Focus is not required:
        // a re-opened YOYO can be reported while its parent window is still settling.
        return summary.contains("rootPkg=$MAGICVOICE_PACKAGE") && summary.contains("active=true")
    }

    companion object {
        const val TAG = "DshYoyo"
        const val MAGICVOICE_PACKAGE = "com.hihonor.magicvoice"
    }
}
