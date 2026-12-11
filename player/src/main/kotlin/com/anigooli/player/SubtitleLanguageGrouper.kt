package com.anigooli.player

import com.anigooli.streaming.SubtitleTrack
import java.text.Normalizer
import java.util.Locale

/**
 * A language group of subtitle tracks shown as a collapsible section in the subtitle picker.
 */
data class SubtitleLanguageGroup(
    /** Canonical display name of the language (e.g. "English", "Chinese", "Other", or "Local / Imported"). */
    val languageName: String,
    /** Tracks belonging to this language group, preserving source order. */
    val tracks: List<SubtitleTrack>,
    /** True when this group holds user-imported or locally downloaded subtitles. */
    val isLocalGroup: Boolean = false,
)

/**
 * Normalizes messy upstream subtitle labels and codes (e.g. `ENG`, `(Eng)`, `English (2)`,
 * `Chinese (- China)`, `Chinese (- Hong Kong)`, `Portuguese (- Portuguese(Brazil)) (2)`,
 * `Bahasa Indonesia`, `中文（简体）`, `ภาษาไทย`, `Tiếng Việt`) into canonical language names,
 * groups them cleanly with **English always first** and all other languages in alphabetical order
 * (with unrecognized/generic labels placed under **Other** at the bottom), and supports search filtering.
 */
@Suppress("TooManyFunctions", "StringLiteralDuplication")
object SubtitleLanguageGrouper {
    /** Canonical name for English (always sorted first among external languages). */
    const val ENGLISH = "English"

    /** Fallback group name for generic or unrecognized subtitle labels (always sorted last). */
    const val OTHER = "Other"

    /** Dedicated top group for locally imported or downloaded subtitle files. */
    const val LOCAL = "Local / Imported"

    private const val MIN_ISO_CODE_LEN = 2
    private const val THREE_LETTER_CODE_LEN = 3
    private const val MIN_WORD_SCAN_LEN = 4
    private const val BUCKET_ENGLISH = 0
    private const val BUCKET_ALPHA = 1
    private const val BUCKET_OTHER = 2

    private val combiningMarksRegex = Regex("\\p{InCombiningDiacriticalMarks}+")
    private val genericPlaceholderRegex = Regex(
        "^(?:subtitles?|subs?|tracks?|captions?|cc|unknown|none|undefined|auto|forced|signs?(?:\\s*&\\s*songs?)?)" +
            "(?:\\s*[#\\-:]?\\s*\\d+)?$",
        RegexOption.IGNORE_CASE,
    )
    private val defaultPlaceholderRegex = Regex("^default(?:\\s*\\d+)?$", RegexOption.IGNORE_CASE)
    private val leadingWrapperRegex = Regex("""^[\(\[\{\"'\s\-_/|:]+""")
    private val trailingWrapperRegex = Regex("""[\)\]\}\"'\s\-_/|:]+$""")
    private val headSplitRegex = Regex("""[\(\)\[\]\{\}（）【】\-–—/,|:]""")
    private val trailingNumberRegex = Regex("""\s+\d+$""")
    private val multiSpaceRegex = Regex("""\s+""")
    private val nonWordLatinRegex = Regex("""[^a-z0-9\s]+""")
    private val leadingTagCodeRegex = Regex("""^[\(\[]\s*([A-Za-z]{2,3}(?:[-_][A-Za-z]{2,4})?)\s*[\)\]]""")

