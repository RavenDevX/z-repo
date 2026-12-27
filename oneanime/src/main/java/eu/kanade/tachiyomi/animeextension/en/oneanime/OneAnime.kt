package eu.kanade.tachiyomi.animeextension.en.oneanime

import eu.kanade.tachiyomi.animesource.model.AnimeFilter
import eu.kanade.tachiyomi.animesource.model.AnimeFilterList
import eu.kanade.tachiyomi.animesource.model.AnimesPage
import eu.kanade.tachiyomi.animesource.model.SAnime
import eu.kanade.tachiyomi.animesource.model.SEpisode
import eu.kanade.tachiyomi.animesource.model.Track
import eu.kanade.tachiyomi.animesource.model.Video
import eu.kanade.tachiyomi.animesource.online.AnimeHttpSource
import eu.kanade.tachiyomi.network.GET
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.Headers
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import rx.Observable
import java.security.MessageDigest
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.CompletableFuture
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

class OneAnime : AnimeHttpSource() {

    override val name = "1Anime"

    override val baseUrl: String
        get() = DomainResolver.oneAnimeUrl()

    override val lang = "en"

    override val supportsLatest = true

    private val json = Json {
        ignoreUnknownKeys = true
        isLenient = true
        coerceInputValues = true
    }

    private val fastClient by lazy {
        client.newBuilder()
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(12, TimeUnit.SECONDS)
            .writeTimeout(10, TimeUnit.SECONDS)
            .build()
    }

    private val videoPool by lazy { Executors.newFixedThreadPool(4) }

    private val dateFormat by lazy {
        SimpleDateFormat("yyyy-MM-dd", Locale.US).apply {
            timeZone = TimeZone.getTimeZone("UTC")
        }
    }

    override fun headersBuilder(): Headers.Builder = super.headersBuilder()
        .set("User-Agent", USER_AGENT)
        .set("Referer", "$baseUrl/")
        .set("Origin", baseUrl)
        .set("Accept", "application/json")

    // ============================== Popular ===============================

    override fun popularAnimeRequest(page: Int): Request {
        DomainResolver.ensureLoaded()
        val url = "$baseUrl/api/animes".toHttpUrl().newBuilder()
            .addQueryParameter("page", page.toString())
            .addQueryParameter("perPage", PER_PAGE.toString())
            .addQueryParameter("sort", "POPULARITY_DESC")
            .addQueryParameter("is_adult", "0")
            .build()
        return GET(url, headers)
    }

    override fun popularAnimeParse(response: Response): AnimesPage = parseCatalogPage(response)

    // =============================== Latest ===============================

    override fun latestUpdatesRequest(page: Int): Request {
        DomainResolver.ensureLoaded()
        val url = "$baseUrl/api/animes".toHttpUrl().newBuilder()
            .addQueryParameter("page", page.toString())
            .addQueryParameter("perPage", PER_PAGE.toString())
            .addQueryParameter("sort", "LAST_SUBDUB_EPISODE_DESC")
            .addQueryParameter("is_adult", "0")
            .build()
        return GET(url, headers)
    }

    override fun latestUpdatesParse(response: Response): AnimesPage = parseCatalogPage(response)

    // =============================== Search ===============================

    override fun searchAnimeRequest(page: Int, query: String, filters: AnimeFilterList): Request {
        DomainResolver.ensureLoaded()
        val builder = "$baseUrl/api/animes".toHttpUrl().newBuilder()
            .addQueryParameter("page", page.toString())
            .addQueryParameter("perPage", PER_PAGE.toString())
            .addQueryParameter("is_adult", "0")

        val trimmed = query.trim()
        if (trimmed.isNotEmpty()) {
            builder.addQueryParameter("search", trimmed)
        }

        val sortFilter = filters.filterIsInstance<SortFilter>().firstOrNull()
        builder.addQueryParameter("sort", sortFilter?.selectedValue() ?: "POPULARITY_DESC")

        filters.filterIsInstance<FormatFilter>().firstOrNull()?.selectedValue()?.let {
            builder.addQueryParameter("format_in", it)
        }
        filters.filterIsInstance<StatusFilter>().firstOrNull()?.selectedValue()?.let {
            builder.addQueryParameter("status_in", it)
        }
        filters.filterIsInstance<SeasonFilter>().firstOrNull()?.selectedValue()?.let {
            builder.addQueryParameter("season", it)
        }
        filters.filterIsInstance<YearFilter>().firstOrNull()?.state?.trim()
            ?.takeIf { it.matches(Regex("""^\d{4}$""")) }
            ?.let { builder.addQueryParameter("season_year", it) }

        when (filters.filterIsInstance<AudioFilter>().firstOrNull()?.selectedValue()) {
            "sub" -> builder.addQueryParameter("has_sub", "1")
            "dub" -> builder.addQueryParameter("has_dub", "1")
            "both" -> {
                builder.addQueryParameter("has_sub", "1")
                builder.addQueryParameter("has_dub", "1")
            }
        }

        filters.filterIsInstance<GenreGroup>().firstOrNull()?.state
            ?.filter { it.state }
            ?.forEach { genre ->
                builder.addQueryParameter("genres_in", genre.name)
            }

        return GET(builder.build(), headers)
    }

