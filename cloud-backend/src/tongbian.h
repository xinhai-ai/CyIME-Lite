#pragma once

#include "json_min.h"

#include <algorithm>
#include <atomic>
#include <cmath>
#include <condition_variable>
#include <cstdint>
#include <cstring>
#include <fcntl.h>
#include <functional>
#if defined(__x86_64__) || defined(_M_X64)
#include <cpuid.h>
#include <immintrin.h>
#endif
#include <limits>
#include <mutex>
#include <string>
#include <sys/mman.h>
#include <sys/stat.h>
#include <thread>
#include <unistd.h>
#include <unordered_map>
#include <utility>
#include <vector>

namespace cyime_cloud {

// ---- Reusable minimal thread pool (avoids per-matmul pthread spawn overhead) ----
class MiniPool {
public:
    explicit MiniPool(int n_threads) {
        if (n_threads <= 1) return;
        workers_.reserve(static_cast<size_t>(n_threads - 1));
        for (int i = 1; i < n_threads; ++i) {
            workers_.emplace_back([this, i]() { worker_loop(i); });
        }
    }

    ~MiniPool() {
        {
            std::lock_guard<std::mutex> lk(mu_);
            stop_ = true;
            ++gen_;
        }
        cv_.notify_all();
        for (auto& w : workers_) {
            if (w.joinable()) w.join();
        }
    }

    int size() const { return static_cast<int>(workers_.size()) + 1; }

    template <typename Fn>
    void parallel_for(int count, Fn&& fn) {
        if (workers_.empty() || count <= 1) {
            for (int i = 0; i < count; ++i) fn(i);
            return;
        }
        // Thread-safe concurrent fallback: if another request currently owns the worker pool,
        // execute inline on the caller thread without blocking or racing on cur_task_.
        std::unique_lock<std::mutex> call_lk(call_mu_, std::try_to_lock);
        if (!call_lk.owns_lock()) {
            for (int i = 0; i < count; ++i) fn(i);
            return;
        }
        int total_threads = size();
        if (count < total_threads) total_threads = count;
        std::atomic<int> next{0};
        std::atomic<int> remaining{total_threads - 1};
        std::function<void(int)> task = [&](int) {
            while (true) {
                int idx = next.fetch_add(1, std::memory_order_relaxed);
                if (idx >= count) break;
                fn(idx);
            }
        };
        {
            std::lock_guard<std::mutex> lk(mu_);
            cur_task_ = &task;
            cur_active_ = total_threads - 1;
            cur_remaining_ = &remaining;
            ++gen_;
        }
        cv_.notify_all();
        task(0);
        // Spin briefly then wait
        while (remaining.load(std::memory_order_acquire) > 0) {
            std::this_thread::yield();
        }
        std::lock_guard<std::mutex> lk(mu_);
        cur_task_ = nullptr;
    }

private:
    void worker_loop(int id) {
        uint64_t seen = 0;
        while (true) {
            std::function<void(int)>* task_ptr = nullptr;
            std::atomic<int>* rem_ptr = nullptr;
            {
                std::unique_lock<std::mutex> lk(mu_);
                cv_.wait(lk, [&]() { return stop_ || gen_ != seen; });
                if (stop_) return;
                seen = gen_;
                if (id <= cur_active_ && cur_task_) {
                    task_ptr = cur_task_;
                    rem_ptr = cur_remaining_;
                }
            }
            if (task_ptr) {
                (*task_ptr)(id);
                rem_ptr->fetch_sub(1, std::memory_order_release);
            }
        }
    }

    std::vector<std::thread> workers_;
    std::mutex call_mu_;
    std::mutex mu_;
    std::condition_variable cv_;
    bool stop_ = false;
    uint64_t gen_ = 0;
    int cur_active_ = 0;
    std::function<void(int)>* cur_task_ = nullptr;
    std::atomic<int>* cur_remaining_ = nullptr;
};

// ---- FP16 / BF16 -> FP32 conversion ----
inline float fp16_to_fp32(uint16_t h) {
    uint32_t sign = static_cast<uint32_t>(h >> 15) << 31;
    uint32_t exp = (h >> 10) & 0x1F;
    uint32_t frac = h & 0x3FF;
    uint32_t bits = 0;
    if (exp == 0) {
        if (frac == 0) {
            bits = sign;
        } else {
            exp = 127 - 14;
            while ((frac & 0x400) == 0) {
                frac <<= 1;
                --exp;
            }
            frac &= 0x3FF;
            bits = sign | (exp << 23) | (frac << 13);
        }
    } else if (exp == 31) {
        bits = sign | 0x7F800000u | (frac << 13);
    } else {
        bits = sign | ((exp + (127 - 15)) << 23) | (frac << 13);
    }
    float out;
    std::memcpy(&out, &bits, sizeof(out));
    return out;
}

inline float bf16_to_fp32(uint16_t b) {
    uint32_t bits = static_cast<uint32_t>(b) << 16;
    float out;
    std::memcpy(&out, &bits, sizeof(out));
    return out;
}

// ---- Q8_0 quantized weight matrix (32 int8 weights + 1 float scale per block) ----
struct Q8Matrix {
    static constexpr int BLOCK = 32;
    int rows = 0;
    int cols = 0;
    std::vector<int8_t> weights;
    std::vector<float> scales;

    static bool has_avx2_fma() {
#if defined(__x86_64__) || defined(_M_X64)
        static const bool ok = []() {
            unsigned int eax = 0, ebx = 0, ecx = 0, edx = 0;
            if (!__get_cpuid(1, &eax, &ebx, &ecx, &edx)) return false;
            bool has_osxsave = (ecx & (1u << 27)) != 0;
            bool has_avx = (ecx & (1u << 28)) != 0;
            bool has_fma = (ecx & (1u << 12)) != 0;
            if (!has_osxsave || !has_avx || !has_fma) return false;
            unsigned int xcr0_lo = 0, xcr0_hi = 0;
            __asm__ volatile("xgetbv" : "=a"(xcr0_lo), "=d"(xcr0_hi) : "c"(0));
            if ((xcr0_lo & 0x6u) != 0x6u) return false;
            if (!__get_cpuid_count(7, 0, &eax, &ebx, &ecx, &edx)) return false;
            return (ebx & (1u << 5)) != 0;  // AVX2
        }();
        return ok;
#else
        return false;
#endif
    }

