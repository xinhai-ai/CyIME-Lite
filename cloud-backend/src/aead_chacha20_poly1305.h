#pragma once

#include <array>
#include <cstdint>
#include <cstring>
#include <fcntl.h>
#include <string>
#include <unistd.h>
#include <vector>

namespace cyime_cloud {
namespace crypto {

// RFC 8439 ChaCha20-Poly1305 AEAD + SHA-256 (self-contained, zero external deps).

inline uint32_t load_le32(const uint8_t* p) {
    return static_cast<uint32_t>(p[0]) |
           (static_cast<uint32_t>(p[1]) << 8) |
           (static_cast<uint32_t>(p[2]) << 16) |
           (static_cast<uint32_t>(p[3]) << 24);
}

inline void store_le32(uint8_t* p, uint32_t v) {
    p[0] = static_cast<uint8_t>(v & 0xffu);
    p[1] = static_cast<uint8_t>((v >> 8) & 0xffu);
    p[2] = static_cast<uint8_t>((v >> 16) & 0xffu);
    p[3] = static_cast<uint8_t>((v >> 24) & 0xffu);
}

inline void store_le64(uint8_t* p, uint64_t v) {
    for (int i = 0; i < 8; ++i) p[i] = static_cast<uint8_t>((v >> (i * 8)) & 0xffu);
}

inline uint32_t rotl32(uint32_t v, int n) {
    return (v << n) | (v >> (32 - n));
}

inline uint32_t rotr32(uint32_t v, int n) {
    return (v >> n) | (v << (32 - n));
}

inline bool csprng_bytes(uint8_t* dst, size_t len) {
    int fd = ::open("/dev/urandom", O_RDONLY);
    if (fd < 0) return false;
    size_t got = 0;
    while (got < len) {
        ssize_t n = ::read(fd, dst + got, len - got);
        if (n <= 0) {
            ::close(fd);
            return false;
        }
        got += static_cast<size_t>(n);
    }
    ::close(fd);
    return true;
}

inline bool ct_equal(const uint8_t* a, const uint8_t* b, size_t len) {
    uint8_t diff = 0;
    for (size_t i = 0; i < len; ++i) diff |= static_cast<uint8_t>(a[i] ^ b[i]);
    return diff == 0;
}

inline void secure_zero(void* p, size_t len) {
    volatile uint8_t* vp = static_cast<volatile uint8_t*>(p);
    while (len--) *vp++ = 0;
}

// ---- Minimal SHA-256 (for deriving a 256-bit key if passphrase is provided) ----
inline std::array<uint8_t, 32> sha256(const uint8_t* data, size_t len) {
    static constexpr uint32_t K[64] = {
        0x428a2f98,0x71374491,0xb5c0fbcf,0xe9b5dba5,0x3956c25b,0x59f111f1,0x923f82a4,0xab1c5ed5,
        0xd807aa98,0x12835b01,0x243185be,0x550c7dc3,0x72be5d74,0x80deb1fe,0x9bdc06a7,0xc19bf174,
        0xe49b69c1,0xefbe4786,0x0fc19dc6,0x240ca1cc,0x2de92c6f,0x4a7484aa,0x5cb0a9dc,0x76f988da,
        0x983e5152,0xa831c66d,0xb00327c8,0xbf597fc7,0xc6e00bf3,0xd5a79147,0x06ca6351,0x14292967,
        0x27b70a85,0x2e1b2138,0x4d2c6dfc,0x53380d13,0x650a7354,0x766a0abb,0x81c2c92e,0x92722c85,
        0xa2bfe8a1,0xa81a664b,0xc24b8b70,0xc76c51a3,0xd192e819,0xd6990624,0xf40e3585,0x106aa070,
        0x19a4c116,0x1e376c08,0x2748774c,0x34b0bcb5,0x391c0cb3,0x4ed8aa4a,0x5b9cca4f,0x682e6ff3,
        0x748f82ee,0x78a5636f,0x84c87814,0x8cc70208,0x90befffa,0xa4506ceb,0xbef9a3f7,0xc67178f2
    };
    uint32_t h[8] = {
        0x6a09e667,0xbb67ae85,0x3c6ef372,0xa54ff53a,
        0x510e527f,0x9b05688c,0x1f83d9ab,0x5be0cd19
    };
    std::vector<uint8_t> msg(data, data + len);
    msg.push_back(0x80);
    while ((msg.size() % 64) != 56) msg.push_back(0x00);
    uint64_t bit_len = static_cast<uint64_t>(len) * 8ULL;
    for (int i = 7; i >= 0; --i) msg.push_back(static_cast<uint8_t>((bit_len >> (i * 8)) & 0xffu));

    for (size_t off = 0; off < msg.size(); off += 64) {
        uint32_t w[64];
        for (int i = 0; i < 16; ++i) {
            const uint8_t* p = msg.data() + off + i * 4;
            w[i] = (static_cast<uint32_t>(p[0]) << 24) | (static_cast<uint32_t>(p[1]) << 16) |
                   (static_cast<uint32_t>(p[2]) << 8) | static_cast<uint32_t>(p[3]);
        }
        for (int i = 16; i < 64; ++i) {
            uint32_t s0 = rotr32(w[i - 15], 7) ^ rotr32(w[i - 15], 18) ^ (w[i - 15] >> 3);
            uint32_t s1 = rotr32(w[i - 2], 17) ^ rotr32(w[i - 2], 19) ^ (w[i - 2] >> 10);
            w[i] = w[i - 16] + s0 + w[i - 7] + s1;
        }
        uint32_t a = h[0], b = h[1], c = h[2], d = h[3], e = h[4], f = h[5], g = h[6], hh = h[7];
        for (int i = 0; i < 64; ++i) {
            uint32_t S1 = rotr32(e, 6) ^ rotr32(e, 11) ^ rotr32(e, 25);
            uint32_t ch = (e & f) ^ ((~e) & g);
            uint32_t temp1 = hh + S1 + ch + K[i] + w[i];
            uint32_t S0 = rotr32(a, 2) ^ rotr32(a, 13) ^ rotr32(a, 22);
            uint32_t maj = (a & b) ^ (a & c) ^ (b & c);
            uint32_t temp2 = S0 + maj;
            hh = g; g = f; f = e; e = d + temp1;
            d = c; c = b; b = a; a = temp1 + temp2;
        }
        h[0] += a; h[1] += b; h[2] += c; h[3] += d;
        h[4] += e; h[5] += f; h[6] += g; h[7] += hh;
    }
    std::array<uint8_t, 32> out{};
    for (int i = 0; i < 8; ++i) {
        out[i * 4 + 0] = static_cast<uint8_t>((h[i] >> 24) & 0xffu);
        out[i * 4 + 1] = static_cast<uint8_t>((h[i] >> 16) & 0xffu);
        out[i * 4 + 2] = static_cast<uint8_t>((h[i] >> 8) & 0xffu);
        out[i * 4 + 3] = static_cast<uint8_t>(h[i] & 0xffu);
    }
    return out;
}

inline bool parse_key_32(const std::string& raw, std::array<uint8_t, 32>& out) {
    if (raw.empty()) return false;
    auto hex_val = [](char c) -> int {
        if (c >= '0' && c <= '9') return c - '0';
        if (c >= 'a' && c <= 'f') return c - 'a' + 10;
        if (c >= 'A' && c <= 'F') return c - 'A' + 10;
        return -1;
    };
    if (raw.size() == 64) {
        bool all_hex = true;
        for (size_t i = 0; i < 32; ++i) {
            int hi = hex_val(raw[i * 2]);
            int lo = hex_val(raw[i * 2 + 1]);
            if (hi < 0 || lo < 0) { all_hex = false; break; }
            out[i] = static_cast<uint8_t>((hi << 4) | lo);
        }
        if (all_hex) return true;
    }
    // Domain-separated SHA-256 key derivation for non-hex passphrases
    std::string tagged = "cyime-cloud-personal-db-v1:" + raw;
    out = sha256(reinterpret_cast<const uint8_t*>(tagged.data()), tagged.size());
    return true;
}

// ---- ChaCha20 block & stream (RFC 8439 §2.3-2.4) ----
inline void chacha20_qr(uint32_t& a, uint32_t& b, uint32_t& c, uint32_t& d) {
    a += b; d ^= a; d = rotl32(d, 16);
    c += d; b ^= c; b = rotl32(b, 12);
    a += b; d ^= a; d = rotl32(d, 8);
    c += d; b ^= c; b = rotl32(b, 7);
}

inline void chacha20_block(
    const uint8_t key[32],
    uint32_t counter,
    const uint8_t nonce[12],
    uint8_t out[64]) {
    uint32_t st[16] = {
        0x61707865u, 0x3320646eu, 0x79622d32u, 0x6b206574u,
        load_le32(key + 0),  load_le32(key + 4),  load_le32(key + 8),  load_le32(key + 12),
        load_le32(key + 16), load_le32(key + 20), load_le32(key + 24), load_le32(key + 28),
        counter,
        load_le32(nonce + 0), load_le32(nonce + 4), load_le32(nonce + 8)
    };
    uint32_t x[16];
    std::memcpy(x, st, sizeof(x));
    for (int i = 0; i < 10; ++i) {
        chacha20_qr(x[0], x[4], x[8],  x[12]);
        chacha20_qr(x[1], x[5], x[9],  x[13]);
        chacha20_qr(x[2], x[6], x[10], x[14]);
        chacha20_qr(x[3], x[7], x[11], x[15]);
        chacha20_qr(x[0], x[5], x[10], x[15]);
        chacha20_qr(x[1], x[6], x[11], x[12]);
        chacha20_qr(x[2], x[7], x[8],  x[13]);
        chacha20_qr(x[3], x[4], x[9],  x[14]);
    }
    for (int i = 0; i < 16; ++i) store_le32(out + i * 4, x[i] + st[i]);
}

inline void chacha20_xor(
    const uint8_t key[32],
    uint32_t counter,
    const uint8_t nonce[12],
    const uint8_t* in,
    uint8_t* out,
    size_t len) {
    uint8_t block[64];
    size_t off = 0;
    while (off < len) {
        chacha20_block(key, counter++, nonce, block);
        size_t chunk = (len - off < 64) ? (len - off) : 64;
        for (size_t i = 0; i < chunk; ++i) out[off + i] = static_cast<uint8_t>(in[off + i] ^ block[i]);
        off += chunk;
    }
    secure_zero(block, sizeof(block));
}

// ---- Poly1305 MAC (RFC 8439 §2.5, 5x26-bit limbs, constant-time) ----
class Poly1305 {
public:
    explicit Poly1305(const uint8_t key[32]) {
        r0_ = (load_le32(key + 0)) & 0x3ffffffu;
        r1_ = (load_le32(key + 3) >> 2) & 0x3ffff03u;
        r2_ = (load_le32(key + 6) >> 4) & 0x3ffc0ffu;
        r3_ = (load_le32(key + 9) >> 6) & 0x3f03fffu;
        r4_ = (load_le32(key + 12) >> 8) & 0x00fffffu;
        s1_ = r1_ * 5;
        s2_ = r2_ * 5;
        s3_ = r3_ * 5;
        s4_ = r4_ * 5;
        pad_[0] = load_le32(key + 16);
        pad_[1] = load_le32(key + 20);
        pad_[2] = load_le32(key + 24);
        pad_[3] = load_le32(key + 28);
    }

