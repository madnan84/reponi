package com.indo

import android.util.Base64
import android.util.Log
import com.lagradost.cloudstream3.SubtitleFile
import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.utils.ExtractorApi
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.Qualities
import com.lagradost.cloudstream3.utils.getQualityFromName
import com.lagradost.cloudstream3.utils.loadExtractor
import com.lagradost.cloudstream3.utils.newExtractorLink
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import org.jsoup.Jsoup
import java.net.URI
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

private const val XR_USER_AGENT =
    "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/137.0.0.0 Safari/537.36"

internal data class XrVariant(
    val url: String,
    val resolutionLabel: String,
    val qualityValue: Int,
    val isM3u8: Boolean
)

data class ByseAttestation(
    val origin: String,
    val deviceId: String,
    val confidence: Double,
    val cookies: Map<String, String> = emptyMap()
)

object ByseAttestationManager {
    private val cache = ConcurrentHashMap<String, ByseAttestation>()

    fun getOrCreate(origin: String, referer: String, forceRefresh: Boolean = false): ByseAttestation? {
        if (!forceRefresh) cache[origin]?.let { return it }
        val deviceId = MessageDigest.getInstance("SHA-256")
            .digest("$origin|$referer".toByteArray(StandardCharsets.UTF_8))
            .take(12)
            .joinToString("") { "%02x".format(it) }
        val att = ByseAttestation(origin = origin, deviceId = deviceId, confidence = 0.95)
        cache[origin] = att
        return att
    }

    fun invalidate(origin: String) {
        cache.remove(origin)
    }
}

object ByseCrypto {
    fun solvePow(nonce: String, difficulty: Int): String? {
        if (nonce.isBlank() || difficulty <= 0) return null
        val prefix = "0".repeat(difficulty.coerceAtMost(4))
        var counter = 0L
        while (counter < 250_000L) {
            val candidate = "$nonce:$counter"
            val hex = MessageDigest.getInstance("SHA-256")
                .digest(candidate.toByteArray(StandardCharsets.UTF_8))
                .joinToString("") { "%02x".format(it) }
            if (hex.startsWith(prefix)) return counter.toString()
            counter++
        }
        return null
    }

