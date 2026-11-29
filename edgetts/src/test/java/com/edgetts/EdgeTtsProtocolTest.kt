package com.edgetts

import com.edgetts.internal.EdgeTtsProtocol
import com.edgetts.internal.ParsedTextFrame
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream

class EdgeTtsProtocolTest {

    @Test
    fun `splitTextByByteLength escapes XML and preserves multi-byte Hindi Devanagari text`() {
        val text = "नमस्ते दुनिया! Kotlin & Android <edge-tts> works effortlessly 🚀"
        val chunks = EdgeTtsProtocol.splitTextByByteLength(text, maxChunkBytes = 40)

        assertTrue("Expected multiple chunks for small byte limit", chunks.size >= 2)
        chunks.forEach { chunk ->
            val byteSize = chunk.toByteArray(Charsets.UTF_8).size
            assertTrue("Chunk exceeded byte limit: $byteSize", byteSize <= 40)
        }
        val joined = chunks.joinToString(" ")
        assertTrue(joined.contains("&amp;"))
        assertTrue(joined.contains("&lt;edge-tts&gt;"))
        assertTrue(joined.contains("नमस्ते"))
    }

    @Test
    fun `buildSsmlFrame embeds prosody attributes and escaped content`() {
        val options = TtsOptions(
            voice = "hi-IN-SwaraNeural",
            rate = "+15%",
            volume = "+5%",
            pitch = "-10Hz"
        )
        val frame = EdgeTtsProtocol.buildSsmlFrame(
            requestId = "abc123",
            escapedChunkText = "Hello &amp; Namaste",
            options = options,
            timestamp = "Sun Nov 29 2026 10:00:00 GMT+0000"
        )

        assertTrue(frame.contains("X-RequestId:abc123"))
        assertTrue(frame.contains("Path:ssml"))
        assertTrue(frame.contains("<voice name='hi-IN-SwaraNeural'>"))
        assertTrue(frame.contains("<prosody pitch='-10Hz' rate='+15%' volume='+5%'>Hello &amp; Namaste</prosody>"))
    }

    @Test
    fun `parseBinaryAudioFrame slices MP3 payload after 2-byte big-endian header length`() {
        val headers = "X-RequestId:1234\r\nContent-Type:audio/mpeg\r\nPath:audio\r\n"
        val headerBytes = headers.toByteArray(Charsets.UTF_8)
        val fakeMp3 = byteArrayOf(0x49, 0x44, 0x33, 0x03, 0x00)

        val packet = ByteArrayOutputStream().apply {
            write((headerBytes.size shr 8) and 0xFF)
            write(headerBytes.size and 0xFF)
            write(headerBytes)
            write(fakeMp3)
        }.toByteArray()

        val extracted = EdgeTtsProtocol.parseBinaryAudioFrame(packet)
        assertNotNull(extracted)
        assertArrayEquals(fakeMp3, extracted)
    }

    @Test
    fun `parseTextFrame decodes audio metadata WordBoundary with offset compensation`() {
        val rawMessage = "X-RequestId:1\r\nContent-Type:application/json; charset=utf-8\r\nPath:audio.metadata\r\n\r\n" +
            """{"Metadata":[{"Type":"WordBoundary","Data":{"Offset":5000000,"Duration":2500000,"text":{"Text":"Kotlin"}}}]}"""

        val frames = EdgeTtsProtocol.parseTextFrame(rawMessage, offsetCompensationMs = 1000L)
        assertEquals(1, frames.size)
        val boundary = frames.first() as ParsedTextFrame.WordBoundaryFrame
        assertEquals("Kotlin", boundary.timing.text)
        assertEquals(1500L, boundary.timing.offsetMs)
        assertEquals(250L, boundary.timing.durationMs)
    }

