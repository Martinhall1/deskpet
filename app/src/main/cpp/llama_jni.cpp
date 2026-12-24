#include <jni.h>
#include <android/log.h>
#include <algorithm>
#include <atomic>
#include <chrono>
#include <cstdint>
#include <mutex>
#include <string>
#include <vector>

#include "llama.h"

#define LOG_TAG "DeskPetLlama"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, LOG_TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, LOG_TAG, __VA_ARGS__)

namespace {

struct LlamaHandle {
    llama_model * model = nullptr;
    llama_context * ctx = nullptr;
    const llama_vocab * vocab = nullptr;
    int n_ctx = 2048;
    int n_threads = 4;
    std::atomic<bool> abort{false};
    std::atomic<int> last_in{0};
    std::atomic<int> last_out{0};
    std::atomic<int> last_ms{0};
    std::atomic<int> last_err{0};
    std::atomic<int> last_prompt_ms{0};
    std::atomic<int> last_gen_ms{0};
    std::atomic<int> last_reused{0};
    std::vector<llama_token> cache_tokens; // prompt prefix currently kept in KV cache
};

bool abort_callback(void * data) {
    auto * h = static_cast<LlamaHandle *>(data);
    return h == nullptr || h->abort.load(std::memory_order_relaxed);
}

std::once_flag g_backend_once;

void ensure_backend() {
    std::call_once(g_backend_once, []() { llama_backend_init(); });
}

// Local memory extraction only consumes the "memory list" array; stop as soon as that array is
// complete so the model does not spend tokens on the unused trailing summary paragraph.
bool memory_list_closed(const std::string & out) {
    size_t k1 = out.find("\"memory list\"");
    size_t k2 = out.find("\"memory_list\"");
    size_t k = std::min(k1, k2);
    if (k == std::string::npos) return false;
    size_t b = out.find('[', k);
    if (b == std::string::npos) return false;
    int depth = 0;
    bool in_str = false;
    bool esc = false;
    for (size_t i = b; i < out.size(); ++i) {
        char c = out[i];
        if (in_str) {
            if (esc) esc = false;
            else if (c == '\\') esc = true;
            else if (c == '"') in_str = false;
        } else if (c == '"') {
            in_str = true;
        } else if (c == '[') {
            ++depth;
        } else if (c == ']') {
            --depth;
            if (depth == 0) return true;
        }
    }
    return false;
}

}  // namespace

extern "C" JNIEXPORT jstring JNICALL
Java_com_deskpet_eyes_core_memory_LlamaJni_nativeVersion(JNIEnv * env, jobject) {
    return env->NewStringUTF("llama.cpp-b13665-jni");
}

extern "C" JNIEXPORT jlong JNICALL
Java_com_deskpet_eyes_core_memory_LlamaJni_nativeInit(
        JNIEnv * env, jobject, jstring jpath, jint n_ctx, jint n_threads) {
    ensure_backend();
    const char * cpath = env->GetStringUTFChars(jpath, nullptr);
    std::string path = cpath != nullptr ? cpath : "";
    if (cpath != nullptr) env->ReleaseStringUTFChars(jpath, cpath);
    if (path.empty()) return 0;

    auto * h = new LlamaHandle();
    h->n_ctx = n_ctx > 0 ? n_ctx : 2048;
    h->n_threads = n_threads > 0 ? n_threads : 4;

    llama_model_params mp = llama_model_default_params();
    mp.n_gpu_layers = 0;
    llama_model * model = llama_model_load_from_file(path.c_str(), mp);
    if (model == nullptr) {
        delete h;
        return 0;
    }

    llama_context_params cp = llama_context_default_params();
    cp.n_ctx = static_cast<uint32_t>(h->n_ctx);
    cp.n_batch = static_cast<uint32_t>(h->n_ctx);
    cp.n_ubatch = 512;
    cp.n_threads = h->n_threads;
    cp.n_threads_batch = h->n_threads;
    cp.abort_callback = abort_callback;
    cp.abort_callback_data = h;

    llama_context * ctx = llama_init_from_model(model, cp);
    if (ctx == nullptr) {
        llama_model_free(model);
        delete h;
        return 0;
    }
    h->model = model;
    h->ctx = ctx;
    h->vocab = llama_model_get_vocab(model);
    LOGI("JNI_INIT ok n_ctx=%d threads=%d", h->n_ctx, h->n_threads);
    return static_cast<jlong>(reinterpret_cast<uintptr_t>(h));
}

