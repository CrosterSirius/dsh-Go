package io.github.ccch1mneyyy.dsh_app.phone

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** 盲发分支的表驱动测试：只换 fake shell / OCR / voice，不碰 Android。 */
class WechatSendTest {
    private class FakeHost : WechatSend.Host {
        val commands = mutableListOf<String>()
        val timeouts = mutableListOf<Long>()
        val shellResults = mutableListOf<WechatShellResult>()
        val frames = mutableListOf<WechatOcrFrame>()
        val clipboard = mutableListOf<String>()
        val voice = FakeVoice()
        var clipboardOk = true
        var pinyin: String? = "testpinyin"
        var current = true

        override fun shell(command: String, timeoutMs: Long): WechatShellResult {
            commands += command
            timeouts += timeoutMs
            return shellResults.removeAt(0)
        }

        override fun readOcr(): WechatOcrFrame = frames.removeAt(0)

        override fun copyToClipboard(text: String): Boolean {
            if (!clipboardOk) return false
            clipboard += text
            return true
        }

        override fun voice(): WechatVoice = voice
        override fun defaultPinyin(name: String): String? = pinyin
        override fun isCurrent(): Boolean = current
    }

    private class FakeVoice : WechatVoice {
        val spoken = mutableListOf<String>()
        var reply: String? = "确认"
        var speakOk = true
        var listenCalls = 0

        override fun speak(text: String): Boolean {
            spoken += text
            return speakOk
        }

        override fun listen(timeoutMs: Long): WechatListenResult {
            listenCalls++
            return WechatListenResult(reply, if (reply == null) "超时" else null)
        }
    }

    private fun request(name: String = "小甜甜", text: String = "测试消息",
                        confirm: WechatConfirm = WechatConfirm.VOICE,
                        pinyin: String? = null) =
        WechatSendRequest(name, text, pinyin, confirm)

    private fun line(text: String, top: Int = 450) = WechatOcrLine(text, 100, top, 800, top + 40)

    private fun frame(vararg lines: WechatOcrLine) = WechatOcrFrame.Lines(lines.toList())

    private fun functionFrame(name: String) = frame(
        line("搜索网络结果", 330),
        line("功能", 410),
        line(name, 450),
    )

    private fun contactFrame(name: String) = frame(
        line("搜索网络结果", 300),
        line("功能", 350),
        line("联系人", 410),
        line(name, 450),
    )

    private fun suggestionFrame(name: String) = frame(
        line("搜索网络结果", 410),
        line(name, 450),
    )

    private val searchOk = WechatShellResult(true, true, "")
    private val sendOk = WechatShellResult(true, true,
        "mCurrentFocus=Window{abc u0 com.tencent.mm/com.tencent.mm.ui.chatting.ChattingUI}")

    @Test fun matchedFunctionSendsWithoutVoiceOrExtraScreenshot() {
        val host = FakeHost()
        host.shellResults += searchOk
        host.shellResults += sendOk
        host.frames += functionFrame("文件传输助手")
        val result = WechatSend(host).run(request("文件传输助手", "测试消息"))
        assertTrue(result.ok)
        assertTrue(result.objectMatched)
        assertTrue(result.sent)
        assertEquals("name", result.confirmedBy)
        assertEquals("文件传输助手", result.objectName)
        assertNull(result.failure)
        assertEquals(listOf("测试消息"), host.clipboard)
        assertEquals(2, host.commands.size)
        assertTrue(host.voice.spoken.isEmpty())
        assertTrue(host.commands[0].contains("input text testpinyin"))
        assertTrue(host.commands[1].contains("input tap 540 465"))
        assertTrue(host.commands[1].contains("input tap 540 2237"))
        assertTrue(host.commands[1].contains("input keyevent 279"))
        assertTrue(host.commands[1].contains("input keyevent 66"))
        assertFalse(host.commands[0].contains("force-stop"))
        assertFalse(host.commands[1].contains("force-stop"))
    }

    @Test fun emojiInResultNameStillCountsAsExactMatch() {
        val host = FakeHost()
        host.shellResults += searchOk
        host.shellResults += sendOk
        host.frames += functionFrame("小甜甜❤️")
        val result = WechatSend(host).run(request("小甜甜"))
        assertTrue(result.ok)
        assertTrue(result.objectMatched)
        assertEquals("小甜甜❤️", result.objectName)
        assertEquals("name", result.confirmedBy)
    }