    fun decryptPlayback(
        ivB64: String,
        payloadB64: String,
        keyParts: List<String>,
        version: String
    ): String? {
        if (payloadB64.isBlank() || keyParts.isEmpty()) return null
        val rawKey = MessageDigest.getInstance("SHA-256")
            .digest("${keyParts.joinToString(":")}|$version".toByteArray(StandardCharsets.UTF_8))
        val iv = runCatching { Base64.decode(ivB64, Base64.DEFAULT) }
            .getOrElse { rawKey.sliceArray(0 until 16) }
        val cipherBytes = Base64.decode(payloadB64, Base64.DEFAULT)
        val cipher = Cipher.getInstance("AES/CTR/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(rawKey, "AES"), IvParameterSpec(iv))
        return String(cipher.doFinal(cipherBytes), StandardCharsets.UTF_8)
    }
}

internal fun cleanEscaped(raw: String): String = raw
    .replace("""\/""", "/")
    .replace("\u0026", "&")
    .replace("&amp;", "&")
    .trim()

internal fun extractOrigin(url: String): String = runCatching {
    val uri = URI(url)
    if (uri.scheme != null && uri.host != null) "${uri.scheme}://${uri.host}" else ""
}.getOrDefault("")

internal fun normalizeXrUrl(raw: String, baseUrl: String): String {
    val cleaned = cleanEscaped(raw)
    if (cleaned.startsWith("http://") || cleaned.startsWith("https://")) return cleaned
    if (cleaned.startsWith("//")) return "https:$cleaned"
    return runCatching { URI(baseUrl).resolve(cleaned).toString() }.getOrDefault(cleaned)
}

internal fun buildXrHeaders(referer: String): Map<String, String> {
    val origin = extractOrigin(referer).ifBlank { "https://videonode.de" }
    return mapOf(
        "User-Agent" to XR_USER_AGENT,
        "Referer" to referer,
        "Origin" to origin
    )
}

internal fun isJunkLink(url: String): Boolean {
    val low = url.lowercase()
    return low.isBlank() || low.startsWith("javascript:") || low.startsWith("data:") ||
        low.contains("doubleclick.net") || low.contains("googlesyndication")
}

internal fun isDirectVideoUrl(url: String): Boolean {
    val low = url.lowercase()
    return low.contains(".m3u8") || low.contains(".mp4") || low.contains(".webm") || low.contains(".txt")
}

internal fun isKnownEmbedHost(url: String): Boolean {
    val low = url.lowercase()
    return listOf(
        "emturbovid", "hownetwork", "playeriframe", "cloud.", "p2p", "f16", "jeniusplay",
        "majorplay", "e2e.majorplay", "m3u8.majorplay", "streamwish", "filemoon", "dood",
        "streamtape", "vidhide", "voe", "mixdrop", "hglink", "videonode", "playcdn", "abyssplayer"
    ).any { low.contains(it) }
}

internal fun extractJsonVideoUrl(text: String): String? = runCatching {
    val obj = JSONObject(text)
    listOf("file", "link", "videoSource", "securedLink", "url", "src", "fileUrl")
        .firstNotNullOfOrNull { key -> obj.optString(key).takeIf { it.isNotBlank() } }
}.getOrNull()

internal fun extractPlayableUrls(text: String): List<String> {
    val cleaned = cleanEscaped(text)
    val regex = Regex("""https?://[^"'\\s<>]+?\.(?:m3u8|mp4|webm|txt)(?:\?[^"'\\s<>]*)?""", RegexOption.IGNORE_CASE)
    return regex.findAll(cleaned).map { it.value.replace(".txt", ".m3u8") }.distinct().toList()
}

internal fun detectResolutionLabel(url: String, hint: String? = null): Pair<String, Int> {
    val combined = "${hint.orEmpty()} $url".lowercase()
    return when {
        combined.contains("2160") || combined.contains("4k") -> "2160p" to Qualities.P2160.value
        combined.contains("1440") || combined.contains("2k") -> "1440p" to Qualities.P1080.value
        combined.contains("1080") || combined.contains("fhd") -> "1080p" to Qualities.P1080.value
        combined.contains("720") || combined.contains("hd") -> "720p" to Qualities.P720.value
        combined.contains("480") -> "480p" to Qualities.P480.value
        combined.contains("360") -> "360p" to Qualities.P360.value
        else -> "AUTO" to Qualities.Unknown.value
    }
}

internal suspend fun expandVideoVariants(
    rawUrl: String,
    referer: String,
    hintLabel: String? = null
): List<XrVariant> {
    val url = normalizeXrUrl(rawUrl, referer).replace(".txt", ".m3u8")
    if (isJunkLink(url)) return emptyList()

    val isM3u8 = url.contains(".m3u8", ignoreCase = true)
    if (!isM3u8) {
        val (label, qVal) = detectResolutionLabel(url, hintLabel)
        return listOf(XrVariant(url = url, resolutionLabel = label, qualityValue = qVal, isM3u8 = false))
    }

    val masterText = runCatching {
        app.get(url, headers = buildXrHeaders(referer), referer = referer, timeout = 12L).text
    }.getOrNull().orEmpty()

    if (!masterText.trimStart().startsWith("#EXTM3U") || !masterText.contains("#EXT-X-STREAM-INF:")) {
        val (label, qVal) = detectResolutionLabel(url, hintLabel)
        return listOf(XrVariant(url = url, resolutionLabel = label, qualityValue = qVal, isM3u8 = true))
    }

    val variants = mutableListOf<XrVariant>()
    val lines = masterText.lines().map { it.trim() }
    lines.forEachIndexed { index, line ->
        if (!line.startsWith("#EXT-X-STREAM-INF:")) return@forEachIndexed
        val childUri = lines.drop(index + 1).firstOrNull { it.isNotBlank() && !it.startsWith("#") }
            ?: return@forEachIndexed
        val childUrl = normalizeXrUrl(childUri, url)
        val height = Regex("""RESOLUTION=\d+x(\d+)""").find(line)?.groupValues?.getOrNull(1)
        val (label, qVal) = if (height != null) {
            val h = height.toIntOrNull() ?: 0
            val q = when {
                h >= 2160 -> Qualities.P2160.value
                h >= 1440 -> Qualities.P1080.value
                h >= 1080 -> Qualities.P1080.value
                h >= 720 -> Qualities.P720.value
                h >= 480 -> Qualities.P480.value
                h >= 360 -> Qualities.P360.value
                else -> Qualities.Unknown.value
            }
            "${height}p" to q
        } else {
            detectResolutionLabel(childUrl, hintLabel)
        }
        variants.add(XrVariant(url = childUrl, resolutionLabel = label, qualityValue = qVal, isM3u8 = true))
    }

    if (variants.isEmpty()) {
        val (label, qVal) = detectResolutionLabel(url, hintLabel)
        return listOf(XrVariant(url = url, resolutionLabel = label, qualityValue = qVal, isM3u8 = true))
    }
    return variants.distinctBy { "${it.resolutionLabel}|${it.url}" }
}

internal suspend fun selectWorkingStreamUrl(candidates: List<String>, referer: String): String? {
    for (cand in candidates) {
        if (cand.isNotBlank() && !isJunkLink(cand)) return cand
    }
    return null
}

internal fun normalizeXrSourceName(sourceName: String): String = when {
    sourceName.contains("Videonode", true) ||
        sourceName.contains("P2P", true) ||
        sourceName.contains("PlayerIframe", true) -> "P2P"
    sourceName.contains("Emturbovid", true) ||
        sourceName.contains("TURBOVIP", true) -> "TURBOVIP"
    sourceName.contains("Gn1r5n", true) ||
        sourceName.contains("F16", true) ||
        sourceName.contains("Ntwwju5fb", true) ||
        sourceName.contains("CAST", true) -> "CAST"
    sourceName.contains("Abyssplayer", true) ||
        sourceName.contains("HYDRAX", true) -> "HYDRAX"
    else -> sourceName.uppercase()
}

internal suspend fun emitExtractorLink(
    sourceName: String,
    rawUrl: String,
    referer: String,
    callback: (ExtractorLink) -> Unit,
    qualityHint: String? = null,
    qualityOverride: Int? = null,
    displayNameOverride: String? = null
) {
    val normalizedSource = normalizeXrSourceName(sourceName)
    val variants = expandVideoVariants(rawUrl, referer, qualityHint)
    if (variants.isEmpty()) return

    val baseHeaders = buildXrHeaders(referer)
    for (variant in variants) {
        val qValue = qualityOverride ?: variant.qualityValue
        val label = displayNameOverride?.takeIf { it.isNotBlank() }?.let {
            if (it.contains(variant.resolutionLabel, true)) it else "$it ${variant.resolutionLabel}"
        } ?: "$normalizedSource ${variant.resolutionLabel}"

        val type = if (variant.isM3u8) ExtractorLinkType.M3U8 else ExtractorLinkType.VIDEO
        val linkReferer = if (normalizedSource == "HYDRAX") "https://abyssplayer.com/" else referer
        val linkHeaders = if (normalizedSource == "HYDRAX") {
            mapOf(
                "User-Agent" to XR_USER_AGENT,
                "Referer" to linkReferer,
                "Origin" to "https://abyssplayer.com"
            )
        } else {
            baseHeaders
        }
        callback(
            newExtractorLink(normalizedSource, label, variant.url, type) {
                this.referer = linkReferer
                this.quality = qValue
                this.headers = linkHeaders
            }
        )
    }
}

internal fun resolveInternalExtractor(url: String): ExtractorApi? = when {
    url.contains("abyssplayer.com", true) || url.contains("abyss.to", true) -> AbyssplayerExtractor()
    url.contains("turbovidhls.com", true) -> TurbovidhlsExtractor()
    url.contains("f16px.com", true) -> F16Extractor()
    url.contains("gn1r5n.org", true) -> Gn1r5nExtractor()
    url.contains("mfw09.org", true) -> CastExtractor()
    url.contains("ntwwju5fb.org", true) -> Ntwwju5fbExtractor()
    url.contains("videonode.de", true) -> VideonodeExtractor()
    url.contains("playcdn.de", true) -> P2PExtractor()
    else -> null
}

open class ByseExtractor : ExtractorApi() {
    override val name: String = "CAST"
    override val mainUrl: String = "https://mfw09.org"
    override val requiresReferer: Boolean = true

