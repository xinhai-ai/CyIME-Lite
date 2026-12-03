import java.net.HttpURLConnection
import java.net.URI
import java.security.MessageDigest
import java.util.zip.ZipFile

// Pinned upstream dictionaries; local schema/filter adaptations are recorded below.
val chineseRevision = "9e66b0729083b37d217312294f6d516c8d7234be"
val chineseArchiveSha = "85c66668255de755b51d3513ecdc612eada0e0b8d4ea27716a046257f17464e0"
val chineseRoot = layout.buildDirectory.dir("generated/chinese-assets/rime_ice")
val chineseTopFiles = setOf("LICENSE", "README.md", "rime_ice.schema.yaml", "rime_ice.dict.yaml",
    "melt_eng.schema.yaml", "melt_eng.dict.yaml",
    "radical_pinyin.schema.yaml", "radical_pinyin.dict.yaml", "symbols_v.yaml", "symbols_caps_v.yaml")
fun chineseSha(file: File): String {
    val md = MessageDigest.getInstance("SHA-256")
    file.inputStream().use { input ->
        val buffer = ByteArray(65536)
        while (true) { val n = input.read(buffer); if (n < 0) break; md.update(buffer, 0, n) }
    }
    return md.digest().joinToString("") { "%02x".format(it) }
}
/** cyime_english.dict.yaml: english.txt frequency order, rime-ice spellings for the rest (see the call site). */
fun cyimeEnglishWords(englishTxt: List<String>, rimeIceLines: List<String>, contractionLines: List<String>,
                      extraWords: List<String> = emptyList()): String {
    val wordPattern = Regex("[A-Za-z][A-Za-z']*")
    val literal = mutableListOf<String>()
    var body = false
    for (line in rimeIceLines) {
        if (line.startsWith("---")) body = false
        if (line.trim() == "...") { body = true; continue }
        if (!body || line.startsWith("#")) continue
        val fields = line.split('\t')
        if (fields.size < 2) continue
        val text = fields[0]
        // Only literal spellings: Jan -> January and similar aliases are for Chinese mixed input.
        if (text.length in 1..40 && wordPattern.matches(text) &&
            fields[1].lowercase(java.util.Locale.ROOT).filter { it in 'a'..'z' } ==
            text.lowercase(java.util.Locale.ROOT).filter { it in 'a'..'z' }) literal += text
    }
    val spelled = literal.toSet()
    val rows = linkedMapOf<String, Int>()
    fun add(text: String, weight: Int) {
        val code = text.lowercase(java.util.Locale.ROOT)
        for (c in listOf(code, code.replace("'", "")).distinct()) {
            if (c.isEmpty() || c.first() !in 'a'..'z') continue
            rows.merge(text + "\t" + c, weight, ::maxOf)
        }
    }
    // english.txt spells contractions without the apostrophe (dont, im). As in the direct-input completions
    // (EnglishContractionCompletion.kt) the contraction takes that rank; spellings that are words themselves
    // (its, well, cant) keep it and the contraction follows right after.
    val plainWords = setOf("its", "were", "well", "ill", "hell", "shell", "id", "wed", "shed", "lets", "cant", "wont")
    val contractions = contractionLines.filter { it.isNotBlank() && !it.startsWith("#") }.map { it.trim().split(Regex("\\s+")) }
        .filter { it.size >= 2 }.associate { it[0] to (it[1] to it.getOrNull(2)?.toIntOrNull()) }
    fun contraction(form: String) = if (form.startsWith("i'")) "I" + form.drop(1) else form
    val words = englishTxt.map { it.trim() }.filter { wordPattern.matches(it) }
    val ranked = words.mapTo(mutableSetOf()) { it.lowercase(java.util.Locale.ROOT) }
    for ((plain, entry) in contractions) {
        val rank = entry.second
        if (plain !in ranked && rank != null) add(contraction(entry.first), maxOf(1, 10000 - rank))
    }
    words.withIndex().forEach { (index, word) ->
        val lower = word.lowercase(java.util.Locale.ROOT)
        val weight = maxOf(1, 10000 - index)
        contractions[lower]?.let { (form, _) ->
            if (lower in plainWords) { add(lower, weight); add(contraction(form), maxOf(1, weight - 1)) }
            else add(contraction(form), weight)
            return@forEach
        }
        val text = when {
            lower == "i" -> "I"
            lower in spelled -> lower
            else -> listOf(lower.replaceFirstChar { it.uppercaseChar() }, lower.uppercase(java.util.Locale.ROOT))
                .firstOrNull { it in spelled } ?: lower
        }
        add(text, weight)
    }
    literal.forEach { add(it, 1) }
    // Letters-only words of data/cyime_mixed_words.tsv (PPT, CyIME), as spelled there.
    extraWords.forEach { add(it, 1) }
    return "# Generated from bundled english.txt (order) and rime-ice en_dicts (spellings); licenses retained alongside sources.\n" +
        "---\nname: cyime_english\nversion: \"1\"\nsort: by_weight\n...\n" +
        rows.entries.joinToString("\n", postfix = "\n") { (key, weight) -> key + "\t" + weight }
}

