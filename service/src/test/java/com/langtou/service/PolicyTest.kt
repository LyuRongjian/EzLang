package com.langtou.service

import com.langtou.api.TranslationResult
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 闸门回归测试。
 *
 * 这几条对应真机上踩过的坑，语义被固定在这里，改管线时不会悄悄退化：
 * 折叠与整词的匹配顺序、被折叠吃掉的词表目标、假名即使能编码也必须拒绝。
 */
class PolicyTest {

    private val foldOnly = mapOf('击' to "撃", '獵' to "猟")

    @Test
    fun `词表在折叠之后仍然命中`() {
        // 键写的是图集里的日文字形「撃」，模型输出的是简体「击」。
        // 旧实现只在折叠前匹配，这类条目一直是死的。
        val p = Policy(null, foldOnly, listOf("反撃" to "逆撃"))
        assertEquals("逆撃", p.normalise("反击"))
    }

    @Test
    fun `目标会被折叠改写时整条作废`() {
        // 目标词自己还会被折叠表改写，说明写的不是图集最终形态：丢弃，不静默变形。
        val p = Policy(
            null, mapOf('檯' to "台", '击' to "撃"),
            listOf("柜台" to "櫃檯", "柜台" to "櫃台"),
        )
        assertEquals(1, p.droppedRewrites)
        assertEquals("櫃台", p.normalise("柜台"))
    }

    @Test
    fun `自指的词规则整条作废`() {
        // 真机事故：删字折叠 `吧→''` 把 `吧台→櫃台` 的键塌成 `台`，而 `台` 就落在目标 `櫃台` 里，
        // 于是每回刷一次句子里多一个「櫃」（櫃柜台→櫃櫃櫃台→…）。字仍画得出，通过率断言看不见，
        // 只有"键不得是目标的子串"和幂等断言拦得住。
        val self = Policy(null, emptyMap(), listOf("台" to "櫃台"))
        assertEquals(1, self.droppedRewrites)
        assertEquals("柜台", self.normalise("柜台"))

        // 删除映射不是折叠：模拟器的加载器只认单字符目标，这些行一直是死条目，端上同口径忽略。
        val delete = Policy(null, mapOf('吧' to ""), emptyList())
        assertEquals(1, delete.ignoredFolds)
        assertEquals("吧台", delete.normalise("吧台"))
    }

    @Test
    fun `长词优先，短词不得把长词切碎`() {
        val p = Policy(null, emptyMap(), listOf("突" to "A", "カウンター突" to "反撃突刺"))
        assertEquals("反撃突刺", p.normalise("カウンター突"))
        assertEquals("A", p.normalise("突"))
    }

    @Test
    fun `假名即使能编码也必须拒绝`() {
        val p = Policy(null, foldOnly, emptyList())
        // 折叠把简体换成图集里的日文字形，文本被改写，状态是 FOLDED 而不是 READY。
        val r = p.finalise("その怪物を倒せ", "那个怪物反击")
        assertEquals(TranslationResult.FOLDED, r.status)
        assertEquals("那个怪物反撃", r.text)

        val kana = p.finalise("その怪物を倒せ", "那個怪")
        assertEquals(TranslationResult.READY, kana.status)
        val leaked = p.finalise("その怪物を倒せ", "那個怪物を倒せ")
        assertEquals(TranslationResult.REJECTED, leaked.status)
        assertTrue(leaked.missing.contains('を'))
    }

    @Test
    fun `中点与长音不算假名`() {
        val p = Policy(null, foldOnly, emptyList())
        val r = p.finalise("彩鳥・クルペッコの狩猟！", "彩鳥・庫爾佩科狩猟！")
        assertEquals("", r.missing)
        assertTrue(r.injectable)
    }

    @Test
    fun `上报字形集后按实测判定`() {
        val atlas = ("反击撃櫃猟彩鳥庫爾佩科狩！" + "、。").toSet()
        val p = Policy(atlas, foldOnly, emptyList())
        val ok = p.finalise("x", "反击！")
        assertEquals("", ok.missing)
        // 图集里没有「打」，即使 Shift_JIS 能编码也必须拒绝。
        val bad = p.finalise("x", "打撃！")
        assertEquals(TranslationResult.REJECTED, bad.status)
        assertEquals("打", bad.missing)
        assertEquals(TranslationResult.QUALITY_LIKELY_OK, ok.quality)
    }

    @Test
    fun `未上报字形集时结果标记为待复核`() {
        val p = Policy(null, foldOnly, emptyList())
        val r = p.finalise("x", "反击")
        assertEquals(TranslationResult.QUALITY_NEEDS_REVIEW, r.quality)
        assertFalse(r.missing.isNotEmpty())
    }

    @Test
    fun `纯拉丁与数字不必送翻`() {
        val p = Policy(null, foldOnly, emptyList())
        assertFalse(p.needsTranslation("HP 100/250"))
        assertFalse(p.needsTranslation("%s"))
        assertTrue(p.needsTranslation("モンスター Hunter"))
    }

    @Test
    fun `术语切段把定译占位`() {
        val p = Policy(null, foldOnly, emptyList())
        val pieces = p.segmentByGlossary("リオレイアを狩猟する", listOf("リオレイア" to "雌火龙"))
        // 命中的定译必须是独立片段，不被送进模型。
        assertTrue(pieces.any { it.second && it.first == "雌火龙" })
        assertTrue(pieces.first { it.second }.first.isNotEmpty())
    }
}
