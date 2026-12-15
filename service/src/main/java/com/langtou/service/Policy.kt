package com.langtou.service

import com.langtou.api.TranslationResult

/**
 * 译文收敛管线。与模型无关：任何后端（llama.cpp / ML Kit / 以后换型）的输出都走这里，
 * 因为它要解决的不是"翻得准不准"，而是"游戏能不能把这个字画出来"。
 *
 * 三条从旧实现带出来的硬规则，改之前先读注释——都是真机或回归测试踩出来的：
 *   1. 整词表必须在**折叠后**匹配；只匹配折叠前文本会让日形键全部失效
 *      （MT3 输出简体 `刺击`，`击→撃` 发生在折叠之后，键写 `反撃` 就永远命中不了）。
 *   2. 目标词若会被折叠表改写，整条丢弃，不许静默变形
 *      （`柜台→吧台` 会因为 `吧→''` 变成 `台`）。
 *   3. 键在装载时统一折叠一次，匹配只跑一轮；跑两轮会把上一轮写进去的定译再切碎。
 */
class Policy(
    /** 模拟器实测上报的字形集；为 null 时退回 Shift_JIS 代理判据。 */
    private val glyphSet: Set<Char>?,
    /** 字符折叠表：键是模型可能吐出的字，值是图集里有的字；空串表示删掉该字。 */
    rawFold: Map<Char, String>,
    /** 整词改写表：译文→译文。 */
    rawRewrite: List<Pair<String, String>>,
) {

    /**
     * 折叠表：只接受单字符目标。
     *
     * 模拟器的折叠加载器本来就要求 `parts[1].length == 1`（真包里 `吧→''` 那 6 条在那边一直是死条目），
     * 而这里若容忍多字符目标，它就成了"藏在字形层里的整词规则"——既绕开词规则的自指校验，
     * 又让两端算出的字形不是同一套。真包里就混过一条 `构→構造`。
     */
    private val fold: Map<Char, String> = rawFold.filterValues { it.length == 1 }

    private val rewrite: List<Pair<String, String>>

    /** 因规则 2/3 被丢弃的词表条数，用于诊断"为什么我加的词条没生效"。 */
    var droppedRewrites = 0
        private set

    /** 因目标不是单字符而被忽略的字形规则数（这类条目本该写成整词规则）。 */
    var ignoredFolds = 0
        private set

    /** 折叠后撞键而被忽略的条数（先到先得，不静默覆盖）。 */
    var collidedRewrites = 0
        private set

    init {
        ignoredFolds = rawFold.size - fold.size
        val kept = LinkedHashMap<String, String>(rawRewrite.size)
        var dropped = 0
        var collided = 0
        for ((from, to) in rawRewrite) {
            if (from.isEmpty() || from == to) continue
            if (foldOne(to) != to) { dropped++; continue }
            // 规则 3：键在装载时就折叠。作者可能写简体 `反击`，也可能写图集字形 `反撃`，
            // 折叠后统一成图集里真实出现的形式，匹配就只需一轮扫描。
            // 旧实现靠"跑两轮"补这个洞，代价是第二轮会把上一轮刚写进去的定译再切一次。
            val key = foldOne(from)
            if (key.isEmpty() || key == to) { dropped++; continue }
            // 规则 2b：键被折叠缩短后若仍是目标词的子串，该规则会**套在自己产物上**。
            // 真机事故：折叠表里有 `吧→''`（删字），于是 `吧台→櫃台` 的键折叠成 `台`，
            // 变成 `台→櫃台`；每次回刷都在句子里多写一个「櫃」（櫃柜台→櫃櫃櫃台→…无界增长）。
            // 这类键不是"错"的规则，而是被删字折叠**改变语义**的规则，只能整条丢弃。
            if (key in to) { dropped++; continue }
            if (kept.containsKey(key)) { collided++; continue }
            kept[key] = to
        }
        droppedRewrites = dropped
        collidedRewrites = collided
        // 长词优先，否则 `突き` 会抢在 `カウンター突き` 之前把它切碎。
        rewrite = kept.entries.sortedByDescending { it.key.length }.map { it.key to it.value }
    }

    /** 供指令层解释"为什么我写的字被改了"：只看字形表，不含词表。 */
    fun rewrites(c: Char): Boolean = fold.containsKey(c) && fold[c] != c.toString()
    fun folded(c: Char): String = fold[c] ?: c.toString()

    private fun foldOne(s: String): String {        if (s.isEmpty() || fold.isEmpty()) return s
        val sb = StringBuilder(s.length)
        for (c in s) {
            val m = fold[c]
            if (m == null) sb.append(c) else sb.append(m)
        }
        return sb.toString()
    }

    /**
     * 折叠 → 整词，各一次。
     *
     * 顺序不能反，也不需要第二轮：键在装载时已折叠过，所以折叠后的文本必然能用同一套键匹配；
     * 目标已被规则 2 保证不受折叠影响，因此整词之后无需再折叠。
     */
    fun normalise(text: String): String = applyWords(foldOne(text))

    /**
     * 一次性左到右扫描，命中即消费，**不再扫描替换进来的内容**。
     *
     * 逐条 `replace` 是错的：`カウンター突→反撃突刺` 之后，短词条 `突` 会把刚写入的
     * 定译再切一遍，产出 `反撃A刺` 这种垃圾。词表几百条时这个坑几乎必然踩到。
     * 复杂度 O(字符数 × 词条数)，几百条规模够用；再大就换 Aho-Corasick。
     */
    private fun applyWords(s: String): String {
        if (s.isEmpty() || rewrite.isEmpty()) return s
        val sb = StringBuilder(s.length)
        var i = 0
        while (i < s.length) {
            var matched = false
            for ((from, to) in rewrite) {
                // rewrite 已按长度降序，第一个匹配就是最长匹配。
                if (s.startsWith(from, i)) {
                    sb.append(to)
                    i += from.length
                    matched = true
                    break
                }
            }
            if (!matched) {
                sb.append(s[i])
                i++
            }
        }
        return sb.toString()
    }

    /**
     * 不可渲染字符：图集画不出来的，以及规则上禁止的假名。
     *
     * 假名单独说：它们**能**被 Shift_JIS 编码，所以不能靠字形集挡掉。
     * 用户要求译文一律用汉字（音译也用借字），假名出现就意味着模型没被约束住，
     * 必须退回重译，而不是"能显示就放过"。
     */
    fun missing(text: String): String {
        if (text.isEmpty()) return ""
        val set = glyphSet
        val miss = LinkedHashSet<Char>()
        for (c in text) {
            if (c.isWhitespace()) continue
            if (c in KANA_LETTERS) { miss.add(c); continue }
            if (set != null) {
                if (c !in set) miss.add(c)
            } else if (!jisEncodable(c)) {
                miss.add(c)
            }
        }
        return miss.joinToString("")
    }

    /**
     * 代理判据：Shift_JIS 可编码 ≈ 日版游戏图集有该字模。是猜测，不是事实。
     * canEncode 会消费编码器状态，用完必须 reset。
     */
    @Synchronized
    private fun jisEncodable(c: Char): Boolean {
        if (c.code <= 0x7F) return true
        if (c in PUNCT) return true
        val enc = jisEncoder ?: return true
        return try {
            enc.reset().canEncode(c)
        } catch (t: Exception) {
            true
        }
    }

    /**
     * 把后端原始输出加工成可注入结果。
     *
     * 术语表不在此处强行回填：定译是在调用模型**之前**靠切段保证的（见 [segmentByGlossary]），
     * 事后替换无法知道该把词插到哪个位置，硬塞只会产出语法不通的句子。这里只负责核验。
     */
    fun finalise(source: String, modelText: String): TranslationResult {
        if (modelText.isBlank()) {
            return TranslationResult(source, "", TranslationResult.REJECTED, origin = TranslationResult.ORIGIN_MODEL)
        }
        val text = normalise(modelText)
        val miss = missing(text)
        return when {
            miss.isEmpty() -> TranslationResult(
                source = source,
                text = text,
                status = if (text != modelText) TranslationResult.FOLDED else TranslationResult.READY,
                origin = TranslationResult.ORIGIN_MODEL,
                // 用代理判据时一律标待复核：我们没有真的确认图集能画。
                quality = if (glyphSet == null) TranslationResult.QUALITY_NEEDS_REVIEW else TranslationResult.QUALITY_LIKELY_OK,
            )

            else -> TranslationResult(
                source = source,
                text = text,
                status = TranslationResult.REJECTED,
                missing = miss,
                origin = TranslationResult.ORIGIN_MODEL,
                quality = TranslationResult.QUALITY_NEEDS_REVIEW,
            )
        }
    }

    /**
     * 术语切段：命中术语的位置把原文切开，定译直接占位，只把片段送进模型。
     * 返回 (片段, 是否定译) 序列。这是"ML Kit 不能被提示"那套做法的通用化版本，
     * 对任何后端都成立，包括不支持指令的编码器-解码器模型。
     */
    fun segmentByGlossary(source: String, glossary: List<Pair<String, String>>): List<Pair<String, Boolean>> {
        if (glossary.isEmpty()) return listOf(source to false)
        val pieces = ArrayList<Pair<String, Boolean>>()
        var rest = source
        var guard = 0
        while (guard++ < MAX_SEGMENTS && rest.isNotEmpty()) {
            var at = -1
            var hit: Pair<String, String>? = null
            // glossary 已按长度降序取出，同位置取最长匹配，避免短词截断长词。
            for (entry in glossary) {
                val found = rest.indexOf(entry.first)
                if (found in 0 until at || (found >= 0 && at < 0)) { at = found; hit = entry }
            }
            val matched = hit ?: break
            if (at > 0) pieces += rest.substring(0, at) to false
            pieces += matched.second to true
            rest = rest.substring(at + matched.first.length)
        }
        if (pieces.isEmpty()) return listOf(source to false)
        if (rest.isNotEmpty()) pieces += rest to false
        return pieces
    }

    /** 片段是否需要送翻：含假名或汉字才翻，拉丁/数字/标点原样保留。 */
    fun needsTranslation(piece: String): Boolean = piece.any {
        it in '぀'..'ヺ' || it.code in 0x4E00..0x9FFF || it.code in 0x3400..0x4DBF
    }

    private companion object {
        const val MAX_SEGMENTS = 24

        // 中日韩通用标点，Shift_JIS 里本就有，不该算缺字。
        // 注意 ・(0x30FB) 与 ー(0x30FC) 落在假名码位区之外，所以中点/长音不会被误判成假名。
        val PUNCT: Set<Char> by lazy {
            setOf('ー', '・', '、', '。', '！', '？', '「', '」', '『', '』', '（', '）', '…', '＝', '※', '：', '；', '·', '×', '÷', '％', '“', '”', '‘', '’')
        }

        /** 真正的假名字母：全角平/片假名 + 半角片假名。 */
        val KANA_LETTERS: Set<Char> by lazy {
            val s = LinkedHashSet<Char>()
            for (c in 'ぁ'..'ヺ') s.add(c)
            for (c in 'ｱ'..'ﾝ') s.add(c)
            s
        }

        val jisEncoder: java.nio.charset.CharsetEncoder? by lazy {
            runCatching { java.nio.charset.Charset.forName("SHIFT_JIS").newEncoder() }.getOrNull()
        }
    }
}
