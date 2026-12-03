package io.github.ccch1mneyyy.dsh_app.phone

import java.text.Normalizer
import java.util.Locale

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
    }

    private sealed interface Scan {
        data class Found(val pick: WechatPick) : Scan
        data class Failed(val reason: String) : Scan
    }

    fun run(request: WechatSendRequest): WechatSendResult {
        val started = elapsedMs()
        fun result(ok: Boolean, objectMatched: Boolean = false, sent: Boolean = false,
                   confirmedBy: String? = null, failure: String? = null, objectName: String? = null) =
            WechatSendResult(ok, objectMatched, sent, confirmedBy, failure, objectName,
                (elapsedMs() - started).coerceAtLeast(0))

        val target = WechatName.normalize(request.name)
        if (target.isEmpty()) return result(false, failure = "目标名称去掉符号后为空，未发送")
        if (!host.isCurrent()) return result(false, failure = "任务已停止，未发送")
        val pinyin = request.pinyin ?: host.defaultPinyin(request.name)
            ?: return result(false, failure = "无法把「${clip(request.name, 40)}」转成拼音；请显式提供 pinyin，未发送")
        if (!WechatSendRequest.PINYIN.matches(pinyin))
            return result(false, failure = "拼音只能包含小写字母和数字，未发送")

        // 一条 shell：打开微信 → 分辨率/前台校验 → 点搜索 → 清空 → 输入拼音。
        val search = host.shell(searchCommand(pinyin), SEARCH_TIMEOUT_MS)
        if (!search.ok) return result(false, failure = searchFailure(search))
        if (!host.isCurrent()) return result(false, failure = "任务已停止，未发送")

        val first = when (val read = scan()) {
            is Scan.Failed -> return result(false, failure = read.reason)
            is Scan.Found -> read.pick
        }
        val objectName = clip(first.text, 60)
        val matched = first.normalized == target
        var confirmedBy: String? = null

        // 只有“名称完全一致 + 第一项确认属于功能/联系人分组”才走自动发送。
        val auto = matched && first.kind.sendable && request.confirm != WechatConfirm.ALWAYS
        if (!auto) {
            if (request.confirm == WechatConfirm.NEVER) {
                val why = when {
                    !matched -> "第一项是「$objectName」，不是「${clip(request.name, 60)}」"
                    !first.kind.sendable -> "无法确认第一项「$objectName」是联系人（可能是搜索建议）"
                    else -> "当前确认模式不允许自动发送"
                }
                return result(false, objectMatched = matched, objectName = objectName,
                    failure = "$why；confirm=never，未发送")
            }
            if (!host.isCurrent()) return result(false, objectMatched = matched, objectName = objectName,
                failure = "任务已停止，未发送")
            val voice = host.voice()
            if (!voice.speak(confirmationPrompt(first, request, matched)))
                return result(false, objectMatched = matched, objectName = objectName,
                    failure = "语音播报不可用，未发送")
            val heard = voice.listen(VOICE_LISTEN_MS)
            val words = heard.transcript?.trim().orEmpty()
            if (words.isEmpty()) return result(false, objectMatched = matched, objectName = objectName,
                failure = "没有听清确认（${heard.failure ?: "超时"}），未发送")
            when (WechatConfirmationWords.classify(words)) {
                WechatConfirmation.CANCEL -> return result(false, objectMatched = matched,
                    objectName = objectName, failure = "已取消发送（听到「${clip(words, 20)}」）")
                WechatConfirmation.AMBIGUOUS -> return result(false, objectMatched = matched,
                    objectName = objectName, failure = "没听清确认（听到「${clip(words, 20)}」），未发送")
                WechatConfirmation.CONFIRM -> Unit
            }
            confirmedBy = "voice"
            if (!host.isCurrent()) return result(false, objectMatched = matched, objectName = objectName,
                confirmedBy = confirmedBy, failure = "任务已停止，未发送")

            // 确认后重新截图 + OCR；用户确认的是刚才播报的 X，所以复核 X 本身没变即可发送，
            // 不要求 X 等于 Y（否则“不是 Y 也确认”这条路径永远发不出去）。
            val again = when (val reread = scan()) {
                is Scan.Failed -> return result(false, objectMatched = matched, objectName = objectName,
                    confirmedBy = confirmedBy, failure = "确认后复核失败：${reread.reason}，未发送")
                is Scan.Found -> reread.pick
            }
            if (again.normalized != first.normalized || again.kind != first.kind)
                return result(false, objectMatched = matched, objectName = objectName,
                    confirmedBy = confirmedBy,
                    failure = "确认后搜索结果已变化（现在是「${clip(again.text, 60)}」），未发送")
        } else {
            confirmedBy = "name"
        }

        if (!host.isCurrent()) return result(false, objectMatched = matched, objectName = objectName,
            confirmedBy = confirmedBy, failure = "任务已停止，未发送")
        if (!host.copyToClipboard(request.text))
            return result(false, objectMatched = matched, objectName = objectName,
                confirmedBy = confirmedBy, failure = "写剪贴板失败，未发送")

        // 点结果 → 只有当前焦点确实是 ChattingUI 才输入、粘贴、回车；最后再校验一次 ChattingUI。
        val send = host.shell(sendCommand(), SEND_TIMEOUT_MS)
        if (send.output.contains(MARK_NOT_CHATTING))
            return result(false, objectMatched = matched, objectName = objectName,
                confirmedBy = confirmedBy, failure = "点击第一项后没有进入聊天页；未输入、未发送")
        if (!send.ok) return result(false, objectMatched = matched, objectName = objectName,
            confirmedBy = confirmedBy,
            failure = "发送命令失败（${send.errorCode ?: "exit"}）；消息可能已发出，请人工核对")
        if (!send.output.contains(CHATTING_UI))
            return result(false, objectMatched = matched, sent = true, objectName = objectName,
                confirmedBy = confirmedBy,
                failure = "已按发送，但 3 秒内 dumpsys 未确认 ChattingUI；消息可能已发出，请人工核对")
        return result(true, objectMatched = matched, sent = true, objectName = objectName,
            confirmedBy = confirmedBy)
    }

    private fun scan(): Scan {
        val frame = host.readOcr()
        if (frame is WechatOcrFrame.Unavailable) return Scan.Failed("截图/OCR 失败：${frame.reason}")
        val pick = WechatResults.first((frame as WechatOcrFrame.Lines).lines)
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

    private fun confirmationPrompt(first: WechatPick, request: WechatSendRequest, matched: Boolean): String = when {
        !matched -> "搜到第一个是『${clip(first.text, 40)}』，不是『${clip(request.name, 40)}』。确认发送吗？"
        !first.kind.sendable -> "搜到第一项是『${clip(first.text, 40)}』，无法确认是联系人。确认发送吗？"
        else -> "搜到第一项是『${clip(first.text, 40)}』。确认发送吗？"
    }

    companion object {
        const val SEARCH_TIMEOUT_MS = 60_000L
        const val SEND_TIMEOUT_MS = 45_000L
        const val VOICE_LISTEN_MS = 10_000L

        internal const val FIRST_RESULT_Y = 465
        internal const val CHATTING_UI = "ChattingUI"
        internal const val MARK_START_FAILED = "DSH_WECHAT_START_FAILED"
        internal const val MARK_SIZE = "DSH_WECHAT_SIZE:"
        internal const val MARK_NOT_FOREGROUND = "DSH_WECHAT_NOT_FOREGROUND"
        internal const val MARK_NOT_CHATTING = "DSH_WECHAT_NOT_CHATTING"

        private const val WECHAT_PACKAGE = "com.tencent.mm"

        /** 快速模式固定坐标（1080x2420 基准）；宽度必须 1080、高度允许少量差异，否则只回报不盲点。 */
        internal fun searchCommand(pinyin: String): String = buildString {
            append("am start -n $WECHAT_PACKAGE/.ui.LauncherUI -f 0x04000000")
            append(" || { echo ").append(MARK_START_FAILED).append("; exit 2; }\n")
            append("sleep 2\n")
            append("size=\$(wm size | sed -n 's/.*size: //p' | tail -1 | tr -d '\\r')\n")
            append("w=\${size%x*}; h=\${size#*x}\n")
            append("[ \"\$w\" = \"1080\" ] && [ \"\$h\" -ge 2380 ] && [ \"\$h\" -le 2460 ]")
            append(" || { echo \"").append(MARK_SIZE).append("\$size\"; exit 4; }\n")
            append("dumpsys window | grep -E 'mCurrentFocus|mFocusedApp' | grep -q '$WECHAT_PACKAGE'")
            append(" || { echo ").append(MARK_NOT_FOREGROUND).append("; exit 5; }\n")
            append("input tap 912 197\n")
            append("sleep 1\n")
            append("input keyevent 123\n")
            append("for i in \$(seq 1 40); do input keyevent 67; done\n")
            append("input text ").append(pinyin).append("\n")
            append("sleep 2")
        }

        internal fun sendCommand(): String = buildString {
            append("input tap 540 465\n")
            append("sleep 2\n")
            append("if ! dumpsys window | grep -E 'mCurrentFocus|mFocusedApp' | grep -q '$CHATTING_UI'; then\n")
            append("  echo ").append(MARK_NOT_CHATTING).append("; exit 6\n")
            append("fi\n")
            append("input tap 540 2237\n")
            append("sleep 1\n")
            append("input keyevent 279\n")
            append("sleep 1\n")
            append("input keyevent 66\n")
            append("sleep 3\n")
            append("dumpsys window | grep -E 'mCurrentFocus|mFocusedApp' | head -3")
        }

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

/** `wechat_send` 的确认策略。 */
enum class WechatConfirm { NEVER, VOICE, ALWAYS }

/** 已校验的参数；`pinyin` 为 null 时由 Host 按名称生成全拼。 */
data class WechatSendRequest(
    val name: String,
    val text: String,
    val pinyin: String?,
    val confirm: WechatConfirm = WechatConfirm.VOICE,
) {
    companion object {
        const val MAX_TEXT = 2000
        internal val PINYIN = Regex("[a-z0-9]{1,64}")

        fun parse(a: Args): WechatSendRequest? {
            if (!a.onlyKeys("name", "text", "pinyin", "confirm")) return null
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
            return WechatSendRequest(name, text, pinyin, confirm)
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
    data class Lines(val lines: List<WechatOcrLine>) : WechatOcrFrame
    data class Unavailable(val reason: String) : WechatOcrFrame
}

data class WechatOcrLine(
    val text: String,
    val left: Int,
    val top: Int,
    val right: Int,
    val bottom: Int,
)

data class WechatPick(val text: String, val normalized: String, val kind: WechatRowKind)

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
        val nfkc = Normalizer.normalize(raw, Normalizer.Form.NFKC)
        val out = StringBuilder(nfkc.length)
        var i = 0
        while (i < nfkc.length) {
            val cp = nfkc.codePointAt(i)
            i += Character.charCount(cp)
            if (Character.isLetterOrDigit(cp)) out.appendCodePoint(Character.toLowerCase(cp))
        }
        return out.toString()
    }
}

/** 从 OCR 行里选出“540,465 这一行”的名称，并按最近的分组标题判定类型。 */
object WechatResults {
    private const val TAP_ROW_SLACK = 16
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
                    WechatSend.FIRST_RESULT_Y >= it.top - TAP_ROW_SLACK &&
                    WechatSend.FIRST_RESULT_Y <= it.bottom + TAP_ROW_SLACK
            }
            .minWithOrNull(compareBy(
                { kotlin.math.abs((it.top + it.bottom) / 2 - WechatSend.FIRST_RESULT_Y) },
                { -area(it) },
            ))
            ?: return null
        return WechatPick(candidate.text.trim(), WechatName.normalize(candidate.text), groupAbove(ordered, candidate))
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
