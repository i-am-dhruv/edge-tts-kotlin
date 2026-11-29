package com.edgetts

import android.content.Context
import kotlinx.coroutines.flow.Flow
import okhttp3.OkHttpClient
import java.io.File
import java.util.concurrent.TimeUnit

/**
 * Effortless primary entry point for EdgeTTS in Kotlin & Android apps.
 *
 * ### Quick Start
 * ```kotlin
 * // 1. Synthesize MP3 + SRT file in one suspend call
 * EdgeTts.saveToFile(
 *     text = "Namaste! Welcome to EdgeTTS for Kotlin.",
 *     audioFile = File(cacheDir, "speech.mp3"),
 *     subtitleFile = File(cacheDir, "speech.srt")
 * ) {
 *     voice = "hi-IN-SwaraNeural"
 *     rate = "+10%"
 * }
 *
 * // 2. Or stream raw MP3 bytes & WordBoundary events as a Kotlin Flow
 * EdgeTts.stream("Hello world!").collect { event ->
 *     when (event) {
 *         is TtsEvent.AudioChunk -> { /* stream bytes */ }
 *         is TtsEvent.WordBoundary -> { /* sync word highlights */ }
 *         is TtsEvent.Completed -> { /* done */ }
 *         else -> Unit
 *     }
 * }
 *
 * // 3. Or speak immediately on Android using EdgeTtsPlayer
 * val player = EdgeTts.createPlayer(context)
 * player.speak("Hello from Android!") { voice = "en-US-AriaNeural" }
 * ```
 */
class EdgeTts(
    val config: EdgeTtsConfig = EdgeTtsConfig(),
    httpClient: OkHttpClient? = null
) {
    private val sharedHttpClient: OkHttpClient = httpClient ?: OkHttpClient.Builder()
        .connectTimeout(config.connectTimeoutMs, TimeUnit.MILLISECONDS)
        .readTimeout(config.readTimeoutMs, TimeUnit.MILLISECONDS)
        .pingInterval(20, TimeUnit.SECONDS)
        .build()

    val voicesManager: VoicesManager = VoicesManager(config = config, httpClient = sharedHttpClient)

    /** Creates a [Communicate] session configured with a Kotlin DSL block. */
    fun communicate(
        text: String,
        configure: TtsOptions.Builder.() -> Unit = {}
    ): Communicate = Communicate(
        text = text,
        options = TtsOptions.Builder().apply(configure).build(),
        config = config,
        httpClient = sharedHttpClient
    )

    /** Creates a [Communicate] session using an explicit [TtsOptions] object. */
    fun communicate(
        text: String,
        options: TtsOptions
    ): Communicate = Communicate(
        text = text,
        options = options,
        config = config,
        httpClient = sharedHttpClient
    )

    /** Streams audio chunks and word timestamps as a cold [Flow]. */
    fun stream(
        text: String,
        options: TtsOptions = TtsOptions()
    ): Flow<TtsEvent> = communicate(text, options).stream()

    /** Streams audio chunks and word timestamps using Kotlin DSL options. */
    fun stream(
        text: String,
        configure: TtsOptions.Builder.() -> Unit
    ): Flow<TtsEvent> = communicate(text, configure).stream()

    /** Synthesizes the complete audio and word timings into memory. */
    suspend fun synthesize(
        text: String,
        options: TtsOptions = TtsOptions()
    ): SynthesisResult = communicate(text, options).synthesize()

    /** Synthesizes the complete audio and word timings using Kotlin DSL options. */
    suspend fun synthesize(
        text: String,
        configure: TtsOptions.Builder.() -> Unit
    ): SynthesisResult = communicate(text, configure).synthesize()

    /** Synthesizes speech directly into an MP3 file and optional SRT/VTT subtitle file. */
    suspend fun saveToFile(
        text: String,
        audioFile: File,
        subtitleFile: File? = null,
        subtitleFormat: SubtitleFormat = SubtitleFormat.SRT,
        options: TtsOptions = TtsOptions()
    ): SynthesisResult = communicate(text, options).save(
        audioFile = audioFile,
        subtitleFile = subtitleFile,
        subtitleFormat = subtitleFormat
    )

    /** Synthesizes speech directly into files using Kotlin DSL options. */
    suspend fun saveToFile(
        text: String,
        audioFile: File,
        subtitleFile: File? = null,
        subtitleFormat: SubtitleFormat = SubtitleFormat.SRT,
        configure: TtsOptions.Builder.() -> Unit
    ): SynthesisResult = communicate(text, configure).save(
        audioFile = audioFile,
        subtitleFile = subtitleFile,
        subtitleFormat = subtitleFormat
    )

    /** Returns the full catalog of Microsoft Edge neural voices (cached after first fetch). */
    suspend fun listVoices(forceRefresh: Boolean = false): List<Voice> =
        voicesManager.listVoices(forceRefresh = forceRefresh)

    /** Finds voices matching optional locale, language, gender, or free-text query filters. */
    suspend fun findVoices(
        locale: String? = null,
        language: String? = null,
        gender: String? = null,
        query: String? = null,
        forceRefresh: Boolean = false
    ): List<Voice> = voicesManager.find(
        locale = locale,
        language = language,
        gender = gender,
        query = query,
        forceRefresh = forceRefresh
    )

    /** Creates an Android [EdgeTtsPlayer] bound to this [EdgeTts] instance. */
    fun createPlayer(context: Context): EdgeTtsPlayer = EdgeTtsPlayer(
        context = context.applicationContext,
        edgeTts = this
    )

    companion object {
        /** Ready-to-use default singleton client for zero-boilerplate Kotlin integration. */
        val default: EdgeTts by lazy { EdgeTts() }

        fun communicate(
            text: String,
            configure: TtsOptions.Builder.() -> Unit = {}
        ): Communicate = default.communicate(text, configure)

        fun stream(
            text: String,
            options: TtsOptions = TtsOptions()
        ): Flow<TtsEvent> = default.stream(text, options)

        fun stream(
            text: String,
            configure: TtsOptions.Builder.() -> Unit
        ): Flow<TtsEvent> = default.stream(text, configure)

        suspend fun synthesize(
            text: String,
            options: TtsOptions = TtsOptions()
        ): SynthesisResult = default.synthesize(text, options)

        suspend fun synthesize(
            text: String,
            configure: TtsOptions.Builder.() -> Unit
        ): SynthesisResult = default.synthesize(text, configure)

        suspend fun saveToFile(
            text: String,
            audioFile: File,
            subtitleFile: File? = null,
            subtitleFormat: SubtitleFormat = SubtitleFormat.SRT,
            configure: TtsOptions.Builder.() -> Unit = {}
        ): SynthesisResult = default.saveToFile(
            text = text,
            audioFile = audioFile,
            subtitleFile = subtitleFile,
            subtitleFormat = subtitleFormat,
            configure = configure
        )

        suspend fun listVoices(forceRefresh: Boolean = false): List<Voice> =
            default.listVoices(forceRefresh = forceRefresh)

        suspend fun findVoices(
            locale: String? = null,
            language: String? = null,
            gender: String? = null,
            query: String? = null,
            forceRefresh: Boolean = false
        ): List<Voice> = default.findVoices(
            locale = locale,
            language = language,
            gender = gender,
            query = query,
            forceRefresh = forceRefresh
        )

        fun createPlayer(context: Context): EdgeTtsPlayer = default.createPlayer(context)
    }
}