    private val canonicalAliases: Map<String, String> = buildMap {
        fun add(canonical: String, vararg aliases: String) {
            put(canonical.lowercase(Locale.ROOT), canonical)
            for (alias in aliases) {
                put(normalizeAsciiKey(alias), canonical)
            }
        }

        add(
            ENGLISH,
            "en", "eng", "en us", "en gb", "en au", "en ca",
            "middle english", "american english", "british english", "us english", "uk english",
        )
        add("Arabic", "ar", "ara", "arb", "العربية", "عربي")
        add("Bengali", "bn", "ben", "bangla", "বাংলা")
        add("Bulgarian", "bg", "bul", "български")
        add("Burmese", "my", "mya", "bur", "myanmar", "မြန်မာ")
        add("Catalan", "ca", "cat", "catala")
        add(
            "Chinese",
            "zh", "zho", "chi", "cn", "chs", "cht",
            "zh cn", "zh tw", "zh hk", "zh sg", "zh hans", "zh hant",
            "mandarin", "cantonese", "simplified chinese", "traditional chinese",
            "中文", "汉语", "漢語", "繁體中文", "简体中文", "國語", "国语", "华语", "華語",
        )
        add("Croatian", "hr", "hrv", "hrvatski")
        add("Czech", "cs", "ces", "cze", "cestina")
        add("Danish", "da", "dan", "dansk")
        add("Dutch", "nl", "nld", "dut", "nederlands", "flemish")
        add("Estonian", "et", "est", "eesti")
        add("Filipino", "fil", "tl", "tgl", "pilipino", "tagalog")
        add("Finnish", "fi", "fin", "suomi")
        add("French", "fr", "fra", "fre", "francais")
        add("German", "de", "deu", "ger", "deutsch")
        add("Greek", "el", "ell", "gre", "ελληνικα", "ελληνικά")
        add("Hebrew", "he", "heb", "iw", "עברית")
        add("Hindi", "hi", "hin", "हिन्दी", "हिंदी")
        add("Hungarian", "hu", "hun", "magyar")
        add("Indonesian", "id", "ind", "in", "bahasa indonesia", "indo")
        add("Italian", "it", "ita", "italiano", "italiana")
        add("Japanese", "ja", "jpn", "jp", "jap", "日本語", "nihongo")
        add("Kazakh", "kk", "kaz", "қазақша")
        add("Khmer", "km", "khm", "cambodian", "ខ្មែរ")
        add("Korean", "ko", "kor", "kr", "한국어", "조선말")
        add("Latvian", "lv", "lav", "latviesu")
        add("Lithuanian", "lt", "lit", "lietuviu")
        add("Malay", "ms", "msa", "may", "bahasa melayu", "melayu")
        add("Norwegian", "no", "nor", "nb", "nob", "nn", "nno", "norsk", "bokmal", "nynorsk")
        add("Persian", "fa", "fas", "per", "farsi", "فارسی")
        add("Polish", "pl", "pol", "polski")
        add(
            "Portuguese",
            "pt", "por", "pt br", "pt pt", "portugues",
            "brazilian portuguese", "brazilian", "portugues brasil",
        )
        add("Romanian", "ro", "ron", "rum", "romana")
        add("Russian", "ru", "rus", "русский")
        add("Serbian", "sr", "srp", "srpski", "српски")
        add("Slovak", "sk", "slk", "slo", "slovencina")
        add("Slovenian", "sl", "slv", "slovene", "slovenscina")
        add(
            "Spanish",
            "es", "spa", "es la", "es es", "es 419", "es mx",
            "espanol", "castellano", "castilian", "latin american spanish",
        )
        add("Swedish", "sv", "swe", "svenska")
        add("Tamil", "ta", "tam", "தமிழ்")
        add("Telugu", "te", "tel", "తెలుగు")
        add("Thai", "th", "tha", "ไทย", "ภาษาไทย")
        add("Turkish", "tr", "tur", "turkce")
        add("Ukrainian", "uk", "ukr", "українська")
        add("Urdu", "ur", "urd", "اردو")
        add("Uzbek", "uz", "uzb", "ozbek")
        add("Vietnamese", "vi", "vie", "vn", "tieng viet")
    }

    /** Native-script substrings that unambiguously identify a language anywhere in a label. */
    private val nativeScriptMatches: List<Pair<String, String>> = listOf(
        "中文" to "Chinese",
        "繁體" to "Chinese",
        "简体" to "Chinese",
        "汉语" to "Chinese",
        "漢語" to "Chinese",
        "日本語" to "Japanese",
        "한국어" to "Korean",
        "ภาษาไทย" to "Thai",
        "ไทย" to "Thai",
        "العربية" to "Arabic",
        "عربي" to "Arabic",
        "Русский" to "Russian",
        "русский" to "Russian",
        "Українська" to "Ukrainian",
        "हिन्दी" to "Hindi",
        "हिंदी" to "Hindi",
        "বাংলা" to "Bengali",
        "தமிழ்" to "Tamil",
        "తెలుగు" to "Telugu",
        "فارسی" to "Persian",
        "اردو" to "Urdu",
        "עברית" to "Hebrew",
        "Ελληνικά" to "Greek",
        "Български" to "Bulgarian",
    )

    /** Longer (4+ char) ASCII names safe to scan as standalone word tokens inside messy labels. */
    private val wordScanAliases: Map<String, String> = canonicalAliases
        .filterKeys { key -> key.length >= MIN_WORD_SCAN_LEN && key.all { it in 'a'..'z' || it == ' ' } }

