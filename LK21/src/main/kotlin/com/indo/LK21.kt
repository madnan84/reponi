package com.indo

import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.LoadResponse.Companion.addActors
import com.lagradost.cloudstream3.LoadResponse.Companion.addTrailer
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.M3u8Helper
import com.lagradost.cloudstream3.utils.Qualities
import com.lagradost.cloudstream3.utils.loadExtractor
import com.lagradost.cloudstream3.utils.newExtractorLink
import com.lagradost.nicehttp.JsonAsString
import org.json.JSONObject
import org.jsoup.nodes.Element

class LK21 : MainAPI() {
    override var mainUrl = "https://tv1.nontondrama.vip"
    override var name = "LK21"
    override val hasMainPage = true
    override var lang = "id"
    override val hasDownloadSupport = true
    override val supportedTypes = setOf(TvType.TvSeries, TvType.Movie)

    private val movieUrl = "https://tv14.lk21official.cc"
    private val seriesUrl = "https://tv1.nontondrama.vip"

    private val defaultHeaders = mapOf(
        "User-Agent" to "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/137.0.0.0 Safari/537.36",
        "Referer" to "$seriesUrl/"
    )

    override val mainPage = mainPageOf(
        "$movieUrl/top-movie-today" to "Film Unggulan",
        "$movieUrl/latest" to "Film Terbaru",
        "$seriesUrl/top-series-today" to "Series Unggulan",
        "$seriesUrl/latest" to "Series Update",
        "$movieUrl/populer" to "Top Bulan Ini",
        "$movieUrl/nonton-bareng-keluarga" to "Nonton Bareng Keluarga",
        "$movieUrl/genre/action" to "Action Terbaru",
        "$movieUrl/maraton-drakor" to "Maraton Drakor",
        "$movieUrl/genre/horror" to "Horror Terbaru",
        "$movieUrl/genre/romance" to "Romance Terbaru",
        "$movieUrl/genre/comedy" to "Comedy Terbaru",
        "$movieUrl/country/south-korea" to "Korea Terbaru",
        "$movieUrl/country/thailand" to "Thailand Terbaru",
        "$movieUrl/country/india" to "India Terbaru"
    )

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val url = if (page <= 1) {
            "${request.data}/"
        } else {
            "${request.data}/page/$page"
        }

        val isMovieReq = request.data.contains("lk21official")
        val reqHeaders = mapOf(
            "User-Agent" to "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/137.0.0.0 Safari/537.36",
            "Referer" to if (isMovieReq) "$movieUrl/" else "$seriesUrl/"
        )