extern "C" JNIEXPORT jstring JNICALL
Java_com_deskpet_eyes_core_memory_LlamaJni_nativeGenerate(
        JNIEnv * env, jobject, jlong handle, jstring jprompt,
        jint max_tokens, jfloat temperature, jfloat top_p, jint top_k, jint seed, jint opts) {
    auto * h = reinterpret_cast<LlamaHandle *>(handle);
    if (h == nullptr || h->ctx == nullptr || h->vocab == nullptr) return env->NewStringUTF("");
    h->abort.store(false, std::memory_order_relaxed);
    auto t0 = std::chrono::steady_clock::now();

    const char * cprompt = env->GetStringUTFChars(jprompt, nullptr);
    std::string prompt = cprompt != nullptr ? cprompt : "";
    if (cprompt != nullptr) env->ReleaseStringUTFChars(jprompt, cprompt);

    const llama_vocab * vocab = h->vocab;
    int n_prompt = -llama_tokenize(vocab, prompt.c_str(), prompt.size(), nullptr, 0, true, true);
    if (n_prompt <= 0) {
        h->last_err.store(5);
        h->last_in.store(0);
        h->last_out.store(0);
        h->last_ms.store(0);
        return env->NewStringUTF("");
    }
    std::vector<llama_token> tokens(static_cast<size_t>(n_prompt));
    if (llama_tokenize(vocab, prompt.c_str(), prompt.size(), tokens.data(), n_prompt, true, true) < 0) {
        h->last_err.store(5);
        return env->NewStringUTF("");
    }
    int max_gen = max_tokens > 0 ? max_tokens : 256;
    int cap_prompt = h->n_ctx - max_gen - 8;
    if (cap_prompt < 64) {
        cap_prompt = std::max(64, h->n_ctx / 2);
        max_gen = std::max(16, h->n_ctx - cap_prompt - 8);
    }
    if (n_prompt > cap_prompt) {
        int keep_head = std::min(256, cap_prompt / 2);
        int keep_tail = cap_prompt - keep_head;
        std::vector<llama_token> trimmed;
        trimmed.reserve(static_cast<size_t>(cap_prompt));
        trimmed.insert(trimmed.end(), tokens.begin(), tokens.begin() + keep_head);
        trimmed.insert(trimmed.end(), tokens.end() - keep_tail, tokens.end());
        tokens.swap(trimmed);
        n_prompt = static_cast<int>(tokens.size());
    }

    // Prefix KV cache reuse: keep the shared prompt prefix (system prompt + chat template) in KV,
    // only evaluate the changing suffix. Falls back to full clear on small overlap / memory mismatch.
    const bool opt_prefix = (opts & 1) != 0;
    const bool opt_early_stop = (opts & 2) != 0;
    int common = 0;
    if (opt_prefix && !h->cache_tokens.empty()) {
        size_t n = std::min(h->cache_tokens.size(), tokens.size());
        while (common < static_cast<int>(n) && h->cache_tokens[common] == tokens[common]) ++common;
    }
    int reused = 0;
    if (opt_prefix && common >= 64) {
        if (common >= n_prompt) common = n_prompt - 1;
        if (common > 0) {
            bool ok_rm = llama_memory_seq_rm(llama_get_memory(h->ctx), 0, common, -1);
            if (ok_rm) reused = common;
            else {
                llama_memory_clear(llama_get_memory(h->ctx), true);
                common = 0;
            }
        } else {
            llama_memory_clear(llama_get_memory(h->ctx), true);
        }
    } else {
        llama_memory_clear(llama_get_memory(h->ctx), true);
        common = 0;
    }

    llama_sampler_chain_params sparams = llama_sampler_chain_default_params();
    sparams.no_perf = true;
    llama_sampler * smpl = llama_sampler_chain_init(sparams);
    if ((opts & 4) != 0) {
        // Compact schema-only JSON grammar: avoids whitespace/summary tokens and guarantees parseable memory list.
        static const char * kGrammar = R"GBNF(root ::= "{\"memory list\":" list "}"
list ::= "[" (item ("," item)*)? "]"
item ::= "{\"key\":" str ",\"memory_type\":" str ",\"value\":" str ",\"tags\":" tags "}"
tags ::= "[" (str ("," str)*)? "]"
str ::= "\"" char* "\""
char ::= [^"\\\x7F\x00-\x1F] | "\\" (["\\/bfnrt] | "u" [0-9a-fA-F]{4})
)GBNF";
        llama_sampler * gr = llama_sampler_init_grammar(vocab, kGrammar, "root");
        if (gr != nullptr) llama_sampler_chain_add(smpl, gr);
    }
    if (temperature <= 0.0001f) {
        llama_sampler_chain_add(smpl, llama_sampler_init_greedy());
    } else {
        if (top_k > 0) llama_sampler_chain_add(smpl, llama_sampler_init_top_k(top_k));
        if (top_p > 0.0f && top_p < 1.0f) llama_sampler_chain_add(smpl, llama_sampler_init_top_p(top_p, 1));
        llama_sampler_chain_add(smpl, llama_sampler_init_temp(temperature));
        llama_sampler_chain_add(smpl, llama_sampler_init_dist(seed >= 0 ? static_cast<uint32_t>(seed) : LLAMA_DEFAULT_SEED));
    }

    llama_batch_ext * batch = llama_batch_ext_init(h->ctx);
    auto fill_batch = [&](const llama_token * toks, int n, int pos0) -> bool {
        llama_batch_ext_clear(batch);
        for (int i = 0; i < n; ++i) {
            int idx = llama_batch_ext_add_token(batch, 0, toks[i]);
            if (idx < 0) return false;
            llama_pos pos = pos0 + i;
            llama_batch_ext_set_pos(batch, idx, &pos);
            llama_batch_ext_set_output_logits(batch, idx, i == n - 1);
        }
        return true;
    };

    std::string out;
    out.reserve(2048);
    int err = 0;
    bool cancelled = false;
    int n_gen = 0;
    int n_pos = n_prompt;
    int prompt_ms = 0;
    int n_new = n_prompt - common;
    if (!fill_batch(tokens.data() + common, n_new, common)) {
        err = 4;
    } else {
        auto tp0 = std::chrono::steady_clock::now();
        int rc = llama_process(h->ctx, LLAMA_PROCESS_TYPE_DECODE, batch);
        prompt_ms = static_cast<int>(std::chrono::duration_cast<std::chrono::milliseconds>(
            std::chrono::steady_clock::now() - tp0).count());
        if (rc != 0) {
            if (h->abort.load(std::memory_order_relaxed)) cancelled = true;
            else err = 3;
        }
    }

    while (err == 0 && n_gen < max_gen) {
        if (h->abort.load(std::memory_order_relaxed)) {
            cancelled = true;
            break;
        }
        llama_token next = llama_sampler_sample(smpl, h->ctx, -1);
        if (llama_vocab_is_eog(vocab, next)) break;
        char piece[256];
        int n = llama_token_to_piece(vocab, next, piece, sizeof(piece), 0, false);
        if (n > 0) {
            out.append(piece, static_cast<size_t>(n));
        } else if (n < 0) {
            std::vector<char> buf(static_cast<size_t>(-n) + 1);
            int m = llama_token_to_piece(vocab, next, buf.data(), static_cast<int>(buf.size()), 0, false);
            if (m > 0) out.append(buf.data(), static_cast<size_t>(m));
        }
        ++n_gen;
        if (n_gen >= max_gen) break;
        if (opt_early_stop && memory_list_closed(out)) break;
        if (h->abort.load(std::memory_order_relaxed)) {
            cancelled = true;
            break;
        }
        if (n_pos >= h->n_ctx) break;
        if (!fill_batch(&next, 1, n_pos)) {
            err = 4;
            break;
        }
        int rc_step = llama_process(h->ctx, LLAMA_PROCESS_TYPE_DECODE, batch);
        if (rc_step != 0) {
            if (h->abort.load(std::memory_order_relaxed)) cancelled = true;
            else err = 3;
            break;
        }
        ++n_pos;
    }

    llama_batch_ext_free(batch);
    llama_sampler_free(smpl);

    auto ms = std::chrono::duration_cast<std::chrono::milliseconds>(std::chrono::steady_clock::now() - t0).count();
    h->last_in.store(n_prompt);
    h->last_out.store(n_gen);
    h->last_ms.store(static_cast<int>(ms));
    h->last_err.store(cancelled ? 1 : err);
    h->last_prompt_ms.store(prompt_ms);
    h->last_gen_ms.store(std::max(0, static_cast<int>(ms) - prompt_ms));
    h->last_reused.store(reused);
    if (err == 0 && !cancelled) {
        h->cache_tokens = tokens;
    } else {
        // failed/cancelled run may leave partial KV state; force full clear on next call
        h->cache_tokens.clear();
    }
    return env->NewStringUTF(out.c_str());
}

