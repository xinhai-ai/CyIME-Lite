#pragma once

#include "json_min.h"
#include "../third_party/onnxruntime_c_api.h"

#include <algorithm>
#include <cctype>
#include <cstdint>
#include <cstdio>
#include <cstring>
#include <dlfcn.h>
#include <fcntl.h>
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

// ---- Fast streaming BPE tokenizer matching qingjian-neural/src/zhiyi/bpe.rs ----
class ZhiyiBpe {
public:
    bool load(const std::string& path, std::string& err) {
        int fd = ::open(path.c_str(), O_RDONLY);
        if (fd < 0) { err = "cannot open tokenizer.json: " + path; return false; }
        struct stat st{};
        if (::fstat(fd, &st) != 0 || st.st_size <= 0) {
            ::close(fd);
            err = "empty tokenizer.json";
            return false;
        }
        size_t len = static_cast<size_t>(st.st_size);
        const char* data = static_cast<const char*>(::mmap(nullptr, len, PROT_READ, MAP_PRIVATE, fd, 0));
        ::close(fd);
        if (data == MAP_FAILED) { err = "mmap failed for tokenizer.json"; return false; }
        struct Guard {
            const char* p; size_t l;
            ~Guard() { ::munmap(const_cast<char*>(p), l); }
        } guard{data, len};

        cyime_json::Cursor cur{data, data + len};
        if (!cur.consume('{')) { err = "tokenizer.json expected '{'"; return false; }

        std::vector<AddedToken> raw_added;
        std::string unk_str;
        std::vector<std::pair<std::string, std::string>> deferred_merges;
        bool has_vocab = false;

        std::string key;
        while (!cur.consume('}')) {
            if (!cur.parse_string(key) || !cur.consume(':')) {
                err = "malformed tokenizer.json top-level";
                return false;
            }
            if (key == "added_tokens") {
                if (!parse_added_tokens(cur, raw_added)) { err = "bad added_tokens"; return false; }
            } else if (key == "model") {
                if (!parse_model(cur, unk_str, has_vocab, deferred_merges)) {
                    err = "bad model section in tokenizer.json";
                    return false;
                }
            } else {
                if (!cur.skip_value()) { err = "skip failed in tokenizer.json"; return false; }
            }
            cur.consume(',');
        }
        if (!has_vocab) { err = "tokenizer.json missing model.vocab"; return false; }

        if (!deferred_merges.empty()) {
            merges_.reserve(deferred_merges.size() * 2);
            for (size_t rank = 0; rank < deferred_merges.size(); ++rank) {
                add_merge(deferred_merges[rank].first, deferred_merges[rank].second, static_cast<uint32_t>(rank));
            }
        }

        added_.clear();
        for (auto& tok : raw_added) {
            if (tok.content.empty()) continue;
            uint32_t first_cp = 0;
            decode_utf8(tok.content.data(), tok.content.size(), first_cp);
            added_[first_cp].push_back(std::move(tok));
        }
        for (auto& kv : added_) {
            std::sort(kv.second.begin(), kv.second.end(),
                      [](const AddedToken& a, const AddedToken& b) { return a.content.size() > b.content.size(); });
        }

        has_unk_ = false;
        if (!unk_str.empty()) {
            auto it = vocab_.find(unk_str);
            if (it != vocab_.end()) { has_unk_ = true; unk_id_ = it->second; }
        }
        return true;
    }

    std::vector<uint32_t> encode(const std::string& text) const { return encode_with(text, true); }
    std::vector<uint32_t> encode_bare(const std::string& text) const { return encode_with(text, false); }

private:
    static constexpr const char* kSpace = "\xE2\x96\x81";  // U+2581 '▁'

    struct AddedToken {
        std::string content;
        uint32_t id = 0;
        bool lstrip = false;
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

