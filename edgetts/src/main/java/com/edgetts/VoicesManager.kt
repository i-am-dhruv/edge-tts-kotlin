package com.edgetts

import com.squareup.moshi.Json
import com.squareup.moshi.Moshi
import com.squareup.moshi.Types
import com.squareup.moshi.kotlin.reflect.KotlinJsonAdapterFactory
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.IOException
import java.util.concurrent.TimeUnit

internal data class RawVoiceDto(
    @Json(name = "Name") val name: String = "",
    @Json(name = "ShortName") val shortName: String = "",
    @Json(name = "Gender") val gender: String = "",
    @Json(name = "Locale") val locale: String = "",
    @Json(name = "SuggestedCodec") val suggestedCodec: String = "audio-24khz-48kbitrate-mono-mp3",
    @Json(name = "FriendlyName") val friendlyName: String = "",
    @Json(name = "Status") val status: String = "GA",
    @Json(name = "VoiceTag") val voiceTag: RawVoiceTagDto? = null
)

internal data class RawVoiceTagDto(
    @Json(name = "ContentCategories") val contentCategories: List<String>? = null,
    @Json(name = "VoicePersonalities") val voicePersonalities: List<String>? = null
)

/**
 * Fetches and filters the Microsoft Edge Read Aloud neural voice catalog.
 *
 * Mirrors Python's `edge_tts.list_voices()` and `edge_tts.VoicesManager`.
 */
