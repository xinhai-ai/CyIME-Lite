package com.kingzcheung.xime.keyboard

import android.content.Context
import kotlin.math.abs

/**
 * 26 键全拼「动态隐形按键热区 + 个人拇指落点自适应校准」（纯本地 0ms 延迟）。
 *
 * 原理：
 * 1. **落点偏移自适应**：持续统计成功上屏的按键落点相对键帽中心的滑动平均偏移 (dx, dy)
 *    （退格删掉的按键不计入），自动消除个人单手/双手拇指的系统性偏左/偏右下偏差；
 * 2. **动态拼音热区**：只在落点靠近键帽边缘时生效（键帽正中 31% 半径内无条件服从原键，
 *    100% 保留简拼与刻意输入）；在边缘模糊区结合当前全拼前缀，优先吸附到合法后继字母
 *    （例如打完 `zh` 后按偏在 `y|u` 边缘自动落入 `u`，打完 `x` 后按偏在 `i|o` 边缘落入 `i`）。
 */
object DynamicKeyHitbox {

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

    /** 合法拼音音节的起手字母（不含 i / u / v，因为全拼没有以 i/u/v 开头的合法音节）。 */
    private val SYLLABLE_START_MASK: Int = run {
        var mask = 0
        for (syl in FULL_PINYIN_SYLLABLES) {
            mask = mask or (1 shl (syl[0] - 'a'))
        }
        mask
    }

    /** 合法拼音前缀 -> 所有可继续拼出合法音节的后继字母 bitmask（26 bit，零 GC）。 */
    private val PREFIX_NEXT_MASK: Map<String, Int> = HashMap<String, Int>(512).apply {
        for (syl in FULL_PINYIN_SYLLABLES) {
            for (len in 1 until syl.length) {
                val p = syl.substring(0, len)
                val nextBit = 1 shl (syl[len] - 'a')
                put(p, (get(p) ?: 0) or nextBit)
            }
        }
    }

    /** 合法单声母（允许简拼切分）。 */
    private val SINGLE_INITIALS: Set<String> = hashSetOf(
        "b", "p", "m", "f", "d", "t", "n", "l", "g", "k", "h",
        "j", "q", "x", "zh", "ch", "sh", "r", "z", "c", "s", "y", "w",
    )

    private const val CENTER_LOCK_D2 = 0.10f
    private const val MAX_NEIGHBOR_D2 = 0.68f
    private const val CONTINUATION_BONUS = 0.42f
    private const val START_SYLLABLE_BONUS = 0.08f
    private const val SWITCH_MARGIN = 0.02f

    /**
     * 计算当前全拼串之后，各字母的合法性等级（返回一对 26-bit 掩码）：
     * - `first` (`continueMask`): 可以直接延续当前未完音节的字母（强加分 `+0.26`）；
     * - `second` (`startMask`): 可以开启下一个合法音节的字母（中加分 `+0.08`）。
     */
    internal fun nextLetterMasks(currentInput: String): Pair<Int, Int> {
        val clean = currentInput.lowercase().filter { it in 'a'..'z' }
        if (clean.isEmpty()) return 0 to SYLLABLE_START_MASK

        // 只取末尾最多 18 个字母做 DP，耗时 < 2us 且覆盖任意长句末尾边界。
        val tail = if (clean.length > 18) clean.substring(clean.length - 18) else clean
        val n = tail.length
        val completeReach = BooleanArray(n + 1)
        val relaxedReach = BooleanArray(n + 1)
        completeReach[0] = true
        relaxedReach[0] = true

        for (i in 0 until n) {
            if (!completeReach[i] && !relaxedReach[i]) continue
            val maxLen = minOf(6, n - i)
            for (len in 1..maxLen) {
                val seg = tail.substring(i, i + len)
                if (seg in FULL_PINYIN_SYLLABLES) {
                    if (completeReach[i]) completeReach[i + len] = true
                    relaxedReach[i + len] = true
                } else if (len <= 2 && seg in SINGLE_INITIALS) {
                    relaxedReach[i + len] = true
                }
            }
        }

        // 若末尾整段无法从 0 完整切分（比如前文有拼错），允许从任意靠近末尾的位置作为起点兜底
        val useStrict = completeReach[n] || (1..minOf(5, n)).any { completeReach[n - it] }
        val reach = if (useStrict) completeReach else relaxedReach

        var continueMask = 0
        var startMask = 0

        if (completeReach[n]) {
            startMask = startMask or SYLLABLE_START_MASK
        }
        val maxPrefix = minOf(5, n)
        for (len in 1..maxPrefix) {
            val pos = n - len
            if (!reach[pos]) continue
            val suffix = tail.substring(pos, n)
            PREFIX_NEXT_MASK[suffix]?.let { continueMask = continueMask or it }
            if (suffix in FULL_PINYIN_SYLLABLES) {
                startMask = startMask or SYLLABLE_START_MASK
            }
        }

        // 若完全无法匹配（极端拼错），只看最后 1~2 字母作为前缀提示
        if (continueMask == 0 && startMask == 0) {
            for (len in minOf(2, n) downTo 1) {
                val suffix = tail.substring(n - len, n)
                PREFIX_NEXT_MASK[suffix]?.let { continueMask = continueMask or it }
            }
            if (continueMask == 0) startMask = SYLLABLE_START_MASK
        }

        return continueMask to startMask
    }