    bool parse_added_tokens(cyime_json::Cursor& cur, std::vector<AddedToken>& out) {
        if (!cur.consume('[')) return false;
        if (cur.consume(']')) return true;
        while (true) {
            if (!cur.consume('{')) return false;
            AddedToken tok;
            std::string k;
            while (!cur.consume('}')) {
                if (!cur.parse_string(k) || !cur.consume(':')) return false;
                if (k == "id") {
                    uint64_t v = 0;
                    if (!cur.parse_uint64(v)) return false;
                    tok.id = static_cast<uint32_t>(v);
                } else if (k == "content") {
                    if (!cur.parse_string(tok.content)) return false;
                } else if (k == "lstrip") {
                    cyime_json::Value b;
                    if (!cur.parse_value(b)) return false;
                    tok.lstrip = b.b;
                } else {
                    if (!cur.skip_value()) return false;
                }
                cur.consume(',');
            }
            out.push_back(std::move(tok));
            if (cur.consume(',')) continue;
            return cur.consume(']');
        }
    }

    void add_merge(const std::string& left, const std::string& right, uint32_t rank) {
        auto it_l = vocab_.find(left);
        if (it_l == vocab_.end()) return;
        auto it_r = vocab_.find(right);
        if (it_r == vocab_.end()) return;
        std::string merged;
        merged.reserve(left.size() + right.size());
        merged.append(left);
        merged.append(right);
        auto it_m = vocab_.find(merged);
        if (it_m == vocab_.end()) return;
        uint64_t key = (static_cast<uint64_t>(it_l->second) << 32) | it_r->second;
        uint64_t val = (static_cast<uint64_t>(rank) << 32) | it_m->second;
        merges_[key] = val;
    }

    bool parse_model(
        cyime_json::Cursor& cur,
        std::string& unk_str,
        bool& has_vocab,
        std::vector<std::pair<std::string, std::string>>& deferred_merges) {
        if (!cur.consume('{')) return false;
        std::string k;
        while (!cur.consume('}')) {
            if (!cur.parse_string(k) || !cur.consume(':')) return false;
            if (k == "vocab") {
                if (!cur.consume('{')) return false;
                vocab_.clear();
                vocab_.reserve(300000);
                if (!cur.consume('}')) {
                    std::string piece;
                    while (true) {
                        if (!cur.parse_string(piece) || !cur.consume(':')) return false;
                        uint64_t id = 0;
                        if (!cur.parse_uint64(id)) return false;
                        vocab_.emplace(std::move(piece), static_cast<uint32_t>(id));
                        if (cur.consume(',')) continue;
                        if (!cur.consume('}')) return false;
                        break;
                    }
                }
                has_vocab = true;
            } else if (k == "merges") {
                if (!cur.consume('[')) return false;
                if (!cur.consume(']')) {
                    if (has_vocab) merges_.reserve(700000);
                    uint32_t rank = 0;
                    std::string a, b;
                    while (true) {
                        cur.skip_ws();
                        if (cur.p < cur.end && *cur.p == '[') {
                            ++cur.p;
                            if (!cur.parse_string(a) || !cur.consume(',') ||
                                !cur.parse_string(b) || !cur.consume(']')) return false;
                        } else {
                            // Space-separated string merge format fallback
                            if (!cur.parse_string(a)) return false;
                            size_t sp = a.find(' ');
                            if (sp == std::string::npos) return false;
                            b = a.substr(sp + 1);
                            a.resize(sp);
                        }
                        if (has_vocab) {
                            add_merge(a, b, rank);
                        } else {
                            deferred_merges.emplace_back(a, b);
                        }
                        ++rank;
                        if (cur.consume(',')) continue;
                        if (!cur.consume(']')) return false;
                        break;
                    }
                }
            } else if (k == "unk_token") {
                cur.skip_ws();
                if (cur.p < cur.end && *cur.p == '"') {
                    if (!cur.parse_string(unk_str)) return false;
                } else {
                    if (!cur.skip_value()) return false;
                }
            } else {
                if (!cur.skip_value()) return false;
            }
            cur.consume(',');
        }
        return true;
    }

    bool next_added(const std::string& text, size_t from, size_t& out_start, size_t& out_end, uint32_t& out_id) const {
        if (added_.empty()) return false;
        size_t pos = from;
        while (pos < text.size()) {
            uint32_t cp = 0;
            size_t adv = decode_utf8(text.data() + pos, text.size() - pos, cp);
            auto it = added_.find(cp);
            if (it != added_.end()) {
                for (const auto& tok : it->second) {
                    if (pos + tok.content.size() <= text.size() &&
                        std::memcmp(text.data() + pos, tok.content.data(), tok.content.size()) == 0) {
                        size_t start = pos;
                        if (tok.lstrip) {
                            while (start > from && std::isspace(static_cast<unsigned char>(text[start - 1]))) {
                                --start;
                            }
                        }
                        out_start = start;
                        out_end = pos + tok.content.size();
                        out_id = tok.id;
                        return true;
                    }
                }
            }
            pos += (adv > 0 ? adv : 1);
        }
        return false;
    }