    /**
     * Groups [tracks] into sorted [SubtitleLanguageGroup]s, optionally filtering by [query]
     * against canonical language name, raw track label, or source name.
     */
    fun groupTracks(
        tracks: List<SubtitleTrack>,
        query: String = "",
    ): List<SubtitleLanguageGroup> {
        val needle = normalizeAsciiKey(query)
        val localTracks = ArrayList<SubtitleTrack>()
        val externalGroups = LinkedHashMap<String, MutableList<SubtitleTrack>>()

        for (track in tracks) {
            val langName = if (track.isLocal) LOCAL else canonicalLanguage(track)
            if (needle.isNotEmpty() && !matchesQuery(track, langName, needle)) {
                continue
            }
            if (track.isLocal) {
                localTracks.add(track)
            } else {
                externalGroups.getOrPut(langName) { ArrayList() }.add(track)
            }
        }

        val sortedExternal = externalGroups.entries
            .sortedWith(
                compareBy<Map.Entry<String, MutableList<SubtitleTrack>>>(
                    { groupSortBucket(it.key) },
                    { it.key.lowercase(Locale.ROOT) },
                ),
            )
            .map { (lang, list) ->
                SubtitleLanguageGroup(
                    languageName = lang,
                    tracks = list,
                    isLocalGroup = false,
                )
            }

        return buildList {
            if (localTracks.isNotEmpty()) {
                add(
                    SubtitleLanguageGroup(
                        languageName = LOCAL,
                        tracks = localTracks,
                        isLocalGroup = true,
                    ),
                )
            }
            addAll(sortedExternal)
        }
    }

    /** Resolves the canonical display language name for [track]. */
    fun canonicalLanguage(track: SubtitleTrack): String = canonicalLanguage(track.label, track.language)

    /**
     * Resolves a canonical display language name from raw [label] and optional [languageCode].
     * Always checks [label] before [languageCode] because upstream providers frequently set
     * bogus 2-letter prefixes (e.g. `lang="po"` for both Polish and Portuguese, `lang="ba"` for
     * Bahasa Indonesia/Melayu, `lang="fi"` for Filipino, `lang="su"` for "Subtitles 2").
     */
    @Suppress("ReturnCount")
    fun canonicalLanguage(label: String, languageCode: String = ""): String {
        val rawLabel = label.trim()
        val rawCode = languageCode.trim()

        if (rawLabel.isNotEmpty()) {
            // 1. Check generic placeholder ("Subtitles 2", "Track 1", etc.)
            if (genericPlaceholderRegex.matches(rawLabel)) {
                val bogusPrefix = rawLabel.take(MIN_ISO_CODE_LEN).lowercase(Locale.ROOT)
                val safeCode = rawCode.takeIf {
                    it.length >= THREE_LETTER_CODE_LEN || !it.equals(bogusPrefix, ignoreCase = true)
                }
                return safeCode?.let(::resolveLanguageCode) ?: OTHER
            }

            // 2. Check "Default" placeholder — allow falling back to language code (e.g. Default | lang="fil")
            if (defaultPlaceholderRegex.matches(rawLabel)) {
                return resolveLanguageCode(rawCode) ?: OTHER
            }

            // 3. Resolve directly from label (stripped wrappers, head token, native script, word scan)
            resolveFromLabel(rawLabel)?.let { return it }
        }

        // 4. Fallback to language code
        if (rawCode.isNotEmpty()) {
            resolveLanguageCode(rawCode)?.let { return it }
        }

        return OTHER
    }

