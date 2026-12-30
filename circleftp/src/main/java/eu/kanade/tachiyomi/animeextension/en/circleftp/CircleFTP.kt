package eu.kanade.tachiyomi.animeextension.en.circleftp

import eu.kanade.tachiyomi.animesource.model.AnimeFilter
import eu.kanade.tachiyomi.animesource.model.AnimeFilterList
import eu.kanade.tachiyomi.animesource.model.AnimesPage
import eu.kanade.tachiyomi.animesource.model.SAnime
import eu.kanade.tachiyomi.animesource.model.SEpisode
import eu.kanade.tachiyomi.animesource.model.Video
import eu.kanade.tachiyomi.animesource.online.AnimeHttpSource
import eu.kanade.tachiyomi.network.GET
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import okhttp3.ConnectionSpec
import okhttp3.Headers
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import rx.Observable
import java.io.IOException

class CircleFTP : AnimeHttpSource() {

    override val name = "CircleFTP"

    override val baseUrl: String
        get() = DomainResolver.circleftpUrl()

    override val lang = "en"

    override val supportsLatest = true

    override val client: OkHttpClient by lazy {
        super.client.newBuilder()
            .connectionSpecs(listOf(ConnectionSpec.CLEARTEXT, ConnectionSpec.MODERN_TLS))
            .build()
    }

    private val apiUrl: String
        get() = DomainResolver.apiUrl()

    private val uploadsUrl: String
        get() = DomainResolver.uploadsUrl()

    private val userAgent =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"

    private val json = Json {
        ignoreUnknownKeys = true
        isLenient = true
    }

    override fun headersBuilder(): Headers.Builder = super.headersBuilder()
        .set("User-Agent", userAgent)
        .set("Referer", "$baseUrl/")
        .set("Accept", "application/json")

    // ============================== Popular ===============================

    override fun popularAnimeRequest(page: Int): Request {
        DomainResolver.ensureLoaded()
        val safePage = page.coerceAtLeast(1)
        return GET("$apiUrl/posts?limit=30&page=$safePage&category=21&order=desc", headers)
    }

    override fun popularAnimeParse(response: Response): AnimesPage = parsePostsPage(response)

    // =============================== Latest ===============================

    override fun latestUpdatesRequest(page: Int): Request {
        DomainResolver.ensureLoaded()
        val safePage = page.coerceAtLeast(1)
        return GET("$apiUrl/posts?limit=30&page=$safePage&order=desc", headers)
    }

    override fun latestUpdatesParse(response: Response): AnimesPage = parsePostsPage(response)

    // =============================== Search ===============================

    override fun searchAnimeRequest(page: Int, query: String, filters: AnimeFilterList): Request {
        DomainResolver.ensureLoaded()
        val safePage = page.coerceAtLeast(1)

        var category = ""
        var order = "desc"
        filters.forEach { filter ->
            when (filter) {
                is CategoryFilter -> category = filter.toUriPart()
                is SortFilter -> order = filter.toUriPart()
                else -> {}
            }
        }

        val builder = "$apiUrl/posts".toHttpUrl().newBuilder()
            .addQueryParameter("limit", "30")
            .addQueryParameter("page", safePage.toString())
            .addQueryParameter("order", order)

        val trimmed = query.trim()
        if (trimmed.isNotEmpty()) {
            builder.addQueryParameter("searchTerm", trimmed)
        }

        if (category.isNotBlank()) {
            builder.addQueryParameter("category", category)
        }

        return GET(builder.build(), headers)
    }

    override fun searchAnimeParse(response: Response): AnimesPage {
        val reqUrl = response.request.url
        val hasSearchTerm = !reqUrl.queryParameter("searchTerm").isNullOrBlank()
        val filterCategoryId = reqUrl.queryParameter("category")?.takeIf { it.isNotBlank() }
        // CircleFTP ignores category= when searchTerm= is present, so apply it client-side in that case.
        return parsePostsPage(
            response = response,
            requireCategoryId = if (hasSearchTerm) filterCategoryId else null,
        )
    }