    override fun searchAnimeParse(response: Response): AnimesPage = parseCatalogPage(response)

    private fun parseCatalogPage(response: Response): AnimesPage {
        val body = response.body?.string().orEmpty()
        val env = runCatching { json.decodeFromString<CatalogEnvelope>(body) }.getOrNull()
            ?: return AnimesPage(emptyList(), false)
        val items = env.data.mapNotNull { it.toSAnime() }
        val hasNext = env.pageInfo?.hasNextPage ?: (items.size >= PER_PAGE)
        return AnimesPage(items, hasNext)
    }

    // =========================== Anime Details ============================

    override fun getAnimeUrl(anime: SAnime): String {
        val id = extractAnimeId(anime.url)
        return if (id != null) "$baseUrl/anime/$id" else "$baseUrl${anime.url}"
    }

    override fun animeDetailsRequest(anime: SAnime): Request {
        DomainResolver.ensureLoaded()
        val id = extractAnimeId(anime.url)
            ?: throw IllegalStateException("Invalid 1Anime ID: ${anime.url}")
        return GET("$baseUrl/api/anime/$id", headers)
    }

    override fun animeDetailsParse(response: Response): SAnime {
        val body = response.body?.string().orEmpty()
        val detail = json.decodeFromString<AnimeDetail>(body)

        val genreNames = detail.genres.mapNotNull { it.name?.takeIf(String::isNotBlank) }
        val studioNames = extractStudioNames(detail.studios)
        val cleanDesc = cleanHtml(detail.description)

        val infoLine = buildList {
            detail.format?.takeIf(String::isNotBlank)?.let { add(formatLabel(it)) }
            detail.season?.takeIf(String::isNotBlank)?.let { season ->
                val year = detail.seasonYear?.toString().orEmpty()
                add("$season $year".trim())
            }
            detail.score?.takeIf { it > 0 }?.let { add("Score: $it%") }
            if ((detail.subCount ?: 0) > 0 || (detail.dubCount ?: 0) > 0) {
                add("Sub: ${detail.subCount ?: 0} | Dub: ${detail.dubCount ?: 0}")
            }
        }.joinToString(" • ")

        return SAnime.create().apply {
            url = "/anime/${detail.id}"
            title = detail.title?.display() ?: "Unknown"
            thumbnail_url = detail.poster?.best()
            genre = genreNames.joinToString(", ").takeIf(String::isNotBlank)
            author = studioNames.joinToString(", ").takeIf(String::isNotBlank)
            status = when (detail.status?.uppercase(Locale.US)) {
                "RELEASING" -> SAnime.ONGOING
                "FINISHED" -> SAnime.COMPLETED
                "CANCELLED" -> SAnime.CANCELLED
                else -> SAnime.UNKNOWN
            }
            description = buildString {
                if (cleanDesc.isNotBlank()) append(cleanDesc)
                if (infoLine.isNotBlank()) {
                    if (isNotEmpty()) append("\n\n")
                    append(infoLine)
                }
            }.takeIf(String::isNotBlank)
            initialized = true
        }
    }

    // ============================== Episodes ==============================

    override fun episodeListRequest(anime: SAnime): Request {
        DomainResolver.ensureLoaded()
        val id = extractAnimeId(anime.url)
            ?: throw IllegalStateException("Invalid 1Anime ID: ${anime.url}")
        return GET("$baseUrl/api/episodes-id?id=$id", headers)
    }

