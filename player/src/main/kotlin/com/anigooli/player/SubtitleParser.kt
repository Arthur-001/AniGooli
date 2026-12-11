package com.anigooli.player

import java.nio.ByteBuffer
import java.nio.charset.Charset
import java.nio.charset.CodingErrorAction

private const val SECONDS_PER_HOUR = 3600L
private const val SECONDS_PER_MINUTE = 60L
private const val MS_PER_SECOND = 1000L
private const val MILLIS_PAD_WIDTH = 3
private const val CUE_SCAN_BACK_LIMIT_MS = 120_000L
private const val DEDUP_MERGE_GAP_MS = 80L
private const val MICRODVD_DEFAULT_FPS = 23.976
private const val LRC_DEFAULT_DURATION_MS = 4_000L
private const val UTF8_BOM_0 = 0xEF.toByte()
private const val UTF8_BOM_1 = 0xBB.toByte()
private const val UTF8_BOM_2 = 0xBF.toByte()
private const val UTF16_FE = 0xFE.toByte()
private const val UTF16_FF = 0xFF.toByte()
private const val UTF8_BOM_LEN = 3
private const val UTF16_BOM_LEN = 2

/** A single timed subtitle cue with [startMs]..[endMs] in milliseconds and plain [text]. */
data class SubtitleCue(
    /** Cue start timestamp in milliseconds. */
    val startMs: Long,
    /** Cue end timestamp in milliseconds. */
    val endMs: Long,
    /** Normalized display text for this cue. */
    val text: String,
)

/**
 * Multi-format parser for WebVTT (`.vtt`), SubRip (`.srt`), ASS/SSA (`.ass`/`.ssa`),
 * SubViewer (`.sbv`/`.sub`), MicroDVD (`.sub`), TTML/DFXP (`.ttml`/`.xml`), and LRC (`.lrc`)
 * subtitles, with ASS escape/drawing cleanup, duplicate-cue deduplication, and live sync offset.
 */
@Suppress("TooManyFunctions")
object SubtitleParser {

