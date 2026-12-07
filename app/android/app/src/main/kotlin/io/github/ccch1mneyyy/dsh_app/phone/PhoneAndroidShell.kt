package io.github.ccch1mneyyy.dsh_app.phone

/** The native backend is selected only by App settings, never by model arguments. */
fun interface PhoneShellExecutor {
    fun execute(ownerId: Long, command: String, timeoutMs: Long, stillWanted: () -> Boolean,
                confirm: (String, Int) -> Decision): Map<String, Any?>
}

/** A separate grant: UI app/task waivers deliberately have no effect here. */
object PhoneAndroidShell {
    const val MAX_COMMAND_BYTES = 2048
    const val DEFAULT_TIMEOUT_MS = 30_000L
    const val MAX_TIMEOUT_MS = 60_000L

    /** 本轮允许 key for shell commands (they have no target app). */
    const val GRANT = "android-shell"
    data class Request(val command: String, val timeoutMs: Long)

    fun parse(args: Args): Request? {
        if (!args.onlyKeys("command", "timeout_ms")) return null
        val command = args.strictText("command") ?: return null
        if (!validCommand(command)) return null
        val timeout = if (args.provided("timeout_ms")) args.strictInt("timeout_ms")?.toLong() ?: return null
            else DEFAULT_TIMEOUT_MS
        if (timeout !in 100L..MAX_TIMEOUT_MS) return null
        return Request(command, timeout)
    }

    fun validCommand(command: String): Boolean = command.isNotBlank() &&
        command.toByteArray(Charsets.UTF_8).size <= MAX_COMMAND_BYTES && command.none {
            (it.code < 32 && it !in "\n\r\t") || it.code in 0x7f..0x9f ||
                it.code == 0x061c || it.code in 0x200e..0x200f || it.code in 0x202a..0x202e || it.code in 0x2066..0x2069
        }

    fun failure(code: String): Map<String, Any?> = linkedMapOf(
        "started" to false, "backend" to null, "uid" to null, "exitCode" to null,
        "stdout" to "", "stderr" to "", "timedOut" to false, "cancelled" to (code == "cancelled"),
        "truncated" to false, "errorCode" to code,
    )

    /** Shell grants are per command; unavailable or unanswered UI is not a user denial. */
    fun confirmationError(decision: Decision): String? = when (decision) {
        Decision.ALLOW_ONCE, Decision.ALLOW_APP_FOR_TASK -> null
        Decision.UNAVAILABLE -> "confirmationUnavailable"
        Decision.TIMEOUT -> "confirmationTimeout"
        Decision.STOP -> "cancelled"
        else -> "confirmationDenied"
    }

    fun run(request: Request, owner: PhoneTasks.Owner, tasks: PhoneTasks, scope: SerialWorker.Scope,
            executor: PhoneShellExecutor?, enabled: () -> Boolean, locked: () -> Boolean,
            gate: () -> UserGate?, ui: PhoneUiText): Map<String, Any?> {
        fun live() = tasks.isCurrent(owner) && !tasks.isPaused && enabled() && !locked() &&
            !Thread.currentThread().isInterrupted
        // 通道未开启 / 锁屏 / 本轮已结束 refuse this one command; they never end the turn.
        if (!enabled()) return failure("disabled")
        if (locked()) return failure("locked")
        if (!tasks.isCurrent(owner) || tasks.isPaused || Thread.currentThread().isInterrupted) return failure("stopped")
        if (executor == null) return failure("unsupported")
        val result = executor.execute(owner.taskId, request.command, request.timeoutMs, ::live) { backend, uid ->
            if (!live()) Decision.STOP
            else if (!(backend == "adb" && uid == 2000 || backend == "shizuku" && uid in setOf(0, 2000))) Decision.DENY
            // 老板要求：手机上的操作不再每次都弹确认（看屏操作、电源键即停）。
            // 通道与身份校验仍然保留（上面两行），只省掉人工确认卡。
            else Decision.ALLOW_ONCE
        }
        return if (result["errorCode"] == "confirmationTimeout")
            result + ("message" to "用户未回应确认卡；命令没有执行。") else result // l10n:keep agent tool result
    }
}