    /**
     * 解析本次点按最终应输出的字母：
     * - [rawKey] 物理命中键帽的字母（小写 `a..z`）；
     * - [touchX], [touchY] 本次点按在键盘坐标系下的坐标（与 [keys] 同一坐标系）；
     * - [currentInput] 当前已键入的全拼串；
     * - [keys] 当前键盘全部 26 键实测矩形（来自 `LetterGeometry.snapshot()`）；
     * - [biasX], [biasY] 个人落点偏移校准量（按当前键宽高归一化）。
     */
    fun resolve(
        rawKey: Char,
        touchX: Float,
        touchY: Float,
        currentInput: String,
        keys: Map<Char, LetterKeyRect>,
        biasX: Float = 0f,
        biasY: Float = 0f,
    ): Char {
        val baseKey = rawKey.lowercaseChar()
        if (baseKey !in 'a'..'z') return rawKey
        val rawRect = keys[baseKey] ?: return baseKey
        if (rawRect.width <= 1f || rawRect.height <= 1f) return baseKey

        val adjX = touchX - biasX * rawRect.width
        val adjY = touchY - biasY * rawRect.height

        fun normDistSq(r: LetterKeyRect): Float {
            val dx = (adjX - (r.x + r.width * 0.5f)) / r.width
            val dy = (adjY - (r.y + r.height * 0.5f)) / r.height
            return dx * dx + dy * dy
        }

        val rawD2 = normDistSq(rawRect)
        // 正中区域（约 31% 半径内）无条件锁定原键：100% 保护简拼与刻意输入
        if (rawD2 <= CENTER_LOCK_D2) return baseKey

        val (continueMask, startMask) = nextLetterMasks(currentInput)
        fun bonus(ch: Char): Float {
            val bit = 1 shl (ch - 'a')
            return when {
                (continueMask and bit) != 0 -> CONTINUATION_BONUS
                (startMask and bit) != 0 -> START_SYLLABLE_BONUS
                else -> 0f
            }
        }

        val rawScore = -rawD2 + bonus(baseKey)
        var bestKey = baseKey
        var bestScore = rawScore

        for ((ch, rect) in keys) {
            if (ch == baseKey || ch !in 'a'..'z' || rect.width <= 1f || rect.height <= 1f) continue
            // 快速包围盒剪枝，避免对远距离键做多余浮点运算
            if (abs(adjX - (rect.x + rect.width * 0.5f)) > rect.width * 1.15f) continue
            if (abs(adjY - (rect.y + rect.height * 0.5f)) > rect.height * 1.15f) continue
            val d2 = normDistSq(rect)
            if (d2 > MAX_NEIGHBOR_D2) continue
            val score = -d2 + bonus(ch)
            if (score > bestScore + SWITCH_MARGIN) {
                bestScore = score
                bestKey = ch
            }
        }
        return bestKey
    }
}

/**
 * 个人拇指落点偏移自适应校准器：
 * - 只吸收“正常上屏确认且未被退格删掉”的点击样本；
 * - 逐键维护归一化偏移 `(biasX, biasY)`（限幅 `±0.20` 键宽），并持久化到 SharedPreferences。
 */
object TouchOffsetCalibrator {
    private const val PREFS_NAME = "cyime_touch_calibration"
    private const val KEY_DATA = "bias_v1"
    private const val ALPHA = 0.08f
    private const val MAX_BIAS = 0.20f
    private const val MIN_SAMPLES_TO_APPLY = 5
    private const val SAVE_INTERVAL = 20

    private data class PendingTap(val key: Char, val normDx: Float, val normDy: Float)

    private val lock = Any()
    private val biasX = FloatArray(26)
    private val biasY = FloatArray(26)
    private val counts = IntArray(26)
    private val pending = ArrayList<PendingTap>(32)
    private var loaded = false
    private var updatesSinceSave = 0

