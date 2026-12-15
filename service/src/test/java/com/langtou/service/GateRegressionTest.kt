package com.langtou.service

import com.langtou.api.TranslationResult
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File

/**
 * 真实语料回归：把 MH3G 的整句定稿包喂给端上同一套闸门，结果必须和 PC 侧生成时的统计一致。
 *
 * 这条测试的意义在于"两端判定必须同源"：如果 PC 上算出可注入、手机上却被拒，
 * 换设备导入后界面会一片绿、实际却藏着画不出来的字——这正是最初翻车的形式。
 */
class GateRegressionTest {

    private val unesc = { s: String ->
        if (!s.contains('\\')) s else buildString {
            var i = 0
            while (i < s.length) {
                if (s[i] == '\\' && i + 1 < s.length) {
                    append(when (s[i + 1]) { 't' -> '\t'; 'n' -> '\n'; else -> s[i + 1] })
                    i += 2
                } else {
                    append(s[i]); i++
                }
            }
        }
    }

    @Test
    fun `MH3G 定稿包在端上闸门下的通过率与 PC 一致`() {
        val file = listOf(
            File("bundles/wiiu-0005000010104d00.ltu"),
            File(rootDirOf(), "bundles/wiiu-0005000010104d00.ltu"),
        ).firstOrNull { it.isFile }
        assumeTrue("缺少 bundles/wiiu-0005000010104d00.ltu，跳过真实语料回归", file != null)

        val fold = LinkedHashMap<Char, String>()
        val rewrite = ArrayList<Pair<String, String>>()
        val units = ArrayList<Triple<Int, String, String>>()

        file!!.readLines(Charsets.UTF_8).forEach { line ->
            if (line.isEmpty()) return@forEach
            val c = line.split('\t').map { unesc(it) }
            when (c[0]) {
                "fold" -> if (c.size >= 3 && c[1].isNotEmpty()) fold[c[1][0]] = c[2]
                "rewrite" -> if (c.size >= 3 && c[1].isNotEmpty()) rewrite += c[1] to c[2]
                "unit" -> if (c.size >= 5) units += Triple(c[1].toIntOrNull() ?: 3, c[3], c[4])
            }
        }
        assumeTrue("语料包为空", units.isNotEmpty())

        // 语料包里没有实测字形集，所以走 Shift_JIS 代理判据；真机上模拟器会补报实测集。
        val policy = Policy(null, fold, rewrite)
        val bad = units.map { it to policy.finalise(it.second, it.third) }.filter { !it.second.injectable }

        if (bad.isNotEmpty()) {
            val report = StringBuilder("uninjectable=${bad.size}/${units.size}\n")
            bad.forEach { report.appendLine("REJ\t${it.first.second}\t${it.first.third}\t${it.second.missing}") }
            bad.flatMap { it.second.missing.toList() }.groupingBy { it }.eachCount()
                .entries.sortedByDescending { it.value }
                .forEach { report.appendLine("MISS\t${it.key}\tU+${it.key.code.toString(16).uppercase().padStart(4, '0')}\t${it.value}") }
            val out = File(rootDirOf(), "build/gate-diff.txt")
            out.parentFile?.mkdirs()
            out.writeText(report.toString(), Charsets.UTF_8)
        }

        // 核心不变式：导入的定稿必须全部可注入。
        // 不合格不会报错，只会让那一行在手机上静默退回日文——当初 79 条「黑」正是这样漏掉的
        // （PC 用 .NET CP932 判定，比端上的 SHIFT_JIS 宽，所以 status 只能由端上来定）。
        assertTrue(
            "有 ${bad.size} 条定稿画不出来，详见 build/gate-diff.txt：" +
                bad.take(5).joinToString(" | ") { "${it.first.third}[${it.second.missing}]" },
            bad.isEmpty(),
        )
    }

    /** 假名是硬规则：图集画得出也不行，必须全汉字（音译用借字）。 */
    @Test
    fun `定稿里不应残留假名`() {
        val file = bundleFile() ?: return
        val kana = Regex("[\\u3040-\\u30fa]")
        val leaked = file.readLines(Charsets.UTF_8)
            .filter { it.startsWith("unit") }
            .map { it.split('\t') }
            .filter { it.size >= 5 && kana.containsMatchIn(unescape(it[4])) }
        assertTrue("有 ${leaked.size} 条含假名：" + leaked.take(3).joinToString(" | "), leaked.isEmpty())
    }

    /** 折叠表里不许有自映射或空键——那会让词表装载时静默丢条目。 */
    @Test
    fun `折叠表自洽`() {
        val file = bundleFile() ?: return
        val fold = file.readLines(Charsets.UTF_8)
            .filter { it.startsWith("fold") }
            .map { it.split('\t') }
            .filter { it.size >= 3 }
            .map { unescape(it[1]) to unescape(it[2]) }
        assertEquals("折叠键必须是单字符", 0, fold.count { it.first.length != 1 })
        assertEquals("不允许自映射", 0, fold.count { it.first == it.second })
        // 目标若本身又是键，折叠需要两跳才落到图集字形，单次替换画不出来。
        val keys = fold.map { it.first }.toSet()
        val chained = fold.filter { (_, v) -> v.any { c -> c.toString() in keys } }
        assertTrue("存在折叠链：" + chained.take(3), chained.isEmpty())
    }

    private fun bundleFile(): File? = listOf(
        File("bundles/wiiu-0005000010104d00.ltu"),
        File(rootDirOf(), "bundles/wiiu-0005000010104d00.ltu"),
    ).firstOrNull { it.isFile }

    private fun unescape(s: String): String {
        if (!s.contains('\\')) return s
        val sb = StringBuilder()
        var i = 0
        while (i < s.length) {
            if (s[i] == '\\' && i + 1 < s.length) {
                sb.append(when (s[i + 1]) { 't' -> '\t'; 'n' -> '\n'; else -> s[i + 1] })
                i += 2
            } else {
                sb.append(s[i]); i++
            }
        }
        return sb.toString()
    }

    private fun rootDirOf(): File {
        // 单元测试的工作目录是模块目录，仓库根在上一层。
        return File(".").canonicalFile.parentFile ?: File(".")
    }
}
