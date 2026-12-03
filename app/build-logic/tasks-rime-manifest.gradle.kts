import java.security.MessageDigest

val manifestOutput = layout.buildDirectory.dir("generated/rime-manifest")
val roots = listOf(
    "rime_ice" to layout.buildDirectory.dir("generated/chinese-assets/rime_ice").get().asFile,
    "rime_chinese" to file("src/main/assets/rime_chinese"),
)
val prepareRimeManifest by tasks.registering {
    dependsOn("prepareChineseDictionaries")
    inputs.files(roots.map { it.second })
    outputs.dir(manifestOutput)
    doLast {
        val entries = sortedMapOf<String, String>()
        for ((assetRoot, root) in roots) root.walkTopDown().filter { it.isFile }.forEach { source ->
            val relative = source.relativeTo(root).invariantSeparatorsPath
            if (assetRoot == "rime_chinese" && (relative == "t9_sentence.onnx" ||
                relative == "t9_sentence.vocab" ||
                relative.startsWith("t9_pinyin") ||
                relative.startsWith("pinyin_14jian") ||
                relative.startsWith("double_pinyin") ||
                relative.startsWith("cyime_t9_") ||
                relative.startsWith("cyime_k14_") ||
                relative.startsWith("cyime_cangjie") ||
                relative.startsWith("cyime_quick") ||
                relative.startsWith("cyime_zhuyin") ||
                relative.startsWith("cyime_aux_") ||
                relative.startsWith("stroke") ||
                relative.startsWith("cyime_english") ||
                relative.startsWith("lua/cyime_stroke_") ||
                relative.startsWith("lua/cyime_zhuyin_") ||
                relative == "lua/cyime_english_words.lua")) return@forEach
            if (relative.endsWith(".md") || relative.startsWith("LICENSE") || relative.endsWith(".custom.yaml")) return@forEach
            if (assetRoot == "rime_ice" && relative in setOf("pinyin_qwjrtk.schema.yaml", "pinyin_cyletix10.schema.yaml", "pinyin_colemak.schema.yaml", "pinyin_typewise.schema.yaml")) return@forEach
            val target = relative
            val digest = MessageDigest.getInstance("SHA-256")
            source.inputStream().use { input ->
                val buffer = ByteArray(65536)
                while (true) { val n = input.read(buffer); if (n < 0) break; digest.update(buffer, 0, n) }
            }
            val hash = digest.digest().joinToString("") { "%02x".format(it) }
            entries[target] = "$hash\t${source.length()}\t$assetRoot/$relative\t$target"
        }
        val output = manifestOutput.get().asFile.apply { mkdirs() }
        File(output, "rime-bundled-manifest.tsv").writeText(entries.values.joinToString("\n", postfix = "\n"))
    }
}
tasks.matching { it.name == "preBuild" }.configureEach { dependsOn(prepareRimeManifest) }
