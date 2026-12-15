package com.langtou.service

import android.util.Log

/**
 * 翻译后端插槽。服务主体不关心用哪个模型——它只关心"文本进、文本出"，
 * 所以换型（Hy-MT3 → VoxNexus → 以后更好的）只动这一个文件。
 *
 * 约定：实现必须是**阻塞**的（在服务自己的 worker 线程上调用），
 * 内部自己管线程与内存，不给会话调度增加协程依赖。
 */
interface TranslateBackend {
    val id: String

    /** 权重是否已就位。未就位时会话仍能跑：命中缓存与人工定稿的部分照常返回。 */
    val ready: Boolean

    /** 模型体积（字节），用于判断"这台手机装不装得下"。 */
    val bytes: Long get() = 0L

    /**
     * 批量翻译。返回数组顺序必须与入参一致，元素为 null 表示这条失败。
     * [hint] 是用户在对话里给的额外要求；后端不支持指令注入时可以忽略——
     * 可渲染性由 [Policy] 在事后保证，不会因为忽略 hint 而产出画不出来的文本。
     */
    fun translate(texts: List<String>, glossary: List<Pair<String, String>>, hint: String?): List<String?>

    fun close() {}
}

/**
 * 占位后端：不产生任何译文。
 *
 * 存在的意义是让"服务已装好但还没放模型"成为一种可诊断的正常状态，而不是崩溃——
 * 此时 lookup 仍命中人工定稿与已导入的语料包，模拟器照常工作，只有新句拿不到翻译。
 * 真实的 llama.cpp 后端会在选定模型后作为一个新的实现类接进来。
 */
class NullBackend : TranslateBackend {
    override val id = "none"
    override val ready = false
    override fun translate(texts: List<String>, glossary: List<Pair<String, String>>, hint: String?): List<String?> =
        texts.map { null }
}

/**
 * 后端注册表。当前只有一个空实现：选定模型后新增一个实现类接进来即可，
 * 其余环节（存储、闸门、会话、校对、导入导出）都与模型无关。
 *
 * 刻意不做"自动下载模型"：480MB～1.3GB 的权重静默下载会要命，
 * 必须由用户在界面上明确选择并看到体积。
 */
class BackendHub(private val onUsed: (String) -> Unit = {}) {

    @Volatile
    var active: TranslateBackend = NullBackend()
        private set

    val ready: Boolean get() = active.ready

    fun install(backend: TranslateBackend) {
        val old = active
        active = backend
        if (old !== backend) runCatching { old.close() }
        onUsed(backend.id)
    }

    fun translate(texts: List<String>, glossary: List<Pair<String, String>>, hint: String?): List<String?> {
        if (!active.ready) return texts.map { null }
        return runCatching { active.translate(texts, glossary, hint) }
            .onFailure { Log.w("LangToU", "backend ${active.id} failed", it) }
            .getOrDefault(texts.map { null })
    }
}