    void quantize_from_f32(const float* src, int r, int c) {
        rows = r;
        cols = c;
        int blocks_per_row = c / BLOCK;
        weights.resize(static_cast<size_t>(r) * c);
        scales.resize(static_cast<size_t>(r) * blocks_per_row);
        for (int row = 0; row < r; ++row) {
            const float* s = src + static_cast<size_t>(row) * c;
            int8_t* w = weights.data() + static_cast<size_t>(row) * c;
            float* sc = scales.data() + static_cast<size_t>(row) * blocks_per_row;
            for (int b = 0; b < blocks_per_row; ++b) {
                const float* sb = s + b * BLOCK;
                int8_t* wb = w + b * BLOCK;
                float m = 0.0f;
                for (int k = 0; k < BLOCK; ++k) {
                    float a = std::fabs(sb[k]);
                    if (a > m) m = a;
                }
                float scale = m / 127.0f;
                float inv = (scale > 0.0f) ? (1.0f / scale) : 0.0f;
                sc[b] = scale;
                for (int k = 0; k < BLOCK; ++k) {
                    int q = static_cast<int>(std::lrintf(sb[k] * inv));
                    if (q > 127) q = 127;
                    if (q < -127) q = -127;
                    wb[k] = static_cast<int8_t>(q);
                }
            }
        }
    }

    void dequantize_row(int row, float* out) const {
        int blocks_per_row = cols / BLOCK;
        const int8_t* w = weights.data() + static_cast<size_t>(row) * cols;
        const float* sc = scales.data() + static_cast<size_t>(row) * blocks_per_row;
        for (int b = 0; b < blocks_per_row; ++b) {
            float s = sc[b];
            const int8_t* wb = w + b * BLOCK;
            float* ob = out + b * BLOCK;
            for (int k = 0; k < BLOCK; ++k) ob[k] = static_cast<float>(wb[k]) * s;
        }
    }

    static float dot_row_scalar(const float* x, const int8_t* w, const float* sc, int blocks) {
        float total = 0.0f;
        for (int b = 0; b < blocks; ++b) {
            float acc = 0.0f;
            const float* xb = x + b * BLOCK;
            const int8_t* wb = w + b * BLOCK;
            for (int k = 0; k < BLOCK; ++k) acc += xb[k] * static_cast<float>(wb[k]);
            total += acc * sc[b];
        }
        return total;
    }

#if defined(__x86_64__) || defined(_M_X64)
    __attribute__((target("avx2,fma")))
    static float dot_row_avx2(const float* x, const int8_t* w, const float* sc, int blocks) {
        __m256 sum = _mm256_setzero_ps();
        for (int b = 0; b < blocks; ++b) {
            const float* xb = x + b * 32;
            const int8_t* wb = w + b * 32;
            __m128i q0 = _mm_loadl_epi64(reinterpret_cast<const __m128i*>(wb));
            __m128i q1 = _mm_loadl_epi64(reinterpret_cast<const __m128i*>(wb + 8));
            __m128i q2 = _mm_loadl_epi64(reinterpret_cast<const __m128i*>(wb + 16));
            __m128i q3 = _mm_loadl_epi64(reinterpret_cast<const __m128i*>(wb + 24));

            __m256 w0 = _mm256_cvtepi32_ps(_mm256_cvtepi8_epi32(q0));
            __m256 w1 = _mm256_cvtepi32_ps(_mm256_cvtepi8_epi32(q1));
            __m256 w2 = _mm256_cvtepi32_ps(_mm256_cvtepi8_epi32(q2));
            __m256 w3 = _mm256_cvtepi32_ps(_mm256_cvtepi8_epi32(q3));

            __m256 x0 = _mm256_loadu_ps(xb);
            __m256 x1 = _mm256_loadu_ps(xb + 8);
            __m256 x2 = _mm256_loadu_ps(xb + 16);
            __m256 x3 = _mm256_loadu_ps(xb + 24);

            __m256 acc = _mm256_mul_ps(x0, w0);
            acc = _mm256_fmadd_ps(x1, w1, acc);
            acc = _mm256_fmadd_ps(x2, w2, acc);
            acc = _mm256_fmadd_ps(x3, w3, acc);

            __m256 s = _mm256_set1_ps(sc[b]);
            sum = _mm256_fmadd_ps(acc, s, sum);
        }
        __m128 lo = _mm256_castps256_ps128(sum);
        __m128 hi = _mm256_extractf128_ps(sum, 1);
        __m128 s128 = _mm_add_ps(lo, hi);
        s128 = _mm_hadd_ps(s128, s128);
        s128 = _mm_hadd_ps(s128, s128);
        return _mm_cvtss_f32(s128);
    }
#endif

    // y[m, rows] = x[m, cols] @ W[rows, cols]^T + bias[rows] (optional)
    void matmul(const float* x, int m, float* y, const float* bias, MiniPool* pool) const {
        const int blocks = cols / BLOCK;
        const bool use_avx = has_avx2_fma();
        constexpr int CHUNK = 32;
        int n_chunks = (rows + CHUNK - 1) / CHUNK;

        auto work = [&](int chunk_idx) {
            int r0 = chunk_idx * CHUNK;
            int r1 = std::min(r0 + CHUNK, rows);
            for (int r = r0; r < r1; ++r) {
                const int8_t* w = weights.data() + static_cast<size_t>(r) * cols;
                const float* sc = scales.data() + static_cast<size_t>(r) * blocks;
                float bval = bias ? bias[r] : 0.0f;
                for (int i = 0; i < m; ++i) {
                    const float* xi = x + static_cast<size_t>(i) * cols;
                    float dot =
#if defined(__x86_64__) || defined(_M_X64)
                        use_avx ? dot_row_avx2(xi, w, sc, blocks) :
#endif
                        dot_row_scalar(xi, w, sc, blocks);
                    y[static_cast<size_t>(i) * rows + r] = dot + bval;
                }
            }
        };

        if (pool && pool->size() > 1 && rows >= 256) {
            pool->parallel_for(n_chunks, work);
        } else {
            for (int c = 0; c < n_chunks; ++c) work(c);
        }
    }
};

// ---- Hanzhang Tongbian (P2C) Engine ----
class TongbianEngine {
public:
    struct Candidate {
        std::string text;
        double score = 0.0;
    };