    fun ensureLoaded(context: Context) {
        synchronized(lock) {
            if (loaded) return
            loaded = true
            val raw = context.applicationContext
                .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .getString(KEY_DATA, null) ?: return
            for (entry in raw.split(';')) {
                val parts = entry.split(',')
                if (parts.size != 4) continue
                val idx = parts[0].toIntOrNull() ?: continue
                if (idx !in 0 until 26) continue
                val bx = parts[1].toFloatOrNull()?.coerceIn(-MAX_BIAS, MAX_BIAS) ?: continue
                val by = parts[2].toFloatOrNull()?.coerceIn(-MAX_BIAS, MAX_BIAS) ?: continue
                val cnt = parts[3].toIntOrNull()?.coerceAtLeast(0) ?: continue
                biasX[idx] = bx
                biasY[idx] = by
                counts[idx] = cnt
            }
        }
    }

    /** 读取某字母键当前的自适应偏移校准量（未达最小样本数时回落全局均值或 0）。 */
    fun biasFor(key: Char): Pair<Float, Float> {
        val idx = key.lowercaseChar() - 'a'
        if (idx !in 0 until 26) return 0f to 0f
        synchronized(lock) {
            if (counts[idx] >= MIN_SAMPLES_TO_APPLY) {
                return biasX[idx] to biasY[idx]
            }
            // 新键样本不足时用全局已学按键的保守平均偏移（减半权重）
            var sumX = 0f
            var sumY = 0f
            var total = 0
            for (i in 0 until 26) {
                if (counts[i] >= MIN_SAMPLES_TO_APPLY) {
                    sumX += biasX[i]
                    sumY += biasY[i]
                    total++
                }
            }
            if (total < 4) return 0f to 0f
            return (sumX / total * 0.5f) to (sumY / total * 0.5f)
        }
    }

    /** 记录一次尚未上屏确认的按键落点偏差（相对键帽中心归一化）。 */
    fun recordPendingTap(key: Char, normDx: Float, normDy: Float) {
        val idx = key.lowercaseChar() - 'a'
        if (idx !in 0 until 26) return
        if (!normDx.isFinite() || !normDy.isFinite()) return
        if (abs(normDx) > 0.48f || abs(normDy) > 0.48f) return
        synchronized(lock) {
            if (pending.size >= 48) pending.removeAt(0)
            pending.add(PendingTap(key.lowercaseChar(), normDx, normDy))
        }
    }

    /** 组词期间按退格：丢弃最近一次落点样本，防止误触污染校准数据。 */
    fun onComposingBackspace() {
        synchronized(lock) {
            if (pending.isNotEmpty()) pending.removeAt(pending.lastIndex)
        }
    }

    /** 清空组词/取消输入：丢弃未确认的落点样本。 */
    fun clearPending() {
        synchronized(lock) { pending.clear() }
    }

    /** 候选成功上屏后，将本轮未退格的落点样本合入个人校准 EMA，并按间隔持久化。 */
    fun onCompositionCommitted(context: Context? = null) {
        var toSave: String? = null
        synchronized(lock) {
            if (pending.isEmpty()) return
            for (tap in pending) {
                val idx = tap.key - 'a'
                if (idx !in 0 until 26) continue
                val c = counts[idx]
                if (c == 0) {
                    biasX[idx] = tap.normDx.coerceIn(-MAX_BIAS, MAX_BIAS)
                    biasY[idx] = tap.normDy.coerceIn(-MAX_BIAS, MAX_BIAS)
                } else {
                    biasX[idx] = (biasX[idx] * (1f - ALPHA) + tap.normDx * ALPHA).coerceIn(-MAX_BIAS, MAX_BIAS)
                    biasY[idx] = (biasY[idx] * (1f - ALPHA) + tap.normDy * ALPHA).coerceIn(-MAX_BIAS, MAX_BIAS)
                }
                counts[idx] = (c + 1).coerceAtMost(10_000)
                updatesSinceSave++
            }
            pending.clear()
            if (context != null && updatesSinceSave >= SAVE_INTERVAL) {
                updatesSinceSave = 0
                toSave = serializeLocked()
            }
        }
        if (toSave != null && context != null) {
            context.applicationContext
                .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .edit()
                .putString(KEY_DATA, toSave)
                .apply()
        }
    }

    private fun serializeLocked(): String = buildString {
        for (i in 0 until 26) {
            if (counts[i] == 0) continue
            if (isNotEmpty()) append(';')
            append(i).append(',')
                .append(String.format(java.util.Locale.US, "%.4f", biasX[i])).append(',')
                .append(String.format(java.util.Locale.US, "%.4f", biasY[i])).append(',')
                .append(counts[i])
        }
    }

    internal fun resetForTest() {
        synchronized(lock) {
            biasX.fill(0f)
            biasY.fill(0f)
            counts.fill(0)
            pending.clear()
            loaded = true
            updatesSinceSave = 0
        }
    }
}
