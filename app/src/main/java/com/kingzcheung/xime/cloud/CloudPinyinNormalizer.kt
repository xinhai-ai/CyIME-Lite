package com.kingzcheung.xime.cloud

import com.kingzcheung.xime.settings.DoublePinyinScheme

internal data class CloudPreparedInput(
    val pinyin: String,
    val preedit: String,
    val effectiveMode: CloudModelMode,
)

/**
 * 云端推理输入规范化与输出质量守卫（纯 Kotlin，无 Android 依赖，便于纯 JVM 单测）：
 * 1. 双拼自动展开为全拼（优先使用 Rime 已展开的 preedit，若开启「双拼显示原编码」则按双拼键位表解码），
 *    杜绝把双拼键码（如 `jntmtmqivfhc`）直接喂给只认全拼的「含章·通变」导致乱出大写字母；
 * 2. 简拼（如 `j t w s q c h g`）与半截未打完音节（如 `shu ru f`）在 `BOTH` 模式下自动降级为仅「知意」重排，
 *    避免通变把悬空声母猜成 `输入F` / `这是以G` / `交通网SQC合规`；
 * 3. 过滤通变新生成的「中文混杂异常大写/单字母乱码」候选，同时完整保留 `Rust`、`Python`、`HTTP`、`API` 等正常中英混输。
 */
internal object CloudPinyinNormalizer {

    private val STANDALONE_VOWELS = setOf("a", "e", "o")
    private val DIGRAPH_INITIALS = setOf("zh", "ch", "sh")

    private val KNOWN_UPPER_ACRONYMS = setOf(
        "AI", "API", "APK", "APP", "AR", "ASCII", "ATM", "AVX", "AWS",
        "BIOS", "BLE", "CDN", "CEO", "CFO", "CPU", "CSS", "CTO",
        "DNS", "ECS", "FMA", "FPS", "GCP", "GO", "GPS", "GPT", "GPU",
        "HDR", "HR", "HTML", "HTTP", "HTTPS", "IAM", "ID", "IDE", "IME", "IOS", "IP", "IT",
        "JDK", "JNI", "JPG", "JSON", "JVM", "JWT", "KFC", "LLM", "MAC", "MP3", "MP4",
        "NBA", "NDK", "NFC", "OBS", "OCR", "OK", "ONNX", "OS",
        "PC", "PDF", "PHP", "PM", "PNG", "PPT", "PR", "QA", "QR",
        "RAM", "RGB", "ROM", "SDK", "SH", "SIMD", "SQL", "SSD", "SSH", "SSL", "SVG",
        "TAR", "TCP", "TLS", "TV", "UDP", "UI", "URI", "URL", "USB", "UTF", "UX",
        "VIP", "VPN", "VR", "WIFI", "XML", "YAML", "ZIP",
    )

