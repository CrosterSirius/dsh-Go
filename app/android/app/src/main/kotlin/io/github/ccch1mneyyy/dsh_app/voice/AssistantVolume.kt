// YOYO 说话时临时把媒体音量抬到能听清的水平，说完再放回原值。
//
// 1.7.76 试过走系统「YOYO 智能体」音频流，但 MagicOS 只给自家 YOYO 路由，
// 第三方 App 会静音；回退媒体流后 YOYO 又容易碰到媒体音量很低甚至为 0 的情况。
// 这里只动 STREAM_MUSIC：面板出现时保存原值并抬到 70%，助手真正开始说话时保持，
// 最后一句结束 2 秒后或面板收起时恢复。用户中途自己改过音量则不覆盖。
package io.github.ccch1mneyyy.dsh_app.voice

import android.content.Context
import android.media.AudioManager
import android.os.Handler
import android.os.Looper
import io.github.ccch1mneyyy.dsh_app.phone.a11y.YoyoLog
import kotlin.math.roundToInt

internal object AssistantVolume {
    private const val TAG = "AUDIO"
    private const val TARGET_FRACTION = 0.70f
    private const val RESTORE_DELAY_MS = 2_000L
    private const val SAFETY_MS = 60_000L

    private val main = Handler(Looper.getMainLooper())
    private val lock = Any()
    private var saved: Int? = null
    private var boosted: Int? = null
    private var generation = 0
    private var restoreRunnable: Runnable? = null
    private var safetyRunnable: Runnable? = null

    /** Called when the YOYO panel appears; no-op if a boost is already active. */
    fun boost(context: Context) {
        val app = context.applicationContext
        val am = app.getSystemService(AudioManager::class.java) ?: return
        synchronized(lock) {
            if (saved != null) {
                cancelRestoreLocked()
                return
            }
            val max = runCatching { am.getStreamMaxVolume(AudioManager.STREAM_MUSIC) }.getOrDefault(0)
            if (max <= 0) return
            val current = runCatching { am.getStreamVolume(AudioManager.STREAM_MUSIC) }.getOrDefault(0)
            val target = maxOf(current, (max * TARGET_FRACTION).roundToInt())
            saved = current
            boosted = target
            if (target != current) {
                try {
                    am.setStreamVolume(AudioManager.STREAM_MUSIC, target, 0)
                    val after = runCatching { am.getStreamVolume(AudioManager.STREAM_MUSIC) }.getOrDefault(current)
                    if (after != target) {
                        // Some ROMs refuse background volume changes without throwing. Don't
                        // pretend we boosted it; there is nothing to restore then.
                        saved = null
                        boosted = null
                        YoyoLog.write(TAG, "media volume change refused $current -> $after (wanted $target)")
                        return
                    }
                    boosted = after
                    YoyoLog.write(TAG, "media volume boosted $current -> $after (max=$max)")
                } catch (error: Throwable) {
                    saved = null
                    boosted = null
                    YoyoLog.write(TAG, "media volume boost failed: ${error.javaClass.simpleName}")
                    return
                }
            } else {
                YoyoLog.write(TAG, "media volume already $current (max=$max)")
            }
            cancelSafetyLocked()
            val runnable = Runnable { restore(app) }
            safetyRunnable = runnable
            main.postDelayed(runnable, SAFETY_MS)
        }
    }

    /** A sentence starts; keep the boost alive while speech is queued. */
    fun onSpeechStart() {
        synchronized(lock) {
            if (saved == null) return
            cancelRestoreLocked()
        }
    }

    /** The last spoken sentence ended; restore shortly unless another starts. */
    fun onSpeechEnd(context: Context) {
        val app = context.applicationContext
        synchronized(lock) {
            if (saved == null) return
            scheduleRestoreLocked(app, RESTORE_DELAY_MS)
        }
    }

    /** Panel closed, speech stopped, or engine detached: put the original volume back now. */
    fun restore(context: Context) {
        val app = context.applicationContext
        synchronized(lock) {
            cancelRestoreLocked()
            cancelSafetyLocked()
            val original = saved ?: return
            val was = boosted
            saved = null
            boosted = null
            val am = app.getSystemService(AudioManager::class.java) ?: return
            val current = runCatching { am.getStreamVolume(AudioManager.STREAM_MUSIC) }.getOrDefault(original)
            // The person may have moved the slider during the turn: leave their choice alone.
            if (was == null || current != was || current == original) {
                YoyoLog.write(TAG, "media volume kept at $current (was $original)")
                return
            }
            runCatching {
                am.setStreamVolume(AudioManager.STREAM_MUSIC, original, 0)
                YoyoLog.write(TAG, "media volume restored $current -> $original")
            }.onFailure {
                YoyoLog.write(TAG, "media volume restore failed: ${it.javaClass.simpleName}")
            }
        }
    }

    private fun scheduleRestoreLocked(app: Context, delayMs: Long) {
        cancelRestoreLocked()
        val at = ++generation
        val runnable = Runnable {
            synchronized(lock) {
                if (at == generation) restore(app)
            }
        }
        restoreRunnable = runnable
        main.postDelayed(runnable, delayMs)
    }

    private fun cancelRestoreLocked() {
        restoreRunnable?.let { main.removeCallbacks(it) }
        restoreRunnable = null
        generation++
    }

    private fun cancelSafetyLocked() {
        safetyRunnable?.let { main.removeCallbacks(it) }
        safetyRunnable = null
    }
}
