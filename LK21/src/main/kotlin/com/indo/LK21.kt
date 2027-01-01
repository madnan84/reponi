package com.indo

import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.LoadResponse.Companion.addDuration
import com.lagradost.cloudstream3.utils.ExtractorApi
import com.lagradost.cloudstream3.utils.ExtractorLink
import kotlinx.coroutines.withTimeoutOrNull
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.Qualities
import com.lagradost.cloudstream3.utils.loadExtractor
import com.lagradost.cloudstream3.utils.newExtractorLink
import com.fasterxml.jackson.annotation.JsonProperty
import com.lagradost.cloudstream3.utils.AppUtils.tryParseJson
import com.lagradost.nicehttp.JsonAsString
import org.json.JSONObject
import android.util.Log
import okhttp3.Interceptor
import org.jsoup.nodes.Element
import java.net.URI

class LK21 : MainAPI() {
    override var mainUrl = "https://tv1.nontondrama.vip"
    override var name = "LK21"
    override val hasMainPage = true
    override var lang = "id"
    override val hasDownloadSupport = true
    override val supportedTypes = setOf(TvType.TvSeries, TvType.Movie)

    private val movieUrl = "https://tv14.lk21official.cc"
    private val seriesUrl = "https://tv1.nontondrama.vip"

    private val userAgent =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/137.0.0.0 Safari/537.36"

    private val defaultHeaders = mapOf(
        "User-Agent" to userAgent,
        "Referer" to "$seriesUrl/"
    )

    override val mainPage = mainPageOf(
        "$movieUrl/top-movie-today" to "Film Unggulan",
        "$movieUrl/latest" to "Film Terbaru",
        "$seriesUrl/top-series-today" to "Series Unggulan",
        "$seriesUrl/latest-series" to "Series Update",
        "$movieUrl/populer" to "Top Bulan Ini",
        //"$movieUrl/rekomendasi-film-pintar" to "Rekomendasi Untukmu",
        "$movieUrl/nonton-bareng-keluarga" to "Nonton Bareng Keluarga",
        "$movieUrl/genre/action" to "Action Terbaru",
        "$movieUrl/maraton-drakor" to "Maraton Drakor",
        "$movieUrl/genre/horror" to "Horror Terbaru",
        "$movieUrl/genre/romance" to "Romance Terbaru",
        "$movieUrl/genre/comedy" to "Comedy Terbaru",
        "$movieUrl/country/south-korea" to "Korea Terbaru",
        "$movieUrl/country/thailand" to "Thailand Terbaru",
        "$movieUrl/country/india" to "India Terbaru",
        "$movieUrl/release" to "Daftar Lengkap Film Terbaru"
    )

    private fun formatTitleWithYear(title: String, year: Int?): String {
        val clean = title.replace(Regex("""\s*\(\d{4}\)\s*$"""), "").trim()
        return if (year != null && year > 0) "$clean ($year)" else clean
    }

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val url = if (page <= 1) "${request.data}/" else "${request.data}/page/$page"
        val isMovieReq = request.data.contains("lk21official")
        val reqHeaders = mapOf(
            "User-Agent" to userAgent,
            "Referer" to if (isMovieReq) "$movieUrl/" else "$seriesUrl/"
        )