    private val timingLineRegex = Regex(
        """(\d{1,2}:)?(\d{1,2}):(\d{2})[.,](\d{2,3})\s*-->\s*(\d{1,2}:)?(\d{1,2}):(\d{2})[.,](\d{2,3})""",
    )
    private val assDialogueRegex = Regex(
        """^Dialogue:\s*\d+,(\d+):(\d{2}):(\d{2})[.:](\d{1,3}),(\d+):(\d{2}):(\d{2})[.:](\d{1,3}),[^,]*,[^,]*,\d+,\d+,\d+,[^,]*,(.*)$""",
        RegexOption.MULTILINE,
    )
    private val sbvTimingRegex = Regex(
        """^(\d{1,2}):(\d{2}):(\d{2})\.(\d{1,3}),(\d{1,2}):(\d{2}):(\d{2})\.(\d{1,3})$""",
        RegexOption.MULTILINE,
    )
    private val microDvdRegex = Regex("""^\{(\d+)\}\{(\d+)\}(.+)$""", RegexOption.MULTILINE)
    private val lrcLineRegex = Regex("""^\[(\d{1,3}):(\d{2})(?:[.:](\d{1,3}))?\](.*)$""", RegexOption.MULTILINE)
    private val ttmlParagraphRegex = Regex(
        """<p\b([^>]*)>(.*?)</p>""",
        setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL),
    )
    private val ttmlBeginAttrRegex = Regex("""\bbegin\s*=\s*["']([^"']+)["']""", RegexOption.IGNORE_CASE)
    private val ttmlEndAttrRegex = Regex("""\bend\s*=\s*["']([^"']+)["']""", RegexOption.IGNORE_CASE)
    private val ttmlDurAttrRegex = Regex("""\bdur\s*=\s*["']([^"']+)["']""", RegexOption.IGNORE_CASE)
    private val brTagRegex = Regex("""<\s*br\s*/?\s*>|\[br\]""", RegexOption.IGNORE_CASE)

    private val assDrawingBlockRegex = Regex("""\{[^}]*\\p[1-9][^}]*\}.*?(?:\{[^}]*\\p0[^}]*\}|$)""")
    private val htmlTagRegex = Regex("""<[^>]+>""")
    private val assTagRegex = Regex("""\{[^}]*\}""")
    private val numericDecimalEntityRegex = Regex("""&#(\d+);""")
    private val numericHexEntityRegex = Regex("""&#x([0-9a-fA-F]+);""")
    private val horizontalWhitespaceRegex = Regex("""[ \t\u00A0]+""")
    private val multiWhitespaceRegex = Regex("""\s+""")

    /**
     * Decodes raw subtitle file [bytes] handling UTF-8 BOM, UTF-16 LE/BE BOMs,
     * strict UTF-8, and Windows-1252 / ISO-8859-1 fallback for imported local files.
     */
    fun decodeSubtitleBytes(bytes: ByteArray): String {
        if (bytes.isEmpty()) return ""
        return when {
            bytes.size >= UTF8_BOM_LEN &&
                bytes[0] == UTF8_BOM_0 &&
                bytes[1] == UTF8_BOM_1 &&
                bytes[2] == UTF8_BOM_2 -> {
                String(bytes, UTF8_BOM_LEN, bytes.size - UTF8_BOM_LEN, Charsets.UTF_8)
            }
            bytes.size >= UTF16_BOM_LEN && bytes[0] == UTF16_FF && bytes[1] == UTF16_FE -> {
                String(bytes, UTF16_BOM_LEN, bytes.size - UTF16_BOM_LEN, Charsets.UTF_16LE)
            }
            bytes.size >= UTF16_BOM_LEN && bytes[0] == UTF16_FE && bytes[1] == UTF16_FF -> {
                String(bytes, UTF16_BOM_LEN, bytes.size - UTF16_BOM_LEN, Charsets.UTF_16BE)
            }
            else -> {
                runCatching {
                    val decoder = Charsets.UTF_8.newDecoder()
                        .onMalformedInput(CodingErrorAction.REPORT)
                        .onUnmappableCharacter(CodingErrorAction.REPORT)
                    decoder.decode(ByteBuffer.wrap(bytes)).toString()
                }.getOrElse {
                    val fallbackCharset = runCatching { Charset.forName("windows-1252") }
                        .getOrDefault(Charsets.ISO_8859_1)
                    String(bytes, fallbackCharset)
                }
            }
        }
    }

    /** Parses [rawText] (VTT, SRT, ASS/SSA, SBV, MicroDVD, TTML, or LRC) into a deduplicated, sorted cue list. */
    fun parse(rawText: String): List<SubtitleCue> {
        val cleaned = rawText.removePrefix("\uFEFF").replace("\r\n", "\n").replace("\r", "\n")
        if (cleaned.isBlank()) return emptyList()

        val rawCues = when {
            cleaned.contains("[Events]") || cleaned.contains("Dialogue:", ignoreCase = false) -> {
                parseAss(cleaned)
            }
            cleaned.contains("<tt", ignoreCase = true) || ttmlParagraphRegex.containsMatchIn(cleaned) -> {
                parseTtml(cleaned)
            }
            timingLineRegex.containsMatchIn(cleaned) -> {
                parseVttOrSrt(cleaned)
            }
            sbvTimingRegex.containsMatchIn(cleaned) -> {
                parseSbv(cleaned)
            }
            microDvdRegex.containsMatchIn(cleaned) -> {
                parseMicroDvd(cleaned)
            }
            lrcLineRegex.containsMatchIn(cleaned) -> {
                parseLrc(cleaned)
            }
            else -> emptyList()
        }
        return deduplicateCues(rawCues)
    }

    /**
     * Returns all distinct cue texts active at [positionMs] adjusted by [offsetMs]
     * (negative [offsetMs] makes subtitles appear earlier/faster; positive delays them).
     */
    fun activeCueTexts(
        cues: List<SubtitleCue>,
        positionMs: Long,
        offsetMs: Long = 0L,
    ): List<String> {
        val effectivePosMs = positionMs - offsetMs
        if (cues.isEmpty() || effectivePosMs < 0L) return emptyList()

        var lo = 0
        var hi = cues.size
        while (lo < hi) {
            val mid = (lo + hi) ushr 1
            if (cues[mid].startMs <= effectivePosMs) lo = mid + 1 else hi = mid
        }
        val active = ArrayList<String>()
        var idx = (lo - 1).coerceAtMost(cues.lastIndex)
        while (idx >= 0) {
            val cue = cues[idx]
            if (cue.endMs >= effectivePosMs && cue.startMs <= effectivePosMs) {
                active.add(cue.text)
            } else if (effectivePosMs - cue.startMs > CUE_SCAN_BACK_LIMIT_MS && cue.endMs < effectivePosMs) {
                break
            }
            idx--
        }
        if (active.size <= 1) return active
        val ordered = active.asReversed()
        val seenNormalized = HashSet<String>(ordered.size)
        val distinct = ArrayList<String>(ordered.size)
        for (text in ordered) {
            val norm = normalizeForDedup(text)
            if (norm.isNotEmpty() && seenNormalized.add(norm)) {
                distinct.add(text)
            }
        }
        return distinct
    }

    private fun deduplicateCues(rawCues: List<SubtitleCue>): List<SubtitleCue> {
        if (rawCues.isEmpty()) return emptyList()
        val sorted = rawCues.sortedWith(compareBy<SubtitleCue> { it.startMs }.thenBy { it.endMs })
        val result = ArrayList<SubtitleCue>(sorted.size)
        for (cue in sorted) {
            val norm = normalizeForDedup(cue.text)
            if (norm.isEmpty()) continue
            val existingIdx = result.indexOfLast { prev ->
                prev.endMs + DEDUP_MERGE_GAP_MS >= cue.startMs &&
                    normalizeForDedup(prev.text) == norm
            }
            if (existingIdx >= 0) {
                val prev = result[existingIdx]
                if (cue.endMs > prev.endMs) {
                    result[existingIdx] = prev.copy(endMs = cue.endMs)
                }
            } else {
                result.add(cue)
            }
        }
        return result
    }

    private fun normalizeForDedup(text: String): String =
        text.trim().lowercase().replace(multiWhitespaceRegex, " ")

    private fun parseVttOrSrt(text: String): List<SubtitleCue> {
        val lines = text.split("\n")
        val cues = ArrayList<SubtitleCue>()
        var i = 0
        while (i < lines.size) {
            val line = lines[i].trim()
            if (line.startsWith("NOTE") || line.startsWith("STYLE") || line.startsWith("REGION")) {
                i++
                while (i < lines.size && lines[i].isNotBlank()) {
                    i++
                }
                continue
            }
            val match = timingLineRegex.find(line)
            if (match != null) {
                val startMs = parseTimestamp(
                    hoursStr = match.groupValues[1].trimEnd(':'),
                    minutesStr = match.groupValues[2],
                    secondsStr = match.groupValues[3],
                    millisStr = match.groupValues[4],
                )
                val endMs = parseTimestamp(
                    hoursStr = match.groupValues[5].trimEnd(':'),
                    minutesStr = match.groupValues[6],
                    secondsStr = match.groupValues[7],
                    millisStr = match.groupValues[8],
                )
                i++
                val bodyLines = ArrayList<String>()
                while (i < lines.size && lines[i].isNotBlank()) {
                    bodyLines.add(lines[i].trim())
                    i++
                }
                val body = sanitizeText(bodyLines.joinToString("\n"))
                if (body.isNotEmpty() && endMs > startMs) {
                    cues.add(SubtitleCue(startMs, endMs, body))
                }
            } else {
                i++
            }
        }
        return cues
    }

    private fun parseAss(text: String): List<SubtitleCue> {
        val cues = ArrayList<SubtitleCue>()
        for (rawLine in text.split("\n")) {
            val line = rawLine.trim()
            val match = assDialogueRegex.find(line) ?: continue
            val startMs = parseTimestamp(
                hoursStr = match.groupValues[1],
                minutesStr = match.groupValues[2],
                secondsStr = match.groupValues[3],
                millisStr = padAssFractionToMillis(match.groupValues[4]),
            )
            val endMs = parseTimestamp(
                hoursStr = match.groupValues[5],
                minutesStr = match.groupValues[6],
                secondsStr = match.groupValues[7],
                millisStr = padAssFractionToMillis(match.groupValues[8]),
            )
            val body = sanitizeText(match.groupValues[9])
            if (body.isNotEmpty() && endMs > startMs) {
                cues.add(SubtitleCue(startMs, endMs, body))
            }
        }
        return cues
    }

    private fun parseSbv(text: String): List<SubtitleCue> {
        val lines = text.split("\n")
        val cues = ArrayList<SubtitleCue>()
        var i = 0
        while (i < lines.size) {
            val match = sbvTimingRegex.find(lines[i].trim())
            if (match != null) {
                val startMs = parseTimestamp(
                    match.groupValues[1],
                    match.groupValues[2],
                    match.groupValues[3],
                    match.groupValues[4],
                )
                val endMs = parseTimestamp(
                    match.groupValues[5],
                    match.groupValues[6],
                    match.groupValues[7],
                    match.groupValues[8],
                )
                i++
                val bodyLines = ArrayList<String>()
                while (i < lines.size && lines[i].isNotBlank()) {
                    bodyLines.add(lines[i].trim())
                    i++
                }
                val body = sanitizeText(bodyLines.joinToString("\n"))
                if (body.isNotEmpty() && endMs > startMs) {
                    cues.add(SubtitleCue(startMs, endMs, body))
                }
            } else {
                i++
            }
        }
        return cues
    }

    private fun parseMicroDvd(text: String): List<SubtitleCue> {
        val cues = ArrayList<SubtitleCue>()
        for (rawLine in text.split("\n")) {
            val match = microDvdRegex.find(rawLine.trim()) ?: continue
            val startFrame = match.groupValues[1].toLongOrNull() ?: continue
            val endFrame = match.groupValues[2].toLongOrNull() ?: continue
            val startMs = ((startFrame * MS_PER_SECOND) / MICRODVD_DEFAULT_FPS).toLong()
            val endMs = ((endFrame * MS_PER_SECOND) / MICRODVD_DEFAULT_FPS).toLong()
            val body = sanitizeText(match.groupValues[3].replace("|", "\n"))
            if (body.isNotEmpty() && endMs > startMs) {
                cues.add(SubtitleCue(startMs, endMs, body))
            }
        }
        return cues
    }

    private fun parseTtml(text: String): List<SubtitleCue> {
        val cues = ArrayList<SubtitleCue>()
        for (match in ttmlParagraphRegex.findAll(text)) {
            val attrs = match.groupValues[1]
            val beginRaw = ttmlBeginAttrRegex.find(attrs)?.groupValues?.getOrNull(1) ?: continue
            val startMs = parseTtmlTime(beginRaw) ?: continue
            val endMs = ttmlEndAttrRegex.find(attrs)?.groupValues?.getOrNull(1)?.let(::parseTtmlTime)
                ?: ttmlDurAttrRegex.find(attrs)?.groupValues?.getOrNull(1)?.let(::parseTtmlTime)?.let { startMs + it }
                ?: continue
            val body = sanitizeText(match.groupValues[2].replace(brTagRegex, "\n"))
            if (body.isNotEmpty() && endMs > startMs) {
                cues.add(SubtitleCue(startMs, endMs, body))
            }
        }
        return cues
    }

    private fun parseLrc(text: String): List<SubtitleCue> {
        val entries = ArrayList<Pair<Long, String>>()
        for (rawLine in text.split("\n")) {
            val match = lrcLineRegex.find(rawLine.trim()) ?: continue
            val mins = match.groupValues[1].toLongOrNull() ?: continue
            val secs = match.groupValues[2].toLongOrNull() ?: continue
            val frac = match.groupValues[3].padEnd(MILLIS_PAD_WIDTH, '0').take(MILLIS_PAD_WIDTH).toLongOrNull() ?: 0L
            val startMs = ((mins * SECONDS_PER_MINUTE) + secs) * MS_PER_SECOND + frac
            val body = sanitizeText(match.groupValues[4])
            if (body.isNotEmpty()) {
                entries.add(startMs to body)
            }
        }
        entries.sortBy { it.first }
        return entries.mapIndexed { idx, (startMs, body) ->
            val nextStart = entries.getOrNull(idx + 1)?.first
            val endMs = if (nextStart != null && nextStart > startMs) {
                nextStart
            } else {
                startMs + LRC_DEFAULT_DURATION_MS
            }
            SubtitleCue(startMs, endMs, body)
        }
    }

    private fun parseTtmlTime(raw: String): Long? {
        val trimmed = raw.trim()
        if (trimmed.endsWith("ms", ignoreCase = true)) {
            return trimmed.dropLast(2).toDoubleOrNull()?.toLong()
        }
        if (trimmed.endsWith("s", ignoreCase = true)) {
            return trimmed.dropLast(1).toDoubleOrNull()?.let { (it * MS_PER_SECOND).toLong() }
        }
        val parts = trimmed.split(":")
        if (parts.size == 3) {
            val hrs = parts[0].toLongOrNull() ?: return null
            val mins = parts[1].toLongOrNull() ?: return null
            val secParts = parts[2].split(".", ",")
            val secs = secParts[0].toLongOrNull() ?: return null
            val millis = secParts.getOrNull(1)?.padEnd(MILLIS_PAD_WIDTH, '0')?.take(MILLIS_PAD_WIDTH)?.toLongOrNull()
                ?: 0L
            return ((hrs * SECONDS_PER_HOUR) + (mins * SECONDS_PER_MINUTE) + secs) * MS_PER_SECOND + millis
        }
        return null
    }

    private fun padAssFractionToMillis(raw: String): String = when (raw.length) {
        1 -> "${raw}00"
        2 -> "${raw}0"
        else -> raw.take(MILLIS_PAD_WIDTH)
    }

    private fun parseTimestamp(
        hoursStr: String,
        minutesStr: String,
        secondsStr: String,
        millisStr: String,
    ): Long {
        val hours = hoursStr.toLongOrNull() ?: 0L
        val minutes = minutesStr.toLongOrNull() ?: 0L
        val seconds = secondsStr.toLongOrNull() ?: 0L
        val paddedMillis = millisStr.padEnd(MILLIS_PAD_WIDTH, '0').take(MILLIS_PAD_WIDTH).toLongOrNull() ?: 0L
        return ((hours * SECONDS_PER_HOUR) + (minutes * SECONDS_PER_MINUTE) + seconds) * MS_PER_SECOND + paddedMillis
    }

    private fun sanitizeText(raw: String): String {
        val stripped = raw
            .replace(assDrawingBlockRegex, "")
            .replace("\\N", "\n")
            .replace("\\n", "\n")
            .replace("\\h", " ")
            .replace(brTagRegex, "\n")
            .replace(assTagRegex, "")
            .replace(htmlTagRegex, "")
        val decoded = decodeHtmlEntities(stripped)
        return decoded
            .split("\n")
            .map { line -> line.replace(horizontalWhitespaceRegex, " ").trim() }
            .filter { it.isNotEmpty() }
            .joinToString("\n")
    }

    private fun decodeHtmlEntities(input: String): String {
        var text = input
            .replace("&amp;", "&")
            .replace("&lt;", "<")
            .replace("&gt;", ">")
            .replace("&nbsp;", " ")
            .replace("&quot;", "\"")
            .replace("&apos;", "'")
        text = numericDecimalEntityRegex.replace(text) { m ->
            val code = m.groupValues[1].toIntOrNull()
            if (code != null && code in 1..Char.MAX_VALUE.code) code.toChar().toString() else m.value
        }
        text = numericHexEntityRegex.replace(text) { m ->
            val code = m.groupValues[1].toIntOrNull(16)
            if (code != null && code in 1..Char.MAX_VALUE.code) code.toChar().toString() else m.value
        }
        return text
    }
}
