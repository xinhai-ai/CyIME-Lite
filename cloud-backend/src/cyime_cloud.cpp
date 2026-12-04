#include "cyime_cloud.h"
#include "json_min.h"
#include "tongbian.h"
#include "zhiyi.h"

#include <algorithm>
#include <chrono>
#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <mutex>
#include <sstream>
#include <string>
#include <vector>

namespace {

struct EngineState {
    std::string tongbian_path;
    std::string zhiyi_dir;
    std::string ort_path;
    int threads = 0;

    std::mutex tb_mu;
    cyime_cloud::TongbianEngine tongbian;

    std::mutex zy_mu;
    cyime_cloud::ZhiyiEngine zhiyi;
};

EngineState& state() {
    static EngineState s;
    return s;
}

bool ensure_tongbian(std::string& err) {
    auto& st = state();
    std::lock_guard<std::mutex> lk(st.tb_mu);
    if (st.tongbian.is_loaded()) return true;
    if (st.tongbian_path.empty()) {
        err = "tongbian model path not configured";
        return false;
    }
    return st.tongbian.load(st.tongbian_path, st.threads, err);
}

bool ensure_zhiyi(std::string& err) {
    auto& st = state();
    std::lock_guard<std::mutex> lk(st.zy_mu);
    if (st.zhiyi.is_loaded()) return true;
    if (st.zhiyi_dir.empty()) {
        err = "zhiyi model dir not configured";
        return false;
    }
    return st.zhiyi.load(st.zhiyi_dir, st.ort_path, st.threads, err);
}

std::vector<std::string> split_syllables(const std::string& preedit) {
    std::vector<std::string> out;
    std::string cur;
    for (char c : preedit) {
        if ((c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z')) {
            cur.push_back(static_cast<char>(std::tolower(static_cast<unsigned char>(c))));
        } else if (!cur.empty()) {
            out.push_back(std::move(cur));
            cur.clear();
        }
    }
    if (!cur.empty()) out.push_back(std::move(cur));
    return out;
}

std::string id_prefix(const cyime_json::Value& req) {
    const auto* idv = req.get("id");
    if (!idv) return "";
    if (idv->is_str()) return "\"id\":" + cyime_json::quote(idv->str) + ",";
    if (idv->is_num()) return "\"id\":" + std::to_string(static_cast<long long>(idv->num)) + ",";
    return "";
}

std::string json_error(const std::string& msg, const std::string& id_pfx = "") {
    return "{" + id_pfx + "\"ok\":false,\"error\":" + cyime_json::quote(msg) + "}";
}

char* dup_str(const std::string& s) {
    char* p = static_cast<char*>(std::malloc(s.size() + 1));
    if (!p) return nullptr;
    std::memcpy(p, s.data(), s.size() + 1);
    return p;
}

std::string handle_request(const std::string& req_str) {
    auto t0 = std::chrono::steady_clock::now();
    auto elapsed_ms = [&]() -> long long {
        return std::chrono::duration_cast<std::chrono::milliseconds>(
                   std::chrono::steady_clock::now() - t0)
            .count();
    };

    cyime_json::Value req;
    if (!cyime_json::parse(req_str, req) || !req.is_obj()) {
        return json_error("invalid json request");
    }

    std::string id_pfx = id_prefix(req);
    std::string op = req.get_str("op", "infer");
    std::string mode = req.get_str("mode", "tongbian");

    if (op == "ping") {
        return "{" + id_pfx + "\"ok\":true,\"op\":\"ping\",\"elapsed_ms\":" + std::to_string(elapsed_ms()) + "}";
    }

    if (op == "warmup") {
        std::vector<std::string> loaded;
        std::string err;
        if (mode == "tongbian" || mode == "both") {
            if (!ensure_tongbian(err)) return json_error(err, id_pfx);
            loaded.push_back("tongbian");
        }
        if (mode == "zhiyi" || mode == "both") {
            if (!ensure_zhiyi(err)) return json_error(err, id_pfx);
            loaded.push_back("zhiyi");
        }
        std::ostringstream oss;
        oss << "{" << id_pfx << "\"ok\":true,\"op\":\"warmup\",\"loaded\":[";
        for (size_t i = 0; i < loaded.size(); ++i) {
            if (i > 0) oss << ",";
            oss << cyime_json::quote(loaded[i]);
        }
        oss << "],\"elapsed_ms\":" << elapsed_ms() << "}";
        return oss.str();
    }

    if (op != "infer") {
        return json_error("unknown op: " + op, id_pfx);
    }

    std::string pinyin = req.get_str("pinyin");
    std::string preedit = req.get_str("preedit");
    std::string context = req.get_str("context");
    int beam = static_cast<int>(req.get_int("beam", 3));
    int max_chars = static_cast<int>(req.get_int("max_chars", 0));

    std::vector<std::string> input_cands;
    if (const auto* arr = req.get("candidates"); arr && arr->is_arr()) {
        for (const auto& v : arr->arr) {
            if (v.is_str() && !v.str.empty()) input_cands.push_back(v.str);
        }
    }

    std::vector<std::string> generated;
    std::vector<std::string> reranked;
    std::vector<float> scores;
    std::string best;
    std::string err;

    // 1. Run Hanzhang Tongbian when mode is "tongbian" or "both"
    if (mode == "tongbian" || mode == "both") {
        if (pinyin.empty()) return json_error("pinyin is required for tongbian", id_pfx);
        if (!ensure_tongbian(err)) return json_error(err, id_pfx);
        auto res = state().tongbian.convert(pinyin, beam, max_chars);
        for (const auto& c : res) generated.push_back(c.text);
        if (!generated.empty()) best = generated[0];
    }

    // 2. Run Zhiyi when mode is "zhiyi" or "both"
    if (mode == "zhiyi" || mode == "both") {
        if (!ensure_zhiyi(err)) return json_error(err, id_pfx);

        // Build candidate pool: in "both" mode, include only Tongbian's #1 generated sentence
        // (do NOT inject Tongbian's weaker runner-ups like generated[1] to pollute reranking)
        // plus local Rime candidates.
        std::vector<std::string> pool;
        auto push_unique = [&](const std::string& s) {
            if (s.empty()) return;
            for (const auto& existing : pool) {
                if (existing == s) return;
            }
            pool.push_back(s);
        };
        if (mode == "both" && !generated.empty()) {
            push_unique(generated[0]);
        }
        for (const auto& c : input_cands) {
            push_unique(c);
            if (pool.size() >= 8) break;
        }

        if (pool.size() >= 2 && !pinyin.empty()) {
            std::vector<uint32_t> typed;
            auto syls = split_syllables(preedit.empty() ? pinyin : preedit);
            bool aligned_clean = !syls.empty() && state().zhiyi.align(pinyin, syls, typed);
            if (!aligned_clean) {
                typed = state().zhiyi.letter_units(pinyin);
            }
            if (!typed.empty()) {
                std::vector<float> zy_scores;
                if (!state().zhiyi.score(context, typed, pool, zy_scores, err)) {
                    if (mode == "zhiyi") return json_error(err, id_pfx);
                } else {
                    std::vector<float> final_scores = zy_scores;

                    // In "both" mode, fuse Tongbian's teacher-forced P2C log-prob with Zhiyi's
                    // context-aware logit instead of letting Zhiyi blindly overwrite Tongbian + Rime.
                    if (mode == "both") {
                        std::vector<float> tb_scores;
                        if (state().tongbian.score_p2c(pinyin, pool, tb_scores) &&
                            tb_scores.size() == pool.size()) {
                            float max_tb = *std::max_element(tb_scores.begin(), tb_scores.end());
                            float max_zy = *std::max_element(zy_scores.begin(), zy_scores.end());
                            // Context- & length-aware weighting:
                            // - Mixed CN/EN or typo (!aligned_clean): trust Tongbian P2C strongly
                            // - Short words (<=3 syllables) with context: Zhiyi excels at homophone disambiguation
                            // - Long sentences (>=4 syllables): keep Zhiyi at Qingjian-style 0.35 weight so
                            //   Tongbian + Rime consensus holds while Zhiyi still rescues big errors
                            const float zy_w = !aligned_clean ? 0.25f
                                : (syls.size() <= 3 ? (!context.empty() ? 0.65f : 0.45f) : 0.35f);
                            const std::string rime_top = input_cands.empty() ? "" : input_cands[0];
                            for (size_t i = 0; i < pool.size(); ++i) {
                                float tb_rel = tb_scores[i] - max_tb;
                                float zy_rel = zy_scores[i] - max_zy;
                                float rime_prior = (aligned_clean && !rime_top.empty() && pool[i] == rime_top) ? 0.30f : 0.0f;
                                final_scores[i] = tb_rel + zy_w * zy_rel + rime_prior;
                            }
                        }
                    }

                    std::vector<size_t> order(pool.size());
                    for (size_t i = 0; i < pool.size(); ++i) order[i] = i;
                    std::stable_sort(order.begin(), order.end(), [&](size_t a, size_t b) {
                        return final_scores[a] > final_scores[b];
                    });
                    for (size_t idx : order) {
                        reranked.push_back(pool[idx]);
                        scores.push_back(final_scores[idx]);
                    }
                    if (!reranked.empty()) {
                        best = reranked[0];
                    }
                }
            }
        } else if (pool.size() == 1) {
            reranked = pool;
            scores.push_back(0.0f);
            best = pool[0];
        }
    }

    std::ostringstream oss;
    oss << "{" << id_pfx << "\"ok\":true,\"mode\":" << cyime_json::quote(mode)
        << ",\"best\":" << cyime_json::quote(best) << ",\"generated\":[";
    for (size_t i = 0; i < generated.size(); ++i) {
        if (i > 0) oss << ",";
        oss << cyime_json::quote(generated[i]);
    }
    oss << "],\"reranked\":[";
    for (size_t i = 0; i < reranked.size(); ++i) {
        if (i > 0) oss << ",";
        oss << cyime_json::quote(reranked[i]);
    }
    oss << "],\"scores\":[";
    for (size_t i = 0; i < scores.size(); ++i) {
        if (i > 0) oss << ",";
        char buf[32];
        std::snprintf(buf, sizeof(buf), "%.4f", scores[i]);
        oss << buf;
    }
    oss << "],\"elapsed_ms\":" << elapsed_ms() << "}";
    return oss.str();
}

}  // namespace

extern "C" {

int cyime_cloud_init(
    const char* tongbian_qjm_path,
    const char* zhiyi_dir,
    const char* ort_lib_path,
    int threads) {
    auto& st = state();
    st.tongbian_path = tongbian_qjm_path ? tongbian_qjm_path : "";
    st.zhiyi_dir = zhiyi_dir ? zhiyi_dir : "";
    st.ort_path = ort_lib_path ? ort_lib_path : "";
    st.threads = threads;
    return 0;
}

char* cyime_cloud_handle(const char* request_json) {
    if (!request_json) return dup_str(json_error("null request"));
    return dup_str(handle_request(std::string(request_json)));
}

void cyime_cloud_free(char* ptr) {
    std::free(ptr);
}

}  // extern "C"
