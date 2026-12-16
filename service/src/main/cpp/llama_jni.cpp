// llama.cpp 的 JNI 外壳：给 EzLang 的本地翻译后端用。
// 只做三件事：加载 gguf 模型、给一段完整 prompt 做贪心解码、释放。
// 会话状态（KV cache）每次生成前清空，所有调用由一个 Kotlin 侧锁串行化。
#include <jni.h>
#include <android/log.h>
#include <cstring>
#include <mutex>
#include <string>
#include <vector>
#include "llama.h"

#define TAG "EzLlama"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, TAG, __VA_ARGS__)

namespace {

struct EzLlama {
    llama_model* model = nullptr;
    const llama_vocab* vocab = nullptr;
    llama_context* ctx = nullptr;
    llama_sampler* smpl = nullptr;
    llama_batch_ext* batch = nullptr;
    int n_ctx = 2048;
    std::mutex mu;
};

void batchSetTokens(llama_batch_ext* batch, const llama_token* tokens, int32_t n, llama_pos pos0) {
    llama_batch_ext_clear(batch);
    for (int32_t i = 0; i < n; ++i) {
        const int32_t idx = llama_batch_ext_add_token(batch, 0, tokens[i]);
        if (idx < 0) break;
        const llama_pos pos = pos0 + i;
        llama_batch_ext_set_pos(batch, idx, &pos);
    }
    llama_batch_ext_set_output_logits(batch, n - 1, true);
}

// 去掉末尾不完整的 UTF-8 序列，避免把半个汉字交给 NewStringUTF。
std::string trimIncompleteUtf8(const std::string& s) {
    if (s.empty()) return s;
    size_t i = s.size();
    // 往前找最后一个非延续字节，最多看 4 个字节
    size_t back = 0;
    while (i > 0 && back < 4 && (static_cast<unsigned char>(s[i - 1]) & 0xC0) == 0x80) {
        --i;
        ++back;
    }
    if (i == 0) return s;
    const unsigned char lead = static_cast<unsigned char>(s[i - 1]);
    size_t need = 1;
    if ((lead & 0x80) == 0) need = 1;
    else if ((lead & 0xE0) == 0xC0) need = 2;
    else if ((lead & 0xF0) == 0xE0) need = 3;
    else if ((lead & 0xF8) == 0xF0) need = 4;
    const size_t have = s.size() - (i - 1);
    if (have >= need) return s;
    return s.substr(0, i - 1);
}

}  // namespace

extern "C" JNIEXPORT jlong JNICALL
Java_com_ezlang_service_LlamaNative_nativeInit(JNIEnv* env, jclass, jstring jPath, jint threads) {
    static std::once_flag initFlag;
    std::call_once(initFlag, [] { llama_backend_init(); });

    if (jPath == nullptr) return 0;
    const char* path = env->GetStringUTFChars(jPath, nullptr);
    if (path == nullptr) return 0;
    std::string modelPath(path);
    env->ReleaseStringUTFChars(jPath, path);

    llama_model_params mp = llama_model_default_params();
    mp.n_gpu_layers = 0;
    llama_model* model = llama_model_load_from_file(modelPath.c_str(), mp);
    if (model == nullptr) {
        LOGE("model load failed: %s", modelPath.c_str());
        return 0;
    }

    llama_context_params cp = llama_context_default_params();
    cp.n_ctx = 2048;
    cp.n_batch = 512;
    cp.n_ubatch = 512;
    cp.n_threads = threads > 0 ? threads : 4;
    cp.n_threads_batch = cp.n_threads;
    llama_context* ctx = llama_init_from_model(model, cp);
    if (ctx == nullptr) {
        LOGE("context init failed");
        llama_model_free(model);
        return 0;
    }

    auto* sparams = new llama_sampler_chain_params(llama_sampler_chain_default_params());
    sparams->no_perf = true;
    llama_sampler* smpl = llama_sampler_chain_init(*sparams);
    delete sparams;
    llama_sampler_chain_add(smpl, llama_sampler_init_greedy());

    auto* h = new EzLlama();
    h->model = model;
    h->vocab = llama_model_get_vocab(model);
    h->ctx = ctx;
    h->smpl = smpl;
    h->batch = llama_batch_ext_init(ctx);
    h->n_ctx = 2048;
    LOGI("model loaded, n_ctx=%d threads=%d", h->n_ctx, cp.n_threads);
    return reinterpret_cast<jlong>(h);
}

