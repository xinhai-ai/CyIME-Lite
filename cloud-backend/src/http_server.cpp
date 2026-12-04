#include "cyime_cloud.h"

#include <arpa/inet.h>
#include <atomic>
#include <cerrno>
#include <chrono>
#include <condition_variable>
#include <csignal>
#include <cstdint>
#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <deque>
#include <functional>
#include <memory>
#include <mutex>
#include <netinet/in.h>
#include <netinet/tcp.h>
#include <string>
#include <sys/socket.h>
#include <thread>
#include <unistd.h>
#include <vector>

namespace {

std::string env_or(const char* key, const char* def) {
    const char* v = std::getenv(key);
    return (v && *v) ? std::string(v) : std::string(def);
}

// ---- Minimal RFC 3174 SHA-1 + Base64 for RFC 6455 WebSocket handshake ----
inline uint32_t rol32(uint32_t v, int bits) { return (v << bits) | (v >> (32 - bits)); }

void sha1_bytes(const uint8_t* data, size_t len, uint8_t out[20]) {
    uint32_t h0 = 0x67452301u;
    uint32_t h1 = 0xEFCDAB89u;
    uint32_t h2 = 0x98BADCFEu;
    uint32_t h3 = 0x10325476u;
    uint32_t h4 = 0xC3D2E1F0u;

    uint64_t bit_len = static_cast<uint64_t>(len) * 8ULL;
    size_t padded = ((len + 9 + 63) / 64) * 64;
    std::vector<uint8_t> msg(padded, 0);
    std::memcpy(msg.data(), data, len);
    msg[len] = 0x80;
    for (int i = 0; i < 8; ++i) {
        msg[padded - 1 - i] = static_cast<uint8_t>((bit_len >> (i * 8)) & 0xFFu);
    }

    uint32_t w[80];
    for (size_t off = 0; off < padded; off += 64) {
        for (int i = 0; i < 16; ++i) {
            const uint8_t* p = msg.data() + off + i * 4;
            w[i] = (static_cast<uint32_t>(p[0]) << 24) | (static_cast<uint32_t>(p[1]) << 16) |
                   (static_cast<uint32_t>(p[2]) << 8) | static_cast<uint32_t>(p[3]);
        }
        for (int i = 16; i < 80; ++i) {
            w[i] = rol32(w[i - 3] ^ w[i - 8] ^ w[i - 14] ^ w[i - 16], 1);
        }
        uint32_t a = h0, b = h1, c = h2, d = h3, e = h4;
        for (int i = 0; i < 80; ++i) {
            uint32_t f, k;
            if (i < 20) { f = (b & c) | ((~b) & d); k = 0x5A827999u; }
            else if (i < 40) { f = b ^ c ^ d; k = 0x6ED9EBA1u; }
            else if (i < 60) { f = (b & c) | (b & d) | (c & d); k = 0x8F1BBCDCu; }
            else { f = b ^ c ^ d; k = 0xCA62C1D6u; }
            uint32_t tmp = rol32(a, 5) + f + e + k + w[i];
            e = d; d = c; c = rol32(b, 30); b = a; a = tmp;
        }
        h0 += a; h1 += b; h2 += c; h3 += d; h4 += e;
    }
    uint32_t hs[5] = {h0, h1, h2, h3, h4};
    for (int i = 0; i < 5; ++i) {
        out[i * 4 + 0] = static_cast<uint8_t>((hs[i] >> 24) & 0xFFu);
        out[i * 4 + 1] = static_cast<uint8_t>((hs[i] >> 16) & 0xFFu);
        out[i * 4 + 2] = static_cast<uint8_t>((hs[i] >> 8) & 0xFFu);
        out[i * 4 + 3] = static_cast<uint8_t>(hs[i] & 0xFFu);
    }
}

std::string base64_encode(const uint8_t* data, size_t len) {
    static constexpr char kTab[] = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/";
    std::string out;
    out.reserve(((len + 2) / 3) * 4);
    for (size_t i = 0; i < len; i += 3) {
        uint32_t v = static_cast<uint32_t>(data[i]) << 16;
        if (i + 1 < len) v |= static_cast<uint32_t>(data[i + 1]) << 8;
        if (i + 2 < len) v |= static_cast<uint32_t>(data[i + 2]);
        out.push_back(kTab[(v >> 18) & 0x3Fu]);
        out.push_back(kTab[(v >> 12) & 0x3Fu]);
        out.push_back((i + 1 < len) ? kTab[(v >> 6) & 0x3Fu] : '=');
        out.push_back((i + 2 < len) ? kTab[v & 0x3Fu] : '=');
    }
    return out;
}

std::string ws_accept_key(const std::string& client_key) {
    std::string combined = client_key + "258EAFA5-E914-47DA-95CA-C5AB0DC85B11";
    uint8_t digest[20];
    sha1_bytes(reinterpret_cast<const uint8_t*>(combined.data()), combined.size(), digest);
    return base64_encode(digest, 20);
}

// ---- Low-level socket helpers ----
bool send_all(int fd, const void* data, size_t len) {
    const uint8_t* p = static_cast<const uint8_t*>(data);
    size_t sent = 0;
    while (sent < len) {
        ssize_t n = ::send(fd, p + sent, len - sent, MSG_NOSIGNAL);
        if (n < 0) {
            if (errno == EINTR) continue;
            return false;
        }
        if (n == 0) return false;
        sent += static_cast<size_t>(n);
    }
    return true;
}

std::string to_lower_ascii(std::string s) {
    for (char& c : s) {
        if (c >= 'A' && c <= 'Z') c = static_cast<char>(c - 'A' + 'a');
    }
    return s;
}

std::string trim_ascii(const std::string& s) {
    size_t a = 0;
    while (a < s.size() && (s[a] == ' ' || s[a] == '\t' || s[a] == '\r' || s[a] == '\n')) ++a;
    size_t b = s.size();
    while (b > a && (s[b - 1] == ' ' || s[b - 1] == '\t' || s[b - 1] == '\r' || s[b - 1] == '\n')) --b;
    return s.substr(a, b - a);
}

std::string find_header(const std::string& hdr, const std::string& name_lower) {
    size_t pos = 0;
    while (pos < hdr.size()) {
        size_t eol = hdr.find("\r\n", pos);
        if (eol == std::string::npos) eol = hdr.size();
        size_t colon = hdr.find(':', pos);
        if (colon != std::string::npos && colon < eol) {
            std::string k = to_lower_ascii(trim_ascii(hdr.substr(pos, colon - pos)));
            if (k == name_lower) {
                return trim_ascii(hdr.substr(colon + 1, eol - colon - 1));
            }
        }
        if (eol == hdr.size()) break;
        pos = eol + 2;
    }
    return "";
}

std::string extract_query_param(const std::string& req_line, const std::string& key) {
    size_t sp1 = req_line.find(' ');
    if (sp1 == std::string::npos) return "";
    size_t sp2 = req_line.find(' ', sp1 + 1);
    if (sp2 == std::string::npos) return "";
    std::string target = req_line.substr(sp1 + 1, sp2 - sp1 - 1);
    size_t q = target.find('?');
    if (q == std::string::npos) return "";
    std::string qs = target.substr(q + 1);
    std::string prefix = key + "=";
    size_t pos = 0;
    while (pos < qs.size()) {
        size_t amp = qs.find('&', pos);
        if (amp == std::string::npos) amp = qs.size();
        if (qs.compare(pos, prefix.size(), prefix) == 0) {
            return qs.substr(pos + prefix.size(), amp - pos - prefix.size());
        }
        if (amp == qs.size()) break;
        pos = amp + 1;
    }
    return "";
}

bool check_auth(const std::string& hdr, const std::string& req_line, const std::string& auth_token) {
    if (auth_token.empty()) return true;
    std::string auth_hdr = find_header(hdr, "authorization");
    if (auth_hdr == "Bearer " + auth_token) return true;
    if (extract_query_param(req_line, "token") == auth_token) return true;
    return false;
}

// ---- Bounded async inference worker pool ----
class InferPool {
public:
    explicit InferPool(int num_workers, size_t max_queue = 256)
        : max_queue_(max_queue) {
        if (num_workers < 1) num_workers = 1;
        workers_.reserve(static_cast<size_t>(num_workers));
        for (int i = 0; i < num_workers; ++i) {
            workers_.emplace_back([this]() { run_worker(); });
        }
    }