    @Suppress("ReturnCount", "CyclomaticComplexMethod")
    private fun resolveFromLabel(rawLabel: String): String? {
        // Check explicit leading language tag like "[EN] Crunchyroll", "(zh-CN) Fansub", "(Eng) (2)"
        leadingTagCodeRegex.find(rawLabel)?.groupValues?.getOrNull(1)?.let { tag ->
            resolveLanguageCode(tag)?.let { return it }
        }

        // Unwrap enclosing punctuation like "(Eng)", "[ENG]", "- English -"
        val unwrapped = rawLabel
            .replace(leadingWrapperRegex, "")
            .replace(trailingWrapperRegex, "")
            .trim()
        if (unwrapped.isEmpty()) return null

        // Direct exact match on full unwrapped label
        lookupAlias(unwrapped)?.let { return it }

        // Extract head before modifiers: "Chinese (- China)" -> "Chinese", "English (2)" -> "English"
        val headRaw = headSplitRegex.split(unwrapped, limit = MIN_ISO_CODE_LEN).firstOrNull().orEmpty().trim()
        val headNoNum = headRaw.replace(trailingNumberRegex, "").trim()
        if (headNoNum.isNotEmpty()) {
            lookupAlias(headNoNum)?.let { return it }
            // Check 2-word and 1-word prefixes (e.g. "Middle English", "Bahasa Indonesia", "Tieng Viet")
            val words = normalizeAsciiKey(headNoNum).split(' ').filter { it.isNotEmpty() }
            if (words.size >= MIN_ISO_CODE_LEN) {
                canonicalAliases["${words[0]} ${words[1]}"]?.let { return it }
            }
            if (words.isNotEmpty()) {
                canonicalAliases[words[0]]?.let { return it }
            }
        }

        // Check unambiguous native scripts anywhere in label (e.g. "中文（简体）", "日本語")
        for ((scriptToken, canonical) in nativeScriptMatches) {
            if (unwrapped.contains(scriptToken)) return canonical
        }

        // Scan words inside messy labels like "[Crunchyroll] English" or "Fansub (Eng)"
        val asciiTokens = normalizeAsciiKey(unwrapped)
            .replace(nonWordLatinRegex, " ")
            .trim()
            .split(multiSpaceRegex)
            .filter { it.isNotEmpty() }

        // Check bigrams first ("bahasa indonesia", "bahasa melayu", "tieng viet", "middle english")
        for (i in 0 until asciiTokens.size - 1) {
            val bigram = "${asciiTokens[i]} ${asciiTokens[i + 1]}"
            wordScanAliases[bigram]?.let { return it }
        }
        // Check full language names (4+ chars)
        for (token in asciiTokens) {
            wordScanAliases[token]?.let { return it }
        }
        // Check short 3-letter codes like "eng", "jpn", "spa", "fre", "ger", "ara", "chi", "kor"
        for (token in asciiTokens) {
            if (token.length == THREE_LETTER_CODE_LEN) {
                canonicalAliases[token]?.let { return it }
            }
        }

        return null
    }

    @Suppress("ReturnCount")
    private fun resolveLanguageCode(rawCode: String): String? {
        val cleaned = rawCode.trim()
        if (cleaned.isEmpty()) return null

        val normalized = normalizeAsciiKey(cleaned.replace('_', ' ').replace('-', ' '))
        canonicalAliases[normalized]?.let { return it }

        val primarySubtag = cleaned.substringBefore('-').substringBefore('_').lowercase(Locale.ROOT)
        canonicalAliases[primarySubtag]?.let { return it }

        // Last resort: Java Locale for rare valid ISO 639 codes (e.g. "is" -> Icelandic, "ka" -> Georgian)
        if (primarySubtag.length in MIN_ISO_CODE_LEN..THREE_LETTER_CODE_LEN && primarySubtag.all { it in 'a'..'z' }) {
            val locale = Locale.forLanguageTag(cleaned.replace('_', '-'))
            val display = locale.getDisplayLanguage(Locale.ENGLISH).trim()
            if (display.isNotEmpty() && !display.equals(primarySubtag, ignoreCase = true) &&
                !display.equals("und", ignoreCase = true) && !display.equals("unknown", ignoreCase = true)
            ) {
                return display.replaceFirstChar { it.titlecase(Locale.ENGLISH) }
            }
        }
        return null
    }

    @Suppress("ReturnCount")
    private fun lookupAlias(text: String): String? {
        val trimmed = text.trim()
        canonicalAliases[trimmed]?.let { return it }
        val normalized = normalizeAsciiKey(trimmed)
        if (normalized.isEmpty()) return null
        return canonicalAliases[normalized]
    }

    private fun normalizeAsciiKey(input: String): String {
        val decomposed = Normalizer.normalize(input, Normalizer.Form.NFD)
        val noMarks = combiningMarksRegex.replace(decomposed, "")
        return noMarks
            .lowercase(Locale.ROOT)
            .replace('-', ' ')
            .replace('_', ' ')
            .replace(multiSpaceRegex, " ")
            .trim()
    }

    private fun groupSortBucket(languageName: String): Int = when (languageName) {
        ENGLISH -> BUCKET_ENGLISH
        OTHER -> BUCKET_OTHER
        else -> BUCKET_ALPHA
    }

    private fun matchesQuery(
        track: SubtitleTrack,
        canonicalLang: String,
        normalizedNeedle: String,
    ): Boolean {
        return normalizeAsciiKey(canonicalLang).contains(normalizedNeedle) ||
            normalizeAsciiKey(track.label).contains(normalizedNeedle) ||
            normalizeAsciiKey(track.sourceName).contains(normalizedNeedle)
    }
}
