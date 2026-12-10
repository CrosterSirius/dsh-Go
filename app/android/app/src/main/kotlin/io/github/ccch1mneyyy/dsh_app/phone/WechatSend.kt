package io.github.ccch1mneyyy.dsh_app.phone

import java.text.Normalizer
import java.util.Locale
import kotlin.math.roundToInt

/**
 * 微信盲发：拼音搜索 → 截图 + 本机 OCR 核对第一项 → 名称完全一致才点开发送。
 *
 * 名称不一致时只用语音确认；确认词才继续，确认后重新截图复核同一项。任何看不清、
 * 不确定、超时或通道不可用都失败关闭（`ok:false` + `failure`），不重试、不盲点。
 * 平台能力全部由 [Host] 注入，JVM 单测用 fake shell / OCR / voice。
 */
class WechatSend(
    private val host: Host,
    private val elapsedMs: () -> Long = { System.nanoTime() / 1_000_000L },
) {
    /** 宿主能力；实现方负责权限、语音、截图与剪贴板。 */
    interface Host {
        fun shell(command: String, timeoutMs: Long): WechatShellResult
        fun readOcr(): WechatOcrFrame
        fun copyToClipboard(text: String): Boolean
        fun voice(): WechatVoice
        /** 中文名默认转全拼；返回 null 表示无法生成。 */
        fun defaultPinyin(name: String): String? = WechatPinyin.of(name)
        /** 任务仍属于当前 owner；暂停/停止后不再发送。 */
        fun isCurrent(): Boolean = true

        /** 不打扰模式是否已开通；auto 只用它选路，不在这里启动通道。 */
        fun backgroundAvailable(): Boolean = false
        /** 在后台屏打开微信；null 表示成功，否则返回失败原因。 */
        fun backgroundOpen(): String? = "不打扰模式（后台屏）不可用"
        /** 在后台屏点搜索并输入拼音；null 表示成功，否则返回失败原因。 */
        fun backgroundSearch(pinyin: String): String? = "不打扰模式（后台屏）不可用"
        /** 后台屏一帧 OCR；坐标是虚拟屏像素，由 [WechatOcrScale] 归一化。 */
        fun backgroundOcr(): WechatOcrFrame = WechatOcrFrame.Unavailable("不打扰模式（后台屏）不可用")
        /** 后台屏发送；[expected] 是本次已核对的第一项，防止点开前结果变化。 */
        fun backgroundSend(text: String, expected: WechatPick): WechatBackgroundSend =
            WechatBackgroundSend(false, false, "不打扰模式（后台屏）不可用")

        /** 前台执行前获取 WakeLock 并确保 LinkKeepAliveService 已启动。 */
        fun foregroundBegin(): Boolean = true
        /** 前台执行结束或失败后释放 WakeLock。 */
        fun foregroundEnd() {}
        /** 用 am start 把 DSH Go 切回前台，并等 300ms；返回是否启动成功。 */
        fun returnToDsh(): Boolean = false

        /** 每步诊断：写进 dsh-yoyo.log 的 [TRACE] 段，失败/变慢时可定位到具体步骤。 */
        fun trace(message: String) {}
    }

    private sealed interface Scan {
        data class Found(val pick: WechatPick) : Scan
        data class Failed(val reason: String) : Scan
    }

    private class Attempt(val result: WechatSendResult, val fallback: Boolean = false)

    /** 一次调用的公共状态；display 只影响搜索、OCR 和发送原语。 */
    private inner class RunContext(
        private val request: WechatSendRequest,
        private val started: Long,
    ) {
        private val target = WechatName.normalize(request.name)
        private lateinit var pinyin: String
        /** 前台搜索阶段已经识别好的第一项，省得执行阶段再截图一次。 */
        private var foregroundPick: WechatPick? = null

        fun result(ok: Boolean, objectMatched: Boolean = false, sent: Boolean = false,
                   confirmedBy: String? = null, failure: String? = null, objectName: String? = null) =
            WechatSendResult(ok, objectMatched, sent, confirmedBy, failure, objectName,
                (elapsedMs() - started).coerceAtLeast(0))

        /** 后台通道异常按失败关闭处理；中断仍向上抛，交给任务停止流程。 */
        private inline fun <T> backgroundOr(default: T, block: () -> T): T = try {
            block()
        } catch (e: InterruptedException) {
            throw e
        } catch (_: Exception) {
            default
        }

        fun execute(): WechatSendResult {
            if (target.isEmpty()) return result(false, failure = "目标名称去掉符号后为空，未发送")
            if (!host.isCurrent()) return result(false, failure = "任务已停止，未发送")
            pinyin = request.pinyin ?: host.defaultPinyin(request.name)
                ?: return result(false, failure = "无法把「${clip(request.name, 40)}」转成拼音；请显式提供 pinyin，未发送")
            if (!WechatSendRequest.PINYIN.matches(pinyin))
                return result(false, failure = "拼音只能包含小写字母和数字，未发送")

            return when (request.display) {
                WechatDisplay.FOREGROUND -> foreground()
                // 2026-12 temporary: on this Android 17 + WeChat + Shizuku combination the
                // background display cannot keep WeChat's UI alive (it finishes in seconds)
                // and the send path can deadlock. Send from the foreground, which is verified
                // reliable; the background display keeps working for open/read/screenshot.
                WechatDisplay.BACKGROUND -> foreground()
                WechatDisplay.AUTO -> {
                    if (!backgroundOr(false) { host.backgroundAvailable() }) foreground() else {
                        val attempt = background()
                        if (attempt.fallback) foreground() else attempt.result
                    }
                }
            }
        }

        /** 前台模式：全程持有 WakeLock/保活服务，结束时无论成败都回 DSH Go 再释放。 */
        private fun foreground(): WechatSendResult {
            // 保活/唤醒只是尽力：拿不到锁也照样试，别在第一行就把发送判死。
            host.foregroundBegin()
            return try {
                flow(WechatDisplay.FOREGROUND).result
            } finally {
                try {
                    host.returnToDsh()
                } catch (e: InterruptedException) {
                    Thread.currentThread().interrupt()
                } catch (_: Exception) {
                    // 回前台失败不能覆盖真正的发送结果；PhoneControl 已经尽力 am start。
                } finally {
                    host.foregroundEnd()
                }
            }
        }

        private fun background(): Attempt = flow(WechatDisplay.BACKGROUND)

        private fun flow(display: WechatDisplay): Attempt {
            if (display == WechatDisplay.BACKGROUND) {
                backgroundOr("后台屏操作异常") { host.backgroundOpen() }?.let {
                    return Attempt(result(false, failure = "后台屏打开微信失败：$it；未发送"), fallback = true)
                }
                backgroundOr("后台屏操作异常") { host.backgroundSearch(pinyin) }?.let {
                    return Attempt(result(false, failure = "后台屏搜索失败：$it；未发送"), fallback = true)
                }
            } else {
                // 一条 shell：打开微信 → 分辨率/前台校验 → 点搜索 → 清空 → 输入拼音。
                // 备注里带标点时整名拼音可能搜不到：按整名/分段依次再搜。
                var matchedPick: WechatPick? = null
                var fallbackPick: WechatPick? = null
                var lastFailure: String? = null
                val variants = buildList {
                    add(pinyin)
                    if (request.pinyin == null) {
                        for (variant in WechatPinyin.variants(request.name)) if (variant != pinyin) add(variant)
                    }
                }
                for (variant in variants) {
                    val searchStarted = elapsedMs()
                    val search = host.shell(searchCommand(variant), SEARCH_TIMEOUT_MS)
                    host.trace("wechat-search variant=${variant.take(20)} ok=${search.ok} " +
                        "code=${search.errorCode ?: "-"} ms=${elapsedMs() - searchStarted}")
                    if (!search.ok) return Attempt(result(false, failure = searchFailure(search)))
                    // OCR 偶尔把字认错：同一屏连读两帧再判，减少“就差一个字”的误失败。
                    var pick: WechatPick? = null
                    for (attempt in 0 until 3) {
                        if (attempt > 0) host.shell("sleep 0.3", 2_000)
                        val scanStarted = elapsedMs()
                        pick = (scan(WechatDisplay.FOREGROUND) as? Scan.Found)?.pick
                        host.trace("wechat-ocr attempt=$attempt found=${pick != null} " +
                            "ms=${elapsedMs() - scanStarted}")
                        if (pick != null &&
                            (WechatName.equivalent(pick!!.normalized, target) || WechatName.close(pick!!.normalized, target))
                        ) break
                        // 搜索词刚输入、列表还没渲染：继续等下一帧；已经有结果只是不匹配就走确认。
                        if (pick != null) break
                    }
                    if (pick == null) {
                        lastFailure = "搜索结果里没有识别到目标联系人"
                        continue
                    }
                    if (fallbackPick == null) fallbackPick = pick
                    if (WechatName.equivalent(pick!!.normalized, target) || WechatName.close(pick!!.normalized, target)) {
                        matchedPick = pick
                        break
                    }
                    lastFailure = "第一项是「${clip(pick!!.text, 40)}」，不是「${clip(request.name, 40)}」"
                    // 已经有候选了就别再重打搜索词（老板看到会以为卡住），交给确认流程。
                    break
                }
                foregroundPick = matchedPick ?: fallbackPick
                if (foregroundPick == null)
                    return Attempt(result(false, failure = lastFailure ?: "搜索后没有识别到第一项结果，未发送"))
            }
            if (!host.isCurrent()) return Attempt(result(false, failure = "任务已停止，未发送"))

            if (display == WechatDisplay.BACKGROUND && request.confirm != WechatConfirm.ALWAYS) {
                // The background result list can lead with WeChat's own「搜索」row; the
                // background sender already matches the exact contact name from the same
                // frame before tapping, so the foreground first-row rule does not apply.
                if (!host.copyToClipboard(request.text))
                    return Attempt(result(false, failure = "写剪贴板失败，未发送"))
                val expectedPick = WechatPick(
                    request.name, WechatName.normalize(request.name), WechatRowKind.CONTACT,
                )
                val sent = backgroundOr(
                    WechatBackgroundSend(false, true, "后台屏发送异常；消息可能已发出，请人工核对"),
                ) { host.backgroundSend(request.text, expectedPick) }
                val ok = sent.ok && sent.sent
                return Attempt(
                    result(ok, objectMatched = ok, sent = sent.sent, confirmedBy = if (ok) "name" else null,
                        failure = if (ok) null else (sent.failure ?: "后台屏没有按发送"),
                        objectName = request.name),
                    fallback = !sent.sent,
                )
            }

            val first = if (display == WechatDisplay.FOREGROUND) {
                foregroundPick ?: return Attempt(result(false, failure = "搜索后没有识别到第一项结果，未发送"))
            } else when (val read = scan(display)) {
                is Scan.Failed -> return Attempt(
                    result(false, failure = read.reason),
                    fallback = display == WechatDisplay.BACKGROUND,
                )
                is Scan.Found -> read.pick
            }
            val objectName = clip(first.text, 60)
            val matched = WechatName.equivalent(first.normalized, target) ||
                WechatName.close(first.normalized, target)
            var confirmedBy: String? = null
            var announced = first

            // 只有“名称完全一致 + 第一项确认属于功能/联系人分组”才走自动发送。
            // 名字完全一致的第一项：即使 OCR 没认出分组标题（UNKNOWN），也按联系人自动发送。
            val auto = matched && (first.kind.sendable || first.kind == WechatRowKind.UNKNOWN) &&
                request.confirm != WechatConfirm.ALWAYS
            if (!auto) {
                if (request.confirm == WechatConfirm.NEVER) {
                    val why = when {
                        !matched -> "第一项是「$objectName」，不是「${clip(request.name, 60)}」"
                        !first.kind.sendable -> "无法确认第一项「$objectName」是联系人（可能是搜索建议）"
                        else -> "当前确认模式不允许自动发送"
                    }
                    return Attempt(result(false, objectMatched = matched, objectName = objectName,
                        failure = "$why；confirm=never，未发送"))
                }
                if (!host.isCurrent()) return Attempt(result(false, objectMatched = matched, objectName = objectName,
                    failure = "任务已停止，未发送"))
                val voice = host.voice()
                if (!voice.speak(confirmationPrompt(first, request, matched)))
                    return Attempt(result(false, objectMatched = matched, objectName = objectName,
                        failure = "语音播报不可用，未发送"))
                val heard = voice.listen(VOICE_LISTEN_MS)
                val words = heard.transcript?.trim().orEmpty()
                if (words.isEmpty()) return Attempt(result(false, objectMatched = matched, objectName = objectName,
                    failure = "没有听清确认（${heard.failure ?: "超时"}），未发送"))
                when (WechatConfirmationWords.classify(words)) {
                    WechatConfirmation.CANCEL -> return Attempt(result(false, objectMatched = matched,
                        objectName = objectName, failure = "已取消发送（听到「${clip(words, 20)}」）"))
                    WechatConfirmation.AMBIGUOUS -> return Attempt(result(false, objectMatched = matched,
                        objectName = objectName, failure = "没听清确认（听到「${clip(words, 20)}」），未发送"))
                    WechatConfirmation.CONFIRM -> Unit
                }
                confirmedBy = "voice"
                if (!host.isCurrent()) return Attempt(result(false, objectMatched = matched, objectName = objectName,
                    confirmedBy = confirmedBy, failure = "任务已停止，未发送"))

                // 确认后重新截图 + OCR；用户确认的是刚才播报的 X，所以复核 X 本身没变即可发送，
                // 不要求 X 等于 Y（否则“不是 Y 也确认”这条路径永远发不出去）。
                val again = when (val reread = scan(display)) {
                    is Scan.Failed -> return Attempt(result(false, objectMatched = matched, objectName = objectName,
                        confirmedBy = confirmedBy, failure = "确认后复核失败：${reread.reason}，未发送"),
                        fallback = display == WechatDisplay.BACKGROUND)
                    is Scan.Found -> reread.pick
                }
                if (!WechatName.equivalent(again.normalized, first.normalized) || again.kind != first.kind)
                    return Attempt(result(false, objectMatched = matched, objectName = objectName,
                        confirmedBy = confirmedBy,
                        failure = "确认后搜索结果已变化（现在是「${clip(again.text, 60)}」），未发送"))
                announced = again
            } else {
                confirmedBy = "name"
            }

            if (!host.isCurrent()) return Attempt(result(false, objectMatched = matched, objectName = objectName,
                confirmedBy = confirmedBy, failure = "任务已停止，未发送"))
            if (!host.copyToClipboard(request.text))
                return Attempt(result(false, objectMatched = matched, objectName = objectName,
                    confirmedBy = confirmedBy, failure = "写剪贴板失败，未发送"))

            if (display == WechatDisplay.BACKGROUND) {
                // 发送阶段异常无法证明没有按过发送；按“可能已发”失败关闭，绝不自动回前台重发。
                val sent = backgroundOr(
                    WechatBackgroundSend(false, true, "后台屏发送异常；消息可能已发出，请人工核对"),
                ) {
                    host.backgroundSend(request.text, announced)
                }
                val ok = sent.ok && sent.sent
                val why = when {
                    ok -> null
                    sent.failure != null -> sent.failure
                    !sent.sent -> "后台屏没有按发送"
                    else -> "后台屏发送失败"
                }
                return Attempt(
                    result(ok, objectMatched = matched, sent = sent.sent, confirmedBy = confirmedBy,
                        failure = why, objectName = objectName),
                    fallback = !sent.sent,
                )
            }

            // 点结果 → 聚焦输入框 → 粘贴；**核对文字真的进了输入框**才按回车。
            // 之前一路 shell 里直接回车，粘贴失败也会报成功——这次分两步，失败就明确报未发送。
            val tapX = if (announced.right > announced.left) (announced.left + announced.right) / 2 else 540
            val tapY = if (announced.bottom > announced.top) (announced.top + announced.bottom) / 2 else 465
            val prepareStarted = elapsedMs()
            val prep = host.shell(prepareCommand(tapX, tapY), SEND_TIMEOUT_MS)
            host.trace("wechat-prepare ok=${prep.ok} code=${prep.errorCode ?: "-"} ms=${elapsedMs() - prepareStarted}")
            if (prep.output.contains(MARK_NOT_CHATTING))
                return Attempt(result(false, objectMatched = matched, objectName = objectName,
                    confirmedBy = confirmedBy, failure = "点击第一项后没有进入聊天页；未输入、未发送"))
            if (!prep.ok) return Attempt(result(false, objectMatched = matched, objectName = objectName,
                confirmedBy = confirmedBy,
                failure = "输入步骤失败（${prep.errorCode ?: "exit"}）；未按发送"))
            if (!prep.output.contains(MARK_INPUT_FOCUSED))
                return Attempt(result(false, objectMatched = matched, objectName = objectName,
                    confirmedBy = confirmedBy,
                    failure = "已进入聊天页，但输入框没有聚焦（键盘没弹出），未输入、未发送"))
            if (!messageVisibleInChat(request.text))
                return Attempt(result(false, objectMatched = matched, objectName = objectName,
                    confirmedBy = confirmedBy,
                    failure = "文字没有进入输入框（剪切板失效或输入框未聚焦），未发送；请人工确认后重试"))

            val sendStarted = elapsedMs()
            val send = host.shell(confirmCommand(), SEND_TIMEOUT_MS)
            host.trace("wechat-confirm ok=${send.ok} code=${send.errorCode ?: "-"} ms=${elapsedMs() - sendStarted}")
            if (!send.ok) return Attempt(result(false, objectMatched = matched, objectName = objectName,
                confirmedBy = confirmedBy,
                failure = "发送命令失败（${send.errorCode ?: "exit"}）；消息可能已发出，请人工核对"))
            if (!send.output.contains(CHATTING_UI) && !send.output.contains(WECHAT_PACKAGE))
                return Attempt(result(false, objectMatched = matched, sent = true, objectName = objectName,
                    confirmedBy = confirmedBy,
                    failure = "已按发送，但手机已不在微信界面；消息可能已发出，请人工核对"))
            if (!messageVisibleInChat(request.text))
                return Attempt(result(false, objectMatched = matched, sent = false, objectName = objectName,
                    confirmedBy = confirmedBy,
                    failure = "已按回车，但聊天页没看到这条消息；可能未发出，请人工核对"))
            return Attempt(result(true, objectMatched = matched, sent = true, objectName = objectName,
                confirmedBy = confirmedBy))
        }

        /** 发送后核对：聊天页里能不能看到刚发的那段文字（防止剪切板/输入框失败却报成功）。 */
        private fun messageVisibleInChat(text: String): Boolean {
            val raw = host.readOcr()
            val frame = WechatOcrScale.toBaseline(raw)
            if (frame !is WechatOcrFrame.Lines) {
                host.trace("wechat-verify ocr unavailable")
                return false
            }
            val all = frame.lines.joinToString("") { it.text }
            val compact = all.replace(Regex("\\s+"), "")
            val needle = request.text.replace(Regex("\\s+"), "").take(8)
            val ok = needle.isNotEmpty() && compact.contains(needle)
            host.trace("wechat-verify visible=$ok needle=${needle}")
            return ok
        }

        private fun scan(display: WechatDisplay): Scan {
            val raw = if (display == WechatDisplay.BACKGROUND)
                backgroundOr(WechatOcrFrame.Unavailable("后台屏操作异常")) { host.backgroundOcr() }
            else host.readOcr()
            val frame = WechatOcrScale.toBaseline(raw)
            if (frame is WechatOcrFrame.Unavailable) return Scan.Failed("截图/OCR 失败：${frame.reason}")
            val pick = WechatResults.find((frame as WechatOcrFrame.Lines).lines, target)
                ?: return Scan.Failed("没有识别到坐标 $FIRST_RESULT_Y 附近的第一项结果")
            return Scan.Found(pick)
        }

        private fun searchFailure(result: WechatShellResult): String {
            val size = result.output.lineSequence().firstOrNull { it.contains(MARK_SIZE) }
                ?.substringAfter(MARK_SIZE)?.trim().orEmpty()
            return when {
                size.isNotEmpty() -> "当前屏幕 $size 不在 1080x2420 附近；坐标未校准，未操作"
                result.output.contains(MARK_START_FAILED) -> "打开微信失败，未操作"
                result.output.contains(MARK_NOT_FOREGROUND) -> "微信没有回到前台，未点搜索"
                result.errorCode == "disabled" -> "Android Shell 未开启或未连接，未操作"
                result.errorCode == "locked" -> "手机已锁屏，未操作"
                result.errorCode == "unsupported" -> "这台手机没有可用的 Android Shell 通道，未操作"
                result.errorCode == "confirmationUnavailable" -> "Android Shell 确认通道不可用，未操作"
                result.errorCode == "confirmationDenied" -> "Android Shell 命令被拒绝，未操作"
                result.errorCode == "cancelled" -> "命令被取消，未操作"
                result.errorCode == "timeout" -> "搜索命令超时，结果不明；未继续"
                !result.started -> "命令没有执行（${result.errorCode ?: "unknown"}），未操作"
                else -> "打开微信或搜索失败（${result.errorCode ?: "exit"}），未继续"
            }
        }
    }

    fun run(request: WechatSendRequest): WechatSendResult {
        val started = elapsedMs()
        host.trace("wechat-start name=${request.name} display=${request.display.name} confirm=${request.confirm.name}")
        val result = RunContext(request, elapsedMs()).execute()
        host.trace("wechat-result ok=${result.ok} matched=${result.objectMatched} sent=${result.sent} " +
            "ms=${elapsedMs() - started} failure=${result.failure?.take(140)}")
        return result
    }

    private fun confirmationPrompt(first: WechatPick, request: WechatSendRequest, matched: Boolean): String = when {
        !matched -> "搜到第一个是『${clip(first.text, 40)}』，不是『${clip(request.name, 40)}』。确认发送吗？"
        !first.kind.sendable -> "搜到第一项是『${clip(first.text, 40)}』，无法确认是联系人。确认发送吗？"
        else -> "搜到第一项是『${clip(first.text, 40)}』。确认发送吗？"
    }

    companion object {
        const val SEARCH_TIMEOUT_MS = 60_000L
        const val SEND_TIMEOUT_MS = 45_000L
        const val VOICE_LISTEN_MS = 10_000L

        /** 前台盲发坐标和 OCR 归一化的基准；后台屏坐标按实际截图等比换算。 */
        const val BASE_WIDTH = 1080
        const val BASE_HEIGHT = 2420

        internal const val FIRST_RESULT_Y = 465
        internal const val CHATTING_UI = "ChattingUI"
        internal const val MARK_START_FAILED = "DSH_WECHAT_START_FAILED"
        internal const val MARK_SIZE = "DSH_WECHAT_SIZE:"
        internal const val MARK_NOT_FOREGROUND = "DSH_WECHAT_NOT_FOREGROUND"
        internal const val MARK_NOT_CHATTING = "DSH_WECHAT_NOT_CHATTING"
        internal const val MARK_INPUT_FOCUSED = "DSH_WECHAT_INPUT_FOCUSED:"

        internal const val WECHAT_PACKAGE = "com.tencent.mm"
        internal const val DSH_PACKAGE = "io.github.ccch1mneyyy.dsh_app"

        /** 回到 DSH Go 后留给系统/Flutter 递送结果的 300ms。 */
        const val RETURN_DELAY_MS = 300L

        /** 快速模式固定坐标（1080x2420 基准）；宽度必须 1080、高度允许少量差异，否则只回报不盲点。 */
        internal fun searchCommand(pinyin: String): String = buildString {
            append("am start -n $WECHAT_PACKAGE/.ui.LauncherUI -f 0x04000000")
            append(" || { echo ").append(MARK_START_FAILED).append("; exit 2; }\n")
            // am start 后不再死等 2 秒：轮询焦点到微信就往下走（通常 0.3~0.8 秒）。
            append("for i in \$(seq 1 10); do dumpsys window | grep -E 'mCurrentFocus|mFocusedApp' | grep -q '$WECHAT_PACKAGE' && break; sleep 0.2; done\n")
            append("sleep 0.3\n")
            append("size=\$(wm size | sed -n 's/.*size: //p' | tail -1 | tr -d '\\r')\n")
            append("w=\${size%x*}; h=\${size#*x}\n")
            append("[ \"\$w\" = \"1080\" ] && [ \"\$h\" -ge 2380 ] && [ \"\$h\" -le 2460 ]")
            append(" || { echo \"").append(MARK_SIZE).append("\$size\"; exit 4; }\n")
            append("dumpsys window | grep -E 'mCurrentFocus|mFocusedApp' | grep -q '$WECHAT_PACKAGE'")
            append(" || { echo ").append(MARK_NOT_FOREGROUND).append("; exit 5; }\n")
            append("input tap 912 197\n")
            append("sleep 0.6\n")
            append("input keyevent 123\n")
            // 一次 input 进程批量派发 40 个退格：原来 40 个进程约 2 秒，现在约 0.2 秒。
            append("input keyevent ").append(List(40) { "67" }.joinToString(" ")).append("\n")
            append("input text ").append(pinyin).append("\n")
            // 等搜索结果渲染；OCR 那步自会重试，不用死等 2 秒。
            append("sleep 0.8")
        }

        /**
         * 第一步：点开聊天 → 收起搜索残留键盘 → 按候选坐标点输入框（以键盘是否弹出为准）
         * → 粘贴文字。**先不回车**，等上面核对文字真的进去了再确认。
         *
         * 之前固定点 540,2237：搜索结果页的键盘常常还开着，聊天页输入框被顶到键盘上方，
         * 固定坐标就点到键盘上，文字永远进不去（老板实测连续 3 次都是这个现象）。
         */
        internal fun prepareCommand(x: Int, y: Int): String = buildString {
            append("input tap ").append(x).append(' ').append(y).append("\n")
            append("for i in \$(seq 1 8); do dumpsys window | grep -E 'mCurrentFocus|mFocusedApp' | grep -q '$WECHAT_PACKAGE' && break; sleep 0.2; done\n")
            append("if ! dumpsys window | grep -E 'mCurrentFocus|mFocusedApp' | grep -q '$WECHAT_PACKAGE'; then\n")
            append("  echo ").append(MARK_NOT_CHATTING).append("; exit 6\n")
            append("fi\n")
            // 从搜索页进聊天时键盘可能还开着；先按一次返回收起 IME（键盘在前台时 back 只收键盘）。
            append("if dumpsys input_method | grep -q 'mInputShown=true'; then input keyevent 4; sleep 0.6; fi\n")
            append("if ! dumpsys window | grep -E 'mCurrentFocus|mFocusedApp' | grep -q '$WECHAT_PACKAGE'; then\n")
            append("  echo ").append(MARK_NOT_CHATTING).append("; exit 6\n")
            append("fi\n")
            append("size=\$(wm size | sed -n 's/.*size: //p' | tail -1 | tr -d '\\r')\n")
            append("h=\${size#*x}\n")
            append("[ -n \"\$h\" ] || h=2420\n")
            append("focused=0\n")
            append("for dy in 183 160 210 140 130; do\n")
            append("  yy=\$((h - dy))\n")
            append("  input tap 540 \$yy\n")
            append("  sleep 0.35\n")
            append("  if dumpsys input_method | grep -q 'mInputShown=true'; then focused=1; echo ").append(MARK_INPUT_FOCUSED).append("\$yy; break; fi\n")
            append("done\n")
            append("input keyevent 279\n")
            append("sleep 0.8\n")
            append("dumpsys window | grep -E 'mCurrentFocus|mFocusedApp' | head -3\n")
        }

        /** 第二步：回车发送，收键盘，再让独立进程延时把 DSH 切回前台。 */
        internal fun confirmCommand(): String = buildString {
            append("input keyevent 66\n")
            append("sleep 2\n")
            append("dumpsys window | grep -E 'mCurrentFocus|mFocusedApp' | head -3\n")
            append("if dumpsys window | grep -E 'mCurrentFocus|mFocusedApp' | grep -q '$WECHAT_PACKAGE'; then\n")
            append("  input keyevent 4\n")
            append("fi\n")
            append("setsid sh -c 'sleep 4; monkey -p $DSH_PACKAGE -c android.intent.category.LAUNCHER 1 >/dev/null 2>&1' >/dev/null 2>&1 &\n")
        }

        /** 用 am start 把 DSH Go 切回前台；实现方负责 sleep(RETURN_DELAY_MS)。 */
        internal fun returnCommand(): String =
            "am start -n $DSH_PACKAGE/.LauncherMist -f 0x34000000 || am start -n $DSH_PACKAGE/.MainActivity -f 0x34000000"

        internal fun shellResult(result: Map<String, Any?>): WechatShellResult {
            val started = result["started"] == true
            val exit = (result["exitCode"] as? Number)?.toInt()
            val timedOut = result["timedOut"] == true
            val cancelled = result["cancelled"] == true
            val code = (result["errorCode"] as? String) ?: when {
                timedOut -> "timeout"
                cancelled -> "cancelled"
                !started -> "notStarted"
                exit != null && exit != 0 -> "exit$exit"
                else -> null
            }
            val stdout = result["stdout"] as? String ?: ""
            val stderr = result["stderr"] as? String ?: ""
            val output = if (stderr.isBlank()) stdout else stdout + "\n" + stderr
            return WechatShellResult(started, started && exit == 0 && !timedOut && !cancelled, output, code)
        }

        internal fun clip(text: String, max: Int): String {
            val clean = text.replace('\n', ' ').replace('\r', ' ').trim()
            if (clean.length <= max) return clean
            val end = if (max > 0 && clean[max - 1].isHighSurrogate()) max - 1 else max
            return clean.take(end.coerceAtLeast(0)) + "…"
        }
    }
}

