package com.edgetts

import java.io.ByteArrayOutputStream
import java.security.MessageDigest
import java.security.SecureRandom
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.TimeZone
import kotlin.math.floor

/**
 * Generated security parameters sent with Edge Read Aloud HTTP and WebSocket requests.
 */
data class EdgeDrmToken(
    val secMsGec: String,
    val secMsGecVersion: String
)

/**
 * Pluggable token generator so developers can customize or upgrade Microsoft Edge DRM token
 * generation without modifying library internals.
 */
fun interface EdgeTtsTokenProvider {
    fun generate(nowEpochSeconds: Double, clockSkewSeconds: Double): EdgeDrmToken
}

/**
 * Client configuration for [EdgeTts], [Communicate], and [VoicesManager].
 */
data class EdgeTtsConfig(
    val wssUrls: List<String> = listOf(
        DEFAULT_WSS_URL,
        LEGACY_WSS_URL
    ),
    val voiceListUrls: List<String> = listOf(
        DEFAULT_VOICE_LIST_URL,
        LEGACY_VOICE_LIST_URL
    ),
    val trustedClientToken: String = TRUSTED_CLIENT_TOKEN,
    val chromiumFullVersion: String = CHROMIUM_FULL_VERSION,
    val outputFormat: String = DEFAULT_OUTPUT_FORMAT,
    val connectTimeoutMs: Long = 15_000L,
    val readTimeoutMs: Long = 60_000L,
    val customHeaders: Map<String, String> = emptyMap(),
    val tokenProvider: EdgeTtsTokenProvider = EdgeDrm.defaultTokenProvider(
        trustedClientToken = TRUSTED_CLIENT_TOKEN,
        chromiumFullVersion = CHROMIUM_FULL_VERSION
    )
) {
    val chromiumMajorVersion: String
        get() = chromiumFullVersion.substringBefore('.')

    fun defaultUserAgent(): String =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 " +
            "(KHTML, like Gecko) Chrome/$chromiumMajorVersion.0.0.0 Safari/537.36 " +
            "Edg/$chromiumMajorVersion.0.0.0"

    companion object {
        const val TRUSTED_CLIENT_TOKEN = "6A5AA1D4EAFF4E9FB37E23D68491D6F4"
        const val CHROMIUM_FULL_VERSION = "155.0.4283.45"
        const val DEFAULT_OUTPUT_FORMAT = "audio-24khz-48kbitrate-mono-mp3"

        const val DEFAULT_WSS_URL =
            "wss://speech.platform.bing.com/consumer/speech/synthesize/readaloud/edge/v1"
        const val LEGACY_WSS_URL =
            "wss://api.msedgeservices.com/tts/cognitiveservices/websocket/v1"

        const val DEFAULT_VOICE_LIST_URL =
            "https://speech.platform.bing.com/consumer/speech/synthesize/readaloud/voices/list"
        const val LEGACY_VOICE_LIST_URL =
            "https://api.msedgeservices.com/tts/cognitiveservices/voices/list"
    }
}

/**
 * Handles Microsoft Edge Read Aloud DRM security tokens (`Sec-MS-GEC` v2 & legacy v1),
 * randomized `MUID` cookies, and automatic server-date clock skew adjustment
 * (bit-exact Kotlin port of Python `rany2/edge-tts` `drm.py`).
 */
object EdgeDrm {
    private const val WIN_EPOCH_OFFSET_SECONDS = 11_644_473_600L
    private const val S_TO_NS_TICKS = 10_000_000L
    private const val U32_MASK = 0xFFFFFFFFL

    private val SHA256_INITIAL = longArrayOf(
        0x6A09E667L, 0xBB67AE85L, 0x3C6EF372L, 0xA54FF53AL,
        0x510E527FL, 0x9B05688CL, 0x1F83D9ABL, 0x5BE0CD19L
    )

    private val SHA256_STATE = longArrayOf(
        0xFD9FBEA2L, 0x91243CE7L, 0xBE499094L, 0xCD2E1E0AL,
        0x6C006F49L, 0x04BD35ABL, 0xFEB0A7E4L, 0x03EFFBD2L
    )