val prepareChineseDictionaries by tasks.registering {
    group = "build setup"
    inputs.property("revision", chineseRevision)
    inputs.property("sha256", chineseArchiveSha)
    inputs.property("files", chineseTopFiles)
    inputs.property("cyimeLite26Only", 1)
    inputs.property("qwjrtkPreset", 1)
    inputs.property("cyletix10Preset", 1)
    inputs.property("colemakPreset", 1)
    inputs.property("typewisePreset", 1)
    inputs.property("t9EnglishIndex", 10)
    inputs.file(file("src/main/assets/english.txt"))
    inputs.property("measuredNeighborCorrection", 3)
    inputs.property("idleSpellingEdits", 3)
    inputs.property("candidatePolicy", 4)
    inputs.property("learnedMixedWords", 2)
    inputs.property("sentenceMixedWords", 3)
    // 中英混合词按公开语料词频排（2026-11-11「都按权重算」），不再全是 1000。
    val mixedWordCounts = file("data/cyime_mixed_word_counts.tsv")
    inputs.file(mixedWordCounts)
    // cn_en 没有的混合词（AI漫剧、PPT、PDF），2026-11-13。
    val extraMixedWords = file("data/cyime_mixed_words.tsv")
    inputs.file(extraMixedWords)
    inputs.property("particleShortcuts", 2)
    inputs.property("pinyinFinalNe", 1)
    inputs.property("pinyin26WordModel", 5)
    inputs.property("pinyinUAsV", 1)
    inputs.property("candidateComments", 1)
    inputs.property("cyimeTerms", 3)
    inputs.property("taiwanTraditional", 1)
    inputs.property("rareCharacters", 4)
    inputs.property("datetimeHints", 2)
    inputs.property("symbolNames", 1)
    inputs.property("greekLetters", 1)
    inputs.property("unicodeCodes", 2)
    inputs.property("doublePinyinSentences", 1)
    inputs.property("shortcutOrder", 1)
    inputs.property("englishWordsDictionary", 2)
    inputs.file(file("src/main/assets/english_contractions.txt"))
    val extWeights = file("data/rime_ice_ext_weights.tsv.gz")
    inputs.file(extWeights)
    val baseWeights = file("data/rime_ice_base_weights.tsv.gz")
    inputs.file(baseWeights)
    val charWeights = file("data/rime_ice_8105_weights.tsv.gz")
    inputs.file(charWeights)
    val tencentWeights = file("data/rime_ice_tencent_weights.tsv.gz")
    inputs.file(tencentWeights)
    val domainTerms = file("data/cyime_domain_terms.tsv")
    inputs.file(domainTerms)
    val userFixes = file("data/cyime_user_fixes.tsv")
    inputs.file(userFixes)
    // 游戏名、网络流行语（tools/dictionaries/new_words.py 生成，和 cyime_domain_terms.tsv 一样只往上提）。
    val newWords = file("data/cyime_new_words.tsv")
    inputs.file(newWords)
    // 口语「动作 + 时长/动量/结果」短语（讲半天、骂一下、问了一下），词典里没有，逐字拼会出 将半天。同样只往上提，选法见文件头。
    val spokenPhrases = file("data/cyime_spoken_phrases.tsv")
    inputs.file(spokenPhrases)
    val removedWords = file("data/cyime_removed_words.txt.gz")
    inputs.file(removedWords)
    val removedNames = file("data/cyime_removed_names.txt")
    inputs.file(removedNames)
    val removedPoetry = file("data/cyime_removed_poetry.txt")
    inputs.file(removedPoetry)
    val removedFragments = file("data/cyime_removed_fragments.txt")
    inputs.file(removedFragments)
    val removedParticleHomophones = file("data/cyime_removed_particle_homophones.txt")
    inputs.file(removedParticleHomophones)
    val acronymFilter = file("data/cyime_acronym_filter.lua")
    inputs.file(acronymFilter)
    val englishMemory = file("data/cyime_en_memory.lua")
    inputs.file(englishMemory)
    val singleSyllable = file("data/cyime_single_syllable.lua")
    inputs.file(singleSyllable)
    val mixedInput = file("data/cyime_mixed_input.lua")
    inputs.file(mixedInput)
    val rareChars = file("data/cyime_rare_chars.lua")
    inputs.file(rareChars)
    // 日文汉字、韩文汉字、粤语字（他 11-20：是什么就叫什么），各自一个默认关的开关，不进主词库也不算生僻字。
    val japaneseKanji = file("data/cyime_japanese_kanji.txt")
    inputs.file(japaneseKanji)
    val koreanChars = file("data/cyime_korean_chars.txt")
    inputs.file(koreanChars)
    val cantoneseChars = file("data/cyime_cantonese_chars.txt")
    inputs.file(cantoneseChars)
    val greekLetters = file("data/cyime_greek_letters.lua")
    inputs.file(greekLetters)
    val shortcutOrder = file("data/cyime_shortcut_order.lua")
    inputs.file(shortcutOrder)
    val finalParticles = file("data/sentence_final_particles.txt")
    inputs.file(finalParticles)
    val measureWords = file("data/sentence_measure_words.txt")
    inputs.file(measureWords)
    outputs.dir(chineseRoot)
    doLast {
        val archive = File(rootProject.projectDir, ".gradle/chinese-data/$chineseRevision.zip")
        if (!archive.isFile || chineseSha(archive) != chineseArchiveSha) {
            check(!gradle.startParameter.isOffline) { "Run prepareChineseDictionaries once online." }
            archive.parentFile.mkdirs()
            val pending = File(archive.parentFile, "${archive.name}.download")
            val connection = URI("https://codeload.github.com/iDvel/rime-ice/zip/$chineseRevision").toURL().openConnection() as HttpURLConnection
            connection.connectTimeout = 30000
            connection.readTimeout = 600000
            try {
                check(connection.responseCode == 200)
                connection.inputStream.use { i -> pending.outputStream().use { i.copyTo(it) } }
                check(chineseSha(pending) == chineseArchiveSha) { "Chinese dictionary checksum mismatch" }
                pending.copyTo(archive, overwrite = true)
            } finally { connection.disconnect(); pending.delete() }
        }
        val root = chineseRoot.get().asFile.apply {
            deleteRecursively()
            mkdirs()
        }
        ZipFile(archive).use { zip ->
            zip.entries().asSequence().filterNot { it.isDirectory }.forEach { entry ->
                val relative = entry.name.substringAfter('/')
                if (relative in chineseTopFiles || listOf("cn_dicts/", "en_dicts/", "lua/", "opencc/").any { relative.startsWith(it) }) {
                    val target = File(root, relative)
                    check(target.canonicalPath.startsWith(root.canonicalPath + File.separator))
                    target.parentFile.mkdirs()
                    zip.getInputStream(entry).use { i -> target.outputStream().use { i.copyTo(it) } }
                }
            }
        }
        // 候选里显示表情只给表情（#496）。雾凇的 emoji.json 还套着 others.txt（英文月份、偏旁、化学式、数学和单位符号……），
        // 只开表情也出符号，开着「打符号名出符号」时加号、平方这些出两遍。只留 emoji.txt，再去掉里面的货币符号和 © ® ™
        // （符号表里有人民币符号、版权符号这些）。
        File(root, "opencc/emoji.json").writeText("""
            {
              "name": "Chinese to Emoji (CyIME: emoji only)",
              "segmentation": { "type": "mmseg", "dict": { "type": "text", "file": "emoji.txt" } },
              "conversion_chain": [ { "dict": { "type": "text", "file": "emoji.txt" } } ]
            }
        """.trimIndent() + "\n")
        val emojiTable = File(root, "opencc/emoji.txt")
        fun isEmoji(value: String) = value.codePoints().anyMatch {
            it >= 0x1F000 || it in 0x2190..0x2BFF || it == 0xFE0F || it == 0x3030 || it == 0x303D || it == 0x3297 || it == 0x3299
        }
        var droppedSymbols = 0
        emojiTable.writeText(emojiTable.readLines().mapNotNull { line ->
            val tab = line.indexOf('\t')
            if (tab < 0) return@mapNotNull line.takeIf { it.isNotEmpty() }
            // 第一个值是词本身，留着；后面只留表情，一个表情都不剩的行整行不要。
            val values = line.substring(tab + 1).split(' ')
            val kept = values.take(1) + values.drop(1).filter(::isEmoji)
            droppedSymbols += values.size - kept.size
            if (kept.size < 2) null else line.substring(0, tab + 1) + kept.joinToString(" ")
        }.joinToString("\n", postfix = "\n"))
        check(droppedSymbols in 1..100) { "Upstream emoji table changed: $droppedSymbols non-emoji values" }
        fun reweight(name: String, table: File) {
            val estimated = java.util.zip.GZIPInputStream(table.inputStream()).bufferedReader().useLines { lines ->
                lines.associate { line -> line.substringBeforeLast('\t') to line.substringAfterLast('\t') }
            }
            val dict = File(root, "cn_dicts/$name.dict.yaml")
            var body = false
            var reweighted = 0
            dict.writeText(dict.readLines().joinToString("\n", postfix = "\n") { line ->
                if (line.trim() == "...") body = true
                val fields = line.split('\t')
                // text, code, weight; tencent has no code column (text, weight) and is keyed by text alone.
                val key = if (fields.size == 3) fields[0] + "\t" + fields[1] else fields[0]
                val weight = if (body && fields.size in 2..3) estimated[key] else null
                if (weight == null) line else { reweighted++; key + "\t" + weight }
            })
            check(reweighted > estimated.size * 99 / 100) { "$name.dict.yaml no longer matches ${table.name}" }
        }
        // Upstream ext.dict.yaml gives every entry the placeholder weight 100, so its phrases tie in
        // arbitrary order. Use corpus estimates on base.dict's count scale (tools/ime_lab/ext_weights.py).
        reweight("ext", extWeights)
        // base.dict.yaml weights are counts from written text (核心 over 好像 for hx); blend them (70% written, 30% chat)
        // with LCCC chat counts (tools/ime_lab/chat_word_counts.py + chat_base_weights.py, beta 0.3).
        // Where the blend flipped a code's first word and wiki + subtitles + LCCC agree with rime-ice (美国 over 没过:
        // LCCC drops 美国), that one entry goes back on top (tools/ime_lab/general_corpus_fix.py, 567 entries).
        reweight("base", baseWeights)
        // Single characters (8105.dict.yaml) also had written-text weights: 把 3.8M over 吧 2.4M although chat uses
        // 吧 seven times as often, so 下个月吧 came out as 下个月把. Same blend as base (chat_base_weights.py --dict 8105).
        reweight("8105", charWeights)
        // tencent.dict.yaml (about a million phrases) also gives every entry the placeholder 100, so 被嫌弃 and 被掀起
        // tied and the sentence took either. Same corpus estimate as ext, spread less (ext_weights.py tencent).
        reweight("tencent", tencentWeights)
        // IME vocabulary (app/data/cyime_domain_terms.tsv) gets at least its listed weight: the chat counts above
        // rate the IME's own words near zero (上屏 43, 出词 11), so 只输入声母 came out 只输入圣母 and 每个键
        // 每个见. Raise the existing rime-ice entries here; missing ones are added to cyime_terms below.
        // The user's must-pass words (app/data/cyime_user_fixes.tsv) use the same floor, one code each.
        val domainFloors = (domainTerms.readLines() + userFixes.readLines() + newWords.readLines() + spokenPhrases.readLines()).filter { it.isNotBlank() && !it.startsWith("#") }
            .map { it.split('\t') }.associate { (it[0] + "\t" + it[1]) to it[2].toInt() }.toMutableMap()
        // Sentence pattern verb + 完了/好了 + 吗/没 (user 2026-10-30: 测完了吗 came out 测验了吗 on nine-key): these
        // phrases sat near 200, below 洗澡了吗 and 吃药了吗 on the same keys; each one present gets at least 1000
        // (没 500). Generating the missing ones was tried and dropped: 上传完了吗 then read 上啊换完了吗.
        val resultQuestion = Regex("(.{1,3})(完了|好了)(吗|没)")
        for (name in listOf("base", "ext")) {
            var body = false
            for (line in File(root, "cn_dicts/$name.dict.yaml").readLines()) {
                if (line.trim() == "...") { body = true; continue }
                val fields = line.split('\t')
                if (!body || fields.size != 3) continue
                if (fields[2].toIntOrNull() == null) continue
                val text = fields[0]
                if (resultQuestion.matches(text)) {
                    domainFloors.merge(text + "\t" + fields[1], if (text.endsWith("吗")) 1000 else 500, ::maxOf)
                }
            }
        }
        // Web phrases that never occur in the subtitle, chat or wiki corpora (2026-10-30: 173,590, mostly from
        // tencent.dict: 玻璃打砂机, 未满十八岁勿进, 训练家) are dropped: nine-key 600 fresh SMS clauses 397 → 399 right,
        // 26-key unchanged. List built by D:/CyIME-Data/eval/junk-sweep-20261030 (count_all.py, remove-A.txt).
        val removed = java.util.zip.GZIPInputStream(removedWords.inputStream()).bufferedReader().useLines { lines ->
            lines.filter { it.isNotBlank() }.toHashSet()
        }
        // Names of people nobody knows (2026-11-14: guohaol showed 郭昊伦, tencent weight 50, and kept 过好了 from
        // being made). How the list was chosen is in its header: three-character ext/tencent words that start with a
        // common surname, appear whole in a public list of Chinese personal names, and are not famous (base.dict, the
        // chat and subtitle word model, or weight 150 and up keep them).
        removedNames.readLines().filter { it.isNotBlank() && !it.startsWith("#") }.mapTo(removed) { it.trim() }
        // Classical poetry lines and rare four-character verses (2026-11-20: nine-key gezhileyi gave 何枝可依, not 搁置了一;
        // the word model scores 何枝可依 as one word, so one rare word beat three common ones). They belong in the
        // optional 古诗词名句 pack; how the list was chosen is in its header.
        removedPoetry.readLines().filter { it.isNotBlank() && !it.startsWith("#") }.mapTo(removed) { it.trim() }
        // Phrase fragments: a dictionary word glued to a function character (逼一逼你, 比香港), rare (ext/tencent weight
        // under 150) and never in base.dict (2026-11-23: nine-key ai'zi'bing showed 逼一逼你 and 比香港 after 艾滋病).
        // Rime still composes them from the word and the character; how the list was chosen is in its header.
        removedFragments.readLines().filter { it.isNotBlank() && !it.startsWith("#") }.mapTo(removed) { it.trim() }
        // A common word plus a homophone of a sentence-final particle that chat writes far less often than the word plus
        // the particle (2026-11-15: shengxiaoma gave 生肖马, not 生效吗, on every keyboard). One whole word beat 生效 + 吗 in
        // the sentence; the list is built by tools/ime_lab/particle_homophone_words.py, which never lists a base.dict word.
        removedParticleHomophones.readLines().filter { it.isNotBlank() && !it.startsWith("#") }.mapTo(removed) { it.trim() }
        // 那 before 哪 (his rule: 那个 ahead of 哪个; ime5 2026-11-11 那几家 came after 哪几家). Where 那X and 哪X are both
        // words and X starts with a measure word or 几/些/一 (那几家, 那一种, 那些人), 那X gets at least 哪X's weight + 1.
        // A 那 form under 5% of its 哪 form is a misspelling, not a word of its own (那怕, 那一), and is left alone.
        val demonstrativeNext = (measureWords.readLines().map { it.trim() }.filter { it.isNotEmpty() && !it.startsWith("#") } +
            listOf("几", "些", "一")).toSet()
        val naWeights = mutableMapOf<String, Pair<String, Int>>()
        for (name in listOf("base", "ext", "tencent")) {
            var body = false
            for (line in File(root, "cn_dicts/$name.dict.yaml").readLines()) {
                if (line.trim() == "...") { body = true; continue }
                val fields = line.split('\t')
                if (!body || fields.size !in 2..3 || !fields[0].contains('哪') && !fields[0].contains('那')) continue
                val weight = fields.last().toIntOrNull() ?: continue
                val code = if (fields.size == 3) fields[1] else ""
                val known = naWeights[fields[0]]
                if (known == null || known.second < weight) naWeights[fields[0]] = (code.ifEmpty { known?.first ?: "" }) to weight
            }
        }
        for ((text, which) in naWeights) {
            val at = text.indexOf('哪')
            if (at < 0 || at + 1 >= text.length || text.substring(at + 1, at + 2) !in demonstrativeNext) continue
            val that = text.substring(0, at) + "那" + text.substring(at + 1)
            val other = naWeights[that] ?: continue
            val code = which.first.ifEmpty { other.first }
            if (code.isEmpty() || that in removed || other.second * 20 < which.second || other.second > which.second) continue
            domainFloors.merge(that + "\t" + code, which.second + 1, ::maxOf)
        }
        val domainTexts = domainFloors.keys.associateBy { it.substringBefore('\t') }
        val domainPresent = mutableSetOf<String>()
        for (name in listOf("base", "ext", "tencent")) {
            val dict = File(root, "cn_dicts/$name.dict.yaml")
            var header = true
            val kept = dict.readLines().filter { line ->
                if (line.trim() == "...") header = false
                header || line.substringBefore('\t') !in removed
            }
            var body = false
            dict.writeText(kept.joinToString("\n", postfix = "\n") { line ->
                if (line.trim() == "...") body = true
                val fields = line.split('\t')
                // tencent has no code column (text, weight).
                val key = if (fields.size == 3) fields[0] + "\t" + fields[1] else domainTexts[fields[0]]
                val floor = if (body && fields.size in 2..3) key?.let(domainFloors::get) else null
                if (floor != null) domainPresent += key!!
                val weight = fields.last().toIntOrNull()
                if (floor == null || weight == null || weight >= floor) line
                else fields.dropLast(1).joinToString("\t") + "\t" + floor
            })
        }
        // The upstream corrector clears ordinary spelling annotations after the
        // translator has generated them. Let the host retain that real spelling
        // for responsive candidate UI without disabling pronunciation corrections.
        // Lowercase short acronyms (kfc → KFC): upstream derives lowercase codes only from four letters up, so
        // a two/three-letter acronym needed its capitals. Derive them too; cyime_acronym_filter keeps such
        // an acronym out of the first four candidates (kfc is also the Chinese abbreviation 开发出).
        val meltEng = File(root, "melt_eng.schema.yaml")
        val lowerFour = "  - derive/^.{4,}\$/\\L\$0/\n"
        check(meltEng.readText().split(lowerFour).size == 2) { "Upstream melt_eng lowercase derivation changed" }
        // CyIME Lite: 保留小写/全大写/首字母大写，去掉“前 2~10 个字母大写”的 9 条组合爆炸规则
        // （原规则让 melt_eng.prism.bin 膨胀至 8.1 MB 并显著拖慢首次部署编译）
        val meltEngText = meltEng.readText()
            .replace(lowerFour, lowerFour + "  - derive/^[A-Z]{2,3}\$/\\L\$0/\n")
            .lineSequence()
            .filterNot { it.trim().matches(Regex("^-\\s*derive/\\^\\(\\[a-z]\\{(?:[2-9]|10)}\\)/\\\\U\\\$1/\$")) }
            .joinToString("\n") + "\n"
        meltEng.writeText(meltEngText)
        acronymFilter.copyTo(File(root, "lua/cyime_acronym_filter.lua"), overwrite = true)
        // English words the user typed by hand come back as candidates (EnglishWordMemory.kt).
        englishMemory.copyTo(File(root, "lua/cyime_en_memory.lua"), overwrite = true)
        // One complete syllable (an, ai, en) keeps its single characters ahead of initial-letter words.
        singleSyllable.copyTo(File(root, "lua/cyime_single_syllable.lua"), overwrite = true)
        // 时间日期快捷码（sj rq xq dt nl）不再占满第一屏：第一个格式第 2 位，其余在后面 3 个词之后，简拼词照常出。
        shortcutOrder.copyTo(File(root, "lua/cyime_shortcut_order.lua"), overwrite = true)
        val dateLua = File(root, "lua/date_translator.lua")
        val timestampYield = "yield_cand(seg, string.format('%d', current_time))"
        val dateSource = dateLua.readText()
        check(dateSource.split(timestampYield).size == 2) { "Upstream timestamp translator changed" }
        dateLua.writeText(dateSource.replace(timestampYield, """
            if env.engine.context:get_option('_cyime_datetime_off') then return end
            local stamp = Candidate('timestamp', seg.start, seg._end, string.format('%d', current_time), '时间戳')
            stamp.quality = 100
            yield(stamp)
        """.trimIndent().replace("\n", "\n        ")))
        // Unicode 码（雾凇 26 键大写 U 加十六进制，U2603 → ☃）：至少 4 位才出字符，U2、U23 这类不会被空格换成控制符、#；
        // 「再打一位」的 16 个字只列手机字体有的：基本平面（U260 → ☀☁☂☃…）和表情（U1f60 → 😀😁😂…）；
        // 别的 5 位码（U2603 后面的扩展 B 汉字、U62fc 后面的未分配码位）手机上是方框，不列。
        val unicodeLua = File(root, "lua/unicode.lua")
        val unicodeSource = unicodeLua.readText()
        val unicodeMinimum = "if ucodestr and #ucodestr > 1 then"
        val unicodeNext = "if code < 0x10000 then"
        check(unicodeSource.split(unicodeMinimum).size == 2 && unicodeSource.split(unicodeNext).size == 2) {
            "Upstream unicode translator changed"
        }
        unicodeLua.writeText(unicodeSource.replace(unicodeMinimum, "if ucodestr and #ucodestr >= 4 then")
            .replace(unicodeNext, "if code < 0x1000 or (code >= 0x1f00 and code <= 0x1faf) then"))
        val corrector = File(root, "lua/corrector.lua")
        val source = corrector.readText()
        val commentGate = "if env.keep_comment then"
        check(source.split(commentGate).size == 2) { "Upstream corrector comment gate changed" }
        corrector.writeText(source.replace(commentGate,
            "if env.keep_comment or env.engine.context:get_option(\"_cyime_candidate_comments\") then"))
        // 按键延迟（11-26）：这三个上游滤镜平常打拼音时原样放行每个候选，却要每个候选进一趟 Lua。
        // 加上 tags_match：用不上时 Rime 整个跳过滤镜（条件就是各自函数里「原样放行」的那个判断，候选不变）。
        fun gateLuaFilter(name: String, tail: String, gated: String) {
            val lua = File(root, "lua/$name.lua")
            val text = lua.readText()
            check(text.split(tail).size == 2) { "Upstream $name changed" }
            lua.writeText(text.replace(tail, gated))
        }
        gateLuaFilter("autocap_filter", "return autocap_filter", """
            -- CyIME：输入不是大写字母开头（或只有一个字符）时这个滤镜原样放行每个候选，让 Rime 整个跳过它，不进 Lua 循环。
            return { func = autocap_filter, tags_match = function(seg, env)
                local code = env.engine.context.input
                return #code > 1 and code:find("^%u") ~= nil
            end }
        """.trimIndent())
        gateLuaFilter("v_filter", "return v_filter", """
            -- CyIME：只有 v 加一个字符的输入才调整顺序，其余输入让 Rime 整个跳过这个滤镜。
            return { func = v_filter, tags_match = function(seg, env)
                local code = env.engine.context.input
                return #code == 2 and code:find("^v") ~= nil
            end }
        """.trimIndent())
        gateLuaFilter("reduce_english_filter", "return M", """
            -- CyIME：输入不在降频名单里时这个滤镜原样放行，让 Rime 整个跳过它。
            function M.tags_match(seg, env)
                return M.map[env.engine.context.input] == true
            end

            return M
        """.trimIndent())
        // Re-index the pinned English word sources; never lowercase the displayed text.
        // Exact whole-word digits only: no abbreviation/completion collisions with Chinese.
        // Words of the bundled frequency-ordered english.txt, upstream's curated internet/brand list and
        // two-letter capitals are offered in Chinese T9, weighted by frequency rank. Beyond the 3000 most
        // common only words of five letters and more, at weight 1, so they never come before a commoner
        // word on the same keys and short ones (zoo, xi) do not sit among Chinese candidates of short
        // inputs (terminal used to be missing on nine keys).
        val commonEnglish = file("src/main/assets/english.txt").readLines().map { it.trim().lowercase(java.util.Locale.ROOT) }
            .filter { it.isNotEmpty() }.withIndex().filter { it.index < 3000 || it.value.length >= 5 }
            .associate { it.value to maxOf(1, 3000 - it.index) }
        val english = linkedMapOf<String, String>()
        val english14 = linkedMapOf<String, String>()
        val digits = "22233344455566677778889999"
        // 14 keys: letter pairs share a key sent as its capital (qw → Q …); l and m are keys of their own.
        val keys14 = "ABCDEDGGUJJlmBOOQEATUCQZTZ"
        for (source in listOf("en_ext", "en")) {
            File(root, "en_dicts/$source.dict.yaml").useLines { lines ->
                var body = false
                lines.forEach { line ->
                    if (line.trim() == "...") body = true
                    else if (body && !line.startsWith("#")) {
                        val fields = line.split('\t')
                        if (fields.size >= 2 && fields[0].isNotBlank() &&
                            fields[1].length in 2..64 && fields[1].any { it in 'A'..'Z' || it in 'a'..'z' } &&
                            fields[1].all { it.code in 32..126 }) {
                            // Keep literal spelling as well as upstream aliases (Counter-Strike 2 -> CS2).
                            // Punctuation is implicit; literal digits retain their value. Do not lose
                            // an existing word's spelling when its upstream code is an abbreviation.
                            // en_ext is upstream's curated internet/brand list (ChatGPT, Minecraft); from the
                            // full word list keep common words and two-letter capitals (QQ, AI, PC).
                            // The rest of the full list (fuck, shit…: 26 keys type every one of them) at the lowest
                            // weight, from four letters up so short codes stay Chinese; before, 九键/14 键 could not
                            // type them at all.
                            val weight = commonEnglish[fields[0].lowercase(java.util.Locale.ROOT)]
                                ?: fields.getOrNull(2)?.toIntOrNull()?.takeIf { source == "en_ext" && it > 0 }
                                ?: 1000.takeIf { source == "en_ext" || fields[0].matches(Regex("[A-Z]{2}")) }
                                ?: 1.takeIf { fields[0].count { it in 'A'..'Z' || it in 'a'..'z' } >= 4 }
                                ?: return@forEach
                            for (spelling in listOf(fields[1], fields[0]).distinct()) {
                                if (spelling.length !in 2..64 || !spelling.all { it.code in 32..126 }) continue
                                val code = spelling.lowercase(java.util.Locale.ROOT).mapNotNull {
                                    when (it) { in 'a'..'z' -> digits[it - 'a']; in '0'..'9' -> it; else -> null }
                                }.joinToString("")
                                if (code.length < 2) continue
                                val row = fields[0] + "\t" + code + "\t" + weight
                                english.putIfAbsent(fields[0] + "\t" + code, row)
                                // 14 keys have no digit keys in letter mode: letters only.
                                val letters = spelling.lowercase(java.util.Locale.ROOT).filter { it in 'a'..'z' || it in '0'..'9' }
                                if (letters.all { it in 'a'..'z' }) {
                                    val code14 = letters.map { keys14[it - 'a'] }.joinToString("")
                                    english14.putIfAbsent(fields[0] + "\t" + code14, fields[0] + "\t" + code14 + "\t" + weight)
                                }
                            }
                        }
                    }
                }
            }
        }
        // Mixed words' weights on the Chinese dictionary's scale (2026-11-11「都按权重算」: B站, 哆啦A梦, C罗 typed in
        // full sat 6th by a placing rule, off the candidate bar). data/cyime_mixed_word_counts.tsv holds each word's
        // public-corpus counts and the two scale factors; weight = lccc_scale × (LCCC + subs_to_lccc × subtitles), at
        // least 1 like the lowest base.dict entries. Ranking then follows Rime's own weight, no placing rule.
        val mixedWeights: Map<String, Long> = run {
            val lines = mixedWordCounts.readLines()
            fun factor(name: String) = lines.first { it.startsWith("#! $name\t") }.substringAfter('\t').trim().toDouble()
            val scale = factor("lccc_scale")
            val subs = factor("subs_to_lccc")
            lines.filter { it.isNotBlank() && !it.startsWith("#") }.associate { line ->
                val f = line.split('\t')
                f[0] to maxOf(1L, Math.round(scale * (f[1].toLong() + subs * f[2].toLong())))
            }
        }
        check((mixedWeights["B站"] ?: 0) > 1000) { "Mixed word counts missing or rescaled" }
        // Words upstream's cn_en lacks (data/cyime_mixed_words.tsv: text, code as in cn_en.txt, least weight). The
        // public corpora predate them or seldom talk office software (AI漫剧 0 times in LCCC), so a floor as in
        // cyime_domain_terms.tsv keeps them typable; a larger corpus count still wins.
        val extraMixed: List<List<String>> = extraMixedWords.readLines()
            .filter { it.isNotBlank() && !it.startsWith("#") }.map { it.split('\t') }
        check(extraMixed.all { it.size == 3 && it[1].all { c -> c in 'a'..'z' } && it[2].toLong() > 0 }) {
            "Bad row in data/cyime_mixed_words.tsv"
        }
        val mixedFloors = extraMixed.associate { it[0] to it[2].toLong() }
        fun mixedWeight(word: String) = maxOf(mixedWeights[word] ?: 1L, mixedFloors[word] ?: 1L)
        // cn_en.txt's lines, then the words it lacks, as "text<TAB>code".
        fun mixedSourceLines(): List<String> =
            File(root, "en_dicts/cn_en.txt").readLines() + extraMixed.map { it[0] + "\t" + it[1] }
        // Mixed Latin + Chinese words (B站, T恤, A股, 卡拉OK) from upstream's 26-key cn_en table (letters + full pinyin),
        // encoded the same way, so 九键 and 14 键 type them like English words and learn them the same way.
        mixedSourceLines().let { lines ->
            lines.forEach { line ->
                if (line.startsWith("#")) return@forEach
                val fields = line.split('\t')
                if (fields.size < 2 || fields[0].isBlank() || fields[1].length !in 2..64 ||
                    !fields[1].all { it in 'A'..'Z' || it in 'a'..'z' }) return@forEach
                val letters = fields[1].lowercase(java.util.Locale.ROOT)
                val code = letters.map { digits[it - 'a'] }.joinToString("")
                val weight = mixedWeight(fields[0])
                english.putIfAbsent(fields[0] + "\t" + code, fields[0] + "\t" + code + "\t" + weight)
                val code14 = letters.map { keys14[it - 'a'] }.joinToString("")
                english14.putIfAbsent(fields[0] + "\t" + code14, fields[0] + "\t" + code14 + "\t" + weight)
            }
        }
        // 26 keys' mixed words, learned (2026-11-09「打 bzhan 选了 B站 记不住」): upstream reads en_dicts/cn_en.txt as a
        // read-only stabledb, so a pick was never remembered. The same words and codes (both Bzhan and bzhan) become
        // the cyime_cn_en table with a user dictionary, compiled by its own dependency schema like cyime_t9_english;
        // weights from data/cyime_mixed_word_counts.tsv (above); a picked word gains weight like any learned word.
        val cnEnWords = linkedSetOf<String>()
        mixedSourceLines().let { lines ->
            lines.forEach { line ->
                if (line.startsWith("#")) return@forEach
                val fields = line.split('\t')
                if (fields.size < 2 || fields[0].isBlank() || fields[1].length !in 2..64 ||
                    !fields[1].all { it in 'A'..'Z' || it in 'a'..'z' }) return@forEach
                cnEnWords.add(fields[0] + "\t" + fields[1] + "\t" + mixedWeight(fields[0]))
            }
        }
        check(cnEnWords.any { it.startsWith("B站\tbzhan\t") }) { "Upstream cn_en table changed" }
        // Mixed words inside a sentence (2026-11-13 group chat: 「B站上面的视频很好看」「我C盘红了」): the cn_en table
        // matches only on its own, so the sentence maker never had B站 and read bzhan… as 不站…. Its acronym words
        // (capital letters and Chinese: B站, X光片, AD钙奶) also go into the pinyin dictionary with the same weights.
        // Capitals join the syllable after them (B站 = Bzhan, AD钙奶 = ADgai nai), or the one before when they end the
        // word; such a syllable is typed as its lowercase letters, spelled as an abbreviation (rime_ice speller
        // below): input of initials keeps the same syllable graph (bzd, xgp), and B站 against 霸占 for bzhan is
        // decided by weight. librime's stray-initial check counts such a long abbreviation as typed in full.
        val hanReadings = HashMap<Int, MutableSet<String>>()
        run {
            var body = false
            File(root, "cn_dicts/8105.dict.yaml").forEachLine { line ->
                if (line.trim() == "...") { body = true; return@forEachLine }
                val f = line.split('\t')
                if (body && f.size >= 2 && f[0].codePointCount(0, f[0].length) == 1 && f[1].matches(Regex("[a-z]+")))
                    hanReadings.getOrPut(f[0].codePointAt(0)) { linkedSetOf() }.add(f[1])
            }
        }
        fun capitalSyllables(text: String, code: String): String? {
            val points = text.codePoints().toArray()
            // Each character's piece of the code: a capital its own letter, a Chinese character one of its readings.
            fun walk(i: Int, at: Int): List<String>? {
                if (i == points.size) return if (at == code.length) emptyList() else null
                val c = points[i]
                if (c in 'A'.code..'Z'.code) {
                    if (at >= code.length || code[at] != c.toChar().lowercaseChar()) return null
                    return walk(i + 1, at + 1)?.let { listOf(c.toChar().toString()) + it }
                }
                for (s in hanReadings[c].orEmpty())
                    if (code.startsWith(s, at)) walk(i + 1, at + s.length)?.let { return listOf(s) + it }
                return null
            }
            val pieces = walk(0, 0) ?: return null
            val syllables = mutableListOf<String>()
            var capitals = ""
            for (piece in pieces) {
                if (piece[0] in 'A'..'Z') capitals += piece
                else { syllables += capitals + piece; capitals = "" }
            }
            if (capitals.isNotEmpty()) { if (syllables.isEmpty()) syllables += capitals else syllables[syllables.lastIndex] += capitals }
            return syllables.joinToString(" ")
        }
        val sentenceMixedWords = cnEnWords.mapNotNull { row ->
            val (text, code, weight) = row.split('\t')
            // Capitals and Chinese (B站), or an acronym of capitals only (PPT), which no pinyin spells.
            val acronym = text.length >= 2 && text.all { it in 'A'..'Z' }
            if (code != code.lowercase(java.util.Locale.ROOT) || text.none { it in 'A'..'Z' } ||
                (!acronym && text.none { Character.isIdeographic(it.code) })) return@mapNotNull null
            // Only words that start with capitals, each capital at the start of its syllable (B站 = Bzhan, AI漫剧 =
            // AIman ju): nine keys share this dictionary, and such a syllable has no spelling in digits or a digit
            // prefix, so nine-key lookups never reach it. 维生素C (wei sheng suC) or 阿Q精神 (a Qjing shen) would
            // hang under wei/a, and 维C (weiC, nine keys 934C) completes 934: both lengthened every nine-key lookup
            // (table_edges +0.69%). They stay whole words in cyime_cn_en, typed on their own as before.
            capitalSyllables(text, code)?.takeIf { s ->
                s[0] in 'A'..'Z' && s.split(' ').all { syllable -> syllable[0] in 'A'..'Z' || syllable.none { it in 'A'..'Z' } }
            }?.let { "$text\t$it\t$weight" }
        }.distinct()
        check(sentenceMixedWords.any { it.startsWith("B站\tBzhan\t") } && sentenceMixedWords.size > 150) {
            "Mixed words for sentences missing"
        }
        File(root, "cyime_mixed.dict.yaml").writeText(
            "# Generated from bundled rime-ice en_dicts/cn_en.txt; licenses retained alongside sources.\n" +
            "---\nname: cyime_mixed\nversion: \"1\"\nsort: by_weight\n...\n" +
            sentenceMixedWords.joinToString("\n", postfix = "\n"))
        File(root, "cyime_cn_en.dict.yaml").writeText(
            "# Generated from bundled rime-ice en_dicts/cn_en.txt; licenses retained alongside sources.\n" +
            "---\nname: cyime_cn_en\nversion: \"1\"\nsort: by_weight\n...\n" +
            cnEnWords.joinToString("\n", postfix = "\n"))
        File(root, "cyime_cn_en.schema.yaml").writeText(
            "# Internal compilation dependency, not a user-visible input mode.\n" +
            "schema:\n  schema_id: cyime_cn_en\n  name: 中英混合词依赖\n  version: \"1\"\n" +
            "engine:\n  processors: [speller, selector, express_editor]\n  segmentors: [abc_segmentor]\n" +
            "  translators: [table_translator]\n" +
            "speller:\n  alphabet: \"zyxwvutsrqponmlkjihgfedcbaZYXWVUTSRQPONMLKJIHGFEDCBA\"\n  algebra: []\n" +
            "translator:\n  dictionary: cyime_cn_en\n  enable_completion: true\n  enable_sentence: false\n")
        // CyIME Lite: 仅保留 26 键全拼，不生成 T9/14 键/纯英文单词独立方案词库（节省打包体积与部署扫描）

        // Same engine, dictionary and options as Chinese26; only the keyboard arrangement differs.
        // A sentence-final particle (吧, 呗, 呢…, app/data/sentence_final_particles.txt) is penalised as the first
        // word of a composed sentence, and sentences may choose among four single-character homophones per
        // syllable (only one before, so 把地址给我 became 吧地址给我 once 吧 outweighed 把). Patched Poet /
        // ScriptTranslator, see docs/development/chat-base-weights-20261018.md.
        // Measure words (个, 只…, app/data/sentence_measure_words.txt) never start a sentence either (哥你好 → 个你好).
        val particles = (finalParticles.readLines() + measureWords.readLines()).map { it.trim() }
            .filter { it.isNotEmpty() && !it.startsWith("#") }
        check(particles.isNotEmpty()) { "No sentence-final particles in ${finalParticles.name}" }
        // 简/繁 converts to Taiwan everyday forms (台灣, 計畫, 了解): assets/rime_chinese/opencc/cyime_s2tw.json,
        // built by tools/opencc/build_cyime_opencc.py. Upstream's s2t.json gives 臺灣 and was never bundled.
        // 时间, 日期 and 星期 are followed by the current time or date (librime-t9 datetime_filter.h), the same
        // filter as the nine-key and 14-key schemas; before traditionalize so 周六 converts with the rest.
        fun withDatetimeHints(schema: String) = schema.replace("\n    - simplifier@traditionalize",
            "\n    - cyime_datetime\n    - simplifier@traditionalize")
            .also { check(it.split("\n    - cyime_datetime\n").size == 2) { "Upstream traditionalize filter changed" } }
        // 打符号名出符号 (default off, Rime option cyime_symbol_names): 加号 is followed by +, 问号 by ？ and ?.
        // Table assets/rime_chinese/opencc/cyime_symbols.json, shared with the nine-key and 14-key schemas; after
        // the emoji filter so the symbols come right after the word, before traditionalize like datetime.
        fun withSymbolNames(schema: String) = schema.replace("\n    - simplifier@traditionalize",
            "\n    - simplifier@cyime_symbols\n    - simplifier@traditionalize")
            .also { check(it.split("\n    - simplifier@cyime_symbols\n").size == 2) { "Upstream traditionalize filter changed" } } +
            "\ncyime_symbols:\n  option_name: cyime_symbol_names\n  opencc_config: cyime_symbols.json\n  inherit_comment: false\n"
        // 打希腊字母名出希腊字母 (default off, Rime option cyime_greek_letters): xita, pi, alpha put θ Θ, π Π, α Α third,
        // after every reordering filter (acronym, single syllable) so the first two candidates stay; skipped while off.
        fun withGreekLetters(schema: String) = schema.replace("\n    - simplifier@traditionalize",
            "\n    - lua_filter@*cyime_greek_letters\n    - simplifier@traditionalize")
            .also { check(it.split("\n    - lua_filter@*cyime_greek_letters\n").size == 2) { "Upstream traditionalize filter changed" } }
        // 我的短语（user_table）里写的「余」照写的出（余宛如，用户 11-12）：traditionalize 跳过短语，
        // traditionalize_user 用 cyime_s2tw_user.json 转它们（没有词组管着的「余」不改）；别的候选照旧只转一次。
        // Same block in the nine-key and 14-key schemas (assets/rime_chinese); after the other filters wrap traditionalize.
        fun withUserPhraseForms(schema: String): String {
            val block = Regex("(?m)^traditionalize:\\n((?:  .*\\n)+)").find(schema)
                ?: error("Upstream traditionalize block changed")
            check(!block.value.contains("excluded_types")) { "Upstream traditionalize now excludes types" }
            // rime-ice writes the filter with a trailing comment (`- simplifier@traditionalize   # 简繁切换`).
            val filter = Regex("(?m)^    - simplifier@traditionalize(?![\\w_])[^\\n]*\\n")
            check(filter.findAll(schema).count() == 1 && schema.split("\ntraditionalize:\n").size == 2) {
                "Upstream traditionalize filter changed" }
            val tags = block.groupValues[1].lineSequence().firstOrNull { it.startsWith("  tags:") }
            return schema.replace(filter) { it.value + "    - simplifier@traditionalize_user\n" }
                .replace("\ntraditionalize:\n", "\ntraditionalize:\n  excluded_types: [user_table]\n") +
                "\ntraditionalize_user:\n  option_name: traditionalization\n  opencc_config: cyime_s2tw_user.json\n" +
                "  tips: none\n  excluded_types: [simplified]\n" + (tags?.let { "$it\n" } ?: "")
        }
        fun taiwanForms(schema: String) = schema.replace("  opencc_config: s2t.json ", "  opencc_config: cyime_s2tw.json ")
            .also { check(it.contains("  opencc_config: cyime_s2tw.json ")) { "Upstream traditionalize config changed" } }
        val vuRule = "    - derive/^([jqxy])v/\$1u/\n"
        val cnEnStable = "\ncn_en:\n  dictionary: \"\"\n  user_dict: en_dicts/cn_en\n  db_class: stabledb\n"
        val baseSchema = taiwanForms(File(root, "rime_ice.schema.yaml").readText())
            .also { check(it.split(cnEnStable).size == 2) { "Upstream cn_en translator changed" } }
            .replace(cnEnStable, "\ncn_en:\n  dictionary: cyime_cn_en\n  enable_user_dict: true\n")
            // Same footing as a fully typed pinyin word (script translator: initial_quality 1.2 + full coverage 1.0;
            // a table candidate gets neither), so the weight decides between B站 and 霸占 for bzhan (2026-11-11).
            .let { val q = "\n  initial_quality: 0.5\n  comment_format:\n    - xform/^.+\$//\n"
                check(it.split(q).size == 2) { "Upstream cn_en quality changed" }
                it.replace(q, "\n  initial_quality: 2.2\n  comment_format:\n    - xform/^.+\$//\n") }
            .replace("\ntranslator:\n",
            "\ntranslator:\n  enable_correction: true\n  cyime_neighbor_correction: true\n" +
            // chen can also end a phrase as che + abbreviated ne (他在等车呢).
            "  preserve_final_ne: true\n" +
            // A doubled letter typed once where syllables meet (chengong → 成功 second, after the typed 陈宫), shown
            // only when the corrected word is 20 times as common as the typed reading (docs/development/typo-correction-20261021.md).
            "  cyime_doubled_letter_correction: true\n" +
            // Two neighbouring letters typed swapped (lnu → 论) read as one edit; full pinyin only, not double pinyin.
            "  cyime_transposition_correction: true\n" +
            // The swapped pair was only looked for in the last three letters of the input, so a swap typed earlier in
            // a sentence was never read (woxaing..., 22% of swapped clauses right). With this it is looked for in
            // every syllable. 2026-11-17 cloud engine, 6457 real SMS clauses nobody trained on, typed by the finger
            // model: clauses with one swap 19.2% -> 43.6% first choice; alone on 2000 clauses 39 fixed, none broken.
            "  cyime_transposition_anywhere: true\n" +
            // One letter typed too many inside a syllable (zhonng → 中, shhi → 是), only as an extra key press
            // (same key twice or a neighbour); same 20x gate, never first (docs/development/typo-correction-20261021.md).
            "  cyime_extra_letter_correction: true\n" +
            // A word read through an extra letter never joined a sentence ("never first" above), so a key pressed
            // twice inside a sentence was never fixed (woomenquchifan: 0.4% right). With this the reading of the same
            // key pressed twice (not of a neighbour touched with it: dawojia must stay 大我家, not 到家) joins the
            // sentences and leads by t9/slip_correction_margin like any slip; not at the end of the input when the
            // letter is a syllable of its own (dianhuaa is 电话啊: 0.59% of 30772 real clauses end that way).
            // 2026-11-17, the same 6457 clauses: one key twice 0.4% -> 65.9%; all three options together, typed with
            // the finger model's errors 50.3% -> 56.6% first choice (429 fixed, 24 broken), neighbour keys only
            // 70.4% -> 70.7% (35 / 18), typed without error 2 fixed, 5 broken; must-pass 1193: none broken.
            "  cyime_extra_letter_sentences: true\n" +
            // Typed letters that read only with an initial standing alone before the last syllable (zhe'b'zhe'b'g), when
            // neighbour corrections read them in full (zhen'zheng): such an initial weighs as a slip and the corrected
            // sentence comes first; long input is corrected from its start (docs/development/typo-correction-20261021.md).
            "  cyime_stray_initial_correction: true\n" +
            // The final g left off (yianzhuan 已安装, xiwan 希望; 600 of the 1500 most common words end in ng): the
            // letters that end the input on -n are also read as the -ng syllable, as a correction. Such a word is
            // listed among the typed words by weight (0.01 like any correction: yijin 一斤 一进 已经) and leads a typed
            // word only when 2000 times as common, as other corrections do; against a typed sentence see
            // t9/final_g_word_margin below. 2026-11-12 cloud engine, the 600 words with the g left off: first 112 -> 306,
            // first three 115 -> 533, first five 116 -> 580; 3000 correctly typed words ending in -n all kept first.
            "  cyime_final_g_correction: true\n" +
            "  sentence_char_homophones: 4\n  sentence_position_penalty: -2.0\n" +
            "  sentence_position_final_only: [${particles.joinToString(", ")}]\n" +
            // 把/被 open a verb phrase and never end a sentence: shuoshuobei is 说说呗, not 说说被.
            "  sentence_position_initial_only: [把, 被]\n" +
            // CyIME Lite 未打包 t9_ngram.lm 与 cylm 模型，无模型时多算出的 15~31 条候选句会被直接丢弃。
            // 收敛造句宽度为 1，大幅降低单键 CPU 耗时，首选项保持不变。
            "  max_sentences: 1\n  sentence_cutoff_threshold: 100\n" +
            "  sentence_word_homophones: 1\n  sentence_word_max_syllables: 4\n  sentence_other_prefixes: 0\n" +
            "  sentence_near_homophone_margin: 0\n" +
            "  sentence_short_max_sentences: 1\n")
            .also { check(it.contains("\n    - lua_translator@*force_gc")) { "Upstream rime_ice translator list changed" } }
            .lineSequence().filterNot { it.contains("- lua_filter@*long_word_filter") || it.contains("- lua_translator@*force_gc") }
            .flatMap { if (it.contains("- lua_filter@*autocap_filter")) sequenceOf(it, "    - lua_filter@*cyime_shortcut_order", "    - lua_filter@*cyime_acronym_filter",
                "    - lua_filter@*cyime_single_syllable", "    - lua_filter@*cyime_en_memory")
                else sequenceOf(it) }
            .joinToString("\n")
            .replace("  filters:\n", "  filters:\n    - cyime_candidate_policy\n")
            .replace(vuRule, vuRule + "    - fuzz/^([nl])v\$/\$1u/\n" +
                // A mixed word's syllable (B站 = Bzhan, cyime_mixed above) is typed in lowercase.
                "    - abbrev/^(.*[A-Z].*)\$/\\L\$1/\n")
            .also { check(it.split(vuRule).size == 2) { "Upstream v/u spelling rules changed" } }
            .let { withUserPhraseForms(withDatetimeHints(it)) } +
            "\ncyime:\n  candidate_policy: true\n" +
            // CyIME Lite: 不启用依赖 t9_ngram.lm / cylm 的重排与联合解码，仅保留单句与前缀候选。
            "\nt9:\n  sentence_rescore: false\n  joint_decoder: false\n  display_sentences: 1\n  menu_prefixes: 3\n"
        check(baseSchema.contains("cyime_neighbor_correction: true"))
        val fullPinyinSchema = baseSchema
            .replace("  prefix: \"uU\"", "  prefix: \"u'\"")
            // 仅在输入 u 且主动输入分词符 '（u'）时进入拆字模式，与所有 u 开头中英词零冲突
            .replace(
                "    radical_lookup: \"^uU[a-z]+\$\"",
                "    radical_lookup: \"^u'[a-z]*\$\""
            )
            // CyIME Lite: 仅保留必要依赖 cyime_cn_en（以及上游 melt_eng、radical_pinyin），
            // 移除停顿纠错重型正则 prism（cyime_omission / cyime_letter_swap），大幅缩短首次部署编译时间。
            .replace("  dependencies:\n", "  dependencies:\n    - cyime_cn_en\n") +
            "\nfull_pinyin:\n  offer_homophone_tails: true\n" +
            "\ncyime_particle_shortcuts:\n  __include: cyime_particle_shortcuts:/common\n  alphabet: abcdefghijklmnopqrstuvwxyz\n  selected_tail: true\n"
        File(root, "rime_ice.schema.yaml").writeText(fullPinyinSchema)
        // 过滤掉 Android 系统字体无法渲染的 CJK Ext B-I（> U+FFFF）生僻字，避免拆字候选中出现大片空白间隙
        val radicalDictFile = File(root, "radical_pinyin.dict.yaml")
        if (radicalDictFile.isFile) {
            val filteredRadical = radicalDictFile.readLines(Charsets.UTF_8).filter { line ->
                val tab = line.indexOf('\t')
                if (tab <= 0 || line.startsWith("#")) true
                else {
                    val cp = line.codePointAt(0)
                    cp <= 0xFFFF
                }
            }.joinToString("\n") + "\n"
            radicalDictFile.writeText(filteredRadical, Charsets.UTF_8)
        }

        // 用户 11-11（B 站）说打不出的字：8105 里没有，原来只在默认关着的生僻字开关里（读音取 rime-ice 41448）。
        // 直接进主词库，单字权重 1 排在同音字最后，不抢常用字；生僻字表不再重复带它们。雫 8105 只有 xia，补上 na。
        // 槻 榎 塁 原来也在这里，11-20 挪到「日文汉字」（日本的字，他：不该在主词库里）。
        val directRareChars = linkedSetOf("吔\tye", "蚵\tke",
            // 用户 11-19（蛇喰梦子）：can qi sun 都打不出喰，它只在词里（东京喰种）。补上字典里的三个读音。
            "喰\tcan", "喰\tqi", "喰\tsun")
        val directRareTexts = directRareChars.mapTo(HashSet()) { it.substringBefore('\t') }
        // Same IME vocabulary as CyIME-Windows data/rime/cyime_terms.dict.yaml; imported after upstream
        // tables so upstream weights win on duplicates.
        File(root, "cyime_terms.dict.yaml").writeText(
            "# CyIME vocabulary shared with CyIME-Windows.\n---\nname: cyime_terms\nversion: \"2026-10-01\"\nsort: by_weight\n...\n" +
            listOf("浮窗\tfu chuang\t10000", "悬浮工具栏\txuan fu gong ju lan\t5000", "语音上屏\tyu yin shang ping\t5000",
                "自动互联\tzi dong hu lian\t5000", "候选窗\thou xuan chuang\t5000", "候选框\thou xuan kuang\t5000",
                "流式识别\tliu shi shi bie\t5000", "语音转写\tyu yin zhuan xie\t5000", "九宫格输入\tjiu gong ge shu ru\t5000",
                "数字小键盘\tshu zi xiao jian pan\t5000",
                // Key and keyboard names the IME itself uses (2026-10-19: yuyanjian had no 语言键, so 语言见 won).
                "语言键\tyu yan jian\t5000", "换行键\thuan hang jian\t5000", "表情键\tbiao qing jian\t5000",
                "中英键\tzhong ying jian\t5000", "上档键\tshang dang jian\t5000", "大小写键\tda xiao xie jian\t5000",
                "逗号键\tdou hao jian\t5000", "句号键\tju hao jian\t5000", "剪贴板键\tjian tie ban jian\t5000",
                "收起键\tshou qi jian\t5000", "全选键\tquan xuan jian\t5000", "撤销键\tche xiao jian\t5000",
                "拼音键\tpin yin jian\t5000", "手写键\tshou xie jian\t5000", "地球键\tdi qiu jian\t5000",
                "搜索键\tsou suo jian\t5000", "十四键\tshi si jian\t5000", "悬浮键盘\txuan fu jian pan\t5000",
                "单手键盘\tdan shou jian pan\t5000", "键盘高度\tjian pan gao du\t5000",
                "雫\tna\t1", "吔屎\tye shi\t10", "蚵仔煎\tke zai jian\t50").joinToString("\n", postfix = "\n") +
            directRareChars.joinToString("\n", postfix = "\n") { "$it\t1" } +
            // Only words rime-ice lacks: a second copy of an existing entry is just more to look up.
            (domainFloors.keys - domainPresent).joinToString("\n", postfix = "\n") { it + "\t" + domainFloors.getValue(it) })
        // rime-ice reads the adverbial 地 in 慢慢地/默默地 only as de; many people type it as di (manmandi), which
        // matched nothing and gave 慢慢滴. Offer every such entry under di too, at the same weight: a larger
        // (whole 的/地/得 family) weight was tried and pushed 有效地 over 有效的 for the initials yxd.
        val diVariants = listOf("base", "ext").flatMap { name ->
            var body = false
            File(root, "cn_dicts/$name.dict.yaml").readLines().mapNotNull { line ->
                if (line.trim() == "...") body = true
                val fields = line.split('\t')
                if (body && fields.size == 3 && fields[0].length >= 2 && fields[0].endsWith("地") && fields[1].endsWith(" de"))
                    fields[0] + "\t" + fields[1].dropLast(2) + "di\t" + fields[2] else null
            }
        }.distinct()
        check(diVariants.size > 500) { "Adverbial 地 entries not found in rime_ice base/ext" }
        File(root, "cyime_di.dict.yaml").writeText(
            "# Adverbial 地 typed as di (generated from rime_ice base/ext).\n---\nname: cyime_di\nversion: \"2026-10-19\"\nsort: by_weight\n...\n" +
            diVariants.joinToString("\n", postfix = "\n"))
        // Rare characters (user 2026-10-30: 瀺 chan had no candidate). 8105.dict.yaml is only the 通用规范汉字表;
        // upstream's large table 41448.dict.yaml (Unihan kMandarin + zdic readings) ships disabled. Importing all of
        // it cost the nine-key replay +140% dictionary entries per key at the same first candidates, so the
        // characters 8105 lacks go to cyime_rare.txt instead, read by lua/cyime_rare_chars.lua for full-pinyin 26 keys,
        // nine keys (t9_pinyin.schema.yaml), double pinyin and 14 keys (2026-11-02) only while its switch is on (default off; 槻 gui 2026-10-31 too). Only the BMP (URO and Ext A, about 18,000): most Android fonts
        // have no glyphs for Ext B and beyond, which would show as empty boxes. Only readings 8105 already has (drops
        // 黁 nun). The large table itself is no longer bundled: the generated list is about half its size.
        val common = HashSet<String>()
        val commonCodes = HashSet<String>()
        val commonReadings = HashMap<String, MutableSet<String>>()
        var commonBody = false
        File(root, "cn_dicts/8105.dict.yaml").forEachLine { line ->
            if (!commonBody) { commonBody = line.trimEnd() == "..."; return@forEachLine }
            val fields = line.split('\t')
            if (!line.startsWith("#") && fields.size >= 2) {
                common += fields[0]; commonCodes += fields[1]
                commonReadings.getOrPut(fields[0]) { HashSet() } += fields[1]
            }
        }
        // 日文汉字（他 11-20：沢 这种字他从没见过，凭什么打得出来；是日语的字就叫日语的字，词组也一样）：
        // data/cyime_japanese_kanji.txt 里的字和日本人名、地名、作品名不进主词库，挪到 cyime_japanese.txt，
        // 「日文汉字」开着才出（lua/cyime_rare_chars.lua，默认关）。韩国自造的字、粤语字也各自一张表、一个开关。
        fun charList(file: File): Pair<Set<String>, Set<String>> {
            val chars = LinkedHashSet<String>()
            val words = LinkedHashSet<String>()
            file.readLines().map { it.trim() }.filter { it.isNotEmpty() && !it.startsWith("#") }.forEach { line ->
                if (line.startsWith("|")) words += line.drop(1)
                else line.codePoints().forEach { chars += String(Character.toChars(it)) }
            }
            return chars to words
        }
        val (japaneseChars, japaneseWords) = charList(japaneseKanji)
        val koreanSet = charList(koreanChars).first
        val cantoneseSet = charList(cantoneseChars).first
        check(japaneseChars.size > 400 && japaneseWords.isNotEmpty() && koreanSet.isNotEmpty() && cantoneseSet.size > 100) {
            "Character lists in data/ are empty"
        }
        val japaneseRows = mutableListOf<String>()
        for (name in listOf("base", "ext", "tencent", "others")) {
            val dict = File(root, "cn_dicts/$name.dict.yaml")
            var body = false
            val kept = dict.readLines().filter { line ->
                if (!body) { body = line.trim() == "..."; return@filter true }
                val fields = line.split('\t')
                val text = fields[0]
                val japanese = !line.startsWith("#") && fields.size >= 2 &&
                    (text in japaneseWords || text.codePoints().anyMatch { String(Character.toChars(it)) in japaneseChars })
                if (japanese) japaneseRows += text + "\t" + fields[1]
                !japanese
            }
            dict.writeText(kept.joinToString("\n", postfix = "\n"))
        }
        // 主词库里带日本字的词都要在表里（上游改了才会多出来，要人看过再分），表里的词也都要找到。
        val movedWords = japaneseRows.map { it.substringBefore('\t') }.toSet()
        check(movedWords == japaneseWords) {
            "Japanese words in rime-ice changed: not listed ${movedWords - japaneseWords}, not found ${japaneseWords - movedWords}"
        }
        val largeTable = File(root, "cn_dicts/41448.dict.yaml")
        // 常用字的少见读音（他 11-20：开了生僻字还缺不缺字？谜 读 mei，8105 只有 mi）：大字表里有、8105 这个字没有的读音，
        // 跟生僻字开关走（lua 里排在这个读音的生僻字前面，上屏不记次数）。雫 na 已经在 cyime_terms 里。
        var readingsBody = false
        val rareReadings = largeTable.readLines().filter { line ->
            if (!readingsBody) { readingsBody = line.trimEnd() == "..."; return@filter false }
            val fields = line.split('\t')
            !line.startsWith("#") && fields.size == 2 && fields[0] in common && fields[1] in commonCodes &&
                fields[1] !in commonReadings.getValue(fields[0]) && line != "雫\tna"
        }.distinct()
        check(rareReadings.any { it == "谜\tmei" } && rareReadings.size in 300..2000) { "Upstream readings changed: ${rareReadings.size}" }
        File(root, "cyime_rare_readings.txt").writeText(rareReadings.joinToString("\n", postfix = "\n"))
        var largeBody = false
        val rare = largeTable.readLines().filter { line ->
            if (!largeBody) { largeBody = line.trimEnd() == "..."; return@filter false }
            val fields = line.split('\t')
            val text = fields[0]
            !line.startsWith("#") && fields.size == 2 && text.codePointCount(0, text.length) == 1 &&
                text.codePointAt(0) < 0x10000 && Character.isIdeographic(text.codePointAt(0)) && text !in common &&
                text !in directRareTexts &&
                fields[1] in commonCodes
        }
        check(rare.any { it == "瀺\tchan" } && rare.size > 15000) { "Upstream 41448.dict.yaml changed" }
        // Within a reading the large table goes by code point, Ext A (㙴) first; the URO ones (瀺) are the likelier.
        fun writeList(name: String, rows: List<String>) = File(root, name).writeText(
            rows.sortedBy { if (it.codePointAt(0) < 0x4E00) 1 else 0 }.joinToString("\n", postfix = "\n"))
        val (japaneseCharRows, notJapanese) = rare.partition { it.substringBefore('\t') in japaneseChars }
        val (koreanRows, notKorean) = notJapanese.partition { it.substringBefore('\t') in koreanSet }
        val (cantoneseRows, chineseRows) = notKorean.partition { it.substringBefore('\t') in cantoneseSet }
        // 表里的字都要在大字表里找得到（𠮟 是扩展 B，字体多半没有，不收）。
        val found = (japaneseCharRows + koreanRows + cantoneseRows).map { it.substringBefore('\t') }.toSet()
        check(found == (japaneseChars + koreanSet + cantoneseSet).filter { it.codePointAt(0) < 0x10000 }.toSet() &&
            japaneseCharRows.any { it == "沢\tze" }) { "Character lists no longer match 41448.dict.yaml" }
        writeList("cyime_rare.txt", chineseRows)
        // Words keep their order (by reading as in rime-ice) after the characters.
        File(root, "cyime_japanese.txt").writeText((japaneseCharRows.sortedBy { if (it.codePointAt(0) < 0x4E00) 1 else 0 } +
            japaneseRows.distinct()).joinToString("\n", postfix = "\n"))
        writeList("cyime_korean.txt", koreanRows)
        writeList("cyime_cantonese.txt", cantoneseRows)
        largeTable.delete()
        val iceDict = File(root, "rime_ice.dict.yaml")
        val othersImport = "  - cn_dicts/others   # 一些杂项\n"
        check(iceDict.readText().split(othersImport).size == 2) { "Upstream rime_ice import list changed" }
        iceDict.writeText(iceDict.readText().replace(othersImport, othersImport + "  - cyime_terms\n  - cyime_di\n  - cyime_mixed\n"))
        // Minority readings for the joint decoder (t9/reading_table), same rule as tools/ime_lab/reading_table.py:
        // ln(count / count of the text's main reading) when below -1. The word model scores words, not readings,
        // so 的 (also di, as in 目的) took momodi from 默默地. The first imported table wins, as in Rime;
        // tencent has one reading per word and is skipped.
        val firstWeight = HashMap<String, HashMap<String, Double>>()
        val spelled = Regex("[a-z]+( [a-z]+)*")
        Regex("(?m)^  - ([^\\s#]+)").findAll(iceDict.readText().substringAfter("import_tables:").substringBefore("\n..."))
            .map { it.groupValues[1] }.filter { it != "cn_dicts/tencent" }.forEach { name ->
                var body = false
                File(root, "$name.dict.yaml").forEachLine { line ->
                    if (!body) { body = line.trimEnd() == "..."; return@forEachLine }
                    val fields = line.split('\t')
                    if (line.startsWith("#") || fields.size < 2 || !spelled.matches(fields[1])) return@forEachLine
                    firstWeight.getOrPut(fields[0]) { HashMap(2) }
                        .putIfAbsent(fields[1], fields.getOrNull(2)?.trim()?.toDoubleOrNull() ?: 0.0)
                }
            }
        val readings = firstWeight.flatMap { (text, codes) ->
            val top = codes.values.maxOrNull() ?: 0.0
            if (codes.size < 2 || top <= 0) emptyList() else codes.mapNotNull { (code, weight) ->
                val share = kotlin.math.ln(maxOf(weight, 1.0) / top)
                if (share < -1.0) "$text\t$code\t" + String.format(java.util.Locale.ROOT, "%.3f", share) else null
            }
        }.sorted()
        check(readings.any { it.startsWith("的\tdi\t") }) { "Minority reading 的 di not found" }
        File(root, "cyime_readings.txt").writeText(readings.joinToString("\n", postfix = "\n"))
    }
}
tasks.matching { it.name == "preBuild" }.configureEach { dependsOn(prepareChineseDictionaries) }
