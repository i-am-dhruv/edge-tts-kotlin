# EdgeTTS Kotlin

A standalone, idiomatic Kotlin Android library for Microsoft Edge neural text-to-speech with Coroutines/Flow streaming, SSML prosody controls, voice discovery, SRT/WebVTT subtitle generation, and a ready-to-use `EdgeTtsPlayer`.

## Installation (JitPack)

### 1. Add JitPack repository

In your root `settings.gradle.kts`:

```kotlin
dependencyResolutionManagement {
    repositories {
        google()
        mavenCentral()
        maven { url = uri("https://jitpack.io") }
    }
}
```

### 2. Add the dependency

In your module's `build.gradle.kts` (replace `<username>`, `<repo>`, and `<tag>` with your GitHub details, e.g. `v1.0.0`):

```kotlin
dependencies {
    implementation("com.github.<username>:<repo>:<tag>")
}
```

> **Note:** The library automatically merges `android.permission.INTERNET` into your app manifest. Minimum SDK is **24** (Android 7.0).

---

## Quick Start

### Speak directly on Android
```kotlin
val player = EdgeTts.createPlayer(context)

// Call from a coroutine scope
player.speak("Namaste! Welcome to EdgeTTS for Kotlin.") {
    voice = "hi-IN-SwaraNeural"
    rate = "+10%"
    pitch = "+0Hz"
}

// Remember to release in onCleared() or onDestroy()
player.release()
```

### Save MP3 + SRT subtitles
```kotlin
EdgeTts.saveToFile(
    text = "Hello from EdgeTTS Kotlin!",
    audioFile = File(cacheDir, "speech.mp3"),
    subtitleFile = File(cacheDir, "speech.srt")
) {
    voice = "en-US-AriaNeural"
    rate = "+5%"
}
```

### Stream audio chunks & word boundaries as Flow
```kotlin
EdgeTts.stream("Streaming neural speech with live word timings.") {
    voice = "en-US-AriaNeural"
}.collect { event ->
    when (event) {
        is TtsEvent.AudioChunk -> { /* raw MP3 bytes */ }
        is TtsEvent.WordBoundary -> { /* event.timing.text, offsetMs, durationMs */ }
        is TtsEvent.Completed -> { /* synthesis finished */ }
        else -> Unit
    }
}
```

### Discover & filter voices
```kotlin
val hindiVoices = EdgeTts.findVoices(language = "hi")
val allVoices = EdgeTts.listVoices()
```

---

## Publishing a Release on JitPack

1. Push the contents of this folder to a public GitHub repository.
2. Create a GitHub Release with a version tag (e.g., `v1.0.0`).
3. Visit [jitpack.io](https://jitpack.io/), enter `https://github.com/<username>/<repo>`, and click **Look up** -> **Get it**.
