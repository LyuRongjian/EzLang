package com.ezlang.service

import com.ezlang.api.TranslationResult

/**
 * 手机上用一句话改翻译。
 *
 * 这里刻意不碰模型：手机上要改的是**约束层和定稿**，不是让 1GB 出头的模型在手机重跑一遍。
 * 判定标准也只有一条——改完之后游戏能不能把字画出来。所以每条指令的产出都要过端上闸门，
 * 并且自动替用户把图集里没有的字形改写掉（手机上敲 `黑` 是常态，图集里只有 `黒`）。
 */
object Command {

    /** 待执行的意图。target/source 都还没做字形收敛，收敛在执行时按当时的折叠表算。 */
    sealed interface Op {
        /** 整句定稿：source 必须是语料里出现过的原文。 */
        data class SetUnit(val source: String, val final: String) : Op

        /** 词层规则（rewrite），并回溯重写所有命中的既有译文。 */
        data class SetWord(val from: String, val to: String, val retro: Boolean) : Op

        /** 术语层（glossary）：切段送模型时整词保护。 */
        data class SetGlossary(val from: String, val to: String) : Op

        /** 字形层（fold）：单字，改完回溯重刷全语料。 */
        data class SetFold(val from: Char, val to: String) : Op

        /** 撤销某条规则/定稿，回到模型原译。 */
        data class Undo(val term: String) : Op

        /** 只看不改：这个词/句子在语料里是怎么处理的。 */
        data class Find(val term: String) : Op

        /** 标记待重译（要真出结果得靠 PC 或端上模型）。 */
        data class Requeue(val source: String?) : Op

        /** 用端上闸门重判全部译文状态——导入 PC 语料包后必须跑一次。 */
        object Regate : Op
    }

    private const val Q = """(?:「([^」]+)」|『([^』]+)』|“([^”]+)”|”([^”]+)”|\"([^\"]+)\"|'([^']+)')"""

    private fun m(vararg alts: String): String = alts.joinToString("|")
    private fun g(vararg groups: String?): String? = groups.firstOrNull { !it.isNullOrEmpty() }

    /** a→b 类指令：把 `改成/译为/用/->` 等说法统一成两个捕获组。 */
    private val ARROW = m(
        """[把將将]?\s*$Q\s*(?:统一|一律|都|全部|永远|一律)?\s*(?:改成|改为|改作|译成|翻译成|翻译成|译为|写作|替换成|替成|当作|用|作|=|->|→)\s*$Q\s*(?:吧|了|即可)?""",
    )

    private val UNDO = """(?:撤销|取消|删除|去掉|不要|恢复原文)\s*(?:这条|这句)?\s*$Q?"""
    private val FIND = """^(?:查|查一下|查询|搜|找|看看|哪些)\s*(?:一下)?\s*(.+?)\s*(?:的翻译|怎么译|如何翻译|的译文|吗|\?)?$"""
    private val REQUEUE = """^(?:重译|重新翻译|再翻译|换一种)(?:\s*$Q)?"""
    private val REGATE = """^(?:重判|复核|重新判定|全部重判|刷新状态)"""
    private val JUST_TARGET = """^(?:这句|这句应该|该句|这里|这句改成|改成)\s*(?:译成|应该译成|应译成|改成|为|用)?\s*(?:[，,]\s*)?(?:语气[^，。]*|更[^，。]*|不要[^，。]*)?[，。]?\s*$Q\s*$"""