extern "C" JNIEXPORT jstring JNICALL
Java_com_ezlang_service_LlamaNative_nativeGenerate(JNIEnv* env, jclass, jlong handle, jstring jPrompt, jint maxTokens) {
    auto* h = reinterpret_cast<EzLlama*>(handle);
    if (h == nullptr || jPrompt == nullptr) return nullptr;

    const char* p = env->GetStringUTFChars(jPrompt, nullptr);
    if (p == nullptr) return nullptr;
    std::string prompt(p);
    env->ReleaseStringUTFChars(jPrompt, p);

    std::lock_guard<std::mutex> lock(h->mu);

    // 清空上一轮的 KV cache
    llama_memory_clear(llama_get_memory(h->ctx), true);

    const int32_t promptLen = static_cast<int32_t>(prompt.size());
    int32_t nTok = -llama_tokenize(h->vocab, prompt.c_str(), promptLen, nullptr, 0, false, true);
    if (nTok <= 0) {
        LOGE("tokenize failed: %d", nTok);
        return nullptr;
    }
    std::vector<llama_token> tokens(static_cast<size_t>(nTok));
    if (llama_tokenize(h->vocab, prompt.c_str(), promptLen, tokens.data(), nTok, false, true) < 0) {
        LOGE("tokenize fill failed");
        return nullptr;
    }

    const int32_t budget = h->n_ctx - (maxTokens > 0 ? maxTokens : 256) - 8;
    if (budget <= 8) return nullptr;
    if (nTok > budget) {
        // 太长：从尾部保留（模板结尾才是要翻的正文），丢弃前面的历史
        tokens.erase(tokens.begin(), tokens.end() - budget);
        nTok = budget;
    }

    batchSetTokens(h->batch, tokens.data(), nTok, 0);
    if (llama_process(h->ctx, LLAMA_PROCESS_TYPE_DECODE, h->batch) != 0) {
        LOGE("prompt decode failed");
        return nullptr;
    }

    std::string out;
    int32_t pos = nTok;
    const int32_t limit = maxTokens > 0 ? maxTokens : 256;
    for (int32_t i = 0; i < limit && pos < h->n_ctx; ++i) {
        const llama_token id = llama_sampler_sample(h->smpl, h->ctx, -1);
        if (llama_vocab_is_eog(h->vocab, id)) break;

        char buf[256];
        const int32_t n = llama_token_to_piece(h->vocab, id, buf, sizeof(buf), 0, true);
        if (n > 0) out.append(buf, static_cast<size_t>(n));

        batchSetTokens(h->batch, &id, 1, pos);
        if (llama_process(h->ctx, LLAMA_PROCESS_TYPE_DECODE, h->batch) != 0) break;
        ++pos;
    }

    std::string clean = trimIncompleteUtf8(out);
    return env->NewStringUTF(clean.c_str());
}

extern "C" JNIEXPORT void JNICALL
Java_com_ezlang_service_LlamaNative_nativeFree(JNIEnv*, jclass, jlong handle) {
    auto* h = reinterpret_cast<EzLlama*>(handle);
    if (h == nullptr) return;
    {
        std::lock_guard<std::mutex> lock(h->mu);
        if (h->batch) llama_batch_ext_free(h->batch);
        if (h->smpl) llama_sampler_free(h->smpl);
        if (h->ctx) llama_free(h->ctx);
        if (h->model) llama_model_free(h->model);
    }
    delete h;
}