    private fun fingerprintJson(att: ByseAttestation): JSONObject = JSONObject()
        .put("device_id", att.deviceId)
        .put("confidence", att.confidence)

    override suspend fun getUrl(
        url: String,
        referer: String?,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ) {
        val initReferer = referer ?: "https://videonode.de/"
        val initOrigin = extractOrigin(initReferer).ifBlank { "https://videonode.de" }
        val pageResp = runCatching {
            app.get(
                url = url,
                headers = mapOf(
                    "User-Agent" to XR_USER_AGENT,
                    "Referer" to initReferer,
                    "Origin" to initOrigin
                ),
                timeout = 15L
            )
        }.getOrNull() ?: return

        val finalUrl = pageResp.url
        val html = cleanEscaped(pageResp.text)

        val directM3u8 = Regex("""var\s+urlPlay\s*=\s*['"]([^'"]+\.m3u8[^'"]*)['"]""")
            .find(html)?.groupValues?.getOrNull(1)?.let(::cleanEscaped)
        if (!directM3u8.isNullOrBlank()) {
            val normalized = normalizeXrUrl(directM3u8, finalUrl)
            val chosen = selectWorkingStreamUrl(listOf(normalized), finalUrl) ?: normalized
            emitExtractorLink(sourceName = name, rawUrl = chosen, referer = finalUrl, callback = callback)
            return
        }

        val videoId = finalUrl
            .substringAfter("/e/", finalUrl)
            .substringAfter("/t/", finalUrl)
            .substringAfterLast("/")
            .substringBefore("?")
            .substringBefore("&")
            .trim()
        if (videoId.isBlank()) return

        val baseOrigin = extractOrigin(finalUrl).ifBlank { return }
        val captchaUrl = "$baseOrigin/api/videos/$videoId/embed/captcha"
        val verifyUrl = "$baseOrigin/api/videos/$videoId/embed/captcha/verify"
        val playbackUrl = "$baseOrigin/api/videos/$videoId/embed/playback?pass=native"

        var embedOrigin = referer?.let { runCatching { URI(it).host }.getOrNull() }
            ?.takeIf { it.isNotBlank() } ?: "videonode.de"
        var embedReferer = referer ?: "https://videonode.de/"
        val jsonType = "application/json; charset=utf-8".toMediaType()

        suspend fun postApi(
            endpoint: String,
            body: JSONObject,
            att: ByseAttestation,
            extraHeaders: Map<String, String> = emptyMap()
        ) = runCatching {
            val reqHeaders = mapOf(
                "User-Agent" to XR_USER_AGENT,
                "Accept" to "*/*",
                "Origin" to baseOrigin,
                "Referer" to finalUrl,
                "X-Embed-Origin" to embedOrigin,
                "X-Embed-Referer" to embedReferer
            ) + extraHeaders
            val cookieHeader = att.cookies.entries.joinToString("; ") { "${it.key}=${it.value}" }
            val headersWithCookies = if (cookieHeader.isNotBlank()) {
                reqHeaders + ("Cookie" to cookieHeader)
            } else {
                reqHeaders
            }
            app.post(
                url = endpoint,
                headers = headersWithCookies,
                referer = finalUrl,
                requestBody = body.toString().toRequestBody(jsonType),
                timeout = 15L
            )
        }.getOrNull()

        var att = ByseAttestationManager.getOrCreate(baseOrigin, finalUrl) ?: return
        var captchaResp = postApi(captchaUrl, JSONObject().put("fingerprint", fingerprintJson(att)), att)
            ?: return

        if (captchaResp.code == 403 &&
            captchaResp.text.contains("embedding from this domain", ignoreCase = true) &&
            embedOrigin != "videonode.de"
        ) {
            embedOrigin = "videonode.de"
            embedReferer = "https://videonode.de/"
            captchaResp = postApi(captchaUrl, JSONObject().put("fingerprint", fingerprintJson(att)), att)
                ?: return
        }

        if (captchaResp.code == 401 || captchaResp.code == 403) {
            ByseAttestationManager.invalidate(baseOrigin)
            att = ByseAttestationManager.getOrCreate(baseOrigin, finalUrl, forceRefresh = true) ?: return
            captchaResp = postApi(captchaUrl, JSONObject().put("fingerprint", fingerprintJson(att)), att)
                ?: return
        }

        if (captchaResp.code !in 200..299) return
        val captchaJson = runCatching { JSONObject(captchaResp.text) }.getOrNull() ?: return
        val powNonce = captchaJson.optString("pow_nonce")
        val powDifficulty = captchaJson.optInt("pow_difficulty", 0)
        val powToken = captchaJson.optString("pow_token")
        if (powNonce.isBlank() || powDifficulty <= 0 || powToken.isBlank()) return

        val solution = ByseCrypto.solvePow(powNonce, powDifficulty) ?: return
        val verifyResp = postApi(
            verifyUrl,
            JSONObject()
                .put("pow_token", powToken)
                .put("solution", solution)
                .put("fingerprint", fingerprintJson(att)),
            att
        ) ?: return
        if (verifyResp.code !in 200..299) return
        val verifyJson = runCatching { JSONObject(verifyResp.text) }.getOrNull() ?: return
        if (verifyJson.optString("status") != "ok") return
        val captchaToken = verifyJson.optString("token")
        if (captchaToken.isBlank()) return

        val playbackResp = postApi(
            endpoint = playbackUrl,
            body = JSONObject().put("fingerprint", fingerprintJson(att)),
            att = att,
            extraHeaders = mapOf("X-Captcha-Token" to captchaToken)
        ) ?: return
        if (playbackResp.code !in 200..299) return

        val playbackObj = runCatching { JSONObject(playbackResp.text) }.getOrNull()
            ?.optJSONObject("playback") ?: return
        val keyPartsArr = playbackObj.optJSONArray("key_parts")
        val keyParts = buildList {
            if (keyPartsArr != null) {
                for (i in 0 until keyPartsArr.length()) add(keyPartsArr.getString(i))
            }
        }

        val decryptedStr = runCatching {
            ByseCrypto.decryptPlayback(
                ivB64 = playbackObj.optString("iv"),
                payloadB64 = playbackObj.optString("payload"),
                keyParts = keyParts,
                version = playbackObj.optString("version")
            )
        }.getOrNull() ?: return

        val decryptedJson = runCatching { JSONObject(decryptedStr) }.getOrNull() ?: return

        decryptedJson.optJSONArray("tracks")?.let { tracks ->
            for (i in 0 until tracks.length()) {
                val track = tracks.optJSONObject(i) ?: continue
                val subUrl = track.optString("url")
                if (subUrl.isBlank()) continue
                val label = track.optString("title").ifBlank { track.optString("language") }.ifBlank { "Subtitle" }
                subtitleCallback(SubtitleFile(lang = label, url = normalizeXrUrl(subUrl, finalUrl)))
            }
        }

        val sources = decryptedJson.optJSONArray("sources")
        var emittedFromApi = false
        if (sources != null) {
            for (i in 0 until sources.length()) {
                val srcObj = sources.optJSONObject(i) ?: continue
                val qHint = srcObj.optString("label").ifBlank { srcObj.optString("quality") }
                val candidates = listOf("url", "backup_url", "spare_url")
                    .mapNotNull { srcObj.optString(it).takeIf(String::isNotBlank) }
                    .map { normalizeXrUrl(it, playbackUrl) }
                    .distinct()
                val chosenUrl = selectWorkingStreamUrl(candidates, finalUrl) ?: continue
                emitExtractorLink(
                    sourceName = name,
                    rawUrl = chosenUrl,
                    referer = finalUrl,
                    callback = callback,
                    qualityHint = qHint
                )
                emittedFromApi = true
            }
        }
        if (!emittedFromApi) {
            fallbackExtractFromHtml(html, finalUrl, subtitleCallback, callback)
        }
    }