    /**
     * @param selected 校对界面当前选中的原文，供"这句翻成 X"这类无主语指令使用。
     */
    fun parse(input: String, selected: String? = null): List<Op> {
        val text = input.trim()
        if (text.isEmpty()) return emptyList()

        Regex(REGATE).find(text)?.let { return listOf(Op.Regate) }

        Regex(UNDO).find(text)?.let { mm ->
            val term = g(*Array(6) { i -> mm.groupValues[i + 1] })
            if (!term.isNullOrBlank()) return listOf(Op.Undo(term.trim()))
        }

        Regex(REQUEUE).find(text)?.let { mm ->
            val term = g(*Array(6) { i -> mm.groupValues[i + 1] })
            return listOf(Op.Requeue(term?.trim() ?: selected))
        }

        Regex(FIND).find(text)?.let { mm ->
            val term = mm.groupValues[1].trim().orEmpty()
            if (term.isNotEmpty()) return listOf(Op.Find(term))
        }

        // a→b：可能有多个（"把「A」改成「B」，「C」改成「D」"）
        val arrow = Regex(ARROW)
        val ops = ArrayList<Op>()
        for (mm in arrow.findAll(text)) {
            // 每段 $Q 有 6 个分支组，第一对是 1..6，第二对是 7..12
            val from = g(*Array(6) { i -> mm.groupValues[i + 1] })
            val to = g(*Array(6) { i -> mm.groupValues[i + 7] })
            if (from.isNullOrBlank() || to.isNullOrBlank()) continue
            ops += wordOrFold(from.trim(), to.trim(), all = text.contains(Regex("(所有|全部|统一|一律)")) || from.length > 1)
        }
        if (ops.isNotEmpty()) return ops

        Regex(JUST_TARGET).find(text)?.let { mm ->
            val to = g(*Array(6) { i -> mm.groupValues[i + 1] })?.trim()
            if (to != null && selected != null) return listOf(Op.SetUnit(selected, to))
        }

        // 退路：不带引号的 `A→B` / `A -> B` / `A=B`。手机上打全角引号很费劲，
        // 只有带引号的写法能用的话，等于没给打字的人留活路。
        Regex("""^([^\s→=]+)\s*(?:→|->|=>|=)\s*([^\s]+)$""").find(text)?.let { mm ->
            val a = mm.groupValues[1].trim()
            val b = mm.groupValues[2].trim()
            if (a.isNotEmpty() && b.isNotEmpty() && a != b) return listOf(wordOrFold(a, b, all = true))
        }
        return emptyList()
    }

    /** 单字目标走字形层（`「鉑」用「白金」` 也算），多字走词层。 */
    private fun wordOrFold(from: String, to: String, all: Boolean): Op =
        if (from.length == 1) Op.SetFold(from[0], to)
        else Op.SetWord(from, to, retro = all)

    /**
     * 按当前折叠/词表把用户给的译文收敛成图集画得出来的形式。
     * @return 收敛后的文本，以及给用户看的说明（自动改写了哪些字）。
     */
    fun normalise(policy: Policy, raw: String): Pair<String, MutableList<String>> {
        val notes = ArrayList<String>()
        val out = policy.normalise(raw)
        if (out != raw) {
            // 逐字符对照折叠表来说明改了什么，不能拿 raw 和 out 按位置 zip：
            // 「鉑→白金」这类一对多映射会把位置整个错开，报出莫名其妙的改写。
            val detail = raw.filter { policy.rewrites(it) }.map { "$it→${policy.folded(it)}" }.distinct()
            if (detail.isNotEmpty()) notes += "已按图集字形改写：${detail.joinToString(" ")}"
        }
        return out to notes
    }

    /** 闸门结论：能不能注入，不能的话缺哪个字、怎么补。 */
    fun verdict(policy: Policy, text: String): String? {
        val miss = policy.missing(text)
        if (miss.isEmpty()) return null
        val kana = miss.filter { it in 'ぁ'..'ヺ' || it in 'ｱ'..'ﾝ' }
        val other = miss.filterNot { kana.contains(it) }
        return buildString {
            append("画不出：")
            if (other.isNotEmpty()) append("「$other」——按「「X」用「Y」」加一条字形规则")
            if (kana.isNotEmpty()) {
                if (other.isNotEmpty()) append("；")
                append("假名「$kana」不许出现在译文里，改写成汉字")
            }
        }
    }
}

/**
 * 执行 [Command] 解析出的意图。
 *
 * 只在服务进程里跑：折叠表和闸门缓存都归服务持有，界面自己算一份就等于放两个裁判——
 * PC 与端上判定分叉就是这么长出来的。
 */
