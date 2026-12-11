package com.anigooli.player

import org.junit.Assert.assertEquals
import org.junit.Test

class SubtitleParserTest {

    @Test
    fun `parses WebVTT cues with short and long timestamps and strips tags`() {
        val vtt = """
            WEBVTT

            00:01.500 --> 00:04.000 align:start
            <i>Hello</i>, Asta!

            00:01:05.250 --> 00:01:08.000
            Line one
            Line two
        """.trimIndent()

        val cues = SubtitleParser.parse(vtt)
        assertEquals(2, cues.size)
        assertEquals(1_500L, cues[0].startMs)
        assertEquals(4_000L, cues[0].endMs)
        assertEquals("Hello, Asta!", cues[0].text)
        assertEquals(65_250L, cues[1].startMs)
        assertEquals(listOf("Line one\nLine two"), SubtitleParser.activeCueTexts(cues, 66_000L))
    }

    @Test
    fun `parses SRT and ASS dialogue lines`() {
        val srt = """
            1
            00:00:02,000 --> 00:00:05,500
            First SRT line
        """.trimIndent()
        val srtCues = SubtitleParser.parse(srt)
        assertEquals(1, srtCues.size)
        assertEquals("First SRT line", srtCues[0].text)

        val ass = """
            [Events]
            Dialogue: 0,0:00:10.50,0:00:13.00,Default,,0,0,0,,{\an8}Magic Knight\NExam!
        """.trimIndent()
        val assCues = SubtitleParser.parse(ass)
        assertEquals(1, assCues.size)
        assertEquals(10_500L, assCues[0].startMs)
        assertEquals("Magic Knight\nExam!", assCues[0].text)
    }

    @Test
    fun `strips ASS hard-spaces drawing commands and deduplicates overlapping identical cues`() {
        val vttWithAssArtifacts = """
            WEBVTT

            NOTE ignore this metadata block

            00:12:10.000 --> 00:12:18.000
            \h\h\h\h\h— Klein Moretti,\NNighthawks Reference Handbook

            00:12:10.000 --> 00:12:18.000
            \h\h\h\h\h— Klein Moretti,\NNighthawks Reference Handbook

            00:12:20.000 --> 00:12:23.000
            {\p1}m 0 0 l 100 0 100 100{\p0}It&#39;s &quot;clean&quot;&nbsp;now!
        """.trimIndent()

        val cues = SubtitleParser.parse(vttWithAssArtifacts)
        assertEquals(2, cues.size)
        assertEquals("— Klein Moretti,\nNighthawks Reference Handbook", cues[0].text)
        assertEquals("It's \"clean\" now!", cues[1].text)
        assertEquals(
            listOf("— Klein Moretti,\nNighthawks Reference Handbook"),
            SubtitleParser.activeCueTexts(cues, 735_000L),
        )
    }

    @Test
    fun `supports timing offset and additional imported subtitle formats`() {
        val sbv = """
            0:00:05.000,0:00:08.000
            SubViewer line[br]Second line
        """.trimIndent()
        val sbvCues = SubtitleParser.parse(sbv)
        assertEquals(1, sbvCues.size)
        assertEquals("SubViewer line\nSecond line", sbvCues[0].text)
        // Negative offset (-2000ms) makes 5s cue appear at 3s
        assertEquals(listOf("SubViewer line\nSecond line"), SubtitleParser.activeCueTexts(sbvCues, 3_500L, -2_000L))
        // Positive offset (+2000ms) delays 5s cue to 7s
        assertEquals(emptyList<String>(), SubtitleParser.activeCueTexts(sbvCues, 5_500L, 2_000L))
        assertEquals(listOf("SubViewer line\nSecond line"), SubtitleParser.activeCueTexts(sbvCues, 7_500L, 2_000L))

        val ttml = """
            <tt><body><div>
              <p begin="00:00:01.000" end="00:00:03.500">TTML<br/>Cue</p>
            </div></body></tt>
        """.trimIndent()
        val ttmlCues = SubtitleParser.parse(ttml)
        assertEquals(1, ttmlCues.size)
        assertEquals("TTML\nCue", ttmlCues[0].text)

        val microDvd = "{24}{72}Hello|World"
        val mdCues = SubtitleParser.parse(microDvd)
        assertEquals(1, mdCues.size)
        assertEquals("Hello\nWorld", mdCues[0].text)

        val lrc = "[00:02.50]Lyrics cue"
        val lrcCues = SubtitleParser.parse(lrc)
        assertEquals(1, lrcCues.size)
        assertEquals(2_500L, lrcCues[0].startMs)

        val utf8Bom = byteArrayOf(0xEF.toByte(), 0xBB.toByte(), 0xBF.toByte()) + "Hello".toByteArray(Charsets.UTF_8)
        assertEquals("Hello", SubtitleParser.decodeSubtitleBytes(utf8Bom))
    }
}
