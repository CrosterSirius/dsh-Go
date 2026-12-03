package io.github.ccch1mneyyy.dsh_app.phone.background

import io.github.ccch1mneyyy.dsh_app.phone.background.StartupRecoveryPolicy.Action
import org.junit.Assert.*
import org.junit.Test

class StartupRecoveryPolicyTest {
    @Test fun offKeepDoesNotRestoreOrAsk() {
        val plan = StartupRecoveryPolicy.plan(facts(savedMode = "off", saved = false))
        assertEquals(Action.NONE, plan.dnd)
        assertEquals(StartupRecoveryPolicy.KEEP_OFF, plan.dndReason)
        assertFalse(plan.requestPermission)
    }

    @Test fun missingSavedFlagIsOffEvenWhenANameIsLeftOver() {
        val plan = StartupRecoveryPolicy.plan(facts(savedMode = "shizuku", saved = false))
        assertEquals(Action.NONE, plan.dnd)
        assertFalse(plan.requestPermission)
    }

    @Test fun savedKeepRestoresWhenShizukuIsAlreadyGranted() {
        val plan = StartupRecoveryPolicy.plan(facts())
        assertEquals(Action.RESTORE, plan.dnd)
        assertEquals(StartupRecoveryPolicy.RESTORE, plan.dndReason)
        assertFalse(plan.requestPermission)
    }

    @Test fun savedKeepAsksOnceWhenThePermissionWasReset() {
        val missing = StartupRecoveryPolicy.plan(facts(shizukuGranted = false))
        assertEquals(Action.REQUEST_PERMISSION, missing.dnd)
        assertEquals(StartupRecoveryPolicy.PERMISSION_REQUIRED, missing.dndReason)
        assertTrue(missing.requestPermission)

        val denied = StartupRecoveryPolicy.plan(facts(shizukuGranted = false, permissionRequested = true))
        assertEquals(Action.WAIT, denied.dnd)
        assertEquals(StartupRecoveryPolicy.PERMISSION_DENIED, denied.dndReason)
        assertFalse(denied.requestPermission)
    }

    @Test fun stoppedOrMissingShizukuWaitsWithoutAsking() {
        for ((installed, running, reason) in listOf(
            Triple(false, false, StartupRecoveryPolicy.SHIZUKU_MISSING),
            Triple(true, false, StartupRecoveryPolicy.SHIZUKU_STOPPED),
        )) {
            val plan = StartupRecoveryPolicy.plan(facts(
                shizukuInstalled = installed, shizukuRunning = running, shizukuGranted = false))
            assertEquals(Action.WAIT, plan.dnd)
            assertEquals(reason, plan.dndReason)
            assertFalse(plan.requestPermission)
        }
    }

    @Test fun aLiveChannelIsNotRestoredAgain() {
        val plan = StartupRecoveryPolicy.plan(facts(dndConnected = true))
        assertEquals(Action.NONE, plan.dnd)
        assertEquals(StartupRecoveryPolicy.ALREADY_CONNECTED, plan.dndReason)
        assertFalse(plan.requestPermission)
    }

    @Test fun phoneDisabledOrUnsupportedNeverRestores() {
        val disabled = StartupRecoveryPolicy.plan(facts(phoneEnabled = false))
        assertEquals(Action.NONE, disabled.dnd)
        assertEquals(StartupRecoveryPolicy.PHONE_DISABLED, disabled.dndReason)
        assertFalse(disabled.requestPermission)

        val unsupported = StartupRecoveryPolicy.plan(facts(androidSupported = false))
        assertEquals(Action.NONE, unsupported.dnd)
        assertEquals(StartupRecoveryPolicy.UNSUPPORTED_ANDROID, unsupported.dndReason)
        assertFalse(unsupported.requestPermission)
    }

    @Test fun rootAndAdbRestoreWithoutShizukuPermission() {
        for (mode in listOf("root", "adb")) {
            val plan = StartupRecoveryPolicy.plan(facts(savedMode = mode, shizukuGranted = false))
            assertEquals(mode, Action.RESTORE, plan.dnd)
            assertFalse(mode, plan.requestPermission)
        }
    }