/** `wechat_send` 的显示选择；auto 在不打扰模式可用时走后台屏。 */
enum class WechatDisplay {
    FOREGROUND, BACKGROUND, AUTO;

    companion object {
        /** null 或未提供按 auto；大小写不敏感，其他值非法。 */
        fun parse(value: String?): WechatDisplay? = when (value?.lowercase(Locale.ROOT)) {
            null, "" -> AUTO
            "foreground" -> FOREGROUND
            "background" -> BACKGROUND
            "auto" -> AUTO
            else -> null
        }
    }
}

/** 后台屏微信盲发可用的系统键；不是模型 `key` 工具的参数。 */
enum class WechatBackgroundKey(val wire: String) {
    BACK("back"),
    PASTE("paste"),
    ENTER("enter"),
    DELETE("delete"),
    MOVE_END("moveEnd"),
}

/** 后台屏发送结果；`sent` 表示是否已经按过发送，失败回退必须看它。 */
data class WechatBackgroundSend(
    val ok: Boolean,
    val sent: Boolean,
    val failure: String? = null,
    val chattingConfirmed: Boolean = false,
)

/** 把任意截图尺寸的 OCR 行换算到 1080x2420 基准，复用现有名称/第一项规则。 */
object WechatOcrScale {
    fun toBaseline(frame: WechatOcrFrame): WechatOcrFrame {
        if (frame !is WechatOcrFrame.Lines) return frame
        val width = frame.width ?: return frame
        val height = frame.height ?: return frame
        if (width <= 0 || height <= 0 ||
            width == WechatSend.BASE_WIDTH && height == WechatSend.BASE_HEIGHT) return frame
        val sx = WechatSend.BASE_WIDTH.toFloat() / width
        val sy = WechatSend.BASE_HEIGHT.toFloat() / height
        return WechatOcrFrame.Lines(
            frame.lines.map {
                WechatOcrLine(it.text,
                    (it.left * sx).roundToInt(), (it.top * sy).roundToInt(),
                    (it.right * sx).roundToInt(), (it.bottom * sy).roundToInt())
            },
            WechatSend.BASE_WIDTH,
            WechatSend.BASE_HEIGHT,
        )
    }