extern "C" JNIEXPORT void JNICALL
Java_com_deskpet_eyes_core_memory_LlamaJni_nativeCancel(JNIEnv *, jobject, jlong handle) {
    auto * h = reinterpret_cast<LlamaHandle *>(handle);
    if (h != nullptr) h->abort.store(true, std::memory_order_relaxed);
}

extern "C" JNIEXPORT jintArray JNICALL
Java_com_deskpet_eyes_core_memory_LlamaJni_nativeStats(JNIEnv * env, jobject, jlong handle) {
    auto * h = reinterpret_cast<LlamaHandle *>(handle);
    jintArray arr = env->NewIntArray(7);
    if (arr == nullptr) return nullptr;
    jint vals[7] = {0, 0, 0, -1, 0, 0, 0};
    if (h != nullptr) {
        vals[0] = h->last_in.load();
        vals[1] = h->last_out.load();
        vals[2] = h->last_ms.load();
        vals[3] = h->last_err.load();
        vals[4] = h->last_prompt_ms.load();
        vals[5] = h->last_gen_ms.load();
        vals[6] = h->last_reused.load();
    }
    env->SetIntArrayRegion(arr, 0, 7, vals);
    return arr;
}

extern "C" JNIEXPORT void JNICALL
Java_com_deskpet_eyes_core_memory_LlamaJni_nativeRelease(JNIEnv *, jobject, jlong handle) {
    auto * h = reinterpret_cast<LlamaHandle *>(handle);
    if (h == nullptr) return;
    if (h->ctx != nullptr) llama_free(h->ctx);
    if (h->model != nullptr) llama_model_free(h->model);
    delete h;
    LOGI("JNI_RELEASE ok");
}