    private val FULL_PINYIN_SYLLABLES: Set<String> = hashSetOf(
        "a", "ai", "an", "ang", "ao",
        "ba", "bai", "ban", "bang", "bao", "bei", "ben", "beng", "bi", "bian", "biao", "bie", "bin", "bing", "bo", "bu",
        "ca", "cai", "can", "cang", "cao", "ce", "cen", "ceng", "cha", "chai", "chan", "chang", "chao", "che", "chen", "cheng", "chi", "chong", "chou", "chu", "chua", "chuai", "chuan", "chuang", "chui", "chun", "chuo", "ci", "cong", "cou", "cu", "cuan", "cui", "cun", "cuo",
        "da", "dai", "dan", "dang", "dao", "de", "dei", "den", "deng", "di", "dia", "dian", "diao", "die", "ding", "diu", "dong", "dou", "du", "duan", "dui", "dun", "duo",
        "e", "ei", "en", "eng", "er",
        "fa", "fan", "fang", "fei", "fen", "feng", "fiao", "fo", "fou", "fu",
        "ga", "gai", "gan", "gang", "gao", "ge", "gei", "gen", "geng", "gong", "gou", "gu", "gua", "guai", "guan", "guang", "gui", "gun", "guo",
        "ha", "hai", "han", "hang", "hao", "he", "hei", "hen", "heng", "hm", "hng", "hong", "hou", "hu", "hua", "huai", "huan", "huang", "hui", "hun", "huo",
        "ji", "jia", "jian", "jiang", "jiao", "jie", "jin", "jing", "jiong", "jiu", "ju", "juan", "jue", "jun",
        "ka", "kai", "kan", "kang", "kao", "ke", "kei", "ken", "keng", "kong", "kou", "ku", "kua", "kuai", "kuan", "kuang", "kui", "kun", "kuo",
        "la", "lai", "lan", "lang", "lao", "le", "lei", "leng", "li", "lia", "lian", "liang", "liao", "lie", "lin", "ling", "liu", "lo", "long", "lou", "lu", "luan", "lue", "lun", "luo", "lv", "lve",
        "m", "ma", "mai", "man", "mang", "mao", "me", "mei", "men", "meng", "mi", "mian", "miao", "mie", "min", "ming", "miu", "mo", "mou", "mu",
        "n", "na", "nai", "nan", "nang", "nao", "ne", "nei", "nen", "neng", "ng", "ni", "nian", "niang", "niao", "nie", "nin", "ning", "niu", "nong", "nou", "nu", "nuan", "nue", "nun", "nuo", "nv", "nve",
        "o", "ou",
        "pa", "pai", "pan", "pang", "pao", "pei", "pen", "peng", "pi", "pian", "piao", "pie", "pin", "ping", "po", "pou", "pu",
        "qi", "qia", "qian", "qiang", "qiao", "qie", "qin", "qing", "qiong", "qiu", "qu", "quan", "que", "qun",
        "ran", "rang", "rao", "re", "ren", "reng", "ri", "rong", "rou", "ru", "rua", "ruan", "rui", "run", "ruo",
        "sa", "sai", "san", "sang", "sao", "se", "sen", "seng", "sha", "shai", "shan", "shang", "shao", "she", "shei", "shen", "sheng", "shi", "shou", "shu", "shua", "shuai", "shuan", "shuang", "shui", "shun", "shuo", "si", "song", "sou", "su", "suan", "sui", "sun", "suo",
        "ta", "tai", "tan", "tang", "tao", "te", "tei", "teng", "ti", "tian", "tiao", "tie", "ting", "tong", "tou", "tu", "tuan", "tui", "tun", "tuo",
        "wa", "wai", "wan", "wang", "wei", "wen", "weng", "wo", "wu",
        "xi", "xia", "xian", "xiang", "xiao", "xie", "xin", "xing", "xiong", "xiu", "xu", "xuan", "xue", "xun",
        "ya", "yan", "yang", "yao", "ye", "yi", "yin", "ying", "yo", "yong", "you", "yu", "yuan", "yue", "yun",
        "za", "zai", "zan", "zang", "zao", "ze", "zei", "zen", "zeng", "zha", "zhai", "zhan", "zhang", "zhao", "zhe", "zhei", "zhen", "zheng", "zhi", "zhong", "zhou", "zhu", "zhua", "zhuai", "zhuan", "zhuang", "zhui", "zhun", "zhuo", "zi", "zong", "zou", "zu", "zuan", "zui", "zun", "zuo",
    )

    fun splitAlphaTokens(text: String): List<String> {
        val out = ArrayList<String>()
        val cur = StringBuilder()
        for (ch in text) {
            if (ch in 'a'..'z' || ch in 'A'..'Z') {
                cur.append(ch.lowercaseChar())
            } else if (cur.isNotEmpty()) {
                out += cur.toString()
                cur.setLength(0)
            }
        }
        if (cur.isNotEmpty()) out += cur.toString()
        return out
    }

    internal fun isConsonantFragment(token: String): Boolean {
        if (token.isEmpty()) return false
        if (token.length == 1) return token !in STANDALONE_VOWELS
        return token in DIGRAPH_INITIALS
    }

    private val decodeCache = java.util.concurrent.ConcurrentHashMap<String, Map<String, String>>()

    private fun doublePinyinDecodeMap(scheme: DoublePinyinScheme): Map<String, String> =
        decodeCache.getOrPut(scheme.id) {
            HashMap<String, String>(512).apply {
                for (syl in FULL_PINYIN_SYLLABLES.sortedBy { it.length }) {
                    scheme.code(syl)?.let { put(it, syl) }
                }
            }
        }

    /** 尝试按双拼方案把双拼键串解码为全拼；返回 null 表示存在无法解码的片段。 */
    internal fun decodeDoublePinyin(rawInput: String, scheme: DoublePinyinScheme): List<String>? {
        val clean = rawInput.lowercase()
        if (clean.isEmpty() || clean.length % 2 != 0) return null
        val table = doublePinyinDecodeMap(scheme)
        val out = ArrayList<String>(clean.length / 2)
        var i = 0
        while (i + 1 < clean.length) {
            val pair = clean.substring(i, i + 2)
            val syl = table[pair] ?: return null
            out += syl
            i += 2
        }
        return out
    }

