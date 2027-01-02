package com.xr3ed.layarkacaxr.inner

import android.util.Log
import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.LoadResponse.Companion.addActors
import com.lagradost.cloudstream3.LoadResponse.Companion.addImdbId
import com.lagradost.cloudstream3.LoadResponse.Companion.addTMDbId
import com.lagradost.cloudstream3.LoadResponse.Companion.addTrailer
import com.lagradost.cloudstream3.utils.*
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.ResponseBody.Companion.toResponseBody
import org.json.JSONArray
import org.json.JSONObject
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import java.io.ByteArrayInputStream
import java.net.URI
import java.net.URLDecoder
import java.net.URLEncoder
import java.util.Locale
import java.util.zip.GZIPInputStream

data class TmdbMetadata(
    val tmdbId: Int?,
    val backdropUrl: String?,
    val logoUrl: String?,
    val actors: List<ActorData>
)

data class TmdbEpisodeDetail(
    val name: String?,
    val overview: String?,
    val stillUrl: String?,
    val score: Score?,
    val airDate: String?
)

class LayarKacaXR : MainAPI() {
    override var mainUrl = "https://tv14.lk21official.cc"
    private var seriesUrl = "https://tv1.nontondrama.vip"
    private val searchUrl = "https://gudangvape.com"
    override var name = "LayarKacaXR"
    override val hasMainPage = true
    override val hasQuickSearch = true
    override val hasDownloadSupport = true
    override var lang = "id"
    override val supportedTypes = setOf(TvType.Movie, TvType.TvSeries, TvType.AsianDrama)

    private val tmdbApiKey = "896e76ba000dbe957bff1829ee89efd0"

    private val headers = mapOf(
        "User-Agent" to "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/149.0.0.0 Safari/537.36",
        "Accept" to "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8",
        "Accept-Language" to "id-ID,id;q=0.9,en-US;q=0.8,en;q=0.7"
    )

    private var cachedMainDoc: Document? = null
    private var cachedMainTime: Long = 0L
    private var cachedSeriesDoc: Document? = null
    private var cachedSeriesTime: Long = 0L

    override val mainPage = mainPageOf(
        "$mainUrl/top-movie-today/page/" to "KONTEN UNGGULAN",
        "$seriesUrl/top-series-today/page/" to "SERIES UNGGULAN",
        "$mainUrl/latest/page/" to "Film Terbaru",
        "$seriesUrl/latest-series/page/" to "SERIES UPDATE",
        "$mainUrl/populer/page/" to "TOP BULAN INI",
        "$mainUrl/rekomendasi-film-pintar/page/" to "Rekomendasi Untukmu",
        "$mainUrl/nonton-bareng-keluarga/page/" to "Nonton Bareng Keluarga",
        "$mainUrl/genre/action/page/" to "Action Terbaru",
        "$mainUrl/maraton-drakor/page/" to "Maraton Drakor",
        "$mainUrl/genre/horror/page/" to "Horror Terbaru",
        "$mainUrl/genre/romance/page/" to "Romance Terbaru",
        "$mainUrl/genre/comedy/page/" to "Comedy Terbaru",
        "$mainUrl/country/south-korea/page/" to "Korea Terbaru",
        "$mainUrl/country/thailand/page/" to "Thailand Terbaru",
        "$mainUrl/country/india/page/" to "India Terbaru",
        "$mainUrl/latest/page/" to "Daftar Lengkap Film Terbaru"
    )

    // ========================================================================
    // 1. MAIN PAGE & HOMEPAGE CACHE
    // ========================================================================

    private suspend fun getHomepageDocument(url: String): Document? {
        val now = System.currentTimeMillis()
        val isSeries = url.contains("nontondrama", true) ||
            url.contains("latest-series", true) ||
            url.contains("series", true)

        if (isSeries) {
            cachedSeriesDoc?.takeIf { now - cachedSeriesTime < 15_000L }?.let { return it }

            val directDoc = runCatching {
                app.get(seriesUrl, headers = headers, timeout = 20L).document
            }.getOrNull()?.takeIf { it.body().children().isNotEmpty() }

            if (directDoc != null) {
                cachedSeriesDoc = directDoc
                cachedSeriesTime = now
                return directDoc
            }

            // Auto-fallback domain series lewat /nontondrama -> a#openNow
            val fallbackDoc = runCatching {
                val gateDoc = app.get("$mainUrl/nontondrama", headers = headers, timeout = 15L).document
                val targetHref = gateDoc.selectFirst("a#openNow")?.attr("href")
                    ?.takeIf { it.isNotBlank() } ?: return@runCatching null
                val resp = app.get(targetHref, headers = headers, timeout = 15L)
                if (resp.document.body().children().isNotEmpty()) {
                    seriesUrl = resp.url.trimEnd('/')
                    resp.document
                } else null
            }.getOrNull()

            if (fallbackDoc != null) {
                cachedSeriesDoc = fallbackDoc
                cachedSeriesTime = now
            }
            return fallbackDoc
        } else {
            cachedMainDoc?.takeIf { now - cachedMainTime < 15_000L }?.let { return it }
            val doc = runCatching {
                app.get(mainUrl, headers = headers, timeout = 30L).document
            }.getOrNull()?.takeIf { it.body().children().isNotEmpty() }

            if (doc != null) {
                cachedMainDoc = doc
                cachedMainTime = now
            }
            return doc
        }
    }

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val rawUrl = when {
            request.data.startsWith("main:") -> mainUrl + request.data.removePrefix("main:")
            request.data.startsWith("series:") -> seriesUrl + request.data.removePrefix("series:")
            else -> request.data
        }.let(::normalizeMirrorUrl)

        if (page == 1) {
            val homeDoc = runCatching { getHomepageDocument(rawUrl) }.getOrNull()
            if (homeDoc != null) {
                val sectionItems = parseHomepageSection(homeDoc, request.name)
                if (sectionItems.isNotEmpty()) {
                    return newHomePageResponse(request.name, sectionItems, true)
                }
            }
        }

        val pagedUrl = buildPagedUrl(rawUrl, page)
        val doc = runCatching {
            app.get(pagedUrl, headers = headers, timeout = 30L).document
        }.getOrNull()