    private suspend fun fallbackExtractFromHtml(
        html: String,
        referer: String,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ) {
        Log.w("LK21_CAST", "Fallback HTML/JSON for $name referer=$referer")
        val regexSources = Regex("""["']?(?:file|src|url|hls_url|stream_url)["']?\s*[:=]\s*["'](https?://[^"'\s<>]+(?:\.m3u8|\.mp4)[^"'\s<>]*)["']""", RegexOption.IGNORE_CASE)
            .findAll(cleanEscaped(html))
            .map { it.groupValues[1] }
            .distinct()
            .toList()
        if (regexSources.isNotEmpty()) {
            regexSources.forEach { emitExtractorLink(sourceName = name, rawUrl = it, referer = referer, callback = callback) }
            return
        }
        extractJsonVideoUrl(html)?.let {
            emitExtractorLink(sourceName = name, rawUrl = it, referer = referer, callback = callback)
            return
        }
        val playable = extractPlayableUrls(html)
        if (playable.isNotEmpty()) {
            playable.forEach { emitExtractorLink(sourceName = name, rawUrl = it, referer = referer, callback = callback) }
            return
        }
        val iframeUrl = Jsoup.parse(html).selectFirst("iframe[src], iframe[data-src]")
            ?.let { it.attr("src").ifBlank { it.attr("data-src") } }
            ?.let { normalizeXrUrl(it, referer) }
        if (!iframeUrl.isNullOrBlank()) {
            val internal = resolveInternalExtractor(iframeUrl)
            if (internal != null && internal !is ByseExtractor) {
                internal.getUrl(iframeUrl, referer, subtitleCallback, callback)
            } else {
                loadExtractor(iframeUrl, referer, subtitleCallback, callback)
            }
        }
    }
}

open class CastExtractor : ByseExtractor() {
    override val name: String = "CAST"
    override val mainUrl: String = "https://mfw09.org"
}

open class TurbovidhlsExtractor : ByseExtractor() {
    override val name: String = "TURBOVIP"
    override val mainUrl: String = "https://turbovidhls.com"
}

open class F16Extractor : ByseExtractor() {
    override val name: String = "F16"
    override val mainUrl: String = "https://f16px.com"
}

open class Gn1r5nExtractor : ByseExtractor() {
    override val name: String = "Gn1r5n"
    override val mainUrl: String = "https://gn1r5n.org"
}

open class Ntwwju5fbExtractor : ByseExtractor() {
    override val name: String = "Ntwwju5fb"
    override val mainUrl: String = "https://ntwwju5fb.org"
}

open class AbyssplayerExtractor : ExtractorApi() {
    override val name: String = "HYDRAX"
    override val mainUrl: String = "https://abyssplayer.com"
    override val requiresReferer: Boolean = true