class CommandRunner(
    private val corpus: Corpus,
    private val policyOf: (String, String) -> Policy,
    /** 词表变更后让服务丢掉策略缓存与查表镜像。 */
    private val invalidate: (String, String) -> Unit,
    /** 有没有真能跑的后端。没有的时候必须讲清楚"退回待重译"不等于"已经重译"。 */
    private val engineReady: () -> Boolean = { false },
) {

    fun run(platform: String, gameId: String, input: String, selected: String?): String {
        val ops = Command.parse(input, selected)
        if (ops.isEmpty()) return "没听懂这句。可用的说法：\n" +
            "·「黑」用「黒」　·「仲間」统一译成「同伴」\n" +
            "·「原文」改成「译文」　·撤销「仲間」\n" +
            "·查 仲間　·重译　·重判全部"
        return ops.joinToString("\n") { exec(platform, gameId, it) }
    }

    private fun exec(p: String, g: String, op: Command.Op): String = when (op) {
        is Command.Op.SetFold -> setFold(p, g, op)
        is Command.Op.SetWord -> setWord(p, g, op)
        is Command.Op.SetGlossary -> {
            val rows = corpus.constraints(p, g, "glossary").toMutableList()
            rows.removeAll { it.first == op.from }
            rows += op.from to op.to
            corpus.setConstraints(p, g, "glossary", rows)
            invalidate(p, g)
            "术语「${op.from}→${op.to}」已记下，送模型时会整词保护"
        }
        is Command.Op.SetUnit -> setUnit(p, g, op)
        is Command.Op.Undo -> undo(p, g, op)
        is Command.Op.Find -> find(p, g, op)
        is Command.Op.Requeue -> requeue(p, g, op)
        Command.Op.Regate -> regate(p, g)
    }

    private fun setFold(p: String, g: String, op: Command.Op.SetFold): String {
        if (op.to == op.from.toString()) return "「${op.from}」不用改，图集里本来就有这个字形"
        // 字形层一次只改一个字。多字符目标在模拟器的折叠加载器里会被直接丢弃（要求单字符），
        // 在这里却会整串改写译文——两端算出的字形就不是同一套了。整词替换走词规则。
        if (op.to.length != 1) {
            return "拒绝：字形规则一次只改一个字，「$op.to」有 ${op.to.length} 个字。整词改写请写成「「某某」用「$op.to」」。"
        }
        val policy = policyOf(p, g)
        val before = policy.missing(op.to)
        if (before.isNotEmpty()) return "拒绝：替换目标「${op.to}」自己也画不出（$before）"
        val droppedBefore = policy.droppedRewrites
        val rows = corpus.constraints(p, g, "fold").toMutableList()
        val old = rows.firstOrNull { it.first == op.from.toString() }?.second
        rows.removeAll { it.first == op.from.toString() }
        rows += op.from.toString() to op.to
        corpus.setConstraints(p, g, "fold", rows)
        invalidate(p, g)
        val touched = brush(p, g)
        // 删字类折叠会把词规则的键改短（`吧台` 少掉 `吧` 变成 `台`），闸门因此整条作废该规则。
        // 不报警用户只会看见"改写译文 0 条"，然后以为规则没生效——这条提示是给自己留的。
        val broke = policyOf(p, g).droppedRewrites - droppedBefore
        // 旧值不能用 "—" 占位：那看着像一个破折号，"字形〜新增「—→~」"会被读成"把破折号改成波浪"。
        val head = if (old == null) "字形「${op.from}」新增规则 →「$op.to」" else "字形「${op.from}」由「$old」改为「$op.to」"
        val warn = if (broke > 0) "\n注意：这条折叠使 $broke 条词规则失效（键被改短或与替换目标重叠），需要重写这些规则。" else ""
        return "$head，改写译文 $touched 条$warn"
    }

    private fun setWord(p: String, g: String, op: Command.Op.SetWord): String {
        // 键正好是语料里的整句原文时，用户要的其实是整句定稿，不是一条永不命中的词规则。
        if (corpus.lookup(p, g, op.from) != null) return setUnit(p, g, Command.Op.SetUnit(op.from, op.to))
        val policy = policyOf(p, g)
        val (to, notes) = Command.normalise(policy, op.to)
        Command.verdict(policy, to)?.let { return "拒绝：$it\n（「${op.to}」游戏画不出来，先加字形规则再来）" }
        val rows = corpus.constraints(p, g, "rewrite").toMutableList()
        val before = rows.firstOrNull { it.first == op.from }?.second
        rows.removeAll { it.first == op.from }
        rows += op.from to to
        corpus.setConstraints(p, g, "rewrite", rows)
        invalidate(p, g)
        val touched = brush(p, g)
        val n = if (notes.isEmpty()) "" else "\n${notes.joinToString("\n")}"
        val o = if (before == null) "" else "（原规则「$before」已被替换）"
        return "词规则「$op.from→$to」已生效$o，按新规则改写译文 $touched 条$n"
    }

    private fun setUnit(p: String, g: String, op: Command.Op.SetUnit): String {
        val policy = policyOf(p, g)
        val (to, notes) = Command.normalise(policy, op.final)
        Command.verdict(policy, to)?.let { return "拒绝：$it" }
        if (corpus.lookup(p, g, op.source) == null) return "语料里没有这句原文：$op.source"
        corpus.setManual(p, g, op.source, to)
        invalidate(p, g)
        val n = if (notes.isEmpty()) "" else "\n${notes.joinToString("\n")}"
        return "定稿：${op.source}\n　→ $to$n"
    }

    private fun undo(p: String, g: String, op: Command.Op.Undo): String {
        var hit = 0
        for (layer in arrayOf("fold", "rewrite", "glossary")) {
            val rows = corpus.constraints(p, g, layer)
            val kept = rows.filter { it.first != op.term && it.second != op.term }
            if (kept.size != rows.size) { hit += rows.size - kept.size; corpus.setConstraints(p, g, layer, kept) }
        }
        if (corpus.lookup(p, g, op.term) != null) { corpus.setManual(p, g, op.term, null); hit++ }
        invalidate(p, g)
        if (hit == 0) return "没找到与「${op.term}」相关的规则或定稿"
        val touched = brush(p, g)
        return "已撤销 $hit 条，改写译文 $touched 条（撤掉定稿的句子会退回待重译）"
    }

    private fun find(p: String, g: String, op: Command.Op.Find): String {
        val sb = StringBuilder()
        for (layer in arrayOf("fold", "rewrite", "glossary")) {
            val rows = corpus.constraints(p, g, layer).filter { it.first.contains(op.term) || it.second.contains(op.term) }
            if (rows.isNotEmpty())
                sb.append("$layer：").append(rows.take(8).joinToString(" ") { "「${it.first}→${it.second}」" }).append('\n')
        }
        val units = corpus.all(p, g).filter { it.source.contains(op.term) || it.text.contains(op.term) }
        sb.append("命中 ${units.size} 句：\n")
        for (u in units.take(12)) {
            val mark = when (u.status) {
                TranslationResult.READY -> ""
                TranslationResult.FOLDED -> "（折叠后可用）"
                TranslationResult.REJECTED -> "（画不出：${u.missing}）"
                else -> "（待翻）"
            }
            sb.append("　${u.source} → ${u.text.ifEmpty { "—" }}$mark\n")
        }
        if (units.size > 12) sb.append("　…另有 ${units.size - 12} 句\n")
        return sb.toString().trimEnd()
    }

    private fun requeue(p: String, g: String, op: Command.Op.Requeue): String {
        val src = op.source ?: return "没指定要重译哪句：先点一行，再说「重译」"
        // 之前用 setManual(null) 删人工定稿行，结果整条语料直接消失（总数 4110→4109）。
        // 退回待翻的正确形态是：原行保留、结果清空、status=PENDING，再走模型重译。
        if (!corpus.requeue(p, g, src)) return "语料里没有这句：$src"
        invalidate(p, g)
        return "已把「$src」退回待重译" +
            if (!engineReady()) "。当前没有可用模型后端：要么由 PC 跑完再导包，要么接入端上后端。" else "，后端跑完会自动补上。"
    }

    private fun regate(p: String, g: String): String {
        val policy = policyOf(p, g)
        var ready = 0; var folded = 0; var rejected = 0; var pending = 0
        for (u in corpus.all(p, g)) {
            if (u.text.isEmpty()) { pending++; continue }
            val r = policy.finalise(u.source, u.text)
            corpus.rebrush(p, g, u.source, r)
            when (r.status) {
                TranslationResult.READY -> ready++
                TranslationResult.FOLDED -> folded++
                TranslationResult.REJECTED -> rejected++
                else -> pending++
            }
        }
        invalidate(p, g)
        return "重判完成：可注入 $ready，折叠后可用 $folded，画不出 $rejected，待翻 $pending"
    }

    /**
     * 按现有规则重刷全部译文。改了规则不重刷，界面上看着就是"我明明说了却没生效"。
     * 只走 [Corpus.rebrush]：`origin` 不动，人工定稿不会被冒充，也不会被 [Corpus.put] 整批跳过。
     */
    private fun brush(p: String, g: String): Int {
        val policy = policyOf(p, g)
        var changed = 0
        for (u in corpus.all(p, g)) {
            if (u.text.isEmpty()) continue
            val r = policy.finalise(u.source, u.text)
            if (r.text != u.text || r.status != u.status || r.missing != u.missing) {
                corpus.rebrush(p, g, u.source, r)
                if (r.text != u.text) changed++
            }
        }
        return changed
    }
}