    override fun episodeListParse(response: Response): List<SEpisode> {
        val anilistId = response.request.url.queryParameter("id")?.toIntOrNull()
            ?: return emptyList()
        val body = response.body?.string().orEmpty()
        val env = runCatching { json.decodeFromString<EpisodesEnvelope>(body) }.getOrNull()
            ?: return emptyList()

        val rawEpisodes = env.episodes.filter { it.number != null }
        val playable = rawEpisodes.filter { it.sub == true || it.dub == true }
        val selected = if (playable.isNotEmpty()) playable else rawEpisodes

        if (selected.isEmpty()) {
            return fallbackEpisodesFromAniList(anilistId)
        }

        return selected.mapNotNull { ep ->
            val num = ep.number ?: return@mapNotNull null
            val epStr = formatEpisodeNumber(num)
            val langs = buildList {
                if (ep.sub == true) add("Sub")
                if (ep.dub == true) add("Dub")
            }
            val cleanTitle = ep.title?.trim()
                ?.takeIf { it.isNotEmpty() && !it.equals("Episode $epStr", ignoreCase = true) }

            SEpisode.create().apply {
                name = if (cleanTitle != null) "Episode $epStr: $cleanTitle" else "Episode $epStr"
                episode_number = num.toFloat()
                url = "$anilistId|$epStr"
                date_upload = parseDate(ep.date)
                scanlator = langs.joinToString(" / ").takeIf(String::isNotBlank)
            }
        }.sortedByDescending { it.episode_number }
    }

    // ============================ Video Links =============================

    override fun fetchVideoList(episode: SEpisode): Observable<List<Video>> {
        return Observable.fromCallable {
            DomainResolver.ensureLoaded()
            resolveVideosForEpisode(episode)
        }
    }

    override fun videoListRequest(episode: SEpisode): Request {
        val (anilistId, epStr) = parseEpisodeRef(episode.url)
        val url = "$baseUrl/api/zen-embed".toHttpUrl().newBuilder()
            .addQueryParameter("anilistId", anilistId.toString())
            .addQueryParameter("episodeNumber", epStr)
            .addQueryParameter("providerName", "ZenV2")
            .build()
        return GET(url, headersBuilder().set("Referer", "$baseUrl/watch/$anilistId").build())
    }

    override fun videoListParse(response: Response): List<Video> = emptyList()

    private fun resolveVideosForEpisode(episode: SEpisode): List<Video> {
        val (anilistId, epStr) = parseEpisodeRef(episode.url)
        if (anilistId <= 0) return emptyList()

        val apiHeaders = headersBuilder().set("Referer", "$baseUrl/watch/$anilistId").build()

        val embedFutures = listOf("ZenV2", "Zen").map { provider ->
            CompletableFuture.supplyAsync({
                fetchZenEmbed(anilistId, epStr, provider, apiHeaders)
            }, videoPool)
        }

        val embedIdPattern = Regex("""/e/([a-z0-9]+)""", RegexOption.IGNORE_CASE)
        val variantPattern = Regex("""[?&]v=(\d+)""")

        val embeds = embedFutures.mapNotNull { f ->
            runCatching { f.get(12, TimeUnit.SECONDS) }.getOrNull()
        }.mapNotNull { embed ->
            val link = embed.playerUrl?.takeIf { it.startsWith("http") } ?: return@mapNotNull null
            val id = embedIdPattern.find(link)?.groupValues?.getOrNull(1)
                ?: embed.accessId?.takeIf(String::isNotBlank)
                ?: return@mapNotNull null
            val variant = variantPattern.find(link)?.groupValues?.getOrNull(1)?.toIntOrNull() ?: 2
            id to variant
        }.distinct()

        if (embeds.isEmpty()) return emptyList()

        val flixBase = "https://flixcloud.cc"
        val streamHeaders = Headers.Builder()
            .add("User-Agent", USER_AGENT)
            .add("Origin", flixBase)
            .add("Referer", "$flixBase/")
            .build()

        // Group by embedId so v=2 and v=1 act as fallbacks without duplicate Sub & Dub entries.
        val grouped = embeds.groupBy({ it.first }, { it.second })
        val futures = grouped.map { (embedId, variants) ->
            val orderedVariants = variants.sortedByDescending { it }
            CompletableFuture.supplyAsync({
                for (v in orderedVariants) {
                    val resolved = runCatching {
                        resolveFlix(embedId, v, flixBase, streamHeaders)
                    }.getOrNull()
                    if (resolved != null) return@supplyAsync resolved
                }
                null
            }, videoPool)
        }

        return futures.mapNotNull { f ->
            runCatching { f.get(20, TimeUnit.SECONDS) }.getOrNull()
        }
    }