    bool load(const std::string& qjm_path, int threads, std::string& err) {
        int fd = ::open(qjm_path.c_str(), O_RDONLY);
        if (fd < 0) {
            err = "cannot open qjm: " + qjm_path;
            return false;
        }
        struct stat st{};
        if (::fstat(fd, &st) != 0 || st.st_size < 32) {
            ::close(fd);
            err = "invalid qjm file size";
            return false;
        }
        size_t file_size = static_cast<size_t>(st.st_size);
        const uint8_t* mapped = static_cast<const uint8_t*>(
            ::mmap(nullptr, file_size, PROT_READ, MAP_PRIVATE, fd, 0));
        ::close(fd);
        if (mapped == MAP_FAILED) {
            err = "mmap failed for qjm";
            return false;
        }

        struct UnmapGuard {
            const uint8_t* p;
            size_t len;
            ~UnmapGuard() { ::munmap(const_cast<uint8_t*>(p), len); }
        } guard{mapped, file_size};

        if (std::memcmp(mapped, "QINGJIAN", 8) != 0) {
            err = "bad qjm magic";
            return false;
        }
        uint32_t section_count = 0;
        std::memcpy(&section_count, mapped + 12, 4);
        if (32 + static_cast<size_t>(section_count) * 24 > file_size) {
            err = "truncated qjm section table";
            return false;
        }

        const uint8_t* conf_ptr = nullptr; size_t conf_len = 0;
        const uint8_t* vocb_ptr = nullptr; size_t vocb_len = 0;
        const uint8_t* saft_ptr = nullptr; size_t saft_len = 0;
        for (uint32_t i = 0; i < section_count; ++i) {
            const uint8_t* e = mapped + 32 + static_cast<size_t>(i) * 24;
            uint64_t off = 0, len = 0;
            std::memcpy(&off, e + 8, 8);
            std::memcpy(&len, e + 16, 8);
            if (off + len > file_size) {
                err = "qjm section out of bounds";
                return false;
            }
            if (std::memcmp(e, "CONF", 4) == 0) { conf_ptr = mapped + off; conf_len = len; }
            else if (std::memcmp(e, "VOCB", 4) == 0) { vocb_ptr = mapped + off; vocb_len = len; }
            else if (std::memcmp(e, "SAFT", 4) == 0) { saft_ptr = mapped + off; saft_len = len; }
        }
        if (!conf_ptr || !vocb_ptr || !saft_ptr) {
            err = "missing CONF/VOCB/SAFT sections in qjm";
            return false;
        }

        // 1. Parse CONF
        cyime_json::Value conf_json;
        if (!cyime_json::parse(std::string_view(reinterpret_cast<const char*>(conf_ptr), conf_len), conf_json)) {
            err = "invalid CONF json";
            return false;
        }
        vocab_size_ = static_cast<int>(conf_json.get_int("vocab_size"));
        n_layer_ = static_cast<int>(conf_json.get_int("n_layer"));
        n_embd_ = static_cast<int>(conf_json.get_int("n_embd"));
        n_head_ = static_cast<int>(conf_json.get_int("n_head"));
        context_ = static_cast<int>(conf_json.get_int("context"));
        if (vocab_size_ <= 0 || n_layer_ <= 0 || n_embd_ <= 0 || n_head_ <= 0 ||
            (n_embd_ % Q8Matrix::BLOCK) != 0 || (n_embd_ % n_head_) != 0) {
            err = "unsupported tongbian config dimensions";
            return false;
        }
        head_dim_ = n_embd_ / n_head_;

        // 2. Parse VOCB
        cyime_json::Value vocb_json;
        if (!cyime_json::parse(std::string_view(reinterpret_cast<const char*>(vocb_ptr), vocb_len), vocb_json)) {
            err = "invalid VOCB json";
            return false;
        }
        const auto* tok_arr = vocb_json.get("tokens");
        if (!tok_arr || !tok_arr->is_arr() || static_cast<int>(tok_arr->arr.size()) != vocab_size_) {
            err = "vocab size mismatch";
            return false;
        }
        tokens_.clear();
        tokens_.reserve(vocab_size_);
        char_to_id_.clear();
        char_to_id_.reserve(vocab_size_ * 2);
        sep_id_ = -1;
        for (int i = 0; i < vocab_size_; ++i) {
            const std::string& t = tok_arr->arr[i].str;
            tokens_.push_back(t);
            if (t == "<sep>") {
                sep_id_ = i;
            } else {
                // Single UTF-8 codepoint check
                uint32_t cp = 0;
                size_t adv = decode_utf8(t.data(), t.size(), cp);
                if (adv == t.size() && adv > 0) {
                    char_to_id_[cp] = static_cast<uint32_t>(i);
                }
            }
        }
        if (sep_id_ < 0) {
            err = "missing <sep> token in VOCB";
            return false;
        }

        // 3. Parse SAFT (safetensors)
        if (saft_len < 8) { err = "truncated safetensors"; return false; }
        uint64_t hdr_len = 0;
        std::memcpy(&hdr_len, saft_ptr, 8);
        if (8 + hdr_len > saft_len) { err = "invalid safetensors header length"; return false; }
        cyime_json::Value hdr;
        if (!cyime_json::parse(std::string_view(reinterpret_cast<const char*>(saft_ptr + 8), hdr_len), hdr)) {
            err = "invalid safetensors json header";
            return false;
        }
        const uint8_t* data_base = saft_ptr + 8 + hdr_len;
        size_t data_avail = saft_len - 8 - hdr_len;

        auto load_f32 = [&](const std::string& name, size_t expected_elems, std::vector<float>& dst) -> bool {
            const auto* info = hdr.get(name);
            if (!info || !info->is_obj()) { err = "missing tensor: " + name; return false; }
            std::string dtype = info->get_str("dtype");
            const auto* offs = info->get("data_offsets");
            if (!offs || !offs->is_arr() || offs->arr.size() != 2) { err = "bad offsets: " + name; return false; }
            size_t s = static_cast<size_t>(offs->arr[0].num);
            size_t e = static_cast<size_t>(offs->arr[1].num);
            if (e < s || e > data_avail) { err = "tensor bounds: " + name; return false; }
            const uint8_t* raw = data_base + s;
            size_t bytes = e - s;
            dst.resize(expected_elems);
            if (dtype == "F16") {
                if (bytes != expected_elems * 2) { err = "f16 size mismatch: " + name; return false; }
                const uint16_t* p16 = reinterpret_cast<const uint16_t*>(raw);
                for (size_t i = 0; i < expected_elems; ++i) dst[i] = fp16_to_fp32(p16[i]);
            } else if (dtype == "BF16") {
                if (bytes != expected_elems * 2) { err = "bf16 size mismatch: " + name; return false; }
                const uint16_t* p16 = reinterpret_cast<const uint16_t*>(raw);
                for (size_t i = 0; i < expected_elems; ++i) dst[i] = bf16_to_fp32(p16[i]);
            } else if (dtype == "F32") {
                if (bytes != expected_elems * 4) { err = "f32 size mismatch: " + name; return false; }
                std::memcpy(dst.data(), raw, bytes);
            } else {
                err = "unsupported dtype " + dtype + " for " + name;
                return false;
            }
            return true;
        };

        std::vector<float> tmp;
        if (!load_f32("tok_emb.weight", static_cast<size_t>(vocab_size_) * n_embd_, tmp)) return false;
        tok_emb_.quantize_from_f32(tmp.data(), vocab_size_, n_embd_);

        if (!load_f32("pos_emb.weight", static_cast<size_t>(context_) * n_embd_, pos_emb_)) return false;
        if (!load_f32("ln_f.weight", n_embd_, ln_f_w_)) return false;
        if (!load_f32("ln_f.bias", n_embd_, ln_f_b_)) return false;

        blocks_.resize(n_layer_);
        for (int i = 0; i < n_layer_; ++i) {
            std::string p = "blocks." + std::to_string(i) + ".";
            auto& b = blocks_[i];
            if (!load_f32(p + "ln1.weight", n_embd_, b.ln1_w)) return false;
            if (!load_f32(p + "ln1.bias", n_embd_, b.ln1_b)) return false;
            if (!load_f32(p + "attn.qkv.weight", static_cast<size_t>(3 * n_embd_) * n_embd_, tmp)) return false;
            b.qkv_w.quantize_from_f32(tmp.data(), 3 * n_embd_, n_embd_);
            if (!load_f32(p + "attn.qkv.bias", 3 * n_embd_, b.qkv_b)) return false;

            if (!load_f32(p + "attn.proj.weight", static_cast<size_t>(n_embd_) * n_embd_, tmp)) return false;
            b.attn_proj_w.quantize_from_f32(tmp.data(), n_embd_, n_embd_);
            if (!load_f32(p + "attn.proj.bias", n_embd_, b.attn_proj_b)) return false;

            if (!load_f32(p + "ln2.weight", n_embd_, b.ln2_w)) return false;
            if (!load_f32(p + "ln2.bias", n_embd_, b.ln2_b)) return false;

            if (!load_f32(p + "mlp.fc.weight", static_cast<size_t>(4 * n_embd_) * n_embd_, tmp)) return false;
            b.fc_w.quantize_from_f32(tmp.data(), 4 * n_embd_, n_embd_);
            if (!load_f32(p + "mlp.fc.bias", 4 * n_embd_, b.fc_b)) return false;

            if (!load_f32(p + "mlp.proj.weight", static_cast<size_t>(n_embd_) * 4 * n_embd_, tmp)) return false;
            b.mlp_proj_w.quantize_from_f32(tmp.data(), n_embd_, 4 * n_embd_);
            if (!load_f32(p + "mlp.proj.bias", n_embd_, b.mlp_proj_b)) return false;
        }

        if (threads <= 0) {
            int hw = static_cast<int>(std::thread::hardware_concurrency());
            threads = std::max(1, std::min(hw, 4));
        }
        pool_ = std::make_unique<MiniPool>(threads);
        loaded_ = true;
        return true;
    }

