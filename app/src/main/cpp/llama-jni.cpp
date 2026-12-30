#include <jni.h>
#include <android/log.h>
#include <string>
#include <vector>
#include <mutex>
#include <algorithm>
#include <cstdint>
#include <chrono>
#include <sys/stat.h>
#include "llama.h"
#include "mtmd.h"
#include "mtmd-helper.h"

#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, "LocalAI", __VA_ARGS__)
static llama_model *g_model = nullptr;
static llama_context *g_ctx = nullptr;
static mtmd_context *g_mtmd = nullptr;
static const llama_vocab *g_vocab = nullptr;
static std::mutex g_mutex;
static std::mutex g_stream_mutex;
static std::string g_stream_text;
static std::string g_stream_status = "Idle";
static void set_stream_status(const std::string &status) {
    std::lock_guard<std::mutex> streamLock(g_stream_mutex);
    g_stream_status = status;
}
static int g_active_threads = 4;
static std::string g_last_error = "No model load attempt yet.";
static jstring localai_new_jstring(JNIEnv * env, const std::string & value) {
    std::vector<jchar> utf16;
    utf16.reserve(value.size());
    for (size_t i = 0; i < value.size();) {
        const uint8_t first = (uint8_t)value[i];
        uint32_t cp = 0xFFFD;
        size_t length = 1;
        if (first < 0x80) cp = first;
        else if ((first & 0xE0) == 0xC0 && i + 1 < value.size()) { cp = ((first & 0x1F) << 6) | ((uint8_t)value[i + 1] & 0x3F); length = 2; }
        else if ((first & 0xF0) == 0xE0 && i + 2 < value.size()) { cp = ((first & 0x0F) << 12) | (((uint8_t)value[i + 1] & 0x3F) << 6) | ((uint8_t)value[i + 2] & 0x3F); length = 3; }
        else if ((first & 0xF8) == 0xF0 && i + 3 < value.size()) { cp = ((first & 0x07) << 18) | (((uint8_t)value[i + 1] & 0x3F) << 12) | (((uint8_t)value[i + 2] & 0x3F) << 6) | ((uint8_t)value[i + 3] & 0x3F); length = 4; }
        if (cp <= 0xFFFF) utf16.push_back((jchar)cp);
        else { cp -= 0x10000; utf16.push_back((jchar)(0xD800 + (cp >> 10))); utf16.push_back((jchar)(0xDC00 + (cp & 0x3FF))); }
        i += length;
    }
    return env->NewString(utf16.data(), (jsize)utf16.size());
}
static void localai_log_callback(enum ggml_log_level level, const char * text, void *) {
    if (!text) return;
    __android_log_print(level >= GGML_LOG_LEVEL_WARN ? ANDROID_LOG_WARN : ANDROID_LOG_INFO, "llama.cpp", "%s", text);
    if (level >= GGML_LOG_LEVEL_WARN) {
        g_last_error.append(text);
        if (g_last_error.size() > 6000) g_last_error.erase(0, g_last_error.size() - 6000);
    }
}

