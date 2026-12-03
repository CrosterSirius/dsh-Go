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
        val backgroundFrames = mutableListOf<WechatOcrFrame>()
        val backgroundSendResults = mutableListOf<WechatBackgroundSend>()
        val clipboard = mutableListOf<String>()
        val voice = FakeVoice()
        val backgroundOpens = mutableListOf<String>()
        val backgroundSearches = mutableListOf<String>()
        val backgroundSends = mutableListOf<String>()
        var clipboardOk = true
        var pinyin: String? = "testpinyin"
        var current = true
        var backgroundReady = false
        var backgroundOpenFailure: String? = null
        var backgroundOpenThrows = false
        var backgroundSearchFailure: String? = null
        var backgroundSendThrows = false
        var foregroundBeginOk = true
        var foregroundBegins = 0
        var foregroundEnds = 0
        var returnsToDsh = 0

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

        override fun backgroundAvailable(): Boolean = backgroundReady

        override fun backgroundOpen(): String? {
            backgroundOpens += "open"
            if (backgroundOpenThrows) throw IllegalStateException("boom")
            return backgroundOpenFailure
        }

        override fun backgroundSearch(pinyin: String): String? {
            backgroundSearches += pinyin
            return backgroundSearchFailure
        }

        override fun backgroundOcr(): WechatOcrFrame = backgroundFrames.removeAt(0)

        override fun backgroundSend(text: String, expected: WechatPick): WechatBackgroundSend {
            backgroundSends += text
            if (backgroundSendThrows) throw IllegalStateException("boom")
            return backgroundSendResults.removeAt(0)
        }

        override fun foregroundBegin(): Boolean {
            foregroundBegins++
            return foregroundBeginOk
        }

        override fun foregroundEnd() {
            foregroundEnds++
        }

        override fun returnToDsh(): Boolean {
            returnsToDsh++
            return true
        }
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
                        pinyin: String? = null,
                        display: WechatDisplay = WechatDisplay.AUTO) =
        WechatSendRequest(name, text, pinyin, confirm, display)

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
        assertNull(WechatSendRequest.parse(Args(mapOf("name" to "小甜甜", "text" to "hi", "display" to "bogus"))))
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
        assertTrue(send.contains("input keyevent 4"))
        assertTrue(send.indexOf("input keyevent 4") > send.indexOf("if dumpsys window"))
        assertTrue(WechatSend.returnCommand().contains(WechatSend.DSH_PACKAGE))
        assertTrue(WechatSend.returnCommand().contains("MainActivity"))
    }

    @Test fun displayArgumentSelectsAutoByDefault() {
        assertEquals(WechatDisplay.AUTO, WechatDisplay.parse(null))
        assertEquals(WechatDisplay.AUTO, WechatDisplay.parse(""))
        assertEquals(WechatDisplay.AUTO, WechatDisplay.parse("AUTO"))
        assertEquals(WechatDisplay.FOREGROUND, WechatDisplay.parse("foreground"))
        assertEquals(WechatDisplay.BACKGROUND, WechatDisplay.parse("Background"))
        assertNull(WechatDisplay.parse("bogus"))
        val parsed = WechatSendRequest.parse(Args(mapOf(
            "name" to "小甜甜", "text" to "hi", "display" to "background",
        )))
        assertEquals(WechatDisplay.BACKGROUND, parsed?.display)
    }

    @Test fun autoUsesBackgroundScreenWhenAvailable() {
        val host = FakeHost().apply {
            backgroundReady = true
            backgroundFrames += functionFrame("文件传输助手")
            backgroundSendResults += WechatBackgroundSend(true, true, chattingConfirmed = true)
        }
        val result = WechatSend(host).run(request("文件传输助手"))
        assertTrue(result.ok)
        assertTrue(result.sent)
        assertEquals("name", result.confirmedBy)
        assertTrue(host.commands.isEmpty())
        assertEquals(listOf("open"), host.backgroundOpens)
        assertEquals(listOf("testpinyin"), host.backgroundSearches)
        assertEquals(listOf("测试消息"), host.backgroundSends)
        assertEquals(0, host.foregroundBegins)
    }

    @Test fun autoFallsBackToForegroundWhenBackgroundUnavailable() {
        val host = FakeHost().apply {
            shellResults += searchOk
            shellResults += sendOk
            frames += functionFrame("文件传输助手")
        }
        val result = WechatSend(host).run(request("文件传输助手"))
        assertTrue(result.ok)
        assertEquals(2, host.commands.size)
        assertTrue(host.backgroundOpens.isEmpty())
        assertEquals(1, host.foregroundBegins)
        assertEquals(1, host.foregroundEnds)
        assertEquals(1, host.returnsToDsh)
    }

    @Test fun explicitBackgroundNeverFallsBackToForeground() {
        val host = FakeHost().apply {
            backgroundReady = false
            backgroundOpenFailure = "启动失败"
        }
        val result = WechatSend(host).run(request("文件传输助手", display = WechatDisplay.BACKGROUND))
        assertFalse(result.ok)
        assertFalse(result.sent)
        assertTrue(result.failure!!.contains("后台屏打开微信失败"))
        assertEquals(1, host.backgroundOpens.size)
        assertTrue(host.commands.isEmpty())
        assertEquals(0, host.foregroundBegins)
    }

    @Test fun explicitForegroundIgnoresBackgroundAvailability() {
        val host = FakeHost().apply {
            backgroundReady = true
            shellResults += searchOk
            shellResults += sendOk
            frames += functionFrame("文件传输助手")
        }
        val result = WechatSend(host).run(request("文件传输助手", display = WechatDisplay.FOREGROUND))
        assertTrue(result.ok)
        assertEquals(2, host.commands.size)
        assertTrue(host.backgroundOpens.isEmpty())
        assertEquals(1, host.foregroundBegins)
    }

    @Test fun autoFallsBackWhenBackgroundOpenFails() {
        val host = FakeHost().apply {
            backgroundReady = true
            backgroundOpenFailure = "启动失败"
            shellResults += searchOk
            shellResults += sendOk
            frames += functionFrame("文件传输助手")
        }
        val result = WechatSend(host).run(request("文件传输助手"))
        assertTrue(result.ok)
        assertEquals(1, host.backgroundOpens.size)
        assertEquals(2, host.commands.size)
        assertEquals(1, host.foregroundBegins)
    }

    @Test fun autoFallsBackWhenBackgroundChannelThrows() {
        val host = FakeHost().apply {
            backgroundReady = true
            backgroundOpenThrows = true
            shellResults += searchOk
            shellResults += sendOk
            frames += functionFrame("文件传输助手")
        }
        val result = WechatSend(host).run(request("文件传输助手"))
        assertTrue(result.ok)
        assertEquals(1, host.backgroundOpens.size)
        assertEquals(2, host.commands.size)
        assertEquals(1, host.foregroundBegins)
    }

    @Test fun autoFallsBackWhenBackgroundInjectionFailsBeforeSend() {
        val host = FakeHost().apply {
            backgroundReady = true
            backgroundFrames += functionFrame("文件传输助手")
            backgroundSendResults += WechatBackgroundSend(false, false, "注入无响应")
            shellResults += searchOk
            shellResults += sendOk
            frames += functionFrame("文件传输助手")
        }
        val result = WechatSend(host).run(request("文件传输助手"))
        assertTrue(result.ok)
        assertEquals(1, host.backgroundSends.size)
        assertEquals(2, host.commands.size)
        assertEquals(1, host.foregroundBegins)
    }

    @Test fun backgroundSendExceptionIsTreatedAsMaybeSent() {
        val host = FakeHost().apply {
            backgroundReady = true
            backgroundFrames += functionFrame("文件传输助手")
            backgroundSendThrows = true
        }
        val result = WechatSend(host).run(request("文件传输助手"))
        assertFalse(result.ok)
        assertTrue(result.sent)
        assertTrue(result.failure!!.contains("可能已发出"))
        assertTrue(host.commands.isEmpty())
        assertEquals(0, host.foregroundBegins)
    }

    @Test fun backgroundSendAfterPressDoesNotFallBack() {
        val host = FakeHost().apply {
            backgroundReady = true
            backgroundFrames += functionFrame("文件传输助手")
            backgroundSendResults += WechatBackgroundSend(false, true, "已按发送，但未确认 ChattingUI")
        }
        val result = WechatSend(host).run(request("文件传输助手"))
        assertFalse(result.ok)
        assertTrue(result.sent)
        assertTrue(result.failure!!.contains("ChattingUI"))
        assertEquals(1, host.backgroundSends.size)
        assertTrue(host.commands.isEmpty())
        assertEquals(0, host.foregroundBegins)
    }

    @Test fun foregroundFailureStillReleasesWakeLockAndReturnsToDsh() {
        val host = FakeHost().apply {
            shellResults += WechatShellResult(true, false, "DSH_WECHAT_NOT_FOREGROUND")
        }
        val result = WechatSend(host).run(request("文件传输助手"))
        assertFalse(result.ok)
        assertEquals(1, host.commands.size)
        assertEquals(1, host.foregroundBegins)
        assertEquals(1, host.foregroundEnds)
        assertEquals(1, host.returnsToDsh)
    }

    @Test fun foregroundWakeLockFailureStopsBeforeTouchingTheScreen() {
        val host = FakeHost().apply { foregroundBeginOk = false }
        val result = WechatSend(host).run(request("文件传输助手"))
        assertFalse(result.ok)
        assertTrue(result.failure!!.contains("WakeLock"))
        assertTrue(host.commands.isEmpty())
        assertEquals(1, host.foregroundBegins)
        assertEquals(0, host.foregroundEnds)
        assertEquals(0, host.returnsToDsh)
    }
}