    @Test fun mismatchAsksByVoiceAndSendsToTheAnnouncedItemAfterConfirmation() {
        val host = FakeHost()
        host.shellResults += searchOk
        host.shellResults += sendOk
        host.frames += contactFrame("小甜甜（客户）")
        host.frames += contactFrame("小甜甜（客户）")
        host.voice.reply = "确认"
        val result = WechatSend(host).run(request("小甜甜"))
        assertTrue(result.ok)
        assertFalse(result.objectMatched)
        assertTrue(result.sent)
        assertEquals("voice", result.confirmedBy)
        assertEquals("小甜甜（客户）", result.objectName)
        assertEquals(listOf("测试消息"), host.clipboard)
        assertEquals(2, host.commands.size)
        assertEquals(1, host.voice.listenCalls)
        assertTrue(host.voice.spoken.single().contains("不是『小甜甜』"))
        assertTrue(host.voice.spoken.single().contains("确认发送吗？"))
    }

    @Test fun cancelWordDoesNotSend() {
        val host = FakeHost()
        host.shellResults += searchOk
        host.frames += contactFrame("小甜甜（客户）")
        host.voice.reply = "不对"
        val result = WechatSend(host).run(request("小甜甜"))
        assertFalse(result.ok)
        assertFalse(result.sent)
        assertEquals(1, host.commands.size)
        assertTrue(host.clipboard.isEmpty())
        assertTrue(host.voice.spoken.single().contains("小甜甜（客户）"))
        assertTrue(result.failure!!.contains("取消"))
    }

    @Test fun searchSuggestionIsNeverAutomatic() {
        val host = FakeHost()
        host.shellResults += searchOk
        host.frames += suggestionFrame("小甜甜")
        val result = WechatSend(host).run(request("小甜甜", confirm = WechatConfirm.NEVER))
        assertFalse(result.ok)
        assertFalse(result.sent)
        assertTrue(result.objectMatched)
        assertEquals(1, host.commands.size)
        assertTrue(host.voice.spoken.isEmpty())
        assertTrue(result.failure!!.contains("搜索建议"))
    }

    @Test fun voiceTimeoutDoesNotSend() {
        val host = FakeHost()
        host.shellResults += searchOk
        host.frames += contactFrame("小甜甜（客户）")
        host.voice.reply = null
        val result = WechatSend(host).run(request("小甜甜"))
        assertFalse(result.ok)
        assertFalse(result.sent)
        assertEquals(1, host.commands.size)
        assertTrue(host.clipboard.isEmpty())
        assertTrue(result.failure!!.contains("没有听清"))
    }

    @Test fun ocrFailureStopsBeforeTouchingTheScreen() {
        val host = FakeHost()
        host.shellResults += searchOk
        host.frames += WechatOcrFrame.Unavailable("engine")
        val result = WechatSend(host).run(request("小甜甜"))
        assertFalse(result.ok)
        assertFalse(result.sent)
        assertEquals(1, host.commands.size)
        assertTrue(host.clipboard.isEmpty())
        assertTrue(result.failure!!.contains("截图/OCR"))
    }

    @Test fun searchFailureDoesNotReadOcrOrPoint() {
        val host = FakeHost()
        host.shellResults += WechatShellResult(true, false, "DSH_WECHAT_NOT_FOREGROUND")
        val result = WechatSend(host).run(request("小甜甜"))
        assertFalse(result.ok)
        assertEquals(1, host.commands.size)
        assertTrue(host.frames.isEmpty())
        assertTrue(result.failure!!.contains("前台"))
    }

    @Test fun notChattingDoesNotPasteOrPressEnter() {
        val host = FakeHost()
        host.shellResults += searchOk
        host.shellResults += WechatShellResult(true, false, "DSH_WECHAT_NOT_CHATTING")
        host.frames += functionFrame("文件传输助手")
        val result = WechatSend(host).run(request("文件传输助手"))
        assertFalse(result.ok)
        assertFalse(result.sent)
        assertTrue(result.failure!!.contains("聊天页"))
        assertEquals(listOf("测试消息"), host.clipboard)
        assertTrue(host.commands[1].contains("input keyevent 279"))
        assertTrue(host.commands[1].contains("input keyevent 66"))
    }