extern "C" JNIEXPORT jboolean JNICALL
Java_com_akib_localai_LlamaEngine_nativeLoad(JNIEnv *env, jobject, jstring jpath, jstring jmmproj, jint context, jint gpuLayers, jint threads) {
    std::lock_guard<std::mutex> lock(g_mutex);
    g_last_error.clear();
    llama_log_set(localai_log_callback, nullptr);
    const char *path = env->GetStringUTFChars(jpath, nullptr);
    if (!path) { g_last_error = "Could not read model path from Android."; return JNI_FALSE; }
    struct stat fileInfo {};
    if (stat(path, &fileInfo) != 0 || !S_ISREG(fileInfo.st_mode)) {
        g_last_error = std::string("Model file does not exist or is not readable: ") + path;
        env->ReleaseStringUTFChars(jpath, path);
        return JNI_FALSE;
    }
    if (fileInfo.st_size < 4) {
        g_last_error = "Model file is empty or too small to be a GGUF file.";
        env->ReleaseStringUTFChars(jpath, path);
        return JNI_FALSE;
    }
    __android_log_print(ANDROID_LOG_INFO, "LocalAI", "Loading model path=%s size=%lld context=%d threads=%d", path, (long long)fileInfo.st_size, (int)context, (int)threads);
    if (g_mtmd) { mtmd_free(g_mtmd); g_mtmd = nullptr; }
    if (g_ctx) { llama_free(g_ctx); g_ctx = nullptr; }
    if (g_model) { llama_model_free(g_model); g_model = nullptr; }
    llama_backend_init();
    auto modelParams = llama_model_default_params();
    modelParams.n_gpu_layers = std::max(0, (int)gpuLayers);
    g_model = llama_model_load_from_file(path, modelParams);
    env->ReleaseStringUTFChars(jpath, path);
    if (!g_model) { LOGE("Could not load GGUF model; inspect llama.cpp logcat output"); if (g_last_error.empty()) g_last_error = "llama_model_load_from_file returned null. Check Logcat for the underlying llama.cpp error (memory, unsupported architecture, or corrupt GGUF)."; return JNI_FALSE; }
    auto ctxParams = llama_context_default_params();
    ctxParams.n_ctx = (uint32_t)std::max(2048, (int)context);
    // Larger prompt batches improve prompt-prefill throughput; keep ubatch moderate for mobile RAM.
    ctxParams.n_batch = 512;
    ctxParams.n_ubatch = 256;
    ctxParams.n_threads = std::max(1, (int)threads);
    ctxParams.n_threads_batch = std::max(1, (int)threads);
    g_active_threads = std::max(1, (int)threads);
    g_ctx = llama_init_from_model(g_model, ctxParams);
    if (!g_ctx) { g_last_error = "Model weights loaded, but llama_context creation failed. Reduce context size or free RAM."; llama_model_free(g_model); g_model = nullptr; return JNI_FALSE; }
    g_vocab = llama_model_get_vocab(g_model);
    const char * mmprojPath = jmmproj ? env->GetStringUTFChars(jmmproj, nullptr) : nullptr;
    if (mmprojPath && mmprojPath[0] != '\0') {
        struct stat mmInfo {};
        if (stat(mmprojPath, &mmInfo) != 0 || !S_ISREG(mmInfo.st_mode)) {
            g_last_error = "The selected mmproj file is missing or unreadable.";
            env->ReleaseStringUTFChars(jmmproj, mmprojPath);
            llama_free(g_ctx); g_ctx = nullptr;
            llama_model_free(g_model); g_model = nullptr; g_vocab = nullptr;
            return JNI_FALSE;
        }
        auto mmParams = mtmd_context_params_default();
        mmParams.use_gpu = false;
        mmParams.n_threads = std::max(1, (int)threads);
        mmParams.warmup = false;
        g_mtmd = mtmd_init_from_file(mmprojPath, g_model, mmParams);
        env->ReleaseStringUTFChars(jmmproj, mmprojPath);
        if (!g_mtmd || !mtmd_support_vision(g_mtmd)) {
            g_last_error = "Could not initialize vision projector. The mmproj may not match this GGUF model.";
            if (g_mtmd) { mtmd_free(g_mtmd); g_mtmd = nullptr; }
            llama_free(g_ctx); g_ctx = nullptr;
            llama_model_free(g_model); g_model = nullptr; g_vocab = nullptr;
            return JNI_FALSE;
        }
    } else if (mmprojPath) {
        env->ReleaseStringUTFChars(jmmproj, mmprojPath);
    }
    return JNI_TRUE;
}

