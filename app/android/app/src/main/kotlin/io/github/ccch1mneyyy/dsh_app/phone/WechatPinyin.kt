package io.github.ccch1mneyyy.dsh_app.phone

import android.os.Build
import java.text.Normalizer

/**
 * 名称转微信搜索用的全拼。Android ICU 的 Han-Latin 转写；系统低于 Android 10 或 ICU
 * 不可用时返回 null，由调用方要求显式 `pinyin`，不猜。
 */
object WechatPinyin {
    /** ICU 对多音字可能选错；最常见的微信内置功能先固定正确读法。 */
    private val KNOWN = mapOf("文件传输助手" to "wenjianchuanshuzhushou")

    /**
     * 微信搜索可以试的几个拼音：整名，以及按标点/空格切开后每一段的拼音。
     * 好友备注里带标点（如「宋甜甜·客户」）时，整名拼音可能匹配不到，分段拼音通常能搜到。
     */
    fun variants(name: String): List<String> {
        val out = LinkedHashSet<String>()
        of(name)?.let { out.add(it) }
        val segments = name.split(Regex("[^\\p{L}\\p{N}]+"))
            .filter { it.isNotBlank() }
            .sortedByDescending { it.length }
        for (segment in segments) {
            of(segment)?.let { out.add(it) }
        }
        return out.toList()
    }

    fun of(name: String): String? {
        KNOWN[WechatName.normalize(name)]?.let { return it }
        // 纯 ASCII 名称直接去掉分隔符/大小写；中文名才走 ICU 转写。
        if (name.all { it.code < 0x80 }) {
            return WechatName.normalize(name).takeIf { it.isNotEmpty() && it.length <= 64 }
        }
        if (Build.VERSION.SDK_INT < 29) return null
        return try {
            val transliterator = android.icu.text.Transliterator.getInstance("Han-Latin")
            val latin = transliterator.transliterate(name)
            // Han-Latin 带声调；NFD 拆出声调符号后丢掉，只保留 a-z0-9。
            val nfd = Normalizer.normalize(latin, Normalizer.Form.NFD)
            val out = StringBuilder(nfd.length)
            var i = 0
            while (i < nfd.length) {
                val cp = nfd.codePointAt(i)
                i += Character.charCount(cp)
                if (Character.getType(cp) == Character.NON_SPACING_MARK.toInt()) continue
                if (cp in 'a'.code..'z'.code || cp in 'A'.code..'Z'.code || cp in '0'.code..'9'.code) {
                    out.appendCodePoint(Character.toLowerCase(cp))
                }
            }
            out.toString().takeIf { it.isNotEmpty() && it.length <= 64 }
        } catch (_: Throwable) {
            null
        }
    }
}
