#include "cyime_cloud.h"

#include <arpa/inet.h>
#include <csignal>
#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <netinet/in.h>
#include <string>
#include <sys/socket.h>
#include <thread>
#include <unistd.h>

static std::string env_or(const char* key, const char* def) {
    const char* v = std::getenv(key);
    return (v && *v) ? std::string(v) : std::string(def);
}

static void handle_client(int fd, const std::string& auth_token) {
    struct timeval tv{30, 0};
    setsockopt(fd, SOL_SOCKET, SO_RCVTIMEO, &tv, sizeof(tv));
    setsockopt(fd, SOL_SOCKET, SO_SNDTIMEO, &tv, sizeof(tv));

    std::string buf;
    buf.reserve(4096);
    char chunk[2048];

    // HTTP/1.1 Keep-Alive loop: reuse TCP connection across consecutive requests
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
        size_t content_length = 0;
        size_t cl = hdr.find("Content-Length:");
        if (cl == std::string::npos) cl = hdr.find("content-length:");
        if (cl != std::string::npos) {
            content_length = static_cast<size_t>(std::strtoull(hdr.c_str() + cl + 15, nullptr, 10));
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

        bool client_close = (hdr.find("Connection: close") != std::string::npos) ||
                            (hdr.find("connection: close") != std::string::npos);

        if (!auth_token.empty()) {
            std::string expected = "Bearer " + auth_token;
            if (hdr.find(expected) == std::string::npos) {
                const std::string unauth_body = "{\"ok\":false,\"error\":\"unauth\"}";
                const std::string unauth =
                    "HTTP/1.1 401 Unauthorized\r\nContent-Type: application/json\r\nContent-Length: " +
                    std::to_string(unauth_body.size()) + "\r\nConnection: close\r\n\r\n" + unauth_body;
                ::send(fd, unauth.data(), unauth.size(), 0);
                ::close(fd);
                return;
            }
        }

        std::string resp_body;
        if (hdr.rfind("GET ", 0) == 0) {
            resp_body = "{\"ok\":true,\"service\":\"cyime-cloud\"}";
        } else {
            char* out = cyime_cloud_handle(body.c_str());
            resp_body = out ? out : "{\"ok\":false,\"error\":\"internal\"}";
            cyime_cloud_free(out);
        }

        std::string resp =
            "HTTP/1.1 200 OK\r\n"
            "Content-Type: application/json; charset=utf-8\r\n"
            "Content-Length: " + std::to_string(resp_body.size()) + "\r\n"
            "Connection: " + std::string(client_close ? "close" : "keep-alive") + "\r\n"
            "Keep-Alive: timeout=30, max=100\r\n\r\n" + resp_body;
        if (::send(fd, resp.data(), resp.size(), 0) <= 0 || client_close) {
            ::close(fd);
            return;
        }
    }
}

int main() {
    std::signal(SIGPIPE, SIG_IGN);
    std::string tb = env_or("TONGBIAN_MODEL", "./models/hanzhang-tongbian-small.qjm");
    std::string zy = env_or("ZHIYI_DIR", "./models/zhiyi-feather-onnx");
    std::string ort = env_or("ORT_LIB", "./libonnxruntime.so");
    std::string token = env_or("AUTH_TOKEN", "");
    int threads = std::atoi(env_or("THREADS", "0").c_str());
    int port = std::atoi(env_or("PORT", "8080").c_str());

    cyime_cloud_init(tb.c_str(), zy.c_str(), ort.c_str(), threads);

    int srv = ::socket(AF_INET, SOCK_STREAM, 0);
    int opt = 1;
    setsockopt(srv, SOL_SOCKET, SO_REUSEADDR, &opt, sizeof(opt));
    sockaddr_in addr{};
    addr.sin_family = AF_INET;
    addr.sin_addr.s_addr = INADDR_ANY;
    addr.sin_port = htons(static_cast<uint16_t>(port));
    if (::bind(srv, reinterpret_cast<sockaddr*>(&addr), sizeof(addr)) != 0 || ::listen(srv, 64) != 0) {
        std::perror("bind/listen");
        return 1;
    }
    std::fprintf(stderr, "[cyime-cloud] listening on :%d\n", port);
    while (true) {
        int cfd = ::accept(srv, nullptr, nullptr);
        if (cfd < 0) continue;
        std::thread(handle_client, cfd, token).detach();
    }
}
