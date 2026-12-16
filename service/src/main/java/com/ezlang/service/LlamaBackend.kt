package com.ezlang.service

import android.util.Log
import java.io.File

/**
 * 端侧本地翻译后端：Qwen3-0.6B（Q4_K_M，约 397MB）跑在 llama.cpp 上，全离线。
 *
 * 模型文件放在应用外部目录 models/ 下（adb push 到 Android/data/com.ezlang/files/models/）。
 * 模型加载是懒的：第一次 translate 才真正载入，避免服务绑定拖慢模拟器启动。
 * 约束（简体、禁假名、借字折叠、字形闸门）由 Policy 在事后兜底，这里只负责把
 * 句子翻成中文。
 */
class LlamaBackend(private val modelFile: File, private val threads: Int) : TranslateBackend {

    override val id: String = "qwen3-0.6b-q4km"
    override val ready: Boolean get() = modelFile.isFile && modelFile.length() > 0
    override val bytes: Long get() = if (modelFile.isFile) modelFile.length() else 0L

    private val lock = Any()
    private var handle: Long = 0L

    private fun ensureLoaded(): Long {
        if (handle != 0L) return handle
        synchronized(lock) {
            if (handle == 0L) {
                val t0 = System.currentTimeMillis()
                val h = runCatching { LlamaNative.nativeInit(modelFile.absolutePath, threads) }.getOrDefault(0L)
                Log.i(TAG, "load ${modelFile.name}: handle=$h in ${System.currentTimeMillis() - t0}ms")
                if (h != 0L) handle = h
            }
            return handle
        }
    }

    override fun translate(texts: List<String>, glossary: List<Pair<String, String>>, hint: String?): List<String?> {
        val h = ensureLoaded()
        if (h == 0L) return texts.map { null }
        val out = ArrayList<String?>(texts.size)
        for (text in texts) {
            val r = runCatching { translateOne(h, text, glossary, hint) }
                .onFailure { Log.w(TAG, "translate failed", it) }
                .getOrNull()
            out.add(r)
        }
        return out
    }

    private fun translateOne(handle: Long, text: String, glossary: List<Pair<String, String>>, hint: String?): String? {
        if (text.isBlank()) return null
        val sys = StringBuilder()
        sys.append("你是一个日译中翻译引擎。把日文翻译成简体中文，只输出译文，不要解释。")
        val terms = glossary.filter { text.contains(it.first) }.take(24)
        if (terms.isNotEmpty()) {
            sys.append("\n术语表：")
            for ((k, v) in terms) sys.append("\n").append(k).append(" → ").append(v)
        }
        if (!hint.isNullOrBlank()) sys.append("\n额外要求：").append(hint)

        // Qwen3 ChatML，enable_thinking=false：assistant 前缀里带一个空的思考块。
        // 0.6B 很小，单轮指令+冒号模板容易把原文照抄回来；用一轮完整的 few-shot 对话把它按翻译模式带进来。
        val prompt = buildString {
            append("<|im_start|>system\n").append(sys).append("<|im_end|>\n")
            append("<|im_start|>user\nキャラクターを作成して、新しくゲームを始めます。<|im_end|>\n")
            append("<|im_start|>assistant\n<think>\n\n</think>\n\n创建角色，开始新的游戏。<|im_end|>\n")
            append("<|im_start|>user\n").append(text).append("<|im_end|>\n")
            append("<|im_start|>assistant\n<think>\n\n</think>\n\n")
        }
        val maxTokens = (text.length * 2 + 48).coerceIn(64, 384)

        val t0 = System.currentTimeMillis()
        val raw = synchronized(lock) {
            LlamaNative.nativeGenerate(handle, prompt, maxTokens)
        }
        val dt = System.currentTimeMillis() - t0
        if (raw == null) {
            Log.w(TAG, "gen ${text.length}ch failed in ${dt}ms")
            return null
        }
        val clean = clean(raw)
        Log.i(TAG, "gen ${text.length}ch in ${dt}ms raw=[${raw.replace("\n", "\\n").take(120)}] clean=[${clean.replace("\n", "\\n").take(120)}]")
        return clean.takeIf { it.isNotBlank() }
    }

    private fun clean(raw: String): String {
        var s = raw
        val cuts = listOf("<|im_end|>", "<|endoftext|>", "<|im_start|>")
        for (c in cuts) {
            val i = s.indexOf(c)
            if (i >= 0) s = s.substring(0, i)
        }
        // 模型如果走了思考模式，整段剥掉，只留最终译文
        val tEnd = s.indexOf("</think>")
        if (tEnd >= 0) s = s.substring(tEnd + "</think>".length)
        s = s.replace("<think>", "")
        s = s.trim()
        if (s.startsWith("```") && s.endsWith("```")) s = s.removePrefix("```").removeSuffix("```").trim()
        return s
    }

    override fun close() {
        synchronized(lock) {
            if (handle != 0L) {
                runCatching { LlamaNative.nativeFree(handle) }
                handle = 0L
            }
        }
    }

    companion object {
        private const val TAG = "EzLlama"
        const val MODEL_NAME = "Qwen3-0.6B-Q4_K_M.gguf"

        /** 外部目录 models/ 下找默认模型；没有就返回 null（保持 NullBackend，语料查表照常）。 */
        fun discover(modelsDir: File?): LlamaBackend? {
            if (modelsDir == null || !modelsDir.isDirectory) return null
            val preferred = File(modelsDir, MODEL_NAME)
            val f = if (preferred.isFile) preferred
            else modelsDir.listFiles { file -> file.isFile && file.name.endsWith(".gguf", true) }?.maxByOrNull { it.length() }
                ?: return null
            if (f.length() <= 0) return null
            val cores = Runtime.getRuntime().availableProcessors()
            val threads = (cores / 2).coerceIn(2, 4)
            return LlamaBackend(f, threads)
        }
    }
}