    override suspend fun getUrl(
        url: String,
        referer: String?,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ) {
        val ref = referer ?: "https://videonode.de/"
        val html = runCatching {
            app.get(url, headers = buildXrHeaders(ref), referer = ref, timeout = 15L).text
        }.getOrNull() ?: return

        val datasB64 = html.substringAfter("const datas = " + '"', "").substringBefore('"')
        if (datasB64.isBlank()) {
            extractJsonVideoUrl(html)?.let {
                emitExtractorLink(sourceName = name, rawUrl = it, referer = url, callback = callback)
                return
            }
            val playable = extractPlayableUrls(html)
            if (playable.isNotEmpty()) {
                playable.forEach { emitExtractorLink(sourceName = name, rawUrl = it, referer = url, callback = callback) }
                return
            }
            val iframeUrl = Jsoup.parse(html).selectFirst("iframe[src], iframe[data-src]")
                ?.let { it.attr("src").ifBlank { it.attr("data-src") } }
                ?.let { normalizeXrUrl(it, url) }
            if (!iframeUrl.isNullOrBlank()) {
                val internal = resolveInternalExtractor(iframeUrl)
                if (internal != null && internal !is AbyssplayerExtractor) {
                    internal.getUrl(iframeUrl, url, subtitleCallback, callback)
                } else {
                    loadExtractor(iframeUrl, url, subtitleCallback, callback)
                }
            }
            return
        }

        val decodedBytes = runCatching { Base64.decode(datasB64, Base64.DEFAULT) }
            .getOrElse { java.util.Base64.getDecoder().decode(datasB64) }
        val datasJson = runCatching {
            JSONObject(String(decodedBytes, StandardCharsets.ISO_8859_1))
        }.getOrNull() ?: return

        val userId = datasJson.optString("user_id")
        val slug = datasJson.optString("slug")
        val md5Id = datasJson.optString("md5_id")
        val mediaEnc = datasJson.optString("media")
        if (userId.isBlank() || slug.isBlank() || md5Id.isBlank() || mediaEnc.isBlank()) return

        val key1 = md5Hex("$userId:$slug:$md5Id".toByteArray(StandardCharsets.UTF_8)).toByteArray(StandardCharsets.UTF_8)
        val iv1 = key1.sliceArray(0 until 16)
        val mediaBytes = ByteArray(mediaEnc.length) { mediaEnc[it].code.toByte() }
        val decryptedMedia = Cipher.getInstance("AES/CTR/NoPadding").run {
            init(Cipher.DECRYPT_MODE, SecretKeySpec(key1, "AES"), IvParameterSpec(iv1))
            String(doFinal(mediaBytes), StandardCharsets.UTF_8)
        }

        val mediaJson = runCatching { JSONObject(decryptedMedia) }.getOrNull() ?: return
        val mp4Obj = mediaJson.optJSONObject("mp4") ?: return
        val sourcesArr = mp4Obj.optJSONArray("sources") ?: return
        val domainsArr = mp4Obj.optJSONArray("domains") ?: return
        val domains = (0 until domainsArr.length()).map { domainsArr.getString(it) }

        val nonAv1Sources = (0 until sourcesArr.length())
            .map { sourcesArr.getJSONObject(it) }
            .filterNot { it.optString("codec").equals("av1", ignoreCase = true) }

        for (srcObj in nonAv1Sources) {
            val resId = srcObj.optString("res_id")
            val size = srcObj.optString("size")
            val sub = srcObj.optString("sub")
            val labelHint = srcObj.optString("label").ifBlank { size }
            if (resId.isBlank() || size.isBlank()) continue

            val domain = domains.firstOrNull { it.contains(sub) } ?: domains.firstOrNull() ?: continue
            val rawPath = "/mp4/$md5Id/$resId/$size?v=$slug"
            val sizeDigits = ByteArray(size.length) { (size[it].code - 48).toByte() }
            val key2 = md5Hex(sizeDigits).toByteArray(StandardCharsets.UTF_8)
            val iv2 = key2.sliceArray(0 until 16)
            val encryptedPath = Cipher.getInstance("AES/CTR/NoPadding").run {
                init(Cipher.ENCRYPT_MODE, SecretKeySpec(key2, "AES"), IvParameterSpec(iv2))
                doFinal(rawPath.toByteArray(StandardCharsets.UTF_8))
            }
            val b64First = encodeBase64NoWrapNoPad(encryptedPath)
            val b64Second = encodeBase64NoWrapNoPad(b64First.toByteArray(StandardCharsets.US_ASCII))
            val finalUrl = "https://$domain/sora/$size/$b64Second"

            val (resLabel, qVal) = detectResolutionLabel(finalUrl, labelHint)
            val displayLabel = if (resLabel == "AUTO") "HYDRAX" else "HYDRAX $resLabel"
            callback(
                newExtractorLink("HYDRAX", displayLabel, finalUrl, ExtractorLinkType.VIDEO) {
                    this.referer = url
                    this.quality = qVal
                    this.headers = mapOf(
                        "User-Agent" to XR_USER_AGENT,
                        "Referer" to url
                    )
                }
            )
        }
    }

