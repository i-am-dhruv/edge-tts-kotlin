# EdgeTTS Kotlin

[![JitPack](https://jitpack.io/v/i-am-dhruv/edge-tts-kotlin.svg)](https://jitpack.io/#i-am-dhruv/edge-tts-kotlin)
[![API](https://img.shields.io/badge/API-24%2B-brightgreen.svg)](https://android-arsenal.com/api?level=24)
[![License: MIT](https://img.shields.io/badge/License-MIT-blue.svg)](LICENSE)

A standalone, idiomatic **Kotlin Android library** for Microsoft Edge's online neural Text-to-Speech service (inspired by Python's `edge-tts`). Synthesize realistic neural speech in 300+ voices across 100+ languages with **no API key required**, complete with Coroutines/Flow streaming, real-time word-boundary timestamps, SRT/WebVTT subtitle generation, and a ready-to-use Android audio player.

---

## Features

- **Zero API Key Required** — Uses Microsoft Edge Read Aloud neural TTS endpoints with built-in DRM token generation (`Sec-MS-GEC` v2) and automatic clock-skew recovery.
- **Idiomatic Kotlin API & DSL** — One-line `suspend` functions, Kotlin DSL builders, and cold `Flow<TtsEvent>` streaming.
- **Built-in Android Player (`EdgeTtsPlayer`)** — Instant playback backed by `MediaPlayer` with reactive `StateFlow<PlaybackState>`, seek/pause/resume/replay, and real-time active word index for karaoke-style word highlighting.
- **Voice Discovery & Filtering (`VoicesManager`)** — Fetch and cache the full Microsoft Edge voice catalog and filter by locale, language, gender, personality, or search query.
- **SSML Prosody Controls** — Customize speaking `rate`, `pitch`, and `volume`, plus automatic UTF-8 byte-safe chunking and XML escaping for long texts (including Hindi/Devanagari, CJK, and emojis).
- **Subtitle Export (`SubMaker`)** — Generate synchronized `.srt` (SubRip) and `.vtt` (WebVTT) subtitles from word or sentence boundaries.
- **R8 / ProGuard Ready** — Consumer ProGuard rules for Moshi reflection models and `INTERNET` permission are automatically merged via the AAR.

---

## Requirements

- **Android minSdk:** `24` (Android 7.0+)
- **Java / JVM Target:** `11` or higher
- **Kotlin Coroutines**

---

## Installation (JitPack)

### Step 1: Add the JitPack repository

In your root `settings.gradle.kts`:

```kotlin
dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        google()
        mavenCentral()
        maven { url = uri("https://jitpack.io") }
    }
}
```

### Step 2: Add the dependency

In your module's `build.gradle.kts`:

```kotlin
dependencies {
    implementation("com.github.i-am-dhruv:edge-tts-kotlin:v1.0.0")
}
```

> **Manifest Note:** `android.permission.INTERNET` is automatically merged from the library manifest. You do not need to declare any extra permissions or ProGuard rules.

---

## Quick Start

### 1. Speak Directly on Android (`EdgeTtsPlayer`)

The fastest way to synthesize and play audio in an Android app:

```kotlin
import com.edgetts.EdgeTts
import com.edgetts.TtsOptions

val player = EdgeTts.createPlayer(context)

// Call inside a coroutine scope (e.g., viewModelScope.launch)
player.speak("Namaste! Welcome to EdgeTTS for Kotlin.") {
    voice = "hi-IN-SwaraNeural"
    rate = "+10%"
    pitch = "+0Hz"
    volume = "+0%"
}

// Playback controls
player.pause()
player.resume()
player.seekTo(2_000L) // Seek to 2 seconds
player.replay()
player.stop()

// Always release in ViewModel.onCleared() or Activity.onDestroy()
player.release()
```

Or use the non-suspend callback helper `speakAsync`:

```kotlin
player.speakAsync(
    text = "Hello from Android!",
    options = TtsOptions(voice = "en-US-AriaNeural", rate = "+5%"),
    onResult = { result -> println("Synthesized ${result.audioBytes.size} bytes") },
    onError = { error -> error.printStackTrace() }
)
```

---

### 2. Synthesize to MP3 & Subtitles (`.srt` / `.vtt`)

Save audio and synchronized subtitles straight to disk in one suspend call:

```kotlin
import com.edgetts.EdgeTts
import com.edgetts.SubtitleFormat
import java.io.File

val result = EdgeTts.saveToFile(
    text = "EdgeTTS Kotlin makes neural speech synthesis effortless on Android.",
    audioFile = File(context.cacheDir, "speech.mp3"),
    subtitleFile = File(context.cacheDir, "speech.srt"),
    subtitleFormat = SubtitleFormat.SRT // or SubtitleFormat.VTT
) {
    voice = "en-US-AriaNeural"
    ratePercent(10)   // "+10%"
    pitchHz(-5)       // "-5Hz"
    volumePercent(0)  // "+0%"
}

println("Duration: ${result.totalDurationMs} ms, Words: ${result.wordTimings.size}")
```

---

### 3. Synthesize In-Memory (`ByteArray` + Timings)

If you want raw MP3 bytes and subtitle strings in memory without writing to disk first:

```kotlin
val result = EdgeTts.synthesize("Hello world!") {
    voice = "en-US-GuyNeural"
    rate = "+0%"
}

val mp3Bytes: ByteArray = result.audioBytes
val srtText: String = result.toSrt(wordsPerCue = 8)
val vttText: String = result.toVtt(wordsPerCue = 8)

// Optional manual file export later
result.writeMp3(File(context.cacheDir, "output.mp3"))
result.writeSrt(File(context.cacheDir, "output.srt"))
result.writeVtt(File(context.cacheDir, "output.vtt"))
```

---

### 4. Real-Time Streaming with Kotlin `Flow`

Stream raw MP3 chunks and live `WordBoundary` / `SentenceBoundary` events as they arrive over WebSocket:

```kotlin
import com.edgetts.BoundaryMode
import com.edgetts.EdgeTts
import com.edgetts.SubMaker
import com.edgetts.TtsEvent
import java.io.ByteArrayOutputStream

val audioBuffer = ByteArrayOutputStream()
val subMaker = SubMaker()

EdgeTts.stream("Streaming neural speech with live word timings.") {
    voice = "en-US-AriaNeural"
    boundaryMode = BoundaryMode.WORD // or BoundaryMode.SENTENCE
}.collect { event ->
    when (event) {
        is TtsEvent.AudioChunk -> {
            audioBuffer.write(event.bytes)
        }
        is TtsEvent.WordBoundary -> {
            subMaker.feed(event)
            println("Word '${event.timing.text}' at ${event.timing.offsetMs}ms")
        }
        is TtsEvent.SentenceBoundary -> {
            subMaker.feed(event)
        }
        is TtsEvent.Completed -> {
            println("Done! ${event.totalBytes} bytes in ${event.latencyMs}ms")
        }
    }
}

val srt = subMaker.toSrt(wordsPerCue = 6)
```

---

### 5. Voice Discovery & Filtering

Fetch the full online neural voice catalog (automatically cached in memory after the first request) and search/filter voices:

```kotlin
import com.edgetts.EdgeTts
import com.edgetts.VoicesManager

// Load all voices (cached; pass forceRefresh = true to re-fetch)
val allVoices = EdgeTts.listVoices()

// Filter by language, locale, gender, or free-text query
val hindiVoices = EdgeTts.findVoices(language = "hi")
val usFemaleVoices = EdgeTts.findVoices(locale = "en-US", gender = "Female")
val cheerfulVoices = EdgeTts.findVoices(query = "cheerful")

hindiVoices.forEach { voice ->
    println("${voice.displayName} (${voice.shortName}) - ${voice.gender}, ${voice.locale}")
}

// Pure in-memory filtering on an already fetched list
val filtered = VoicesManager.filter(
    voices = allVoices,
    language = "en",
    gender = "Male",
    query = "news"
)
```

---

## Jetpack Compose + ViewModel Example (With Live Word Highlighting)

```kotlin
import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.edgetts.EdgeTts
import com.edgetts.PlaybackState
import com.edgetts.TtsOptions
import kotlinx.coroutines.launch

class SpeechViewModel(application: Application) : AndroidViewModel(application) {
    private val player = EdgeTts.createPlayer(application)

    val playbackState = player.state
    val lastResult = player.lastResult

    fun speak(text: String, voice: String = "en-US-AriaNeural", ratePercent: Int = 0) {
        viewModelScope.launch {
            runCatching {
                player.speak(
                    text = text,
                    options = TtsOptions.fromSliders(
                        voice = voice,
                        ratePercent = ratePercent,
                        pitchHz = 0,
                        volumePercent = 0
                    )
                )
            }
        }
    }

    fun pause() = player.pause()
    fun resume() = player.resume()
    fun stop() = player.stop()

    override fun onCleared() {
        super.onCleared()
        player.release()
    }
}
```

In your Composable:

```kotlin
@Composable
fun SpeechScreen(viewModel: SpeechViewModel) {
    val state by viewModel.playbackState.collectAsStateWithLifecycle()
    val result by viewModel.lastResult.collectAsStateWithLifecycle()

    val activeWordIndex = when (val s = state) {
        is PlaybackState.Playing -> s.activeWordIndex
        is PlaybackState.Paused -> s.activeWordIndex
        else -> -1
    }

    Column {
        Button(onClick = { viewModel.speak("Hello Jetpack Compose with EdgeTTS!") }) {
            Text("Speak")
        }

        when (val s = state) {
            is PlaybackState.Synthesizing -> Text("Streaming audio (${s.streamedBytes} bytes)...")
            is PlaybackState.Playing -> Text("Playing: ${s.positionMs} / ${s.durationMs} ms")
            is PlaybackState.Paused -> Text("Paused at ${s.positionMs} ms")
            is PlaybackState.Completed -> Text("Finished (${s.durationMs} ms)")
            is PlaybackState.Error -> Text("Error: ${s.message}")
            PlaybackState.Idle -> Text("Ready")
        }

        val words = result?.wordTimings.orEmpty()
        if (words.isNotEmpty()) {
            val activeWord = words.getOrNull(activeWordIndex)?.text.orEmpty()
            Text("Now speaking: $activeWord")
        }
    }
}
```

---

## Configuration & Advanced Usage

### Prosody Options (`TtsOptions`)

| Parameter | Format | Default | Example |
| :--- | :--- | :--- | :--- |
| `voice` | Voice `shortName` | `"en-US-AriaNeural"` | `"hi-IN-SwaraNeural"`, `"en-GB-SoniaNeural"` |
| `rate` | Signed percentage | `"+0%"` | `"+25%"`, `"-15%"` |
| `volume` | Signed percentage | `"+0%"` | `"+10%"`, `"-20%"` |
| `pitch` | Signed Hertz | `"+0Hz"` | `"+12Hz"`, `"-10Hz"` |
| `boundaryMode` | `BoundaryMode` | `BoundaryMode.WORD` | `BoundaryMode.WORD`, `BoundaryMode.SENTENCE` |

> You can also construct `TtsOptions` from integer slider values using `TtsOptions.fromSliders(voice, ratePercent, pitchHz, volumePercent)`.

### Custom `EdgeTtsConfig` & `OkHttpClient`

```kotlin
import com.edgetts.EdgeTts
import com.edgetts.EdgeTtsConfig
import okhttp3.OkHttpClient
import java.util.concurrent.TimeUnit

val customHttp = OkHttpClient.Builder()
    .connectTimeout(20, TimeUnit.SECONDS)
    .readTimeout(90, TimeUnit.SECONDS)
    .build()

val edgeTts = EdgeTts(
    config = EdgeTtsConfig(
        connectTimeoutMs = 20_000L,
        readTimeoutMs = 90_000L,
        outputFormat = "audio-24khz-48kbitrate-mono-mp3",
        customHeaders = mapOf("X-Custom-Header" to "value")
    ),
    httpClient = customHttp
)

val result = edgeTts.synthesize("Using a custom configured EdgeTts instance.")
```

### Low-Level `Communicate` API

Mirrors Python's `edge_tts.Communicate`:

```kotlin
import com.edgetts.Communicate
import com.edgetts.TtsOptions

val session = Communicate(
    text = "Direct Communicate session example.",
    options = TtsOptions(voice = "en-US-JennyNeural", rate = "+5%")
)

session.save(
    audioFile = File(cacheDir, "out.mp3"),
    subtitleFile = File(cacheDir, "out.srt"),
    wordsPerCue = 8
)
```

---

## Error Handling

All library failures are wrapped in the sealed `EdgeTtsException` hierarchy for clean `when` handling:

```kotlin
import com.edgetts.EdgeTts
import com.edgetts.EdgeTtsException

try {
    EdgeTts.synthesize("Hello!") { voice = "en-US-AriaNeural" }
} catch (e: EdgeTtsException) {
    when (e) {
        is EdgeTtsException.NetworkException -> {
            // Offline, DNS failure, or WebSocket disconnect
        }
        is EdgeTtsException.AuthTokenException -> {
            // Endpoint rejected handshake (check e.httpCode)
        }
        is EdgeTtsException.NoAudioReceivedException -> {
            // Blank text or unsupported voice name
        }
        is EdgeTtsException.ProtocolException -> {
            // Unexpected response format from service
        }
    }
}
```

---

## API Reference Summary

| Class / Object | Purpose |
| :--- | :--- |
| `EdgeTts` | Main entry point (`EdgeTts.default` singleton or custom instances) |
| `EdgeTtsPlayer` | Android `MediaPlayer` wrapper with `StateFlow<PlaybackState>` and active word tracking |
| `Communicate` | Session class mirroring Python `edge_tts.Communicate` (`stream`, `synthesize`, `save`) |
| `TtsOptions` | Voice, rate, volume, pitch, and boundary mode configuration + Kotlin DSL builder |
| `VoicesManager` | Online neural voice discovery, caching, and synchronous/async filtering |
| `SubMaker` | Builds `.srt` and `.vtt` subtitles from `TtsEvent` or `WordTiming` lists |
| `SynthesisResult` | Complete audio bytes, word/sentence timings, duration, and file/subtitle helpers |
| `EdgeTtsConfig` | Endpoint URLs, timeouts, audio codec format, custom headers, and pluggable `EdgeTtsTokenProvider` |
| `EdgeTtsException` | Sealed exception hierarchy (`NetworkException`, `AuthTokenException`, `NoAudioReceivedException`, `ProtocolException`) |

---

## Disclaimer

This library communicates with Microsoft Edge's online Read Aloud TTS endpoints and is not affiliated with or endorsed by Microsoft. Please use responsibly and respect Microsoft's terms of service.

## License

This project is licensed under the **MIT License** — see the [LICENSE](LICENSE) file for details.
