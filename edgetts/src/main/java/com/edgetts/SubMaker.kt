package com.edgetts

import java.util.Locale

/**
 * Generates synchronized SubRip (`.srt`) and WebVTT (`.vtt`) subtitles from [WordTiming]
 * or [TtsEvent] metadata emitted during Edge TTS synthesis.
 *
 * Mirrors Python's `edge_tts.SubMaker` with idiomatic Kotlin ergonomics.
 */
class SubMaker {
    private val timings = mutableListOf<WordTiming>()

    /** Feeds a streaming [TtsEvent]; only word and sentence boundary events are recorded. */
    fun feed(event: TtsEvent): SubMaker = apply {
        when (event) {
            is TtsEvent.WordBoundary -> timings.add(event.timing)
            is TtsEvent.SentenceBoundary -> timings.add(event.timing)
            else -> Unit
        }
    }

    /** Feeds a single [WordTiming] segment directly. */
    fun feed(timing: WordTiming): SubMaker = apply {
        timings.add(timing)
    }

    /** Feeds a collection of [WordTiming] segments. */
    fun feedAll(items: Iterable<WordTiming>): SubMaker = apply {
        timings.addAll(items)
    }

    fun clear() {
        timings.clear()
    }

    val size: Int get() = timings.size

    /**
     * Generates standard SubRip (`.srt`) subtitle content grouping up to [wordsPerCue]
     * consecutive words per cue for natural readability.
     */
    fun toSrt(wordsPerCue: Int = 8): String {
        val cues = buildCues(wordsPerCue)
        if (cues.isEmpty()) return ""
        return buildString {
            cues.forEachIndexed { index, cue ->
                append(index + 1).append('\n')
                append(formatSrtTimestamp(cue.startMs))
                append(" --> ")
                append(formatSrtTimestamp(cue.endMs))
                append('\n')
                append(cue.text)
                append("\n\n")
            }
        }
    }

    /**
     * Generates standard WebVTT (`.vtt`) subtitle content.
     */
    fun toVtt(wordsPerCue: Int = 8): String {
        val cues = buildCues(wordsPerCue)
        if (cues.isEmpty()) return "WEBVTT\n\n"
        return buildString {
            append("WEBVTT\n\n")
            cues.forEachIndexed { index, cue ->
                append(index + 1).append('\n')
                append(formatVttTimestamp(cue.startMs))
                append(" --> ")
                append(formatVttTimestamp(cue.endMs))
                append('\n')
                append(cue.text)
                append("\n\n")
            }
        }
    }

    private data class SubtitleCue(
        val startMs: Long,
        val endMs: Long,
        val text: String
    )

    private fun buildCues(wordsPerCue: Int): List<SubtitleCue> {
        require(wordsPerCue > 0) { "wordsPerCue must be at least 1." }
        if (timings.isEmpty()) return emptyList()

        return timings.chunked(wordsPerCue).map { group ->
            val start = group.first().offsetMs.coerceAtLeast(0L)
            val end = group.last().endMs.coerceAtLeast(start + 1L)
            val text = group.joinToString(separator = " ") { it.text.trim() }.trim()
            SubtitleCue(startMs = start, endMs = end, text = text)
        }
    }

    companion object {
        fun formatSrtTimestamp(totalMs: Long): String = formatTimestamp(totalMs, ',')

        fun formatVttTimestamp(totalMs: Long): String = formatTimestamp(totalMs, '.')

        private fun formatTimestamp(totalMs: Long, decimalSeparator: Char): String {
            val safeMs = totalMs.coerceAtLeast(0L)
            val hours = safeMs / 3_600_000L
            val minutes = (safeMs % 3_600_000L) / 60_000L
            val seconds = (safeMs % 60_000L) / 1_000L
            val millis = safeMs % 1_000L
            return String.format(
                Locale.US,
                "%02d:%02d:%02d%c%03d",
                hours,
                minutes,
                seconds,
                decimalSeparator,
                millis
            )
        }
    }
}
