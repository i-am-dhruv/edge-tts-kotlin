package com.edgetts

import com.edgetts.internal.EdgeTtsProtocol
import com.edgetts.internal.ParsedTextFrame
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Core synthesis session mirroring Python's `edge_tts.Communicate`.
 *
 * Example:
 * ```kotlin
 * val communicate = Communicate("Hello from Kotlin!", TtsOptions(voice = "en-US-AriaNeural"))
 * communicate.save(File(cacheDir, "hello.mp3"), File(cacheDir, "hello.srt"))
 * ```
 */
class Communicate(
    val text: String,
    val options: TtsOptions = TtsOptions(),
    private val config: EdgeTtsConfig = EdgeTtsConfig(),
    private val httpClient: OkHttpClient = defaultWebSocketClient(config)
) {
    /**
     * Streams synthesized MP3 audio chunks and synchronized word/sentence boundary timestamps
     * as a cold Kotlin [Flow].
     */
    fun stream(): Flow<TtsEvent> = flow {
        val chunks = EdgeTtsProtocol.splitTextByByteLength(text)
        if (chunks.isEmpty()) {
            throw EdgeTtsException.NoAudioReceivedException("Input text is blank.")
        }

        val startTimeNs = System.nanoTime()
        var totalBytes = 0
        var totalAudioChunks = 0
        var totalWords = 0
        var offsetCompensationMs = 0L

        for (escapedChunk in chunks) {
            var lastEndMsForChunk = offsetCompensationMs
            var receivedAudioForChunk = false

            streamSingleChunkWithRetry(
                escapedChunk = escapedChunk,
                offsetCompensationMs = offsetCompensationMs
            ).collect { event ->
                when (event) {
                    is TtsEvent.AudioChunk -> {
                        receivedAudioForChunk = true
                        totalBytes += event.bytes.size
                        totalAudioChunks += 1
                    }
                    is TtsEvent.WordBoundary -> {
                        totalWords += 1
                        if (event.timing.endMs > lastEndMsForChunk) {
                            lastEndMsForChunk = event.timing.endMs
                        }
                    }
                    is TtsEvent.SentenceBoundary -> {
                        if (event.timing.endMs > lastEndMsForChunk) {
                            lastEndMsForChunk = event.timing.endMs
                        }
                    }
                    is TtsEvent.Completed -> Unit
                }
                emit(event)
            }

            if (!receivedAudioForChunk) {
                throw EdgeTtsException.NoAudioReceivedException()
            }

            // Microsoft Edge adds ~875ms padding between independent SSML turns
            offsetCompensationMs = lastEndMsForChunk + 875L
        }

        val elapsedMs = (System.nanoTime() - startTimeNs) / 1_000_000L
        emit(
            TtsEvent.Completed(
                totalBytes = totalBytes,
                chunkCount = totalAudioChunks,
                wordCount = totalWords,
                latencyMs = elapsedMs
            )
        )
    }.flowOn(Dispatchers.IO)

    /**
     * Collects the complete audio stream and word/sentence timestamps into a [SynthesisResult].
     */
    suspend fun synthesize(): SynthesisResult = withContext(Dispatchers.IO) {
        val audioBuffer = ByteArrayOutputStream()
        val words = mutableListOf<WordTiming>()
        val sentences = mutableListOf<WordTiming>()
        var latencyMs = 0L
        var chunkCount = 0

        stream().collect { event ->
            when (event) {
                is TtsEvent.AudioChunk -> {
                    audioBuffer.write(event.bytes)
                    chunkCount += 1
                }
                is TtsEvent.WordBoundary -> words.add(event.timing)
                is TtsEvent.SentenceBoundary -> sentences.add(event.timing)
                is TtsEvent.Completed -> {
                    latencyMs = event.latencyMs
                    chunkCount = event.chunkCount
                }
            }
        }

        val bytes = audioBuffer.toByteArray()
        if (bytes.isEmpty()) {
            throw EdgeTtsException.NoAudioReceivedException()
        }

        SynthesisResult(
            audioBytes = bytes,
            wordTimings = words,
            sentenceTimings = sentences,
            latencyMs = latencyMs,
            chunkCount = chunkCount
        )
    }

    /**
     * Synthesizes speech and writes the MP3 audio (and optional SRT/VTT subtitle file) to disk.
     */
    suspend fun save(
        audioFile: File,
        subtitleFile: File? = null,
        subtitleFormat: SubtitleFormat = SubtitleFormat.SRT,
        wordsPerCue: Int = 8
    ): SynthesisResult = withContext(Dispatchers.IO) {
        val result = synthesize()
        result.writeMp3(audioFile)
        if (subtitleFile != null) {
            when (subtitleFormat) {
                SubtitleFormat.SRT -> result.writeSrt(subtitleFile, wordsPerCue = wordsPerCue)
                SubtitleFormat.VTT -> result.writeVtt(subtitleFile, wordsPerCue = wordsPerCue)
            }
        }
        result
    }

    private fun streamSingleChunkWithRetry(
        escapedChunk: String,
        offsetCompensationMs: Long
    ): Flow<TtsEvent> = flow {
        var lastError: Throwable? = null

        for (baseWssUrl in config.wssUrls) {
            for (attempt in 0..1) {
                val collectedOrFailed = runCatching {
                    streamSingleSocket(
                        baseWssUrl = baseWssUrl,
                        escapedChunk = escapedChunk,
                        offsetCompensationMs = offsetCompensationMs,
                        allowClockSkewRetry = (attempt == 0)
                    ).collect { event ->
                        emit(event)
                    }
                }
                if (collectedOrFailed.isSuccess) {
                    return@flow
                }
                val err = collectedOrFailed.exceptionOrNull()
                if (err is ClockSkewRetrySignal && attempt == 0) {
                    continue
                }
                lastError = if (err is ClockSkewRetrySignal) {
                    EdgeTtsException.AuthTokenException(
                        httpCode = 403,
                        message = "Edge TTS rejected handshake (HTTP 403) after clock-skew sync."
                    )
                } else {
                    err
                }
                // Try next configured endpoint on handshake auth failure
                if (lastError is EdgeTtsException.AuthTokenException) {
                    break
                }
                throw (lastError ?: EdgeTtsException.NetworkException("WebSocket synthesis failed."))
            }
        }

        throw (lastError ?: EdgeTtsException.NetworkException("All Edge TTS endpoints failed."))
    }

    private class ClockSkewRetrySignal : Exception("Clock skew adjusted; retrying request.")

    private fun streamSingleSocket(
        baseWssUrl: String,
        escapedChunk: String,
        offsetCompensationMs: Long,
        allowClockSkewRetry: Boolean
    ): Flow<TtsEvent> = callbackFlow {
        val connectionId = EdgeTtsProtocol.generateConnectionId()
        val token = config.tokenProvider.generate(
            nowEpochSeconds = System.currentTimeMillis() / 1000.0,
            clockSkewSeconds = EdgeDrm.currentClockSkewSeconds()
        )

        // OkHttp HttpUrl builder requires https:// scheme; convert back to wss:// after building query params
        val httpsBase = baseWssUrl.replaceFirst("wss://", "https://")
        val builtHttpUrl = httpsBase.toHttpUrl().newBuilder()
            .addQueryParameter("TrustedClientToken", config.trustedClientToken)
            .addQueryParameter("ConnectionId", connectionId)
            .addQueryParameter("Sec-MS-GEC", token.secMsGec)
            .addQueryParameter("Sec-MS-GEC-Version", token.secMsGecVersion)
            .build()
        val wsUrl = builtHttpUrl.toString().replaceFirst("https://", "wss://")

        val requestBuilder = Request.Builder()
            .url(wsUrl)
            .header("Pragma", "no-cache")
            .header("Cache-Control", "no-cache")
            .header("Origin", "chrome-extension://jdiccldimpdaibmpdkjnbmckianbfold")
            .header("Accept-Encoding", "gzip, deflate, br, zstd")
            .header("Accept-Language", "en-US,en;q=0.9")
            .header("User-Agent", config.defaultUserAgent())
            .header("Cookie", "muid=${EdgeDrm.generateMuid()};")

        config.customHeaders.forEach { (k, v) -> requestBuilder.header(k, v) }

        val finished = AtomicBoolean(false)

        val webSocket = httpClient.newWebSocket(
            requestBuilder.build(),
            object : WebSocketListener() {
                override fun onOpen(webSocket: WebSocket, response: Response) {
                    val configFrame = EdgeTtsProtocol.buildSpeechConfigFrame(
                        outputFormat = config.outputFormat,
                        boundaryMode = options.boundaryMode
                    )
                    val ssmlFrame = EdgeTtsProtocol.buildSsmlFrame(
                        requestId = EdgeTtsProtocol.generateConnectionId(),
                        escapedChunkText = escapedChunk,
                        options = options
                    )
                    webSocket.send(configFrame)
                    webSocket.send(ssmlFrame)
                }

                override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
                    if (finished.get()) return
                    val audio = EdgeTtsProtocol.parseBinaryAudioFrame(bytes.toByteArray())
                    if (audio != null && audio.isNotEmpty()) {
                        trySend(TtsEvent.AudioChunk(audio))
                    }
                }

                override fun onMessage(webSocket: WebSocket, text: String) {
                    if (finished.get()) return
                    val parsedFrames = EdgeTtsProtocol.parseTextFrame(text, offsetCompensationMs)
                    for (frame in parsedFrames) {
                        when (frame) {
                            is ParsedTextFrame.WordBoundaryFrame -> {
                                trySend(TtsEvent.WordBoundary(frame.timing))
                            }
                            is ParsedTextFrame.SentenceBoundaryFrame -> {
                                trySend(TtsEvent.SentenceBoundary(frame.timing))
                            }
                            ParsedTextFrame.TurnEnd -> {
                                if (finished.compareAndSet(false, true)) {
                                    webSocket.close(1000, "Synthesis complete")
                                    close()
                                }
                            }
                            ParsedTextFrame.TurnStart,
                            ParsedTextFrame.Ignored -> Unit
                        }
                    }
                }

                override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                    if (finished.compareAndSet(false, true)) {
                        close()
                    }
                }

                override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                    if (!finished.compareAndSet(false, true)) return
                    val code = response?.code
                    if (code == 403) {
                        if (allowClockSkewRetry && EdgeDrm.handleClientResponseError(response.header("Date"))) {
                            close(ClockSkewRetrySignal())
                            return
                        }
                        close(
                            EdgeTtsException.AuthTokenException(
                                httpCode = 403,
                                message = "Edge TTS rejected handshake (HTTP 403) at ${builtHttpUrl.host}.",
                                cause = t
                            )
                        )
                        return
                    }
                    close(
                        EdgeTtsException.NetworkException(
                            message = "WebSocket error (${code ?: "no response"}): ${t.message ?: "connection failed"}",
                            cause = t
                        )
                    )
                }
            }
        )

        awaitClose {
            if (finished.compareAndSet(false, true)) {
                webSocket.cancel()
            }
        }
    }

    companion object {
        internal fun defaultWebSocketClient(config: EdgeTtsConfig): OkHttpClient = OkHttpClient.Builder()
            .connectTimeout(config.connectTimeoutMs, TimeUnit.MILLISECONDS)
            .readTimeout(config.readTimeoutMs, TimeUnit.MILLISECONDS)
            .pingInterval(20, TimeUnit.SECONDS)
            .build()
    }
}
