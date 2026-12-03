package io.github.ccch1mneyyy.dsh_app.phone.background

import io.github.ccch1mneyyy.dsh_app.phone.background.StartupRecoveryPolicy.Action
import org.junit.Assert.*
import org.junit.Test

class StartupRecoveryTest {
    @Test fun startHasAnEffectOnlyOnce() {
        val host = FakeHost(facts())
        val recovery = StartupRecovery(host) { section, message -> host.logs += "$section:$message" }
        recovery.start()
        recovery.start()
        recovery.start()
        assertEquals(1, host.restoreCalls)
        assertEquals(0, host.bindCalls)
        assertEquals(0, host.permissionCalls)
    }

    @Test fun concurrentStartsStillRunTheRecoveryOnce() {
        val host = FakeHost(facts())
        val recovery = StartupRecovery(host) { section, message -> host.logs += "$section:$message" }
        val threads = (1..8).map { Thread({ recovery.start() }) }
        threads.forEach { it.start() }
        threads.forEach { it.join() }
        assertEquals(1, host.restoreCalls)
        assertEquals(0, host.permissionCalls)
    }

    @Test fun oneSharedRequestRetriesBothSelectionsAfterTheGrant() {
        val host = FakeHost(facts(shizukuGranted = false,
            shellEnabled = true, shellBackend = "shizuku"))
        val recovery = StartupRecovery(host) { section, message -> host.logs += "$section:$message" }

        recovery.start()
        assertEquals(1, host.permissionCalls)
        assertEquals(0, host.restoreCalls)
        assertEquals(0, host.bindCalls)

        host.facts = host.facts.copy(shizukuGranted = true)
        host.grant(true)
        assertEquals(1, host.restoreCalls)
        assertEquals(1, host.bindCalls)
        assertEquals(1, host.permissionCalls)

        // The same grant callback arriving again must not replay the work.
        host.grant(true)
        assertEquals(1, host.restoreCalls)
        assertEquals(1, host.bindCalls)
        assertEquals(1, host.permissionCalls)
    }

    @Test fun aDenialIsNotAskedAgainAndRestoresNothing() {
        val host = FakeHost(facts(shizukuGranted = false))
        val recovery = StartupRecovery(host) { section, message -> host.logs += "$section:$message" }

        recovery.start()
        assertEquals(1, host.permissionCalls)
        host.grant(false)
        assertEquals(0, host.restoreCalls)

        recovery.start()
        assertEquals(1, host.permissionCalls)
        assertEquals(0, host.restoreCalls)
        assertTrue(host.logs.any { "permission denied" in it })
    }

    @Test fun anAlreadyConnectedSelectionDoesNothing() {
        val host = FakeHost(facts(dndConnected = true, shellEnabled = true, shellBackend = "shizuku",
            shellConnected = true))
        StartupRecovery(host) { section, message -> host.logs += "$section:$message" }.start()
        assertEquals(0, host.restoreCalls)
        assertEquals(0, host.bindCalls)
        assertEquals(0, host.permissionCalls)
    }

    @Test fun anOffKeepDoesNotAskOrRestore() {
        val host = FakeHost(facts(savedMode = "off", saved = false, shizukuGranted = false))
        StartupRecovery(host) { section, message -> host.logs += "$section:$message" }.start()
        assertEquals(0, host.permissionCalls)
        assertEquals(0, host.restoreCalls)
        assertEquals(0, host.bindCalls)
    }

    @Test fun aFailedRestoreIsLoggedInsteadOfThrown() {
        val host = FakeHost(facts()).apply { restoreError = IllegalStateException("vdisplay refused") }
        val recovery = StartupRecovery(host) { section, message -> host.logs += "$section:$message" }
        recovery.start()
        assertEquals(1, host.restoreCalls)
        assertTrue(host.logs.any { "DND:restore failed" in it })
    }

    @Test fun aRequestThatCannotStartIsNotRetried() {
        val host = FakeHost(facts(shizukuGranted = false)).apply { requestResult = false }
        val recovery = StartupRecovery(host) { section, message -> host.logs += "$section:$message" }
        recovery.start()
        recovery.start()
        assertEquals(1, host.permissionCalls)
        assertEquals(0, host.restoreCalls)
        assertTrue(host.logs.any { "not started" in it })
    }

    @Test fun aGrantDoesNotRestoreKeepTwiceWhenItWasAlreadyStarted() {
        // root 不打扰恢复不需要权限; the shell's missing permission triggers the shared request.
        val host = FakeHost(facts(savedMode = "root", shizukuGranted = false,
            shellEnabled = true, shellBackend = "shizuku"))
        val recovery = StartupRecovery(host) { section, message -> host.logs += "$section:$message" }

        recovery.start()
        assertEquals(1, host.restoreCalls)
        assertEquals(1, host.permissionCalls)
        assertEquals(0, host.bindCalls)

        host.facts = host.facts.copy(shizukuGranted = true)
        host.grant(true)
        assertEquals(1, host.restoreCalls)
        assertEquals(1, host.bindCalls)
    }

    @Test fun aFactsFailureStillFinishesQuietly() {
        val host = FakeHost(facts()).apply { factsError = RuntimeException("binder died") }
        val recovery = StartupRecovery(host) { section, message -> host.logs += "$section:$message" }
        recovery.start()
        assertEquals(0, host.restoreCalls)
        assertEquals(0, host.permissionCalls)
        assertTrue(host.logs.any { "startup facts failed" in it })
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
        permissionRequested = false,
    )

    private class FakeHost(var facts: StartupRecoveryPolicy.Facts) : StartupRecovery.Host {
        var permissionCalls = 0
        var restoreCalls = 0
        var bindCalls = 0
        var requestResult = true
        var restoreError: RuntimeException? = null
        var factsError: RuntimeException? = null
        val logs = mutableListOf<String>()
        private var callback: ((Boolean) -> Unit)? = null

        override fun facts(permissionRequested: Boolean): StartupRecoveryPolicy.Facts {
            factsError?.let { throw it }
            return facts.copy(permissionRequested = permissionRequested)
        }

        override fun requestPermission(onResult: (Boolean) -> Unit): Boolean {
            permissionCalls++
            callback = onResult
            return requestResult
        }

        override fun restoreDnd() {
            restoreCalls++
            restoreError?.let { throw it }
        }

        override fun bindShell() {
            bindCalls++
        }

        fun grant(granted: Boolean) {
            callback?.invoke(granted)
        }
    }
}