    @Test
    fun `SubMaker formats valid SRT and WebVTT timestamps and cues`() {
        val subMaker = SubMaker()
            .feed(WordTiming("Namaste", offsetMs = 100L, durationMs = 400L))
            .feed(WordTiming("Android", offsetMs = 550L, durationMs = 500L))
            .feed(WordTiming("Developers", offsetMs = 1100L, durationMs = 700L))

        val srt = subMaker.toSrt(wordsPerCue = 2)
        assertTrue(srt.contains("00:00:00,100 --> 00:00:01,050"))
        assertTrue(srt.contains("Namaste Android"))
        assertTrue(srt.contains("00:00:01,100 --> 00:00:01,800"))
        assertTrue(srt.contains("Developers"))

        val vtt = subMaker.toVtt(wordsPerCue = 3)
        assertTrue(vtt.startsWith("WEBVTT\n\n"))
        assertTrue(vtt.contains("00:00:00.100 --> 00:00:01.800"))
        assertTrue(vtt.contains("Namaste Android Developers"))
    }

    @Test
    fun `EdgeDrm generates v2 CS64-SHA256 Sec-MS-GEC token and adjusts clock skew`() {
        EdgeDrm.resetClockSkew()
        val tokenA = EdgeDrm.generateSecMsGecV2(nowEpochSeconds = 1_760_000_000.0, skewSeconds = 0.0)
        val tokenB = EdgeDrm.generateSecMsGecV2(nowEpochSeconds = 1_760_000_050.0, skewSeconds = 0.0)

        val parts = tokenA.split("-")
        assertEquals(2, parts.size)
        assertEquals(16, parts[0].length)
        assertEquals(64, parts[1].length)
        assertTrue(parts[0].all { it in '0'..'9' || it in 'A'..'F' })
        assertTrue(parts[1].all { it in '0'..'9' || it in 'A'..'F' })
        // Within same 5-minute window should match identically
        assertEquals(tokenA, tokenB)

        val adjusted = EdgeDrm.handleClientResponseError(
            serverDateHeader = "Sun, 29 Nov 2026 10:15:30 GMT",
            nowEpochSeconds = 1_795_947_000.0
        )
        assertTrue(adjusted)
        EdgeDrm.resetClockSkew()
    }

    @Test
    fun `VoicesManager filter matches locale, gender, and free-text query`() {
        val sampleVoices = listOf(
            Voice("Aria", "en-US-AriaNeural", "Female", "en-US", friendlyName = "Microsoft Aria Online (Natural)"),
            Voice("Swara", "hi-IN-SwaraNeural", "Female", "hi-IN", friendlyName = "Microsoft Swara Online (Natural)"),
            Voice("Madhur", "hi-IN-MadhurNeural", "Male", "hi-IN", friendlyName = "Microsoft Madhur Online (Natural)")
        )

        val hindiFemale = VoicesManager.filter(sampleVoices, locale = "hi-IN", gender = "Female")
        assertEquals(1, hindiFemale.size)
        assertEquals("hi-IN-SwaraNeural", hindiFemale.first().shortName)

        val search = VoicesManager.filter(sampleVoices, query = "madhur")
        assertEquals(1, search.size)
        assertEquals("hi-IN-MadhurNeural", search.first().shortName)
    }

    @Test
    fun `live EdgeTTS synthesis and voice list succeed when explicitly enabled`() {
        org.junit.Assume.assumeTrue(System.getenv("RUN_LIVE_EDGETTS_TEST") == "true")
        kotlinx.coroutines.runBlocking {
            val voices = EdgeTts.listVoices(forceRefresh = true)
            println("LIVE_TEST_VOICES_COUNT=${voices.size}")
            assertTrue("Expected live voices > 50, got ${voices.size}", voices.size > 50)

            val result = EdgeTts.synthesize("Hello from EdgeTTS Kotlin!") {
                voice = "en-US-AriaNeural"
            }
            println("LIVE_TEST_MP3_BYTES=${result.audioBytes.size}, WORDS=${result.wordTimings.size}, LATENCY=${result.latencyMs}ms")
            assertTrue("Expected non-empty MP3 bytes", result.audioBytes.size > 1000)
            assertTrue("Expected word timings", result.wordTimings.isNotEmpty())
        }
    }
}