    private fun md5Hex(bytes: ByteArray): String =
        MessageDigest.getInstance("MD5").digest(bytes).joinToString("") { "%02x".format(it) }

    private fun encodeBase64NoWrapNoPad(bytes: ByteArray): String =
        runCatching { Base64.encodeToString(bytes, Base64.NO_WRAP).replace("=", "") }
            .getOrElse { java.util.Base64.getEncoder().encodeToString(bytes).replace("=", "") }
}

open class VideonodeExtractor : ExtractorApi() {
    override val name: String = "Videonode"
    override val mainUrl: String = "https://videonode.de"
    override val requiresReferer: Boolean = true

    override suspend fun getUrl(
        url: String,
        referer: String?,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ) {
        val cleanUrl = url.replace(" ", "%20").trim()
        val pathPart = cleanUrl.substringAfter("videonode.de/", "").substringBefore("?")
        val segments = pathPart.split("/").filter { it.isNotBlank() }

        var host = when {
            segments.size >= 3 -> segments[1]
            segments.size == 2 -> segments[0]
            else -> ""
        }
        var id = when {
            segments.size >= 3 -> segments[2]
            segments.size == 2 -> segments[1]
            else -> ""
        }
        if (id.isBlank()) id = cleanUrl.substringAfter("id=", "").substringBefore("&").substringBefore("?").trim()
        if (host.isBlank()) host = cleanUrl.substringAfter("host=", "").substringBefore("&").substringBefore("?").trim()
        if (host.isBlank()) host = "p2p"
        if (id.isBlank()) return

        val apiRespText = runCatching {
            app.post(
                url = "$mainUrl/api.php",
                headers = buildXrHeaders(cleanUrl) + mapOf(
                    "Content-Type" to "application/x-www-form-urlencoded",
                    "X-Requested-With" to "XMLHttpRequest"
                ),
                referer = cleanUrl,
                data = mapOf("host" to host, "id" to id),
                timeout = 15L
            ).text.let(::cleanEscaped)
        }.getOrNull().orEmpty()

        val embedUrl = runCatching { JSONObject(apiRespText).optString("embedUrl") }.getOrNull().orEmpty()
        if (embedUrl.isBlank()) return

        val targetExtractor: ExtractorApi? = when {
            host.equals("cast", ignoreCase = true) -> CastExtractor()
            host.equals("hydrax", ignoreCase = true) -> AbyssplayerExtractor()
            host.equals("p2p", ignoreCase = true) -> P2PExtractor()
            else -> resolveInternalExtractor(embedUrl)
        }

        runCatching {
            if (targetExtractor != null) {
                targetExtractor.getUrl(embedUrl, cleanUrl, subtitleCallback, callback)
            } else {
                loadExtractor(embedUrl, cleanUrl, subtitleCallback, callback)
            }
        }
    }
}

open class P2PExtractor : LayarKacaHtmlExtractor() {
    override val name: String = "P2P"
    override val mainUrl: String = "https://playcdn.de"

