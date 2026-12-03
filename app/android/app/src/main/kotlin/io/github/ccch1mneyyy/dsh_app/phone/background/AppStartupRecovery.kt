package io.github.ccch1mneyyy.dsh_app.phone.background

import android.content.Context
import android.os.Build
import io.github.ccch1mneyyy.dsh_app.phone.PhoneControl
import io.github.ccch1mneyyy.dsh_app.phone.a11y.YoyoLog
import io.github.ccch1mneyyy.dsh_app.phone.shell.AndroidShellController
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * The one process-start recovery for the saved 不打扰模式 channel and the ordinary Android
 * shell. It reads facts only, asks for the Shizuku permission at most once (shared by both),
 * and retries whichever selection became usable after the grant. Denials and failures are
 * logged to YoyoLog ("DND"/"SHIZUKU") and never escape to the caller.
 *
 * The existing 不打扰 switch semantics are unchanged: only an explicitly saved non-off keep
 * is touched, the App keeps doing its normal onResume restore, and no setting is added.
 */
internal object AppStartupRecovery {
    private val started = AtomicBoolean(false)
    private val restoreWait = Executors.newSingleThreadExecutor { r ->
        Thread(r, "dsh-startup-dnd").apply { isDaemon = true }
    }
    private val shellBind = Executors.newSingleThreadExecutor { r ->
        Thread(r, "dsh-startup-shell").apply { isDaemon = true }
    }

    private const val RESTORE_WAIT_SECONDS = 25L
    private const val SHELL_ATTEMPTS = 3

    private var lastRetryAt = 0L

    /** Every MainActivity resume: the first one does the full recovery, later ones retry
     *  whatever is still not connected (Shizuku may start or be granted after launch). */
    fun onResume(context: Context) {
        runOnce(context)
        val now = android.os.SystemClock.elapsedRealtime()
        if (now - lastRetryAt < 10_000) return
        lastRetryAt = now
        val app = context.applicationContext
        val control = try {
            PhoneControl.get(app)
        } catch (_: Exception) {
            return
        }
        try {
            val keep = control.background.startupKeep()
            val prefs = app.getSharedPreferences("dsh_phone", Context.MODE_PRIVATE)
            val wantedMode = prefs.getString("dnd_auto_mode", null)
            if (!keep.connected && prefs.getBoolean("dnd_auto_restore", false) && wantedMode != null) {
                writeLog("DND", "retry connect mode=$wantedMode")
                control.background.setBackgroundMode(wantedMode)
            } else if (!keep.connected && keep.savedMode != null) {
                writeLog("DND", "retry connect mode=${keep.savedMode}")
                control.background.setBackgroundMode(keep.savedMode!!)
            }
            val shell = control.shell.startupSnapshot()
            if (shell.enabled && !shell.connected) {
                writeLog("SHIZUKU", "retry android shell connect")
                bind(control.shell)
            }
        } catch (error: Exception) {
            writeLog("DND", "resume retry failed safely: ${error.javaClass.simpleName}")
        }
    }

    /** First MainActivity resume only; the process-wide guard makes every later call a no-op. */
    fun runOnce(context: Context) {
        if (!started.compareAndSet(false, true)) return
        val app = context.applicationContext
        try {
            YoyoLog.init(app)
        } catch (_: Exception) {
            // Log.i still carries the lines when the file cannot be opened.
        }
        val control = try {
            PhoneControl.get(app)
        } catch (error: Exception) {
            YoyoLog.write("DND", "startup skipped: phone control unavailable (${error.javaClass.simpleName})")
            return
        }
        val host = object : StartupRecovery.Host {
            override fun facts(permissionRequested: Boolean): StartupRecoveryPolicy.Facts {
                val keep = control.background.startupKeep()
                val shizuku = control.background.startupShizuku()
                val shell = control.shell.startupSnapshot()
                return StartupRecoveryPolicy.Facts(
                    savedMode = keep.savedMode,
                    saved = keep.savedMode != null,
                    androidSupported = Build.VERSION.SDK_INT >= BackgroundPolicy.MIN_SDK,
                    phoneEnabled = PhoneControl.switchedOn(app),
                    dndConnected = keep.connected,
                    shizukuInstalled = shizuku.installed,
                    shizukuRunning = shizuku.running,
                    shizukuGranted = shizuku.granted,
                    shellEnabled = shell.enabled,
                    shellBackend = shell.backend,
                    shellConnected = shell.connected,
                    permissionRequested = permissionRequested,
                )
            }

            override fun requestPermission(onResult: (Boolean) -> Unit): Boolean =
                control.background.requestStartupShizukuPermission(onResult)

            override fun restoreDnd() = restore(control.background)
            override fun bindShell() = bind(control.shell)
        }
        try {
            StartupRecovery(host, ::writeLog).start()
        } catch (error: Exception) {
            writeLog("DND", "startup recovery crashed safely: ${error.javaClass.simpleName}: ${error.message}")
        }
    }

    private fun writeLog(section: String, message: String) {
        try {
            YoyoLog.write(section, message)
        } catch (_: Exception) {
            // Logging is best-effort; a full disk must not break recovery.
        }
    }

    /**
     * [BackgroundControl.restoreKeptChannel] is already asynchronous and de-duplicates an
     * in-flight restore; wait on its future here only to record the outcome.
     */
    private fun restore(background: BackgroundControl) {
        val future = try {
            background.restoreKeptChannel()
        } catch (error: Exception) {
            writeLog("DND", "restore request failed: ${error.javaClass.simpleName}: ${error.message}")
            return
        }
        if (future == null) {
            writeLog("DND", "restore not started (off, busy, or unsupported)")
            return
        }
        writeLog("DND", "restore requested")
        restoreWait.execute {
            try {
                val channel = future.get(RESTORE_WAIT_SECONDS, TimeUnit.SECONDS)
                writeLog("DND", if (channel?.alive() == true) "restore connected" else
                    "restore finished without a live channel")
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
            } catch (error: Exception) {
                writeLog("DND", "restore did not finish: ${error.javaClass.simpleName}")
            }
        }
    }

    /** A failed bind is retried a couple of times; a disabled or busy shell is left alone. */
    private fun bind(shell: AndroidShellController) {
        shellBind.execute {
            for (attempt in 1..SHELL_ATTEMPTS) {
                val result = try {
                    shell.connect()
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                    writeLog("SHIZUKU", "android shell bind interrupted")
                    return@execute
                } catch (error: Exception) {
                    mapOf("ok" to false, "errorCode" to error.javaClass.simpleName)
                }
                if (result["ok"] == true) {
                    writeLog("SHIZUKU", "android shell bound (attempt $attempt)")
                    return@execute
                }
                val code = result["errorCode"]?.toString() ?: "connectFailed"
                writeLog("SHIZUKU", "android shell bind attempt $attempt failed: $code")
                if (code in setOf("disabled", "cancelled", "busy", "adbNotPaired", "invalidArguments")) {
                    return@execute
                }
                if (attempt < SHELL_ATTEMPTS) {
                    try {
                        Thread.sleep(attempt * 1_000L)
                    } catch (_: InterruptedException) {
                        Thread.currentThread().interrupt()
                        return@execute
                    }
                }
            }
            writeLog("SHIZUKU", "android shell bind gave up after $SHELL_ATTEMPTS attempts")
        }
    }
}
