package com.edgetts

import android.content.Context
import android.media.AudioAttributes
import android.media.MediaPlayer
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

/**
 * Reactive playback state exposed by [EdgeTtsPlayer].
 */
sealed interface PlaybackState {
    data object Idle : PlaybackState
    data class Synthesizing(val streamedBytes: Int = 0, val chunkCount: Int = 0) : PlaybackState
    data class Playing(
        val positionMs: Long,
        val durationMs: Long,
        val activeWordIndex: Int
    ) : PlaybackState
    data class Paused(
        val positionMs: Long,
        val durationMs: Long,
        val activeWordIndex: Int
    ) : PlaybackState
    data class Completed(val durationMs: Long) : PlaybackState
    data class Error(val message: String, val cause: Throwable? = null) : PlaybackState
}

/**
 * Ready-to-use Android audio player that pairs [EdgeTts] synthesis with Android [MediaPlayer]
 * and emits real-time playback progress + synchronized word-boundary indices.
 */
class EdgeTtsPlayer(
    context: Context,
    private val edgeTts: EdgeTts = EdgeTts.default
) {
    private val appContext = context.applicationContext
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    private val _state = MutableStateFlow<PlaybackState>(PlaybackState.Idle)
    val state: StateFlow<PlaybackState> = _state.asStateFlow()

    private val _lastResult = MutableStateFlow<SynthesisResult?>(null)
    val lastResult: StateFlow<SynthesisResult?> = _lastResult.asStateFlow()

    private val _lastAudioFile = MutableStateFlow<File?>(null)
    val lastAudioFile: StateFlow<File?> = _lastAudioFile.asStateFlow()

    private var mediaPlayer: MediaPlayer? = null
    private var activeJob: Job? = null
    private var tickerJob: Job? = null
    private var currentWordTimings: List<WordTiming> = emptyList()

    /**
     * Synthesizes [text] using [options] and begins immediate Android audio playback.
     * Returns the [SynthesisResult] once synthesis completes and playback starts.
     */
    suspend fun speak(
        text: String,
        options: TtsOptions = TtsOptions(),
        cacheFileName: String = "edge_tts_playback.mp3"
    ): SynthesisResult {
        stopInternal(resetToIdle = false)
        _state.value = PlaybackState.Synthesizing()

        return try {
            val result = withContext(Dispatchers.IO) {
                val audioBuffer = java.io.ByteArrayOutputStream()
                val words = mutableListOf<WordTiming>()
                val sentences = mutableListOf<WordTiming>()
                var latencyMs = 0L
                var chunks = 0

                edgeTts.stream(text, options).collect { event ->
                    when (event) {
                        is TtsEvent.AudioChunk -> {
                            audioBuffer.write(event.bytes)
                            chunks += 1
                            _state.value = PlaybackState.Synthesizing(
                                streamedBytes = audioBuffer.size(),
                                chunkCount = chunks
                            )
                        }
                        is TtsEvent.WordBoundary -> words.add(event.timing)
                        is TtsEvent.SentenceBoundary -> sentences.add(event.timing)
                        is TtsEvent.Completed -> {
                            latencyMs = event.latencyMs
                            chunks = event.chunkCount
                        }
                    }
                }

                val bytes = audioBuffer.toByteArray()
                if (bytes.isEmpty()) throw EdgeTtsException.NoAudioReceivedException()

                SynthesisResult(
                    audioBytes = bytes,
                    wordTimings = words,
                    sentenceTimings = sentences,
                    latencyMs = latencyMs,
                    chunkCount = chunks
                )
            }

            val outputDir = File(appContext.cacheDir, "edgetts").apply { mkdirs() }
            val mp3File = File(outputDir, cacheFileName)
            withContext(Dispatchers.IO) {
                result.writeMp3(mp3File)
            }

            currentWordTimings = result.wordTimings
            _lastResult.value = result
            _lastAudioFile.value = mp3File

            playFile(mp3File)
            result
        } catch (ce: CancellationException) {
            _state.value = PlaybackState.Idle
            throw ce
        } catch (t: Throwable) {
            _state.value = PlaybackState.Error(
                message = t.message ?: "Edge TTS playback failed.",
                cause = t
            )
            throw t
        }
    }

    /** Convenience DSL overload for one-line synthesis + playback. */
    suspend fun speak(
        text: String,
        cacheFileName: String = "edge_tts_playback.mp3",
        configure: TtsOptions.Builder.() -> Unit
    ): SynthesisResult = speak(
        text = text,
        options = TtsOptions.Builder().apply(configure).build(),
        cacheFileName = cacheFileName
    )

    /** Launches [speak] asynchronously on this player's lifecycle scope. */
    fun speakAsync(
        text: String,
        options: TtsOptions = TtsOptions(),
        onResult: ((SynthesisResult) -> Unit)? = null,
        onError: ((Throwable) -> Unit)? = null
    ) {
        activeJob?.cancel()
        activeJob = scope.launch {
            runCatching { speak(text, options) }
                .onSuccess { onResult?.invoke(it) }
                .onFailure { if (it !is CancellationException) onError?.invoke(it) }
        }
    }

    fun pause() {
        val player = mediaPlayer ?: return
        if (player.isPlaying) {
            player.pause()
            tickerJob?.cancel()
            val pos = player.currentPosition.toLong()
            val dur = player.duration.toLong().coerceAtLeast(1L)
            _state.value = PlaybackState.Paused(
                positionMs = pos,
                durationMs = dur,
                activeWordIndex = findActiveWordIndex(pos)
            )
        }
    }

    fun resume() {
        val player = mediaPlayer ?: return
        if (!player.isPlaying) {
            player.start()
            startPositionTicker()
        }
    }

    fun replay() {
        val file = _lastAudioFile.value ?: return
        if (file.exists()) {
            playFile(file)
        }
    }

    fun seekTo(positionMs: Long) {
        val player = mediaPlayer ?: return
        val clamped = positionMs.coerceIn(0L, player.duration.toLong().coerceAtLeast(0L))
        player.seekTo(clamped.toInt())
        val dur = player.duration.toLong().coerceAtLeast(1L)
        val activeIdx = findActiveWordIndex(clamped)
        _state.value = if (player.isPlaying) {
            PlaybackState.Playing(clamped, dur, activeIdx)
        } else {
            PlaybackState.Paused(clamped, dur, activeIdx)
        }
    }

    fun stop() {
        activeJob?.cancel()
        stopInternal(resetToIdle = true)
    }

    /** Releases underlying [MediaPlayer] and cancels active coroutines. Call in `onCleared()` or `onDestroy()`. */
    fun release() {
        stop()
        scope.cancel()
    }

    private fun playFile(file: File) {
        releaseMediaPlayerOnly()
        val player = MediaPlayer().apply {
            setAudioAttributes(
                AudioAttributes.Builder()
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .build()
            )
            setDataSource(file.absolutePath)
            setOnCompletionListener { mp ->
                tickerJob?.cancel()
                _state.value = PlaybackState.Completed(durationMs = mp.duration.toLong().coerceAtLeast(0L))
            }
            setOnErrorListener { _, what, extra ->
                tickerJob?.cancel()
                _state.value = PlaybackState.Error("MediaPlayer error (code=$what, extra=$extra)")
                true
            }
            prepare()
            start()
        }
        mediaPlayer = player
        startPositionTicker()
    }

    private fun startPositionTicker() {
        tickerJob?.cancel()
        tickerJob = scope.launch {
            while (isActive) {
                val player = mediaPlayer ?: break
                if (!player.isPlaying) break
                val pos = player.currentPosition.toLong()
                val dur = player.duration.toLong().coerceAtLeast(1L)
                _state.value = PlaybackState.Playing(
                    positionMs = pos,
                    durationMs = dur,
                    activeWordIndex = findActiveWordIndex(pos)
                )
                delay(40L)
            }
        }
    }

    private fun findActiveWordIndex(positionMs: Long): Int {
        if (currentWordTimings.isEmpty()) return -1
        for (i in currentWordTimings.indices) {
            val timing = currentWordTimings[i]
            if (positionMs in timing.offsetMs..timing.endMs) {
                return i
            }
        }
        // Fallback to the latest word whose offset has already passed
        return currentWordTimings.indexOfLast { positionMs >= it.offsetMs }
    }

    private fun stopInternal(resetToIdle: Boolean) {
        tickerJob?.cancel()
        releaseMediaPlayerOnly()
        if (resetToIdle) {
            _state.value = PlaybackState.Idle
        }
    }

    private fun releaseMediaPlayerOnly() {
        mediaPlayer?.runCatching {
            if (isPlaying) stop()
            reset()
            release()
        }
        mediaPlayer = null
    }
}
