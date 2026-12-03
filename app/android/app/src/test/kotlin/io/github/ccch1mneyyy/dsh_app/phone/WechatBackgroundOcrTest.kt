package io.github.ccch1mneyyy.dsh_app.phone

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** 后台屏 screen 文本里的本机 OCR 行解析、坐标归一化，以及盲发命令的安全顺序。 */
class WechatBackgroundOcrTest {
    private val sample = """
        屏幕 b1 · 后台屏 · 微信 · 竖屏 · 键盘弹出 · 共 0 项
        本机文字区域（截图像素 720×1600）：V 编号不是 tap 的原生 id；坐标仅供 tap_xy。
        V1 "搜索网络结果" box=[30,180,300,220) point=(100,200)
        V2 "功能" box=[30,250,180,290) point=(100,270)
        V3 "文件传输助手" box=[100,300,500,340) point=(300,320)
    """.trimIndent()

    @Test fun parsesScreenshotSizeAndBoxesWithoutChangingText() {
        assertEquals(720 to 1600, WechatBackgroundOcr.size(sample))
        val frame = WechatBackgroundOcr.frame(sample) as WechatOcrFrame.Lines
        assertEquals(720, frame.width)
        assertEquals(1600, frame.height)
        assertEquals(3, frame.lines.size)
        assertEquals(WechatOcrLine("文件传输助手", 100, 300, 500, 340), frame.lines[2])
    }

    @Test fun missingSizeOrLinesFailsClosed() {
        assertTrue(WechatBackgroundOcr.frame("没有文字") is WechatOcrFrame.Unavailable)
        assertTrue(WechatBackgroundOcr.frame(
            "本机文字区域（截图像素 720×1600）：\n没有 V 行",
        ) is WechatOcrFrame.Unavailable)
        assertEquals(null, WechatBackgroundOcr.size("截图像素 0×1600"))
    }

    @Test fun scalesBackgroundRowsToTheForegroundBaselineBeforeMatching() {
        val frame = WechatBackgroundOcr.frame(sample) as WechatOcrFrame.Lines
        val scaled = WechatOcrScale.toBaseline(frame) as WechatOcrFrame.Lines
        assertEquals(WechatSend.BASE_WIDTH, scaled.width)
        assertEquals(WechatSend.BASE_HEIGHT, scaled.height)
        // 720x1600 的 y=300 对应 1080x2420 的 y≈465；第一项规则保持原样。
        val pick = WechatResults.first(scaled.lines)
        assertNotNull(pick)
        assertEquals("文件传输助手", pick!!.text)
        assertEquals(WechatRowKind.FUNCTION, pick.kind)
    }

    @Test fun mapsBaselineCoordinatesToTheActualBackgroundScreenshot() {
        assertEquals(360 to 307, WechatOcrScale.toScreen(540, 465, 720, 1600))
        assertEquals(608 to 130, WechatOcrScale.toScreen(912, 197, 720, 1600))
        assertEquals(360 to 1479, WechatOcrScale.toScreen(540, 2237, 720, 1600))
        assertEquals(null, WechatOcrScale.toScreen(540, 465, 0, 1600))
    }
}
