#include <jni.h>
#include <android/log.h>
#include <string>
#include <vector>
#include <mutex>
#include <algorithm>
#include "llama.h"

#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, "LocalAI", __VA_ARGS__)
static llama_model *g_model = nullptr;
static llama_context *g_ctx = nullptr;
static const llama_vocab *g_vocab = nullptr;
static std::mutex g_mutex;

extern "C" JNIEXPORT jboolean JNICALL
Java_com_akib_localai_LlamaEngine_nativeLoad(JNIEnv *env, jobject, jstring jpath, jint context, jint gpuLayers, jint threads) {
    std::lock_guard<std::mutex> lock(g_mutex);
    const char *path = env->GetStringUTFChars(jpath, nullptr);
    if (!path) return JNI_FALSE;
    if (g_ctx) { llama_free(g_ctx); g_ctx = nullptr; }
    if (g_model) { llama_model_free(g_model); g_model = nullptr; }
    llama_backend_init();
    auto modelParams = llama_model_default_params();
    modelParams.n_gpu_layers = std::max(0, (int)gpuLayers);
    g_model = llama_model_load_from_file(path, modelParams);
    env->ReleaseStringUTFChars(jpath, path);
    if (!g_model) { LOGE("Could not load GGUF model"); return JNI_FALSE; }
    auto ctxParams = llama_context_default_params();
    ctxParams.n_ctx = (uint32_t)std::max(2048, (int)context);
    ctxParams.n_batch = 256;
    ctxParams.n_ubatch = 128;
    ctxParams.n_threads = std::max(1, (int)threads);
    ctxParams.n_threads_batch = std::max(1, (int)threads);
    g_ctx = llama_init_from_model(g_model, ctxParams);
    if (!g_ctx) { llama_model_free(g_model); g_model = nullptr; return JNI_FALSE; }
    g_vocab = llama_model_get_vocab(g_model);
    return JNI_TRUE;
}

extern "C" JNIEXPORT jstring JNICALL
Java_com_akib_localai_LlamaEngine_nativeGenerate(JNIEnv *env, jobject, jstring jprompt, jint maxTokens, jfloat temperature) {
    std::lock_guard<std::mutex> lock(g_mutex);
    if (!g_model || !g_ctx || !g_vocab) return env->NewStringUTF("No model is loaded.");
    const char *raw = env->GetStringUTFChars(jprompt, nullptr);
    if (!raw) return env->NewStringUTF("Unable to read prompt.");
    std::string prompt(raw);
    env->ReleaseStringUTFChars(jprompt, raw);
    const char *chatTemplate = llama_model_chat_template(g_model);
    if (chatTemplate) {
        llama_chat_message message = {"user", prompt.c_str()};
        std::vector<char> formatted(prompt.size() * 2 + 1024);
        int32_t formattedSize = llama_chat_apply_template(chatTemplate, &message, 1, true, formatted.data(), (int32_t)formatted.size());
        if (formattedSize > 0) {
            if ((size_t)formattedSize >= formatted.size()) {
                formatted.resize((size_t)formattedSize + 1);
                formattedSize = llama_chat_apply_template(chatTemplate, &message, 1, true, formatted.data(), (int32_t)formatted.size());
            }
            if (formattedSize > 0) prompt.assign(formatted.data(), (size_t)formattedSize);
        }
    }
    llama_kv_cache_clear(g_ctx);
    std::vector<llama_token> tokens(prompt.size() + 16);
    int32_t count = llama_tokenize(g_vocab, prompt.c_str(), (int32_t)prompt.size(), tokens.data(), (int32_t)tokens.size(), true, true);
    if (count < 0) {
        tokens.resize((size_t)(-count) + 8);
        count = llama_tokenize(g_vocab, prompt.c_str(), (int32_t)prompt.size(), tokens.data(), (int32_t)tokens.size(), true, true);
    }
    if (count <= 0) return env->NewStringUTF("Prompt tokenization failed.");
    tokens.resize((size_t)count);
    llama_batch batch = llama_batch_init(count, 0, 1);
    batch.n_tokens = count;
    for (int i = 0; i < count; ++i) {
        batch.token[i] = tokens[(size_t)i];
        batch.pos[i] = i;
        batch.n_seq_id[i] = 1;
        batch.seq_id[i][0] = 0;
        batch.logits[i] = (i == count - 1);
    }
    if (llama_decode(g_ctx, batch) != 0) {
        llama_batch_free(batch);
        return env->NewStringUTF("Model could not process this prompt.");
    }
    int nPast = count;
    llama_sampler *sampler = llama_sampler_chain_init(llama_sampler_chain_default_params());
    if (temperature <= 0.001f) {
        llama_sampler_chain_add(sampler, llama_sampler_init_greedy());
    } else {
        llama_sampler_chain_add(sampler, llama_sampler_init_top_k(40));
        llama_sampler_chain_add(sampler, llama_sampler_init_temp(temperature));
        llama_sampler_chain_add(sampler, llama_sampler_init_dist(1234));
    }
    std::string output;
    const int limit = std::max(1, std::min((int)maxTokens, 4096));
    for (int i = 0; i < limit; ++i) {
        llama_token token = llama_sampler_sample(sampler, g_ctx, -1);
        llama_sampler_accept(sampler, token);
        if (llama_vocab_is_eog(g_vocab, token)) break;
        char piece[512];
        int n = llama_token_to_piece(g_vocab, token, piece, sizeof(piece), 0, true);
        if (n < 0) continue;
        output.append(piece, (size_t)n);
        batch.n_tokens = 1;
        batch.token[0] = token;
        batch.pos[0] = nPast++;
        batch.n_seq_id[0] = 1;
        batch.seq_id[0][0] = 0;
        batch.logits[0] = true;
        if (llama_decode(g_ctx, batch) != 0) break;
    }
    llama_sampler_free(sampler);
    llama_batch_free(batch);
    return env->NewStringUTF(output.c_str());
}

extern "C" JNIEXPORT void JNICALL
Java_com_akib_localai_LlamaEngine_nativeUnload(JNIEnv *, jobject) {
    std::lock_guard<std::mutex> lock(g_mutex);
    if (g_ctx) { llama_free(g_ctx); g_ctx = nullptr; }
    if (g_model) { llama_model_free(g_model); g_model = nullptr; }
    g_vocab = nullptr;
}

extern "C" JNIEXPORT jint JNICALL
Java_com_akib_localai_LlamaEngine_nativeCountTokens(JNIEnv *env, jobject, jstring jtext) {
    std::lock_guard<std::mutex> lock(g_mutex);
    if (!g_vocab) return -1;
    const char *raw = env->GetStringUTFChars(jtext, nullptr);
    if (!raw) return -1;
    std::string text(raw);
    env->ReleaseStringUTFChars(jtext, raw);
    std::vector<llama_token> tokens(text.size() + 16);
    int32_t count = llama_tokenize(g_vocab, text.c_str(), (int32_t)text.size(), tokens.data(), (int32_t)tokens.size(), false, true);
    if (count < 0) count = -count;
    return count;
}

extern "C" JNIEXPORT jint JNICALL
Java_com_akib_localai_LlamaEngine_nativeContextLength(JNIEnv *, jobject) {
    std::lock_guard<std::mutex> lock(g_mutex);
    return g_model ? llama_model_n_ctx_train(g_model) : 0;
}
