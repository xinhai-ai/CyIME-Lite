#pragma once

#include "aead_chacha20_poly1305.h"

#include <algorithm>
#include <array>
#include <cmath>
#include <cstdint>
#include <cstdio>
#include <cstdlib>
#include <fcntl.h>
#include <fstream>
#include <mutex>
#include <sstream>
#include <string>
#include <sys/stat.h>
#include <unistd.h>
#include <unordered_map>
#include <unordered_set>
#include <utility>
#include <vector>

namespace cyime_cloud {

// UTF-8 helpers for CJK character slicing (context tails & context entity extraction).
inline std::vector<std::string> utf8_chars(const std::string& s) {
    std::vector<std::string> out;
    out.reserve(s.size() / 2);
    size_t i = 0;
    const size_t n = s.size();
    while (i < n) {
        unsigned char c = static_cast<unsigned char>(s[i]);
        size_t len = 1;
        if ((c & 0x80) == 0) len = 1;
        else if ((c & 0xE0) == 0xC0) len = 2;
        else if ((c & 0xF0) == 0xE0) len = 3;
        else if ((c & 0xF8) == 0xF0) len = 4;
        if (i + len > n) len = n - i;
        out.emplace_back(s.data() + i, len);
        i += len;
    }
    return out;
}

inline bool is_cjk_utf8(const std::string& ch) {
    if (ch.size() != 3) return false;
    uint32_t cp = ((static_cast<unsigned char>(ch[0]) & 0x0Fu) << 12) |
                  ((static_cast<unsigned char>(ch[1]) & 0x3Fu) << 6) |
                  (static_cast<unsigned char>(ch[2]) & 0x3Fu);
    return (cp >= 0x4E00 && cp <= 0x9FFF) || (cp >= 0x3400 && cp <= 0x4DBF);
}

inline std::string cjk_tail(const std::string& text, size_t max_chars) {
    auto chars = utf8_chars(text);
    std::vector<std::string> cjk;
    for (auto it = chars.rbegin(); it != chars.rend() && cjk.size() < max_chars; ++it) {
        if (is_cjk_utf8(*it)) {
            cjk.push_back(*it);
        } else if (!cjk.empty()) {
            // Stop at punctuation/space boundary once we have collected CJK chars.
            break;
        }
    }
    std::reverse(cjk.begin(), cjk.end());
    std::string out;
    for (const auto& c : cjk) out += c;
    return out;
}

/**
 * Extract 2..4 char CJK entity/topic substrings from active conversation context
 * (before + after cursor) so recently mentioned terms/names get an instant boost.
 */
inline std::unordered_set<std::string> extract_context_entities(
    const std::string& context_before,
    const std::string& context_after) {
    std::unordered_set<std::string> entities;
    auto collect = [&](const std::string& src) {
        if (src.empty()) return;
        auto chars = utf8_chars(src);
        std::vector<std::string> run;
        auto flush = [&]() {
            const size_t m = run.size();
            for (size_t i = 0; i < m; ++i) {
                std::string cur = run[i];
                for (size_t len = 2; len <= 4 && i + len <= m; ++len) {
                    cur += run[i + len - 1];
                    entities.insert(cur);
                }
            }
            run.clear();
        };
        for (const auto& ch : chars) {
            if (is_cjk_utf8(ch)) {
                run.push_back(ch);
            } else if (!run.empty()) {
                flush();
            }
        }
        if (!run.empty()) flush();
    };
    collect(context_before);
    collect(context_after);
    return entities;
}

inline float context_entity_bonus(
    const std::string& candidate,
    const std::unordered_set<std::string>& entities) {
    if (entities.empty() || candidate.empty()) return 0.0f;
    auto chars = utf8_chars(candidate);
    size_t cjk_len = 0;
    for (const auto& ch : chars) {
        if (is_cjk_utf8(ch)) cjk_len++;
    }
    if (cjk_len < 2) return 0.0f;
    // Exact match to a 2..4 char term mentioned in active context
    if (entities.count(candidate)) return 0.85f;
    // Longer sentence containing a 2..4 char term from active context
    if (chars.size() >= 3) {
        size_t hits = 0;
        for (size_t i = 0; i < chars.size(); ++i) {
            if (!is_cjk_utf8(chars[i])) continue;
            std::string sub = chars[i];
            for (size_t len = 2; len <= 4 && i + len <= chars.size(); ++len) {
                if (!is_cjk_utf8(chars[i + len - 1])) break;
                sub += chars[i + len - 1];
                if (entities.count(sub)) {
                    hits++;
                    break;
                }
            }
        }
        if (hits > 0) return std::min(0.90f, 0.45f * static_cast<float>(hits));
    }
    return 0.0f;
}

/**
 * Thread-safe persistent personal learning store (TSV atomic snapshot).
 * Learns:
 * - (pinyin, text) positive selection counts
 * - (pinyin, text) backspace-retype rejection counts
 * - (context_tail_2cjk, text) personal collocations
 * - (wrong_pinyin -> right_text) recurring personal typo memory
 * - personal word frequency prior
 */
class PersonalLearningStore {
public:
    static constexpr const char kEncMagic[9] = {'C','Y','I','M','E','E','N','C','\x01'};
    static constexpr size_t kMagicLen = 9;
    static constexpr size_t kNonceLen = 12;
    static constexpr size_t kTagLen = 16;