    private val SHA256_ROUND_CONSTANTS = longArrayOf(
        0x428A2F98L, 0x71374491L, 0xB5C0FBCFL, 0xE9B5DBA5L,
        0x3956C25BL, 0x59F111F1L, 0x923F82A4L, 0xAB1C5ED5L,
        0xD807AA98L, 0x12835B01L, 0x243185BEL, 0x550C7DC3L,
        0x72BE5D74L, 0x80DEB1FEL, 0x9BDC06A7L, 0xC19BF174L,
        0xE49B69C1L, 0xEFBE4786L, 0x0FC19DC6L, 0x240CA1CCL,
        0x2DE92C6FL, 0x4A7484AAL, 0x5CB0A9DCL, 0x76F988DAL,
        0x983E5152L, 0xA831C66DL, 0xB00327C8L, 0xBF597FC7L,
        0xC6E00BF3L, 0xD5A79147L, 0x06CA6351L, 0x14292967L,
        0x27B70A85L, 0x2E1B2138L, 0x4D2C6DFCL, 0x53380D13L,
        0x650A7354L, 0x766A0ABBL, 0x81C2C92EL, 0x92722C85L,
        0xA2BFE8A1L, 0xA81A664BL, 0xC24B8B70L, 0xC76C51A3L,
        0xD192E819L, 0xD6990624L, 0xF40E3585L, 0x106AA070L,
        0x19A4C116L, 0x1E376C08L, 0x2748774CL, 0x34B0BCB5L,
        0x391C0CB3L, 0x4ED8AA4AL, 0x5B9CCA4FL, 0x682E6FF3L,
        0x748F82EEL, 0x78A5636FL, 0x84C87814L, 0x8CC70208L,
        0x90BEFFFAL, 0xA4506CEBL, 0xBEF9A3F7L, 0xC67178F2L
    )

    private const val SHA256_ADJUSTMENT = 0xC9DC06A7L
    private const val SHA256_SIGMA0_ADJUSTMENT = 0x059C0B80L
    private const val SHA256_SIGMA1_ADJUSTMENT = 0x000B92C0L

    private val SHA256_BLOCK_CONSTANTS = LongArray(64) { i ->
        if (i == 14) SHA256_ADJUSTMENT else SHA256_ROUND_CONSTANTS[i]
    }

    private val SHA256_SCHEDULE = longArrayOf(
        0xEB24BF9EL, 0x1558691FL, 0xA0C09EE2L, 0x0CFA32BAL,
        0xA622EE8CL, 0xD1DD9491L, 0xC0DD25A0L, 0xF9E70AB6L,
        0xF0C31573L, 0x7058CE4EL, 0x7188E606L, 0x00E5AB33L,
        0xD258B060L, 0x72766564L
    )

    private val CS64_COEFFICIENTS = arrayOf(
        0xE82E91B1L to 0xB32700D0L,
        0x44DE24C6L to 0x88DFF51DL,
        0x3BEB65BCL to 0x29514038L,
        0xC89C5933L to 0xB328CBDFL,
        0x8D1EC211L to 0xD405B4D5L,
        0x314EF5D5L to 0x26E55F3CL,
        0xE92491B1L to 0x607801C6L,
        0xF0A5B9D5L to 0x82B2C1FBL,
        0x06064CF3L to 0xFA51A3DAL,
        0xDA79FA60L to 0x207CC464L,
        0xBED20560L to 0x3C3C74F3L,
        0x89F9C9F8L to 0xD2D14B61L,
        0x35FA38C6L to 0xBB04A2C1L,
        0xCB49E3C6L to 0xC5626167L
    )

    private const val CS64_FACTOR = 0x82893933L
    private const val CS64_ADJUSTMENT0 = 0xF2F90B1AL
    private const val CS64_ADJUSTMENT1 = 0x0B1A0000L

    private val secureRandom = SecureRandom()

    @Volatile
    private var clockSkewSeconds: Double = 0.0

    fun currentClockSkewSeconds(): Double = clockSkewSeconds