    @Test fun missingChattingUiAfterEnterReportsSentButUnverified() {
        val host = FakeHost()
        host.shellResults += searchOk
        host.shellResults += WechatShellResult(true, true,
            "mCurrentFocus=Window{abc u0 com.tencent.mm/com.tencent.mm.ui.LauncherUI}")
        host.frames += functionFrame("文件传输助手")
        val result = WechatSend(host).run(request("文件传输助手"))
        assertFalse(result.ok)
        assertTrue(result.sent)
        assertTrue(result.failure!!.contains("ChattingUI"))
    }

    @Test fun alwaysConfirmsEvenWhenNameMatches() {
        val host = FakeHost()
        host.shellResults += searchOk
        host.shellResults += sendOk
        host.frames += functionFrame("文件传输助手")
        host.frames += functionFrame("文件传输助手")
        host.voice.reply = "确认"
        val result = WechatSend(host).run(request("文件传输助手", confirm = WechatConfirm.ALWAYS))
        assertTrue(result.ok)
        assertTrue(result.objectMatched)
        assertEquals("voice", result.confirmedBy)
        assertEquals(1, host.voice.listenCalls)
        assertTrue(host.voice.spoken.single().contains("确认发送吗？"))
    }

    @Test fun confirmationRecheckRejectsChangedFirstItem() {
        val host = FakeHost()
        host.shellResults += searchOk
        host.frames += contactFrame("小甜甜（客户）")
        host.frames += contactFrame("小甜甜（朋友）")
        host.voice.reply = "确认"
        val result = WechatSend(host).run(request("小甜甜"))
        assertFalse(result.ok)
        assertFalse(result.sent)
        assertEquals(1, host.commands.size)
        assertTrue(host.clipboard.isEmpty())
        assertTrue(result.failure!!.contains("已变化"))
    }

    @Test fun invalidArgumentsAreRejectedBeforeAnyShell() {
        assertNull(WechatSendRequest.parse(Args(emptyMap())))
        assertNull(WechatSendRequest.parse(Args(mapOf("name" to "小甜甜"))))
        assertNull(WechatSendRequest.parse(Args(mapOf("name" to "", "text" to "hi"))))
        assertNull(WechatSendRequest.parse(Args(mapOf("name" to "❤️", "text" to "hi"))))
        assertNull(WechatSendRequest.parse(Args(mapOf("name" to "小甜甜", "text" to "hi", "confirm" to "maybe"))))
        assertNull(WechatSendRequest.parse(Args(mapOf("name" to "小甜甜", "text" to "hi", "pinyin" to "abc def"))))
        assertNull(WechatSendRequest.parse(Args(mapOf("name" to "小甜甜", "text" to "hi", "extra" to 1))))
        assertNull(WechatSendRequest.parse(Args(mapOf("name" to "小甜甜", "text" to "x".repeat(2001)))))
        val parsed = WechatSendRequest.parse(Args(mapOf(
            "name" to " 小甜甜 ", "text" to "hi", "pinyin" to "XIAOTIANTIAN", "confirm" to "always",
        )))
        assertEquals("小甜甜", parsed?.name)
        assertEquals("xiaotiantian", parsed?.pinyin)
        assertEquals(WechatConfirm.ALWAYS, parsed?.confirm)
        assertEquals(WechatConfirm.VOICE, WechatSendRequest.parse(Args(mapOf(
            "name" to "小甜甜", "text" to "hi",
        )))?.confirm)
    }

    @Test fun commandsKeepTheSafeSequenceAndNeverForceStop() {
        val search = WechatSend.searchCommand("wenjianchuanshuzhushou")
        assertTrue(search.contains("am start -n com.tencent.mm/.ui.LauncherUI -f 0x04000000"))
        assertTrue(search.contains("wm size"))
        assertTrue(search.contains("1080"))
        assertTrue(search.contains("2380"))
        assertTrue(search.contains("2460"))
        assertTrue(search.contains("DSH_WECHAT_NOT_FOREGROUND"))
        assertTrue(search.contains("input tap 912 197"))
        assertTrue(search.contains("input keyevent 123"))
        assertTrue(search.contains("input keyevent 67"))
        assertTrue(search.contains("input text wenjianchuanshuzhushou"))
        val send = WechatSend.sendCommand()
        assertTrue(send.contains("input tap 540 465"))
        assertTrue(send.contains("ChattingUI"))
        assertTrue(send.contains("input tap 540 2237"))
        assertTrue(send.contains("input keyevent 279"))
        assertTrue(send.contains("input keyevent 66"))
        assertFalse(search.contains("force-stop"))
        assertFalse(send.contains("force-stop"))
    }
}