    private fun fallbackEpisodesFromAniList(anilistId: Int): List<SEpisode> {
        val apiHeaders = headersBuilder().set("Referer", "$baseUrl/watch/$anilistId").build()
        val hasEp1 = fetchZenEmbed(anilistId, "1", "ZenV2", apiHeaders) != null ||
            fetchZenEmbed(anilistId, "1", "Zen", apiHeaders) != null
        if (!hasEp1) return emptyList()

        val payload = """{"query":"query(${'$'}id:Int){Media(id:${'$'}id,type:ANIME){status episodes nextAiringEpisode{episode}}}","variables":{"id":$anilistId}}"""
        val req = Request.Builder()
            .url("https://graphql.anilist.co")
            .header("User-Agent", USER_AGENT)
            .header("Accept", "application/json")
            .post(payload.toRequestBody("application/json; charset=utf-8".toMediaType()))
            .build()

        val count = runCatching {
            fastClient.newCall(req).execute().use { res ->
                if (!res.isSuccessful) return@use 0
                val media = json.parseToJsonElement(res.body?.string().orEmpty())
                    .jsonObject["data"]?.jsonObject
                    ?.get("Media") as? JsonObject ?: return@use 0
                val nextEp = (media["nextAiringEpisode"] as? JsonObject)
                    ?.get("episode")?.jsonPrimitive?.intOrNull
                val totalEps = media["episodes"]?.jsonPrimitive?.intOrNull
                when {
                    nextEp != null && nextEp > 1 -> nextEp - 1
                    totalEps != null && totalEps > 0 -> totalEps
                    else -> 0
                }
            }
        }.getOrDefault(0).coerceAtMost(2000)

        if (count <= 0) return emptyList()

        return (count downTo 1).map { num ->
            SEpisode.create().apply {
                name = "Episode $num"
                episode_number = num.toFloat()
                url = "$anilistId|$num"
            }
        }
    }

    private fun fetchZenEmbed(
        anilistId: Int,
        epStr: String,
        provider: String,
        reqHeaders: Headers,
    ): ZenEmbedResponse? {
        val url = "$baseUrl/api/zen-embed".toHttpUrl().newBuilder()
            .addQueryParameter("anilistId", anilistId.toString())
            .addQueryParameter("episodeNumber", epStr)
            .addQueryParameter("providerName", provider)
            .build()
        return runCatching {
            fastClient.newCall(GET(url, reqHeaders)).execute().use { res ->
                if (!res.isSuccessful) return@use null
                json.decodeFromString<ZenEmbedResponse>(res.body?.string().orEmpty())
            }
        }.getOrNull()
    }