extern "C" JNIEXPORT jstring JNICALL
Java_com_akib_localai_LlamaEngine_nativeGenerate(JNIEnv *env, jobject, jstring jprompt, jint maxTokens, jfloat temperature) {
    std::lock_guard<std::mutex> lock(g_mutex);
    if (!g_model || !g_ctx || !g_vocab) return env->NewStringUTF("No model is loaded.");
    const auto requestStart = std::chrono::steady_clock::now();
    { std::lock_guard<std::mutex> streamLock(g_stream_mutex); g_stream_text.clear(); g_stream_status = "Preparing request"; }
    const char *raw = env->GetStringUTFChars(jprompt, nullptr);
    if (!raw) return env->NewStringUTF("Unable to read prompt.");
    std::string prompt(raw);
    env->ReleaseStringUTFChars(jprompt, raw);
    set_stream_status("Applying model chat template");
    const char *chatTemplate = llama_model_chat_template(g_model, nullptr);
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
    set_stream_status("Tokenizing prompt");
    llama_memory_clear(llama_get_memory(g_ctx), true);
    std::vector<llama_token> tokens(prompt.size() + 16);
    int32_t count = llama_tokenize(g_vocab, prompt.c_str(), (int32_t)prompt.size(), tokens.data(), (int32_t)tokens.size(), true, true);
    if (count < 0) {
        tokens.resize((size_t)(-count) + 8);
        count = llama_tokenize(g_vocab, prompt.c_str(), (int32_t)prompt.size(), tokens.data(), (int32_t)tokens.size(), true, true);
    }
    if (count <= 0) return env->NewStringUTF("Prompt tokenization failed.");
    tokens.resize((size_t)count);
    const int maxOutput = std::max(1, std::min((int)maxTokens, 2048));
    const uint32_t contextSize = llama_n_ctx(g_ctx);
    const int availablePrompt = (int)contextSize - maxOutput - 8;
    if (availablePrompt < 32) return env->NewStringUTF("Model context is too small for this response.");
    if (count > availablePrompt) { tokens.erase(tokens.begin(), tokens.begin() + (count - availablePrompt)); count = (int32_t)tokens.size(); }
    set_stream_status("Prefilling prompt: 0/" + std::to_string(count) + " tokens");
    llama_batch batch = llama_batch_init(256, 0, 1);
    if (!batch.token) return env->NewStringUTF("Unable to allocate prompt batch. Reduce context length or free memory.");
    int nPast = 0;
    const auto prefillStart = std::chrono::steady_clock::now();
    while (nPast < count) {
        batch.n_tokens = 0;
        const int end = std::min((int)count, nPast + 256);
        for (int i = nPast; i < end; ++i) {
            const int j = batch.n_tokens++;
            batch.token[j] = tokens[(size_t)i];
            batch.pos[j] = i;
            batch.n_seq_id[j] = 1;
            batch.seq_id[j][0] = 0;
            batch.logits[j] = (i == count - 1);
        }
        if (llama_decode(g_ctx, batch) != 0) {
            llama_batch_free(batch);
            return env->NewStringUTF("Model could not process this prompt. Try fewer tokens or a smaller context.");
        }
        nPast = end;
        set_stream_status("Prefilling prompt: " + std::to_string(nPast) + "/" + std::to_string(count) + " tokens");
    }
    const double prefillMs = std::chrono::duration<double, std::milli>(std::chrono::steady_clock::now() - prefillStart).count();
    llama_sampler *sampler = llama_sampler_chain_init(llama_sampler_chain_default_params());
    if (!sampler) { llama_batch_free(batch); return env->NewStringUTF("Could not allocate sampler."); }
    if (temperature <= 0.001f) {
        llama_sampler_chain_add(sampler, llama_sampler_init_greedy());
    } else {
        llama_sampler_chain_add(sampler, llama_sampler_init_top_k(40));
        llama_sampler_chain_add(sampler, llama_sampler_init_temp(temperature));
        llama_sampler_chain_add(sampler, llama_sampler_init_dist(1234));
    }
    set_stream_status("Starting first token");
    const auto decodeStart = std::chrono::steady_clock::now();
    std::string output;
    const int limit = maxOutput;
    int generatedTokens = 0;
    double firstTokenMs = -1.0;
    for (int i = 0; i < limit; ++i) {
        llama_token token = llama_sampler_sample(sampler, g_ctx, -1);
        llama_sampler_accept(sampler, token);
        if (llama_vocab_is_eog(g_vocab, token)) break;
        char piece[512];
        int n = llama_token_to_piece(g_vocab, token, piece, sizeof(piece), 0, true);
        if (n < 0) continue;
        output.append(piece, (size_t)n);
        if (generatedTokens == 0) firstTokenMs = std::chrono::duration<double, std::milli>(std::chrono::steady_clock::now() - requestStart).count();
        { std::lock_guard<std::mutex> streamLock(g_stream_mutex); g_stream_text.append(piece, (size_t)n); g_stream_status = "Generating tokens: " + std::to_string(generatedTokens + 1); }
        ++generatedTokens;
        batch.n_tokens = 1;
        batch.token[0] = token;
        batch.pos[0] = nPast++;
        batch.n_seq_id[0] = 1;
        batch.seq_id[0][0] = 0;
        batch.logits[0] = true;
        if (llama_decode(g_ctx, batch) != 0) break;
    }
    set_stream_status("Finalizing response");
    const double decodeSeconds = std::chrono::duration<double>(std::chrono::steady_clock::now() - decodeStart).count();
    const double tokensPerSecond = decodeSeconds > 0.0 ? generatedTokens / decodeSeconds : 0.0;
    __android_log_print(ANDROID_LOG_INFO, "LocalAI-Benchmark", "prompt_tokens=%d prefill_ms=%.1f first_token_ms=%.1f decode_tokens=%d decode_seconds=%.3f tokens_per_second=%.2f threads=%d batch=512 ubatch=256", count, prefillMs, firstTokenMs, generatedTokens, decodeSeconds, tokensPerSecond, g_active_threads);
    llama_sampler_free(sampler);
    llama_batch_free(batch);
    set_stream_status("Complete");
    return localai_new_jstring(env, output);
}