    bool is_loaded() const { return loaded_; }

    std::vector<Candidate> convert(const std::string& keys, int beam, int max_chars) const {
        std::vector<Candidate> results;
        if (!loaded_ || keys.empty()) return results;
        beam = std::max(1, std::min(beam, 6));
        if (max_chars <= 0) max_chars = std::min(static_cast<int>(keys.size()) + 4, 48);

        // Prefix: [EOS=2] + encode(keys) + [sep]
        std::vector<uint32_t> prefix;
        prefix.reserve(keys.size() + 2);
        prefix.push_back(EOS);
        size_t pos = 0;
        while (pos < keys.size()) {
            uint32_t cp = 0;
            size_t adv = decode_utf8(keys.data() + pos, keys.size() - pos, cp);
            if (adv == 0) { ++pos; continue; }
            pos += adv;
            auto it = char_to_id_.find(cp);
            prefix.push_back(it == char_to_id_.end() ? UNK : it->second);
        }
        prefix.push_back(static_cast<uint32_t>(sep_id_));

        if (static_cast<int>(prefix.size()) >= context_) return results;
        int avail = context_ - static_cast<int>(prefix.size());
        if (max_chars > avail) max_chars = avail;

        const int max_seq = static_cast<int>(prefix.size()) + max_chars;
        // KV cache per beam: [beam][n_layer][max_seq * n_embd]
        // First prefill prefix into beam 0
        std::vector<std::vector<float>> k_cache(beam, std::vector<float>(static_cast<size_t>(n_layer_) * max_seq * n_embd_, 0.0f));
        std::vector<std::vector<float>> v_cache(beam, std::vector<float>(static_cast<size_t>(n_layer_) * max_seq * n_embd_, 0.0f));

        std::vector<float> logits(static_cast<size_t>(beam) * vocab_size_);
        // Prefill entire prefix at once for beam 0
        forward_prefill(prefix, max_seq, k_cache[0], v_cache[0], logits.data());

        int cur_len = static_cast<int>(prefix.size());
        struct Hyp {
            double score = 0.0;
            std::vector<uint32_t> ids;
        };
        std::vector<Hyp> active(1);
        active[0].score = 0.0;
        std::vector<Hyp> done;

        std::vector<std::vector<float>> k_next(beam, std::vector<float>(static_cast<size_t>(n_layer_) * max_seq * n_embd_, 0.0f));
        std::vector<std::vector<float>> v_next(beam, std::vector<float>(static_cast<size_t>(n_layer_) * max_seq * n_embd_, 0.0f));

        for (int step = 0; step < max_chars; ++step) {
            struct Proposal {
                double score;
                int parent;
                uint32_t token;
            };
            std::vector<Proposal> pool;
            pool.reserve(active.size() * beam);

            for (int b = 0; b < static_cast<int>(active.size()); ++b) {
                const float* row = logits.data() + static_cast<size_t>(b) * vocab_size_;
                // log_softmax + top-k
                float max_v = -std::numeric_limits<float>::infinity();
                for (int j = 0; j < vocab_size_; ++j) {
                    if (row[j] > max_v) max_v = row[j];
                }
                double sum_exp = 0.0;
                for (int j = 0; j < vocab_size_; ++j) sum_exp += std::exp(static_cast<double>(row[j] - max_v));
                double lse = static_cast<double>(max_v) + std::log(sum_exp);

                // Keep top `beam` logits
                std::pair<float, int> top[6];
                int top_n = 0;
                for (int j = 0; j < vocab_size_; ++j) {
                    float val = row[j];
                    if (top_n < beam) {
                        top[top_n++] = {val, j};
                        int k = top_n - 1;
                        while (k > 0 && top[k].first > top[k - 1].first) {
                            std::swap(top[k], top[k - 1]);
                            --k;
                        }
                    } else if (val > top[beam - 1].first) {
                        top[beam - 1] = {val, j};
                        int k = beam - 1;
                        while (k > 0 && top[k].first > top[k - 1].first) {
                            std::swap(top[k], top[k - 1]);
                            --k;
                        }
                    }
                }
                for (int k = 0; k < top_n; ++k) {
                    double lp = static_cast<double>(top[k].first) - lse;
                    pool.push_back({active[b].score + lp, b, static_cast<uint32_t>(top[k].second)});
                }
            }

            std::sort(pool.begin(), pool.end(), [](const Proposal& a, const Proposal& b) {
                return a.score > b.score;
            });

            std::vector<Hyp> next_active;
            std::vector<int> parents;
            std::vector<uint32_t> next_tokens;
            for (const auto& prop : pool) {
                if (prop.token == EOS) {
                    Hyp h = active[prop.parent];
                    h.score = prop.score;
                    done.push_back(std::move(h));
                    continue;
                }
                if (static_cast<int>(next_active.size()) >= beam) continue;
                Hyp h = active[prop.parent];
                h.score = prop.score;
                h.ids.push_back(prop.token);
                next_active.push_back(std::move(h));
                parents.push_back(prop.parent);
                next_tokens.push_back(prop.token);
            }

            if (next_active.empty()) break;
            if (static_cast<int>(done.size()) >= beam) {
                std::sort(done.begin(), done.end(), [](const Hyp& a, const Hyp& b) { return a.score > b.score; });
                if (next_active[0].score <= done[beam - 1].score) break;
            }
            if (step + 1 == max_chars) {
                active = std::move(next_active);
                break;
            }

            // Reorder KV caches for surviving beams (copy only `cur_len` tokens per layer!)
            int nb = static_cast<int>(next_active.size());
            size_t row_bytes = static_cast<size_t>(cur_len) * n_embd_ * sizeof(float);
            for (int b = 0; b < nb; ++b) {
                int p = parents[b];
                for (int l = 0; l < n_layer_; ++l) {
                    size_t off = static_cast<size_t>(l) * max_seq * n_embd_;
                    std::memcpy(k_next[b].data() + off, k_cache[p].data() + off, row_bytes);
                    std::memcpy(v_next[b].data() + off, v_cache[p].data() + off, row_bytes);
                }
            }
            k_cache.swap(k_next);
            v_cache.swap(v_next);

            // Batched single-token decode step across all `nb` beams
            forward_step_batch(next_tokens, cur_len, max_seq, k_cache, v_cache, logits.data());
            ++cur_len;
            active = std::move(next_active);
        }

        if (done.empty()) done = std::move(active);
        std::sort(done.begin(), done.end(), [](const Hyp& a, const Hyp& b) { return a.score > b.score; });
        for (const auto& h : done) {
            std::string text;
            for (uint32_t id : h.ids) {
                if (id < static_cast<uint32_t>(tokens_.size())) text += tokens_[id];
            }
            if (text.empty()) continue;
            bool dup = false;
            for (const auto& r : results) {
                if (r.text == text) { dup = true; break; }
            }
            if (!dup) {
                results.push_back({std::move(text), h.score});
                if (static_cast<int>(results.size()) >= beam) break;
            }
        }
        return results;
    }