    bool load(const std::string& db_path, const std::string& raw_key = "", bool allow_plaintext = false) {
        std::lock_guard<std::mutex> lk(mu_);
        db_path_ = db_path;
        allow_plaintext_ = allow_plaintext;
        has_key_ = crypto::parse_key_32(raw_key, key_);
        locked_error_ = false;
        select_counts_.clear();
        reject_counts_.clear();
        ctx_bigrams_.clear();
        typo_map_.clear();
        word_freq_.clear();
        dirty_writes_ = 0;

        if (db_path_.empty()) return false;

        std::string raw_file;
        std::string legacy_tsv_path;
        bool loaded_from_legacy_sibling = false;

        if (!read_entire_file(db_path_, raw_file)) {
            // If switching from legacy .tsv to .enc, automatically migrate sibling .tsv once.
            if (has_key_ && db_path_.size() > 4 && db_path_.compare(db_path_.size() - 4, 4, ".enc") == 0) {
                legacy_tsv_path = db_path_.substr(0, db_path_.size() - 4) + ".tsv";
                if (read_entire_file(legacy_tsv_path, raw_file)) {
                    loaded_from_legacy_sibling = true;
                }
            }
            if (raw_file.empty()) return false;
        }

        std::string plaintext;
        bool was_encrypted = raw_file.size() >= kMagicLen &&
                             std::memcmp(raw_file.data(), kEncMagic, kMagicLen) == 0;
        if (was_encrypted) {
            if (!has_key_ || raw_file.size() < kMagicLen + kNonceLen + kTagLen) {
                std::fprintf(stderr, "[cyime-cloud] personal DB is encrypted but key is missing or file truncated: %s\n", db_path_.c_str());
                locked_error_ = true;
                return false;
            }
            const uint8_t* ptr = reinterpret_cast<const uint8_t*>(raw_file.data());
            const uint8_t* nonce = ptr + kMagicLen;
            const size_t ct_len = raw_file.size() - kMagicLen - kNonceLen - kTagLen;
            const uint8_t* ct = ptr + kMagicLen + kNonceLen;
            const uint8_t* tag = ct + ct_len;
            plaintext.resize(ct_len);
            bool ok = crypto::aead_open(
                key_.data(), nonce,
                reinterpret_cast<const uint8_t*>(kEncMagic), kMagicLen,
                ct, ct_len, tag,
                reinterpret_cast<uint8_t*>(plaintext.data()));
            if (!ok) {
                crypto::secure_zero(plaintext.data(), plaintext.size());
                std::fprintf(stderr, "[cyime-cloud] personal DB authentication failed (wrong PERSONAL_DB_KEY or corrupted): %s\n", db_path_.c_str());
                locked_error_ = true;
                return false;
            }
        } else {
            plaintext = std::move(raw_file);
        }

        parse_tsv_locked(plaintext);
        crypto::secure_zero(plaintext.data(), plaintext.size());

        // Auto-migrate legacy plaintext -> encrypted on startup with zero data loss.
        if (!was_encrypted && has_key_) {
            if (flush_locked()) {
                if (loaded_from_legacy_sibling && !legacy_tsv_path.empty()) {
                    secure_delete_file(legacy_tsv_path);
                }
                std::fprintf(stderr, "[cyime-cloud] migrated plaintext personal DB to ChaCha20-Poly1305 encrypted storage: %s\n", db_path_.c_str());
            }
        }
        return true;
    }