        val items = doc?.let { parseCards(it, pagedUrl).distinctBy { card -> card.url } } ?: emptyList()
        val hasNext = doc?.let { hasNextPage(it, page) } ?: false
        return newHomePageResponse(request.name, items, hasNext)
    }

    private fun parseHomepageSection(document: Document, sectionTitle: String): List<SearchResponse> {
        val container = if (
            sectionTitle.equals("KONTEN UNGGULAN", true) ||
            sectionTitle.equals("SERIES UNGGULAN", true)
        ) {
            document.selectFirst("section.featured, div[aria-label='Film Unggulan'], div[aria-label='Series Unggulan']")
        } else {
            val heading = document.select("h2").firstOrNull {
                it.text().contains(sectionTitle, ignoreCase = true)
            } ?: return emptyList()
            heading.parent()?.nextElementSibling() ?: heading.nextElementSibling()
        } ?: return emptyList()

        val base = if (sectionTitle.contains("SERIES", true)) seriesUrl else mainUrl
        val map = LinkedHashMap<String, SearchResponse>()
        container.select("article, li.slider, div.item, div.card").forEach { el ->
            el.toSearchResult(base)?.let { map[it.url] = it }
        }
        if (map.isEmpty()) {
            container.select("a[href]:has(img)").forEach { el ->
                el.toSearchResult(base)?.let { map[it.url] = it }
            }
        }
        return map.values.toList()
    }

    // ========================================================================
    // 2. SEARCH
    // ========================================================================

    override suspend fun quickSearch(query: String): List<SearchResponse> = search(query)

    override suspend fun search(query: String): List<SearchResponse> = search(query, 1).items

    override suspend fun search(query: String, page: Int): SearchResponseList {
        val trimmed = query.trim()
        if (trimmed.isBlank()) return newSearchResponseList(emptyList(), false)

        val encoded = URLEncoder.encode(trimmed, "UTF-8")
        val endpoints = listOf(
            "$searchUrl/search.php?s=$encoded",
            "$mainUrl/?s=$encoded",
            "$mainUrl/search/$encoded",
            "$seriesUrl/?s=$encoded"
        )

        for (endpoint in endpoints) {
            val text = runCatching {
                app.get(endpoint, headers = headers, referer = mainUrl, timeout = 30L)
                    .text.cleanEscaped()
            }.getOrNull().orEmpty()

            if (text.isBlank()) continue

            if (text.trimStart().startsWith("{")) {
                val jsonItems = parseSearchJson(text)
                if (jsonItems.isNotEmpty()) {
                    return newSearchResponseList(jsonItems, false)
                }
            }

            val doc = Jsoup.parse(text, endpoint)
            val cards = parseCards(doc, endpoint).distinctBy { it.url }
            if (cards.isNotEmpty()) {
                return newSearchResponseList(cards, hasNextPage(doc, page))
            }
        }

        return newSearchResponseList(emptyList(), false)
    }

    private fun parseSearchJson(text: String): List<SearchResponse> {
        val results = ArrayList<SearchResponse>()
        runCatching {
            val arr = JSONObject(text).optJSONArray("data") ?: JSONArray()
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                val title = obj.optString("title").cleanTitle()
                val rawSlug = obj.optString("slug")
                val type = obj.optString("type")
                if (title.isBlank() || rawSlug.isBlank()) continue

                val poster = obj.optString("poster").takeIf { it.isNotBlank() }
                    ?.let { "https://cover.showcdnx.com/wp-content/uploads/$it" }

                val href = if (rawSlug.startsWith("http", true)) {
                    rawSlug
                } else if (type.equals("series", true)) {
                    "$seriesUrl/${rawSlug.trimStart('/')}"
                } else {
                    "$mainUrl/${rawSlug.trimStart('/')}"
                }

                val year = obj.optString("year").takeIf { it.isNotBlank() }?.toIntOrNull()
                    ?: Regex("""\b(19\d\d|20\d\d)\b""").find(title)?.groupValues?.getOrNull(1)?.toIntOrNull()
                val quality = getQualityFromString(obj.optString("quality").takeIf { it.isNotBlank() })
                val rating = obj.optString("rating").takeIf { it.isNotBlank() }?.toDoubleOrNull()

                if (type.equals("series", true)) {
                    results.add(
                        newTvSeriesSearchResponse(title, href, TvType.TvSeries) {
                            this.posterUrl = poster
                            this.quality = quality
                            if (rating != null) this.score = Score.from10(rating)
                            this.year = year
                        }
                    )
                } else {
                    results.add(
                        newMovieSearchResponse(title, href, TvType.Movie) {
                            this.posterUrl = poster
                            this.quality = quality
                            if (rating != null) this.score = Score.from10(rating)
                            this.year = year
                        }
                    )
                }
            }
        }
        return results
    }

    // ========================================================================
    // 3. LOAD DETAIL & TMDB ENRICHMENT
    // ========================================================================

    override suspend fun load(url: String): LoadResponse {
        val normalized = normalizeMirrorUrl(normalizeUrl(url, mainUrl))
        var resp = app.get(normalized, headers = headers, referer = mainUrl, timeout = 30L)
        var doc = resp.document

        doc.selectFirst("a#openNow")?.attr("href")?.takeIf { it.isNotBlank() }?.let { gateHref ->
            resp = app.get(normalizeUrl(gateHref, normalized), headers = headers, referer = normalized, timeout = 30L)
            doc = resp.document
        }

        val finalUrl = resp.url
        val title = listOf(
            doc.selectFirst("h1.entry-title")?.text(),
            doc.selectFirst(".entry-title")?.text(),
            doc.selectFirst("div.data h1")?.text(),
            doc.selectFirst(".movie-info h1")?.text(),
            doc.selectFirst("h1")?.text(),
            doc.selectFirst("meta[property=og:title]")?.attr("content"),
            finalUrl.substringAfterLast("/").replace("-", " ")
        ).firstOrNull { !it.isNullOrBlank() }?.cleanTitle() ?: name

        val posterEl = doc.selectFirst(
            "meta[property=og:image], meta[name=twitter:image], .poster img, .thumb img, img.wp-post-image, article img, img"
        )
        val poster = fixUrlNull(
            posterEl?.let { if (it.hasAttr("content")) it.attr("content") else it.getImageAttr() }
        )

        val plot = listOf(
            doc.selectFirst(".synopsis")?.text(),
            doc.selectFirst(".wp-content p")?.text(),
            doc.selectFirst(".entry-content p")?.text(),
            doc.selectFirst(".meta-info")?.text(),
            doc.selectFirst("meta[name=description]")?.attr("content")
        ).firstOrNull { !it.isNullOrBlank() }?.trim()

        val tags = doc.select("a[href*='/genre/'], a[href*='/country/'], a[href*='/category/']")
            .map { it.text().trim() }
            .filter { it.isNotBlank() }
            .distinct()

        val recommendations = parseCards(doc, finalUrl)
            .filterNot { it.url == url }
            .distinctBy { it.url }

        val parsedEpisodes = parseEpisodes(doc, finalUrl, poster)
        val isSeries = parsedEpisodes.size > 1 ||
            doc.select("#season-data, script#season-data, .episode, a[href*='episode']").isNotEmpty() ||
            finalUrl.contains("nontondrama", true) ||
            (seriesUrl.isNotBlank() && finalUrl.contains(seriesUrl.substringAfter("://"), true))

        val year = doc.selectFirst("span[itemprop='datePublished'], .year, a[href*='/year/']")
            ?.text()?.trim()?.toIntOrNull()
            ?: Regex("""\b(19\d\d|20\d\d)\b""").find(title)?.groupValues?.getOrNull(1)?.toIntOrNull()

        val duration = parseDuration(
            doc.selectFirst("span[itemprop='duration'], .duration, [class*='duration']")?.text()
        )

        val ratingText = doc.selectFirst("span[itemprop='ratingValue'], .rating, .score")?.text()?.trim()
        val ratingVal = Regex("""(\d+(?:\.\d+)?)""").find(ratingText.orEmpty())?.value?.toDoubleOrNull()
        val score = ratingVal?.let { Score.from10(it) }

        val actorNames = ArrayList<String>()
        doc.select("a[href*='/artist/'], a[href*='/actor/'], .cast a, .actors a").forEach { el ->
            val actor = el.text().trim()
            if (actor.isNotBlank() && !actor.equals("CAST", true)) actorNames.add(actor)
        }
        doc.select("script[type='application/ld+json']").forEach { script ->
            runCatching {
                val arr = JSONObject(script.data()).optJSONArray("actor") ?: return@runCatching
                for (i in 0 until arr.length()) {
                    val actor = arr.optJSONObject(i)?.optString("name")?.trim().orEmpty()
                    if (actor.isNotBlank() && !actor.equals("CAST", true)) actorNames.add(actor)
                }
            }
        }
        val distinctActors = actorNames.distinct()

        val trailer = doc.select("a[href*='youtube.com'], a[href*='youtu.be'], iframe[src*='youtube.com'], a.trailer")
            .mapNotNull { el ->
                val raw = el.attr("href").ifBlank { el.attr("src") }
                if (raw.contains("youtube.com") || raw.contains("youtu.be")) fixUrlNull(raw) else null
            }.firstOrNull()

        val imdbId = doc.select("a[href*='imdb.com/title/']")
            .mapNotNull { Regex("""tt\d+""").find(it.attr("href"))?.value }
            .firstOrNull()

        val tmdb = fetchTmdbInfo(title, year, isSeries, imdbId)
        val backdrop = tmdb?.backdropUrl ?: poster
        val logo = tmdb?.logoUrl

        val finalEpisodes = if (isSeries && tmdb?.tmdbId != null && parsedEpisodes.isNotEmpty()) {
            val seasons = parsedEpisodes.mapNotNull { it.season }.distinct().ifEmpty { listOf(1) }
            val seasonMap = LinkedHashMap<Pair<Int, Int>, TmdbEpisodeDetail>()
            seasons.amap { s ->
                fetchTmdbSeasonEpisodes(tmdb.tmdbId, s).forEach { (epNum, detail) ->
                    synchronized(seasonMap) { seasonMap[s to epNum] = detail }
                }
            }
            parsedEpisodes.map { ep ->
                val detail = seasonMap[(ep.season ?: 1) to (ep.episode ?: 1)]
                if (detail != null) {
                    detail.name?.takeIf { it.isNotBlank() }?.let { ep.name = it }
                    detail.overview?.takeIf { it.isNotBlank() }?.let { ep.description = it }
                    detail.stillUrl?.takeIf { it.isNotBlank() }?.let { ep.posterUrl = it }
                    detail.score?.let { ep.score = it }
                    detail.airDate?.takeIf { it.isNotBlank() }?.let { ep.addDate(it) }
                }
                ep
            }
        } else {
            parsedEpisodes
        }

        return if (isSeries) {
            val eps = finalEpisodes.ifEmpty {
                listOf(
                    newEpisode(url) {
                        this.name = title
                        this.episode = 1
                        this.posterUrl = poster
                    }
                )
            }
            newTvSeriesLoadResponse(title, url, TvType.TvSeries, eps) {
                this.posterUrl = poster
                this.backgroundPosterUrl = backdrop
                this.logoUrl = logo
                this.plot = plot
                this.tags = tags
                this.year = year
                this.duration = duration
                this.score = score
                this.recommendations = recommendations
                if (!tmdb?.actors.isNullOrEmpty()) this.actors = tmdb.actors
                else if (distinctActors.isNotEmpty()) addActors(distinctActors)
                addTrailer(trailer)
                addImdbId(imdbId)
                addTMDbId(tmdb?.tmdbId?.toString())
            }
        } else {
            newMovieLoadResponse(title, url, TvType.Movie, url) {
                this.posterUrl = poster
                this.backgroundPosterUrl = backdrop
                this.logoUrl = logo
                this.plot = plot
                this.tags = tags
                this.year = year
                this.duration = duration
                this.score = score
                this.recommendations = recommendations
                if (!tmdb?.actors.isNullOrEmpty()) this.actors = tmdb.actors
                else if (distinctActors.isNotEmpty()) addActors(distinctActors)
                addTrailer(trailer)
                addImdbId(imdbId)
                addTMDbId(tmdb?.tmdbId?.toString())
            }
        }
    }

    private suspend fun fetchTmdbInfo(
        title: String,
        year: Int?,
        isSeries: Boolean,
        imdbId: String?
    ): TmdbMetadata? {
        if (tmdbApiKey.isBlank()) return null
        return withTimeoutOrNull(4000L) {
            runCatching {
                val type = if (isSeries) "tv" else "movie"
                var tmdbId: Int? = null

                if (!imdbId.isNullOrBlank()) {
                    val findJson = JSONObject(
                        app.get("https://api.themoviedb.org/3/find/$imdbId?api_key=$tmdbApiKey&external_source=imdb_id").text
                    )
                    val arr = findJson.optJSONArray(if (isSeries) "tv_results" else "movie_results")
                    tmdbId = arr?.optJSONObject(0)?.optInt("id")?.takeIf { it > 0 }
                }

                if (tmdbId == null) {
                    val q = URLEncoder.encode(title, "UTF-8")
                    val yearParam = if (year != null) {
                        if (isSeries) "&first_air_date_year=$year" else "&year=$year"
                    } else ""
                    val searchJson = JSONObject(
                        app.get("https://api.themoviedb.org/3/search/$type?api_key=$tmdbApiKey&query=$q$yearParam").text
                    )
                    tmdbId = searchJson.optJSONArray("results")?.optJSONObject(0)?.optInt("id")?.takeIf { it > 0 }
                }

                val id = tmdbId ?: return@runCatching null
                val detailJson = JSONObject(
                    app.get(
                        "https://api.themoviedb.org/3/$type/$id?api_key=$tmdbApiKey&append_to_response=credits,images&include_image_language=en,null,id"
                    ).text
                )

                val backdrop = detailJson.optString("backdrop_path").takeIf { it.isNotBlank() && it != "null" }
                    ?.let { "https://image.tmdb.org/t/p/w1280$it" }
                val logo = detailJson.optJSONObject("images")?.optJSONArray("logos")
                    ?.optJSONObject(0)?.optString("file_path")
                    ?.takeIf { it.isNotBlank() && it != "null" && !it.endsWith(".svg", true) }
                    ?.let { "https://image.tmdb.org/t/p/w500$it" }

                val actors = buildList {
                    val castArr = detailJson.optJSONObject("credits")?.optJSONArray("cast") ?: return@buildList
                    for (i in 0 until minOf(castArr.length(), 15)) {
                        val c = castArr.optJSONObject(i) ?: continue
                        val actorName = c.optString("name").takeIf { it.isNotBlank() } ?: continue
                        val profile = c.optString("profile_path").takeIf { it.isNotBlank() && it != "null" }
                            ?.let { "https://image.tmdb.org/t/p/w185$it" }
                        val role = c.optString("character").takeIf { it.isNotBlank() }
                        add(ActorData(Actor(actorName, profile), roleString = role))
                    }
                }

                TmdbMetadata(id, backdrop, logo, actors)
            }.getOrNull()
        }
    }

    private suspend fun fetchTmdbSeasonEpisodes(tmdbId: Int, seasonNumber: Int): Map<Int, TmdbEpisodeDetail> {
        if (tmdbApiKey.isBlank()) return emptyMap()
        return withTimeoutOrNull(4000L) {
            runCatching {
                val json = JSONObject(
                    app.get(
                        "https://api.themoviedb.org/3/tv/$tmdbId/season/$seasonNumber?api_key=$tmdbApiKey&language=id-ID"
                    ).text
                )
                val arr = json.optJSONArray("episodes") ?: return@runCatching emptyMap()
                val map = LinkedHashMap<Int, TmdbEpisodeDetail>()
                for (i in 0 until arr.length()) {
                    val ep = arr.optJSONObject(i) ?: continue
                    val num = ep.optInt("episode_number", -1)
                    if (num <= 0) continue
                    val still = ep.optString("still_path").takeIf { it.isNotBlank() && it != "null" }
                        ?.let { "https://image.tmdb.org/t/p/w500$it" }
                    val vote = ep.optDouble("vote_average", 0.0).takeIf { it > 0.0 }
                    map[num] = TmdbEpisodeDetail(
                        name = ep.optString("name").takeIf { it.isNotBlank() },
                        overview = ep.optString("overview").takeIf { it.isNotBlank() },
                        stillUrl = still,
                        score = vote?.let { Score.from10(it) },
                        airDate = ep.optString("air_date").takeIf { it.isNotBlank() }
                    )
                }
                map
            }.getOrNull()
        } ?: emptyMap()
    }

    // ========================================================================
    // 4. LOAD LINKS & VIDEO INTERCEPTOR
    // ========================================================================

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val pageUrl = normalizeMirrorUrl(normalizeUrl(data, mainUrl))
        var resp = app.get(pageUrl, headers = headers, referer = mainUrl, timeout = 30L)
        var doc = resp.document

        doc.selectFirst("a#openNow")?.attr("href")?.takeIf { it.isNotBlank() }?.let { gateHref ->
            resp = app.get(normalizeUrl(gateHref, pageUrl), headers = headers, referer = pageUrl, timeout = 30L)
            doc = resp.document
        }

        val finalUrl = resp.url
        val rawText = resp.text.cleanEscaped()
        val directLinks = LinkedHashSet<String>()
        val embedLinks = LinkedHashSet<String>()

        collectDooplayEmbeds(doc, finalUrl, directLinks, embedLinks)
        collectCandidatesFromDocument(doc, finalUrl, directLinks, embedLinks)
        extractPlayableUrls(rawText).forEach { addCandidate(it, pageUrl, directLinks, embedLinks) }

        val unpacked = runCatching {
            getPacked(rawText)?.takeIf { it.isNotEmpty() }?.let { getAndUnpack(rawText) }
        }.getOrNull()
        if (!unpacked.isNullOrBlank()) {
            extractPlayableUrls(unpacked.cleanEscaped()).forEach {
                addCandidate(it, pageUrl, directLinks, embedLinks)
            }
        }

        val urlDecoded = runCatching { URLDecoder.decode(rawText, "UTF-8") }.getOrDefault(rawText)
        if (urlDecoded != rawText) {
            extractPlayableUrls(urlDecoded.cleanEscaped()).forEach {
                addCandidate(it, pageUrl, directLinks, embedLinks)
            }
        }

        var foundAny = false
        val collected = ArrayList<ExtractorLink>()
        val collector: (ExtractorLink) -> Unit = { link ->
            synchronized(collected) { collected.add(link) }
        }

        // Emit direct video links
        directLinks.filterNot(::isJunkLink).distinct()
            .sortedByDescending { qualityFromUrl(it) }
            .forEach { link ->
                emitDirectVideo(name, link, pageUrl, collector)
                foundAny = true
            }

        // Resolve embed links in parallel (max 12)
        val embeds = embedLinks.filterNot(::isJunkLink)
            .distinctBy { canonicalEmbedKey(it) }
            .take(12)

        Log.d("LKXR", "loadLinks embeds(${embeds.size}): $embeds")
        embeds.amap { embed ->
            val before = synchronized(collected) { collected.size }
            runCatching {
                val internal = resolveInternalExtractor(embed)
                if (internal != null) {
                    internal.getUrl(embed, pageUrl, subtitleCallback, collector)
                } else {
                    loadExtractor(embed, pageUrl, subtitleCallback, collector)
                }
            }
            val after = synchronized(collected) { collected.size }
            if (after == before) {
                resolveNestedLinks(embed, pageUrl).forEach { nested ->
                    if (isDirectVideoUrl(nested)) {
                        emitDirectVideo(name, nested, embed, collector)
                    } else {
                        runCatching {
                            val internal = resolveInternalExtractor(nested)
                            if (internal != null) {
                                internal.getUrl(nested, embed, subtitleCallback, collector)
                            } else {
                                loadExtractor(nested, embed, subtitleCallback, collector)
                            }
                        }
                    }
                }
            }
        }

        val snapshot = synchronized(collected) { collected.toList() }
        val serverOrder = listOf("P2P", "CAST", "HYDRAX", "TURBOVIP")

        fun resolveServerGroup(link: ExtractorLink): String = when {
            link.source.contains("P2P", true) || link.name.contains("P2P", true) -> "P2P"
            link.source.contains("CAST", true) || link.name.contains("CAST", true) -> "CAST"
            link.source.contains("HYDRAX", true) || link.name.contains("HYDRAX", true) -> "HYDRAX"
            link.source.contains("TURBOVIP", true) || link.name.contains("TURBOVIP", true) -> "TURBOVIP"
            else -> link.source.ifBlank { link.name }
        }

        val grouped = snapshot.groupBy(::resolveServerGroup)
        val finalLinks = ArrayList<ExtractorLink>()

        for ((serverGroup, groupLinks) in grouped) {
            val byQuality = groupLinks.groupBy { it.quality }
            for ((_, qLinks) in byQuality) {
                val chosen = qLinks.firstOrNull { it.type == ExtractorLinkType.M3U8 }
                    ?: qLinks.firstOrNull()
                    ?: continue

                finalLinks.add(
                    newExtractorLink(name, serverGroup, chosen.url, chosen.type) {
                        this.referer = chosen.referer
                        this.quality = chosen.quality
                        this.headers = chosen.headers
                    }
                )
            }
        }

        finalLinks.sortedWith(
            compareBy<ExtractorLink> { link ->
                val idx = serverOrder.indexOfFirst { it.equals(link.name, true) }
                if (idx >= 0) idx else serverOrder.size
            }.thenByDescending { it.quality }
        ).forEach(callback)

        return finalLinks.isNotEmpty() || foundAny
    }

    override fun getVideoInterceptor(extractorLink: ExtractorLink): Interceptor? {
        if (extractorLink.type != ExtractorLinkType.M3U8) return null
        if (!extractorLink.name.equals("CAST", true) && !extractorLink.name.equals("TURBOVIP", true)) {
            return null
        }

        return Interceptor { chain ->
            val response = chain.proceed(chain.request())
            if (!response.isSuccessful) return@Interceptor response

            val path = response.request.url.encodedPath
            val contentType = response.header("Content-Type").orEmpty()
            if (!path.endsWith(".m3u8", true) && !contentType.contains("mpegurl", true)) {
                return@Interceptor response
            }

            val encoding = response.header("Content-Encoding").orEmpty().trim()
            if (encoding.isNotEmpty() && !encoding.equals("gzip", true) && !encoding.equals("identity", true)) {
                return@Interceptor response
            }

            val body = response.body
            val rawBytes = body.bytes()
            val text = runCatching {
                val decoded = if (encoding.equals("gzip", true)) {
                    GZIPInputStream(ByteArrayInputStream(rawBytes)).use { it.readBytes() }
                } else {
                    rawBytes
                }
                String(decoded, Charsets.UTF_8)
            }.getOrNull()

            val mediaType = body.contentType()
                ?: contentType.takeIf { it.isNotBlank() }?.let { runCatching { it.toMediaType() }.getOrNull() }
                ?: "application/vnd.apple.mpegurl".toMediaType()

            if (text == null) {
                return@Interceptor response.newBuilder()
                    .body(rawBytes.toResponseBody(mediaType))
                    .build()
            }

            var cleaned = if (text.contains("#EXT-X-I-FRAME-STREAM-INF", true)) {
                text.lineSequence()
                    .filterNot { it.trimStart().startsWith("#EXT-X-I-FRAME-STREAM-INF", true) }
                    .joinToString("\n")
            } else {
                text
            }

            val targetQuality = extractorLink.quality
            if (targetQuality != Qualities.Unknown.value &&
                cleaned.contains("#EXT-X-STREAM-INF", true)
            ) {
                val lines = cleaned.lines()
                val outLines = ArrayList<String>(lines.size)
                var matchedAny = false
                var i = 0
                while (i < lines.size) {
                    val line = lines[i]
                    val trimmed = line.trim()
                    if (trimmed.startsWith("#EXT-X-STREAM-INF", true)) {
                        val resMatch = Regex("""RESOLUTION=(\d+)x(\d+)""", RegexOption.IGNORE_CASE).find(trimmed)
                        val w = resMatch?.groupValues?.getOrNull(1)?.toIntOrNull() ?: 0
                        val h = resMatch?.groupValues?.getOrNull(2)?.toIntOrNull() ?: 0
                        val nameMatch = Regex("""NAME="([^"]+)"""", RegexOption.IGNORE_CASE).find(trimmed)
                        val q = resolveQualityFromMeta(
                            width = w,
                            height = h,
                            label = nameMatch?.groupValues?.getOrNull(1)
                        )
                        val nextUriIdx = (i + 1 until lines.size).firstOrNull {
                            val t = lines[it].trim()
                            t.isNotBlank() && !t.startsWith("#")
                        }
                        if (q == targetQuality && nextUriIdx != null) {
                            matchedAny = true
                            for (k in i..nextUriIdx) outLines.add(lines[k])
                        }
                        i = if (nextUriIdx != null) nextUriIdx + 1 else i + 1
                    } else {
                        outLines.add(line)
                        i++
                    }
                }
                if (matchedAny) {
                    cleaned = outLines.joinToString("\n")
                }
            }

            response.newBuilder()
                .removeHeader("Content-Encoding")
                .removeHeader("Content-Length")
                .body(cleaned.toByteArray(Charsets.UTF_8).toResponseBody(mediaType))
                .build()
        }
    }

    // ========================================================================
    // 5. HELPER METHODS
    // ========================================================================

    private suspend fun collectDooplayEmbeds(
        document: Document,
        pageUrl: String,
        directLinks: MutableSet<String>,
        embedLinks: MutableSet<String>
    ) {
        val base = getBaseUrl(pageUrl)
        val options = document.select(
            "#playeroptionsul li[data-post][data-nume][data-type], " +
                ".dooplay_player_option[data-post][data-nume][data-type], " +
                ".player-option[data-post][data-nume][data-type], " +
                "li[data-post][data-nume][data-type], div[data-post][data-nume][data-type]"
        )

        for (el in options) {
            val post = el.attr("data-post").trim()
            val nume = el.attr("data-nume").trim()
            val type = el.attr("data-type").trim()
            if (post.isBlank() || nume.isBlank() || type.isBlank()) continue
            if (nume.contains("trailer", true) || el.text().contains("trailer", true)) continue

            val respText = runCatching {
                app.post(
                    url = "$base/wp-admin/admin-ajax.php",
                    headers = headers + mapOf(
                        "X-Requested-With" to "XMLHttpRequest",
                        "Content-Type" to "application/x-www-form-urlencoded; charset=UTF-8",
                        "Origin" to base
                    ),
                    referer = pageUrl,
                    data = mapOf("action" to "doo_player_ajax", "post" to post, "nume" to nume, "type" to type),
                    timeout = 20L
                ).text.cleanEscaped()
            }.getOrNull().orEmpty()

            parsePlayerPayload(respText, pageUrl, directLinks, embedLinks)
        }
    }

    private fun parsePlayerPayload(
        text: String,
        baseUrl: String,
        directLinks: MutableSet<String>,
        embedLinks: MutableSet<String>
    ) {
        if (text.isBlank()) return
        runCatching {
            val json = JSONObject(text)
            listOf("embed_url", "url", "src", "link").map { json.optString(it) }
                .filter { it.isNotBlank() }
                .forEach { raw ->
                    val decoded = decodePossibleEmbed(raw)
                    addCandidate(decoded, baseUrl, directLinks, embedLinks)
                    Jsoup.parse(decoded).select("iframe[src], iframe[data-src], source[src], video[src]")
                        .forEach { el ->
                            val src = el.attr("data-src").ifBlank { el.attr("src") }.trim()
                            addCandidate(src, baseUrl, directLinks, embedLinks)
                        }
                }
        }
        extractPlayableUrls(text).forEach { addCandidate(it, baseUrl, directLinks, embedLinks) }
        Jsoup.parse(text).select(
            "iframe[src], iframe[data-src], iframe[data-litespeed-src], source[src], video[src], " +
                "embed[src], object[data], a[href], [data-src], [data-video], [data-file], [data-url], [data-embed]"
        ).forEach { el ->
            val raw = sequenceOf(
                "data-video", "data-file", "data-url", "data-embed",
                "data-litespeed-src", "data-src", "data", "src", "href"
            ).map { el.attr(it).trim() }.firstOrNull { it.isNotBlank() }.orEmpty()
            addCandidate(raw, baseUrl, directLinks, embedLinks)
        }
    }

    private fun decodePossibleEmbed(value: String): String {
        val clean = value.cleanEscaped()
        if (clean.contains("<iframe", true) || clean.startsWith("http", true)) return clean
        return runCatching { URLDecoder.decode(clean, "UTF-8") }.getOrDefault(clean)
    }

    private fun collectCandidatesFromDocument(
        document: Document,
        baseUrl: String,
        directLinks: MutableSet<String>,
        embedLinks: MutableSet<String>
    ) {
        document.select(
            "meta[property=og:video], meta[property=og:video:url], meta[property=og:video:secure_url], " +
                "meta[name=twitter:player], iframe[src], iframe[data-src], iframe[data-litespeed-src], " +
                "video[src], video[data-src], video source[src], source[src], embed[src], object[data], " +
                "a[href], select option[value], select#player-select option[value], " +
                "[data-src], [data-video], [data-file], [data-url], [data-embed], [data-iframe]"
        ).forEach { el ->
            if (el.text().lowercase(Locale.ROOT).contains("trailer")) return@forEach
            val raw = sequenceOf(
                "content", "data-video", "data-file", "data-url", "data-embed",
                "data-iframe", "data-litespeed-src", "data-src", "data", "src", "href", "value"
            ).map { el.attr(it).trim() }.firstOrNull { it.isNotBlank() }.orEmpty()
            if (raw.isNotBlank() && !raw.startsWith("#") && !raw.startsWith("javascript", true)) {
                addCandidate(raw, baseUrl, directLinks, embedLinks)
            }
        }
    }

    private suspend fun resolveNestedLinks(url: String, referer: String): List<String> {
        val resp = runCatching {
            app.get(url, headers = headers, referer = referer, timeout = 20L)
        }.getOrNull() ?: return emptyList()

        val text = resp.text.cleanEscaped()
        val found = LinkedHashSet<String>()
        collectCandidatesFromDocument(resp.document, url, found, found)
        extractPlayableUrls(text).forEach { found.add(normalizeUrl(it, url)) }

        val unpacked = runCatching {
            getPacked(text)?.takeIf { it.isNotEmpty() }?.let { getAndUnpack(text) }
        }.getOrNull()
        if (!unpacked.isNullOrBlank()) {
            extractPlayableUrls(unpacked.cleanEscaped()).forEach { found.add(normalizeUrl(it, url)) }
        }
        return found.filterNot(::isJunkLink).distinct()
    }

    private suspend fun emitDirectVideo(
        source: String,
        streamUrl: String,
        referer: String,
        callback: (ExtractorLink) -> Unit
    ) {
        val clean = streamUrl.replace(".txt", ".m3u8")
        val type = if (clean.contains(".m3u8", true)) ExtractorLinkType.M3U8 else ExtractorLinkType.VIDEO
        callback(
            newExtractorLink(source, source, clean, type) {
                this.referer = referer
                this.quality = if (type == ExtractorLinkType.M3U8) Qualities.Unknown.value else qualityFromUrl(clean)
                this.headers = this@LayarKacaXR.headers
            }
        )
    }

    private fun parseCards(document: Document, baseUrl: String): List<SearchResponse> {
        val map = LinkedHashMap<String, SearchResponse>()
        document.select(
            "#archive-content article, div.items.normal article, article:has(a):has(img), " +
                "li.slider article, .slider article, .item:has(a):has(img), .card:has(a):has(img), " +
                "div.card.border-0, .result-item:has(a):has(img)"
        ).forEach { el -> el.toSearchResult(baseUrl)?.let { map[it.url] = it } }

        if (map.isEmpty()) {
            document.select("a[href]:has(img)").forEach { el ->
                el.toSearchResult(baseUrl)?.let { map[it.url] = it }
            }
        }
        return map.values.toList()
    }

    private fun Element.toSearchResult(baseUrl: String): SearchResponse? {
        val linkEl = if (`is`("a[href]")) this else selectFirst(
            "h3.poster-title a[href], h3 a[href], .poster-title a[href], .title a[href], a[href]:has(img), a[href]"
        ) ?: return null

        val href = normalizeUrl(linkEl.attr("href"), baseUrl)
            .takeIf { it.startsWith("http", true) } ?: return null
        if (isBlockedCatalogUrl(href)) return null

        val imgEl = selectFirst("img") ?: linkEl.selectFirst("img")
        val poster = fixUrlNull(imgEl?.getImageAttr())

        val rawTitle = listOf(
            selectFirst("h3.poster-title")?.text(),
            selectFirst("h3")?.text(),
            selectFirst(".poster-title")?.text(),
            selectFirst(".title")?.text(),
            linkEl.attr("title"),
            imgEl?.attr("alt"),
            linkEl.text(),
            href.substringAfterLast("/").replace("-", " ")
        ).firstOrNull {
            !it.isNullOrBlank() &&
                !it.equals("Home", true) &&
                !it.equals("Series", true) &&
                !it.equals("Movies", true)
        } ?: return null

        val title = rawTitle.cleanTitle()
        if (title.length < 2) return null

        val type = guessType(href, text())
        val quality = getQualityFromString(
            selectFirst(".label, [class*='label-'], .quality, .mli-quality")?.text()?.trim()
        )
        val rating = selectFirst("span[itemprop='ratingValue'], .rating, .score")?.text()?.trim()?.toDoubleOrNull()
        val year = selectFirst("span[itemprop='datePublished'], .year")?.text()?.trim()?.toIntOrNull()
            ?: Regex("""\b(19\d\d|20\d\d)\b""").find(title)?.groupValues?.getOrNull(1)?.toIntOrNull()

        return if (type == TvType.TvSeries || type == TvType.AsianDrama) {
            newTvSeriesSearchResponse(title, href, type) {
                this.posterUrl = poster
                this.quality = quality
                if (rating != null) this.score = Score.from10(rating)
                this.year = year
            }
        } else {
            newMovieSearchResponse(title, href, TvType.Movie) {
                this.posterUrl = poster
                this.quality = quality
                if (rating != null) this.score = Score.from10(rating)
                this.year = year
            }
        }
    }

    private fun parseEpisodes(document: Document, url: String, poster: String?): List<Episode> {
        val map = LinkedHashMap<String, Episode>()
        val seasonData = document.selectFirst("script#season-data, #season-data")?.data()?.takeIf { it.isNotBlank() }
        if (seasonData != null) {
            runCatching {
                val json = JSONObject(seasonData)
                json.keys().forEach { key ->
                    val arr = json.optJSONArray(key) ?: return@forEach
                    val seasonNum = key.filter(Char::isDigit).toIntOrNull()
                    for (i in 0 until arr.length()) {
                        val epObj = arr.optJSONObject(i) ?: continue
                        val slug = epObj.optString("slug")
                        if (slug.isBlank()) continue
                        val epUrl = normalizeUrl(slug, url)
                        val epNo = epObj.optInt("episode_no", i + 1)
                        val epTitle = epObj.optString("title").ifBlank { "Episode $epNo" }
                        map[epUrl] = newEpisode(epUrl) {
                            this.name = epTitle.cleanTitle()
                            this.season = seasonNum
                            this.episode = epNo
                            this.posterUrl = poster
                            epObj.optString("release_date").takeIf { it.isNotBlank() }?.let { addDate(it) }
                        }
                    }
                }
            }
        }

        if (map.isEmpty()) {
            document.select(
                "a[href*='episode'], a[href*='/eps/'], .episode a[href], .eps a[href], .eplister a[href], .season a[href]"
            ).forEachIndexed { idx, el ->
                val epUrl = normalizeUrl(el.attr("href"), url)
                if (epUrl.startsWith("http", true) && !isBlockedCatalogUrl(epUrl)) {
                    val label = el.text().trim()
                    val epNo = extractEpisodeNumber(label, epUrl) ?: (idx + 1)
                    val seasonNo = extractSeasonNumber(label, epUrl)
                    map[epUrl] = newEpisode(epUrl) {
                        this.name = label.ifBlank { "Episode $epNo" }.cleanTitle()
                        this.episode = epNo
                        this.season = seasonNo
                        this.posterUrl = poster
                    }
                }
            }
        }

        return map.values.sortedWith(compareBy({ it.season ?: 0 }, { it.episode ?: 0 }))
    }

    private fun parseDuration(text: String?): Int? {
        if (text.isNullOrBlank()) return null
        val h = Regex("""(\d+)\s*h""", RegexOption.IGNORE_CASE).find(text)?.groupValues?.getOrNull(1)?.toIntOrNull()
        val m = Regex("""(\d+)\s*m""", RegexOption.IGNORE_CASE).find(text)?.groupValues?.getOrNull(1)?.toIntOrNull()
        if (h != null || m != null) return (h ?: 0) * 60 + (m ?: 0)

        Regex("""^(\d{1,2}):(\d{2})$""").find(text.trim())?.let {
            return it.groupValues[1].toInt() * 60 + it.groupValues[2].toInt()
        }
        Regex("""(\d+)\s*(?:min|menit)""", RegexOption.IGNORE_CASE).find(text)
            ?.groupValues?.getOrNull(1)?.toIntOrNull()?.let { return it }

        return text.filter(Char::isDigit).toIntOrNull()
    }

    private fun buildPagedUrl(base: String, page: Int): String {
        val trimmed = base.trimEnd('/')
        if (page <= 1 && base.endsWith("/page/")) return trimmed.removeSuffix("/page")
        if (page <= 1) return base
        if (base.endsWith("/page/")) return "$base$page"
        if (base.contains("?")) return "$base&page=$page"
        return "$trimmed/page/$page"
    }

    private fun hasNextPage(document: Document, page: Int): Boolean {
        val next = page + 1
        return document.selectFirst(
            "a.next, a[rel=next], .pagination a:contains(Next), .page-numbers.next, a[href*='/page/$next'], a[href*='page=$next']"
        ) != null
    }

    private fun normalizeMirrorUrl(url: String): String {
        val uri = runCatching { URI(url) }.getOrNull() ?: return url
        val host = uri.host ?: return url
        val mainHost = runCatching { URI(mainUrl).host }.getOrNull().orEmpty()
        val seriesHost = runCatching { URI(seriesUrl).host }.getOrNull().orEmpty()

        val targetHost = when {
            mainHost.isNotBlank() && host.contains("lk21official.", true) && !host.equals(mainHost, true) -> mainHost
            seriesHost.isNotBlank() && host.contains("nontondrama.", true) && !host.equals(seriesHost, true) -> seriesHost
            else -> return url
        }

        return runCatching {
            URI(uri.scheme ?: "https", uri.userInfo, targetHost, uri.port, uri.path, uri.query, uri.fragment).toString()
        }.getOrDefault(url)
    }

    private fun canonicalEmbedKey(url: String): String =
        if (url.contains("videonode.de/iframe", true)) url.substringBefore("?").trimEnd('/') else url

    private fun getBaseUrl(url: String): String =
        runCatching { URI(url).let { "${it.scheme}://${it.host}" } }.getOrDefault(mainUrl)

    private fun isBlockedCatalogUrl(url: String): Boolean {
        val path = runCatching { URI(url).path.trim('/') }.getOrDefault(url.lowercase(Locale.ROOT))
        if (path.isBlank()) return true
        return listOf(
            "genre/", "country/", "year/", "tag/", "actor/", "director/", "author/",
            "login", "register", "privacy", "dmca", "contact", "wp-admin", "wp-content", "wp-json"
        ).any { path.startsWith(it) }
    }

    private fun isJunkLink(url: String): Boolean {
        val lower = url.lowercase(Locale.ROOT)
        return lower.isBlank() || listOf(
            "facebook.com", "twitter.com", "telegram", "whatsapp", "mailto:", "trailer",
            "youtube.com", "youtu.be", "googletagmanager", "cloudflareinsights", "recaptcha",
            "doubleclick", "googlesyndication", "/ads/", "banner", "tracking", "analytics",
            "turboviplay.com", "turbosplayer.com"
        ).any { lower.contains(it) }
    }

    private fun guessType(url: String, text: String): TvType {
        val combined = "$url $text"
        return when {
            combined.contains(seriesUrl.substringAfter("://"), true) -> TvType.TvSeries
            combined.contains("series", true) || combined.contains("episode", true) || combined.contains("season", true) -> TvType.TvSeries
            combined.contains("drama", true) || combined.contains("korea", true) || combined.contains("china", true) || combined.contains("thailand", true) -> TvType.AsianDrama
            else -> TvType.Movie
        }
    }

    private fun extractEpisodeNumber(text: String, href: String): Int? {
        Regex("""(?:episode|eps?|ep)\s*[-:]?\s*(\d+)""", RegexOption.IGNORE_CASE)
            .find("$text $href")?.groupValues?.getOrNull(1)?.toIntOrNull()?.let { return it }
        return Regex("""\b(\d{1,4})\b""").find(text)?.groupValues?.getOrNull(1)?.toIntOrNull()
    }

    private fun extractSeasonNumber(text: String, href: String): Int? =
        Regex("""(?:season|s)\s*[-:]?\s*(\d+)""", RegexOption.IGNORE_CASE)
            .find("$text $href")?.groupValues?.getOrNull(1)?.toIntOrNull()

    private fun qualityFromUrl(url: String): Int = when {
        url.contains("2160", true) || url.contains("4k", true) -> Qualities.P2160.value
        url.contains("1080", true) -> Qualities.P1080.value
        url.contains("720", true) -> Qualities.P720.value
        url.contains("480", true) -> Qualities.P480.value
        url.contains("360", true) -> Qualities.P360.value
        else -> Qualities.Unknown.value
    }

    private fun Element.getImageAttr(): String? {
        fun fromSrcSet(srcSet: String?): String? = srcSet?.takeIf { it.isNotBlank() }
            ?.split(",")
            ?.map { it.trim().substringBefore(" ") }
            ?.lastOrNull { it.isNotBlank() }

        return fromSrcSet(attr("data-srcset"))
            ?: fromSrcSet(attr("data-lazy-srcset"))
            ?: fromSrcSet(attr("srcset"))
            ?: attr("abs:data-src").takeIf { it.isNotBlank() }
            ?: attr("abs:data-lazy-src").takeIf { it.isNotBlank() }
            ?: attr("abs:data-original").takeIf { it.isNotBlank() }
            ?: attr("abs:src").takeIf { it.isNotBlank() }
            ?: attr("data-src").takeIf { it.isNotBlank() }
            ?: attr("data-lazy-src").takeIf { it.isNotBlank() }
            ?: attr("src").takeIf { it.isNotBlank() }
    }

    private fun String.cleanEscaped(): String =
        replace("\\/", "/").replace("\\u0026", "&").replace("&amp;", "&").trim()

    private fun String.cleanTitle(): String = this
        .replace(Regex("""^(?:lk21|layarkaca21)\s*(?:nonton)?\s*""", RegexOption.IGNORE_CASE), "")
        .replace(Regex("""^nonton\s*""", RegexOption.IGNORE_CASE), "")
        .replace(Regex("""\s+\|\s+.*$"""), "")
        .replace(Regex("""\s+(?:series\s+)?sub\s+indo.*$""", RegexOption.IGNORE_CASE), "")
        .replace(Regex("""\s+(?:lk21|layarkaca21)\s*$""", RegexOption.IGNORE_CASE), "")
        .replace(Regex("""\s*\(\d{4}\)\s*$"""), "")
        .replace(Regex("""\s+"""), " ")
        .trim()
}