    void update(const uint8_t* data, size_t len) {
        if (leftover_ > 0) {
            size_t want = 16 - leftover_;
            if (want > len) want = len;
            std::memcpy(buf_ + leftover_, data, want);
            leftover_ += want;
            data += want;
            len -= want;
            if (leftover_ == 16) {
                process_block(buf_, false);
                leftover_ = 0;
            }
        }
        while (len >= 16) {
            process_block(data, false);
            data += 16;
            len -= 16;
        }
        if (len > 0) {
            std::memcpy(buf_, data, len);
            leftover_ = len;
        }
    }

    void pad16() {
        if (leftover_ > 0) {
            uint8_t zeros[16] = {};
            update(zeros, 16 - leftover_);
        }
    }

    void finish(uint8_t tag[16]) {
        if (leftover_ > 0) {
            buf_[leftover_] = 1;
            for (size_t i = leftover_ + 1; i < 16; ++i) buf_[i] = 0;
            process_block(buf_, true);
            leftover_ = 0;
        }

        uint32_t h0 = h0_, h1 = h1_, h2 = h2_, h3 = h3_, h4 = h4_;
        uint32_t c;
        c = h1 >> 26; h1 &= 0x3ffffffu; h2 += c;
        c = h2 >> 26; h2 &= 0x3ffffffu; h3 += c;
        c = h3 >> 26; h3 &= 0x3ffffffu; h4 += c;
        c = h4 >> 26; h4 &= 0x3ffffffu; h0 += c * 5;
        c = h0 >> 26; h0 &= 0x3ffffffu; h1 += c;

        // Compute h + 5 - 2^130
        uint32_t g0 = h0 + 5; c = g0 >> 26; g0 &= 0x3ffffffu;
        uint32_t g1 = h1 + c; c = g1 >> 26; g1 &= 0x3ffffffu;
        uint32_t g2 = h2 + c; c = g2 >> 26; g2 &= 0x3ffffffu;
        uint32_t g3 = h3 + c; c = g3 >> 26; g3 &= 0x3ffffffu;
        uint32_t g4 = h4 + c - (1u << 26);

        uint32_t mask = (g4 >> 31) - 1u;  // 0xffffffff if h >= 2^130 - 5 else 0
        g0 &= mask; g1 &= mask; g2 &= mask; g3 &= mask; g4 &= mask;
        mask = ~mask;
        h0 = (h0 & mask) | g0;
        h1 = (h1 & mask) | g1;
        h2 = (h2 & mask) | g2;
        h3 = (h3 & mask) | g3;
        h4 = (h4 & mask) | g4;

        // h = h % 2^128
        h0 = ((h0) | (h1 << 26)) & 0xffffffffu;
        h1 = ((h1 >> 6) | (h2 << 20)) & 0xffffffffu;
        h2 = ((h2 >> 12) | (h3 << 14)) & 0xffffffffu;
        h3 = ((h3 >> 18) | (h4 << 8)) & 0xffffffffu;

        // mac = (h + pad) % 2^128
        uint64_t f = static_cast<uint64_t>(h0) + pad_[0];
        h0 = static_cast<uint32_t>(f);
        f = static_cast<uint64_t>(h1) + pad_[1] + (f >> 32);
        h1 = static_cast<uint32_t>(f);
        f = static_cast<uint64_t>(h2) + pad_[2] + (f >> 32);
        h2 = static_cast<uint32_t>(f);
        f = static_cast<uint64_t>(h3) + pad_[3] + (f >> 32);
        h3 = static_cast<uint32_t>(f);

        store_le32(tag + 0, h0);
        store_le32(tag + 4, h1);
        store_le32(tag + 8, h2);
        store_le32(tag + 12, h3);
    }

private:
    void process_block(const uint8_t m[16], bool is_final_partial) {
        const uint32_t hibit = is_final_partial ? 0u : (1u << 24);
        uint32_t h0 = h0_ + (load_le32(m + 0) & 0x3ffffffu);
        uint32_t h1 = h1_ + ((load_le32(m + 3) >> 2) & 0x3ffffffu);
        uint32_t h2 = h2_ + ((load_le32(m + 6) >> 4) & 0x3ffffffu);
        uint32_t h3 = h3_ + ((load_le32(m + 9) >> 6) & 0x3ffffffu);
        uint32_t h4 = h4_ + ((load_le32(m + 12) >> 8) | hibit);

        uint64_t d0 = static_cast<uint64_t>(h0) * r0_ + static_cast<uint64_t>(h1) * s4_ +
                      static_cast<uint64_t>(h2) * s3_ + static_cast<uint64_t>(h3) * s2_ +
                      static_cast<uint64_t>(h4) * s1_;
        uint64_t d1 = static_cast<uint64_t>(h0) * r1_ + static_cast<uint64_t>(h1) * r0_ +
                      static_cast<uint64_t>(h2) * s4_ + static_cast<uint64_t>(h3) * s3_ +
                      static_cast<uint64_t>(h4) * s2_;
        uint64_t d2 = static_cast<uint64_t>(h0) * r2_ + static_cast<uint64_t>(h1) * r1_ +
                      static_cast<uint64_t>(h2) * r0_ + static_cast<uint64_t>(h3) * s4_ +
                      static_cast<uint64_t>(h4) * s3_;
        uint64_t d3 = static_cast<uint64_t>(h0) * r3_ + static_cast<uint64_t>(h1) * r2_ +
                      static_cast<uint64_t>(h2) * r1_ + static_cast<uint64_t>(h3) * r0_ +
                      static_cast<uint64_t>(h4) * s4_;
        uint64_t d4 = static_cast<uint64_t>(h0) * r4_ + static_cast<uint64_t>(h1) * r3_ +
                      static_cast<uint64_t>(h2) * r2_ + static_cast<uint64_t>(h3) * r1_ +
                      static_cast<uint64_t>(h4) * r0_;

        uint32_t c;
        c = static_cast<uint32_t>(d0 >> 26); h0_ = static_cast<uint32_t>(d0) & 0x3ffffffu; d1 += c;
        c = static_cast<uint32_t>(d1 >> 26); h1_ = static_cast<uint32_t>(d1) & 0x3ffffffu; d2 += c;
        c = static_cast<uint32_t>(d2 >> 26); h2_ = static_cast<uint32_t>(d2) & 0x3ffffffu; d3 += c;
        c = static_cast<uint32_t>(d3 >> 26); h3_ = static_cast<uint32_t>(d3) & 0x3ffffffu; d4 += c;
        c = static_cast<uint32_t>(d4 >> 26); h4_ = static_cast<uint32_t>(d4) & 0x3ffffffu; h0_ += c * 5;
        c = h0_ >> 26; h0_ &= 0x3ffffffu; h1_ += c;
    }