    private fun parsePostsPage(
        response: Response,
        requireCategoryId: String? = null,
    ): AnimesPage {
        if (!response.isSuccessful) {
            throw IOException("CircleFTP HTTP ${response.code} for ${response.request.url}")
        }
        val body = response.body?.string().orEmpty()
        if (body.isBlank()) {
            throw IOException("CircleFTP returned an empty response")
        }
        val root = runCatching { json.parseToJsonElement(body) as? JsonObject }.getOrNull()
            ?: throw IOException("CircleFTP returned invalid JSON")

        val posts = root["posts"] as? JsonArray
            ?: throw IOException("CircleFTP response missing posts list")

        val items = posts.mapNotNull { el ->
            val obj = el as? JsonObject ?: return@mapNotNull null

            // Skip non-video entries (APKs, firmware, games, software, comics).
            val postType = obj.str("type").orEmpty()
            if (postType != "singleVideo" && postType != "series") return@mapNotNull null

            if (requireCategoryId != null) {
                val catIds = (obj["categories"] as? JsonArray)
                    ?.mapNotNull { (it as? JsonObject)?.str("id") }
                    .orEmpty()
                if (requireCategoryId !in catIds) return@mapNotNull null
            }

            val id = obj.str("id") ?: return@mapNotNull null
            val title = pickTitle(obj.str("name"), obj.str("title"))
            if (title.isBlank()) return@mapNotNull null
            val cover = coverUrl(obj.str("image") ?: obj.str("imageSm"))

            SAnime.create().apply {
                url = "/content/$id"
                this.title = title
                thumbnail_url = cover
            }
        }

        val pagination = root["pagination"] as? JsonObject
        val active = pagination?.int("active") ?: 1
        val pages = pagination?.int("pages") ?: 1
        return AnimesPage(items, active < pages)
    }

    // ============================== Details ===============================

    override fun animeDetailsRequest(anime: SAnime): Request {
        DomainResolver.ensureLoaded()
        val id = extractId(anime.url)
        return GET("$apiUrl/posts/$id", headers)
    }

    override fun animeDetailsParse(response: Response): SAnime {
        val id = extractId(response.request.url.toString())
        val post = parsePostDetail(response)

        val displayTitle = pickTitle(post.str("name"), post.str("title"))
            .ifBlank { "Item #$id" }

        val categories = (post["categories"] as? JsonArray)
            ?.mapNotNull { (it as? JsonObject)?.str("name")?.takeIf(String::isNotBlank) }
            .orEmpty()

        val synopsis = post.str("metaData")?.trim()?.takeIf { it.isNotBlank() }
        val year = post.str("year")?.trim()?.takeIf { it.isNotBlank() }
        val quality = post.str("quality")?.trim()?.takeIf { it.isNotBlank() }
        val tags = post.str("tags")?.trim()?.takeIf { it.isNotBlank() }
        val postType = post.str("type").orEmpty()

        val desc = buildString {
            if (synopsis != null) append("$synopsis\n\n")
            if (year != null) append("Year: $year\n")
            if (quality != null) append("Quality: $quality\n")
            if (tags != null) append("Tags: $tags")
        }.trim()

        return SAnime.create().apply {
            url = "/content/$id"
            title = displayTitle
            thumbnail_url = coverUrl(post.str("image") ?: post.str("imageSm"))
            description = desc.ifBlank { null }
            genre = categories.joinToString(", ").ifBlank { null }
            status = if (postType == "singleVideo") SAnime.COMPLETED else SAnime.UNKNOWN
        }
    }

    // ============================== Episodes ==============================

    override fun episodeListRequest(anime: SAnime): Request {
        DomainResolver.ensureLoaded()
        val id = extractId(anime.url)
        return GET("$apiUrl/posts/$id", headers)
    }