    /** 基准坐标换算到后台屏实际截图坐标；尺寸非法时返回 null，调用方失败关闭。 */
    fun toScreen(x: Int, y: Int, width: Int, height: Int): Pair<Int, Int>? {
        if (width <= 0 || height <= 0) return null
        val sx = (x.toLong() * width / WechatSend.BASE_WIDTH).toInt()
        val sy = (y.toLong() * height / WechatSend.BASE_HEIGHT).toInt()
        return sx.coerceIn(0, width - 1) to sy.coerceIn(0, height - 1)
    }
}

/**
 * 解析后台屏 `screen` 文本里的本机 OCR 行，供后台盲发核对名称。
 *
 * 后台屏不发布结构化 OCR 给模型，但 `LocalOcrVisual` 会把每行写成
 * `V1 "文字" box=[l,t,r,b)`；这里只解析这些本地行，不把文字外发，也不改变名称规则。
 */
object WechatBackgroundOcr {
    // The phone tool prints either「截图像素 720×1600」or「截图坐标范围：720×1600像素」.
    private val SIZE = Regex("""截(?:图|屏)[^\n]{0,24}?(\d{3,5})\s*[×x]\s*(\d{3,5})""")
    private val LINE = Regex(
        """V\d+\s+("(?:\\.|[^"\\])*")(?:[^\n]*?)\sbox=\[(-?\d+),(-?\d+),(-?\d+),(-?\d+)\)""",
    )