    private fun resolveFlix(
        embedId: String,
        variant: Int,
        flixBase: String,
        streamHeaders: Headers,
    ): Video? {
        val embedHeaders = Headers.Builder()
            .add("User-Agent", USER_AGENT)
            .add("Referer", "$baseUrl/")
            .add("Origin", baseUrl)
            .build()

        val pageJson = fastClient.newCall(
            GET("$flixBase/e/$embedId/__data.json?v=$variant", embedHeaders),
        ).execute().use { res ->
            if (res.isSuccessful) res.body?.string().orEmpty() else null
        } ?: return null

        val root = json.parseToJsonElement(pageJson).jsonObject
        val nodes = root["nodes"]?.jsonArray ?: return null
        val dataNode = nodes.lastOrNull { el ->
            (el as? JsonObject)?.get("type")?.jsonPrimitive?.contentOrNull == "data"
        }?.jsonObject ?: return null
        val data = dataNode["data"]?.jsonArray ?: return null
        val slots = data.getOrNull(0)?.jsonObject ?: return null

        fun slot(obj: JsonObject, key: String): JsonElement? {
            val idx = (obj[key] as? JsonPrimitive)?.intOrNull ?: return null
            if (idx < 0 || idx >= data.size) return null
            return data[idx]
        }

        val seed = slot(slots, "obfuscation_seed")?.jsonPrimitive?.contentOrNull ?: return null
        val wPayloadB64 = slot(slots, "w_payload")?.jsonPrimitive?.contentOrNull ?: return null
        val obfData = slot(slots, "obfuscated_crypto_data")?.jsonObject ?: return null

        var eHash = seed
        repeat(3) { i -> eHash = sha256Hex(eHash + i) }
        var rHash = eHash
        repeat(3) { i -> rHash = sha256Hex(rHash + i) }

        val keyField = "kf_${eHash.substring(8, 16)}"
        val ivField = "ivf_${eHash.substring(16, 24)}"
        val containerName = "cd_${eHash.substring(24, 32)}"
        val arrayName = "ad_${eHash.substring(32, 40)}"
        val objectName = "od_${eHash.substring(40, 48)}"
        val tokenField = "${eHash.substring(48, 64)}_${eHash.substring(56, 64)}"
        val keyFrag2Field = "${rHash.substring(0, 16)}_${rHash.substring(16, 24)}"

        val container = slot(obfData, containerName)?.jsonObject ?: return null
        val array = slot(container, arrayName)?.jsonArray ?: return null
        val firstItem = (array.firstOrNull() as? JsonPrimitive)?.intOrNull
            ?.let { data.getOrNull(it) }?.jsonObject
            ?: return null
        val obfObj = slot(firstItem, objectName)?.jsonObject ?: return null

        val frag1B64 = slot(obfObj, keyField)?.jsonPrimitive?.contentOrNull ?: return null
        val ivB64 = slot(obfObj, ivField)?.jsonPrimitive?.contentOrNull ?: return null
        val frag2B64 = slot(slots, keyFrag2Field)?.jsonPrimitive?.contentOrNull ?: return null
        val token = slot(slots, tokenField)?.jsonPrimitive?.contentOrNull ?: return null

        val tokenHeaders = Headers.Builder()
            .add("User-Agent", USER_AGENT)
            .add("Referer", "$flixBase/e/$embedId?v=$variant")
            .build()

        val m3u8Json = fastClient.newCall(
            GET("$flixBase/api/m3u8/$token", tokenHeaders),
        ).execute().use { res ->
            if (res.isSuccessful) res.body?.string().orEmpty() else null
        } ?: return null

        val m3u8Obj = json.parseToJsonElement(m3u8Json).jsonObject
        val vidKey = sha256Hex("${token}vid").substring(0, 10)
        val keyKey = sha256Hex("${token}key").substring(0, 10)
        val encVidB64 = m3u8Obj[vidKey]?.jsonPrimitive?.contentOrNull ?: return null
        val frag3B64 = m3u8Obj[keyKey]?.jsonPrimitive?.contentOrNull ?: return null

        val seedInt = seed.substring(0, 8).toLong(16).toInt()
        val mixedResult = MiniWasm.run(
            wasmBytes = decodeBase64(wPayloadB64),
            frag1 = decodeBase64(frag1B64),
            frag2 = decodeBase64(frag2B64),
            frag3 = decodeBase64(frag3B64),
            seed = seedInt,
        )

        val seedBytes = seed.toByteArray(Charsets.UTF_8)
        val derived = pbkdf2HmacSha256(mixedResult.mixed, seedBytes, 1000, 32)
        for (i in derived.indices) {
            derived[i] = (derived[i].toInt() xor (seedBytes[i % seedBytes.size].toInt() and 0xFF)).toByte()
        }
        val aesKey = MessageDigest.getInstance("SHA-256").digest(derived)

        val cipher = Cipher.getInstance("AES/CBC/PKCS5Padding")
        cipher.init(
            Cipher.DECRYPT_MODE,
            SecretKeySpec(aesKey, "AES"),
            IvParameterSpec(decodeBase64(ivB64)),
        )
        val masterUrl = String(cipher.doFinal(decodeBase64(encVidB64)), Charsets.UTF_8).trim()
        if (!masterUrl.startsWith("https://")) return null

        val streamId = M3u8Proxy.register(masterUrl, mixedResult.playlistKey, streamHeaders)
        val proxyUrl = M3u8Proxy.masterUrl(streamId, masterUrl)
        val fallbackSubHost = (slot(slots, "subtitle_fallback_host") as? JsonPrimitive)?.contentOrNull

        val tracks = parseSubtitles(data, slots, streamId, fallbackSubHost)
        val audioType = slot(slots, "audio_type")?.jsonPrimitive?.contentOrNull.orEmpty()
        val titleHint = slot(slots, "video_title")?.jsonPrimitive?.contentOrNull.orEmpty()
        val resPart = Regex("""(\d{3,4}p)""").find(titleHint)?.groupValues?.getOrNull(1) ?: "HD"
        val typeLabel = when {
            audioType.equals("dual", ignoreCase = true) -> "Sub & Dub"
            else -> "Sub"
        }

        return Video(
            url = proxyUrl,
            quality = "1Anime - $typeLabel $resPart (Multi-Quality)",
            videoUrl = proxyUrl,
            headers = streamHeaders,
            subtitleTracks = tracks,
        )
    }