    std::vector<uint32_t> encode_with(const std::string& text, bool prepend) const {
        std::vector<uint32_t> ids;
        size_t rest = 0;
        size_t s = 0, e = 0;
        uint32_t aid = 0;
        while (next_added(text, rest, s, e, aid)) {
            if (s > rest) encode_segment(text.substr(rest, s - rest), prepend, ids);
            ids.push_back(aid);
            rest = e;
        }
        if (rest < text.size()) encode_segment(text.substr(rest), prepend, ids);
        return ids;
    }

    void encode_segment(const std::string& segment, bool prepend, std::vector<uint32_t>& ids) const {
        if (segment.empty()) return;
        std::string norm;
        norm.reserve(segment.size() + 6);
        for (char c : segment) {
            if (c == ' ') norm.append(kSpace, 3);
            else norm.push_back(c);
        }
        if (prepend && (norm.size() < 3 || std::memcmp(norm.data(), kSpace, 3) != 0)) {
            norm.insert(0, kSpace, 3);
        }
        size_t word_start = 0;
        size_t i = 0;
        while (i < norm.size()) {
            if (i + 3 <= norm.size() && std::memcmp(norm.data() + i, kSpace, 3) == 0) {
                if (i > word_start) {
                    encode_word(norm.data() + word_start, i - word_start, ids);
                    word_start = i;
                }
                i += 3;
            } else {
                uint32_t cp = 0;
                size_t adv = decode_utf8(norm.data() + i, norm.size() - i, cp);
                i += (adv > 0 ? adv : 1);
            }
        }
        if (word_start < norm.size()) {
            encode_word(norm.data() + word_start, norm.size() - word_start, ids);
        }
    }

    void encode_word(const char* data, size_t len, std::vector<uint32_t>& ids) const {
        std::vector<uint32_t> syms;
        syms.reserve(len);
        size_t pos = 0;
        while (pos < len) {
            uint32_t cp = 0;
            size_t adv = decode_utf8(data + pos, len - pos, cp);
            if (adv == 0) adv = 1;
            std::string ch(data + pos, adv);
            auto it = vocab_.find(ch);
            if (it != vocab_.end()) {
                syms.push_back(it->second);
            } else {
                bool all_bytes = true;
                uint32_t b_ids[4];
                for (size_t k = 0; k < adv; ++k) {
                    char hex[8];
                    std::snprintf(hex, sizeof(hex), "<0x%02X>", static_cast<unsigned char>(data[pos + k]));
                    auto bit = vocab_.find(hex);
                    if (bit == vocab_.end()) { all_bytes = false; break; }
                    b_ids[k] = bit->second;
                }
                if (all_bytes) {
                    for (size_t k = 0; k < adv; ++k) syms.push_back(b_ids[k]);
                } else if (has_unk_ && (syms.empty() || syms.back() != unk_id_)) {
                    syms.push_back(unk_id_);
                }
            }
            pos += adv;
        }
        while (syms.size() > 1) {
            uint32_t best_rank = std::numeric_limits<uint32_t>::max();
            uint32_t best_merged = 0;
            size_t best_idx = std::string::npos;
            for (size_t i = 0; i + 1 < syms.size(); ++i) {
                uint64_t key = (static_cast<uint64_t>(syms[i]) << 32) | syms[i + 1];
                auto it = merges_.find(key);
                if (it != merges_.end()) {
                    uint32_t rank = static_cast<uint32_t>(it->second >> 32);
                    if (rank < best_rank) {
                        best_rank = rank;
                        best_merged = static_cast<uint32_t>(it->second & 0xFFFFFFFFu);
                        best_idx = i;
                    }
                }
            }
            if (best_idx == std::string::npos) break;
            syms[best_idx] = best_merged;
            syms.erase(syms.begin() + static_cast<std::ptrdiff_t>(best_idx + 1));
        }
        ids.insert(ids.end(), syms.begin(), syms.end());
    }