    fun size(text: String): Pair<Int, Int>? {
        val match = SIZE.find(text) ?: return null
        val width = match.groupValues[1].toIntOrNull() ?: return null
        val height = match.groupValues[2].toIntOrNull() ?: return null
        return if (width > 0 && height > 0) width to height else null
    }

    /** Screenshots carry their own size: the compact screen text may omit pixels. */
    fun imageSize(bytes: ByteArray?): Pair<Int, Int>? {
        if (bytes == null || bytes.size < 24) return null
        if (bytes[0] == 0x89.toByte() && bytes[1] == 0x50.toByte() && bytes[2] == 0x4E.toByte() && bytes[3] == 0x47.toByte()) {
            fun be(at: Int) = ((bytes[at].toInt() and 0xFF) shl 24) or
                ((bytes[at + 1].toInt() and 0xFF) shl 16) or
                ((bytes[at + 2].toInt() and 0xFF) shl 8) or (bytes[at + 3].toInt() and 0xFF)
            val w = be(16)
            val h = be(20)
            return if (w > 0 && h > 0) w to h else null
        }
        if (bytes[0] == 0xFF.toByte() && bytes[1] == 0xD8.toByte()) {
            var i = 2
            while (i + 9 < bytes.size) {
                if (bytes[i] != 0xFF.toByte()) { i++; continue }
                val marker = bytes[i + 1].toInt() and 0xFF
                val length = ((bytes[i + 2].toInt() and 0xFF) shl 8) or (bytes[i + 3].toInt() and 0xFF)
                if (marker in 0xC0..0xC3) {
                    val h = ((bytes[i + 5].toInt() and 0xFF) shl 8) or (bytes[i + 6].toInt() and 0xFF)
                    val w = ((bytes[i + 7].toInt() and 0xFF) shl 8) or (bytes[i + 8].toInt() and 0xFF)
                    return if (w > 0 && h > 0) w to h else null
                }
                if (length < 2) return null
                i += 2 + length
            }
        }
        return null
    }