extern "C" JNIEXPORT jstring JNICALL
Java_com_akib_localai_LlamaEngine_nativeGetStreamText(JNIEnv *env, jobject) {
    std::lock_guard<std::mutex> streamLock(g_stream_mutex);
    return localai_new_jstring(env, g_stream_text);
}

extern "C" JNIEXPORT jstring JNICALL
Java_com_akib_localai_LlamaEngine_nativeGetStreamStatus(JNIEnv *env, jobject) {
    std::lock_guard<std::mutex> streamLock(g_stream_mutex);
    return localai_new_jstring(env, g_stream_status);
}

extern "C" JNIEXPORT void JNICALL
Java_com_akib_localai_LlamaEngine_nativeUnload(JNIEnv *, jobject) {
    std::lock_guard<std::mutex> lock(g_mutex);
    if (g_mtmd) { mtmd_free(g_mtmd); g_mtmd = nullptr; }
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


extern "C" JNIEXPORT jstring JNICALL
Java_com_akib_localai_LlamaEngine_nativeLastError(JNIEnv *env, jobject) {
    std::lock_guard<std::mutex> lock(g_mutex);
    return env->NewStringUTF(g_last_error.c_str());
}


extern "C" JNIEXPORT jstring JNICALL
Java_com_akib_localai_LlamaEngine_nativeGenerateWithImage(JNIEnv *env, jobject, jstring jprompt, jstring jimage, jint maxTokens, jfloat temperature) {
    std::lock_guard<std::mutex> lock(g_mutex);
    if (!g_model || !g_ctx || !g_vocab) return env->NewStringUTF("No model is loaded.");
    if (!g_mtmd || !mtmd_support_vision(g_mtmd)) return env->NewStringUTF("This model has no active vision projector. Import a matching mmproj file.");
    const char * rp = env->GetStringUTFChars(jprompt, nullptr);
    const char * ri = env->GetStringUTFChars(jimage, nullptr);
    if (!rp || !ri) {
        if (rp) env->ReleaseStringUTFChars(jprompt, rp);
        if (ri) env->ReleaseStringUTFChars(jimage, ri);
        return env->NewStringUTF("Could not read image prompt or path.");
    }
    std::string prompt(rp), imagePath(ri);
    env->ReleaseStringUTFChars(jprompt, rp);
    env->ReleaseStringUTFChars(jimage, ri);
    prompt += "\n";
    prompt += mtmd_default_marker();
    const char * tmpl = llama_model_chat_template(g_model, nullptr);
    if (tmpl) {
        llama_chat_message msg = {"user", prompt.c_str()};
        std::vector<char> formatted(prompt.size() * 4 + 2048);
        int n = llama_chat_apply_template(tmpl, &msg, 1, true, formatted.data(), (int)formatted.size());
        if (n > 0) {
            if ((size_t)n >= formatted.size()) {
                formatted.resize((size_t)n + 1);
                n = llama_chat_apply_template(tmpl, &msg, 1, true, formatted.data(), (int)formatted.size());
            }
            if (n > 0) prompt.assign(formatted.data(), (size_t)n);
        }
    }
    mtmd_helper_init_opt imageOpts = mtmd_helper_init_opt_default();
    mtmd_helper_bitmap_wrapper image = mtmd_helper_bitmap_init_from_file(
        g_mtmd, imagePath.c_str(), false, imageOpts);
    mtmd_bitmap * bitmap = image.bitmap;
    if (!bitmap) {
        if (image.video_ctx) mtmd_helper_video_free(image.video_ctx);
        return env->NewStringUTF("Could not decode image. Try JPEG or PNG.");
    }
    mtmd_input_text input = {prompt.c_str(), true, true};
    mtmd_input_chunks * chunks = mtmd_input_chunks_init();
    if (!chunks) {
        mtmd_bitmap_free(bitmap);
        if (image.video_ctx) mtmd_helper_video_free(image.video_ctx);
        return env->NewStringUTF("Could not allocate vision input.");
    }
    const mtmd_bitmap * bitmaps[] = {bitmap};
    int rc = mtmd_tokenize(g_mtmd, chunks, &input, bitmaps, 1);
    mtmd_bitmap_free(bitmap);
    if (image.video_ctx) mtmd_helper_video_free(image.video_ctx);
    if (rc != 0) {
        mtmd_input_chunks_free(chunks);
        return env->NewStringUTF("Vision preprocessing failed. Check that the mmproj matches this model.");
    }
    llama_memory_clear(llama_get_memory(g_ctx), true);
    llama_pos past = 0;
    rc = mtmd_helper_eval_chunks(g_mtmd, g_ctx, chunks, 0, 0, 128, true, &past);
    mtmd_input_chunks_free(chunks);
    if (rc != 0) return env->NewStringUTF("The model could not process this image. Try a smaller image.");
    int limit = std::max(1, std::min((int)maxTokens, 1024));
    if ((uint64_t)past + (uint64_t)limit >= llama_n_ctx(g_ctx)) return env->NewStringUTF("Image and prompt exceed model context. Reduce output tokens or image size.");
    llama_sampler * sampler = llama_sampler_chain_init(llama_sampler_chain_default_params());
    if (!sampler) return env->NewStringUTF("Could not initialize sampler.");
    if (temperature <= 0.001f) llama_sampler_chain_add(sampler, llama_sampler_init_greedy());
    else {
        llama_sampler_chain_add(sampler, llama_sampler_init_top_k(40));
        llama_sampler_chain_add(sampler, llama_sampler_init_temp(temperature));
        llama_sampler_chain_add(sampler, llama_sampler_init_dist(1234));
    }
    llama_batch batch = llama_batch_init(1, 0, 1);
    if (!batch.token) {
        llama_sampler_free(sampler);
        return env->NewStringUTF("Could not allocate inference batch.");
    }
    std::string output;
    for (int i = 0; i < limit; ++i) {
        llama_token token = llama_sampler_sample(sampler, g_ctx, -1);
        llama_sampler_accept(sampler, token);
        if (llama_vocab_is_eog(g_vocab, token)) break;
        char piece[512];
        int n = llama_token_to_piece(g_vocab, token, piece, sizeof(piece), 0, true);
        if (n > 0) output.append(piece, (size_t)n);
        batch.n_tokens = 1;
        batch.token[0] = token;
        batch.pos[0] = past++;
        batch.n_seq_id[0] = 1;
        batch.seq_id[0][0] = 0;
        batch.logits[0] = true;
        if (llama_decode(g_ctx, batch) != 0) break;
    }
    llama_batch_free(batch);
    llama_sampler_free(sampler);
    return localai_new_jstring(env, output);
}