    std::unordered_map<std::string, uint32_t> vocab_;
    std::unordered_map<uint64_t, uint64_t> merges_;
    std::unordered_map<uint32_t, std::vector<AddedToken>> added_;
    bool has_unk_ = false;
    uint32_t unk_id_ = 3;
};

// ---- Zhiyi ChoiceScorer backed by dlopen(libonnxruntime.so) ----
class ZhiyiEngine {
public:
    ~ZhiyiEngine() {
        // Keep libonnxruntime.so mapped until process exit; calling dlclose() during
        // static teardown races with ORT's internal thread-pool/global destructors.
    }

    bool load(const std::string& model_dir, const std::string& ort_lib_path, int threads, std::string& err) {
        // 1. Load unified_vocab.json
        std::string uv_path = model_dir + "/unified_vocab.json";
        std::string uv_text;
        if (!read_file(uv_path, uv_text)) {
            err = "cannot read " + uv_path;
            return false;
        }
        cyime_json::Value uv;
        if (!cyime_json::parse(uv_text, uv)) {
            err = "invalid unified_vocab.json";
            return false;
        }
        const auto* u_arr = uv.get("units");
        if (!u_arr || !u_arr->is_arr()) { err = "missing units in unified_vocab.json"; return false; }
        units_.clear();
        units_.reserve(u_arr->arr.size() * 2);
        unit_count_ = static_cast<uint32_t>(u_arr->arr.size());
        for (size_t i = 0; i < u_arr->arr.size(); ++i) {
            units_[u_arr->arr[i].str] = static_cast<uint32_t>(i);
        }
        letters_ = uv.get_str("letters");
        compact_ = uv.get_bool("choice_compact", false);

        // 2. Load tokenizer.json
        if (!bpe_.load(model_dir + "/tokenizer.json", err)) return false;

        // 3. dlopen libonnxruntime.so
        std::vector<std::string> candidates;
        if (!ort_lib_path.empty()) candidates.push_back(ort_lib_path);
        candidates.push_back(model_dir + "/libonnxruntime.so");
        candidates.push_back("./libonnxruntime.so");
        candidates.push_back("libonnxruntime.so.1.20.1");
        candidates.push_back("libonnxruntime.so");

        for (const auto& path : candidates) {
            dl_handle_ = ::dlopen(path.c_str(), RTLD_NOW | RTLD_LOCAL);
            if (dl_handle_) break;
        }
        if (!dl_handle_) {
            const char* dlerr = ::dlerror();
            err = std::string("dlopen libonnxruntime.so failed: ") + (dlerr ? dlerr : "not found");
            return false;
        }

        using GetApiBaseFn = const OrtApiBase* (*)();
        auto get_base = reinterpret_cast<GetApiBaseFn>(::dlsym(dl_handle_, "OrtGetApiBase"));
        if (!get_base) { err = "dlsym OrtGetApiBase failed"; return false; }
        const OrtApiBase* base = get_base();
        for (uint32_t v = ORT_API_VERSION; v >= 16; --v) {
            api_ = base->GetApi(v);
            if (api_) break;
        }
        if (!api_) { err = "compatible OrtApi not found"; return false; }

        if (!check_ort(api_->CreateEnv(ORT_LOGGING_LEVEL_ERROR, "cyime_zhiyi", &env_), err)) return false;
        if (!check_ort(api_->CreateSessionOptions(&opts_), err)) return false;
        if (!check_ort(api_->SetSessionGraphOptimizationLevel(opts_, ORT_ENABLE_ALL), err)) return false;
        if (threads <= 0) {
            int hw = static_cast<int>(std::thread::hardware_concurrency());
            threads = std::max(1, std::min(hw, 4));
        }
        if (!check_ort(api_->SetIntraOpNumThreads(opts_, threads), err)) return false;
        if (!check_ort(api_->SetInterOpNumThreads(opts_, 1), err)) return false;
        if (!check_ort(api_->CreateCpuMemoryInfo(OrtArenaAllocator, OrtMemTypeDefault, &mem_info_), err)) return false;

        std::string onnx_path = model_dir + "/laya.int8g.onnx";
        if (!check_ort(api_->CreateSession(env_, onnx_path.c_str(), opts_, &session_), err)) return false;
        loaded_ = true;
        return true;
    }