    // Teacher-forced P2C log-probability scoring matching Qingjian CharScorer::score_p2c:
    // Prefix: [EOS] + encode(keys) + [sep]; accumulates sum of log P(cand[i] | prefix, cand[0..i-1]).
    // Shares a single prefix prefill and batches all candidates per character step (~6 ms for 8 cands).
    bool score_p2c(
        const std::string& keys,
        const std::vector<std::string>& candidates,
        std::vector<float>& out_scores) const {
        out_scores.clear();
        if (!loaded_ || keys.empty() || candidates.empty()) return false;

        std::vector<uint32_t> prefix;
        prefix.reserve(keys.size() + 2);
        prefix.push_back(EOS);
        encode_chars(keys, prefix);
        prefix.push_back(static_cast<uint32_t>(sep_id_));
        if (static_cast<int>(prefix.size()) >= context_) return false;

        int max_cand_len = 0;
        std::vector<std::vector<uint32_t>> cand_ids(candidates.size());
        for (size_t i = 0; i < candidates.size(); ++i) {
            encode_chars(candidates[i], cand_ids[i]);
            int avail = context_ - static_cast<int>(prefix.size());
            if (static_cast<int>(cand_ids[i].size()) > avail) {
                cand_ids[i].resize(static_cast<size_t>(avail));
            }
            if (static_cast<int>(cand_ids[i].size()) > max_cand_len) {
                max_cand_len = static_cast<int>(cand_ids[i].size());
            }
        }
        if (max_cand_len <= 0) return false;

        const int prefix_len = static_cast<int>(prefix.size());
        const int max_seq = prefix_len + max_cand_len;
        const size_t cache_floats = static_cast<size_t>(n_layer_) * max_seq * n_embd_;

        std::vector<float> base_k(cache_floats, 0.0f);
        std::vector<float> base_v(cache_floats, 0.0f);
        std::vector<float> first_logits(vocab_size_);
        forward_prefill(prefix, max_seq, base_k, base_v, first_logits.data());

        auto log_prob_of = [&](const float* row, uint32_t tok) -> float {
            float max_v = -std::numeric_limits<float>::infinity();
            for (int j = 0; j < vocab_size_; ++j) {
                if (row[j] > max_v) max_v = row[j];
            }
            double sum_exp = 0.0;
            for (int j = 0; j < vocab_size_; ++j) sum_exp += std::exp(static_cast<double>(row[j] - max_v));
            double lse = static_cast<double>(max_v) + std::log(sum_exp);
            return static_cast<float>(static_cast<double>(row[tok]) - lse);
        };

        const size_t N = candidates.size();
        out_scores.assign(N, -1e9f);
        std::vector<int> active;
        active.reserve(N);
        for (size_t i = 0; i < N; ++i) {
            if (cand_ids[i].empty()) continue;
            out_scores[i] = log_prob_of(first_logits.data(), cand_ids[i][0]);
            active.push_back(static_cast<int>(i));
        }
        if (active.empty()) return true;

        std::vector<std::vector<float>> k_cache(active.size(), std::vector<float>(cache_floats, 0.0f));
        std::vector<std::vector<float>> v_cache(active.size(), std::vector<float>(cache_floats, 0.0f));
        size_t prefix_row_bytes = static_cast<size_t>(prefix_len) * n_embd_ * sizeof(float);
        for (size_t b = 0; b < active.size(); ++b) {
            for (int l = 0; l < n_layer_; ++l) {
                size_t off = static_cast<size_t>(l) * max_seq * n_embd_;
                std::memcpy(k_cache[b].data() + off, base_k.data() + off, prefix_row_bytes);
                std::memcpy(v_cache[b].data() + off, base_v.data() + off, prefix_row_bytes);
            }
        }

        std::vector<float> step_logits;
        // Run up to `max_cand_len` steps so every candidate also accumulates log P(EOS | prefix, cand),
        // properly penalizing short partial-prefix candidates (e.g. "感觉使用" for a 15-char sentence).
        for (int step = 0; step < max_cand_len; ++step) {
            std::vector<int> next_active;
            std::vector<uint32_t> step_tokens;
            std::vector<size_t> keep_slots;
            next_active.reserve(active.size());
            step_tokens.reserve(active.size());
            keep_slots.reserve(active.size());
            for (size_t b = 0; b < active.size(); ++b) {
                int ci = active[b];
                if (step < static_cast<int>(cand_ids[ci].size())) {
                    next_active.push_back(ci);
                    step_tokens.push_back(cand_ids[ci][step]);
                    keep_slots.push_back(b);
                }
            }
            if (next_active.empty()) break;
            if (next_active.size() != active.size()) {
                for (size_t nb = 0; nb < keep_slots.size(); ++nb) {
                    if (nb != keep_slots[nb]) {
                        k_cache[nb].swap(k_cache[keep_slots[nb]]);
                        v_cache[nb].swap(v_cache[keep_slots[nb]]);
                    }
                }
                k_cache.resize(next_active.size());
                v_cache.resize(next_active.size());
                active.swap(next_active);
            }

            step_logits.resize(active.size() * vocab_size_);
            forward_step_batch(step_tokens, prefix_len + step, max_seq, k_cache, v_cache, step_logits.data());
            for (size_t b = 0; b < active.size(); ++b) {
                int ci = active[b];
                uint32_t target = (step + 1 < static_cast<int>(cand_ids[ci].size()))
                    ? cand_ids[ci][step + 1]
                    : EOS;
                out_scores[ci] += log_prob_of(step_logits.data() + b * vocab_size_, target);
            }
        }
        return true;
    }

private:
    void encode_chars(const std::string& text, std::vector<uint32_t>& out) const {
        size_t pos = 0;
        while (pos < text.size()) {
            uint32_t cp = 0;
            size_t adv = decode_utf8(text.data() + pos, text.size() - pos, cp);
            if (adv == 0) { ++pos; continue; }
            pos += adv;
            auto it = char_to_id_.find(cp);
            out.push_back(it == char_to_id_.end() ? UNK : it->second);
        }
    }
    static constexpr uint32_t UNK = 1;
    static constexpr uint32_t EOS = 2;