        val doc = app.get(url, headers = reqHeaders).document
        val items = doc.select("article[itemscope], article").mapNotNull { toSearchResponse(it, isMovieReq) }
        return newHomePageResponse(request.name, items, hasNext = items.isNotEmpty())
    }

    override suspend fun search(query: String): List<SearchResponse> {
        val searchUrl = "$seriesUrl/search?s=${query.trim().replace(" ", "+")}"
        val doc = app.get(searchUrl, headers = defaultHeaders).document
        val body = doc.selectFirst("body")
        val apiBase = body?.attr("data-search_url")?.ifBlank { null } ?: "https://gudangvape.com/"
        val thumbBase = body?.attr("data-thumbnail_url")?.ifBlank { null } ?: "https://poster.assetsy.de/wp-content/uploads/"

        val encodedQuery = java.net.URLEncoder.encode(query.trim(), "UTF-8")
        val apiUrl = "${apiBase.trimEnd('/')}/search.php?s=$encodedQuery&page=1"

        val apiRes = try {
            app.get(
                apiUrl,
                headers = mapOf(
                    "User-Agent" to userAgent,
                    "Referer" to "$seriesUrl/",
                    "Origin" to seriesUrl
                )
            ).text
        } catch (_: Exception) {
            null
        }

        if (!apiRes.isNullOrBlank()) {
            val data = try { JSONObject(apiRes).optJSONArray("data") } catch (_: Exception) { null }
            if (data != null && data.length() > 0) {
                val results = mutableListOf<SearchResponse>()
                for (i in 0 until data.length()) {
                    val item = data.optJSONObject(i) ?: continue
                    val slug = item.optString("slug").trim().removePrefix("/")
                    if (slug.isBlank()) continue

                    val isSeries = item.optString("type").equals("series", ignoreCase = true)
                    val href = if (isSeries) "$seriesUrl/$slug" else "$movieUrl/$slug"

                    val rawTitle = item.optString("title").ifBlank { slug }
                    val year = item.optInt("year").takeIf { it > 0 }
                        ?: Regex("""\((\d{4})\)""").find(rawTitle)?.groupValues?.getOrNull(1)?.toIntOrNull()
                    val cleanTitle = rawTitle.replace(Regex("""\s*\(\d{4}\).*$"""), "").trim().ifBlank { rawTitle }
                    val displayTitle = formatTitleWithYear(cleanTitle, year)

                    val posterPath = item.optString("poster")
                    val posterUrl = fixUrlNull(
                        if (posterPath.isNotBlank() && !posterPath.startsWith("http")) {
                            "${thumbBase.trimEnd('/')}/$posterPath"
                        } else {
                            posterPath.ifBlank { null }
                        }
                    )
                    val rating = item.optDouble("rating").takeIf { !it.isNaN() && it > 0.0 }

                    if (isSeries) {
                        val episodeCount = item.optInt("episode").takeIf { it > 0 }
                            ?: item.optInt("episodes").takeIf { it > 0 }
                            ?: Regex("""(\d+)""").find(item.optString("episode"))?.groupValues?.getOrNull(1)?.toIntOrNull()

                        results.add(newAnimeSearchResponse(displayTitle, href, TvType.TvSeries) {
                            this.posterUrl = posterUrl
                            this.year = year
                            rating?.let { this.score = Score.from10(it) }
                            addSub(episodeCount)
                        })
                    } else {
                        results.add(newMovieSearchResponse(displayTitle, href, TvType.Movie) {
                            this.posterUrl = posterUrl
                            this.year = year
                            this.quality = getQualityFromString(item.optString("quality").ifBlank { null })
                            rating?.let { this.score = Score.from10(it) }
                        })
                    }
                }
                if (results.isNotEmpty()) return results
            }
        }

        return doc.select("article[itemscope], article").mapNotNull { toSearchResponse(it) }
    }

    private fun toSearchResponse(element: Element, defaultIsMovie: Boolean? = null): SearchResponse? {
        val link = element.selectFirst("figure a[itemprop=url], a[itemprop=url], figure a, a") ?: return null
        val rawHref = link.attr("href").trim()
        if (rawHref.isBlank() || rawHref.startsWith("#")) return null

        val episodeEl = element.selectFirst("span.episode")
        val labelEl = element.selectFirst("span.label, span.quality")
        val durationText = element.selectFirst("span.duration, .duration")?.text()?.trim().orEmpty()
        val linkTitle = link.attr("title")

        val isSeries = when {
            episodeEl != null -> true
            rawHref.contains("nontondrama", ignoreCase = true) -> true
            linkTitle.contains("Nonton series", ignoreCase = true) -> true
            durationText.startsWith("S.", ignoreCase = true) -> true
            labelEl != null -> false
            defaultIsMovie != null -> !defaultIsMovie
            else -> false
        }

        val href = when {
            rawHref.contains("nontondrama?page=", ignoreCase = true) -> {
                val slug = rawHref.substringAfter("page=").substringBefore("&").trim().removePrefix("/")
                "$seriesUrl/$slug"
            }
            rawHref.startsWith("http") -> rawHref
            else -> "${if (isSeries) seriesUrl else movieUrl}/${rawHref.removePrefix("/")}"
        }

        val rawTitle = element.selectFirst("h3.poster-title, [itemprop=name], h3")?.text()?.trim()
            ?: linkTitle
                .replace(Regex("^(?:Nonton movie|Nonton series|Nonton|Streaming)\\s*", RegexOption.IGNORE_CASE), "")
                .replace(Regex("\\s*streaming gratis$", RegexOption.IGNORE_CASE), "")
                .trim()
        if (rawTitle.isBlank()) return null

        val year = element.selectFirst("span.year, [itemprop=datePublished]")?.text()?.trim()?.toIntOrNull()
            ?: Regex("""\((\d{4})\)""").find(linkTitle)?.groupValues?.getOrNull(1)?.toIntOrNull()
            ?: Regex("""\((\d{4})\)""").find(rawTitle)?.groupValues?.getOrNull(1)?.toIntOrNull()

        val displayTitle = formatTitleWithYear(rawTitle, year)

        val poster = fixUrlNull(
            element.selectFirst("picture source[srcset]")?.attr("srcset")?.substringBefore(" ")?.ifBlank { null }
                ?: element.selectFirst("picture source[data-srcset]")?.attr("data-srcset")?.substringBefore(" ")?.ifBlank { null }
                ?: element.selectFirst("img[itemprop=image], img")?.let { img ->
                    img.attr("src").ifBlank { img.attr("data-src") }.ifBlank { null }
                }
        )

        val score = element.selectFirst("span[itemprop=ratingValue]")?.text()?.trim()?.toDoubleOrNull()
            ?: element.selectFirst("span.rating")?.text()?.trim()?.toDoubleOrNull()

        return if (isSeries) {
            val episodeCount = episodeEl?.selectFirst("strong")?.text()?.trim()?.toIntOrNull()
                ?: episodeEl?.text()?.let { Regex("""(\d+)""").find(it)?.groupValues?.getOrNull(1)?.toIntOrNull() }

            newAnimeSearchResponse(displayTitle, href, TvType.TvSeries) {
                this.posterUrl = poster
                this.year = year
                score?.let { this.score = Score.from10(it) }
                addSub(episodeCount)
            }
        } else {
            val qualityText = labelEl?.text()?.trim()?.ifBlank { null }
                ?: labelEl?.classNames()?.firstOrNull { it.startsWith("label-", ignoreCase = true) }?.substringAfter("-")

            newMovieSearchResponse(displayTitle, href, TvType.Movie) {
                this.posterUrl = poster
                this.year = year
                this.quality = getQualityFromString(qualityText)
                score?.let { this.score = Score.from10(it) }
            }
        }
    }

    override suspend fun load(url: String): LoadResponse {
        val resolvedUrl = if (url.contains("nontondrama?page=", ignoreCase = true)) {
            val slug = url.substringAfter("page=").substringBefore("&").trim().removePrefix("/")
            "$seriesUrl/$slug"
        } else {
            url
        }

        val isMovieUrl = resolvedUrl.contains("lk21official")
        val reqHeaders = mapOf(
            "User-Agent" to userAgent,
            "Referer" to if (isMovieUrl) "$movieUrl/" else "$seriesUrl/"
        )

        val doc = app.get(resolvedUrl, headers = reqHeaders).document

        val historyJson = try {
            doc.selectFirst("script#watch-history-data")?.data()?.let { JSONObject(it) }
        } catch (_: Exception) {
            null
        }

        val rawTitle = historyJson?.optString("title")?.ifBlank { null }
            ?: doc.selectFirst("h1.entry-title, h1")?.text()?.trim()
            ?: "LK21"

        val cleanedTitle = rawTitle
            .replace(Regex("^(?:Lk21\\s*|Nonton\\s*(?:Film|Movie|Series|Drama)?\\s*)", RegexOption.IGNORE_CASE), "")
            .replace(Regex("\\s*Sub Indo.*$", RegexOption.IGNORE_CASE), "")
            .trim()

        val year = historyJson?.optInt("year")?.takeIf { it > 0 }
            ?: doc.selectFirst("span.year, [itemprop=datePublished]")?.text()?.trim()?.toIntOrNull()
            ?: doc.selectFirst("div.detail p:matchesOwn((?i)Release|Rilis|Tahun)")?.text()?.let {
                Regex("""(\d{4})""").find(it)?.groupValues?.getOrNull(1)?.toIntOrNull()
            }
            ?: Regex("""\((\d{4})\)""").find(cleanedTitle)?.groupValues?.getOrNull(1)?.toIntOrNull()

        val title = formatTitleWithYear(cleanedTitle, year)

        val poster = fixUrlNull(
            historyJson?.optString("poster")?.ifBlank { null }
                ?: doc.selectFirst("meta[property='og:image']")?.attr("content")?.ifBlank { null }
                ?: doc.selectFirst("figure.poster img, picture img, figure img, .poster img")?.let { img ->
                    img.attr("src").ifBlank { img.attr("data-src") }.ifBlank { null }
                }
        )

        val plot = doc.selectFirst("div.synopsis, [itemprop=description]")?.text()?.trim()
            ?: doc.selectFirst("meta[property='og:description']")?.attr("content")

        val tags = doc.select("main a[href*='/genre/'], .meta-info a[href*='/genre/']")
            .map { it.text().trim() }
            .distinct()

        val score = historyJson?.optDouble("rating")?.takeIf { !it.isNaN() && it > 0.0 }
            ?: doc.selectFirst("[itemprop=ratingValue]")?.text()?.toDoubleOrNull()

        // Pemeran (foto + nama + peran) menggunakan Actor & ActorData bawaan CloudStream
        val actorsList = doc.select(
            ".cast-list li, .cast-item, .actor-card, [itemprop=actor], " +
                "div.detail a[href*='/artist/'], div.detail a[href*='/actor/'], main a[href*='/artist/']"
        ).mapNotNull { el ->
            val actorName = el.selectFirst("[itemprop=name], .name, .actor-name, figcaption, a")?.text()?.trim()
                ?.ifBlank { null }
                ?: el.text().trim().ifBlank { null }
                ?: return@mapNotNull null
            val actorImg = fixUrlNull(
                el.selectFirst("img")?.let { img -> img.attr("data-src").ifBlank { img.attr("src") }.ifBlank { null } }
            )
            val actorRole = el.selectFirst(".character, .role, small")?.text()?.trim()?.ifBlank { null }
            ActorData(Actor(actorName, actorImg), roleString = actorRole)
        }.distinctBy { it.actor.name.lowercase() }

        val seasonDataStr = doc.selectFirst("script#season-data")?.data()
        val episodes = mutableListOf<Episode>()

        if (!seasonDataStr.isNullOrBlank()) {
            try {
                val seasonsJson = JSONObject(seasonDataStr)
                val seasonKeys = seasonsJson.keys().asSequence().toList().sortedBy { it.toIntOrNull() ?: 0 }
                for (sKey in seasonKeys) {
                    val sNum = sKey.toIntOrNull() ?: 1
                    val epArray = seasonsJson.optJSONArray(sKey) ?: continue
                    for (i in 0 until epArray.length()) {
                        val epObj = epArray.optJSONObject(i) ?: continue
                        val epNum = epObj.optInt("episode_no", i + 1)
                        val epSlug = epObj.optString("slug")
                        if (epSlug.isBlank()) continue
                        val epTitle = epObj.optString("title").ifBlank { "S${sNum}E$epNum" }
                        val epUrl = if (epSlug.startsWith("http")) epSlug else "$seriesUrl/$epSlug"
                        episodes.add(newEpisode(epUrl) {
                            this.name = epTitle
                            this.season = sNum
                            this.episode = epNum
                        })
                    }
                }
            } catch (_: Exception) {}
        }

        return if (episodes.isNotEmpty()) {
            val statusText = listOfNotNull(
                historyJson?.optString("status")?.ifBlank { null },
                doc.select(".movie-info .info-tag span").joinToString(" ") { it.text().trim() }.ifBlank { null },
                doc.selectFirst(".movie-info div.detail p:matchesOwn((?i)Status), div.detail p:matchesOwn((?i)Status)")?.text()
            ).joinToString(" ").lowercase()

            val seriesStatus = when {
                statusText.contains("ongoing") || statusText.contains("lanjut") -> ShowStatus.Ongoing
                statusText.contains("complete") || statusText.contains("tamat") || statusText.contains("ended") -> ShowStatus.Completed
                else -> null
            }

            newTvSeriesLoadResponse(title, resolvedUrl, TvType.TvSeries, episodes) {
                this.posterUrl = poster
                this.plot = plot
                this.year = year
                this.tags = tags
                this.showStatus = seriesStatus
                if (actorsList.isNotEmpty()) this.actors = actorsList
                score?.let { this.score = Score.from10(it) }
            }
        } else {
            // Ambil durasi langsung dari metadata halaman film (div.info-tag / div.detail) saja,
            // hindari [itemprop=duration] atau historyJson yang bisa berisi durasi trailer/riwayat.
            val rawDuration = doc.selectFirst("div.detail p:matchesOwn((?i)Durasi|Duration|Runtime)")
                ?.text()?.substringAfter(":")?.trim()?.ifBlank { null }
                ?: doc.select("div.info-tag span").firstOrNull {
                    it.text().matches(Regex("\\d+\\s*h(?:\\s*\\d+\\s*m)?|\\d+\\s*(?:jam|menit|min)\\b", RegexOption.IGNORE_CASE))
                }?.text()?.trim()?.ifBlank { null }

            val durationStr = rawDuration
                ?.replace(Regex("\\bjam\\b", RegexOption.IGNORE_CASE), "h")
                ?.replace(Regex("\\bmenit\\b", RegexOption.IGNORE_CASE), "m")
                ?.takeIf { it.isNotBlank() }

            newMovieLoadResponse(title, resolvedUrl, TvType.Movie, resolvedUrl) {
                this.posterUrl = poster
                this.plot = plot
                this.year = year
                this.tags = tags
                if (durationStr != null) addDuration(durationStr)
                if (actorsList.isNotEmpty()) this.actors = actorsList
                score?.let { this.score = Score.from10(it) }
            }
        }
    }


    private fun decryptRC4(key: String, encryptedBase64: String): String {
        return try {
            val cipher = android.util.Base64.decode(encryptedBase64, android.util.Base64.DEFAULT)
            val s = IntArray(256) { it }
            var j = 0
            for (i in 0..255) {
                j = (j + s[i] + key[i % key.length].code) % 256
                val temp = s[i]; s[i] = s[j]; s[j] = temp
            }
            var i = 0; j = 0
            val result = ByteArray(cipher.size)
            for (k in cipher.indices) {
                i = (i + 1) % 256
                j = (j + s[i]) % 256
                val temp = s[i]; s[i] = s[j]; s[j] = temp
                val kStream = s[(s[i] + s[j]) % 256]
                result[k] = ((cipher[k].toInt() and 0xFF) xor kStream).toByte()
            }
            String(result, Charsets.UTF_8)
        } catch (e: Exception) { "" }
    }

    private fun originOf(url: String): String? = try {
        val uri = URI(url)
        if (uri.scheme.isNullOrBlank() || uri.host.isNullOrBlank()) null
        else "${uri.scheme}://${uri.host}${if (uri.port > 0) ":${uri.port}" else ""}"
    } catch (_: Exception) {
        null
    }

    private fun resolveAgainst(baseUrl: String, value: String): String? = try {
        value.takeIf { it.isNotBlank() }?.let { URI(baseUrl).resolve(it).toString() }
    } catch (_: Exception) {
        null
    }

    private fun hostMatches(url: String, domain: String): Boolean = try {
        val host = URI(url).host?.lowercase() ?: return false
        host == domain || host.endsWith(".$domain")
    } catch (_: Exception) {
        false
    }

    /**
     * videonode.de/iframe3/... adalah wrapper.
     *
     * P2P current contract (P1B-P1E, 2026-09-16):
     *   POST /api.php
     *   host=p2p&id=<wrapper-id>
     *   -> {"embedUrl":"https://playcdn.de/<opaque>?..."}
     *
     * Server lain belum diinvestigasi pada tahap ini, jadi untuk Turbo/Cast/
     * Hydrax jalur static iframe lama dipertahankan byte-for-byte secara konsep.
     */
    private suspend fun resolveVideonode(url: String, pageReferer: String): String? {
        if (!hostMatches(url, "videonode.de")) return url

        return try {
            val wrapperUri = URI(url)
            val pathParts = wrapperUri.path
                ?.trim('/')
                ?.split('/')
                .orEmpty()

            val isCurrentP2p =
                pathParts.size >= 3 &&
                    pathParts[0].equals("iframe3", ignoreCase = true) &&
                    pathParts[1].equals("p2p", ignoreCase = true)

            val isCurrentTurboVip =
                pathParts.size >= 3 &&
                    pathParts[0].equals("iframe3", ignoreCase = true) &&
                    pathParts[1].equals("turbovip", ignoreCase = true)

            val isCurrentCast =
                pathParts.size >= 3 &&
                    pathParts[0].equals("iframe3", ignoreCase = true) &&
                    pathParts[1].equals("cast", ignoreCase = true)

            val isCurrentHydrax =
                pathParts.size >= 3 &&
                    pathParts[0].equals("iframe3", ignoreCase = true) &&
                    pathParts[1].equals("hydrax", ignoreCase = true)

            if (isCurrentP2p) {
                val wrapperId = pathParts[2].takeIf { it.isNotBlank() }
                    ?: return null
                val wrapperOrigin = originOf(url) ?: "https://videonode.de"

                Log.d(
                    DEBUG_TAG,
                    "resolver=P2P current wrapperHost=${wrapperUri.host} idLength=${wrapperId.length}"
                )

                val apiResponse = app.post(
                    url = "$wrapperOrigin/api.php",
                    headers = mapOf(
                        "User-Agent" to PLAYBACK_UA,
                        "Accept" to "*/*",
                        "Content-Type" to "application/x-www-form-urlencoded",
                        "Origin" to wrapperOrigin,
                        "Referer" to url
                    ),
                    data = mapOf(
                        "host" to "p2p",
                        "id" to wrapperId
                    )
                )

                val embedUrl = tryParseJson<VideonodeApiResponse>(apiResponse.text)
                    ?.embedUrl
                    ?.takeIf { it.isNotBlank() }

                val resolved = embedUrl?.let { resolveAgainst(url, it) }
                Log.d(
                    DEBUG_TAG,
                    "resolver=P2P current apiStatus=${apiResponse.code} " +
                        "embedHost=${resolved?.let { runCatching { URI(it).host }.getOrNull() }.orEmpty()} " +
                        "embedPath=${resolved?.let { runCatching { URI(it).path }.getOrNull() }.orEmpty()}"
                )
                resolved
            } else if (isCurrentTurboVip) {
                val wrapperId = pathParts[2].takeIf { it.isNotBlank() }
                    ?: return null
                val wrapperOrigin = originOf(url) ?: "https://videonode.de"

                Log.d(
                    DEBUG_TAG,
                    "resolver=TurboVIP current wrapperHost=${wrapperUri.host} idLength=${wrapperId.length}"
                )

                val apiResponse = app.post(
                    url = "$wrapperOrigin/api.php",
                    headers = mapOf(
                        "User-Agent" to PLAYBACK_UA,
                        "Accept" to "*/*",
                        "Content-Type" to "application/x-www-form-urlencoded",
                        "Origin" to wrapperOrigin,
                        "Referer" to url
                    ),
                    data = mapOf(
                        "host" to "turbovip",
                        "id" to wrapperId
                    )
                )

                val embedUrl = tryParseJson<VideonodeApiResponse>(apiResponse.text)
                    ?.embedUrl
                    ?.takeIf { it.isNotBlank() }

                val resolved = embedUrl?.let { resolveAgainst(url, it) }
                Log.d(
                    DEBUG_TAG,
                    "resolver=TurboVIP current apiStatus=${apiResponse.code} " +
                        "embedHost=${resolved?.let { runCatching { URI(it).host }.getOrNull() }.orEmpty()} " +
                        "embedPath=${resolved?.let { runCatching { URI(it).path }.getOrNull() }.orEmpty()}"
                )
                resolved
            } else if (isCurrentCast) {
                val wrapperId = pathParts[2].takeIf { it.isNotBlank() }
                    ?: return null
                val wrapperOrigin = originOf(url) ?: "https://videonode.de"

                Log.d(
                    DEBUG_TAG,
                    "resolver=CAST current wrapperHost=${wrapperUri.host} idLength=${wrapperId.length}"
                )

                val apiResponse = app.post(
                    url = "$wrapperOrigin/api.php",
                    headers = mapOf(
                        "User-Agent" to PLAYBACK_UA,
                        "Accept" to "*/*",
                        "Content-Type" to "application/x-www-form-urlencoded",
                        "Origin" to wrapperOrigin,
                        "Referer" to url
                    ),
                    data = mapOf(
                        "host" to "cast",
                        "id" to wrapperId
                    )
                )

                val embedUrl = tryParseJson<VideonodeApiResponse>(apiResponse.text)
                    ?.embedUrl
                    ?.takeIf { it.isNotBlank() }

                val resolved = embedUrl?.let { resolveAgainst(url, it) }
                Log.d(
                    DEBUG_TAG,
                    "resolver=CAST current apiStatus=${apiResponse.code} " +
                        "embedHost=${resolved?.let { runCatching { URI(it).host }.getOrNull() }.orEmpty()} " +
                        "embedPath=${resolved?.let { runCatching { URI(it).path }.getOrNull() }.orEmpty()}"
                )
                resolved
            } else if (isCurrentHydrax) {
                val wrapperId = pathParts[2].takeIf { it.isNotBlank() }
                    ?: return null
                val wrapperOrigin = originOf(url) ?: "https://videonode.de"

                Log.d(
                    DEBUG_TAG,
                    "resolver=Hydrax current wrapperHost=${wrapperUri.host} idLength=${wrapperId.length}"
                )

                val apiResponse = app.post(
                    url = "$wrapperOrigin/api.php",
                    headers = mapOf(
                        "User-Agent" to PLAYBACK_UA,
                        "Accept" to "*/*",
                        "Content-Type" to "application/x-www-form-urlencoded",
                        "Origin" to wrapperOrigin,
                        "Referer" to url
                    ),
                    data = mapOf(
                        "host" to "hydrax",
                        "id" to wrapperId
                    )
                )

                val embedUrl = tryParseJson<VideonodeApiResponse>(apiResponse.text)
                    ?.embedUrl
                    ?.takeIf { it.isNotBlank() }

                val resolved = embedUrl?.let { resolveAgainst(url, it) }
                Log.d(
                    DEBUG_TAG,
                    "resolver=Hydrax current apiStatus=${apiResponse.code} " +
                        "embedHost=${resolved?.let { runCatching { URI(it).host }.getOrNull() }.orEmpty()} " +
                        "embedPath=${resolved?.let { runCatching { URI(it).path }.getOrNull() }.orEmpty()}"
                )
                resolved
            } else {
                // Frozen legacy behavior for other videonode wrappers.
                Log.d(DEBUG_TAG, "resolver request wrapper=$url referer=$pageReferer")
                val response = app.get(
                    url,
                    headers = mapOf(
                        "User-Agent" to PLAYBACK_UA,
                        "Accept" to "text/html,application/xhtml+xml,*/*;q=0.8",
                        "Referer" to pageReferer
                    ) + originOf(pageReferer)?.let { mapOf("Origin" to it) }.orEmpty()
                )
                val rawIframe = response.document.selectFirst("iframe[src]")?.attr("src")
                val resolved = rawIframe?.let { resolveAgainst(url, it) }
                Log.d(
                    DEBUG_TAG,
                    "resolver status=${response.code} wrapper=$url " +
                        "rawIframe=${rawIframe.orEmpty()} resolvedIframe=${resolved.orEmpty()}"
                )
                resolved
            }
        } catch (e: Exception) {
            Log.e(DEBUG_TAG, "resolver failed wrapper=$url stage=videonode", e)
            null
        }
    }
    private data class VideonodeApiResponse(
        @JsonProperty("embedUrl") val embedUrl: String? = null
    )

    private val DEBUG_TAG = "LK21_DEBUG"
    private val PLAYBACK_UA = userAgent

    private fun extractPlayerUrlsFromDocument(doc: org.jsoup.nodes.Document): List<String> {
        val urls = mutableListOf<String>()

        doc.select("#player-list li a, .player-list a, a[data-url], [data-player-url]").forEach { el ->
            val raw = el.attr("data-url")
                .ifBlank { el.attr("data-player-url") }
                .ifBlank { el.attr("href") }
                .trim()
            if (raw.isNotBlank() && !raw.startsWith("#") && !raw.startsWith("javascript:", ignoreCase = true)) {
                urls.add(fixUrl(raw))
            }
        }

        doc.select("iframe[src]").forEach { iframe ->
            val src = iframe.attr("src").trim()
            if (src.isNotBlank()) {
                urls.add(fixUrl(src))
            }
        }

        val html = doc.html()
        Regex("""https?://[^"\'\s<>]*(?:videonode\.de/iframe3|turbovidhls\.com|emturbovid\.com|playcdn\.de|hownetwork\.xyz|abyssplayer\.com|gn1r5n\.org/e)[^"\'\s<>]*""")
            .findAll(html)
            .forEach { match -> urls.add(match.value) }

        return urls.distinct()
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val cleanData = data.trim()
        if (cleanData.isBlank()) return false

        val doc = runCatching {
            app.get(cleanData, headers = defaultHeaders, timeout = 15L).document
        }.getOrNull()

        val candidateUrls = linkedSetOf<String>()
        if (cleanData.startsWith("http")) {
            candidateUrls.add(cleanData)
        }

        doc?.let { d ->
            d.select("iframe[src], iframe[data-src], iframe[data-litespeed-src], source[src], video[src], [data-embed], [data-iframe], [data-video], [data-url]").forEach { el ->
                val raw = listOf("src", "data-src", "data-litespeed-src", "data-embed", "data-iframe", "data-video", "data-url")
                    .map { el.attr(it).trim() }
                    .firstOrNull { it.isNotBlank() }
                if (!raw.isNullOrBlank()) {
                    candidateUrls.add(normalizeXrUrl(raw, cleanData))
                }
            }
            d.select("a[href]").forEach { a ->
                val href = a.attr("href").trim()
                if (isKnownEmbedHost(href)) {
                    candidateUrls.add(normalizeXrUrl(href, cleanData))
                }
            }
            d.select("#playeroptionsul li[data-post][data-nume][data-type], .dooplay_player_option[data-post][data-nume][data-type], .player-option[data-post][data-nume][data-type]").forEach { el ->
                val post = el.attr("data-post").trim()
                val nume = el.attr("data-nume").trim()
                val type = el.attr("data-type").trim()
                if (post.isNotBlank() && nume.isNotBlank()) {
                    val ajaxUrl = "${cleanData.substringBefore("/wp-admin").trimEnd('/')}/wp-admin/admin-ajax.php"
                    val respText = runCatching {
                        app.post(
                            url = ajaxUrl,
                            headers = defaultHeaders + ("X-Requested-With" to "XMLHttpRequest"),
                            data = mapOf(
                                "action" to "doo_player_ajax",
                                "post" to post,
                                "nume" to nume,
                                "type" to type
                            ),
                            timeout = 15L
                        ).text
                    }.getOrNull().orEmpty()
                    extractJsonVideoUrl(respText)?.let { candidateUrls.add(normalizeXrUrl(it, cleanData)) }
                    extractPlayableUrls(respText).forEach { candidateUrls.add(normalizeXrUrl(it, cleanData)) }
                }
            }
        }

        var emitted = false
        val seenLinks = linkedSetOf<String>()
        val wrappedCallback: (ExtractorLink) -> Unit = { link ->
            val key = "${link.name}|${link.url}"
            if (seenLinks.add(key)) {
                emitted = true
                callback(link)
            }
        }

        val p2pExtractor = P2PExtractor()
        val castExtractor = CastExtractor()
        val hydraxExtractor = AbyssplayerExtractor()

        val targets = if (candidateUrls.isEmpty()) listOf(cleanData) else candidateUrls.toList()
        for (target in targets) {
            if (isJunkLink(target)) continue

            // 1. Jalur P2P
            runCatching {
                p2pExtractor.getUrl(target, cleanData, subtitleCallback, wrappedCallback)
            }.onFailure { Log.w("LK21", "P2P failed for $target", it) }

            // 2. Jalur CAST
            runCatching {
                castExtractor.getUrl(target, cleanData, subtitleCallback, wrappedCallback)
            }.onFailure { Log.w("LK21", "CAST failed for $target", it) }

            // 3. Jalur HYDRAX
            runCatching {
                hydraxExtractor.getUrl(target, cleanData, subtitleCallback, wrappedCallback)
            }.onFailure { Log.w("LK21", "HYDRAX failed for $target", it) }

            // Extractor internal tambahan / fallback umum
            val internal = resolveInternalExtractor(target)
            if (internal != null) {
                runCatching {
                    internal.getUrl(target, cleanData, subtitleCallback, wrappedCallback)
                }.onFailure { Log.w("LK21", "Internal ${internal.name} failed for $target", it) }
            }
            runCatching {
                loadExtractor(target, cleanData, subtitleCallback, wrappedCallback)
            }
        }

        return emitted
    }
}