    override suspend fun getUrl(
        url: String,
        referer: String?,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ) {
        val cleanUrl = url.trim()
        val slug = cleanUrl.substringBefore("?").trimEnd('/').substringAfterLast("/").trim()

        if (slug.isNotBlank() && !slug.contains(".")) {
            val verifyText = runCatching {
                app.get(
                    url = "$mainUrl/verify/$slug",
                    headers = mapOf(
                        "User-Agent" to XR_USER_AGENT,
                        "Referer" to cleanUrl,
                        "X-Requested-With" to "XMLHttpRequest"
                    ),
                    timeout = 15L
                ).text
            }.getOrNull().orEmpty()

            val fileUrl = runCatching { JSONObject(verifyText).optString("fileUrl") }.getOrNull().orEmpty()
            if (fileUrl.isNotBlank()) {
                emitExtractorLink(sourceName = name, rawUrl = fileUrl, referer = "$mainUrl/", callback = callback)
                return
            }
        }

        if (!url.contains("iframe/p2p/") && !url.contains("iframe3/p2p/") && !url.contains("id=")) {
            val ref = referer ?: mainUrl
            val html = runCatching {
                app.get(url, headers = buildXrHeaders(ref), referer = ref, timeout = 15L).text.let(::cleanEscaped)
            }.getOrNull().orEmpty()

            val iframeUrl = Jsoup.parse(html).selectFirst("iframe[src]")?.attr("src")
                ?.let(::cleanEscaped)?.let { normalizeXrUrl(it, url) }
            if (!iframeUrl.isNullOrBlank()) {
                runCatching {
                    val internal = resolveInternalExtractor(iframeUrl)
                    if (internal != null) internal.getUrl(iframeUrl, url, subtitleCallback, callback)
                    else loadExtractor(iframeUrl, url, subtitleCallback, callback)
                }
            }
            return
        }

        super.getUrl(url, referer, subtitleCallback, callback)

        var videoId = url.substringAfter("id=", "").substringBefore("&").substringBefore("?").trim()
        if (videoId.isBlank() && (url.contains("iframe/p2p/") || url.contains("iframe3/p2p/"))) {
            videoId = if (url.contains("iframe3/p2p/")) url.substringAfter("iframe3/p2p/")
            else url.substringAfter("iframe/p2p/")
            videoId = videoId.substringBefore("&").substringBefore("?").trim()
        }
        if (videoId.isBlank()) return

        val apiHost = if (url.contains("hownetwork.xyz")) "https://cloud.hownetwork.xyz" else "https://playcdn.de"
        val apiUrl = "$apiHost/api2.php?id=$videoId"
        val apiText = runCatching {
            app.post(
                url = apiUrl,
                headers = buildXrHeaders(url) + ("X-Requested-With" to "XMLHttpRequest"),
                referer = url,
                data = mapOf("r" to (referer ?: "https://videonode.de/"), "d" to URI(apiHost).host),
                timeout = 15L
            ).text.let(::cleanEscaped)
        }.getOrNull().orEmpty()

        extractJsonVideoUrl(apiText)?.let { emitExtractorLink(name, normalizeXrUrl(it, apiUrl), apiHost, callback) }
        extractPlayableUrls(apiText).forEach { emitExtractorLink(name, normalizeXrUrl(it, apiUrl), apiHost, callback) }
    }
}

open class PlayerIframeExtractor : P2PExtractor() {
    override val name: String = "PlayerIframe"
    override val mainUrl: String = "https://playeriframe.sbs"
}

abstract class LayarKacaHtmlExtractor : ExtractorApi() {
    override val requiresReferer: Boolean = true