    bool is_loaded() const { return loaded_; }

    // Align pinyin string against space-separated syllables (e.g. "zhongg" + ["zhong", "guo"] -> [f:zhong, p:g]).
    bool align(const std::string& keys, const std::vector<std::string>& syllables, std::vector<uint32_t>& out) const {
        out.clear();
        size_t pos = 0;
        for (const auto& syl : syllables) {
            if (pos >= keys.size()) return false;
            std::string name;
            if (pos + syl.size() <= keys.size() &&
                std::memcmp(keys.data() + pos, syl.data(), syl.size()) == 0) {
                pos += syl.size();
                name = "f:" + syl;
            } else {
                size_t common = 0;
                while (pos + common < keys.size() && common < syl.size() &&
                       keys[pos + common] == syl[common]) {
                    ++common;
                }
                if (common == 0) return false;
                name = "p:" + keys.substr(pos, common);
                pos += common;
            }
            auto it = units_.find(name);
            if (it == units_.end()) return false;
            out.push_back(it->second);
        }
        return pos == keys.size();
    }

    std::vector<uint32_t> letter_units(const std::string& keys) const {
        std::vector<uint32_t> out;
        out.reserve(keys.size());
        for (char c : keys) {
            char lc = static_cast<char>(std::tolower(static_cast<unsigned char>(c)));
            size_t idx = letters_.find(lc);
            if (idx != std::string::npos) {
                out.push_back(unit_count_ + static_cast<uint32_t>(idx));
            }
        }
        return out;
    }

