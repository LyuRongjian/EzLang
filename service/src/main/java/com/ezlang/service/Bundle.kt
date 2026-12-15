package com.ezlang.service

import com.ezlang.api.TranslationResult
import java.io.BufferedReader
import java.io.InputStream
import java.io.InputStreamReader
import java.io.OutputStream
import java.io.OutputStreamWriter

/**
 * 可移植语料包（`.ltu`）。
 *
 * 刻意用「一行一条、制表符分隔」的纯文本，而不是 JSON 或直接拷 SQLite 文件：
 *   - 换设备导入不依赖版本对齐，SQLite schema 一变，旧的 db 拷贝就废了；
 *   - 能 diff、能手改，甚至直接在电脑上用文本编辑器校译；
 *   - PC 端批处理产出的结果可以直接喂进来，不用先写解析器。
 *
 * 包里必须带上约束表与字形集：否则换到新设备只搬走了译文、搬不走"这些译文是怎么产出的"，
 * 遇到没见过的句子就会退化。
 */
object BundleIO {

    const val FORMAT = "EZLANG-BUNDLE"

    // 改名（LangToU -> EzLang）之前导出的包 header 是旧名，读端一并接受，免得历史备份变成砖；写端只写新名。
    const val LEGACY_FORMAT = "LANGTOU-BUNDLE"
    const val VERSION = 1

    class Report(
        var units: Int = 0,
        var fold: Int = 0,
        var glossary: Int = 0,
        var rewrite: Int = 0,
        var skipped: Int = 0,
        var conflicts: Int = 0,
        var glyphSetChars: Int = 0,
        var platform: String = "",
        var game: String = "",
    )

    fun export(
        stream: OutputStream,
        platform: String,
        gameId: String,
        title: String,
        glyphSet: String,
        fold: List<Pair<String, String>>,
        glossary: List<Pair<String, String>>,
        rewrite: List<Pair<String, String>>,
        units: List<TranslationResult>,
    ) {
        val w = OutputStreamWriter(stream, Charsets.UTF_8)
        fun row(vararg fields: String) {
            w.write(fields.joinToString("\t") { esc(it) })
            w.write("\n")
        }
        row(FORMAT, "$VERSION")
        row("meta", platform, gameId, title)
        if (glyphSet.isNotEmpty()) row("glyphset", glyphSet)
        for ((k, v) in fold) if (k.isNotEmpty()) row("fold", k, v)
        for ((k, v) in glossary) if (k.isNotEmpty()) row("glossary", k, v)
        for ((k, v) in rewrite) if (k.isNotEmpty()) row("rewrite", k, v)
        for (u in units) row("unit", u.status.toString(), u.origin, u.source, u.text, u.missing)
        w.flush()
    }

    /**
     * 导入。目标命名空间取自包内 meta —— 不让调用方指定，是为了杜绝
     * "把 A 游戏的包写进 B 游戏"这种静默错位。
     *
     * [overwrite] 默认应为 false：人工定稿是用户确认过的成果，被另一台设备上
     * 还没校完的模型结果盖掉，属于不可逆损失。
     */
    fun import(stream: InputStream, corpus: Corpus, overwrite: Boolean): Report {
        val rep = Report()
        val fold = ArrayList<Pair<String, String>>()
        val glossary = ArrayList<Pair<String, String>>()
        val rewrite = ArrayList<Pair<String, String>>()
        val units = ArrayList<TranslationResult>()
        var glyphSet: String? = null

        BufferedReader(InputStreamReader(stream, Charsets.UTF_8)).use { r ->
            val first = r.readLine() ?: throw IllegalArgumentException("空文件")
            val f = first.split('\t')
            if (f.isEmpty() || (f[0] != FORMAT && f[0] != LEGACY_FORMAT)) throw IllegalArgumentException("不是 EzLang 语料包")
            val ver = f.getOrNull(1)?.toIntOrNull() ?: 0
            if (ver > VERSION) throw IllegalArgumentException("语料包版本 $ver 高于当前支持的 $VERSION")

            while (true) {
                val line = r.readLine() ?: break
                if (line.isEmpty()) continue
                val cols = line.split('\t').map { unesc(it) }
                when (cols[0]) {
                    "meta" -> {
                        rep.platform = cols.getOrElse(1) { "" }
                        rep.game = cols.getOrElse(2) { "" }
                    }

                    "glyphset" -> {
                        glyphSet = cols.getOrNull(1).orEmpty()
                        rep.glyphSetChars = glyphSet?.length ?: 0
                    }

                    "fold" -> if (cols.size >= 3 && cols[1].isNotEmpty()) fold += cols[1] to cols[2]
                    "glossary" -> if (cols.size >= 3 && cols[1].isNotEmpty()) glossary += cols[1] to cols[2]
                    "rewrite" -> if (cols.size >= 3 && cols[1].isNotEmpty()) rewrite += cols[1] to cols[2]

                    "unit" -> {
                        if (cols.size < 5) { rep.skipped++; continue }
                        val source = cols[3]
                        if (source.isEmpty()) { rep.skipped++; continue }
                        units += TranslationResult(
                            source = source,
                            text = cols[4],
                            status = cols[1].toIntOrNull() ?: TranslationResult.PENDING,
                            missing = cols.getOrElse(5) { "" },
                            origin = cols.getOrElse(2) { TranslationResult.ORIGIN_MODEL },
                        )
                    }
                }
            }
        }

        if (rep.platform.isBlank() || rep.game.isBlank()) {
            throw IllegalArgumentException("语料包缺少 meta 行，无法确定归属的游戏")
        }
        if (units.isEmpty() && fold.isEmpty() && glossary.isEmpty() && rewrite.isEmpty()) {
            throw IllegalArgumentException("语料包里没有任何条目")
        }

        val p = rep.platform
        val g = rep.game
        // 整层替换用 setConstraints（先删后插），逐条写会慢一个数量级。
        if (fold.isNotEmpty()) corpus.setConstraints(p, g, "fold", fold)
        if (glossary.isNotEmpty()) corpus.setConstraints(p, g, "glossary", glossary)
        if (rewrite.isNotEmpty()) corpus.setConstraints(p, g, "rewrite", rewrite)
        if (!glyphSet.isNullOrEmpty()) corpus.setConstraints(p, g, "glyphset", listOf("" to glyphSet))

        for (u in units) {
            if (!u.injectable && u.status != TranslationResult.REJECTED) { rep.skipped++; continue }
            val written = if (u.origin == TranslationResult.ORIGIN_MANUAL) {
                if (u.text.isEmpty()) true else { corpus.setManual(p, g, u.source, u.text); true }
            } else {
                corpus.put(p, g, u, keepManual = !overwrite)
            }
            if (written) rep.units++ else rep.conflicts++
        }

        rep.fold = fold.size
        rep.glossary = glossary.size
        rep.rewrite = rewrite.size
        return rep
    }

    private fun esc(s: String) = s.replace("\\", "\\\\").replace("\t", "\\t").replace("\n", "\\n").replace("\r", "\\r")

    private fun unesc(s: String): String {
        if (!s.contains('\\')) return s
        val sb = StringBuilder(s.length)
        var i = 0
        while (i < s.length) {
            val c = s[i]
            if (c == '\\' && i + 1 < s.length) {
                when (val n = s[i + 1]) {
                    't' -> sb.append('\t')
                    'r' -> sb.append('\r')
                    'n' -> sb.append('\n')
                    '\\' -> sb.append('\\')
                    else -> sb.append(n)
                }
                i += 2
            } else {
                sb.append(c)
                i++
            }
        }
        return sb.toString()
    }
}