    fun adjustClockSkewSeconds(deltaSeconds: Double) {
        clockSkewSeconds += deltaSeconds
    }

    fun resetClockSkew() {
        clockSkewSeconds = 0.0
    }

    /**
     * Generates the v2 `Sec-MS-GEC` token (`<16-hex-CS64>-<64-hex-SHA256>`) required by
     * Microsoft Edge Read Aloud endpoints.
     */
    fun generateSecMsGecV2(
        nowEpochSeconds: Double = System.currentTimeMillis() / 1000.0,
        skewSeconds: Double = clockSkewSeconds,
        trustedClientToken: String = EdgeTtsConfig.TRUSTED_CLIENT_TOKEN
    ): String {
        val preImage = buildPreImage(nowEpochSeconds, skewSeconds, trustedClientToken)
        val digest = sha256DigestV2(preImage)
        val (csWord0, csWord1) = cs64Digest(preImage, digest)
        val cs64Bytes = packTwoU32LE(csWord0, csWord1)
        return "${bytesToUpperHex(cs64Bytes)}-${bytesToUpperHex(digest)}"
    }

    /**
     * Legacy v1 `Sec-MS-GEC` SHA-256 token generator (64 uppercase hex chars).
     */
    fun generateSecMsGecV1(
        nowEpochSeconds: Double = System.currentTimeMillis() / 1000.0,
        skewSeconds: Double = clockSkewSeconds,
        trustedClientToken: String = EdgeTtsConfig.TRUSTED_CLIENT_TOKEN
    ): String {
        val preImage = buildPreImage(nowEpochSeconds, skewSeconds, trustedClientToken)
        val digest = MessageDigest.getInstance("SHA-256").digest(preImage)
        return bytesToUpperHex(digest)
    }

    /**
     * Generates the active `Sec-MS-GEC` token (defaults to v2).
     */
    fun generateSecMsGec(
        nowEpochSeconds: Double = System.currentTimeMillis() / 1000.0,
        skewSeconds: Double = clockSkewSeconds,
        trustedClientToken: String = EdgeTtsConfig.TRUSTED_CLIENT_TOKEN
    ): String = generateSecMsGecV2(nowEpochSeconds, skewSeconds, trustedClientToken)

    private fun buildPreImage(
        nowEpochSeconds: Double,
        skewSeconds: Double,
        trustedClientToken: String
    ): ByteArray {
        val correctedUnixSeconds = floor(nowEpochSeconds + skewSeconds).toLong()
        val winSeconds = correctedUnixSeconds + WIN_EPOCH_OFFSET_SECONDS
        val roundedWinSeconds = winSeconds - Math.floorMod(winSeconds, 300L)
        val ticks = roundedWinSeconds * S_TO_NS_TICKS
        return "$ticks$trustedClientToken".toByteArray(Charsets.US_ASCII)
    }

    /**
     * Generates a random 32-character uppercase hex MUID cookie value mimicking Edge sessions.
     */
    fun generateMuid(): String {
        val bytes = ByteArray(16)
        secureRandom.nextBytes(bytes)
        return bytesToUpperHex(bytes)
    }

    /**
     * Parses an RFC 2616 / RFC 1123 HTTP `Date` header (e.g., `Sun, 29 Nov 2026 10:15:30 GMT`)
     * into Unix epoch seconds and updates [clockSkewSeconds] if valid.
     */
    fun handleClientResponseError(
        serverDateHeader: String?,
        nowEpochSeconds: Double = System.currentTimeMillis() / 1000.0
    ): Boolean {
        val parsedServerEpoch = parseRfc2616Date(serverDateHeader) ?: return false
        val currentCorrected = nowEpochSeconds + clockSkewSeconds
        adjustClockSkewSeconds(parsedServerEpoch - currentCorrected)
        return true
    }

    fun parseRfc2616Date(dateHeader: String?): Double? {
        if (dateHeader.isNullOrBlank()) return null
        return runCatching {
            val formatter = SimpleDateFormat("EEE, dd MMM yyyy HH:mm:ss zzz", Locale.US).apply {
                timeZone = TimeZone.getTimeZone("GMT")
            }
            val parsed = formatter.parse(dateHeader.trim()) ?: return null
            parsed.time / 1000.0
        }.getOrNull()
    }