    struct Block {
        std::vector<float> ln1_w, ln1_b;
        Q8Matrix qkv_w;
        std::vector<float> qkv_b;
        Q8Matrix attn_proj_w;
        std::vector<float> attn_proj_b;
        std::vector<float> ln2_w, ln2_b;
        Q8Matrix fc_w;
        std::vector<float> fc_b;
        Q8Matrix mlp_proj_w;
        std::vector<float> mlp_proj_b;
    };

    static size_t decode_utf8(const char* s, size_t len, uint32_t& cp) {
        if (len == 0) return 0;
        unsigned char c0 = static_cast<unsigned char>(s[0]);
        if (c0 < 0x80) { cp = c0; return 1; }
        if ((c0 & 0xE0) == 0xC0 && len >= 2) {
            cp = ((c0 & 0x1F) << 6) | (static_cast<unsigned char>(s[1]) & 0x3F);
            return 2;
        }
        if ((c0 & 0xF0) == 0xE0 && len >= 3) {
            cp = ((c0 & 0x0F) << 12) | ((static_cast<unsigned char>(s[1]) & 0x3F) << 6) |
                 (static_cast<unsigned char>(s[2]) & 0x3F);
            return 3;
        }
        if ((c0 & 0xF8) == 0xF0 && len >= 4) {
            cp = ((c0 & 0x07) << 18) | ((static_cast<unsigned char>(s[1]) & 0x3F) << 12) |
                 ((static_cast<unsigned char>(s[2]) & 0x3F) << 6) |
                 (static_cast<unsigned char>(s[3]) & 0x3F);
            return 4;
        }
        cp = c0;
        return 1;
    }