        val doc = app.get(url, headers = reqHeaders).document
        val items = doc.select("article[itemscope], article").mapNotNull { toSearchResponse(it) }
        return newHomePageResponse(request.name, items)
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
                    "User-Agent" to "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/137.0.0.0 Safari/537.36",
                    "Referer" to "$seriesUrl/",
                    "Origin" to seriesUrl
                )
            ).text
        } catch (_: Exception) {
            null
        }

        if (!apiRes.isNullOrBlank()) {
            val json = try { JSONObject(apiRes) } catch (_: Exception) { null }
            val data = json?.optJSONArray("data")
            if (data != null && data.length() > 0) {
                val results = mutableListOf<SearchResponse>()
                for (i in 0 until data.length()) {
                    val item = data.optJSONObject(i) ?: continue
                    val slug = item.optString("slug").trim().removePrefix("/")
                    if (slug.isBlank()) continue

                    val typeStr = item.optString("type").lowercase()
                    val isSeries = typeStr == "series"
                    val href = if (isSeries) "$seriesUrl/$slug" else "$movieUrl/$slug"

                    val rawTitle = item.optString("title").ifBlank { slug }
                    val title = rawTitle.replace(Regex("""\(\d{4}\).*$"""), "").trim().ifBlank { rawTitle }
                    val posterPath = item.optString("poster")
                    val posterUrl = if (posterPath.isNotBlank()) {
                        if (posterPath.startsWith("http")) posterPath else "${thumbBase.trimEnd('/')}/$posterPath"
                    } else null
                    val year = item.optInt("year").takeIf { it > 0 }
                    val rating = item.optDouble("rating").takeIf { !it.isNaN() && it > 0.0 }
                    val qualityStr = item.optString("quality").ifBlank { null }
                    val epCount = item.optInt("episode").takeIf { it > 0 }

                    if (isSeries) {
                        results.add(newAnimeSearchResponse(title, href, TvType.TvSeries) {
                            this.posterUrl = posterUrl
                            this.year = year
                            rating?.let { this.score = Score.from10(it) }
                            epCount?.let { addSub(it) }
                        })
                    } else {
                        results.add(newMovieSearchResponse(title, href, TvType.Movie) {
                            this.posterUrl = posterUrl
                            this.year = year
                            this.quality = getQualityFromString(qualityStr)
                            rating?.let { this.score = Score.from10(it) }
                        })
                    }
                }
                if (results.isNotEmpty()) {
                    return results
                }
            }
        }

        return doc.select("article[itemscope], article").mapNotNull { toSearchResponse(it) }
    }

    private fun toSearchResponse(element: Element): SearchResponse? {
        val link = element.selectFirst("figure a[itemprop=url], a[itemprop=url], figure a, a") ?: return null
        val rawHref = link.attr("href").trim()
        if (rawHref.isBlank() || rawHref.startsWith("#")) return null

        val epElement = element.selectFirst("span.episode")
        val isSeries = epElement != null ||
            rawHref.contains("nontondrama") ||
            (!rawHref.contains("lk21official") && element.selectFirst(".duration:contains(S.)") != null)

        val href = when {
            rawHref.contains("/nontondrama?page=") -> {
                val slug = rawHref.substringAfter("page=").substringBefore("&").trim().removePrefix("/")
                "$seriesUrl/$slug"
            }
            rawHref.startsWith("http") -> rawHref
            else -> {
                val base = if (isSeries) seriesUrl else movieUrl
                "$base/${rawHref.removePrefix("/")}"
            }
        }

        val title = element.selectFirst("h3.poster-title, [itemprop=name], h3")?.text()?.trim()
            ?: link.attr("title")
                .replace(Regex("^(?:Nonton movie|Nonton series|Nonton|Streaming)\\s*", RegexOption.IGNORE_CASE), "")
                .replace(Regex("\\s*streaming gratis$", RegexOption.IGNORE_CASE), "")
                .trim()
        if (title.isBlank()) return null

        val poster = element.selectFirst("picture source[srcset], picture source[data-srcset]")?.let { src ->
            src.attr("srcset").ifBlank { src.attr("data-srcset") }
        } ?: element.selectFirst("img[itemprop=image], img")?.let { img ->
            img.attr("src").ifBlank { img.attr("data-src") }
        }

        val score = element.selectFirst("span[itemprop=ratingValue], span.rating")?.text()
            ?.replace(Regex("[^0-9.]"), "")
            ?.toDoubleOrNull()
        val year = element.selectFirst("span.year, [itemprop=datePublished]")?.text()?.trim()?.toIntOrNull()
        val qualityText = element.selectFirst("span.label")?.text()?.trim()
        val epCount = epElement?.selectFirst("strong")?.text()?.trim()?.toIntOrNull()
            ?: epElement?.text()?.replace(Regex("[^0-9]"), "")?.toIntOrNull()

        return if (isSeries) {
            newAnimeSearchResponse(title, href, TvType.TvSeries) {
                this.posterUrl = poster
                this.year = year
                score?.let { this.score = Score.from10(it) }
                epCount?.let { addSub(it) }
            }
        } else {
            newMovieSearchResponse(title, href, TvType.Movie) {
                this.posterUrl = poster
                this.year = year
                this.quality = getQualityFromString(qualityText)
                score?.let { this.score = Score.from10(it) }
            }
        }
    }

    private fun parseDurationMinutes(raw: String?): Int? {
        if (raw.isNullOrBlank()) return null
        val text = raw.trim()

        // Format "03:22" (HH:MM)
        Regex("""^(\d{1,2}):(\d{2})$""").find(text)?.let { m ->
            val hours = m.groupValues[1].toIntOrNull() ?: 0
            val mins = m.groupValues[2].toIntOrNull() ?: 0
            val total = hours * 60 + mins
            if (total > 0) return total
        }

        // Format "3h 22m" atau "2h 29m"
        Regex("""(\d+)\s*h(?:\s*(\d+)\s*m)?""", RegexOption.IGNORE_CASE).find(text)?.let { m ->
            val hours = m.groupValues[1].toIntOrNull() ?: 0
            val mins = m.groupValues[2].toIntOrNull() ?: 0
            val total = hours * 60 + mins
            if (total > 0) return total
        }

        // Format menit saja, contoh "95m"
        Regex("""(\d+)\s*m""", RegexOption.IGNORE_CASE).find(text)?.let { m ->
            val mins = m.groupValues[1].toIntOrNull()
            if (mins != null && mins > 0) return mins
        }

        return null
    }

    override suspend fun load(url: String): LoadResponse {
        val isMovieUrl = url.contains("lk21official")
        val reqHeaders = mapOf(
            "User-Agent" to "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/137.0.0.0 Safari/537.36",
            "Referer" to if (isMovieUrl) "$movieUrl/" else "$seriesUrl/"
        )

        val doc = app.get(url, headers = reqHeaders).document

        val historyJson = try {
            doc.selectFirst("script#watch-history-data")?.data()?.let { JSONObject(it) }
        } catch (_: Exception) {
            null
        }

        val rawTitle = historyJson?.optString("title")?.ifBlank { null }
            ?: doc.selectFirst("h1.entry-title, h1")?.text()?.trim()
            ?: "LK21"

        val title = rawTitle
            .replace(Regex("^(?:Lk21\\s*|Nonton\\s*)", RegexOption.IGNORE_CASE), "")
            .replace(Regex("\\s*Sub Indo.*$", RegexOption.IGNORE_CASE), "")
            .trim()

        val poster = historyJson?.optString("poster")?.ifBlank { null }
            ?: doc.selectFirst("meta[property='og:image']")?.attr("content")
            ?: doc.selectFirst("figure.poster img, picture img, figure img, .poster img")?.let { img ->
                img.attr("src").ifBlank { img.attr("data-src") }
            }

        val rawPlot = doc.selectFirst("div.synopsis, [itemprop=description]")?.text()?.trim()
            ?: doc.selectFirst("meta[property='og:description']")?.attr("content")

        // Sutradara disisipkan di akhir plot
        val directors = doc.select("div.detail a[href*='/director/']")
            .map { it.text().trim() }
            .filter { it.isNotBlank() }
            .distinct()

        val plot = buildString {
            if (!rawPlot.isNullOrBlank()) append(rawPlot)
            if (directors.isNotEmpty()) {
                if (isNotEmpty()) append("\u2028\u2028")
                append("Sutradara: ${directors.joinToString(", ")}")
            }
        }.ifBlank { null }

        val year = historyJson?.optInt("year")?.takeIf { it > 0 }
            ?: doc.selectFirst("span.year")?.text()?.trim()?.toIntOrNull()
            ?: doc.selectFirst("div.detail p:contains(Release)")?.text()?.let {
                Regex("""(\d{4})""").find(it)?.groupValues?.get(1)?.toIntOrNull()
            }

        val durationMinutes = parseDurationMinutes(historyJson?.optString("runtime"))
            ?: doc.select(".info-tag span").firstNotNullOfOrNull { parseDurationMinutes(it.text()) }

        // Genre + Negara + Info Tambahan (Rating Usia, Kualitas, Resolusi) di Tags
        val genres = doc.select("main a[href*='/genre/'], .meta-info a[href*='/genre/'], .tag-list a[href*='/genre/']")
            .map { it.text().trim() }
            .filter { it.isNotBlank() }
            .distinct()

        val countries = doc.select(".tag-list a[href*='/country/'], div.detail a[href*='/country/']")
            .map { it.text().trim() }
            .filter { it.isNotBlank() }
            .distinct()

        val extraInfoTags = doc.select(".info-tag span")
            .map { it.text().trim() }
            .filter { text ->
                val lower = text.lowercase()
                text.isNotBlank() &&
                    parseDurationMinutes(text) == null &&
                    !Regex("""^\d{1,2}\.\d{1,2}\.\d{4}$""").matches(text) &&
                    lower != "ongoing" &&
                    lower != "complete" &&
                    lower != "completed" &&
                    lower != "tamat"
            }
            .distinct()

        val tags = (genres + countries + extraInfoTags).distinct()

        val score = historyJson?.optDouble("rating")?.takeIf { !it.isNaN() && it > 0.0 }
            ?: doc.selectFirst("[itemprop=ratingValue], .rating-number")?.text()?.toDoubleOrNull()

        // Trailer YouTube (Movie & Series)
        val rawTrailer = doc.selectFirst("a.yt-lightbox")?.attr("href")?.ifBlank { null }
            ?: doc.selectFirst("div.trailer-series iframe, iframe[src*='youtube.com/embed']")?.attr("src")?.ifBlank { null }
        val trailerUrl = rawTrailer?.let {
            if (it.contains("youtube.com/embed/")) {
                val vid = it.substringAfter("youtube.com/embed/").substringBefore("?").substringBefore("/")
                if (vid.isNotBlank()) "https://www.youtube.com/watch?v=$vid" else it
            } else it
        }

        // Daftar Pemeran (Actors)
        val actors = doc.select("div.detail a[href*='/artist/']")
            .map { it.text().trim() }
            .filter { it.isNotBlank() }
            .distinct()

        // Status Series (Ongoing / Completed)
        val infoTagsLower = doc.select(".info-tag span").map { it.text().trim().lowercase() }
        val showStatus = when {
            infoTagsLower.any { it.contains("ongoing") } -> ShowStatus.Ongoing
            infoTagsLower.any { it.contains("complete") || it.contains("tamat") } -> ShowStatus.Completed
            else -> null
        }

        // Rekomendasi (Movie Terkait / Series Terkait)
        val recommendations = doc.select(".mob-related-series article, .mob-related-video article")
            .mapNotNull { toSearchResponse(it) }
            .distinctBy { it.url }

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
                            this.posterUrl = poster
                        })
                    }
                }
            } catch (_: Exception) {}
        }

        return if (episodes.isNotEmpty()) {
            newTvSeriesLoadResponse(title, url, TvType.TvSeries, episodes) {
                this.posterUrl = poster
                this.plot = plot
                this.year = year
                this.tags = tags
                this.showStatus = showStatus
                this.recommendations = recommendations
                score?.let { this.score = Score.from10(it) }
                if (actors.isNotEmpty()) addActors(actors)
                addTrailer(trailerUrl)
            }
        } else {
            newMovieLoadResponse(title, url, TvType.Movie, url) {
                this.posterUrl = poster
                this.plot = plot
                this.year = year
                this.duration = durationMinutes
                this.tags = tags
                this.recommendations = recommendations
                score?.let { this.score = Score.from10(it) }
                if (actors.isNotEmpty()) addActors(actors)
                addTrailer(trailerUrl)
            }
        }
    }

    private fun sanitizeAbyssPayload(enc: String): String? {
        return try {
            val rawBytes = android.util.Base64.decode(enc, android.util.Base64.DEFAULT)
            val rawJsonStr = String(rawBytes, Charsets.ISO_8859_1)
            val json = JSONObject(rawJsonStr)
            val userId = json.optString("user_id")
            val slug = json.optString("slug")
            val md5Id = json.optString("md5_id")
            val mediaStr = json.optString("media")
            if (userId.isBlank() || slug.isBlank() || md5Id.isBlank() || mediaStr.isBlank()) return null

            val keyStr = "$userId:$slug:$md5Id"
            val md5 = java.security.MessageDigest.getInstance("MD5").digest(keyStr.toByteArray(Charsets.UTF_8))
            val md5Hex = md5.joinToString("") { "%02x".format(it) }
            val keyBytes = md5Hex.toByteArray(Charsets.UTF_8)
            val ivBytes = keyBytes.copyOfRange(0, 16)

            val mediaBytes = ByteArray(mediaStr.length) { mediaStr[it].code.toByte() }
            val cipher = javax.crypto.Cipher.getInstance("AES/CTR/NoPadding")
            val keySpec = javax.crypto.spec.SecretKeySpec(keyBytes, "AES")
            val ivSpec = javax.crypto.spec.IvParameterSpec(ivBytes)
            cipher.init(javax.crypto.Cipher.DECRYPT_MODE, keySpec, ivSpec)
            val decryptedBytes = cipher.doFinal(mediaBytes)
            val decryptedJsonStr = String(decryptedBytes, Charsets.UTF_8)

            val mediaObj = JSONObject(decryptedJsonStr)
            val mp4 = mediaObj.optJSONObject("mp4") ?: return null
            val sources = mp4.optJSONArray("sources") ?: return null
            val newSources = org.json.JSONArray()
            for (i in 0 until sources.length()) {
                val src = sources.optJSONObject(i) ?: continue
                if (src.has("sub") && src.optString("sub").isNotBlank()) {
                    newSources.put(src)
                }
            }
            mp4.put("sources", newSources)

            val newMediaStr = mediaObj.toString()
            cipher.init(javax.crypto.Cipher.ENCRYPT_MODE, keySpec, ivSpec)
            val reEncryptedBytes = cipher.doFinal(newMediaStr.toByteArray(Charsets.UTF_8))
            val reEncryptedBin = StringBuilder(reEncryptedBytes.size)
            for (b in reEncryptedBytes) {
                reEncryptedBin.append((b.toInt() and 0xFF).toChar())
            }
            json.put("media", reEncryptedBin.toString())
            val finalJsonBytes = json.toString().toByteArray(Charsets.ISO_8859_1)
            android.util.Base64.encodeToString(finalJsonBytes, android.util.Base64.NO_WRAP)
        } catch (_: Exception) {
            null
        }
    }

    private suspend fun extractAbyssSubtitles(enc: String, subtitleCallback: (SubtitleFile) -> Unit) {
        try {
            val rawBytes = android.util.Base64.decode(enc, android.util.Base64.DEFAULT)
            val rawJsonStr = String(rawBytes, Charsets.ISO_8859_1)
            val json = JSONObject(rawJsonStr)
            val md5Id = json.optString("md5_id")
            if (md5Id.isBlank()) return

            val subs = json.optJSONObject("config")?.optJSONArray("subtitles") ?: return
            for (i in 0 until subs.length()) {
                val subObj = subs.optJSONObject(i) ?: continue
                val subSlug = subObj.optString("slug")
                if (subSlug.isBlank()) continue
                val subType = subObj.optString("type", "srt").ifBlank { "srt" }
                val rawLang = subObj.optString("lang", "id").ifBlank { "id" }
                val langLabel = when (rawLang.lowercase()) {
                    "id", "ind", "indonesian", "indonesia" -> "Indonesian"
                    "en", "eng", "english" -> "English"
                    "ms", "may", "malay" -> "Malay"
                    else -> rawLang
                }
                val subUrl = "https://cdn.iamcdn.net/subtitle/$md5Id/$subSlug.$subType"
                subtitleCallback(newSubtitleFile(langLabel, subUrl))
            }
        } catch (_: Exception) {
        }
    }

    private suspend fun extractHydrax(
        embedUrl: String,
        playerUrl: String,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        try {
            val areq = app.get(
                embedUrl,
                headers = mapOf(
                    "User-Agent" to "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/137.0.0.0 Safari/537.36",
                    "Referer" to playerUrl
                )
            ).text

            val enc = Regex("""const\s+datas\s*=\s*"([^"]*)"""").find(areq)?.groupValues?.getOrNull(1) ?: return false

            extractAbyssSubtitles(enc, subtitleCallback)

            val jsonPayload = JSONObject().put("text", enc).toString()
            var decRes = app.post(
                "https://enc-dec.app/api/dec-abyss",
                headers = mapOf(
                    "User-Agent" to "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/137.0.0.0 Safari/537.36",
                    "Content-Type" to "application/json",
                    "Origin" to "https://playhydrax.com",
                    "Referer" to "https://playhydrax.com/"
                ),
                json = JsonAsString(jsonPayload)
            ).text

            var decJson = JSONObject(decRes)
            var result = decJson.optJSONObject("result")
            if (result == null || decJson.optInt("status") != 200) {
                val sanitizedEnc = sanitizeAbyssPayload(enc)
                if (sanitizedEnc != null) {
                    val sanitizedPayload = JSONObject().put("text", sanitizedEnc).toString()
                    decRes = app.post(
                        "https://enc-dec.app/api/dec-abyss",
                        headers = mapOf(
                            "User-Agent" to "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/137.0.0.0 Safari/537.36",
                            "Content-Type" to "application/json",
                            "Origin" to "https://playhydrax.com",
                            "Referer" to "https://playhydrax.com/"
                        ),
                        json = JsonAsString(sanitizedPayload)
                    ).text
                    decJson = JSONObject(decRes)
                    result = decJson.optJSONObject("result")
                }
            }

            if (result == null) return false
            val sources = result.optJSONArray("sources") ?: return false

            val parsedSources = mutableListOf<Pair<ExtractorLink, Int>>()
            for (i in 0 until sources.length()) {
                val srcObj = sources.optJSONObject(i) ?: continue
                if (!srcObj.optBoolean("status", true)) continue
                val srcUrl = srcObj.optString("url")
                if (srcUrl.isBlank() || !srcUrl.startsWith("http")) continue
                val type = srcObj.optString("type").trim()
                val q = when {
                    type.contains("2160") || type.contains("4k", ignoreCase = true) -> Qualities.P2160.value
                    type.contains("1440") -> Qualities.P1440.value
                    type.contains("1080") -> Qualities.P1080.value
                    type.contains("720") -> Qualities.P720.value
                    type.contains("480") -> Qualities.P480.value
                    type.contains("360") -> Qualities.P360.value
                    else -> Qualities.Unknown.value
                }
                val linkName = if (q != Qualities.Unknown.value) {
                    "Hydrax"
                } else {
                    if (type.isNotBlank()) "Hydrax $type" else "Hydrax"
                }
                val link = newExtractorLink(
                    "Hydrax",
                    linkName,
                    srcUrl,
                    type = ExtractorLinkType.VIDEO
                ) {
                    this.quality = q
                    this.referer = "https://abyssplayer.com/"
                    this.headers = mapOf(
                        "Referer" to "https://abyssplayer.com/"
                    )
                }
                parsedSources.add(Pair(link, q))
            }

            var found = false
            parsedSources.sortedByDescending { it.second }.forEach { (link, _) ->
                callback(link)
                found = true
            }
            return found
        } catch (_: Exception) {
            return false
        }
    }

    private suspend fun extractCast(
        embedUrl: String,
        playerUrl: String,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        return try {
            val res = app.get(
                embedUrl,
                headers = mapOf(
                    "User-Agent" to "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/137.0.0.0 Safari/537.36",
                    "Referer" to playerUrl
                )
            ).text

            val origin = Regex("""^(https?://[^/]+)""").find(embedUrl)?.groupValues?.getOrNull(1) ?: embedUrl
            val m3u8Match = Regex("""["'](https?://[^"']+\.m3u8[^"']*)["']""").find(res)?.groupValues?.getOrNull(1)
            val mp4Match = Regex("""["'](https?://[^"']+\.mp4[^"']*)["']""").find(res)?.groupValues?.getOrNull(1)

            if (!m3u8Match.isNullOrBlank()) {
                val m3u8Links = M3u8Helper.generateM3u8("CAST", m3u8Match, "$origin/")
                if (m3u8Links.isNotEmpty()) {
                    m3u8Links.forEach { callback(it) }
                } else {
                    callback(
                        newExtractorLink("CAST", "CAST", m3u8Match, type = ExtractorLinkType.M3U8) {
                            this.referer = "$origin/"
                        }
                    )
                }
                true
            } else if (!mp4Match.isNullOrBlank()) {
                callback(
                    newExtractorLink("CAST", "CAST", mp4Match, type = ExtractorLinkType.VIDEO) {
                        this.referer = "$origin/"
                    }
                )
                true
            } else {
                loadExtractor(embedUrl, playerUrl, subtitleCallback, callback)
                true
            }
        } catch (_: Exception) {
            false
        }
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val isMovieData = data.contains("lk21official")
        val reqHeaders = mapOf(
            "User-Agent" to "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/137.0.0.0 Safari/537.36",
            "Referer" to if (isMovieData) "$movieUrl/" else "$seriesUrl/"
        )

        val doc = app.get(data, headers = reqHeaders).document

        val playerElements = doc.select("#player-list li a")
        val playerList = if (playerElements.isNotEmpty()) {
            playerElements.mapNotNull { a ->
                val playerUrl = a.attr("data-url").ifBlank { a.attr("href") }
                if (playerUrl.isNotBlank()) {
                    val name = a.attr("data-server").ifBlank { a.text().trim() }.ifBlank { "Server" }
                    Pair(name, playerUrl)
                } else null
            }
        } else {
            val iframeSrc = doc.selectFirst("iframe#main-player")?.attr("src")
                ?: doc.selectFirst("iframe[src*='videonode']")?.attr("src")
            if (!iframeSrc.isNullOrBlank()) {
                listOf(Pair("Main", iframeSrc))
            } else emptyList()
        }

        // Urutan prioritas: PlayCDN (P2P) -> Hydrax -> CAST -> Lainnya
        val sortedPlayerList = playerList.sortedBy { (name, url) ->
            when {
                name.contains("p2p", ignoreCase = true) ||
                    name.contains("playcdn", ignoreCase = true) ||
                    url.contains("/p2p/", ignoreCase = true) -> 0
                name.contains("hydrax", ignoreCase = true) ||
                    url.contains("/hydrax/", ignoreCase = true) -> 1
                name.contains("cast", ignoreCase = true) ||
                    url.contains("/cast/", ignoreCase = true) -> 2
                else -> 3
            }
        }

        var foundAny = false

        for ((serverName, playerUrl) in sortedPlayerList) {
            try {
                val match = Regex("""/iframe3/([^/]+)/([^/?&]+)""").find(playerUrl)
                if (match != null) {
                    val host = match.groupValues[1]
                    val id = match.groupValues[2]

                    val postRes = app.post(
                        "https://videonode.de/api.php",
                        headers = mapOf(
                            "User-Agent" to "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/137.0.0.0 Safari/537.36",
                            "Content-Type" to "application/x-www-form-urlencoded",
                            "Referer" to playerUrl,
                            "Origin" to "https://videonode.de"
                        ),
                        data = mapOf("host" to host, "id" to id)
                    ).text

                    val embedUrl = try { JSONObject(postRes).optString("embedUrl") } catch (_: Exception) { null }
                    if (!embedUrl.isNullOrBlank()) {
                        if (embedUrl.contains("playcdn.de")) {
                            val slug = embedUrl.substringAfterLast("/").substringBefore("?")
                            val verifyRes = app.get(
                                "https://playcdn.de/verify/$slug",
                                headers = mapOf(
                                    "User-Agent" to "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/137.0.0.0 Safari/537.36",
                                    "Referer" to embedUrl,
                                    "X-Requested-With" to "XMLHttpRequest"
                                )
                            ).text

                            val fileUrl = try { JSONObject(verifyRes).optString("fileUrl") } catch (_: Exception) { null }
                            if (!fileUrl.isNullOrBlank()) {
                                try {
                                    val m3u8Links = M3u8Helper.generateM3u8(
                                        "PlayCDN",
                                        fileUrl,
                                        "https://playcdn.de/"
                                    )
                                    if (m3u8Links.isNotEmpty()) {
                                        m3u8Links.forEach { callback(it) }
                                    } else {
                                        callback(
                                            newExtractorLink(
                                                "PlayCDN",
                                                "PlayCDN ($serverName)",
                                                fileUrl,
                                                type = ExtractorLinkType.M3U8
                                            ) {
                                                this.referer = "https://playcdn.de/"
                                            }
                                        )
                                    }
                                } catch (_: Exception) {
                                    callback(
                                        newExtractorLink(
                                            "PlayCDN",
                                            "PlayCDN ($serverName)",
                                            fileUrl,
                                            type = ExtractorLinkType.M3U8
                                        ) {
                                            this.referer = "https://playcdn.de/"
                                        }
                                    )
                                }
                                foundAny = true
                            }
                        } else if (host.equals("hydrax", ignoreCase = true) || embedUrl.contains("abyssplayer") || embedUrl.contains("playhydrax")) {
                            if (extractHydrax(embedUrl, playerUrl, subtitleCallback, callback)) {
                                foundAny = true
                            }
                        } else if (host.equals("cast", ignoreCase = true) || serverName.equals("cast", ignoreCase = true)) {
                            if (extractCast(embedUrl, playerUrl, subtitleCallback, callback)) {
                                foundAny = true
                            }
                        } else {
                            loadExtractor(embedUrl, playerUrl, subtitleCallback, callback)
                            foundAny = true
                        }
                    }
                } else {
                    loadExtractor(playerUrl, data, subtitleCallback, callback)
                    foundAny = true
                }
            } catch (_: Exception) {
                // Abaikan server bermasalah, lanjutkan ke server berikutnya
            }
        }

        return foundAny
    }
}
