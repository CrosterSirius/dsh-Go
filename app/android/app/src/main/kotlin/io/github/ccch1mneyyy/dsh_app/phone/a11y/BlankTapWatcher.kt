// SPDX-FileCopyrightText: 2026 CikeSeven
// SPDX-License-Identifier: MIT
// See THIRD_PARTY_NOTICES.md.
//
// 手机操控中，用户点屏幕空白处 = 停止当前任务。
//
// A 1×1 TYPE_ACCESSIBILITY_OVERLAY window with FLAG_WATCH_OUTSIDE_TOUCH: the person's touch
// still goes to the app below (so buttons and lists work), and we receive ACTION_OUTSIDE with
// its raw coordinates. At that point we ask the accessibility tree whether the touch landed on
// content (text, clickable/editable/scrollable node) — if so, do nothing; if it landed on blank
// background, stop the task. DSH's own injected gestures (InjectGuard) and touches on its own
// capsule/ball/panel (OverlayTouchGuard) are ignored.

package io.github.ccch1mneyyy.dsh_app.phone.a11y

import android.content.Context
import android.graphics.PixelFormat
import android.graphics.Rect
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.view.accessibility.AccessibilityNodeInfo
import io.github.ccch1mneyyy.dsh_app.phone.PhoneControl

internal class BlankTapWatcher(
    private val service: PhoneA11yService,
    private val overlay: ControlOverlay,
) {
    private val context: Context = service.overlayWindowContext()
    private val wm = context.getSystemService(WindowManager::class.java)
    private val main = Handler(Looper.getMainLooper())
    private var root: View? = null
    private var token = 0
    private var screenW = 0
    private var screenH = 0

    fun attach() {
        if (root != null || wm == null) return
        val metrics = context.resources.displayMetrics
        screenW = metrics.widthPixels
        screenH = metrics.heightPixels
        val v = object : View(context) {
            override fun onTouchEvent(event: MotionEvent): Boolean {
                if (event.actionMasked == MotionEvent.ACTION_OUTSIDE) {
                    onOutside(event.rawX.toInt(), event.rawY.toInt())
                }
                // false: an outside touch already goes to the window below; the 1×1 window itself
                // never needs to consume anything.
                return false
            }
        }.apply {
            isClickable = true
            isFocusable = false
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }
        val params = WindowManager.LayoutParams(
            1,
            1,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                WindowManager.LayoutParams.FLAG_WATCH_OUTSIDE_TOUCH or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            title = "DSH blank tap"
        }
        val added = runCatching { wm.addView(v, params) }.isSuccess
        if (added) {
            root = v
            Log.i(TAG, "blank tap watcher attached")
        } else {
            Log.w(TAG, "blank tap watcher addView refused")
        }
    }

    fun detach() {
        token++
        root?.let { v -> runCatching { wm?.removeView(v) } }
        root = null
    }

    private fun onOutside(x: Int, y: Int) {
        if (injectGuard.active() || OverlayTouchGuard.recent()) return
        val control = PhoneControl.peek()
        val live = control?.liveTask()
        val listening = live == null && service.isListeningForBlankTap()
        if (live == null && !listening) return
        Log.d(TAG, "outside $x,$y task=${live?.id} listening=$listening")
        // Query the tree now, before the app has processed the tap and possibly changed screens.
        if (isContentAt(x, y)) {
            Log.d(TAG, "outside content $x,$y")
            return
        }
        val at = ++token
        val taskId = live?.id
        main.postDelayed({
            if (at != token) return@postDelayed
            if (injectGuard.active() || OverlayTouchGuard.recent()) return@postDelayed
            if (taskId != null) {
                val c = PhoneControl.peek() ?: return@postDelayed
                val task = c.liveTask() ?: return@postDelayed
                if (task.id != taskId) return@postDelayed
                Log.i(TAG, "blank tap stop task=$taskId at $x,$y")
                c.stopShownTask("你点了屏幕空白处", taskId)
            } else {
                if (service.stopListeningForBlankTap()) Log.i(TAG, "blank tap stop listening at $x,$y")
            }
        }, 120L)
    }

    /** True: the point is on app content or outside the active app (system bars/shade); don't stop. */
    private fun isContentAt(x: Int, y: Int): Boolean {
        if (overlay.isOwnPoint(x, y)) return true
        val rootNode = service.rootInActiveWindow ?: return true
        try {
            val pkg = rootNode.packageName?.toString()
            if (pkg == null || pkg == "com.android.systemui") return true
            val bounds = Rect()
            rootNode.getBoundsInScreen(bounds)
            if (!bounds.contains(x, y)) return true
            return hasContent(rootNode, x, y, 0)
        } catch (e: Throwable) {
            Log.w(TAG, "blank tap tree failed", e)
            return true
        } finally {
            runCatching { rootNode.recycle() }
        }
    }

    private fun hasContent(node: AccessibilityNodeInfo, x: Int, y: Int, depth: Int): Boolean {
        if (depth > 32) return false
        val r = Rect()
        node.getBoundsInScreen(r)
        if (!r.contains(x, y)) return false
        if (!node.isVisibleToUser) return false
        val text = node.text?.toString()?.trim().orEmpty()
        val desc = node.contentDescription?.toString()?.trim().orEmpty()
        val full = r.width() >= (screenW * 0.9f).toInt() && r.height() >= (screenH * 0.9f).toInt()
        // A full-screen container (launcher pager/workspace, list background) often carries a
        // page description that would otherwise make the whole screen "content"; only its
        // children count. A full-screen text/article still counts through its text.
        val container = full && (node.isScrollable || node.childCount > 0)
        val content = if (container) node.isEditable else
            text.isNotEmpty() || desc.isNotEmpty() || node.isEditable || node.isClickable
        if (content) return true
        for (i in 0 until node.childCount) {
            val child = node.getChild(i) ?: continue
            try {
                if (hasContent(child, x, y, depth + 1)) return true
            } finally {
                runCatching { child.recycle() }
            }
        }
        return false
    }

    private companion object {
        const val TAG = "DshA11y"
    }
}