    static void layer_norm(const float* x, const float* w, const float* b, int m, int c, float* out) {
        for (int i = 0; i < m; ++i) {
            const float* xi = x + static_cast<size_t>(i) * c;
            float* oi = out + static_cast<size_t>(i) * c;
            double sum = 0.0;
            for (int j = 0; j < c; ++j) sum += xi[j];
            float mean = static_cast<float>(sum / c);
            double var = 0.0;
            for (int j = 0; j < c; ++j) {
                float d = xi[j] - mean;
                var += static_cast<double>(d) * d;
            }
            float inv = 1.0f / std::sqrt(static_cast<float>(var / c) + 1e-5f);
            for (int j = 0; j < c; ++j) oi[j] = (xi[j] - mean) * inv * w[j] + b[j];
        }
    }

    static void gelu_inplace(float* x, size_t n) {
        constexpr float kInvSqrt2 = 0.7071067811865475244f;
        for (size_t i = 0; i < n; ++i) {
            float v = x[i];
            x[i] = 0.5f * v * (1.0f + std::erff(v * kInvSqrt2));
        }
    }

    void forward_prefill(
        const std::vector<uint32_t>& ids,
        int max_seq,
        std::vector<float>& k_cache,
        std::vector<float>& v_cache,
        float* out_logits) const {
        const int T = static_cast<int>(ids.size());
        const int C = n_embd_;
        const float scale = 1.0f / std::sqrt(static_cast<float>(head_dim_));

        std::vector<float> x(static_cast<size_t>(T) * C);
        for (int t = 0; t < T; ++t) {
            float* xt = x.data() + static_cast<size_t>(t) * C;
            tok_emb_.dequantize_row(static_cast<int>(ids[t]), xt);
            const float* pt = pos_emb_.data() + static_cast<size_t>(t) * C;
            for (int j = 0; j < C; ++j) xt[j] += pt[j];
        }

        std::vector<float> h(static_cast<size_t>(T) * C);
        std::vector<float> qkv(static_cast<size_t>(T) * 3 * C);
        std::vector<float> attn_out(static_cast<size_t>(T) * C);
        std::vector<float> proj(static_cast<size_t>(T) * C);
        std::vector<float> mlp_h(static_cast<size_t>(T) * 4 * C);
        std::vector<float> scores(T);

        for (int l = 0; l < n_layer_; ++l) {
            const auto& blk = blocks_[l];
            layer_norm(x.data(), blk.ln1_w.data(), blk.ln1_b.data(), T, C, h.data());
            blk.qkv_w.matmul(h.data(), T, qkv.data(), blk.qkv_b.data(), pool_.get());

            float* kl = k_cache.data() + static_cast<size_t>(l) * max_seq * C;
            float* vl = v_cache.data() + static_cast<size_t>(l) * max_seq * C;
            for (int t = 0; t < T; ++t) {
                const float* row = qkv.data() + static_cast<size_t>(t) * 3 * C;
                std::memcpy(kl + static_cast<size_t>(t) * C, row + C, static_cast<size_t>(C) * sizeof(float));
                std::memcpy(vl + static_cast<size_t>(t) * C, row + 2 * C, static_cast<size_t>(C) * sizeof(float));
            }

            std::fill(attn_out.begin(), attn_out.end(), 0.0f);
            for (int t = 0; t < T; ++t) {
                const float* qt = qkv.data() + static_cast<size_t>(t) * 3 * C;
                float* ot = attn_out.data() + static_cast<size_t>(t) * C;
                for (int hd = 0; hd < n_head_; ++hd) {
                    int h_off = hd * head_dim_;
                    const float* qh = qt + h_off;
                    float max_s = -std::numeric_limits<float>::infinity();
                    for (int s = 0; s <= t; ++s) {
                        const float* kh = kl + static_cast<size_t>(s) * C + h_off;
                        float dot = 0.0f;
                        for (int d = 0; d < head_dim_; ++d) dot += qh[d] * kh[d];
                        float sc = dot * scale;
                        scores[s] = sc;
                        if (sc > max_s) max_s = sc;
                    }
                    float sum_e = 0.0f;
                    for (int s = 0; s <= t; ++s) {
                        scores[s] = std::exp(scores[s] - max_s);
                        sum_e += scores[s];
                    }
                    float inv_e = 1.0f / sum_e;
                    float* oh = ot + h_off;
                    for (int s = 0; s <= t; ++s) {
                        float w = scores[s] * inv_e;
                        const float* vh = vl + static_cast<size_t>(s) * C + h_off;
                        for (int d = 0; d < head_dim_; ++d) oh[d] += w * vh[d];
                    }
                }
            }

            blk.attn_proj_w.matmul(attn_out.data(), T, proj.data(), blk.attn_proj_b.data(), pool_.get());
            for (size_t i = 0; i < x.size(); ++i) x[i] += proj[i];

            layer_norm(x.data(), blk.ln2_w.data(), blk.ln2_b.data(), T, C, h.data());
            blk.fc_w.matmul(h.data(), T, mlp_h.data(), blk.fc_b.data(), pool_.get());
            gelu_inplace(mlp_h.data(), mlp_h.size());
            blk.mlp_proj_w.matmul(mlp_h.data(), T, proj.data(), blk.mlp_proj_b.data(), pool_.get());
            for (size_t i = 0; i < x.size(); ++i) x[i] += proj[i];
        }

        // Only need final token logits
        std::vector<float> last_h(C);
        layer_norm(x.data() + static_cast<size_t>(T - 1) * C, ln_f_w_.data(), ln_f_b_.data(), 1, C, last_h.data());
        tok_emb_.matmul(last_h.data(), 1, out_logits, nullptr, pool_.get());
    }