    fun defaultTokenProvider(
        trustedClientToken: String = EdgeTtsConfig.TRUSTED_CLIENT_TOKEN,
        chromiumFullVersion: String = EdgeTtsConfig.CHROMIUM_FULL_VERSION
    ): EdgeTtsTokenProvider = EdgeTtsTokenProvider { nowEpochSeconds, skewSeconds ->
        EdgeDrmToken(
            secMsGec = generateSecMsGecV2(
                nowEpochSeconds = nowEpochSeconds,
                skewSeconds = skewSeconds,
                trustedClientToken = trustedClientToken
            ),
            secMsGecVersion = "2-$chromiumFullVersion"
        )
    }

    // --- Internal cryptographic routines matching rany2/edge-tts drm.py ---

    private fun rotr32(value: Long, bits: Int): Long {
        val v = value and U32_MASK
        return ((v ushr bits) or (v shl (32 - bits))) and U32_MASK
    }

    private fun rol16(value: Long): Long {
        val v = value and U32_MASK
        return ((v shl 16) or (v ushr 16)) and U32_MASK
    }

    private fun sigma0(value: Long): Long {
        val v = value and U32_MASK
        return (rotr32(v, 7) xor rotr32(v, 18) xor (v ushr 3)) and U32_MASK
    }

    private fun sigma1(value: Long): Long {
        val v = value and U32_MASK
        return (rotr32(v, 17) xor rotr32(v, 19) xor (v ushr 10)) and U32_MASK
    }

    private fun expandSha256Schedule(words: LongArray, firstWord: Int = 16) {
        for (index in firstWord until 64) {
            val s1 = sigma1(words[index - 2])
            val s0 = sigma0(words[index - 15])
            words[index] = (s1 + words[index - 7] + s0 + words[index - 16]) and U32_MASK
        }
    }

    private fun sha256Rounds(state: LongArray, words: LongArray, firstRound: Int = 0): LongArray {
        val constants = if (firstRound == 14) SHA256_BLOCK_CONSTANTS else SHA256_ROUND_CONSTANTS
        var a = state[0]
        var b = state[1]
        var c = state[2]
        var d = state[3]
        var e = state[4]
        var f = state[5]
        var g = state[6]
        var h = state[7]

        for (index in firstRound until 64) {
            val bigSigma1 = rotr32(e, 6) xor rotr32(e, 11) xor rotr32(e, 25)
            val ch = g xor (e and (f xor g))
            val t1 = (h + bigSigma1 + ch + constants[index] + words[index]) and U32_MASK
            val bigSigma0 = rotr32(a, 2) xor rotr32(a, 13) xor rotr32(a, 22)
            val maj = (a and b) or (c and (a or b))
            val t2 = (bigSigma0 + maj) and U32_MASK

            h = g
            g = f
            f = e
            e = (d + t1) and U32_MASK
            d = c
            c = b
            b = a
            a = (t1 + t2) and U32_MASK
        }
        return longArrayOf(a, b, c, d, e, f, g, h)
    }

