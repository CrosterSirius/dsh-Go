// SPDX-FileCopyrightText: 2026 CikeSeven
// SPDX-License-Identifier: MIT
//
// S1 spike: observe YOYO / MagicVoice window metadata only. No takeover, no audio,
// no reading of window content. Logs are intentionally verbose and prefixed DshYoyo
// so they can be pulled with `logcat -s DshYoyo` during the spike.

package io.github.ccch1mneyyy.dsh_app.phone.a11y

import android.accessibilityservice.AccessibilityService
import android.os.SystemClock
import android.util.Log
import android.view.accessibility.AccessibilityEvent

internal class YoyoVoiceWatch {
    private var lastAt = 0L
    private var lastKey = ""

    fun record(service: AccessibilityService, event: AccessibilityEvent) {
        val pkg = event.packageName?.toString().orEmpty()
        if (!pkg.contains("magicvoice", ignoreCase = true)) return

        val now = SystemClock.uptimeMillis()
        val cls = event.className?.toString().orEmpty()
        val key = "$pkg/$cls/${event.eventType}/${event.windowId}"
        // Window events arrive in bursts; keep one line per ~30 ms/identical signature.
        if (key == lastKey && now - lastAt < 30) return
        lastKey = key
        lastAt = now

        val windows = runCatching { service.windows }.getOrNull().orEmpty()
        val summary = windows.joinToString(" || ") { w ->
            val root = runCatching { w.root }.getOrNull()
            "id=${w.id} type=${w.type} active=${w.isActive} focused=${w.isFocused} " +
                "title=${w.title} rootPkg=${root?.packageName} rootCls=${root?.className}"
        }
        val delay = now - event.eventTime
        Log.i(TAG, "evt=${event.eventType} pkg=$pkg cls=$cls winId=${event.windowId} " +
            "eventTime=${event.eventTime} now=$now delayMs=$delay windows=[$summary]")
    }

    companion object {
        const val TAG = "DshYoyo"
    }
}
