package io.github.ccch1mneyyy.dsh_app.phone.background

/** The persisted 不打扰 keep and whether its channel is already alive. */
internal data class DndStartupSnapshot(val savedMode: String?, val connected: Boolean)

/**
 * What a fresh App process should do about a previously saved 不打扰模式 selection and about
 * the ordinary Android shell's Shizuku link. Pure state and decisions: the Android side only
 * supplies facts and carries out the actions, so this is testable on a plain JVM.
 *
 * A saved 不打扰 selection is restored only when it was explicitly saved (prefs, not merely a
 * remembered UI mode), the phone switch is on, the OS is supported, and no live channel exists.
 * The Shizuku permission is asked at most once per process and is shared by both features.
 * A refused/unavailable Shizuku produces WAIT, never a request that cannot be shown.
 */
internal object StartupRecoveryPolicy {
    const val KEEP_OFF = "keepOff"
    const val UNSUPPORTED_ANDROID = "unsupportedAndroid"
    const val PHONE_DISABLED = "phoneDisabled"
    const val ALREADY_CONNECTED = "alreadyConnected"
    const val RESTORE = "restore"
    const val SHIZUKU_MISSING = "shizukuMissing"
    const val SHIZUKU_STOPPED = "shizukuStopped"
    const val PERMISSION_REQUIRED = "permissionRequired"
    const val PERMISSION_DENIED = "permissionDenied"
    const val SHELL_DISABLED = "shellDisabled"
    const val SHELL_ADB = "shellAdb"
    const val SHELL_BIND = "bind"
    const val FACTS_FAILED = "factsFailed"

    enum class Action { NONE, RESTORE, BIND, WAIT, REQUEST_PERMISSION }

    data class Facts(
        /** Mode persisted by an explicit keep; null when the person had it off. */
        val savedMode: String?,
        val saved: Boolean,
        val androidSupported: Boolean,
        val phoneEnabled: Boolean,
        val dndConnected: Boolean,
        val shizukuInstalled: Boolean,
        val shizukuRunning: Boolean,
        val shizukuGranted: Boolean,
        val shellEnabled: Boolean,
        val shellBackend: String?,
        val shellConnected: Boolean,
        /** Whether this process already asked for the permission (granted or denied). */
        val permissionRequested: Boolean,
    )

    data class Plan(
        val dnd: Action,
        val dndReason: String,
        val shell: Action,
        val shellReason: String,
        /** Ask for the one Shizuku permission both features can use. */
        val requestPermission: Boolean,
    ) {
        companion object {
            val FAILED = Plan(Action.WAIT, FACTS_FAILED, Action.WAIT, FACTS_FAILED, false)
        }
    }

    fun plan(facts: Facts): Plan {
        val dndMode = if (facts.saved) {
            facts.savedMode?.takeIf { it in PrivilegedKeepState.MODES && it != "off" }
        } else null
        val dndUsesShizuku = dndMode == "shizuku" || dndMode == "sui"

        val dndAction: Action
        val dndReason: String
        when {
            dndMode == null -> { dndAction = Action.NONE; dndReason = KEEP_OFF }
            !facts.androidSupported -> { dndAction = Action.NONE; dndReason = UNSUPPORTED_ANDROID }
            !facts.phoneEnabled -> { dndAction = Action.NONE; dndReason = PHONE_DISABLED }
            facts.dndConnected -> { dndAction = Action.NONE; dndReason = ALREADY_CONNECTED }
            !dndUsesShizuku -> { dndAction = Action.RESTORE; dndReason = RESTORE }
            !facts.shizukuInstalled -> { dndAction = Action.WAIT; dndReason = SHIZUKU_MISSING }
            !facts.shizukuRunning -> { dndAction = Action.WAIT; dndReason = SHIZUKU_STOPPED }
            !facts.shizukuGranted -> {
                dndAction = if (facts.permissionRequested) Action.WAIT else Action.REQUEST_PERMISSION
                dndReason = if (facts.permissionRequested) PERMISSION_DENIED else PERMISSION_REQUIRED
            }
            else -> { dndAction = Action.RESTORE; dndReason = RESTORE }
        }

        val shellBackend = facts.shellBackend?.takeIf { it == "shizuku" || it == "adb" }
        val shellAction: Action
        val shellReason: String
        when {
            !facts.shellEnabled -> { shellAction = Action.NONE; shellReason = SHELL_DISABLED }
            shellBackend != "shizuku" -> { shellAction = Action.NONE; shellReason = SHELL_ADB }
            !facts.phoneEnabled -> { shellAction = Action.NONE; shellReason = PHONE_DISABLED }
            facts.shellConnected -> { shellAction = Action.NONE; shellReason = ALREADY_CONNECTED }
            !facts.shizukuInstalled -> { shellAction = Action.WAIT; shellReason = SHIZUKU_MISSING }
            !facts.shizukuRunning -> { shellAction = Action.WAIT; shellReason = SHIZUKU_STOPPED }
            !facts.shizukuGranted -> {
                shellAction = if (facts.permissionRequested) Action.WAIT else Action.REQUEST_PERMISSION
                shellReason = if (facts.permissionRequested) PERMISSION_DENIED else PERMISSION_REQUIRED
            }
            else -> { shellAction = Action.BIND; shellReason = SHELL_BIND }
        }

        return Plan(
            dnd = dndAction,
            dndReason = dndReason,
            shell = shellAction,
            shellReason = shellReason,
            requestPermission = !facts.permissionRequested &&
                (dndAction == Action.REQUEST_PERMISSION || shellAction == Action.REQUEST_PERMISSION),
        )
    }
}