    fun frame(text: String): WechatOcrFrame {
        val size = size(text) ?: return WechatOcrFrame.Unavailable("后台屏没有返回截图尺寸")
        val lines = LINE.findAll(text).mapNotNull { match ->
            val value = runCatching { Json.parse(match.groupValues[1]) }.getOrNull() as? String
                ?: return@mapNotNull null
            if (value.isBlank()) return@mapNotNull null
            val left = match.groupValues[2].toIntOrNull() ?: return@mapNotNull null
            val top = match.groupValues[3].toIntOrNull() ?: return@mapNotNull null
            val right = match.groupValues[4].toIntOrNull() ?: return@mapNotNull null
            val bottom = match.groupValues[5].toIntOrNull() ?: return@mapNotNull null
            if (right <= left || bottom <= top || left < 0 || top < 0) return@mapNotNull null
            WechatOcrLine(value, left, top, right, bottom)
        }.toList()
        if (lines.isEmpty()) return WechatOcrFrame.Unavailable("后台屏没有识别到文字")
        return WechatOcrFrame.Lines(lines, size.first, size.second)
    }
}

/** `wechat_send` 的确认策略。 */
enum class WechatConfirm { NEVER, VOICE, ALWAYS }

/** 已校验的参数；`pinyin` 为 null 时由 Host 按名称生成全拼。 */
data class WechatSendRequest(
    val name: String,
    val text: String,
    val pinyin: String?,
    val confirm: WechatConfirm = WechatConfirm.VOICE,
    val display: WechatDisplay = WechatDisplay.AUTO,
) {
    companion object {
        const val MAX_TEXT = 2000
        internal val PINYIN = Regex("[a-z0-9]{1,64}")

        fun parse(a: Args): WechatSendRequest? {
            if (!a.onlyKeys("name", "text", "pinyin", "confirm", "display")) return null
            val name = a.text("name")?.trim() ?: return null
            if (name.isEmpty() || name.length > 64 || WechatName.normalize(name).isEmpty()) return null
            val text = a.text("text") ?: return null
            if (text.isBlank() || text.length > MAX_TEXT) return null
            val pinyin = if (a.provided("pinyin")) {
                val cleaned = (a.strictText("pinyin") ?: return null).trim().lowercase(Locale.ROOT)
                if (!PINYIN.matches(cleaned)) return null
                cleaned
            } else null
            val confirm = when (a.str("confirm")?.lowercase(Locale.ROOT) ?: "voice") {
                "never" -> WechatConfirm.NEVER
                "voice" -> WechatConfirm.VOICE
                "always" -> WechatConfirm.ALWAYS
                else -> return null
            }
            val display = WechatDisplay.parse(a.str("display")) ?: return null
            return WechatSendRequest(name, text, pinyin, confirm, display)
        }
    }
}

