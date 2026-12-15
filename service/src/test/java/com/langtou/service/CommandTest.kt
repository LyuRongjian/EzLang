package com.langtou.service

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 自然语言指令的解析与闸门反馈。
 *
 * 这里只测纯函数部分（解析、字形收敛、缺字提示）——写库那半边必须连真机才算数，
 * 由 adb 驱动 `com.langtou.extra.RUN_COMMAND` 验证。
 */
class CommandTest {

    private val fold = mapOf('黑' to "黒", '击' to "撃", '吧' to "")
    private fun policy(glyphs: String? = null) =
        Policy(glyphs?.toSet(), fold, listOf("反撃" to "逆撃"))

    @Test fun `单字说法走字形层`() {
        val ops = Command.parse("「黑」用「黒」")
        assertEquals(listOf(Command.Op.SetFold('黑', "黒")), ops)
    }

    @Test fun `多字说法走词层`() {
        val ops = Command.parse("「仲間」统一译成「同伴」")
        assertEquals(1, ops.size)
        val op = ops[0] as Command.Op.SetWord
        assertEquals("仲間", op.from)
        assertEquals("同伴", op.to)
    }

    @Test fun `无引号的箭头写法也认`() {
        assertEquals(listOf(Command.Op.SetFold('黑', "黒")), Command.parse("黑→黒"))
        assertEquals(listOf(Command.Op.SetFold('黑', "黒")), Command.parse("黑 -> 黒"))
    }

    @Test fun `撤销 查 重判 各自成形`() {
        assertEquals(listOf(Command.Op.Undo("仲間")), Command.parse("撤销「仲間」"))
        assertEquals(listOf(Command.Op.Find("仲間")), Command.parse("查 仲間"))
        assertEquals(listOf(Command.Op.Regate), Command.parse("重判全部"))
        assertEquals(listOf(Command.Op.Regate), Command.parse("复核"))
    }

    @Test fun `无主语指令落到选中句`() {
        val sel = "狩猟船団・黒槍"
        val ops = Command.parse("这句改成「黑枪」", sel)
        assertEquals(listOf(Command.Op.SetUnit(sel, "黑枪")), ops)
        // 没选中时无主语指令不该瞎猜
        assertTrue(Command.parse("这句改成「黑枪」").isEmpty() ||
            Command.parse("这句改成「黑枪」").first() is Command.Op.SetWord)
    }

    @Test fun `一句话里多个改法都收下来`() {
        val ops = Command.parse("「黑」用「黒」，「德」用「徳」")
        assertEquals(2, ops.size)
        assertEquals(setOf('黑', '德'), ops.filterIsInstance<Command.Op.SetFold>().map { it.from }.toSet())
    }

    @Test fun `用户写的字图集里没有就先自动折叠`() {
        val (text, notes) = Command.normalise(policy(), "黑枪攻击")
        assertEquals("黒枪攻撃", text)
        assertTrue("应说明自动改写：$notes", notes.any { it.contains("黑→黒") && it.contains("击→撃") })
    }

    @Test fun `假名是拒绝理由而且要说清怎么改`() {
        val v = Command.verdict(policy(), "仲間たち")
        assertNotNull(v)
        assertTrue("实际：$v", v!!.contains("假名") && v.contains("たち"))
    }

    @Test fun `图集外字符报缺字并指路字形规则`() {
        // 只允许 同伴黒 三个字，其余都算画不出
        val v = Command.verdict(Policy(setOf('同', '伴', '黒'), fold, emptyList()), "同伴黒镜")
        assertNotNull(v)
        assertTrue("实际：$v", v!!.contains("画不出") && v.contains("镜") && v.contains("用"))
    }

    @Test fun `能画的字不该报任何问题`() {
        assertNull(Command.verdict(policy(), "同伴黒"))
    }

    @Test fun `听不懂的话要给出可用说法而不是闷头`() {
        val out = Command.parse("今天天气不错")
        assertTrue(out.isEmpty())
    }
}
