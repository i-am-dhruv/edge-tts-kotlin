package com.edgetts.internal

import com.edgetts.BoundaryMode
import com.edgetts.TtsOptions
import com.edgetts.WordTiming
import com.squareup.moshi.Json
import com.squareup.moshi.Moshi
import com.squareup.moshi.kotlin.reflect.KotlinJsonAdapterFactory
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.UUID

internal data class AudioMetadataPayload(
    @Json(name = "Metadata") val metadata: List<MetadataItem> = emptyList()
)

internal data class MetadataItem(
    @Json(name = "Type") val type: String = "",
    @Json(name = "Data") val data: MetadataData? = null
)

internal data class MetadataData(
    @Json(name = "Offset") val offset: Long = 0L,
    @Json(name = "Duration") val duration: Long = 0L,
    @Json(name = "text") val text: MetadataText? = null
)

internal data class MetadataText(
    @Json(name = "Text") val text: String = ""
)

internal sealed interface ParsedTextFrame {
    data object TurnStart : ParsedTextFrame
    data object TurnEnd : ParsedTextFrame
    data class WordBoundaryFrame(val timing: WordTiming) : ParsedTextFrame
    data class SentenceBoundaryFrame(val timing: WordTiming) : ParsedTextFrame
    data object Ignored : ParsedTextFrame
}

internal object EdgeTtsProtocol {
    const val DEFAULT_MAX_CHUNK_BYTES = 4096
    private const val TICKS_PER_MILLISECOND = 10_000L

    private val moshi: Moshi = Moshi.Builder()
        .addLast(KotlinJsonAdapterFactory())
        .build()

    private val metadataAdapter = moshi.adapter(AudioMetadataPayload::class.java)

    /**
     * Removes control characters incompatible with Edge TTS SSML (`0x00..0x08`, `0x0B..0x0C`, `0x0E..0x1F`).
     */
    fun removeIncompatibleCharacters(input: String): String {
        val sb = StringBuilder(input.length)
        for (ch in input) {
            val code = ch.code
            val incompatible = (code in 0..8) || (code in 11..12) || (code in 14..31)
            sb.append(if (incompatible) ' ' else ch)
        }
        return sb.toString()
    }

    /**
     * Escapes XML special characters so arbitrary user text is always valid inside SSML `<prosody>`.
     */
    fun escapeXml(input: String): String {
        val sb = StringBuilder(input.length + 16)
        for (ch in input) {
            when (ch) {
                '&' -> sb.append("&amp;")
                '<' -> sb.append("&lt;")
                '>' -> sb.append("&gt;")
                else -> sb.append(ch)
            }
        }
        return sb.toString()
    }

    /**
     * Splits raw text into clean, XML-escaped chunks whose UTF-8 byte lengths do not exceed
     * [maxChunkBytes], preserving word boundaries, newlines, and multi-byte UTF-8 characters.
     */
    fun splitTextByByteLength(
        rawText: String,
        maxChunkBytes: Int = DEFAULT_MAX_CHUNK_BYTES
    ): List<String> {
        require(maxChunkBytes > 0) { "maxChunkBytes must be positive." }
        val sanitized = removeIncompatibleCharacters(rawText).trim()
        if (sanitized.isEmpty()) return emptyList()

        val result = mutableListOf<String>()
        val currentChunk = StringBuilder()
        var currentBytes = 0

        fun flush() {
            val text = currentChunk.toString().trim()
            if (text.isNotEmpty()) {
                result.add(text)
            }
            currentChunk.clear()
            currentBytes = 0
        }

        // Tokenize preserving whitespace so natural breaks stay intact
        val tokens = Regex("\\S+\\s*|\\s+").findAll(sanitized).map { it.value }.toList()
        for (token in tokens) {
            val escapedToken = escapeXml(token)
            val tokenBytes = escapedToken.toByteArray(Charsets.UTF_8).size

            if (tokenBytes <= maxChunkBytes) {
                if (currentBytes + tokenBytes > maxChunkBytes && currentChunk.isNotEmpty()) {
                    flush()
                }
                currentChunk.append(escapedToken)
                currentBytes += tokenBytes
            } else {
                // Extremely long single word/token (e.g. CJK paragraph without spaces): split by code point safely
                if (currentChunk.isNotEmpty()) flush()
                var index = 0
                while (index < token.length) {
                    val codePoint = token.codePointAt(index)
                    val charCount = Character.charCount(codePoint)
                    val piece = escapeXml(token.substring(index, index + charCount))
                    val pieceBytes = piece.toByteArray(Charsets.UTF_8).size
                    if (currentBytes + pieceBytes > maxChunkBytes && currentChunk.isNotEmpty()) {
                        flush()
                    }
                    currentChunk.append(piece)
                    currentBytes += pieceBytes
                    index += charCount
                }
            }
        }

        flush()
        return result
    }

    fun generateConnectionId(): String = UUID.randomUUID().toString().replace("-", "")