    private fun parseSubtitles(
        data: JsonArray,
        slots: JsonObject,
        streamId: String,
        fallbackSubHost: String?,
    ): List<Track> {
        val subsIdx = slots["subtitles"]?.jsonPrimitive?.intOrNull ?: return emptyList()
        val subsArr = data.getOrNull(subsIdx) as? JsonArray ?: return emptyList()

        data class SubItem(val track: Track, val isDefault: Boolean, val isEnglish: Boolean, val isBitmap: Boolean)

        fun resolveStr(obj: JsonObject, key: String): String? {
            val idx = (obj[key] as? JsonPrimitive)?.intOrNull ?: return null
            if (idx < 0 || idx >= data.size) return null
            return (data[idx] as? JsonPrimitive)?.contentOrNull
        }

        fun resolveBool(obj: JsonObject, key: String): Boolean {
            val idx = (obj[key] as? JsonPrimitive)?.intOrNull ?: return false
            if (idx < 0 || idx >= data.size) return false
            return (data[idx] as? JsonPrimitive)?.booleanOrNull == true
        }

        val items = subsArr.mapNotNull { el ->
            val idx = (el as? JsonPrimitive)?.intOrNull ?: return@mapNotNull null
            val obj = data.getOrNull(idx) as? JsonObject ?: return@mapNotNull null
            val url = resolveStr(obj, "url")?.takeIf { it.startsWith("http") } ?: return@mapNotNull null
            val label = resolveStr(obj, "language")?.takeIf(String::isNotBlank) ?: "Subtitle"
            val isDefault = resolveBool(obj, "default")
            val isEnglish = label.contains("english", ignoreCase = true)
            val isBitmap = url.substringBefore('?').lowercase(Locale.US).endsWith(".sup")
            val proxiedUrl = M3u8Proxy.registerSubtitle(streamId, url, fallbackSubHost)
            SubItem(Track(proxiedUrl, label), isDefault, isEnglish, isBitmap)
        }

        val filtered = if (items.any { !it.isBitmap }) items.filter { !it.isBitmap } else items
        return filtered.sortedWith(
            compareByDescending<SubItem> { it.isDefault }
                .thenByDescending { it.isEnglish },
        ).map { it.track }
    }

    // ============================== Filters ===============================

    override fun getFilterList(): AnimeFilterList = AnimeFilterList(
        SortFilter(),
        FormatFilter(),
        StatusFilter(),
        SeasonFilter(),
        YearFilter(),
        AudioFilter(),
        GenreGroup(GENRES.map { GenreCheckBox(it) }),
    )

    private class SortFilter : AnimeFilter.Select<String>(
        "Sort",
        arrayOf(
            "Popularity",
            "Trending",
            "Top Rated",
            "Latest Episode",
            "Most Viewed (Hour)",
            "Favorites",
            "Newest Release",
            "Oldest Release",
            "Most Episodes",
        ),
    ) {
        private val sortValues = arrayOf(
            "POPULARITY_DESC",
            "TRENDING_DESC",
            "SCORE_DESC",
            "LAST_SUBDUB_EPISODE_DESC",
            "VIEWS_HOUR_DESC",
            "FAVORITES_DESC",
            "START_DATE_DESC",
            "START_DATE_ASC",
            "EPISODES_DESC",
        )
        fun selectedValue(): String = sortValues[state]
    }

    private class FormatFilter : AnimeFilter.Select<String>(
        "Format",
        arrayOf("Any", "TV", "TV Short", "Movie", "Special", "OVA", "ONA", "Music"),
    ) {
        private val formatValues = arrayOf(null, "TV", "TV_SHORT", "MOVIE", "SPECIAL", "OVA", "ONA", "MUSIC")
        fun selectedValue(): String? = formatValues[state]
    }

    private class StatusFilter : AnimeFilter.Select<String>(
        "Status",
        arrayOf("Any", "Releasing", "Finished", "Not Yet Released", "Cancelled"),
    ) {
        private val statusValues = arrayOf(null, "RELEASING", "FINISHED", "NOT_YET_RELEASED", "CANCELLED")
        fun selectedValue(): String? = statusValues[state]
    }