    private fun sha256InitV2(prefix7: ByteArray): LongArray {
        val words = LongArray(64)
        words[14] = ((prefix7[0].toLong() and 0xFF) shl 16) or
            ((prefix7[1].toLong() and 0xFF) shl 8) or
            (prefix7[2].toLong() and 0xFF)
        words[15] = ((prefix7[3].toLong() and 0xFF) shl 24) or
            ((prefix7[4].toLong() and 0xFF) shl 16) or
            ((prefix7[5].toLong() and 0xFF) shl 8) or
            (prefix7[6].toLong() and 0xFF)

        for (index in 16 until 30) {
            var value = SHA256_SCHEDULE[index - 16]
            if (index - 2 >= 14) {
                val s1 = sigma1(words[index - 2])
                value += if (index == 16) (s1 xor SHA256_SIGMA1_ADJUSTMENT) else s1
            }
            if (index - 7 >= 14) {
                value += words[index - 7]
            }
            if (index - 15 >= 14) {
                val s0 = sigma0(words[index - 15])
                value += if (index == 29) (s0 xor SHA256_SIGMA0_ADJUSTMENT) else s0
            }
            words[index] = value and U32_MASK
        }

        words[30] = (
            sigma1(words[28]) +
                words[23] +
                sigma0(words[15]) +
                words[14] +
                SHA256_ADJUSTMENT -
                SHA256_ROUND_CONSTANTS[14]
            ) and U32_MASK

        expandSha256Schedule(words, firstWord = 31)
        val working = sha256Rounds(SHA256_STATE, words, firstRound = 14)
        return LongArray(8) { i -> (SHA256_INITIAL[i] + working[i]) and U32_MASK }
    }

    private fun sha256DigestV2(data: ByteArray): ByteArray {
        require(data.size >= 7) { "Token salt must contain at least seven bytes" }
        val totalLength = 57 + data.size
        val zeroPadLen = Math.floorMod(55 - totalLength, 64)

        val paddedOut = ByteArrayOutputStream(data.size - 7 + 1 + zeroPadLen + 8).apply {
            write(data, 7, data.size - 7)
            write(0x80)
            repeat(zeroPadLen) { write(0x00) }
            val bitLen = totalLength.toLong() * 8L
            for (shift in 56 downTo 0 step 8) {
                write(((bitLen ushr shift) and 0xFFL).toInt())
            }
        }
        val padded = paddedOut.toByteArray()

        var state = sha256InitV2(data.copyOfRange(0, 7))
        val words = LongArray(64)
        var offset = 0
        while (offset < padded.size) {
            for (i in 0 until 16) {
                val b = offset + i * 4
                words[i] = ((padded[b].toLong() and 0xFF) shl 24) or
                    ((padded[b + 1].toLong() and 0xFF) shl 16) or
                    ((padded[b + 2].toLong() and 0xFF) shl 8) or
                    (padded[b + 3].toLong() and 0xFF)
            }
            expandSha256Schedule(words, firstWord = 16)
            val working = sha256Rounds(state, words, firstRound = 0)
            state = LongArray(8) { i -> (state[i] + working[i]) and U32_MASK }
            offset += 64
        }

        val out = ByteArray(32)
        for (i in 0 until 8) {
            val w = state[i]
            out[i * 4] = ((w ushr 24) and 0xFFL).toByte()
            out[i * 4 + 1] = ((w ushr 16) and 0xFFL).toByte()
            out[i * 4 + 2] = ((w ushr 8) and 0xFFL).toByte()
            out[i * 4 + 3] = (w and 0xFFL).toByte()
        }
        return out
    }

    private fun wordsLe4Even(data: ByteArray): LongArray {
        if (data.isEmpty()) return LongArray(0)
        val padLen = Math.floorMod(-data.size, 4)
        val padded = ByteArray(data.size + padLen)
        data.copyInto(padded)
        val rawWords = padded.size / 4
        val evenWords = if (rawWords % 2 == 1) rawWords + 1 else rawWords
        val result = LongArray(evenWords)
        for (i in 0 until rawWords) {
            val b = i * 4
            result[i] = (padded[b].toLong() and 0xFF) or
                ((padded[b + 1].toLong() and 0xFF) shl 8) or
                ((padded[b + 2].toLong() and 0xFF) shl 16) or
                ((padded[b + 3].toLong() and 0xFF) shl 24)
        }
        return result
    }

    private fun readU32LE(bytes: ByteArray, offset: Int): Long =
        (bytes[offset].toLong() and 0xFF) or
            ((bytes[offset + 1].toLong() and 0xFF) shl 8) or
            ((bytes[offset + 2].toLong() and 0xFF) shl 16) or
            ((bytes[offset + 3].toLong() and 0xFF) shl 24)