    override fun episodeListParse(response: Response): List<SEpisode> {
        val id = extractId(response.request.url.toString())
        val post = parsePostDetail(response)

        val displayTitle = pickTitle(post.str("name"), post.str("title"))
            .ifBlank { "Item #$id" }
        val postType = post.str("type").orEmpty()
        val quality = post.str("quality")?.trim()?.takeIf { it.isNotBlank() }
        val content: JsonElement? = post["content"]

        if (postType == "singleVideo" || (content is JsonPrimitive && content.isString)) {
            val rawLink = (content as? JsonPrimitive)?.contentOrNull?.trim().orEmpty()
            val link = sanitizeStreamUrl(rawLink)
            if (!link.startsWith("http")) return emptyList()
            val epName = if (quality != null) "Movie ($quality)" else displayTitle
            return listOf(
                SEpisode.create().apply {
                    url = link
                    name = epName
                    episode_number = 1f
                },
            )
        }

        val seasonNodes: List<JsonObject> = when (content) {
            is JsonObject -> listOf(content)
            is JsonArray -> content.mapNotNull { it as? JsonObject }
            else -> emptyList()
        }

        val multiSeason = seasonNodes.size > 1
        val episodes = mutableListOf<SEpisode>()
        val usedNumbers = mutableSetOf<Float>()
        var epCounter = 1

        for ((sIdx, seasonNode) in seasonNodes.withIndex()) {
            val seasonName = seasonNode.str("seasonName")?.trim().orEmpty()
            val epArray = seasonNode["episodes"] as? JsonArray ?: continue

            for (epEl in epArray) {
                val epObj = epEl as? JsonObject ?: continue
                val link = sanitizeStreamUrl(epObj.str("link")?.trim().orEmpty())
                if (!link.startsWith("http")) continue

                val rawEpTitle = epObj.str("title")?.trim().orEmpty()
                    .ifBlank {
                        if (seasonName.isNotBlank()) "$seasonName Episode $epCounter" else "Episode $epCounter"
                    }
                val cleanedEpTitle = cleanTitle(rawEpTitle)
                val fullEpName = if (multiSeason) {
                    val label = seasonName.ifBlank { "Season ${sIdx + 1}" }
                    if (cleanedEpTitle.contains(label, ignoreCase = true)) {
                        cleanedEpTitle
                    } else {
                        "$label - $cleanedEpTitle"
                    }
                } else {
                    cleanedEpTitle
                }

                val parsedEpNum = if (multiSeason) {
                    epCounter.toFloat()
                } else {
                    Regex("""[Ee](\d+)""").find(cleanedEpTitle)?.groupValues?.getOrNull(1)?.toFloatOrNull()
                        ?: epCounter.toFloat()
                }
                val finalEpNum = if (usedNumbers.add(parsedEpNum)) {
                    parsedEpNum
                } else {
                    epCounter.toFloat().also { usedNumbers.add(it) }
                }

                episodes.add(
                    SEpisode.create().apply {
                        url = link
                        name = fullEpName
                        episode_number = finalEpNum
                    },
                )
                epCounter++
            }
        }

        return episodes.sortedByDescending { it.episode_number }
    }

    // =============================== Videos ===============================

    override fun fetchVideoList(episode: SEpisode): Observable<List<Video>> {
        return Observable.fromCallable {
            DomainResolver.ensureLoaded()
            val streamUrl = sanitizeStreamUrl(episode.url.trim())
            if (!streamUrl.startsWith("http")) return@fromCallable emptyList()

            val quality = Regex("""(\d{3,4}p)""", RegexOption.IGNORE_CASE)
                .find(streamUrl)?.groupValues?.getOrNull(1)?.lowercase()
            val ext = Regex("""\.(mkv|mp4|avi|webm|mov|m3u8)(\?|$)""", RegexOption.IGNORE_CASE)
                .find(streamUrl)?.groupValues?.getOrNull(1)?.uppercase()

            val label = buildString {
                append("CircleFTP - ")
                append(quality ?: "Direct")
                if (ext != null) append(" ($ext)")
            }

            val playHeaders = Headers.Builder()
                .add("User-Agent", userAgent)
                .add("Referer", "$baseUrl/")
                .build()

            listOf(Video(streamUrl, label, streamUrl, headers = playHeaders))
        }
    }