    bool is_encrypted() const {
        std::lock_guard<std::mutex> lk(mu_);
        return has_key_;
    }

    bool has_lock_error() const {
        std::lock_guard<std::mutex> lk(mu_);
        return locked_error_;
    }

    void record_select(const std::string& pinyin, const std::string& text, const std::string& context) {
        if (pinyin.empty() || text.empty()) return;
        std::lock_guard<std::mutex> lk(mu_);
        std::string py = sanitize_token(pinyin);
        std::string tx = sanitize_token(text);
        if (py.empty() || tx.empty()) return;

        select_counts_[pair_key(py, tx)]++;
        word_freq_[tx]++;

        std::string tail2 = cjk_tail(context, 2);
        if (!tail2.empty()) {
            ctx_bigrams_[pair_key(tail2, tx)]++;
        }
        std::string tail1 = cjk_tail(context, 1);
        if (!tail1.empty() && tail1 != tail2) {
            ctx_bigrams_[pair_key(tail1, tx)]++;
        }

        // If this word was previously rejected for this pinyin, soften the rejection slightly upon explicit re-selection.
        auto rit = reject_counts_.find(pair_key(py, tx));
        if (rit != reject_counts_.end() && rit->second > 0) {
            rit->second--;
            if (rit->second == 0) reject_counts_.erase(rit);
        }

        maybe_flush_locked(false);
    }

    void record_correct(
        const std::string& wrong_pinyin,
        const std::string& wrong_text,
        const std::string& right_pinyin,
        const std::string& right_text,
        const std::string& context) {
        std::string wpy = sanitize_token(wrong_pinyin);
        std::string wtx = sanitize_token(wrong_text);
        std::string rpy = sanitize_token(right_pinyin);
        std::string rtx = sanitize_token(right_text);
        if (wtx.empty() || rtx.empty() || wtx == rtx) return;

        std::lock_guard<std::mutex> lk(mu_);
        if (!wpy.empty()) {
            reject_counts_[pair_key(wpy, wtx)]++;
            // Remember recurring typo/homophone correction: typing wrong_pinyin -> intended right_text
            typo_map_[wpy][rtx]++;
        }
        if (!rpy.empty()) {
            select_counts_[pair_key(rpy, rtx)] += 2;
        }
        word_freq_[rtx] += 2;
        std::string tail2 = cjk_tail(context, 2);
        if (!tail2.empty()) {
            ctx_bigrams_[pair_key(tail2, rtx)] += 2;
        }
        maybe_flush_locked(true);
    }

    std::vector<std::string> typo_candidates(const std::string& pinyin, size_t limit = 2) const {
        std::vector<std::string> out;
        std::string py = sanitize_token(pinyin);
        if (py.empty()) return out;
        std::lock_guard<std::mutex> lk(mu_);
        auto it = typo_map_.find(py);
        if (it == typo_map_.end()) return out;
        std::vector<std::pair<std::string, int>> items(it->second.begin(), it->second.end());
        std::sort(items.begin(), items.end(), [](const auto& a, const auto& b) {
            return a.second > b.second;
        });
        for (size_t i = 0; i < items.size() && out.size() < limit; ++i) {
            out.push_back(items[i].first);
        }
        return out;
    }

    float score_bonus(
        const std::string& pinyin,
        const std::string& text,
        const std::string& context) const {
        std::string py = sanitize_token(pinyin);
        std::string tx = sanitize_token(text);
        if (tx.empty()) return 0.0f;

        std::lock_guard<std::mutex> lk(mu_);
        float bonus = 0.0f;

        if (!py.empty()) {
            auto sit = select_counts_.find(pair_key(py, tx));
            if (sit != select_counts_.end()) {
                bonus += std::min(1.6f, 0.35f * std::log1p(static_cast<float>(sit->second)));
            }
            auto rit = reject_counts_.find(pair_key(py, tx));
            if (rit != reject_counts_.end()) {
                bonus -= std::min(2.6f, 0.90f * std::log1p(static_cast<float>(rit->second)));
            }
            auto tit = typo_map_.find(py);
            if (tit != typo_map_.end()) {
                auto ct = tit->second.find(tx);
                if (ct != tit->second.end()) {
                    bonus += std::min(2.2f, 1.10f * std::log1p(static_cast<float>(ct->second)));
                }
            }
        }

        std::string tail2 = cjk_tail(context, 2);
        if (!tail2.empty()) {
            auto bit2 = ctx_bigrams_.find(pair_key(tail2, tx));
            if (bit2 != ctx_bigrams_.end()) {
                bonus += std::min(1.8f, 0.55f * std::log1p(static_cast<float>(bit2->second)));
            }
        }
        std::string tail1 = cjk_tail(context, 1);
        if (!tail1.empty() && tail1 != tail2) {
            auto bit1 = ctx_bigrams_.find(pair_key(tail1, tx));
            if (bit1 != ctx_bigrams_.end()) {
                bonus += std::min(0.9f, 0.25f * std::log1p(static_cast<float>(bit1->second)));
            }
        }

        auto wit = word_freq_.find(tx);
        if (wit != word_freq_.end()) {
            bonus += std::min(0.65f, 0.12f * std::log1p(static_cast<float>(wit->second)));
        }

        return bonus;
    }

