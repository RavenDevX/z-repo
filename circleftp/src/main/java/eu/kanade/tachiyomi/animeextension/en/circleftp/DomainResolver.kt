package eu.kanade.tachiyomi.animeextension.en.circleftp

import eu.kanade.tachiyomi.network.GET
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import java.util.concurrent.TimeUnit

@Serializable
data class DomainsConfigDto(
    val circleftp: List<String> = emptyList(),
    val circleftpApi: String = "",
)

object DomainResolver {
    private const val DOMAINS_URL =
        "https://raw.githubusercontent.com/RavenDevX/z-repo/main/domains.json"

    private const val DEFAULT_DOMAIN = "http://new.circleftp.net"

    private val json = Json {
        ignoreUnknownKeys = true
        isLenient = true
    }

    private val quickClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(4, TimeUnit.SECONDS)
            .readTimeout(4, TimeUnit.SECONDS)
            .build()
    }

    @Volatile
    private var loaded = false

    @Volatile
    private var currentUrl: String = DEFAULT_DOMAIN

    @Volatile
    private var currentApiOverride: String = ""

    fun ensureLoaded() {
        if (loaded) return
        loaded = true
        runCatching {
            quickClient.newCall(GET(DOMAINS_URL)).execute().use { res ->
                if (!res.isSuccessful) return@use
                val cfg = json.decodeFromString<DomainsConfigDto>(res.body?.string().orEmpty())
                val clean = cfg.circleftp
                    .map { it.trim().removeSuffix("/") }
                    .filter { it.startsWith("http://") || it.startsWith("https://") }
                if (clean.isNotEmpty()) {
                    currentUrl = clean.first()
                }
                val apiClean = cfg.circleftpApi.trim().removeSuffix("/")
                if (apiClean.startsWith("http://") || apiClean.startsWith("https://")) {
                    currentApiOverride = apiClean
                }
            }
        }
    }

    fun circleftpUrl(): String = currentUrl

    private fun apiOrigin(): String {
        val override = currentApiOverride
        if (override.isNotBlank()) {
            return override.removeSuffix("/api").removeSuffix("/")
        }
        val base = currentUrl.removeSuffix("/")
        val parsed = base.toHttpUrlOrNull() ?: return "$base:5000"
        val hasExplicitPort = base.substringAfter("://").substringBefore("/").contains(":")
        return if (hasExplicitPort || parsed.scheme == "https") {
            base
        } else {
            "$base:5000"
        }
    }

    fun apiUrl(): String {
        val override = currentApiOverride
        return if (override.isNotBlank()) override else "${apiOrigin()}/api"
    }

    fun uploadsUrl(): String = "${apiOrigin()}/uploads"
}