    void forward_step_batch(
        const std::vector<uint32_t>& tokens,
        int pos,
        int max_seq,
        std::vector<std::vector<float>>& k_cache,
        std::vector<std::vector<float>>& v_cache,
        float* out_logits) const {
        const int B = static_cast<int>(tokens.size());
        const int C = n_embd_;
        const float scale = 1.0f / std::sqrt(static_cast<float>(head_dim_));

        std::vector<float> x(static_cast<size_t>(B) * C);
        const float* p_emb = pos_emb_.data() + static_cast<size_t>(pos) * C;
        for (int b = 0; b < B; ++b) {
            float* xb = x.data() + static_cast<size_t>(b) * C;
            tok_emb_.dequantize_row(static_cast<int>(tokens[b]), xb);
            for (int j = 0; j < C; ++j) xb[j] += p_emb[j];
        }

        std::vector<float> h(static_cast<size_t>(B) * C);
        std::vector<float> qkv(static_cast<size_t>(B) * 3 * C);
        std::vector<float> attn_out(static_cast<size_t>(B) * C);
        std::vector<float> proj(static_cast<size_t>(B) * C);
        std::vector<float> mlp_h(static_cast<size_t>(B) * 4 * C);
        std::vector<float> scores(pos + 1);

        for (int l = 0; l < n_layer_; ++l) {
            const auto& blk = blocks_[l];
            layer_norm(x.data(), blk.ln1_w.data(), blk.ln1_b.data(), B, C, h.data());
            blk.qkv_w.matmul(h.data(), B, qkv.data(), blk.qkv_b.data(), pool_.get());

            std::fill(attn_out.begin(), attn_out.end(), 0.0f);
            for (int b = 0; b < B; ++b) {
                const float* row = qkv.data() + static_cast<size_t>(b) * 3 * C;
                float* kl = k_cache[b].data() + static_cast<size_t>(l) * max_seq * C;
                float* vl = v_cache[b].data() + static_cast<size_t>(l) * max_seq * C;
                std::memcpy(kl + static_cast<size_t>(pos) * C, row + C, static_cast<size_t>(C) * sizeof(float));
                std::memcpy(vl + static_cast<size_t>(pos) * C, row + 2 * C, static_cast<size_t>(C) * sizeof(float));

                float* ob = attn_out.data() + static_cast<size_t>(b) * C;
                for (int hd = 0; hd < n_head_; ++hd) {
                    int h_off = hd * head_dim_;
                    const float* qh = row + h_off;
                    float max_s = -std::numeric_limits<float>::infinity();
                    for (int s = 0; s <= pos; ++s) {
                        const float* kh = kl + static_cast<size_t>(s) * C + h_off;
                        float dot = 0.0f;
                        for (int d = 0; d < head_dim_; ++d) dot += qh[d] * kh[d];
                        float sc = dot * scale;
                        scores[s] = sc;
                        if (sc > max_s) max_s = sc;
                    }
                    float sum_e = 0.0f;
                    for (int s = 0; s <= pos; ++s) {
                        scores[s] = std::exp(scores[s] - max_s);
                        sum_e += scores[s];
                    }
                    float inv_e = 1.0f / sum_e;
                    float* oh = ob + h_off;
                    for (int s = 0; s <= pos; ++s) {
                        float w = scores[s] * inv_e;
                        const float* vh = vl + static_cast<size_t>(s) * C + h_off;
                        for (int d = 0; d < head_dim_; ++d) oh[d] += w * vh[d];
                    }
                }
            }

            blk.attn_proj_w.matmul(attn_out.data(), B, proj.data(), blk.attn_proj_b.data(), pool_.get());
            for (size_t i = 0; i < x.size(); ++i) x[i] += proj[i];

            layer_norm(x.data(), blk.ln2_w.data(), blk.ln2_b.data(), B, C, h.data());
            blk.fc_w.matmul(h.data(), B, mlp_h.data(), blk.fc_b.data(), pool_.get());
            gelu_inplace(mlp_h.data(), mlp_h.size());
            blk.mlp_proj_w.matmul(mlp_h.data(), B, proj.data(), blk.mlp_proj_b.data(), pool_.get());
            for (size_t i = 0; i < x.size(); ++i) x[i] += proj[i];
        }

        layer_norm(x.data(), ln_f_w_.data(), ln_f_b_.data(), B, C, h.data());
        tok_emb_.matmul(h.data(), B, out_logits, nullptr, pool_.get());
    }

    bool loaded_ = false;
    int vocab_size_ = 0;
    int n_layer_ = 0;
    int n_embd_ = 0;
    int n_head_ = 0;
    int head_dim_ = 0;
    int context_ = 0;
    int sep_id_ = -1;

    std::vector<std::string> tokens_;
    std::unordered_map<uint32_t, uint32_t> char_to_id_;
    Q8Matrix tok_emb_;
    std::vector<float> pos_emb_;
    std::vector<float> ln_f_w_, ln_f_b_;
    std::vector<Block> blocks_;
    std::unique_ptr<MiniPool> pool_;
};

}  // namespace cyime_cloud