    ~InferPool() {
        {
            std::lock_guard<std::mutex> lk(mu_);
            stop_ = true;
        }
        cv_.notify_all();
        for (auto& t : workers_) {
            if (t.joinable()) t.join();
        }
    }

    bool submit(std::function<void()> fn) {
        {
            std::lock_guard<std::mutex> lk(mu_);
            if (stop_ || queue_.size() >= max_queue_) return false;
            queue_.push_back(std::move(fn));
        }
        cv_.notify_one();
        return true;
    }

private:
    void run_worker() {
        while (true) {
            std::function<void()> task;
            {
                std::unique_lock<std::mutex> lk(mu_);
                cv_.wait(lk, [this]() { return stop_ || !queue_.empty(); });
                if (stop_ && queue_.empty()) return;
                task = std::move(queue_.front());
                queue_.pop_front();
            }
            if (task) task();
        }
    }

    size_t max_queue_;
    std::vector<std::thread> workers_;
    std::deque<std::function<void()>> queue_;
    std::mutex mu_;
    std::condition_variable cv_;
    bool stop_ = false;
};

// ---- Full-duplex thread-safe RFC 6455 WebSocket connection ----
struct WsConn {
    int fd;
    std::mutex send_mu;
    std::atomic<bool> closed{false};

    explicit WsConn(int f) : fd(f) {}
    ~WsConn() { close(); }