    private class SeasonFilter : AnimeFilter.Select<String>(
        "Season",
        arrayOf("Any", "Winter", "Spring", "Summer", "Fall"),
    ) {
        private val seasonValues = arrayOf(null, "WINTER", "SPRING", "SUMMER", "FALL")
        fun selectedValue(): String? = seasonValues[state]
    }

    private class YearFilter : AnimeFilter.Text("Year (e.g. 2026)")

    private class AudioFilter : AnimeFilter.Select<String>(
        "Audio",
        arrayOf("Any", "Sub", "Dub", "Sub & Dub"),
    ) {
        private val audioValues = arrayOf("any", "sub", "dub", "both")
        fun selectedValue(): String = audioValues[state]
    }

    private class GenreCheckBox(name: String) : AnimeFilter.CheckBox(name)

    private class GenreGroup(genres: List<GenreCheckBox>) : AnimeFilter.Group<GenreCheckBox>("Genres", genres)

    // ============================== Helpers ===============================

    private fun AnimeItem.toSAnime(): SAnime? {
        val mediaId = id ?: return null
        val displayTitle = title?.display() ?: return null
        return SAnime.create().apply {
            title = displayTitle
            thumbnail_url = poster?.best()
            url = "/anime/$mediaId"
        }
    }

    private fun extractAnimeId(url: String): Int? =
        Regex("""/anime/(\d+)""").find(url)?.groupValues?.getOrNull(1)?.toIntOrNull()
            ?: url.trim().toIntOrNull()

    private fun parseEpisodeRef(url: String): Pair<Int, String> {
        val parts = url.split("|")
        val id = parts.getOrNull(0)?.toIntOrNull() ?: 0
        val ep = parts.getOrNull(1)?.takeIf(String::isNotBlank) ?: "1"
        return id to ep
    }

    private fun formatEpisodeNumber(num: Double): String {
        val asInt = num.toInt()
        return if (num == asInt.toDouble()) asInt.toString() else num.toString()
    }

    private fun extractStudioNames(el: JsonElement?): List<String> {
        if (el == null) return emptyList()
        val objects = when (el) {
            is JsonArray -> el.mapNotNull { it as? JsonObject }
            is JsonObject -> listOf(el)
            else -> emptyList()
        }
        return objects.mapNotNull { obj ->
            (obj["studio"] as? JsonObject)?.get("name")?.jsonPrimitive?.contentOrNull
                ?: obj["name"]?.jsonPrimitive?.contentOrNull
        }.filter(String::isNotBlank).distinct()
    }

    private fun cleanHtml(raw: String?): String {
        if (raw.isNullOrBlank()) return ""
        return raw
            .replace(Regex("""<br\s*/?>""", RegexOption.IGNORE_CASE), "\n")
            .replace(Regex("""</p>""", RegexOption.IGNORE_CASE), "\n\n")
            .replace(Regex("""<[^>]+>"""), "")
            .replace("&amp;", "&")
            .replace("&lt;", "<")
            .replace("&gt;", ">")
            .replace("&quot;", "\"")
            .replace("&#39;", "'")
            .replace("&nbsp;", " ")
            .replace(Regex("""\n{3,}"""), "\n\n")
            .trim()
    }

    private fun formatLabel(raw: String): String = when (raw.uppercase(Locale.US)) {
        "TV_SHORT" -> "TV Short"
        else -> raw
    }

    private fun parseDate(raw: String?): Long {
        if (raw.isNullOrBlank()) return 0L
        return runCatching {
            dateFormat.parse(raw.substringBefore("T").take(10))?.time ?: 0L
        }.getOrDefault(0L)
    }