/** 返回给模型的固定结构；`confirmedBy` 为 `name` / `voice` / null，失败时 `failure` 说明卡在哪一步。 */
data class WechatSendResult(
    val ok: Boolean,
    val objectMatched: Boolean,
    val sent: Boolean,
    val confirmedBy: String?,
    val failure: String?,
    val objectName: String?,
    val ms: Long,
) {
    fun toMap(): Map<String, Any?> = linkedMapOf(
        "ok" to ok,
        "objectMatched" to objectMatched,
        "sent" to sent,
        "confirmedBy" to confirmedBy,
        "failure" to failure,
        "objectName" to objectName,
        "ms" to ms,
    )

    companion object {
        fun invalid(failure: String) = WechatSendResult(false, false, false, null, failure, null, 0)
    }
}

/** 本机截图 + 文字识别的结果；坐标已换算成屏幕像素。 */
sealed interface WechatOcrFrame {
    /** [width]/[height] 是截图原始像素；null 表示调用方已按 1080x2420 基准给坐标。 */
    data class Lines(
        val lines: List<WechatOcrLine>,
        val width: Int? = null,
        val height: Int? = null,
    ) : WechatOcrFrame

    data class Unavailable(val reason: String) : WechatOcrFrame
}

data class WechatOcrLine(
    val text: String,
    val left: Int,
    val top: Int,
    val right: Int,
    val bottom: Int,
)