    std::string stats_json() const {
        std::lock_guard<std::mutex> lk(mu_);
        size_t typo_entries = 0;
        for (const auto& kv : typo_map_) typo_entries += kv.second.size();
        std::ostringstream oss;
        oss << "{\"select_pairs\":" << select_counts_.size()
            << ",\"reject_pairs\":" << reject_counts_.size()
            << ",\"context_bigrams\":" << ctx_bigrams_.size()
            << ",\"typo_corrections\":" << typo_entries
            << ",\"personal_words\":" << word_freq_.size()
            << ",\"encrypted\":" << (has_key_ ? "true" : "false") << "}";
        return oss.str();
    }

    void flush() {
        std::lock_guard<std::mutex> lk(mu_);
        flush_locked();
    }

private:
    static bool read_entire_file(const std::string& path, std::string& out) {
        std::ifstream ifs(path, std::ios::binary);
        if (!ifs.is_open()) return false;
        std::ostringstream oss;
        oss << ifs.rdbuf();
        out = oss.str();
        return true;
    }

    static void secure_delete_file(const std::string& path) {
        struct stat st{};
        if (::stat(path.c_str(), &st) == 0 && st.st_size > 0) {
            int fd = ::open(path.c_str(), O_WRONLY);
            if (fd >= 0) {
                std::vector<uint8_t> zeros(static_cast<size_t>(st.st_size), 0);
                ssize_t unused = ::write(fd, zeros.data(), zeros.size());
                (void)unused;
                ::fsync(fd);
                ::close(fd);
            }
        }
        ::unlink(path.c_str());
    }

    void parse_tsv_locked(const std::string& content) {
        std::istringstream iss(content);
        std::string line;
        while (std::getline(iss, line)) {
            if (line.empty() || line[0] == '#') continue;
            std::vector<std::string> cols;
            size_t start = 0;
            while (true) {
                size_t tab = line.find('\t', start);
                if (tab == std::string::npos) {
                    cols.push_back(line.substr(start));
                    break;
                }
                cols.push_back(line.substr(start, tab - start));
                start = tab + 1;
            }
            if (cols.size() < 3) continue;
            const std::string& tag = cols[0];
            if (tag == "S" && cols.size() >= 4) {
                select_counts_[pair_key(cols[1], cols[2])] = std::max(1, std::atoi(cols[3].c_str()));
            } else if (tag == "R" && cols.size() >= 4) {
                reject_counts_[pair_key(cols[1], cols[2])] = std::max(1, std::atoi(cols[3].c_str()));
            } else if (tag == "B" && cols.size() >= 4) {
                ctx_bigrams_[pair_key(cols[1], cols[2])] = std::max(1, std::atoi(cols[3].c_str()));
            } else if (tag == "T" && cols.size() >= 4) {
                typo_map_[cols[1]][cols[2]] = std::max(1, std::atoi(cols[3].c_str()));
            } else if (tag == "W" && cols.size() >= 3) {
                word_freq_[cols[1]] = std::max(1, std::atoi(cols[2].c_str()));
            }
        }
    }

    static std::string sanitize_token(const std::string& s) {
        std::string out;
        out.reserve(s.size());
        for (char c : s) {
            if (c == '\t' || c == '\n' || c == '\r') continue;
            out.push_back(c);
        }
        return out;
    }

    static std::string pair_key(const std::string& a, const std::string& b) {
        std::string k;
        k.reserve(a.size() + 1 + b.size());
        k.append(a);
        k.push_back('\x1f');
        k.append(b);
        return k;
    }