    private fun sha256Hex(input: String): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(input.toByteArray(Charsets.UTF_8))
        val hex = CharArray(digest.size * 2)
        val chars = "0123456789abcdef"
        for (i in digest.indices) {
            val v = digest[i].toInt() and 0xFF
            hex[i * 2] = chars[v ushr 4]
            hex[i * 2 + 1] = chars[v and 0x0F]
        }
        return String(hex)
    }

    private fun pbkdf2HmacSha256(
        password: ByteArray,
        salt: ByteArray,
        iterations: Int,
        keyLength: Int,
    ): ByteArray {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(password, "HmacSHA256"))
        val hashLen = mac.macLength
        val blocks = (keyLength + hashLen - 1) / hashLen
        val out = ByteArray(blocks * hashLen)
        val blockIdx = ByteArray(4)

        for (b in 1..blocks) {
            blockIdx[0] = (b ushr 24).toByte()
            blockIdx[1] = (b ushr 16).toByte()
            blockIdx[2] = (b ushr 8).toByte()
            blockIdx[3] = b.toByte()

            mac.reset()
            mac.update(salt)
            mac.update(blockIdx)
            var u = mac.doFinal()
            val t = u.copyOf()

            for (i in 1 until iterations) {
                mac.reset()
                u = mac.doFinal(u)
                for (j in t.indices) {
                    t[j] = (t[j].toInt() xor u[j].toInt()).toByte()
                }
            }
            System.arraycopy(t, 0, out, (b - 1) * hashLen, hashLen)
        }
        return out.copyOf(keyLength)
    }

    companion object {
        private const val PER_PAGE = 24
        private const val USER_AGENT =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"

        private val GENRES = listOf(
            "Action",
            "Adventure",
            "Comedy",
            "Drama",
            "Ecchi",
            "Fantasy",
            "Horror",
            "Mahou Shoujo",
            "Mecha",
            "Music",
            "Mystery",
            "Psychological",
            "Romance",
            "Sci-Fi",
            "Slice of Life",
            "Sports",
            "Supernatural",
            "Thriller",
        )

        private val B64_TABLE = IntArray(128) { -1 }.apply {
            for (c in 'A'..'Z') this[c.code] = c - 'A'
            for (c in 'a'..'z') this[c.code] = c - 'a' + 26
            for (c in '0'..'9') this[c.code] = c - '0' + 52
            this['+'.code] = 62
            this['/'.code] = 63
            this['-'.code] = 62
            this['_'.code] = 63
        }

        internal fun decodeBase64(input: String): ByteArray {
            val clean = input.trim()
            val out = ByteArray((clean.length * 3) / 4 + 3)
            var outPos = 0
            var buf = 0
            var bits = 0
            for (ch in clean) {
                val code = ch.code
                if (code >= 128) continue
                if (ch == '=') break
                val v = B64_TABLE[code]
                if (v < 0) continue
                buf = (buf shl 6) or v
                bits += 6
                if (bits >= 8) {
                    bits -= 8
                    out[outPos++] = ((buf ushr bits) and 0xFF).toByte()
                }
            }
            return out.copyOf(outPos)
        }
    }

    // ================================ DTOs ================================

    @Serializable
    data class CatalogEnvelope(
        @SerialName("page_info") val pageInfo: PageInfo? = null,
        val data: List<AnimeItem> = emptyList(),
    )

    @Serializable
    data class PageInfo(
        @SerialName("has_next_page") val hasNextPage: Boolean? = null,
    )

    @Serializable
    data class AnimeItem(
        val id: Int? = null,
        val title: MediaTitle? = null,
        val poster: MediaPoster? = null,
    )

    @Serializable
    data class AnimeDetail(
        val id: Int = 0,
        val description: String? = null,
        val status: String? = null,
        val format: String? = null,
        val season: String? = null,
        @SerialName("season_year") val seasonYear: Int? = null,
        val score: Int? = null,
        @SerialName("sub_count") val subCount: Int? = null,
        @SerialName("dub_count") val dubCount: Int? = null,
        val title: MediaTitle? = null,
        val poster: MediaPoster? = null,
        val genres: List<GenreItem> = emptyList(),
        val studios: JsonElement? = null,
    )

    @Serializable
    data class MediaTitle(
        val english: String? = null,
        val romaji: String? = null,
        val native: String? = null,
    ) {
        fun display(): String? =
            english?.takeIf(String::isNotBlank)
                ?: romaji?.takeIf(String::isNotBlank)
                ?: native?.takeIf(String::isNotBlank)
    }

    @Serializable
    data class MediaPoster(
        val large: String? = null,
        val medium: String? = null,
        val small: String? = null,
    ) {
        fun best(): String? =
            large?.takeIf { it.startsWith("http") }
                ?: medium?.takeIf { it.startsWith("http") }
                ?: small?.takeIf { it.startsWith("http") }
    }

    @Serializable
    data class GenreItem(val name: String? = null)

    @Serializable
    data class EpisodesEnvelope(
        val episodes: List<EpisodeItem> = emptyList(),
    )

    @Serializable
    data class EpisodeItem(
        val title: String? = null,
        val number: Double? = null,
        val date: String? = null,
        val sub: Boolean? = null,
        val dub: Boolean? = null,
    )

    @Serializable
    data class ZenEmbedResponse(
        val playerUrl: String? = null,
        val accessId: String? = null,
        val audio: String? = null,
    )
}