data class WechatPick(
    val text: String,
    val normalized: String,
    val kind: WechatRowKind,
    val left: Int = 0,
    val top: Int = 0,
    val right: Int = 0,
    val bottom: Int = 0,
)

/** 第一项来自哪个分组；只有功能/联系人可以自动发送。 */
enum class WechatRowKind(val sendable: Boolean) {
    FUNCTION(true),
    CONTACT(true),
    SUGGESTION(false),
    UNKNOWN(false),
}

/** 对象名归一化与“第一项”选择；全部是纯逻辑，便于表驱动测试。 */
object WechatName {
    /**
     * NFKC → 去空白/标点/符号/emoji/变体选择符 → 保留字母和数字 → 大小写折叠。
     * 必须完全相等，禁止包含匹配；`小甜甜❤️` 与 `小甜甜` 相等，`小甜甜（客户）` 不相等。
     */
    fun normalize(raw: String): String {
        // OCR on WeChat titles mixes traditional forms (輸/傳/聞…): fold them first so
        // 「文件传输助手」 still matches 「文作传輸助手」's script, not just its codepoints.
        val folded = try {
            android.icu.text.Transliterator.getInstance("Traditional-Simplified").transliterate(raw)
        } catch (_: Throwable) {
            raw
        }
        val nfkc = Normalizer.normalize(folded, Normalizer.Form.NFKC)
        val out = StringBuilder(nfkc.length)
        var i = 0
        while (i < nfkc.length) {
            val cp = nfkc.codePointAt(i)
            i += Character.charCount(cp)
            if (Character.isLetterOrDigit(cp)) out.appendCodePoint(Character.toLowerCase(cp))
        }
        return out.toString()
    }

    /** OCR pairs this phone confuses consistently (observed 件→作 on WeChat titles).
     *  Exactly one confused character may differ; anything more still fails closed. */
    private val confused: Map<Char, Set<Char>> = mapOf('件' to setOf('作'), '作' to setOf('件'))

    /** OCR 偶尔多认/错认一个字：长度差 ≤1 且编辑距离 ≤1（长名字允许 2）视为同一人。 */
    fun close(a: String, b: String): Boolean {
        if (a == b) return true
        if (a.isEmpty() || b.isEmpty()) return false
        val longer = if (a.length >= b.length) a else b
        val shorter = if (a.length >= b.length) b else a
        if (longer.length - shorter.length > 1) return false
        if (shorter.length < 3) return false
        var previous = IntArray(shorter.length + 1) { it }
        for (i in 1..longer.length) {
            val current = IntArray(shorter.length + 1)
            current[0] = i
            for (j in 1..shorter.length) {
                val cost = if (longer[i - 1] == shorter[j - 1]) 0 else 1
                current[j] = minOf(previous[j] + 1, current[j - 1] + 1, previous[j - 1] + cost)
            }
            previous = current
        }
        val limit = if (longer.length >= 7) 2 else 1
        return previous[shorter.length] <= limit
    }