    static std::pair<std::string, std::string> split_key(const std::string& k) {
        size_t sep = k.find('\x1f');
        if (sep == std::string::npos) return {k, ""};
        return {k.substr(0, sep), k.substr(sep + 1)};
    }

    void maybe_flush_locked(bool force) {
        if (db_path_.empty() || locked_error_) return;
        dirty_writes_++;
        if (!force && dirty_writes_ < 5) return;
        dirty_writes_ = 0;
        flush_locked();
    }

    bool flush_locked() {
        if (db_path_.empty() || locked_error_) return false;
        if (!has_key_ && !allow_plaintext_) {
            // Fail closed: never silently dump plaintext personal typing history to disk when key is absent.
            return false;
        }

        size_t slash = db_path_.find_last_of('/');
        if (slash != std::string::npos) {
            std::string dir = db_path_.substr(0, slash);
            ::mkdir(dir.c_str(), 0700);
        }

        std::ostringstream oss;
        oss << "# cyime-cloud personal learning v1\n";
        for (const auto& kv : select_counts_) {
            auto p = split_key(kv.first);
            oss << "S\t" << p.first << '\t' << p.second << '\t' << kv.second << '\n';
        }
        for (const auto& kv : reject_counts_) {
            auto p = split_key(kv.first);
            oss << "R\t" << p.first << '\t' << p.second << '\t' << kv.second << '\n';
        }
        for (const auto& kv : ctx_bigrams_) {
            auto p = split_key(kv.first);
            oss << "B\t" << p.first << '\t' << p.second << '\t' << kv.second << '\n';
        }
        for (const auto& kv : typo_map_) {
            for (const auto& sub : kv.second) {
                oss << "T\t" << kv.first << '\t' << sub.first << '\t' << sub.second << '\n';
            }
        }
        for (const auto& kv : word_freq_) {
            oss << "W\t" << kv.first << '\t' << kv.second << '\n';
        }
        std::string plain = oss.str();

        std::vector<uint8_t> out_bytes;
        if (has_key_) {
            uint8_t nonce[kNonceLen];
            if (!crypto::csprng_bytes(nonce, kNonceLen)) {
                crypto::secure_zero(plain.data(), plain.size());
                return false;
            }
            out_bytes.resize(kMagicLen + kNonceLen + plain.size() + kTagLen);
            std::memcpy(out_bytes.data(), kEncMagic, kMagicLen);
            std::memcpy(out_bytes.data() + kMagicLen, nonce, kNonceLen);
            uint8_t* ct = out_bytes.data() + kMagicLen + kNonceLen;
            uint8_t* tag = ct + plain.size();
            crypto::aead_seal(
                key_.data(), nonce,
                reinterpret_cast<const uint8_t*>(kEncMagic), kMagicLen,
                reinterpret_cast<const uint8_t*>(plain.data()), plain.size(),
                ct, tag);
        } else {
            out_bytes.assign(plain.begin(), plain.end());
        }
        crypto::secure_zero(plain.data(), plain.size());

        std::string tmp_path = db_path_ + ".tmp";
        int fd = ::open(tmp_path.c_str(), O_CREAT | O_WRONLY | O_TRUNC, 0600);
        if (fd < 0) return false;
        ::fchmod(fd, 0600);
        size_t written = 0;
        while (written < out_bytes.size()) {
            ssize_t n = ::write(fd, out_bytes.data() + written, out_bytes.size() - written);
            if (n <= 0) {
                ::close(fd);
                ::unlink(tmp_path.c_str());
                return false;
            }
            written += static_cast<size_t>(n);
        }
        ::fsync(fd);
        ::close(fd);
        if (::rename(tmp_path.c_str(), db_path_.c_str()) != 0) {
            ::unlink(tmp_path.c_str());
            return false;
        }
        return true;
    }

    mutable std::mutex mu_;
    std::string db_path_;
    std::array<uint8_t, 32> key_{};
    bool has_key_ = false;
    bool allow_plaintext_ = false;
    bool locked_error_ = false;
    std::unordered_map<std::string, int> select_counts_;
    std::unordered_map<std::string, int> reject_counts_;
    std::unordered_map<std::string, int> ctx_bigrams_;
    std::unordered_map<std::string, std::unordered_map<std::string, int>> typo_map_;
    std::unordered_map<std::string, int> word_freq_;
    int dirty_writes_ = 0;
};

}  // namespace cyime_cloud
