package com.kingzcheung.xime.cloud

import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/**
 * 华为云 FunctionGraph OpenAPI `SDK-HMAC-SHA256` 签名器（纯 JVM，零第三方依赖）。
 *
 * 严格遵循华为云 API 签名规范：
 * - `CanonicalURI` 逐段 RFC 3986 编码，且必须以 `/` 结尾
 * - `X-Sdk-Date` 格式为 UTC `yyyyMMdd'T'HHmmss'Z'`
 * - 请求头名小写并按字典序排列参与签名
 */
object HuaweiSigner {
    private const val ALGORITHM = "SDK-HMAC-SHA256"

    data class SignedRequest(
        val url: String,
        val headers: Map<String, String>,
    )

    fun buildInvokeUrl(region: String, projectId: String, functionUrn: String): Pair<String, String> {
        val host = "functiongraph.${region.trim()}.myhuaweicloud.com"
        val encodedUrn = rfc3986Encode(functionUrn.trim())
        val path = "/v2/${rfc3986Encode(projectId.trim())}/fgs/functions/$encodedUrn/invocations"
        return host to path
    }

    fun signPost(
        region: String,
        projectId: String,
        functionUrn: String,
        ak: String,
        sk: String,
        body: ByteArray,
        timestampUtc: String = formatUtcTimestamp(System.currentTimeMillis()),
    ): SignedRequest {
        val (host, requestPath) = buildInvokeUrl(region, projectId, functionUrn)
        val contentType = "application/json; charset=utf-8"

        val canonicalUri = if (requestPath.endsWith("/")) requestPath else "$requestPath/"
        val canonicalQuery = ""
        val canonicalHeaders = "content-type:$contentType\nhost:$host\nx-sdk-date:$timestampUtc\n"
        val signedHeaders = "content-type;host;x-sdk-date"
        val payloadHash = sha256Hex(body)

        val canonicalRequest = buildString {
            append("POST\n")
            append(canonicalUri).append('\n')
            append(canonicalQuery).append('\n')
            append(canonicalHeaders).append('\n')
            append(signedHeaders).append('\n')
            append(payloadHash)
        }

        val stringToSign = "$ALGORITHM\n$timestampUtc\n${sha256Hex(canonicalRequest.toByteArray(StandardCharsets.UTF_8))}"
        val signature = hmacSha256Hex(sk.trim().toByteArray(StandardCharsets.UTF_8), stringToSign)
        val authorization = "$ALGORITHM Access=${ak.trim()}, SignedHeaders=$signedHeaders, Signature=$signature"

        return SignedRequest(
            url = "https://$host$requestPath",
            headers = linkedMapOf(
                "Host" to host,
                "Content-Type" to contentType,
                "X-Sdk-Date" to timestampUtc,
                "Authorization" to authorization,
            ),
        )
    }

    internal fun formatUtcTimestamp(epochMillis: Long): String {
        val fmt = SimpleDateFormat("yyyyMMdd'T'HHmmss'Z'", Locale.US)
        fmt.timeZone = TimeZone.getTimeZone("UTC")
        return fmt.format(Date(epochMillis))
    }

    internal fun rfc3986Encode(input: String): String {
        val bytes = input.toByteArray(StandardCharsets.UTF_8)
        val sb = StringBuilder(bytes.size * 2)
        for (b in bytes) {
            val c = b.toInt() and 0xFF
            val unreserved = (c in 'A'.code..'Z'.code) ||
                (c in 'a'.code..'z'.code) ||
                (c in '0'.code..'9'.code) ||
                c == '-'.code || c == '_'.code || c == '.'.code || c == '~'.code
            if (unreserved) {
                sb.append(c.toChar())
            } else {
                sb.append('%')
                sb.append(HEX_UPPER[(c ushr 4) and 0x0F])
                sb.append(HEX_UPPER[c and 0x0F])
            }
        }
        return sb.toString()
    }

    private val HEX_UPPER = "0123456789ABCDEF".toCharArray()
    private val HEX = "0123456789abcdef".toCharArray()

    private fun toHex(bytes: ByteArray): String {
        val out = CharArray(bytes.size * 2)
        for (i in bytes.indices) {
            val v = bytes[i].toInt() and 0xFF
            out[i * 2] = HEX[v ushr 4]
            out[i * 2 + 1] = HEX[v and 0x0F]
        }
        return String(out)
    }

    internal fun sha256Hex(bytes: ByteArray): String =
        toHex(MessageDigest.getInstance("SHA-256").digest(bytes))

    private fun hmacSha256Hex(key: ByteArray, message: String): String {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(key, "HmacSHA256"))
        return toHex(mac.doFinal(message.toByteArray(StandardCharsets.UTF_8)))
    }
}
