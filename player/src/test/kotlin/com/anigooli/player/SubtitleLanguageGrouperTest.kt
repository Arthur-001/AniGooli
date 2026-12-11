package com.anigooli.player

import com.anigooli.streaming.SubtitleTrack
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class SubtitleLanguageGrouperTest {

    private fun track(
        label: String,
        lang: String = "",
        source: String = "Miruro • Sub",
        isLocal: Boolean = false,
        id: String = label + lang,
    ) = SubtitleTrack(
        url = "https://example.com/${id.hashCode()}.vtt",
        label = label,
        language = lang,
        sourceName = source,
        isLocal = isLocal,
    )

    @Test
    fun normalizesAllEnglishVariants() {
        val variants = listOf(
            track("Eng", "en"),
            track("ENG", "en"),
            track("(Eng)", ""),
            track("(ENG)", ""),
            track("[ENG]", ""),
            track("(Eng) (2)", ""),
            track("[EN] Crunchyroll", ""),
            track("English", "en"),
            track("english", "eng"),
            track("English (2)", "en"),
            track("English 2 (2)", "en"),
            track("English (- (Crunchyroll)) (2)", "en"),
            track("English (Forced MTBB, Forced)", "en"),
            track("Middle English (English Honorific, MTBB)", "mi"),
            track("English / Forced", "en-US"),
        )
        for (t in variants) {
            assertEquals(
                "Expected English for label='${t.label}' lang='${t.language}'",
                SubtitleLanguageGrouper.ENGLISH,
                SubtitleLanguageGrouper.canonicalLanguage(t),
            )
        }
        val groups = SubtitleLanguageGrouper.groupTracks(variants)
        assertEquals(1, groups.size)
        assertEquals(SubtitleLanguageGrouper.ENGLISH, groups.first().languageName)
        assertEquals(variants.size, groups.first().tracks.size)
    }

    @Test
    fun normalizesAllChineseVariants() {
        val variants = listOf(
            track("Chinese (- China)", "ch"),
            track("Chinese (- Hong Kong)", "ch"),
            track("Chinese (Simplified)", "ch"),
            track("Chinese (Traditional)", "ch"),
            track("Chinese (China, 中文 简体 - Chinese Simplified)", "ch"),
            track("Chinese (Hong Kong SAR China, 中文 繁體 - Chinese Traditional, Hong Kong)", "ch"),
            track("Chinese (中文（简体） Netflix)", "ch"),
            track("Chinese (中文（繁體）| 繁化姬 Netflix)", "ch"),
            track("中文（简体）", "zh-hans"),
            track("中文（繁体）", "zh-hant"),
            track("Chinese", "chi"),
        )
        for (t in variants) {
            assertEquals(
                "Expected Chinese for label='${t.label}' lang='${t.language}'",
                "Chinese",
                SubtitleLanguageGrouper.canonicalLanguage(t),
            )
        }
        val groups = SubtitleLanguageGrouper.groupTracks(variants)
        assertEquals(1, groups.size)
        assertEquals("Chinese", groups.first().languageName)
        assertEquals(variants.size, groups.first().tracks.size)
    }

    @Test
    fun handlesBogusUpstreamTwoLetterCodesFromRealMiruroResponses() {
        val expectations = listOf(
            track("Polish (Polski Polish Fansub Frixy Subs)", "po") to "Polish",
            track("Polish", "po") to "Polish",
            track("Portuguese (- Portuguese(Brazil)) (2)", "po") to "Portuguese",
            track("Portuguese (- Português (Brasil)) (2)", "po") to "Portuguese",
            track("Portuguese (Brazil, Crunchyroll)", "po") to "Portuguese",
            track("Bahasa Indonesia", "ba") to "Indonesian",
            track("Bahasa Indonesia", "id") to "Indonesian",
            track("Indonesian (Indonesia, Bahasa Indonesia - Indonesian)", "in") to "Indonesian",
            track("Bahasa Melayu", "ba") to "Malay",
            track("Malay (Bahasa Melayu Malay, Netflix)", "ma") to "Malay",
            track("Filipino (Philippines, Filipino - Filipino)", "fi") to "Filipino",
            track("Pilipino (Filipino) [Netflix", "pi") to "Filipino",
            track("Default", "fil") to "Filipino",
            track("Tieng Viet", "ti") to "Vietnamese",
            track("Tiếng Việt", "vi") to "Vietnamese",
            track("ภาษาไทย", "th") to "Thai",
            track("Thai (Thailand, ไทย - Thai)", "th") to "Thai",
            track("Spanish (- Espanol(Espana)) (2)", "sp") to "Spanish",
            track("Spanish (- Español (LA)) (2)", "sp") to "Spanish",
            track("German (- Deutsch) (2)", "ge") to "German",
            track("French (- Francais(France)) (2)", "fr") to "French",
            track("Italian (- Italiano) (2)", "it") to "Italian",
            track("Arabic (العربية Saudi Arabia, Crunchyroll)", "ar") to "Arabic",
            track("Japanese (日本語 Japanese, Netflix, SDH)", "ja") to "Japanese",
            track("Korean (South Korea, 한국어 - Korean)", "ko") to "Korean",
            track("Hindi (India, हिन्दी - Hindi, Forced)", "hi") to "Hindi",
            track("Tamil (India, தமிழ் - Tamil, Forced)", "ta") to "Tamil",
            track("Telugu (India, తెలుగు - Telugu, Forced)", "te") to "Telugu",
            track("Turkish", "tu") to "Turkish",
            track("Russian (Русский Russia, Crunchyroll)", "ru") to "Russian",
            track("Subtitles", "su") to SubtitleLanguageGrouper.OTHER,
            track("Subtitles 2", "su") to SubtitleLanguageGrouper.OTHER,
            track("Subtitles 3", "su") to SubtitleLanguageGrouper.OTHER,
        )
        for ((t, expected) in expectations) {
            assertEquals(
                "Mismatch for label='${t.label}' lang='${t.language}'",
                expected,
                SubtitleLanguageGrouper.canonicalLanguage(t),
            )
        }
    }

    @Test
    fun ordersLocalFirstThenEnglishThenAlphabeticalThenOther() {
        val mixed = listOf(
            track("Spanish (- Espanol)", "sp"),
            track("Subtitles 2", "su"),
            track("Vietnamese", "vi"),
            track("Arabic", "ar"),
            track("ENG", "en"),
            track("Chinese (- Hong Kong)", "ch"),
            track("Japanese", "ja"),
            track("Portuguese (Brazil)", "po"),
            track("CustomImport.srt", "", source = "Imported", isLocal = true),
            track("English (2)", "en"),
            track("French", "fr"),
        )
        val groups = SubtitleLanguageGrouper.groupTracks(mixed)
        assertEquals(
            listOf(
                SubtitleLanguageGrouper.LOCAL,
                SubtitleLanguageGrouper.ENGLISH,
                "Arabic",
                "Chinese",
                "French",
                "Japanese",
                "Portuguese",
                "Spanish",
                "Vietnamese",
                SubtitleLanguageGrouper.OTHER,
            ),
            groups.map { it.languageName },
        )
        assertTrue(groups.first().isLocalGroup)
        assertEquals(2, groups[1].tracks.size)
    }

    @Test
    fun searchFiltersByCanonicalLanguageRawLabelAndSourceName() {
        val tracks = listOf(
            track("中文（简体）", "zh-hans", source = "Miruro • Sub"),
            track("English (Netflix)", "en", source = "Miruro • Sub"),
            track("English (Crunchyroll)", "en", source = "HiAnime • Sub"),
            track("Portuguese (- Portuguese(Brazil))", "po", source = "Miruro • Sub"),
        )

        val byCanonical = SubtitleLanguageGrouper.groupTracks(tracks, query = "chin")
        assertEquals(listOf("Chinese"), byCanonical.map { it.languageName })
        assertEquals(1, byCanonical.first().tracks.size)

        val byLabel = SubtitleLanguageGrouper.groupTracks(tracks, query = "netflix")
        assertEquals(listOf("English"), byLabel.map { it.languageName })
        assertEquals("English (Netflix)", byLabel.first().tracks.first().label)

        val bySource = SubtitleLanguageGrouper.groupTracks(tracks, query = "hianime")
        assertEquals(listOf("English"), bySource.map { it.languageName })
        assertEquals("English (Crunchyroll)", bySource.first().tracks.first().label)

        val byRegion = SubtitleLanguageGrouper.groupTracks(tracks, query = "brazil")
        assertEquals(listOf("Portuguese"), byRegion.map { it.languageName })

        val noMatch = SubtitleLanguageGrouper.groupTracks(tracks, query = "klingon")
        assertTrue(noMatch.isEmpty())
    }
}
