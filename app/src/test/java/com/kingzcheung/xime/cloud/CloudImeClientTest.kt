package com.kingzcheung.xime.cloud

import com.kingzcheung.xime.service.CandidateAction
import com.kingzcheung.xime.service.CandidateState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CloudImeClientTest {

    @Test
    fun `huawei signer encodes urn colons and produces deterministic SDK-HMAC-SHA256 header`() {
        val body = """{"op":"infer","mode":"tongbian","pinyin":"nihao"}""".toByteArray(Charsets.UTF_8)
        val signed = HuaweiSigner.signPost(
            region = "cn-north-4",
            projectId = "proj123",
            functionUrn = "urn:fss:cn-north-4:proj123:function:default:cyime:latest",
            ak = "TEST_AK",
            sk = "TEST_SK",
            body = body,
            timestampUtc = "20261204T020000Z",
        )
        assertEquals(
            "https://functiongraph.cn-north-4.myhuaweicloud.com/v2/proj123/fgs/functions/urn%3Afss%3Acn-north-4%3Aproj123%3Afunction%3Adefault%3Acyime%3Alatest/invocations",
            signed.url,
        )
        assertEquals("20261204T020000Z", signed.headers["X-Sdk-Date"])
        val auth = signed.headers["Authorization"].orEmpty()
        assertTrue(auth.startsWith("SDK-HMAC-SHA256 Access=TEST_AK, SignedHeaders=content-type;host;x-sdk-date, Signature="))
        val sig = auth.substringAfter("Signature=")
        assertEquals(64, sig.length)
        assertTrue(sig.all { it in '0'..'9' || it in 'a'..'f' })
    }

    @Test
    fun `parseResponse unwraps FunctionGraph result wrapper and direct JSON`() {
        val wrapped = """{"request_id":"req-1","result":"{\"ok\":true,\"mode\":\"tongbian\",\"best\":\"我想学好Rust\",\"generated\":[\"我想学好Rust\"],\"elapsed_ms\":35}","status":200}"""
        val parsed = CloudCandidateClient.parseResponse(wrapped, roundTripMs = 88)
        assertTrue(parsed.ok)
        assertEquals("tongbian", parsed.mode)
        assertEquals("我想学好Rust", parsed.best)
        assertEquals(listOf("我想学好Rust"), parsed.generated)
        assertEquals(35L, parsed.serverElapsedMs)
        assertEquals(88L, parsed.roundTripMs)

        val direct = """{"ok":true,"mode":"zhiyi","best":"接口","reranked":["接口","借口"],"elapsed_ms":3}"""
        val parsed2 = CloudCandidateClient.parseResponse(direct, roundTripMs = 40)
        assertTrue(parsed2.ok)
        assertEquals("接口", parsed2.best)
        assertEquals(listOf("接口", "借口"), parsed2.reranked)
    }

    @Test
    fun `mergeIntoState places Tongbian sentence in dedicated cloud slot without shifting local candidates`() {
        val base = CandidateState(
            candidates = listOf("我想学好如斯", "我想学好入司"),
            candidateComments = listOf("", ""),
            inputText = "woxiangxuehaorust",
            isComposing = true,
            engineRevision = 10L,
        )
        val resp = CloudInferResponse(
            ok = true,
            mode = "tongbian",
            best = "我想学好Rust",
            generated = listOf("我想学好Rust"),
        )
        // Stale input or rolled-back revision rejected
        assertNull(CloudCandidateClient.mergeIntoState(base, expectedRevision = 11L, expectedInput = "woxiangxuehaorust", response = resp))
        assertNull(CloudCandidateClient.mergeIntoState(base, expectedRevision = 10L, expectedInput = "woxiangxuehao", response = resp))
        // Omission revision bump (+1) with identical inputText still merges cleanly
        val afterOmission = base.copy(engineRevision = 11L)
        val mergedAfterOmission = CloudCandidateClient.mergeIntoState(afterOmission, expectedRevision = 10L, expectedInput = "woxiangxuehaorust", response = resp)
        assertNotNull(mergedAfterOmission)
        assertEquals(base.candidates, mergedAfterOmission!!.candidates)
        assertEquals("我想学好Rust", mergedAfterOmission.activeCloudSuggestion)
        assertEquals(CandidateAction.plugin("我想学好Rust"), mergedAfterOmission.cloudSuggestionAction)
        // Fresh revision accepted: local candidates NEVER move, dedicated cloudSuggestion slot holds result
        val merged = CloudCandidateClient.mergeIntoState(base, expectedRevision = 10L, expectedInput = "woxiangxuehaorust", response = resp)
        assertNotNull(merged)
        assertEquals(listOf("我想学好如斯", "我想学好入司"), merged!!.candidates)
        assertEquals(listOf("", ""), merged.candidateComments)
        assertEquals("我想学好Rust", merged.activeCloudSuggestion)
        assertEquals(CandidateAction.plugin("我想学好Rust"), merged.cloudSuggestionAction)
        // Auto-invalidates immediately if inputText changes or composing ends
        assertEquals("", merged.copy(inputText = "woxiang").activeCloudSuggestion)
        assertEquals("", merged.copy(isComposing = false).activeCloudSuggestion)

        // When cloud agrees with slot 0, confirms top silently with zero shift and no redundant pill
        val agreedResp = CloudInferResponse(ok = true, mode = "both", best = "我想学好如斯", generated = listOf("我想学好如斯"))
        val mergedAgreed = CloudCandidateClient.mergeIntoState(base, expectedRevision = 10L, expectedInput = "woxiangxuehaorust", response = agreedResp)
        assertNotNull(mergedAgreed)
        assertEquals(base.candidates, mergedAgreed!!.candidates)
        assertEquals("", mergedAgreed.activeCloudSuggestion)
        assertTrue(mergedAgreed.activeCloudConfirmsTop)
    }

    @Test
    fun `mergeIntoState exposes Zhiyi choice in dedicated cloud slot with original engine index`() {
        val base = CandidateState(
            candidates = listOf("借口", "街口", "接口"),
            candidateComments = listOf("", "", ""),
            inputText = "jiekou",
            isComposing = true,
            engineRevision = 7L,
        )
        val resp = CloudInferResponse(
            ok = true,
            mode = "zhiyi",
            best = "接口",
            reranked = listOf("接口", "借口", "街口"),
            confidence = 0.65,
        )
        val merged = CloudCandidateClient.mergeIntoState(base, expectedRevision = 7L, expectedInput = "jiekou", response = resp)
        assertNotNull(merged)
        // Local candidate #1, #2, #3 NEVER shift!
        assertEquals(listOf("借口", "街口", "接口"), merged!!.candidates)
        assertEquals("接口", merged.activeCloudSuggestion)
        // Clicking cloud slot reuses Rime engine index 2 so Rime also learns the choice
        assertEquals(CandidateAction.engine(2), merged.cloudSuggestionAction)
        assertFalse(merged.cloudSuggestionAction!!.isPluginCandidate)

        // Low-confidence near-tie does not spam the cloud pill
        val tieResp = resp.copy(confidence = 0.02)
        assertNull(CloudCandidateClient.mergeIntoState(base, expectedRevision = 7L, expectedInput = "jiekou", response = tieResp))
    }

    @Test
    fun `cloud stats accumulator computes total avg p95 p99 and restores cleanly`() {
        val acc = CloudStatsAccumulator(maxSamples = 100)
        // Empty state
        val empty = acc.snapshot()
        assertEquals(0L, empty.totalRequests)
        assertEquals(0L, empty.avgLatencyMs)
        assertEquals(0L, empty.p95LatencyMs)
        assertEquals(0L, empty.p99LatencyMs)

        // Record 1..100 ms successful inferences + 2 failures + 3 warmups
        for (ms in 1L..100L) {
            acc.recordInfer(ok = true, rttMs = ms, serverElapsedMs = 40L)
        }
        acc.recordInfer(ok = false, rttMs = 2500L)
        acc.recordInfer(ok = false, rttMs = 5L)
        repeat(3) { acc.recordWarmup() }

        val snap = acc.snapshot()
        assertEquals(105L, snap.totalRequests)
        assertEquals(100L, snap.inferSuccess)
        assertEquals(2L, snap.inferFailed)
        assertEquals(3L, snap.warmupRequests)
        assertEquals(50L, snap.avgLatencyMs) // 5050 / 100
        assertEquals(95L, snap.p95LatencyMs)
        assertEquals(99L, snap.p99LatencyMs)
        assertEquals(40L, snap.avgServerMs)
        assertEquals(100, snap.sampleCount)

        // Export & restore roundtrip
        val raw = acc.rawCounters()
        val csv = acc.exportSamplesCsv()
        val restored = CloudStatsAccumulator(maxSamples = 100)
        restored.restore(
            inferSuccess = raw.inferSuccess,
            inferFailed = raw.inferFailed,
            warmupRequests = raw.warmupRequests,
            totalRttMs = raw.totalRttMs,
            totalServerMs = raw.totalServerMs,
            serverSampleCount = raw.serverSampleCount,
            samplesCsv = csv,
        )
        assertEquals(snap, restored.snapshot())

        // Ring buffer wrap-around overwrites oldest samples
        for (i in 0 until 100) {
            restored.recordInfer(ok = true, rttMs = 200L, serverElapsedMs = 60L)
        }
        val wrapped = restored.snapshot()
        assertEquals(205L, wrapped.totalRequests)
        assertEquals(125L, wrapped.avgLatencyMs) // (5050 + 20000) / 200 = 125
        assertEquals(200L, wrapped.p95LatencyMs)
        assertEquals(200L, wrapped.p99LatencyMs)

        // Reset clears everything
        restored.reset()
        assertEquals(CloudNetworkStatsSnapshot(), restored.snapshot())
    }

    @Test
    fun `awaitWarmupIfRunning waits for active warmup and avoids duplicate cold starts`() {
        CloudCandidateClient.setActiveWarmupForTest(null)
        val noWarmup = kotlinx.coroutines.runBlocking { CloudCandidateClient.awaitWarmupIfRunning(maxWaitMs = 200L) }
        assertTrue(noWarmup)

        val gate = kotlinx.coroutines.CompletableDeferred<Boolean>()
        CloudCandidateClient.setActiveWarmupForTest(gate)
        try {
            val timedOut = kotlinx.coroutines.runBlocking { CloudCandidateClient.awaitWarmupIfRunning(maxWaitMs = 40L) }
            assertFalse(timedOut)

            gate.complete(true)
            val ready = kotlinx.coroutines.runBlocking { CloudCandidateClient.awaitWarmupIfRunning(maxWaitMs = 200L) }
            assertTrue(ready)
        } finally {
            CloudCandidateClient.setActiveWarmupForTest(null)
        }
    }

    @Test
    fun `normalizer expands double pinyin and downgrades jianpin or partial input to zhiyi`() {
        // Double pinyin with Rime-expanded preedit -> full pinyin sent to Tongbian + Zhiyi
        val dpExpanded = CloudPinyinNormalizer.prepare(
            requestedMode = CloudModelMode.BOTH,
            rawInput = "jntmtmqivfhc",
            rawPreedit = "jin tian tian qi zhen hao",
            isDoublePinyin = true,
        )
        assertNotNull(dpExpanded)
        assertEquals("jintiantianqizhenhao", dpExpanded!!.pinyin)
        assertEquals("jin tian tian qi zhen hao", dpExpanded.preedit)
        assertEquals(CloudModelMode.BOTH, dpExpanded.effectiveMode)

        // Double pinyin with raw preedit -> decoded via Flypy (Xiaohe) scheme
        val xiaohe = com.kingzcheung.xime.settings.DoublePinyinScheme.FLYPY
        val dpRaw = CloudPinyinNormalizer.prepare(
            requestedMode = CloudModelMode.BOTH,
            rawInput = "woxlxthc",
            rawPreedit = "wo xl xt hc",
            isDoublePinyin = true,
            doublePinyinRawPreedit = true,
            doublePinyinScheme = xiaohe,
        )
        assertNotNull(dpRaw)
        assertEquals("woxiangxuehao", dpRaw!!.pinyin)
        assertEquals(CloudModelMode.BOTH, dpRaw.effectiveMode)

        // Jianpin -> downgraded to ZHIYI in BOTH mode, skipped in TONGBIAN mode
        val jianpinBoth = CloudPinyinNormalizer.prepare(
            requestedMode = CloudModelMode.BOTH,
            rawInput = "jtwsqchg",
            rawPreedit = "j t w s q c h g",
            isDoublePinyin = false,
        )
        assertNotNull(jianpinBoth)
        assertEquals(CloudModelMode.ZHIYI, jianpinBoth!!.effectiveMode)
        assertNull(
            CloudPinyinNormalizer.prepare(
                requestedMode = CloudModelMode.TONGBIAN,
                rawInput = "jtwsqchg",
                rawPreedit = "j t w s q c h g",
                isDoublePinyin = false,
            )
        )

        // Dangling trailing consonant -> downgraded to ZHIYI
        val partialBoth = CloudPinyinNormalizer.prepare(
            requestedMode = CloudModelMode.BOTH,
            rawInput = "shuruf",
            rawPreedit = "shu ru f",
            isDoublePinyin = false,
        )
        assertNotNull(partialBoth)
        assertEquals(CloudModelMode.ZHIYI, partialBoth!!.effectiveMode)

        // Legitimate CN/EN mixed full pinyin stays BOTH
        val mixed = CloudPinyinNormalizer.prepare(
            requestedMode = CloudModelMode.BOTH,
            rawInput = "woxiangxuehaorust",
            rawPreedit = "wo xiang xue hao rust",
            isDoublePinyin = false,
        )
        assertNotNull(mixed)
        assertEquals(CloudModelMode.BOTH, mixed!!.effectiveMode)
    }

    @Test
    fun `quality guard rejects Chinese mixed with gibberish uppercase and falls back to clean reranked candidate`() {
        assertFalse(CloudPinyinNormalizer.isCleanGeneratedCandidate("就能透明TMQIV复合层"))
        assertFalse(CloudPinyinNormalizer.isCleanGeneratedCandidate("交通网SQC合规"))
        assertFalse(CloudPinyinNormalizer.isCleanGeneratedCandidate("输入F"))
        assertFalse(CloudPinyinNormalizer.isCleanGeneratedCandidate("下面则对于XRKL"))
        assertFalse(CloudPinyinNormalizer.isCleanGeneratedCandidate("使用BOT后"))

        assertTrue(CloudPinyinNormalizer.isCleanGeneratedCandidate("我想学好Rust"))
        assertTrue(CloudPinyinNormalizer.isCleanGeneratedCandidate("用Python写一个脚本"))
        assertTrue(CloudPinyinNormalizer.isCleanGeneratedCandidate("感觉使用both的输出质量很低"))
        assertTrue(CloudPinyinNormalizer.isCleanGeneratedCandidate("写好了这个HTTP接口"))

        // In BOTH mode, garbled `best` is rejected and falls back to clean Zhiyi reranked candidate
        val base = CandidateState(
            candidates = listOf("今天天气真好", "今天天起真好"),
            candidateComments = listOf("", ""),
            inputText = "jntmtmqivfhc",
            isComposing = true,
            engineRevision = 5L,
        )
        val badResp = CloudInferResponse(
            ok = true,
            mode = "both",
            best = "就能透明TMQIV复合层",
            generated = listOf("就能透明TMQIV复合层", "就能透明TMQIV防护层"),
            reranked = listOf("就能透明TMQIV复合层", "今天天气真好"),
        )
        val merged = CloudCandidateClient.mergeIntoState(base, expectedRevision = 5L, expectedInput = "jntmtmqivfhc", response = badResp)
        assertNotNull(merged)
        assertEquals(listOf("今天天气真好", "今天天起真好"), merged!!.candidates)
        assertEquals("", merged.activeCloudSuggestion)
        assertTrue(merged.activeCloudConfirmsTop)
    }

    @Test
    fun `normalizer routes short words to fast zhiyi and keeps long single typo in both`() {
        // Short 3-letter word in BOTH -> fast ZHIYI path for context disambiguation
        val shortWord = CloudPinyinNormalizer.prepare(
            requestedMode = CloudModelMode.BOTH,
            rawInput = "bao",
            rawPreedit = "bao",
            isDoublePinyin = false,
        )
        assertNotNull(shortWord)
        assertEquals(CloudModelMode.ZHIYI, shortWord!!.effectiveMode)

        // Long input (>= 7 letters) with single trailing typo keeps BOTH for Tongbian sentence correction
        val longTypo = CloudPinyinNormalizer.prepare(
            requestedMode = CloudModelMode.BOTH,
            rawInput = "woxiangq",
            rawPreedit = "wo xiang q",
            isDoublePinyin = false,
        )
        assertNotNull(longTypo)
        assertEquals(CloudModelMode.BOTH, longTypo!!.effectiveMode)
    }

    @Test
    fun `personal feedback tracker detects quick backspace-and-retype corrections`() {
        val tracker = PersonalFeedbackTracker(rejectWindowMs = 6_000L, retypeWindowMs = 8_000L)
        val ev1 = tracker.onCommit("jiekou", "借口", "调用这个", "local", nowMs = 1_000L)
        assertEquals(1, ev1.size)
        assertTrue(ev1[0] is PersonalFeedbackTracker.FeedbackEvent.Select)

        // User immediately deletes the 2-char wrong word
        tracker.onBodyBackspace(nowMs = 2_000L)
        tracker.onBodyBackspace(nowMs = 2_200L)

        // User retypes and picks "接口"
        val ev2 = tracker.onCommit("jiekou", "接口", "调用这个", "cloud", nowMs = 3_500L)
        assertEquals(2, ev2.size)
        val corr = ev2[0] as PersonalFeedbackTracker.FeedbackEvent.Correct
        assertEquals("jiekou", corr.wrongPinyin)
        assertEquals("借口", corr.wrongText)
        assertEquals("接口", corr.rightText)
        assertEquals("调用这个", corr.context)

        // Late backspace (> 6s) does NOT trigger false correction
        tracker.onBodyBackspace(nowMs = 15_000L)
        tracker.onBodyBackspace(nowMs = 15_100L)
        val ev3 = tracker.onCommit("nihao", "你好", "", "local", nowMs = 16_000L)
        assertEquals(1, ev3.size)
        assertTrue(ev3[0] is PersonalFeedbackTracker.FeedbackEvent.Select)
    }

    @Test
    fun `recent call logs keep newest 10 entries and roundtrip through JSON`() {
        val acc = CloudStatsAccumulator(maxSamples = 32, maxRecentLogs = 10)
        for (i in 1..15) {
            acc.recordInfer(
                ok = i % 4 != 0,
                rttMs = (50 + i).toLong(),
                serverElapsedMs = 30L,
                error = if (i % 4 == 0) "timeout-$i" else "",
                logEntry = CloudCallLogEntry(
                    timestampMs = 1_700_000_000_000L + i * 1000L,
                    op = "infer",
                    mode = "both",
                    pinyin = "py$i",
                    preedit = "p y $i",
                    context = "前文$i",
                    localCandidates = listOf("本地$i"),
                    ok = i % 4 != 0,
                    best = if (i % 4 != 0) "推荐$i" else "",
                    generated = if (i % 4 != 0) listOf("推荐$i") else emptyList(),
                    reranked = if (i % 4 != 0) listOf("推荐$i", "本地$i") else emptyList(),
                    roundTripMs = (50 + i).toLong(),
                    serverElapsedMs = if (i % 4 != 0) 30L else 0L,
                    error = if (i % 4 == 0) "timeout-$i" else "",
                ),
            )
        }
        val snap = acc.snapshot()
        assertEquals(10, snap.recentLogs.size)
        assertEquals("py15", snap.recentLogs.first().pinyin)
        assertEquals("py6", snap.recentLogs.last().pinyin)

        // JSON persistence roundtrip
        val raw = acc.rawCounters()
        val csv = acc.exportSamplesCsv()
        val logsJson = acc.exportLogsJson()
        val restored = CloudStatsAccumulator(maxSamples = 32, maxRecentLogs = 10)
        restored.restore(
            inferSuccess = raw.inferSuccess,
            inferFailed = raw.inferFailed,
            warmupRequests = raw.warmupRequests,
            totalRttMs = raw.totalRttMs,
            totalServerMs = raw.totalServerMs,
            serverSampleCount = raw.serverSampleCount,
            samplesCsv = csv,
            logsJson = logsJson,
        )
        assertEquals(snap.recentLogs, restored.snapshot().recentLogs)

        // clearLogs clears logs without resetting counters
        restored.clearLogs()
        assertTrue(restored.snapshot().recentLogs.isEmpty())
        assertEquals(15L, restored.snapshot().totalRequests)
    }

    @Test
    fun `websocket client computes RFC 6455 accept key and normalizes URLs`() {
        // RFC 6455 section 1.3 official test vector
        assertEquals(
            "s3pPLMBiTxaQ9kYGzzhZRbK+xOo=",
            CloudWebSocketClient.computeAcceptKey("dGhlIHNhbXBsZSBub25jZQ=="),
        )
        assertEquals("wss://cyime.linxia.dev/ws", CloudWebSocketClient.normalizeWsUrl("https://cyime.linxia.dev/ws"))
        assertEquals("ws://127.0.0.1:18924/ws", CloudWebSocketClient.normalizeWsUrl("http://127.0.0.1:18924/ws"))
        assertEquals("wss://cyime.linxia.dev/ws", CloudWebSocketClient.normalizeWsUrl("wss://cyime.linxia.dev/ws"))
    }
}
