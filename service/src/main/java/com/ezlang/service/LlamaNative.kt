package com.ezlang.service

/** libezllama.so（llama.cpp + 薄 JNI 壳，service/src/main/cpp/llama_jni.cpp）的 JNI 绑定。 */
object LlamaNative {
    init {
        System.loadLibrary("ezllama")
    }

    /** 加载 gguf 模型并创建 2048 上下文，返回句柄；失败返回 0。阻塞，别在主线程调。 */
    external fun nativeInit(path: String, threads: Int): Long

    /** 对完整 chat 模板 prompt 做贪心解码，返回生成文本；失败返回 null。会清空 KV cache。 */
    external fun nativeGenerate(handle: Long, prompt: String, maxTokens: Int): String?

    external fun nativeFree(handle: Long)
}