    override fun videoListRequest(episode: SEpisode): Request =
        throw UnsupportedOperationException("Not used; handled in fetchVideoList")

    override fun videoListParse(response: Response): List<Video> = emptyList()

    // ============================== Filters ===============================

    override fun getFilterList(): AnimeFilterList = AnimeFilterList(
        CategoryFilter(),
        SortFilter(),
    )

    private open class UriPartFilter(displayName: String, val vals: Array<Pair<String, String>>) :
        AnimeFilter.Select<String>(displayName, vals.map { it.first }.toTypedArray()) {
        fun toUriPart() = vals[state].second
    }

    private class CategoryFilter : UriPartFilter(
        "Category",
        arrayOf(
            "All (Latest)" to "",
            "English & Foreign Anime Series" to "21",
            "Animation Movies" to "1",
            "Animation Dubbed Movies" to "20",
            "English Movies" to "6",
            "English & Foreign Hindi Dubbed Movies" to "7",
            "Foreign Language Movies" to "8",
            "Hindi Movies" to "2",
            "South Indian Movies" to "4",
            "South Indian Dubbed Movie" to "3",
            "English & Foreign TV Series" to "9",
            "Dubbed TV Series & Shows" to "22",
            "Hindi TV Serials" to "5",
            "Indian TV Show" to "238",
            "Documentary" to "85",
            "Featured Post" to "80",
            "English & Hindi Awards Shows" to "251",
            "WWE" to "15",
            "Others" to "250",
        ),
    )

    private class SortFilter : UriPartFilter(
        "Sort",
        arrayOf(
            "Newest First" to "desc",
            "Oldest First" to "asc",
        ),
    )

    // ============================== Helpers ===============================

    private fun parsePostDetail(response: Response): JsonObject {
        if (!response.isSuccessful) {
            throw IOException("CircleFTP HTTP ${response.code} for ${response.request.url}")
        }
        val body = response.body?.string().orEmpty()
        if (body.isBlank()) {
            throw IOException("CircleFTP returned an empty response")
        }
        return runCatching { json.parseToJsonElement(body) as? JsonObject }.getOrNull()
            ?: throw IOException("CircleFTP returned invalid JSON")
    }

    private fun extractId(raw: String): String =
        Regex("""(\d+)$""").find(raw.trim().removeSuffix("/"))?.groupValues?.getOrNull(1)
            ?: raw.trim().substringAfterLast("/")

    private fun coverUrl(filename: String?): String? {
        if (filename.isNullOrBlank()) return null
        val trimmed = filename.trim()
        return if (trimmed.startsWith("http://") || trimmed.startsWith("https://")) {
            trimmed
        } else {
            "$uploadsUrl/${trimmed.trimStart('/')}"
        }
    }

    private fun sanitizeStreamUrl(raw: String): String = raw.trim().replace(" ", "%20")

    private fun pickTitle(rawName: String?, rawTitle: String?): String {
        val name = cleanTitle(rawName.orEmpty())
        val title = cleanTitle(rawTitle.orEmpty())
        return if (name.isBlank() || (name.endsWith(" &") && title.length > name.length)) {
            title
        } else {
            name
        }
    }

    private fun cleanTitle(raw: String): String = raw
        .replace("& 038;", "&")
        .replace("&#038;", "&")
        .replace("&amp;", "&")
        .trim()

    private fun JsonObject.str(key: String): String? =
        (this[key] as? JsonPrimitive)?.contentOrNull

    private fun JsonObject.int(key: String): Int? =
        (this[key] as? JsonPrimitive)?.intOrNull
}