    void close() {
        bool expected = false;
        if (closed.compare_exchange_strong(expected, true)) {
            ::shutdown(fd, SHUT_RDWR);
            ::close(fd);
        }
    }

    bool send_frame(uint8_t opcode, const void* payload, size_t len) {
        std::lock_guard<std::mutex> lk(send_mu);
        if (closed.load(std::memory_order_acquire)) return false;
        uint8_t hdr[10];
        size_t hlen = 0;
        hdr[hlen++] = static_cast<uint8_t>(0x80u | (opcode & 0x0Fu));
        if (len < 126) {
            hdr[hlen++] = static_cast<uint8_t>(len);
        } else if (len <= 0xFFFFu) {
            hdr[hlen++] = 126;
            hdr[hlen++] = static_cast<uint8_t>((len >> 8) & 0xFFu);
            hdr[hlen++] = static_cast<uint8_t>(len & 0xFFu);
        } else {
            hdr[hlen++] = 127;
            uint64_t l64 = static_cast<uint64_t>(len);
            for (int i = 7; i >= 0; --i) {
                hdr[hlen++] = static_cast<uint8_t>((l64 >> (i * 8)) & 0xFFu);
            }
        }
        if (!send_all(fd, hdr, hlen)) return false;
        if (len > 0 && !send_all(fd, payload, len)) return false;
        return true;
    }

    bool send_text(const std::string& text) {
        return send_frame(0x1, text.data(), text.size());
    }
};

// Buffered reader for WebSocket frames (preserves any leftover bytes after HTTP Upgrade)
class SocketReader {
public:
    SocketReader(int fd, std::string initial) : fd_(fd), buf_(std::move(initial)) {}

