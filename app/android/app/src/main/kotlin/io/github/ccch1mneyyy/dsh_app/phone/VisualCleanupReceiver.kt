package io.github.ccch1mneyyy.dsh_app.phone

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.SystemClock

/**
 * 彩光/胶囊的清尾巴闹钟：App 被系统冻结时普通线程不跑，闹钟仍会唤醒进程，
 * 这里检查任务是否真的结束——结束了就强制收掉彩光/胶囊；还在跑就 15 秒后再看一次。
 */
class VisualCleanupReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        val control = PhoneControl.peek() ?: return
        val attempt = intent?.getIntExtra(EXTRA_ATTEMPT, 0) ?: 0
        val active = runCatching { control.tasks.snapshot().active }.getOrDefault(false)
        // 连续几次都说“还在跑”，说明任务状态卡住了（不是真在干活）：最多等 1 分钟就强制收。
        if (!active || attempt >= 4) {
            control.endWorkVisualsNow()
        } else {
            schedule(context.applicationContext, 15_000L, attempt + 1)
        }
    }

    companion object {
        private const val REQUEST_CODE = 91011
        private const val EXTRA_ATTEMPT = "attempt"

        fun pending(context: Context, attempt: Int = 0): PendingIntent = PendingIntent.getBroadcast(
            context,
            REQUEST_CODE,
            Intent(context, VisualCleanupReceiver::class.java).putExtra(EXTRA_ATTEMPT, attempt),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )

        /** 安排一次唤醒清理；targetSdk 28，无需 SCHEDULE_EXACT_ALARM 权限。 */
        fun schedule(context: Context, delayMs: Long, attempt: Int = 0) {
            val am = context.getSystemService(AlarmManager::class.java) ?: return
            val at = SystemClock.elapsedRealtime() + delayMs
            val pi = pending(context, attempt)
            runCatching { am.setExactAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, at, pi) }
                .onFailure { runCatching { am.setAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, at, pi) } }
        }

        fun cancel(context: Context) {
            val am = context.getSystemService(AlarmManager::class.java) ?: return
            runCatching { am.cancel(pending(context)) }
        }
    }
}