class VoicesManager(
    private val config: EdgeTtsConfig = EdgeTtsConfig(),
    private val httpClient: OkHttpClient = defaultHttpClient(config)
) {
    private val cacheMutex = Mutex()
    private var cachedVoices: List<Voice>? = null

    private val moshi = Moshi.Builder()
        .addLast(KotlinJsonAdapterFactory())
        .build()

    private val voiceListAdapter = moshi.adapter<List<RawVoiceDto>>(
        Types.newParameterizedType(List::class.java, RawVoiceDto::class.java)
    )

    /**
     * Fetches the full catalog of Microsoft Edge neural voices (cached in memory after first call).
     */
    suspend fun listVoices(forceRefresh: Boolean = false): List<Voice> = withContext(Dispatchers.IO) {
        cacheMutex.withLock {
            if (!forceRefresh) {
                cachedVoices?.let { return@withContext it }
            }
        }

        val fetched = fetchVoicesWithResilience()
        cacheMutex.withLock {
            cachedVoices = fetched
        }
        fetched
    }

    /**
     * Convenience suspend helper combining [listVoices] with [filter].
     */
    suspend fun find(
        locale: String? = null,
        language: String? = null,
        gender: String? = null,
        query: String? = null,
        forceRefresh: Boolean = false
    ): List<Voice> {
        val all = listVoices(forceRefresh = forceRefresh)
        return filter(
            voices = all,
            locale = locale,
            language = language,
            gender = gender,
            query = query
        )
    }

    private fun fetchVoicesWithResilience(): List<Voice> {
        var lastError: Throwable? = null

        for (baseUrl in config.voiceListUrls) {
            for (attempt in 0..1) {
                try {
                    val token = config.tokenProvider.generate(
                        nowEpochSeconds = System.currentTimeMillis() / 1000.0,
                        clockSkewSeconds = EdgeDrm.currentClockSkewSeconds()
                    )
                    val url = baseUrl.toHttpUrl().newBuilder()
                        .addQueryParameter("trustedclienttoken", config.trustedClientToken)
                        .addQueryParameter("Sec-MS-GEC", token.secMsGec)
                        .addQueryParameter("Sec-MS-GEC-Version", token.secMsGecVersion)
                        .build()

                    val requestBuilder = Request.Builder()
                        .url(url)
                        .header("Authority", url.host)
                        .header("Accept", "*/*")
                        .header("Accept-Language", "en-US,en;q=0.9")
                        .header("Sec-CH-UA", """" Not;A Brand";v="99", "Microsoft Edge";v="${config.chromiumMajorVersion}", "Chromium";v="${config.chromiumMajorVersion}"""")
                        .header("Sec-CH-UA-Mobile", "?0")
                        .header("User-Agent", config.defaultUserAgent())
                        .header("Cookie", "muid=${EdgeDrm.generateMuid()};")

                    config.customHeaders.forEach { (k, v) -> requestBuilder.header(k, v) }

                    httpClient.newCall(requestBuilder.build()).execute().use { response ->
                        if (response.code == 403 && attempt == 0) {
                            val adjusted = EdgeDrm.handleClientResponseError(response.header("Date"))
                            if (adjusted) continue
                        }
                        if (!response.isSuccessful) {
                            lastError = EdgeTtsException.AuthTokenException(
                                httpCode = response.code,
                                message = "Voice catalog request failed with HTTP ${response.code} at ${url.host}"
                            )
                            break
                        }

                        val bodyString = response.body?.string().orEmpty()
                        val parsed = voiceListAdapter.fromJson(bodyString).orEmpty()
                        return parsed.map { dto ->
                            Voice(
                                name = dto.name,
                                shortName = dto.shortName,
                                gender = dto.gender,
                                locale = dto.locale,
                                suggestedCodec = dto.suggestedCodec,
                                friendlyName = dto.friendlyName.ifBlank { dto.shortName },
                                status = dto.status,
                                voiceTag = VoiceTag(
                                    contentCategories = dto.voiceTag?.contentCategories.orEmpty(),
                                    voicePersonalities = dto.voiceTag?.voicePersonalities.orEmpty()
                                )
                            )
                        }.sortedWith(compareBy<Voice> { it.locale }.thenBy { it.shortName })
                    }
                } catch (io: IOException) {
                    lastError = EdgeTtsException.NetworkException(
                        message = "Network error while fetching Edge TTS voices: ${io.message}",
                        cause = io
                    )
                    break
                } catch (e: Exception) {
                    lastError = EdgeTtsException.ProtocolException(
                        message = "Failed to parse Edge TTS voice catalog: ${e.message}",
                        cause = e
                    )
                    break
                }
            }
        }

        throw (lastError ?: EdgeTtsException.NetworkException("Unable to load Edge TTS voice list."))
    }

    companion object {
        internal fun defaultHttpClient(config: EdgeTtsConfig): OkHttpClient = OkHttpClient.Builder()
            .connectTimeout(config.connectTimeoutMs, TimeUnit.MILLISECONDS)
            .readTimeout(config.readTimeoutMs, TimeUnit.MILLISECONDS)
            .build()

        /**
         * Pure, synchronous filtering helper matching Python `VoicesManager.find(...)` plus
         * full-text search across name, locale, personality, and content category.
         */
        fun filter(
            voices: List<Voice>,
            locale: String? = null,
            language: String? = null,
            gender: String? = null,
            query: String? = null
        ): List<Voice> {
            val normalizedQuery = query?.trim()?.lowercase().orEmpty()
            return voices.filter { voice ->
                val localeOk = locale.isNullOrBlank() ||
                    voice.locale.equals(locale, ignoreCase = true)
                val languageOk = language.isNullOrBlank() ||
                    voice.languageCode.equals(language, ignoreCase = true)
                val genderOk = gender.isNullOrBlank() ||
                    voice.gender.equals(gender, ignoreCase = true)
                val queryOk = normalizedQuery.isEmpty() ||
                    voice.shortName.lowercase().contains(normalizedQuery) ||
                    voice.friendlyName.lowercase().contains(normalizedQuery) ||
                    voice.locale.lowercase().contains(normalizedQuery) ||
                    voice.gender.lowercase().contains(normalizedQuery) ||
                    voice.voiceTag.voicePersonalities.any { it.lowercase().contains(normalizedQuery) } ||
                    voice.voiceTag.contentCategories.any { it.lowercase().contains(normalizedQuery) }

                localeOk && languageOk && genderOk && queryOk
            }
        }
    }
}