    // Returns: 1 = ok, 0 = EOF/fatal error, -1 = read timeout (EAGAIN/EWOULDBLOCK)
    int read_exact(uint8_t* dst, size_t need) {
        size_t copied = 0;
        if (pos_ < buf_.size()) {
            size_t avail = buf_.size() - pos_;
            size_t take = avail < need ? avail : need;
            std::memcpy(dst, buf_.data() + pos_, take);
            pos_ += take;
            copied += take;
            if (pos_ == buf_.size()) {
                buf_.clear();
                pos_ = 0;
            }
        }
        while (copied < need) {
            ssize_t n = ::recv(fd_, dst + copied, need - copied, 0);
            if (n < 0) {
                if (errno == EINTR) continue;
                if ((errno == EAGAIN || errno == EWOULDBLOCK) && copied == 0) return -1;
                if (errno == EAGAIN || errno == EWOULDBLOCK) continue;
                return 0;
            }
            if (n == 0) return 0;
            copied += static_cast<size_t>(n);
        }
        return 1;
    }

private:
    int fd_;
    std::string buf_;
    size_t pos_ = 0;
};

void run_websocket_loop(
    std::shared_ptr<WsConn> conn,
    std::string leftover,
    InferPool& pool) {
    // 25s read timeout -> send WS Ping to keep Cloudflare Tunnel & NAT alive
    struct timeval tv{25, 0};
    setsockopt(conn->fd, SOL_SOCKET, SO_RCVTIMEO, &tv, sizeof(tv));
    setsockopt(conn->fd, SOL_SOCKET, SO_SNDTIMEO, &tv, sizeof(tv));

    SocketReader reader(conn->fd, std::move(leftover));
    std::string frag_msg;
    uint8_t frag_opcode = 0;
    int missed_pongs = 0;

    while (!conn->closed.load(std::memory_order_acquire)) {
        uint8_t h2[2];
        int rc = reader.read_exact(h2, 2);
        if (rc == 0) break;
        if (rc == -1) {
            // Idle timeout: send keepalive Ping
            if (++missed_pongs > 3) break;
            if (!conn->send_frame(0x9, nullptr, 0)) break;
            continue;
        }
        missed_pongs = 0;

        bool fin = (h2[0] & 0x80u) != 0;
        uint8_t opcode = h2[0] & 0x0Fu;
        bool masked = (h2[1] & 0x80u) != 0;
        uint64_t plen = h2[1] & 0x7Fu;

        if (plen == 126) {
            uint8_t ext[2];
            if (reader.read_exact(ext, 2) != 1) break;
            plen = (static_cast<uint64_t>(ext[0]) << 8) | ext[1];
        } else if (plen == 127) {
            uint8_t ext[8];
            if (reader.read_exact(ext, 8) != 1) break;
            plen = 0;
            for (int i = 0; i < 8; ++i) plen = (plen << 8) | ext[i];
        }
        if (plen > 256 * 1024) break;

        uint8_t mask_key[4] = {0, 0, 0, 0};
        if (masked) {
            if (reader.read_exact(mask_key, 4) != 1) break;
        }

        std::string payload(static_cast<size_t>(plen), '\0');
        if (plen > 0) {
            if (reader.read_exact(reinterpret_cast<uint8_t*>(payload.data()), static_cast<size_t>(plen)) != 1) break;
            if (masked) {
                for (size_t i = 0; i < payload.size(); ++i) {
                    payload[i] = static_cast<char>(static_cast<uint8_t>(payload[i]) ^ mask_key[i & 3]);
                }
            }
        }

        if (opcode == 0x8) {  // Close
            conn->send_frame(0x8, nullptr, 0);
            break;
        } else if (opcode == 0x9) {  // Ping -> Pong immediately
            if (!conn->send_frame(0xA, payload.data(), payload.size())) break;
            continue;
        } else if (opcode == 0xA) {  // Pong
            continue;
        } else if (opcode == 0x1 || opcode == 0x2) {  // Text / Binary
            if (fin) {
                frag_msg.clear();
                frag_opcode = 0;
                // Dispatch asynchronously to InferPool so reader stays non-blocking!
                std::weak_ptr<WsConn> wconn = conn;
                bool ok = pool.submit([wconn, req = std::move(payload)]() {
                    auto c = wconn.lock();
                    if (!c || c->closed.load(std::memory_order_acquire)) return;
                    char* out = cyime_cloud_handle(req.c_str());
                    std::string resp = out ? out : "{\"ok\":false,\"error\":\"internal\"}";
                    cyime_cloud_free(out);
                    c->send_text(resp);
                });
                if (!ok) {
                    conn->send_text("{\"ok\":false,\"error\":\"server_busy\"}");
                }
            } else {
                frag_opcode = opcode;
                frag_msg = std::move(payload);
            }
        } else if (opcode == 0x0 && frag_opcode != 0) {  // Continuation
            if (frag_msg.size() + payload.size() > 256 * 1024) break;
            frag_msg.append(payload);
            if (fin) {
                std::string full = std::move(frag_msg);
                frag_msg.clear();
                frag_opcode = 0;
                std::weak_ptr<WsConn> wconn = conn;
                bool ok = pool.submit([wconn, req = std::move(full)]() {
                    auto c = wconn.lock();
                    if (!c || c->closed.load(std::memory_order_acquire)) return;
                    char* out = cyime_cloud_handle(req.c_str());
                    std::string resp = out ? out : "{\"ok\":false,\"error\":\"internal\"}";
                    cyime_cloud_free(out);
                    c->send_text(resp);
                });
                if (!ok) {
                    conn->send_text("{\"ok\":false,\"error\":\"server_busy\"}");
                }
            }
        }
    }
    conn->close();
}

void handle_client(int fd, const std::string& auth_token, InferPool& pool) {
    int nodelay = 1;
    setsockopt(fd, IPPROTO_TCP, TCP_NODELAY, &nodelay, sizeof(nodelay));
    struct timeval tv{30, 0};
    setsockopt(fd, SOL_SOCKET, SO_RCVTIMEO, &tv, sizeof(tv));
    setsockopt(fd, SOL_SOCKET, SO_SNDTIMEO, &tv, sizeof(tv));

    std::string buf;
    buf.reserve(4096);
    char chunk[2048];

    while (true) {
        size_t header_end = buf.find("\r\n\r\n");
        while (header_end == std::string::npos) {
            ssize_t n = ::recv(fd, chunk, sizeof(chunk), 0);
            if (n <= 0) { ::close(fd); return; }
            buf.append(chunk, static_cast<size_t>(n));
            if (buf.size() > 256 * 1024) { ::close(fd); return; }
            header_end = buf.find("\r\n\r\n");
        }

        std::string hdr = buf.substr(0, header_end);
        size_t first_eol = hdr.find("\r\n");
        std::string req_line = (first_eol == std::string::npos) ? hdr : hdr.substr(0, first_eol);

        // Check for WebSocket Upgrade request
        std::string upgrade = to_lower_ascii(find_header(hdr, "upgrade"));
        if (upgrade == "websocket") {
            if (!check_auth(hdr, req_line, auth_token)) {
                const std::string body = "{\"ok\":false,\"error\":\"unauth\"}";
                const std::string unauth =
                    "HTTP/1.1 401 Unauthorized\r\nContent-Type: application/json\r\nContent-Length: " +
                    std::to_string(body.size()) + "\r\nConnection: close\r\n\r\n" + body;
                send_all(fd, unauth.data(), unauth.size());
                ::close(fd);
                return;
            }
            std::string ws_key = find_header(hdr, "sec-websocket-key");
            if (ws_key.empty()) {
                const std::string bad = "HTTP/1.1 400 Bad Request\r\nContent-Length: 0\r\nConnection: close\r\n\r\n";
                send_all(fd, bad.data(), bad.size());
                ::close(fd);
                return;
            }
            std::string accept = ws_accept_key(ws_key);
            std::string hs =
                "HTTP/1.1 101 Switching Protocols\r\n"
                "Upgrade: websocket\r\n"
                "Connection: Upgrade\r\n"
                "Sec-WebSocket-Accept: " + accept + "\r\n\r\n";
            if (!send_all(fd, hs.data(), hs.size())) {
                ::close(fd);
                return;
            }
            std::string leftover = buf.substr(header_end + 4);
            auto conn = std::make_shared<WsConn>(fd);
            run_websocket_loop(std::move(conn), std::move(leftover), pool);
            return;
        }

        // Standard HTTP/1.1 Keep-Alive path
        size_t content_length = 0;
        std::string cl_str = find_header(hdr, "content-length");
        if (!cl_str.empty()) {
            content_length = static_cast<size_t>(std::strtoull(cl_str.c_str(), nullptr, 10));
        }
        if (content_length > 256 * 1024) { ::close(fd); return; }

        size_t total_need = header_end + 4 + content_length;
        while (buf.size() < total_need) {
            ssize_t n = ::recv(fd, chunk, sizeof(chunk), 0);
            if (n <= 0) { ::close(fd); return; }
            buf.append(chunk, static_cast<size_t>(n));
        }

        std::string body = buf.substr(header_end + 4, content_length);
        buf.erase(0, total_need);

        std::string conn_hdr = to_lower_ascii(find_header(hdr, "connection"));
        bool client_close = (conn_hdr.find("close") != std::string::npos);

        // Allow unauthenticated GET /health for liveness probes
        if (req_line.rfind("GET /health", 0) == 0 || req_line.rfind("GET / ", 0) == 0) {
            const std::string ok_body = "{\"ok\":true,\"service\":\"cyime-cloud\",\"ws\":true}";
            std::string resp =
                "HTTP/1.1 200 OK\r\nContent-Type: application/json; charset=utf-8\r\nContent-Length: " +
                std::to_string(ok_body.size()) + "\r\nConnection: " + (client_close ? "close" : "keep-alive") +
                "\r\nKeep-Alive: timeout=30, max=100\r\n\r\n" + ok_body;
            if (!send_all(fd, resp.data(), resp.size()) || client_close) {
                ::close(fd);
                return;
            }
            continue;
        }

        if (!check_auth(hdr, req_line, auth_token)) {
            const std::string unauth_body = "{\"ok\":false,\"error\":\"unauth\"}";
            const std::string unauth =
                "HTTP/1.1 401 Unauthorized\r\nContent-Type: application/json\r\nContent-Length: " +
                std::to_string(unauth_body.size()) + "\r\nConnection: close\r\n\r\n" + unauth_body;
            send_all(fd, unauth.data(), unauth.size());
            ::close(fd);
            return;
        }

        char* out = cyime_cloud_handle(body.c_str());
        std::string resp_body = out ? out : "{\"ok\":false,\"error\":\"internal\"}";
        cyime_cloud_free(out);

        std::string resp =
            "HTTP/1.1 200 OK\r\n"
            "Content-Type: application/json; charset=utf-8\r\n"
            "Content-Length: " + std::to_string(resp_body.size()) + "\r\n"
            "Connection: " + std::string(client_close ? "close" : "keep-alive") + "\r\n"
            "Keep-Alive: timeout=30, max=100\r\n\r\n" + resp_body;
        if (!send_all(fd, resp.data(), resp.size()) || client_close) {
            ::close(fd);
            return;
        }
    }
}

}  // namespace