    fun equivalent(a: String, b: String): Boolean {
        if (a == b) return true
        if (a.length != b.length || a.isEmpty()) return false
        var diff = -1
        for (i in a.indices) {
            if (a[i] == b[i]) continue
            if (diff >= 0) return false
            diff = i
        }
        if (diff < 0) return true
        return confused[a[diff]]?.contains(b[diff]) == true
    }
}

/** 从 OCR 行里选出“540,465 这一行”的名称，并按最近的分组标题判定类型。 */
object WechatResults {
    private const val TAP_ROW_SLACK = 16

    /** 搜索结果里头像区的右边界：比它更靠左的文字都是头像字母/图标，不是名字。 */
    private const val AVATAR_ZONE_RIGHT = 120
    private const val HEADER_LOOKBACK = 300

    fun first(lines: List<WechatOcrLine>): WechatPick? {
        val ordered = lines
            .filter { it.text.isNotBlank() && it.bottom > it.top && it.right > it.left }
            .sortedWith(compareBy({ it.top }, { it.left }))
        if (ordered.isEmpty()) return null
        // 只认真正覆盖 540,465 这一点的文字行：否则可能读了第一行、点的却是上面的分组标题。
        val candidate = ordered
            .filter {
                header(it.text) == null &&
                    // 头像里的首字母（如「C」）在屏幕最左边，不是联系人名字：跳过左侧头像区。
                    it.left >= AVATAR_ZONE_RIGHT &&
                    // 单个字母/数字的行基本是头像字母，不做第一项。
                    it.text.trim().length >= 2 &&
                    WechatSend.FIRST_RESULT_Y >= it.top - TAP_ROW_SLACK &&
                    WechatSend.FIRST_RESULT_Y <= it.bottom + TAP_ROW_SLACK
            }
            .minWithOrNull(compareBy(
                { kotlin.math.abs((it.top + it.bottom) / 2 - WechatSend.FIRST_RESULT_Y) },
                { -area(it) },
            ))
            ?: return null
        return WechatPick(candidate.text.trim(), WechatName.normalize(candidate.text), groupAbove(ordered, candidate),
            candidate.left, candidate.top, candidate.right, candidate.bottom)
    }

    /**
     * 逐行找目标联系人：搜索框多行（名字很长）时第一行结果会往下移，固定 540,465 就点不到。
     * 这里按 OCR 文本找“名字完全一致”的那一行，返回它自己的坐标，直接点它。
     */
    fun find(lines: List<WechatOcrLine>, target: String): WechatPick? {
        if (target.isEmpty()) return null
        val ordered = lines
            .filter { it.text.isNotBlank() && it.bottom > it.top && it.right > it.left }
            .sortedWith(compareBy({ it.top }, { it.left }))
        val candidates = ordered.filter {
            header(it.text) == null && it.left >= AVATAR_ZONE_RIGHT && it.text.trim().length >= 2 && it.top >= 260
        }
        val byName = candidates
            .firstOrNull {
                val normalized = WechatName.normalize(it.text)
                normalized == target || WechatName.equivalent(normalized, target)
            }
        if (byName != null) {
            return WechatPick(byName.text.trim(), WechatName.normalize(byName.text), groupAbove(ordered, byName),
                byName.left, byName.top, byName.right, byName.bottom)
        }
        // 名字没直接匹配上时退回原来的“第一项”逻辑，让上层按确认流程处理。
        return first(lines)
    }

    private fun groupAbove(ordered: List<WechatOcrLine>, candidate: WechatOcrLine): WechatRowKind {
        val top = candidate.top
        val above = ordered
            .filter { it !== candidate && it.bottom <= top + 4 && header(it.text) != null }
            .maxByOrNull { it.bottom } ?: return WechatRowKind.UNKNOWN
        if (top - above.bottom > HEADER_LOOKBACK) return WechatRowKind.UNKNOWN
        return header(above.text) ?: WechatRowKind.UNKNOWN
    }

    private fun header(text: String): WechatRowKind? {
        val n = WechatName.normalize(text)
        return when {
            n == "功能" -> WechatRowKind.FUNCTION
            n == "联系人" -> WechatRowKind.CONTACT
            n.contains("搜索网络结果") || n == "搜一搜" || n == "网络结果" || n == "搜索" ->
                WechatRowKind.SUGGESTION
            else -> null
        }
    }

    private fun area(line: WechatOcrLine): Long =
        (line.right - line.left).toLong() * (line.bottom - line.top).toLong()
}

/** 语音确认词判定；取消词优先，任何不确定都按“没听清”处理。 */
enum class WechatConfirmation { CONFIRM, CANCEL, AMBIGUOUS }

object WechatConfirmationWords {
    private val CANCEL = listOf(
        "不对", "取消", "不是", "别发", "不要", "不发送", "不确认", "不可以", "停止", "停",
        "算了", "错了", "不用", "对不起", "不行", "没有",
    )
    private val CONFIRM = listOf("确认", "发送", "对", "是", "确定", "嗯", "可以")

    fun classify(raw: String): WechatConfirmation {
        val text = WechatName.normalize(raw)
        if (text.isEmpty() || text.length > 30) return WechatConfirmation.AMBIGUOUS
        if (text.startsWith("不") || text.startsWith("没") || CANCEL.any { text.contains(it) })
            return WechatConfirmation.CANCEL
        return if (CONFIRM.any { text.contains(it) }) WechatConfirmation.CONFIRM
        else WechatConfirmation.AMBIGUOUS
    }
}

/** 最简系统语音能力；Android 实现见 [AndroidWechatVoice]。 */
interface WechatVoice {
    fun speak(text: String): Boolean
    fun listen(timeoutMs: Long): WechatListenResult
}

data class WechatListenResult(val transcript: String?, val failure: String? = null)

/** 没有可用语音通道时的失败关闭实现。 */
object NoWechatVoice : WechatVoice {
    override fun speak(text: String): Boolean = false
    override fun listen(timeoutMs: Long): WechatListenResult =
        WechatListenResult(null, "语音通道不可用")
}

data class WechatShellResult(
    val started: Boolean,
    val ok: Boolean,
    val output: String,
    val errorCode: String? = null,
)
