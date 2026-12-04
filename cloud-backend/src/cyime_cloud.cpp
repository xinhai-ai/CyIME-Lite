#include "cyime_cloud.h"
#include "json_min.h"
#include "personal_learning.h"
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

    cyime_cloud::PersonalLearningStore personal;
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

    if (op == "stats") {
        return "{" + id_pfx + "\"ok\":true,\"op\":\"stats\",\"personal\":" + state().personal.stats_json() +
               ",\"elapsed_ms\":" + std::to_string(elapsed_ms()) + "}";
    }

    if (op == "feedback") {
        std::string kind = req.get_str("kind");
        if (kind == "select") {
            state().personal.record_select(
                req.get_str("pinyin"),
                req.get_str("text"),
                req.get_str("context"));
            return "{" + id_pfx + "\"ok\":true,\"op\":\"feedback\",\"kind\":\"select\",\"elapsed_ms\":" +
                   std::to_string(elapsed_ms()) + "}";
        }
        if (kind == "correct") {
            state().personal.record_correct(
                req.get_str("wrong_pinyin"),
                req.get_str("wrong_text"),
                req.get_str("right_pinyin"),
                req.get_str("right_text"),
                req.get_str("context"));
            return "{" + id_pfx + "\"ok\":true,\"op\":\"feedback\",\"kind\":\"correct\",\"elapsed_ms\":" +
                   std::to_string(elapsed_ms()) + "}";
        }
        return json_error("unknown feedback kind: " + kind, id_pfx);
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
    std::string context_after = req.get_str("context_after");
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
    float confidence = 1.0f;
    std::string err;

    const auto ctx_entities = cyime_cloud::extract_context_entities(context, context_after);
    const auto learned_typos = state().personal.typo_candidates(pinyin, 2);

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

        // Build candidate pool: Tongbian's #1 generated sentence + learned personal typo corrections +
        // up to 12 local Rime candidates so deep context-appropriate homophones can be rescued.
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
        for (const auto& t : learned_typos) {
            push_unique(t);
        }
        for (const auto& c : input_cands) {
            push_unique(c);
            if (pool.size() >= 12) break;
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
                    const bool has_ctx = !context.empty() || !context_after.empty();
                    const std::string rime_top = input_cands.empty() ? "" : input_cands[0];

                    // In "both" mode, fuse Tongbian's teacher-forced P2C log-prob with Zhiyi's
                    // context-aware logit, with stronger context weighting when context is present.
                    if (mode == "both") {
                        std::vector<float> tb_scores;
                        if (state().tongbian.score_p2c(pinyin, pool, tb_scores) &&
                            tb_scores.size() == pool.size()) {
                            float max_tb = *std::max_element(tb_scores.begin(), tb_scores.end());
                            float max_zy = *std::max_element(zy_scores.begin(), zy_scores.end());
                            // Normalize Zhiyi weight by syllable length since Zhiyi's raw logit spread
                            // scales up on multi-syllable sentences relative to Tongbian P2C log-prob.
                            const float zy_w = !aligned_clean
                                ? (has_ctx ? 0.25f : 0.20f)
                                : (syls.size() <= 3
                                       ? (has_ctx ? 0.85f : 0.45f)
                                       : (has_ctx ? 0.20f : 0.22f));
                            const float rime_prior_w = !aligned_clean ? 0.0f
                                : (syls.size() <= 3 ? (has_ctx ? 0.15f : 0.25f) : 0.10f);
                            for (size_t i = 0; i < pool.size(); ++i) {
                                float tb_rel = tb_scores[i] - max_tb;
                                float zy_rel = zy_scores[i] - max_zy;
                                float rime_prior = (!rime_top.empty() && pool[i] == rime_top) ? rime_prior_w : 0.0f;
                                final_scores[i] = tb_rel + zy_w * zy_rel + rime_prior;
                            }
                        }
                    } else {
                        // Pure Zhiyi mode: normalize logits relative to max so personal/entity bonuses are well-calibrated.
                        float max_zy = *std::max_element(zy_scores.begin(), zy_scores.end());
                        for (size_t i = 0; i < pool.size(); ++i) {
                            final_scores[i] = zy_scores[i] - max_zy;
                        }
                    }

                    // Layer context entity/topic boost + personal learning (selection / backspace-correction / collocations).
                    for (size_t i = 0; i < pool.size(); ++i) {
                        final_scores[i] += cyime_cloud::context_entity_bonus(pool[i], ctx_entities);
                        final_scores[i] += state().personal.score_bonus(pinyin, pool[i], context);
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
                        // Compute score margin over local Rime's #1 so client can suppress noisy tie flips.
                        if (!rime_top.empty() && best != rime_top) {
                            bool found_rime_top = false;
                            float rime_top_score = scores[0];
                            for (size_t i = 0; i < reranked.size(); ++i) {
                                if (reranked[i] == rime_top) {
                                    rime_top_score = scores[i];
                                    found_rime_top = true;
                                    break;
                                }
                            }
                            confidence = found_rime_top ? std::max(0.0f, scores[0] - rime_top_score) : 1.0f;
                        } else {
                            confidence = 1.0f;
                        }
                    }
                }
            }
        } else if (pool.size() == 1) {
            reranked = pool;
            scores.push_back(0.0f);
            best = pool[0];
        }
    }

    char conf_buf[32];
    std::snprintf(conf_buf, sizeof(conf_buf), "%.4f", confidence);
    std::ostringstream oss;
    oss << "{" << id_pfx << "\"ok\":true,\"mode\":" << cyime_json::quote(mode)
        << ",\"best\":" << cyime_json::quote(best)
        << ",\"confidence\":" << conf_buf
        << ",\"generated\":[";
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
    const char* db_env = std::getenv("PERSONAL_DB_PATH");
    std::string db_path = (db_env && *db_env) ? std::string(db_env) : "/var/lib/cyime-cloud/personal_learning.enc";
    const char* key_env = std::getenv("PERSONAL_DB_KEY");
    std::string db_key = (key_env && *key_env) ? std::string(key_env) : "";
    const char* allow_plain_env = std::getenv("PERSONAL_DB_ALLOW_PLAINTEXT");
    bool allow_plain = (allow_plain_env && std::string(allow_plain_env) == "1");
    st.personal.load(db_path, db_key, allow_plain);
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
