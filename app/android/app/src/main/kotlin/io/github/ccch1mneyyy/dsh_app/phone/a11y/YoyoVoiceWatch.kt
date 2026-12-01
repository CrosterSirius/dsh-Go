// SPDX-FileCopyrightText: 2026 CikeSeven
// SPDX-License-Identifier: MIT
//
// S1/S2 spike: observe YOYO / MagicVoice window metadata only. No reading of window content.
// S1 writes every magicvoice window event to a file; S2 returns true only for the YOYO voice
// overlay (LensTouch is excluded), so PhoneA11yService can send BACK and show the floating panel.

package io.github.ccch1mneyyy.dsh_app.phone.a11y

import android.accessibilityservice.AccessibilityService
import android.content.Context
import android.os.SystemClock
import android.view.accessibility.AccessibilityEvent

internal class YoyoVoiceWatch {
    private var lastAt = 0L
    private var lastKey = ""

    fun init(context: Context) {
        YoyoLog.init(context)
        YoyoLog.write("S1", "watcher ready")
    }

    /** Returns true when the event looks like the YOYO voice overlay, not LensTouch. */
    fun record(service: AccessibilityService, event: AccessibilityEvent): Boolean {
        val pkg = event.packageName?.toString().orEmpty()
        if (!pkg.contains("magicvoice", ignoreCase = true)) return false

        val now = SystemClock.uptimeMillis()
        val cls = event.className?.toString().orEmpty()
        val key = "$pkg/$cls/${event.eventType}/${event.windowId}"
        // Window events arrive in bursts; keep one line per ~30 ms/identical signature.
        if (key == lastKey && now - lastAt < 30) return false
        lastKey = key
        lastAt = now

        val windows = runCatching { service.windows }.getOrNull().orEmpty()
        val summary = windows.joinToString(" || ") { w ->
            val root = runCatching { w.root }.getOrNull()
            "id=${w.id} type=${w.type} active=${w.isActive} focused=${w.isFocused} " +
                "title=${w.title} rootPkg=${root?.packageName} rootCls=${root?.className}"
        }
        val delay = now - event.eventTime
        val hit = isYoyoVoice(event, summary)

        YoyoLog.write(
            "S1",
            "evt=${event.eventType} pkg=$pkg cls=$cls winId=${event.windowId} " +
                "eventTime=${event.eventTime} now=$now delayMs=$delay hit=$hit windows=[$summary]",
        )
        if (hit) YoyoLog.write("S2", "yoyo voice overlay candidate cls=$cls winId=${event.windowId}")
        return hit
    }

    private fun isYoyoVoice(event: AccessibilityEvent, summary: String): Boolean {
        val text = "${event.className} $summary".lowercase()
        // LensTouch / camera assistant shares the magicvoice package; never take it over.
        if (text.contains("lenstouch") || text.contains("lens touch") || text.contains("camera")) return false
        // The YOYO voice overlay is a magicvoice system window, active and focused; its
        // AccessibilityWindowInfo title is null and the root class is FrameLayout.
        return summary.contains("rootPkg=com.hihonor.magicvoice") &&
            summary.contains("active=true") &&
            summary.contains("focused=true")
    }

    companion object {
        const val TAG = "DshYoyo"
    }
}