    fun dateToIsoLikeTimestamp(date: Date = Date()): String {
        val formatter = SimpleDateFormat("EEE MMM dd yyyy HH:mm:ss 'GMT+0000 (Coordinated Universal Time)'", Locale.US)
        formatter.timeZone = TimeZone.getTimeZone("UTC")
        return formatter.format(date)
    }

    /**
     * Builds the initial `speech.config` frame instructing Edge TTS on codec & boundary metadata.
     */
    fun buildSpeechConfigFrame(
        outputFormat: String,
        boundaryMode: BoundaryMode,
        timestamp: String = dateToIsoLikeTimestamp()
    ): String {
        val wordEnabled = boundaryMode == BoundaryMode.WORD
        val sentenceEnabled = boundaryMode == BoundaryMode.SENTENCE
        return buildString {
            append("X-Timestamp:$timestamp\r\n")
            append("Content-Type:application/json; charset=utf-8\r\n")
            append("Path:speech.config\r\n\r\n")
            append(
                """{"context":{"synthesis":{"audio":{"metadataoptions":{"sentenceBoundaryEnabled":"$sentenceEnabled","wordBoundaryEnabled":"$wordEnabled"},"outputFormat":"$outputFormat"}}}}"""
            )
            append("\r\n")
        }
    }

    /**
     * Builds the SSML payload frame for a single pre-escaped text chunk.
     */
    fun buildSsmlFrame(
        requestId: String,
        escapedChunkText: String,
        options: TtsOptions,
        timestamp: String = dateToIsoLikeTimestamp()
    ): String {
        val ssml = "<speak version='1.0' xmlns='http://www.w3.org/2001/10/synthesis' xml:lang='en-US'>" +
            "<voice name='${escapeXml(options.voice)}'>" +
            "<prosody pitch='${options.pitch}' rate='${options.rate}' volume='${options.volume}'>" +
            escapedChunkText +
            "</prosody></voice></speak>"

        return buildString {
            append("X-RequestId:$requestId\r\n")
            append("Content-Type:application/ssml+xml\r\n")
            append("X-Timestamp:${timestamp}Z\r\n")
            append("Path:ssml\r\n\r\n")
            append(ssml)
        }
    }

    /**
     * Parses CRLF headers block into a lowercase-key map.
     */
    fun parseHeaders(headerBlock: String): Map<String, String> {
        val map = LinkedHashMap<String, String>()
        headerBlock.split("\r\n").forEach { line ->
            val colon = line.indexOf(':')
            if (colon > 0) {
                val key = line.substring(0, colon).trim().lowercase(Locale.US)
                val value = line.substring(colon + 1).trim()
                map[key] = value
            }
        }
        return map
    }

    /**
     * Parses a binary WebSocket message from Edge TTS.
     * Format: `[2-byte big-endian header length][UTF-8 headers][MP3 audio payload]`.
     */
    fun parseBinaryAudioFrame(data: ByteArray): ByteArray? {
        if (data.size < 2) return null
        val headerLength = ((data[0].toInt() and 0xFF) shl 8) or (data[1].toInt() and 0xFF)
        val payloadOffset = 2 + headerLength
        if (payloadOffset > data.size) return null

        val headerText = String(data, 2, headerLength, Charsets.UTF_8)
        val headers = parseHeaders(headerText)
        if (headers["path"] != "audio") return null
        if (payloadOffset >= data.size) return null

        return data.copyOfRange(payloadOffset, data.size)
    }

    /**
     * Parses a text WebSocket message (`turn.start`, `audio.metadata`, `turn.end`).
     */
    fun parseTextFrame(message: String, offsetCompensationMs: Long = 0L): List<ParsedTextFrame> {
        val delimiterIndex = message.indexOf("\r\n\r\n")
        if (delimiterIndex < 0) return listOf(ParsedTextFrame.Ignored)

        val headers = parseHeaders(message.substring(0, delimiterIndex))
        val body = message.substring(delimiterIndex + 4)

        return when (headers["path"]) {
            "turn.start" -> listOf(ParsedTextFrame.TurnStart)
            "turn.end" -> listOf(ParsedTextFrame.TurnEnd)
            "audio.metadata" -> {
                val parsed = runCatching { metadataAdapter.fromJson(body) }.getOrNull()
                    ?: return listOf(ParsedTextFrame.Ignored)
                parsed.metadata.mapNotNull { item ->
                    val data = item.data ?: return@mapNotNull null
                    val wordText = data.text?.text ?: return@mapNotNull null
                    val timing = WordTiming(
                        text = wordText,
                        offsetMs = (data.offset / TICKS_PER_MILLISECOND) + offsetCompensationMs,
                        durationMs = data.duration / TICKS_PER_MILLISECOND
                    )
                    when (item.type) {
                        "WordBoundary" -> ParsedTextFrame.WordBoundaryFrame(timing)
                        "SentenceBoundary" -> ParsedTextFrame.SentenceBoundaryFrame(timing)
                        else -> null
                    }
                }
            }
            else -> listOf(ParsedTextFrame.Ignored)
        }
    }
}