    /**
     * 规范化发送给云端的拼音与有效模式：
     * 返回 `null` 表示当前输入不适合发云端（例如纯通变模式下正在打半截音节）。
     */
    fun prepare(
        requestedMode: CloudModelMode,
        rawInput: String,
        rawPreedit: String,
        isDoublePinyin: Boolean,
        doublePinyinRawPreedit: Boolean = false,
        doublePinyinScheme: DoublePinyinScheme? = null,
    ): CloudPreparedInput? {
        if (requestedMode == CloudModelMode.OFF) return null

        val preeditTokens = splitAlphaTokens(rawPreedit)
        val effPinyin: String
        val effPreedit: String
        val effTokens: List<String>

        if (isDoublePinyin) {
            // 双拼模式下优先使用 Rime preedit_format 已展开的全拼（除非用户勾选了「双拼显示原编码」）
            val preeditIsExpanded = !doublePinyinRawPreedit &&
                preeditTokens.isNotEmpty() &&
                preeditTokens.all { it in FULL_PINYIN_SYLLABLES || isConsonantFragment(it) } &&
                (preeditTokens.any { it.length >= 3 } || preeditTokens.joinToString("") != rawInput.lowercase())

            val expanded: List<String>? = when {
                preeditIsExpanded -> preeditTokens
                doublePinyinScheme != null -> decodeDoublePinyin(rawInput, doublePinyinScheme)
                else -> null
            }

            if (expanded != null && expanded.isNotEmpty()) {
                effTokens = expanded
                effPreedit = expanded.joinToString(" ")
                effPinyin = expanded.joinToString("")
            } else {
                // 无法安全展开为全拼时，绝不把双拼原始键码喂给通变：BOTH 降级为 ZHIYI，纯 TONGBIAN 跳过
                return when (requestedMode) {
                    CloudModelMode.ZHIYI, CloudModelMode.BOTH -> CloudPreparedInput(
                        pinyin = rawInput,
                        preedit = rawPreedit,
                        effectiveMode = CloudModelMode.ZHIYI,
                    )
                    else -> null
                }
            }
        } else {
            effPinyin = rawInput
            effPreedit = rawPreedit
            effTokens = preeditTokens
        }

        if (requestedMode == CloudModelMode.ZHIYI) {
            return CloudPreparedInput(effPinyin, effPreedit, CloudModelMode.ZHIYI)
        }

        // 检查简拼或短串末尾悬空声母（如 `shu ru f`、`j t w s q c h g`）：
        // 简拼与较短的未打完悬空声母降级为知意重排，避免通变编造「输入F」「交通网SQC合规」；
        // 但较长串（>= 7 字母）仅末尾有一个拼错字母时（例如手滑打成 `woxiangq`），保留 BOTH 让通变发挥整句纠错能力
        // （质量守卫 `isCleanGeneratedCandidate` 仍会拦截任何混入大写/单字母乱码的结果）。
        val trailingDangling = effTokens.isNotEmpty() && isConsonantFragment(effTokens.last())
        val consonantCount = effTokens.count { isConsonantFragment(it) }
        val isJianpin = consonantCount >= 2
        val allowLongTypoCorrection = !isJianpin && trailingDangling && effPinyin.length >= 7 && consonantCount == 1

        if (isJianpin || (trailingDangling && !allowLongTypoCorrection)) {
            return when (requestedMode) {
                CloudModelMode.BOTH -> CloudPreparedInput(effPinyin, effPreedit, CloudModelMode.ZHIYI)
                CloudModelMode.TONGBIAN, CloudModelMode.ZHIYI, CloudModelMode.OFF -> null
            }
        }

        // 短词（2~4 字母）在 BOTH 模式下自动走极速知意上下文消歧（~5.7ms），让 1~2 字常用同音词也能读懂上文
        if (requestedMode == CloudModelMode.BOTH && effPinyin.length in 2..4) {
            return CloudPreparedInput(effPinyin, effPreedit, CloudModelMode.ZHIYI)
        }

        return CloudPreparedInput(effPinyin, effPreedit, requestedMode)
    }

    /**
     * 过滤通变新生成的异常「中文混杂大写/单字母」候选（本地 Rime 已有候选不受限）。
     */
    fun isCleanGeneratedCandidate(candidate: String): Boolean {
        if (candidate.isBlank()) return false
        var hasCjk = false
        for (ch in candidate) {
            if (ch.code in 0x4E00..0x9FFF) {
                hasCjk = true
                break
            }
        }
        if (!hasCjk) return true

        // 扫描所有连续 ASCII 字母段
        var i = 0
        val n = candidate.length
        while (i < n) {
            val ch = candidate[i]
            if (ch in 'a'..'z' || ch in 'A'..'Z') {
                val start = i
                while (i < n && (candidate[i] in 'a'..'z' || candidate[i] in 'A'..'Z')) i++
                val word = candidate.substring(start, i)
                // 1) 中文里夹杂单个孤立字母（如「输入F」「这是以G」「什么是H」）一律拦截
                if (word.length == 1) return false
                val upperCount = word.count { it in 'A'..'Z' }
                if (upperCount > 0) {
                    val allUpper = upperCount == word.length
                    if (allUpper) {
                        // 2) 全大写词仅放行常见缩写（HTTP / API / AI / CPU 等），拦截 TMQIV / XRKL / SQC / BOT / RUST
                        if (word !in KNOWN_UPPER_ACRONYMS) return false
                    } else {
                        // 3) 含大写的混合词若连一个元音都没有（如 Xrkl / Tmqv），视为乱码拦截
                        val hasVowel = word.any { it.lowercaseChar() in "aeiouy" }
                        if (!hasVowel && word.uppercase() !in KNOWN_UPPER_ACRONYMS) return false
                    }
                }
            } else {
                i++
            }
        }
        return true
    }
}