    @Test fun shellBindsWhenEnabledGrantedAndBackendIsShizuku() {
        val plan = StartupRecoveryPolicy.plan(facts(savedMode = "off", saved = false,
            shellEnabled = true, shellBackend = "shizuku"))
        assertEquals(Action.NONE, plan.dnd)
        assertEquals(Action.BIND, plan.shell)
        assertEquals(StartupRecoveryPolicy.SHELL_BIND, plan.shellReason)
        assertFalse(plan.requestPermission)
    }

    @Test fun shellDoesNotBindWhenDisabledOrOnAdb() {
        val disabled = StartupRecoveryPolicy.plan(facts(savedMode = "off", saved = false,
            shellEnabled = false, shellBackend = "shizuku"))
        assertEquals(Action.NONE, disabled.shell)
        assertEquals(StartupRecoveryPolicy.SHELL_DISABLED, disabled.shellReason)

        val adb = StartupRecoveryPolicy.plan(facts(savedMode = "off", saved = false,
            shellEnabled = true, shellBackend = "adb"))
        assertEquals(Action.NONE, adb.shell)
        assertEquals(StartupRecoveryPolicy.SHELL_ADB, adb.shellReason)
        assertFalse(adb.requestPermission)
    }

    @Test fun shellAndKeepShareOnePermissionRequest() {
        val plan = StartupRecoveryPolicy.plan(facts(shizukuGranted = false,
            shellEnabled = true, shellBackend = "shizuku"))
        assertEquals(Action.REQUEST_PERMISSION, plan.dnd)
        assertEquals(Action.REQUEST_PERMISSION, plan.shell)
        assertTrue(plan.requestPermission)

        val alreadyAsked = StartupRecoveryPolicy.plan(facts(shizukuGranted = false,
            shellEnabled = true, shellBackend = "shizuku", permissionRequested = true))
        assertFalse(alreadyAsked.requestPermission)
        assertEquals(Action.WAIT, alreadyAsked.dnd)
        assertEquals(Action.WAIT, alreadyAsked.shell)
    }

    @Test fun aConnectedShellIsNotBoundAgain() {
        val plan = StartupRecoveryPolicy.plan(facts(savedMode = "off", saved = false,
            shellEnabled = true, shellBackend = "shizuku", shellConnected = true))
        assertEquals(Action.NONE, plan.shell)
        assertEquals(StartupRecoveryPolicy.ALREADY_CONNECTED, plan.shellReason)
    }

    @Test fun shellRespectsThePhoneMasterSwitch() {
        val plan = StartupRecoveryPolicy.plan(facts(savedMode = "off", saved = false,
            phoneEnabled = false, shellEnabled = true, shellBackend = "shizuku"))
        assertEquals(Action.NONE, plan.shell)
        assertEquals(StartupRecoveryPolicy.PHONE_DISABLED, plan.shellReason)
        assertFalse(plan.requestPermission)
    }

    private fun facts(
        savedMode: String? = "shizuku",
        saved: Boolean = savedMode != null,
        androidSupported: Boolean = true,
        phoneEnabled: Boolean = true,
        dndConnected: Boolean = false,
        shizukuInstalled: Boolean = true,
        shizukuRunning: Boolean = true,
        shizukuGranted: Boolean = true,
        shellEnabled: Boolean = false,
        shellBackend: String? = "shizuku",
        shellConnected: Boolean = false,
        permissionRequested: Boolean = false,
    ) = StartupRecoveryPolicy.Facts(
        savedMode = savedMode,
        saved = saved,
        androidSupported = androidSupported,
        phoneEnabled = phoneEnabled,
        dndConnected = dndConnected,
        shizukuInstalled = shizukuInstalled,
        shizukuRunning = shizukuRunning,
        shizukuGranted = shizukuGranted,
        shellEnabled = shellEnabled,
        shellBackend = shellBackend,
        shellConnected = shellConnected,
        permissionRequested = permissionRequested,
    )
}