    uint32_t r0_ = 0, r1_ = 0, r2_ = 0, r3_ = 0, r4_ = 0;
    uint32_t s1_ = 0, s2_ = 0, s3_ = 0, s4_ = 0;
    uint32_t h0_ = 0, h1_ = 0, h2_ = 0, h3_ = 0, h4_ = 0;
    uint32_t pad_[4] = {};
    uint8_t buf_[16] = {};
    size_t leftover_ = 0;
};

// ---- AEAD_CHACHA20_POLY1305 (RFC 8439 §2.8) ----
inline void aead_seal(
    const uint8_t key[32],
    const uint8_t nonce[12],
    const uint8_t* aad, size_t aad_len,
    const uint8_t* plaintext, size_t pt_len,
    uint8_t* ciphertext,
    uint8_t tag[16]) {
    uint8_t otk[64];
    chacha20_block(key, 0, nonce, otk);
    chacha20_xor(key, 1, nonce, plaintext, ciphertext, pt_len);

    Poly1305 mac(otk);
    if (aad_len > 0) {
        mac.update(aad, aad_len);
        mac.pad16();
    }
    if (pt_len > 0) {
        mac.update(ciphertext, pt_len);
        mac.pad16();
    }
    uint8_t lens[16];
    store_le64(lens + 0, static_cast<uint64_t>(aad_len));
    store_le64(lens + 8, static_cast<uint64_t>(pt_len));
    mac.update(lens, 16);
    mac.finish(tag);
    secure_zero(otk, sizeof(otk));
}

inline bool aead_open(
    const uint8_t key[32],
    const uint8_t nonce[12],
    const uint8_t* aad, size_t aad_len,
    const uint8_t* ciphertext, size_t ct_len,
    const uint8_t tag[16],
    uint8_t* plaintext) {
    uint8_t otk[64];
    chacha20_block(key, 0, nonce, otk);

    Poly1305 mac(otk);
    if (aad_len > 0) {
        mac.update(aad, aad_len);
        mac.pad16();
    }
    if (ct_len > 0) {
        mac.update(ciphertext, ct_len);
        mac.pad16();
    }
    uint8_t lens[16];
    store_le64(lens + 0, static_cast<uint64_t>(aad_len));
    store_le64(lens + 8, static_cast<uint64_t>(ct_len));
    mac.update(lens, 16);

    uint8_t expected[16];
    mac.finish(expected);
    secure_zero(otk, sizeof(otk));

    if (!ct_equal(expected, tag, 16)) {
        secure_zero(expected, sizeof(expected));
        return false;
    }
    secure_zero(expected, sizeof(expected));
    chacha20_xor(key, 1, nonce, ciphertext, plaintext, ct_len);
    return true;
}

}  // namespace crypto
}  // namespace cyime_cloud