    override suspend fun getUrl(
        url: String,
        referer: String?,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ) {
        val cleanUrl = normalizeXrUrl(url, referer ?: mainUrl)
        val ref = referer ?: mainUrl
        val html = runCatching {
            app.get(cleanUrl, headers = buildXrHeaders(ref), referer = ref, timeout = 15L).text.let(::cleanEscaped)
        }.getOrNull().orEmpty()
        if (html.isBlank()) return

        val doc = Jsoup.parse(html)
        val links = linkedSetOf<String>()
        doc.select("meta[property=og:video], iframe[src], iframe[data-src], video[src], source[src]").forEach { el ->
            val raw = listOf("content", "src", "data-src").map { el.attr(it).trim() }.firstOrNull { it.isNotBlank() }
            if (!raw.isNullOrBlank()) {
                val norm = normalizeXrUrl(raw, cleanUrl)
                if (isDirectVideoUrl(norm)) links.add(norm)
            }
        }
        extractPlayableUrls(html).forEach { links.add(it) }
        links.forEach { emitExtractorLink(sourceName = name, rawUrl = it, referer = cleanUrl, callback = callback) }
    }
}

// Alias kompatibilitas dengan LK21Plugin.kt lama
class Lk21TurboExtractor : TurbovidhlsExtractor()
class PlayCdnP2PExtractor : P2PExtractor()
open class HowNetworkExtractor : P2PExtractor() {
    override val mainUrl: String = "https://cloud.hownetwork.xyz"
}
class AbyssExtractor : AbyssplayerExtractor()
class AbyassExtractor : AbyssplayerExtractor()