    bool score(
        const std::string& context,
        const std::vector<uint32_t>& typed,
        const std::vector<std::string>& candidates,
        std::vector<float>& out_scores,
        std::string& err) {
        if (!loaded_ || candidates.empty()) {
            err = "zhiyi not loaded or empty candidates";
            return false;
        }
        constexpr uint32_t CLS = 2;
        constexpr uint32_t SEP = 1;
        constexpr uint32_t MASK = 4;
        constexpr size_t kContextTokens = 128;
        constexpr size_t kCandidateTokens = 16;
        constexpr size_t kMaxUnits = 24;

        std::vector<uint32_t> ctx_ids = bpe_.encode(context);
        size_t ctx_start = ctx_ids.size() > kContextTokens ? (ctx_ids.size() - kContextTokens) : 0;

        std::vector<int64_t> ids;
        std::vector<int64_t> unit_ids;
        std::vector<int64_t> slot_pos;
        ids.reserve(160);
        ids.push_back(CLS);
        for (size_t i = ctx_start; i < ctx_ids.size(); ++i) ids.push_back(ctx_ids[i]);
        ids.push_back(SEP);
        unit_ids.assign(ids.size(), 0);

        size_t n_units = std::min(typed.size(), kMaxUnits);
        for (size_t i = 0; i < n_units; ++i) {
            slot_pos.push_back(static_cast<int64_t>(ids.size()));
            ids.push_back(MASK);
            unit_ids.push_back(static_cast<int64_t>(typed[i]));
        }
        ids.push_back(SEP);
        unit_ids.push_back(0);

        std::vector<int64_t> markers;
        markers.reserve(candidates.size());
        for (const auto& cand : candidates) {
            std::vector<uint32_t> toks = compact_ ? bpe_.encode_bare(cand) : bpe_.encode(" " + cand);
            if (compact_ && toks.empty()) {
                err = "empty candidate tokens";
                return false;
            }
            markers.push_back(static_cast<int64_t>(ids.size()));
            if (!compact_) ids.push_back(MASK);
            size_t lim = std::min(toks.size(), kCandidateTokens);
            for (size_t i = 0; i < lim; ++i) ids.push_back(toks[i]);
        }
        ids.push_back(SEP);
        unit_ids.resize(ids.size(), 0);

        std::vector<int64_t> attn(ids.size(), 1);
        std::vector<uint8_t> marker_mask(markers.size(), 1);  // sizeof(bool) == 1 on x86_64 Linux

        int64_t seq_shape[2] = {1, static_cast<int64_t>(ids.size())};
        int64_t mk_shape[2] = {1, static_cast<int64_t>(markers.size())};
        int64_t sl_shape[2] = {1, static_cast<int64_t>(slot_pos.size())};

        OrtValue* in_vals[6] = {nullptr, nullptr, nullptr, nullptr, nullptr, nullptr};
        OrtValue* out_val = nullptr;
        struct ValGuard {
            const OrtApi* api;
            OrtValue** ins;
            OrtValue** out;
            ~ValGuard() {
                for (int i = 0; i < 6; ++i) if (ins[i]) api->ReleaseValue(ins[i]);
                if (*out) api->ReleaseValue(*out);
            }
        } guard{api_, in_vals, &out_val};

        if (!check_ort(api_->CreateTensorWithDataAsOrtValue(mem_info_, ids.data(), ids.size() * sizeof(int64_t), seq_shape, 2, ONNX_TENSOR_ELEMENT_DATA_TYPE_INT64, &in_vals[0]), err)) return false;
        if (!check_ort(api_->CreateTensorWithDataAsOrtValue(mem_info_, attn.data(), attn.size() * sizeof(int64_t), seq_shape, 2, ONNX_TENSOR_ELEMENT_DATA_TYPE_INT64, &in_vals[1]), err)) return false;
        if (!check_ort(api_->CreateTensorWithDataAsOrtValue(mem_info_, unit_ids.data(), unit_ids.size() * sizeof(int64_t), seq_shape, 2, ONNX_TENSOR_ELEMENT_DATA_TYPE_INT64, &in_vals[2]), err)) return false;
        if (!check_ort(api_->CreateTensorWithDataAsOrtValue(mem_info_, marker_mask.data(), marker_mask.size() * sizeof(uint8_t), mk_shape, 2, ONNX_TENSOR_ELEMENT_DATA_TYPE_BOOL, &in_vals[3]), err)) return false;
        if (!check_ort(api_->CreateTensorWithDataAsOrtValue(mem_info_, markers.data(), markers.size() * sizeof(int64_t), mk_shape, 2, ONNX_TENSOR_ELEMENT_DATA_TYPE_INT64, &in_vals[4]), err)) return false;
        if (!check_ort(api_->CreateTensorWithDataAsOrtValue(mem_info_, slot_pos.data(), slot_pos.size() * sizeof(int64_t), sl_shape, 2, ONNX_TENSOR_ELEMENT_DATA_TYPE_INT64, &in_vals[5]), err)) return false;

        const char* in_names[6] = {"input_ids", "attention_mask", "unit_ids", "marker_mask", "marker_pos", "slot_pos"};
        const char* out_names[1] = {"logits"};

        {
            std::lock_guard<std::mutex> lk(session_mu_);
            if (!check_ort(api_->Run(session_, nullptr, in_names, in_vals, 6, out_names, 1, &out_val), err)) return false;
        }

        float* logits_ptr = nullptr;
        if (!check_ort(api_->GetTensorMutableData(out_val, reinterpret_cast<void**>(&logits_ptr)), err)) return false;
        out_scores.assign(logits_ptr, logits_ptr + candidates.size());
        return true;
    }

private:
    bool check_ort(OrtStatus* st, std::string& err) const {
        if (!st) return true;
        err = api_->GetErrorMessage(st);
        api_->ReleaseStatus(st);
        return false;
    }

    static bool read_file(const std::string& path, std::string& out) {
        FILE* f = std::fopen(path.c_str(), "rb");
        if (!f) return false;
        std::fseek(f, 0, SEEK_END);
        long sz = std::ftell(f);
        if (sz < 0) { std::fclose(f); return false; }
        std::fseek(f, 0, SEEK_SET);
        out.resize(static_cast<size_t>(sz));
        size_t n = std::fread(out.data(), 1, static_cast<size_t>(sz), f);
        std::fclose(f);
        return n == static_cast<size_t>(sz);
    }

    bool loaded_ = false;
    void* dl_handle_ = nullptr;
    const OrtApi* api_ = nullptr;
    OrtEnv* env_ = nullptr;
    OrtSessionOptions* opts_ = nullptr;
    OrtMemoryInfo* mem_info_ = nullptr;
    OrtSession* session_ = nullptr;
    std::mutex session_mu_;

    ZhiyiBpe bpe_;
    std::unordered_map<std::string, uint32_t> units_;
    uint32_t unit_count_ = 0;
    std::string letters_;
    bool compact_ = false;
};

}  // namespace cyime_cloud
