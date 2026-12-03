package io.github.ccch1mneyyy.dsh_app.phone

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** 归一化与第一项选择的表驱动测试；不依赖 Android。 */
class WechatNameTest {
    @Test fun normalizationTable() {
        val cases = listOf(
            "小甜甜❤️" to "小甜甜",
            "小甜甜（客户）" to "小甜甜客户",
            "小甜甜(客户)" to "小甜甜客户",
            "小甜甜 ❤️‍🔥" to "小甜甜",
            "  小 甜 甜  " to "小甜甜",
            "文件传输助手" to "文件传输助手",
            "ABC" to "abc",
            "Test-123" to "test123",
            "①" to "1",
            "A·B" to "ab",
            "Ｆｕｌｌ" to "full",
            "e\u0301" to "é",
            "小甜甜\u200D👩" to "小甜甜",
            "小甜甜\uFE0F" to "小甜甜",
            "🎉🎉" to "",
        )
        for ((raw, expected) in cases) assertEquals(raw, expected, WechatName.normalize(raw))
    }

    @Test fun exactMatchNeverContains() {
        assertEquals(WechatName.normalize("小甜甜❤️"), WechatName.normalize("小甜甜"))
        assertNotEquals(WechatName.normalize("小甜甜（客户）"), WechatName.normalize("小甜甜"))
        assertNotEquals(WechatName.normalize("文件传输助手2"), WechatName.normalize("文件传输助手"))
    }

    @Test fun firstResultPrefersRowAtTapCoordinateAndNearestGroup() {
        val function = WechatResults.first(listOf(
            line("搜索网络结果", 330, 370),
            line("功能", 410, 440),
            line("文件传输助手", 450, 490),
        ))
        assertEquals("文件传输助手", function?.text)
        assertEquals(WechatRowKind.FUNCTION, function?.kind)

        val contact = WechatResults.first(listOf(
            line("搜索网络结果", 300, 330),
            line("功能", 350, 380),
            line("联系人", 410, 440),
            line("小甜甜", 450, 490),
        ))
        assertEquals("小甜甜", contact?.text)
        assertEquals(WechatRowKind.CONTACT, contact?.kind)

        val suggestion = WechatResults.first(listOf(
            line("搜索网络结果", 410, 440),
            line("小甜甜", 450, 490),
        ))
        assertEquals("小甜甜", suggestion?.text)
        assertEquals(WechatRowKind.SUGGESTION, suggestion?.kind)

        val unknown = WechatResults.first(listOf(line("小甜甜", 450, 490)))
        assertEquals(WechatRowKind.UNKNOWN, unknown?.kind)
    }

    @Test fun firstResultRejectsRowsOutsideTapBand() {
        assertNull(WechatResults.first(listOf(line("小甜甜", 620, 660))))
        assertNull(WechatResults.first(listOf(line("小甜甜", 520, 560))))
        assertNull(WechatResults.first(listOf(line("联系人", 430, 470), line("小甜甜", 520, 560))))
        assertNull(WechatResults.first(emptyList()))
    }

    @Test fun confirmationWordsCancelBeforeConfirm() {
        assertEquals(WechatConfirmation.CONFIRM, WechatConfirmationWords.classify("确认"))
        assertEquals(WechatConfirmation.CONFIRM, WechatConfirmationWords.classify("发送吧"))
        assertEquals(WechatConfirmation.CONFIRM, WechatConfirmationWords.classify("对，发送"))
        assertEquals(WechatConfirmation.CANCEL, WechatConfirmationWords.classify("不对"))
        assertEquals(WechatConfirmation.CANCEL, WechatConfirmationWords.classify("取消"))
        assertEquals(WechatConfirmation.CANCEL, WechatConfirmationWords.classify("不是"))
        assertEquals(WechatConfirmation.CANCEL, WechatConfirmationWords.classify("别发"))
        assertEquals(WechatConfirmation.CANCEL, WechatConfirmationWords.classify("对不起"))
        assertEquals(WechatConfirmation.CANCEL, WechatConfirmationWords.classify("不行"))
        assertEquals(WechatConfirmation.CANCEL, WechatConfirmationWords.classify("没有"))
        assertEquals(WechatConfirmation.AMBIGUOUS, WechatConfirmationWords.classify("今天天气不错"))
        assertEquals(WechatConfirmation.AMBIGUOUS, WechatConfirmationWords.classify(""))
        assertTrue(WechatConfirmationWords.classify("不确认") == WechatConfirmation.CANCEL)
    }

    private fun line(text: String, top: Int, bottom: Int) =
        WechatOcrLine(text, 100, top, 800, bottom)
}
