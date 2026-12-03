package io.github.ccch1mneyyy.dsh_app.phone.background

import io.github.ccch1mneyyy.dsh_app.phone.background.StartupRecoveryPolicy.Action

/**
 * Runs one process-start recovery. No Android imports: [Host] supplies the observed state and
 * performs the effects. The recovery itself guarantees:
 * - [start] has an effect once; later calls are no-ops;
 * - a saved 不打扰 channel is restored at most once, even when a permission grant re-plans;
 * - the Android shell is bound at most once (its own host may retry a failed bind);
 * - the Shizuku permission is requested at most once per process, and a denial is not re-asked.
 */
internal class StartupRecovery(
    private val host: Host,
    private val log: (section: String, message: String) -> Unit = { _, _ -> },
) {
    interface Host {
        fun facts(permissionRequested: Boolean): StartupRecoveryPolicy.Facts
        /** Ask for Shizuku once and report the person's allow/deny decision. */
        fun requestPermission(onResult: (Boolean) -> Unit): Boolean
        fun restoreDnd()
        fun bindShell()
    }

    private val guard = Any()
    private var started = false
    private var permissionRequested = false
    private var dndRestoreIssued = false
    private var shellBindIssued = false

    fun start() {
        synchronized(guard) {
            if (started) return
            started = true
        }
        val plan = planNow()
        logPlan(plan)
        execute(plan)
    }

    private fun planNow(): StartupRecoveryPolicy.Plan = try {
        StartupRecoveryPolicy.plan(host.facts(permissionRequested))
    } catch (error: Exception) {
        log("DND", "startup facts failed: ${error.javaClass.simpleName}: ${error.message}")
        StartupRecoveryPolicy.Plan.FAILED
    }

    private fun logPlan(plan: StartupRecoveryPolicy.Plan) {
        log("DND", "startup decision: ${plan.dnd} (${plan.dndReason})")
        log("SHIZUKU", "startup decision: shell=${plan.shell} (${plan.shellReason})")
    }

    private fun execute(plan: StartupRecoveryPolicy.Plan) {
        if (plan.dnd == Action.RESTORE) restoreDndOnce()
        if (plan.shell == Action.BIND) bindShellOnce()
        if (!plan.requestPermission) return
        synchronized(guard) {
            if (permissionRequested) return
            permissionRequested = true
        }
        log("SHIZUKU", "requesting the shared Shizuku permission once")
        val asked = try {
            host.requestPermission(::onPermissionResult)
        } catch (error: Exception) {
            // A permission dialog that could not be shown must not take the App down.
            log("SHIZUKU", "permission request failed: ${error.javaClass.simpleName}: ${error.message}")
            false
        }
        if (!asked) log("SHIZUKU", "permission request was not started; no automatic retry")
    }

    private fun onPermissionResult(granted: Boolean) {
        if (!granted) {
            log("SHIZUKU", "permission denied; not asking again in this process")
            return
        }
        log("SHIZUKU", "permission granted; retrying the saved selections")
        val plan = planNow()
        logPlan(plan)
        execute(plan)
    }

    private fun restoreDndOnce() {
        synchronized(guard) {
            if (dndRestoreIssued) return
            dndRestoreIssued = true
        }
        try {
            host.restoreDnd()
        } catch (error: Exception) {
            log("DND", "restore failed: ${error.javaClass.simpleName}: ${error.message}")
        }
    }

    private fun bindShellOnce() {
        synchronized(guard) {
            if (shellBindIssued) return
            shellBindIssued = true
        }
        try {
            host.bindShell()
        } catch (error: Exception) {
            log("SHIZUKU", "android shell bind failed: ${error.javaClass.simpleName}: ${error.message}")
        }
    }
}