int main() {
    std::signal(SIGPIPE, SIG_IGN);
    std::string tb = env_or("TONGBIAN_MODEL", "./models/hanzhang-tongbian-small.qjm");
    std::string zy = env_or("ZHIYI_DIR", "./models/zhiyi-onnx");
    std::string ort = env_or("ORT_LIB", "./libonnxruntime.so");
    std::string token = env_or("AUTH_TOKEN", "");
    std::string bind_host = env_or("BIND_HOST", "127.0.0.1");
    int threads = std::atoi(env_or("THREADS", "0").c_str());
    int workers = std::atoi(env_or("WORKERS", "0").c_str());
    int port = std::atoi(env_or("PORT", "18924").c_str());
    std::string preload = env_or("PRELOAD_MODE", "both");

    if (workers <= 0) {
        int hw = static_cast<int>(std::thread::hardware_concurrency());
        workers = std::max(2, std::min(hw, 4));
    }

    cyime_cloud_init(tb.c_str(), zy.c_str(), ort.c_str(), threads);

    // Eager preload so the very first user request has 0 ms cold start
    if (preload != "none" && !preload.empty()) {
        std::string warm_req = "{\"op\":\"warmup\",\"mode\":\"" + preload + "\"}";
        char* out = cyime_cloud_handle(warm_req.c_str());
        std::fprintf(stderr, "[cyime-cloud] preload(%s): %s\n", preload.c_str(), out ? out : "null");
        cyime_cloud_free(out);
    }

    InferPool pool(workers);

    int srv = ::socket(AF_INET, SOCK_STREAM, 0);
    int opt = 1;
    setsockopt(srv, SOL_SOCKET, SO_REUSEADDR, &opt, sizeof(opt));
    sockaddr_in addr{};
    addr.sin_family = AF_INET;
    addr.sin_port = htons(static_cast<uint16_t>(port));
    if (::inet_pton(AF_INET, bind_host.c_str(), &addr.sin_addr) != 1) {
        addr.sin_addr.s_addr = INADDR_ANY;
    }
    if (::bind(srv, reinterpret_cast<sockaddr*>(&addr), sizeof(addr)) != 0 || ::listen(srv, 128) != 0) {
        std::perror("bind/listen");
        return 1;
    }
    std::fprintf(stderr, "[cyime-cloud] listening on %s:%d (HTTP/1.1 + WebSocket, workers=%d)\n",
                 bind_host.c_str(), port, workers);
    std::fflush(stderr);
    while (true) {
        int cfd = ::accept(srv, nullptr, nullptr);
        if (cfd < 0) {
            if (errno == EINTR) continue;
            continue;
        }
        std::thread([cfd, token, &pool]() { handle_client(cfd, token, pool); }).detach();
    }
}