    private fun packTwoU32LE(w0: Long, w1: Long): ByteArray = byteArrayOf(
        (w0 and 0xFFL).toByte(),
        ((w0 ushr 8) and 0xFFL).toByte(),
        ((w0 ushr 16) and 0xFFL).toByte(),
        ((w0 ushr 24) and 0xFFL).toByte(),
        (w1 and 0xFFL).toByte(),
        ((w1 ushr 8) and 0xFFL).toByte(),
        ((w1 ushr 16) and 0xFFL).toByte(),
        ((w1 ushr 24) and 0xFFL).toByte()
    )

    private fun cs64Digest(data: ByteArray, digest: ByteArray): Pair<Long, Long> {
        val keyA = readU32LE(digest, 0) or 1L
        val keyB = readU32LE(digest, 4) or 1L
        val factor0 = (keyA * CS64_FACTOR) and U32_MASK
        val factor1 = (keyB * CS64_FACTOR) and U32_MASK

        val prefixed = ByteArray(1 + data.size)
        prefixed[0] = 0
        data.copyInto(prefixed, destinationOffset = 1)
        val dataWords = wordsLe4Even(prefixed)

        val totalLen = CS64_COEFFICIENTS.size + dataWords.size
        val terms = LongArray(totalLen)
        val offsets = LongArray(totalLen)

        for (i in CS64_COEFFICIENTS.indices) {
            val (coeff, offset) = CS64_COEFFICIENTS[i]
            val factor = if (i % 2 == 0) factor0 else factor1
            terms[i] = (coeff * factor) and U32_MASK
            offsets[i] = offset and U32_MASK
        }

        for (i in dataWords.indices) {
            val word = dataWords[i]
            val key = if (i % 2 == 0) keyA else keyB
            val mult = if (i % 2 == 0) 0xEF0569FBL else 0xC31713DBL
            var term = (word * key) and U32_MASK
            var offset = (rol16(word) * mult) and U32_MASK
            if (i == 0) {
                term = (term + ((CS64_ADJUSTMENT0 * factor0) and U32_MASK)) and U32_MASK
                offset = (offset + CS64_ADJUSTMENT1) and U32_MASK
            }
            val dst = CS64_COEFFICIENTS.size + i
            terms[dst] = term
            offsets[dst] = offset
        }

        var swapAcc = 0L
        var swapLast = 0L
        var state = 0L
        var acc = 0L

        var index = 0
        while (index < totalLen) {
            val x = terms[index]
            val y = terms[index + 1]

            var t = rol16((offsets[index] + x) and U32_MASK)
            var q = (t * 0x76F50F34L) and U32_MASK
            swapAcc = (swapAcc + (((rol16(q) * 0xC3EFEA97L) and U32_MASK) + q)) and U32_MASK

            t = rol16((offsets[index + 1] + y) and U32_MASK)
            q = (t * 0x1881CE3CL) and U32_MASK
            swapLast = (((rol16(q) * 0x35BD1EC9L) and U32_MASK) + q) and U32_MASK
            swapAcc = (swapAcc + swapLast) and U32_MASK

            state = (((state * keyA) and U32_MASK) + x) and U32_MASK
            state = (rol16(state) * 0xCF98B111L) and U32_MASK
            state = (rol16(state) * 0x87085B9FL) and U32_MASK
            state = (rol16(state) * 0x12CEB96DL) and U32_MASK
            state = (rol16(state) * 0x257E1D83L) and U32_MASK
            acc = (acc + state) and U32_MASK

            t = (((state * keyB) and U32_MASK) + y) and U32_MASK
            t = (rol16(t) * 0xA27416F5L) and U32_MASK
            t = (rol16(t) * 0xD38396FFL) and U32_MASK
            state = (rol16((rol16(t) * 0x7C932B89L) and U32_MASK) * 0xBFA49F69L) and U32_MASK
            acc = (acc + state) and U32_MASK

            index += 2
        }

        return ((swapLast xor state) and U32_MASK) to ((swapAcc xor acc) and U32_MASK)
    }

    private fun bytesToUpperHex(bytes: ByteArray): String =
        bytes.joinToString(separator = "") { byte ->
            "%02X".format(Locale.US, byte)
        }
}
