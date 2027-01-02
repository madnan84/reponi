package com.xr3ed.layarkacaxr.inner

import android.util.Base64
import android.util.Log
import com.lagradost.cloudstream3.SubtitleFile
import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.newSubtitleFile
import com.lagradost.cloudstream3.utils.ExtractorApi
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.M3u8Helper
import com.lagradost.cloudstream3.utils.Qualities
import com.lagradost.cloudstream3.utils.getAndUnpack
import com.lagradost.cloudstream3.utils.getPacked
import com.lagradost.cloudstream3.utils.getQualityFromName
import com.lagradost.cloudstream3.utils.loadExtractor
import com.lagradost.cloudstream3.utils.newExtractorLink
import com.lagradost.nicehttp.NiceResponse
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import org.jsoup.Jsoup
import java.io.ByteArrayOutputStream
import java.net.URI
import java.net.URLDecoder
import java.nio.charset.StandardCharsets
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.Signature
import java.security.interfaces.ECPublicKey
import java.security.spec.ECGenParameterSpec
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

private const val USER_AGENT =
    "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/149.0.0.0 Safari/537.36"

// ============================================================================
// 1. BYSE CRYPTO & ATTESTATION
// ============================================================================

data class ByseAttestation(
    val token: String,
    val viewerId: String,
    val deviceId: String,
    val confidence: Double,
    val cookies: Map<String, String>,
    val expiresAtMs: Long
)

object ByseCrypto {
    private const val PRIME_A = 2654435761L
    private const val PRIME_B = 2246822519L
    private const val B64_URL_ALPHABET =
        "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-_"

    private val B64_DECODE_TABLE = IntArray(128) { -1 }.apply {
        for (i in 0 until 26) {
            this[i + 65] = i
            this[i + 97] = i + 26
        }
        for (i in 0 until 10) {
            this[i + 48] = i + 52
        }
        this['+'.code] = 62
        this['-'.code] = 62
        this['/'.code] = 63
        this['_'.code] = 63
    }

    fun decodeBase64Flexible(input: String): ByteArray {
        val clean = input.trim().replace("=", "").replace("\n", "").replace("\r", "")
        if (clean.isEmpty()) return ByteArray(0)
        val out = ByteArrayOutputStream((clean.length * 3) / 4)
        var acc = 0
        var bits = 0
        for (ch in clean) {
            val v = if (ch.code in 0..127) B64_DECODE_TABLE[ch.code] else -1
            if (v >= 0) {
                acc = (acc shl 6) or v
                bits += 6
                if (bits >= 8) {
                    bits -= 8
                    out.write((acc ushr bits) and 0xFF)
                }
            }
        }
        return out.toByteArray()
    }

    fun encodeBase64Url(data: ByteArray): String {
        if (data.isEmpty()) return ""
        val sb = StringBuilder(((data.size * 4) + 2) / 3)
        var i = 0
        while (i < data.size) {
            val b0 = data[i].toInt() and 0xFF
            val hasB1 = i + 1 < data.size
            val b1 = if (hasB1) data[i + 1].toInt() and 0xFF else 0
            val hasB2 = i + 2 < data.size
            val b2 = if (hasB2) data[i + 2].toInt() and 0xFF else 0
            i += 3

            sb.append(B64_URL_ALPHABET[b0 ushr 2])
            sb.append(B64_URL_ALPHABET[((b0 and 3) shl 4) or (b1 ushr 4)])
            if (hasB1) sb.append(B64_URL_ALPHABET[((b1 and 15) shl 2) or (b2 ushr 6)])
            if (hasB2) sb.append(B64_URL_ALPHABET[b2 and 63])
        }
        return sb.toString()
    }

    fun decryptPlayback(
        ivB64: String,
        payloadB64: String,
        keyParts: List<String>,
        version: String
    ): String {
        val ver = version.trim().toIntOrNull()
        val selectedParts = if (ver != null) {
            val pairIdx = 31 - ver
            if (ver in 1..keyParts.size && pairIdx in 1..keyParts.size) {
                listOf(keyParts[ver - 1], keyParts[30 - ver])
            } else {
                keyParts
            }
        } else {
            keyParts
        }

        val keyStream = ByteArrayOutputStream()
        selectedParts.forEach { keyStream.write(decodeBase64Flexible(it)) }
        val keyBytes = keyStream.toByteArray()
        val ivBytes = decodeBase64Flexible(ivB64)
        val cipherBytes = decodeBase64Flexible(payloadB64)

        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(
            Cipher.DECRYPT_MODE,
            SecretKeySpec(keyBytes, "AES"),
            GCMParameterSpec(128, ivBytes)
        )
        return String(cipher.doFinal(cipherBytes), Charsets.UTF_8)
    }

    private fun rotl32(value: Long, shift: Int): Long {
        val v = value and 0xFFFFFFFFL
        return ((v shl shift) or (v ushr (32 - shift))) and 0xFFFFFFFFL
    }

    private fun quarterRound(s: LongArray) {
        s[0] = (s[0] + s[1]) and 0xFFFFFFFFL
        s[3] = rotl32(s[3] xor s[0], 16)
        s[2] = (s[2] + s[3]) and 0xFFFFFFFFL
        s[1] = rotl32(s[1] xor s[2], 12)
        s[0] = (s[0] + s[1]) and 0xFFFFFFFFL
        s[3] = rotl32(s[3] xor s[0], 8)
        s[2] = (s[2] + s[3]) and 0xFFFFFFFFL
        s[1] = rotl32(s[1] xor s[2], 7)
    }

    fun solvePow(nonce: String, difficulty: Int): String? {
        if (difficulty <= 0) return "0"
        val prefix = "$nonce:"
        val startMs = System.currentTimeMillis()
        var counter = 0L

        while (true) {
            val input = "$prefix$counter".toByteArray(Charsets.UTF_8)
            val s = longArrayOf(
                0x6a09e667L,
                0xbb67ae85L,
                0x3c6ef372L,
                0xa54ff53aL
            )

            for (b in input) {
                s[0] = (s[0] + (b.toInt() and 0xFF).toLong()) and 0xFFFFFFFFL
                s[0] = rotl32(s[0], 7)
                quarterRound(s)
            }
            repeat(8) { quarterRound(s) }

            val mem = LongArray(512)
            for (j in 0 until 512) {
                quarterRound(s)
                mem[j] = (s[0] xor s[2]) and 0xFFFFFFFFL
            }

            repeat(2) {
                for (j in 0 until 512) {
                    val idx = (mem[j] and 511L).toInt()
                    val mixed = rotl32((mem[j] + mem[idx]) and 0xFFFFFFFFL, 13) xor
                        ((mem[(j + 1) and 511] * PRIME_A) and 0xFFFFFFFFL)
                    mem[j] = mixed and 0xFFFFFFFFL
                    s[0] = (s[0] xor mem[j]) and 0xFFFFFFFFL
                    quarterRound(s)
                }
            }

            val digest = LongArray(8)
            for (k in 0 until 8) {
                quarterRound(s)
                var acc = s[0]
                val base = k * 64
                for (m in 0 until 64) {
                    val v = mem[base + m]
                    acc = rotl32((acc + v) and 0xFFFFFFFFL, 5) xor
                        ((v * PRIME_B) and 0xFFFFFFFFL)
                    acc = acc and 0xFFFFFFFFL
                }
                digest[k] = (acc xor s[2]) and 0xFFFFFFFFL
            }

            var leadingZeros = 0
            for (word in digest) {
                if (word == 0L) {
                    leadingZeros += 32
                } else {
                    leadingZeros += java.lang.Long.numberOfLeadingZeros(word) - 32
                    break
                }
            }

            if (leadingZeros >= difficulty) return counter.toString()

            counter++
            if (counter % 1024L == 0L && System.currentTimeMillis() - startMs > 10_000L) {
                return null
            }
        }
    }
}

object ByseAttestationManager {
    private val cache = ConcurrentHashMap<String, ByseAttestation>()
    private val mutex = Mutex()
    private val jsonMediaType = "application/json; charset=utf-8".toMediaType()
    private val emptyBody = ByteArray(0).toRequestBody()
    private const val BYSE_RL = "azfi6gziMZA"

    private fun computeByseRs(nonce: String): String {
        if (nonce.isEmpty()) return ""
        val len = nonce.length
        var e = IntArray(32) { n -> (nonce[n % len].code + 193 + n * 19) and 255 }
        for (n in 1 until 32) e[n] = (e[n] + (e[n - 1] xor 247)) and 255
        e = IntArray(32) { i -> e[(i + 2) % 32] }
        e = IntArray(32) { i -> e[(i + 27) % 32] }
        for (n in 0 until 32) e[n] = (e[n] * 65) and 255
        for (n in 0 until 32) e[n] = e[n] xor e[(n + 22) % 32]
        for (n in 0 until 32) e[n] = e[n] xor ((36 + n * 235) and 255)
        for (n in 1 until 32) e[n] = (e[n] + (e[n - 1] xor 203)) and 255
        e.reverse()
        e = IntArray(32) { i -> if (i < 11) e[21 + i] else e[i - 11] }
        for (n in 0 until 32) e[n] = e[n] xor e[(n + 14) % 32]
        for (n in 0 until 32) e[n] = (e[n] * 115) and 255
        for (n in 0 until 32) e[n] = e[n] xor e[(n + 15) % 32]
        e = IntArray(32) { i -> e[31 - i] }
        for (n in 0 until 32) e[n] = (e[n] * 239) and 255
        val r = e.copyOf()
        for (n in 0 until 32) e[n] = r[(5 + n * 19) % 32]
        val sb = StringBuilder(32)
        for (n in 0 until 16) {
            val v = (e[n] xor e[n + 16]) and 255
            sb.append(v.toString(16).padStart(2, '0'))
        }
        return sb.toString()
    }

    fun invalidate(origin: String) {
        cache.remove(origin)
    }

    suspend fun getOrCreate(
        origin: String,
        referer: String,
        forceRefresh: Boolean = false
    ): ByseAttestation? {
        val now = System.currentTimeMillis()
        if (!forceRefresh) {
            cache[origin]?.takeIf { it.expiresAtMs > now + 30_000L }?.let { return it }
        }
        return mutex.withLock {
            val lockedNow = System.currentTimeMillis()
            if (!forceRefresh) {
                cache[origin]?.takeIf { it.expiresAtMs > lockedNow + 30_000L }?.let { return@withLock it }
            }
            performAttestation(origin, referer)?.also { cache[origin] = it }
        }
    }

    private suspend fun performAttestation(origin: String, referer: String): ByseAttestation? {
        val headers = mapOf(
            "User-Agent" to USER_AGENT,
            "Accept" to "*/*",
            "Accept-Language" to "id-ID,id;q=0.9,en-US;q=0.8,en;q=0.7",
            "Origin" to origin,
            "Referer" to referer
        )

        val challengeResp = runCatching {
            app.post(
                url = "$origin/api/videos/access/challenge",
                headers = headers,
                referer = referer,
                requestBody = emptyBody,
                timeout = 15L
            )
        }.getOrNull() ?: return null

        if (challengeResp.code !in 200..299) {
            Log.d("LKXR", "Attest challenge failed: code=${challengeResp.code} origin=$origin")
            return null
        }
        val challengeJson = runCatching { JSONObject(challengeResp.text) }.getOrNull() ?: return null
        val challengeId = challengeJson.optString("challenge_id")
        val nonce = challengeJson.optString("nonce")
        if (challengeId.isBlank() || nonce.isBlank()) return null

        val keyPair = runCatching {
            KeyPairGenerator.getInstance("EC").apply {
                initialize(ECGenParameterSpec("secp256r1"))
            }.generateKeyPair()
        }.getOrNull() ?: return null

        val pubKey = keyPair.public as? ECPublicKey ?: return null
        val xB64 = ByseCrypto.encodeBase64Url(toFixed32Bytes(pubKey.w.affineX.toByteArray()))
        val yB64 = ByseCrypto.encodeBase64Url(toFixed32Bytes(pubKey.w.affineY.toByteArray()))

        val derSig = Signature.getInstance("SHA256withECDSA").apply {
            initSign(keyPair.private)
            update(nonce.toByteArray(Charsets.UTF_8))
        }.sign()

        val rawSig = derToP1363(derSig) ?: return null
        val sigB64 = ByseCrypto.encodeBase64Url(rawSig)

        val envJson = JSONObject()
            .put("wd", "false")
            .put("gl", 0)
            .put("pt", 0)
            .put("pf", "Win32")
            .put("ow", 1920)
            .put("oh", 1080)
            .put("av", true)
            .put("sc", true)
            .put("rl", BYSE_RL)
            .put("rs", computeByseRs(nonce))

        val clientJson = JSONObject()
            .put("user_agent", USER_AGENT)
            .put("languages", JSONArray(listOf("id-ID", "id", "en-US")))
            .put("timezone", "Asia/Jakarta")
            .put("hardware_concurrency", 8)
            .put("device_memory", 8)
            .put("touch_points", 0)
            .put("pixel_ratio", 1)
            .put("screen_width", 1920)
            .put("screen_height", 1080)
            .put("color_depth", 24)
            .put("platform", "Win32")
            .put("environment", envJson)

        val jwkJson = JSONObject()
            .put("kty", "EC")
            .put("crv", "P-256")
            .put("x", xB64)
            .put("y", yB64)

        val attestBody = JSONObject()
            .put("purpose", "watch")
            .put("viewer_id", "")
            .put("device_id", "")
            .put("challenge_id", challengeId)
            .put("nonce", nonce)
            .put("signature", sigB64)
            .put("public_key", jwkJson)
            .put("client", clientJson)
            .put("storage", JSONObject())
            .put("attributes", JSONObject().put("entropy", "medium"))

        val attestResp = runCatching {
            app.post(
                url = "$origin/api/videos/access/attest",
                headers = headers,
                referer = referer,
                cookies = challengeResp.cookies,
                requestBody = attestBody.toString().toRequestBody(jsonMediaType),
                timeout = 15L
            )
        }.getOrNull() ?: return null

        if (attestResp.code !in 200..299) {
            Log.d("LKXR", "Attest verify failed: code=${attestResp.code} origin=$origin body=${attestResp.text.take(200)}")
            return null
        }
        val attestJson = runCatching { JSONObject(attestResp.text) }.getOrNull() ?: return null
        val token = attestJson.optString("token")
        if (token.isBlank()) return null

        val viewerId = attestJson.optString("viewer_id")
        val deviceId = attestJson.optString("device_id")
        val confidence = attestJson.optDouble("confidence", 0.5)

        val mergedCookies = LinkedHashMap<String, String>().apply {
            putAll(challengeResp.cookies)
            putAll(attestResp.cookies)
            if (viewerId.isNotBlank() && !containsKey("byse_viewer_id")) {
                put("byse_viewer_id", viewerId)
            }
            if (deviceId.isNotBlank() && !containsKey("byse_device_id")) {
                put("byse_device_id", deviceId)
            }
        }

        return ByseAttestation(
            token = token,
            viewerId = viewerId,
            deviceId = deviceId,
            confidence = confidence,
            cookies = mergedCookies,
            expiresAtMs = System.currentTimeMillis() + 300_000L
        )
    }

    private fun toFixed32Bytes(src: ByteArray): ByteArray {
        val out = ByteArray(32)
        val srcPos = if (src.size > 32) src.size - 32 else 0
        val len = minOf(src.size, 32)
        System.arraycopy(src, srcPos, out, 32 - len, len)
        return out
    }

    private fun derToP1363(der: ByteArray): ByteArray? {
        if (der.size < 8 || der[0].toInt() != 0x30) return null
        val lenByte = der[1].toInt()
        val offset = if ((lenByte and 0x80) != 0) 2 + (lenByte and 0x7F) else 2
        if (offset + 2 >= der.size || der[offset].toInt() != 0x02) return null

        val rLen = der[offset + 1].toInt() and 0xFF
        val rEnd = offset + 2 + rLen
        if (rEnd + 2 > der.size || der[rEnd].toInt() != 0x02) return null

        val sLen = der[rEnd + 1].toInt() and 0xFF
        val sEnd = rEnd + 2 + sLen
        if (sEnd > der.size) return null

        val out = ByteArray(64)
        val rCopy = minOf(rLen, 32)
        System.arraycopy(der, rEnd - rCopy, out, 32 - rCopy, rCopy)
        val sCopy = minOf(sLen, 32)
        System.arraycopy(der, sEnd - sCopy, out, 64 - sCopy, sCopy)
        return out
    }
}

// ============================================================================
// 2. EXTRACTOR CLASSES
// ============================================================================

abstract class ByseExtractor : ExtractorApi() {
    override val requiresReferer: Boolean = true

    private fun fingerprintJson(att: ByseAttestation): JSONObject =
        JSONObject()
            .put("token", att.token)
            .put("viewer_id", att.viewerId)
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
                    "User-Agent" to USER_AGENT,
                    "Referer" to initReferer,
                    "Origin" to initOrigin
                ),
                timeout = 15L
            )
        }.getOrNull() ?: return

        val finalUrl = pageResp.url
        val html = cleanEscaped(pageResp.text)

        // Jalur cepat: var urlPlay = "...m3u8..."
        val directM3u8 = Regex("""var\s+urlPlay\s*=\s*['"]([^'"]+\.m3u8[^'"]*)['"]""")
            .find(html)?.groupValues?.getOrNull(1)?.let(::cleanEscaped)
        if (!directM3u8.isNullOrBlank()) {
            val normalized = normalizeUrl(directM3u8, finalUrl)
            val chosen = selectWorkingStreamUrl(listOf(normalized), finalUrl) ?: normalized
            emitExtractorLink(
                sourceName = name,
                rawUrl = chosen,
                referer = finalUrl,
                callback = callback
            )
            return
        }

        val videoId = finalUrl
            .substringAfter("/e/")
            .substringAfter("/t/")
            .substringAfterLast("/")
            .substringBefore("?")
            .substringBefore("&")
            .trim()
        if (videoId.isBlank()) return

        val baseOrigin = runCatching {
            val uri = URI(finalUrl)
            "${uri.scheme}://${uri.authority}"
        }.getOrNull() ?: return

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
        ): NiceResponse? = runCatching {
            val reqHeaders = mapOf(
                "User-Agent" to USER_AGENT,
                "Accept" to "*/*",
                "Accept-Language" to "id-ID,id;q=0.9,en-US;q=0.8,en;q=0.7",
                "Origin" to baseOrigin,
                "Referer" to finalUrl,
                "X-Embed-Origin" to embedOrigin,
                "X-Embed-Referer" to embedReferer
            ) + extraHeaders
            app.post(
                url = endpoint,
                headers = reqHeaders,
                referer = finalUrl,
                cookies = att.cookies,
                requestBody = body.toString().toRequestBody(jsonType),
                timeout = 15L
            )
        }.getOrNull()

        var att = ByseAttestationManager.getOrCreate(baseOrigin, finalUrl) ?: run {
            Log.d("LKXR", "Byse[$name]: attestation null for $baseOrigin")
            return
        }
        var captchaResp = postApi(captchaUrl, JSONObject().put("fingerprint", fingerprintJson(att)), att)
            ?: return

        // Fallback domain ditolak
        if (captchaResp.code == 403 &&
            captchaResp.text.contains("embedding from this domain", ignoreCase = true) &&
            embedOrigin != "videonode.de"
        ) {
            embedOrigin = "videonode.de"
            embedReferer = "https://videonode.de/"
            captchaResp = postApi(captchaUrl, JSONObject().put("fingerprint", fingerprintJson(att)), att)
                ?: return
        }

        // Fallback sesi attestation kedaluwarsa
        if (captchaResp.code == 401 || captchaResp.code == 403) {
            ByseAttestationManager.invalidate(baseOrigin)
            att = ByseAttestationManager.getOrCreate(baseOrigin, finalUrl, forceRefresh = true) ?: return
            captchaResp = postApi(captchaUrl, JSONObject().put("fingerprint", fingerprintJson(att)), att)
                ?: return
        }

        if (captchaResp.code !in 200..299) {
            Log.d("LKXR", "Byse[$name]: captcha failed code=${captchaResp.code} url=$finalUrl")
            return
        }
        val captchaJson = runCatching { JSONObject(captchaResp.text) }.getOrNull() ?: return
        val powNonce = captchaJson.optString("pow_nonce")
        val powDifficulty = captchaJson.optInt("pow_difficulty", 0)
        val powToken = captchaJson.optString("pow_token")
        if (powNonce.isBlank() || powDifficulty <= 0 || powToken.isBlank()) return

        val solution = ByseCrypto.solvePow(powNonce, powDifficulty) ?: run {
            Log.d("LKXR", "Byse[$name]: PoW timeout diff=$powDifficulty")
            return
        }
        val verifyBody = JSONObject()
            .put("pow_token", powToken)
            .put("solution", solution)
            .put("fingerprint", fingerprintJson(att))

        val verifyResp = postApi(verifyUrl, verifyBody, att) ?: return
        if (verifyResp.code !in 200..299) {
            Log.d("LKXR", "Byse[$name]: verify failed code=${verifyResp.code}")
            return
        }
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

        if (playbackResp.code !in 200..299) {
            Log.d("LKXR", "Byse[$name]: playback failed code=${playbackResp.code}")
            return
        }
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

        // Subtitle
        decryptedJson.optJSONArray("tracks")?.let { tracks ->
            for (i in 0 until tracks.length()) {
                val track = tracks.optJSONObject(i) ?: continue
                val subUrl = track.optString("url")
                if (subUrl.isBlank()) continue
                val label = track.optString("title")
                    .ifBlank { track.optString("language") }
                    .ifBlank { "Subtitle" }
                subtitleCallback(newSubtitleFile(label, normalizeUrl(subUrl, finalUrl)))
            }
        }

        // Video sources (petakan semua resolusi dari sources + uhd)
        val emittedUrls = LinkedHashSet<String>()
        val sourceObjects = buildList {
            decryptedJson.optJSONArray("sources")?.let { arr ->
                for (i in 0 until arr.length()) {
                    arr.optJSONObject(i)?.let(::add)
                }
            }
            decryptedJson.optJSONArray("uhd")?.let { arr ->
                for (i in 0 until arr.length()) {
                    val obj = arr.optJSONObject(i) ?: continue
                    val codecs = obj.optString("codecs")
                    if (!codecs.contains("av01", ignoreCase = true)) {
                        add(obj)
                    }
                }
            }
        }
        if (sourceObjects.isEmpty()) return
        Log.d("LKXR", "Byse[$name] sourceObjects(${sourceObjects.size}): ${sourceObjects.map { "${it.optString("label")}/${it.optString("quality")}/${it.optInt("height", 0)}" }}")

        for (srcObj in sourceObjects) {
            val candidates = listOf("url", "backup_url", "spare_url")
                .mapNotNull { srcObj.optString(it).takeIf(String::isNotBlank) }
                .map { normalizeUrl(it, playbackUrl) }
                .distinct()
            if (candidates.isEmpty()) continue

            val chosenUrl = selectWorkingStreamUrl(candidates, finalUrl) ?: continue
            if (!emittedUrls.add(chosenUrl)) continue

            val fallbackQuality = resolveQualityFromMeta(
                height = srcObj.optInt("height", 0),
                label = srcObj.optString("label"),
                quality = srcObj.optString("quality"),
                url = chosenUrl
            )
            emitExtractorLink(
                sourceName = name,
                rawUrl = chosenUrl,
                referer = finalUrl,
                callback = callback,
                qualityOverride = fallbackQuality,
                displayNameOverride = name
            )
        }
    }
}

open class CastExtractor : ByseExtractor() {
    override val name: String = "CAST"
    override val mainUrl: String = "https://mfw09.org"
}

class TurbovidhlsExtractor : ByseExtractor() {
    override val name: String = "TURBOVIP"
    override val mainUrl: String = "https://turbovidhls.com"
}

class EmturbovidExtractor : ByseExtractor() {
    override val name: String = "TURBOVIP"
    override val mainUrl: String = "https://emturbovid.com"
}

class F16Extractor : ByseExtractor() {
    override val name: String = "F16"
    override val mainUrl: String = "https://f16px.com"
}

class Gn1r5nExtractor : ByseExtractor() {
    override val name: String = "Gn1r5n"
    override val mainUrl: String = "https://gn1r5n.org"
}

class Ntwwju5fbExtractor : ByseExtractor() {
    override val name: String = "Ntwwju5fb"
    override val mainUrl: String = "https://ntwwju5fb.org"
}

class AbyssplayerExtractor : ExtractorApi() {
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
            app.get(url, headers = buildHeaders(ref), referer = ref, timeout = 15L).text
        }.getOrNull() ?: return

        val datasB64 = html.substringAfter("const datas = \"", "").substringBefore("\"")
        if (datasB64.isBlank()) return

        val decodedBytes = Base64.decode(datasB64, Base64.DEFAULT)
        val datasJson = runCatching {
            JSONObject(String(decodedBytes, StandardCharsets.ISO_8859_1))
        }.getOrNull() ?: return

        val userId = datasJson.optString("user_id")
        val slug = datasJson.optString("slug")
        val md5Id = datasJson.optString("md5_id")
        val mediaEnc = datasJson.optString("media")
        if (userId.isBlank() || slug.isBlank() || md5Id.isBlank() || mediaEnc.isBlank()) return

        val key1 = md5Hex("$userId:$slug:$md5Id".toByteArray(StandardCharsets.UTF_8))
            .toByteArray(StandardCharsets.UTF_8)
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
        val allSources = (0 until sourcesArr.length()).map { sourcesArr.getJSONObject(it) }
        Log.d("LKXR", "HYDRAX allSources(${allSources.size}): ${allSources.map { "${it.optString("label")}/${it.optString("codec")}" }}")
        val validSources = allSources.sortedWith(
            compareByDescending<JSONObject> {
                resolveQualityFromMeta(label = it.optString("label"), quality = it.optString("quality"))
            }.thenBy {
                if (it.optString("codec").equals("av1", ignoreCase = true)) 1 else 0
            }
        )
        if (validSources.isEmpty()) return

        val emittedUrls = LinkedHashSet<String>()
        for (src in validSources) {
            val resId = src.optString("res_id")
            val size = src.optString("size")
            val sub = src.optString("sub")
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
            if (!emittedUrls.add(finalUrl)) continue

            val resolvedQuality = resolveQualityFromMeta(
                label = src.optString("label"),
                quality = src.optString("quality")
            )
            callback(
                newExtractorLink(name, name, finalUrl, ExtractorLinkType.VIDEO) {
                    this.referer = url
                    this.quality = resolvedQuality
                    this.headers = mapOf(
                        "User-Agent" to USER_AGENT,
                        "Referer" to url
                    )
                }
            )
        }
    }

    private fun md5Hex(bytes: ByteArray): String =
        MessageDigest.getInstance("MD5").digest(bytes)
            .joinToString("") { "%02x".format(it) }

    private fun encodeBase64NoWrapNoPad(bytes: ByteArray): String =
        Base64.encodeToString(bytes, Base64.NO_WRAP).replace("=", "")
}

class VideonodeExtractor : ExtractorApi() {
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

        if (id.isBlank()) {
            id = cleanUrl.substringAfter("id=", "").substringBefore("&").substringBefore("?").trim()
        }
        if (host.isBlank()) {
            host = cleanUrl.substringAfter("host=", "").substringBefore("&").substringBefore("?").trim()
        }
        if (host.isBlank()) host = "p2p"
        if (id.isBlank()) return

        val apiRespText = runCatching {
            app.post(
                url = "$mainUrl/api.php",
                headers = mapOf(
                    "User-Agent" to USER_AGENT,
                    "Referer" to cleanUrl,
                    "Origin" to mainUrl,
                    "Content-Type" to "application/x-www-form-urlencoded",
                    "X-Requested-With" to "XMLHttpRequest"
                ),
                referer = cleanUrl,
                data = mapOf("host" to host, "id" to id),
                timeout = 15L
            ).text.let(::cleanEscaped)
        }.getOrNull().orEmpty()

        val embedUrl = runCatching { JSONObject(apiRespText).optString("embedUrl") }.getOrNull().orEmpty()
        Log.d("LKXR", "Videonode host=$host id=$id -> embedUrl=$embedUrl")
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

        // Jalur 1: /verify/<slug>
        if (slug.isNotBlank() && !slug.contains(".")) {
            val verifyText = runCatching {
                app.get(
                    url = "$mainUrl/verify/$slug",
                    headers = mapOf(
                        "User-Agent" to USER_AGENT,
                        "Referer" to cleanUrl,
                        "X-Requested-With" to "XMLHttpRequest"
                    ),
                    timeout = 15L
                ).text
            }.getOrNull().orEmpty()

            val verifyJson = runCatching { JSONObject(verifyText) }.getOrNull()
            val fileUrl = verifyJson?.optString("fileUrl").orEmpty()
            if (fileUrl.isNotBlank()) {
                val ref = "$mainUrl/"
                val metaQuality = resolveQualityFromMeta(
                    height = verifyJson?.optInt("height", 0) ?: 0,
                    label = verifyJson?.optString("label"),
                    quality = verifyJson?.optString("quality"),
                    url = fileUrl
                ).takeIf { it != Qualities.Unknown.value }
                    ?: if (fileUrl.contains("playcdn.de", ignoreCase = true)) Qualities.P480.value else Qualities.Unknown.value
                emitExtractorLink(
                    sourceName = name,
                    rawUrl = fileUrl,
                    referer = ref,
                    callback = callback,
                    qualityOverride = metaQuality,
                    headersOverride = mapOf(
                        "User-Agent" to USER_AGENT,
                        "Referer" to ref
                    )
                )
                return
            }
        }

        // Jalur 2: Non-P2P -> iframe bersarang
        if (!url.contains("iframe/p2p/") && !url.contains("iframe3/p2p/") && !url.contains("id=")) {
            val ref = referer ?: mainUrl
            val html = runCatching {
                app.get(url, headers = buildHeaders(ref), referer = ref, timeout = 15L).text.let(::cleanEscaped)
            }.getOrNull().orEmpty()

            val iframeUrl = Jsoup.parse(html).selectFirst("iframe[src]")?.attr("src")
                ?.let(::cleanEscaped)?.let { normalizeUrl(it, url) }
            if (!iframeUrl.isNullOrBlank()) {
                runCatching {
                    val internal = resolveInternalExtractor(iframeUrl)
                    if (internal != null) {
                        internal.getUrl(iframeUrl, url, subtitleCallback, callback)
                    } else {
                        loadExtractor(iframeUrl, url, subtitleCallback, callback)
                    }
                }
            }
            return
        }

        // Jalur 3: HTML fallback + /api2.php
        super.getUrl(url, referer, subtitleCallback, callback)

        var videoId = url.substringAfter("id=", "").substringBefore("&").substringBefore("?").trim()
        if (videoId.isBlank() && (url.contains("iframe/p2p/") || url.contains("iframe3/p2p/"))) {
            videoId = if (url.contains("iframe3/p2p/")) {
                url.substringAfter("iframe3/p2p/")
            } else {
                url.substringAfter("iframe/p2p/")
            }.substringBefore("&").substringBefore("?").trim()
        }
        if (videoId.isBlank()) return

        val apiHost = if (url.contains("hownetwork.xyz")) "https://cloud.hownetwork.xyz" else "https://playcdn.de"
        val apiUrl = "$apiHost/api2.php?id=$videoId"
        val apiText = runCatching {
            app.post(
                url = apiUrl,
                headers = buildHeaders(url) + ("X-Requested-With" to "XMLHttpRequest"),
                referer = url,
                data = mapOf(
                    "r" to (referer ?: "https://videonode.de/"),
                    "d" to URI(apiHost).host
                ),
                timeout = 15L
            ).text.let(::cleanEscaped)
        }.getOrNull().orEmpty()

        extractJsonVideoUrl(apiText)?.let { link ->
            emitExtractorLink(name, normalizeUrl(link, apiUrl), apiHost, callback)
        }
        extractPlayableUrls(apiText).forEach { link ->
            emitExtractorLink(name, normalizeUrl(link, apiUrl), apiHost, callback)
        }
    }
}

class PlayerIframeExtractor : P2PExtractor() {
    override val name: String = "P2P"
    override val mainUrl: String = "https://playeriframe.sbs"
}

class Jeniusplay : LayarKacaHtmlExtractor() {
    override val name: String = "Jeniusplay"
    override val mainUrl: String = "https://jeniusplay.com"

    override suspend fun getUrl(
        url: String,
        referer: String?,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ) {
        super.getUrl(url, referer, subtitleCallback, callback)
        val cleanUrl = url.replace(" ", "%20")
        val hash = cleanUrl.substringAfter("data=", cleanUrl.substringAfterLast("/"))
            .substringBefore("&")
            .substringBefore("?")
            .trim()
        if (hash.isBlank()) return

        val endpoints = listOf(
            "$mainUrl/player/ajax.php?data=$hash&do=getVideo",
            "$mainUrl/player/index.php?data=$hash&do=getVideo"
        )
        for (endpoint in endpoints) {
            val text = runCatching {
                app.post(
                    url = endpoint,
                    headers = buildHeaders(cleanUrl) + ("X-Requested-With" to "XMLHttpRequest"),
                    referer = cleanUrl,
                    data = mapOf("hash" to hash, "r" to (referer ?: "")),
                    timeout = 15L
                ).text.let(::cleanEscaped)
            }.getOrNull().orEmpty()
            if (text.isBlank()) continue

            extractJsonVideoUrl(text)?.let { link ->
                emitExtractorLink(name, normalizeUrl(link, endpoint), cleanUrl, callback)
            }
            extractPlayableUrls(text).forEach { link ->
                emitExtractorLink(name, normalizeUrl(link, endpoint), cleanUrl, callback)
            }
        }
    }
}

class Majorplay : LayarKacaHtmlExtractor() {
    override val name: String = "Majorplay"
    override val mainUrl: String = "https://majorplay.net"
}

class E2eMajorplay : LayarKacaHtmlExtractor() {
    override val name: String = "Majorplay E2E"
    override val mainUrl: String = "https://e2e.majorplay.net"
}

class M3u8Majorplay : LayarKacaHtmlExtractor() {
    override val name: String = "Majorplay M3U8"
    override val mainUrl: String = "https://m3u8.majorplay.net"
}

abstract class LayarKacaHtmlExtractor : ExtractorApi() {
    override val requiresReferer: Boolean = true

    override suspend fun getUrl(
        url: String,
        referer: String?,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ) {
        val cleanUrl = url.replace(" ", "%20")
        val defaultRef = runCatching { "https://${URI(cleanUrl).host}" }
            .getOrElse { mainUrl.ifBlank { cleanUrl } }
        val ref = referer ?: defaultRef

        val resp = runCatching {
            app.get(cleanUrl, headers = buildHeaders(ref), referer = ref, timeout = 20L)
        }.getOrNull() ?: return

        val text = cleanEscaped(resp.text)
        if (text.trimStart().startsWith("#EXTM3U")) {
            emitExtractorLink(name, cleanUrl, ref, callback)
            return
        }

        val directLinks = LinkedHashSet<String>()
        val embedLinks = LinkedHashSet<String>()

        resp.document.select(
            "meta[property=og:video], meta[property=og:video:url], meta[property=og:video:secure_url], " +
                "meta[name=twitter:player], iframe[src], iframe[data-src], iframe[data-litespeed-src], " +
                "video[src], video[data-src], video source[src], source[src], embed[src], object[data], " +
                "a[href], [data-src], [data-file], [data-video], [data-url], [data-embed]"
        ).forEach { el ->
            val raw = sequenceOf(
                "content", "data-file", "data-video", "data-url", "data-embed",
                "data-litespeed-src", "data-src", "data", "src", "href"
            ).map { el.attr(it).trim() }.firstOrNull { it.isNotBlank() }.orEmpty()
            addCandidate(raw, cleanUrl, directLinks, embedLinks)
        }

        extractPlayableUrls(text).forEach { addCandidate(it, cleanUrl, directLinks, embedLinks) }

        val unpacked = runCatching {
            getPacked(text)?.takeIf { it.isNotEmpty() }?.let { getAndUnpack(text) }
        }.getOrNull()
        if (!unpacked.isNullOrBlank()) {
            extractPlayableUrls(cleanEscaped(unpacked)).forEach {
                addCandidate(it, cleanUrl, directLinks, embedLinks)
            }
        }

        extractSubtitles(text, cleanUrl).forEach(subtitleCallback)
        directLinks.distinct().forEach { emitExtractorLink(name, it, cleanUrl, callback) }
        if (directLinks.isNotEmpty()) return

        // Fallback nested embeds (max 6)
        embedLinks.filter { it != cleanUrl && !isJunkLink(it) }.distinct().take(6).forEach { nested ->
            val nestedText = runCatching {
                app.get(nested, headers = buildHeaders(cleanUrl), referer = cleanUrl, timeout = 15L)
                    .text.let(::cleanEscaped)
            }.getOrNull().orEmpty()

            extractPlayableUrls(nestedText).forEach { raw ->
                val link = normalizeUrl(raw, nested).replace(".txt", ".m3u8")
                if (isDirectVideoUrl(link)) emitExtractorLink(name, link, nested, callback)
            }

            val nestedUnpacked = runCatching {
                getPacked(nestedText)?.takeIf { it.isNotEmpty() }?.let { getAndUnpack(nestedText) }
            }.getOrNull()
            if (!nestedUnpacked.isNullOrBlank()) {
                extractPlayableUrls(cleanEscaped(nestedUnpacked)).forEach { raw ->
                    val link = normalizeUrl(raw, nested).replace(".txt", ".m3u8")
                    if (isDirectVideoUrl(link)) emitExtractorLink(name, link, nested, callback)
                }
            }

            extractSubtitles(nestedText, nested).forEach(subtitleCallback)
        }
    }
}

// ============================================================================
// 3. SHARED EXTRACTOR UTILITIES
// ============================================================================

internal fun buildHeaders(referer: String): Map<String, String> = mapOf(
    "User-Agent" to USER_AGENT,
    "Accept" to "*/*",
    "Referer" to referer,
    "Origin" to extractOrigin(referer)
)

internal fun extractOrigin(url: String): String =
    runCatching {
        val uri = URI(url)
        "${uri.scheme}://${uri.host}"
    }.getOrDefault("")

internal fun cleanEscaped(text: String): String =
    text.replace("\\/", "/").replace("\\u0026", "&").replace("&amp;", "&").trim()

internal fun normalizeUrl(raw: String, baseUrl: String): String {
    val clean = cleanEscaped(raw).trim()
    if (clean.isBlank()) return ""
    if (clean.startsWith("http", ignoreCase = true)) return clean
    if (clean.startsWith("//")) return "https:$clean"
    if (clean.startsWith("/")) return extractOrigin(baseUrl) + clean
    return runCatching { URI(baseUrl).resolve(clean).toString() }
        .getOrElse { "${extractOrigin(baseUrl)}/${clean.trimStart('/')}" }
}

internal fun isDirectVideoUrl(url: String): Boolean =
    url.contains(".m3u8", ignoreCase = true) ||
        url.contains(".mp4", ignoreCase = true) ||
        url.contains(".webm", ignoreCase = true)

internal fun isJunkLink(url: String): Boolean {
    val lower = url.lowercase(Locale.ROOT)
    return lower.isBlank() || listOf(
        "facebook.com", "twitter.com", "telegram", "whatsapp", "mailto:", "trailer",
        "youtube.com", "youtu.be", "googletagmanager", "cloudflareinsights", "recaptcha",
        "doubleclick", "googlesyndication", "/ads/", "banner", "tracking", "analytics"
    ).any { lower.contains(it) }
}

internal fun isKnownEmbedHost(url: String): Boolean {
    val lower = url.lowercase(Locale.ROOT)
    return listOf(
        "emturbovid", "hownetwork", "playeriframe", "cloud.", "p2p", "f16", "jeniusplay",
        "majorplay", "e2e.majorplay", "m3u8.majorplay", "streamwish", "filemoon", "dood",
        "streamtape", "vidhide", "voe", "mixdrop", "hglink", "videonode", "playcdn",
        "gn1r5n", "mfw09", "ntwwju5fb", "abyssplayer", "abyss.to"
    ).any { lower.contains(it) }
}

internal fun addCandidate(
    raw: String,
    baseUrl: String,
    directLinks: MutableSet<String>,
    embedLinks: MutableSet<String>
) {
    if (raw.isBlank()) return
    val url = normalizeUrl(cleanEscaped(raw), baseUrl).replace(".txt", ".m3u8").trim()
    if (url.isBlank() || isJunkLink(url)) return
    when {
        isDirectVideoUrl(url) -> directLinks.add(url)
        url.startsWith("http", ignoreCase = true) && (
            isKnownEmbedHost(url) ||
                url.contains("embed", ignoreCase = true) ||
                url.contains("player", ignoreCase = true) ||
                url.contains("stream", ignoreCase = true)
            ) -> embedLinks.add(url)
    }
}

internal fun extractPlayableUrls(text: String): List<String> {
    val clean = cleanEscaped(text)
    val result = LinkedHashSet<String>()

    Regex("""https?://[^"'\\\s<>]+?\.(?:m3u8|mp4|webm|txt)(?:\?[^"'\\\s<>]*)?""", RegexOption.IGNORE_CASE)
        .findAll(clean).map { cleanEscaped(it.value).replace(".txt", ".m3u8") }
        .filterNot(::isJunkLink).forEach(result::add)

    Regex("""//[^"'\\\s<>]+?\.(?:m3u8|mp4|webm|txt)(?:\?[^"'\\\s<>]*)?""", RegexOption.IGNORE_CASE)
        .findAll(clean).map { "https:${cleanEscaped(it.value).replace(".txt", ".m3u8")}" }
        .filterNot(::isJunkLink).forEach(result::add)

    Regex(
        """https?%3A%2F%2F[^"'\\\s<>]+?(?:\.m3u8|\.mp4|\.webm|\.txt|emturbovid|hownetwork|f16|jeniusplay|majorplay|streamwish|filemoon|dood|streamtape|vidhide|voe|mixdrop|videonode|playcdn)[^"'\\\s<>]*""",
        RegexOption.IGNORE_CASE
    ).findAll(clean)
        .map { runCatching { URLDecoder.decode(it.value, "UTF-8") }.getOrDefault(it.value) }
        .map { cleanEscaped(it).replace(".txt", ".m3u8") }
        .filterNot(::isJunkLink).forEach(result::add)

    Regex(
        """(?:file|src|source|url|videoSource|videoUrl|video_url|playUrl|play_url|hls|hlsUrl|hls_url|stream|streamUrl|stream_url|embedUrl|embed_url)\s*[:=]\s*["']([^"']+)["']""",
        RegexOption.IGNORE_CASE
    ).findAll(clean)
        .mapNotNull { it.groupValues.getOrNull(1) }
        .map { cleanEscaped(it).replace(".txt", ".m3u8") }
        .filter {
            isDirectVideoUrl(it) || isKnownEmbedHost(it) ||
                it.contains("embed", ignoreCase = true) || it.contains("player", ignoreCase = true)
        }
        .filterNot(::isJunkLink).forEach(result::add)

    return result.toList()
}

internal suspend fun extractSubtitles(text: String, baseUrl: String): List<SubtitleFile> {
    val clean = cleanEscaped(text)
    val list = ArrayList<SubtitleFile>()

    Regex(
        """"(?:label|lang|language)"\s*:\s*"([^"]+)"[^}]*?"(?:file|url|path)"\s*:\s*"([^"]+\.(?:vtt|srt|ass)[^"]*)"""",
        RegexOption.IGNORE_CASE
    ).findAll(clean).forEach { match ->
        val lang = match.groupValues[1].ifBlank { "Subtitle" }
        val url = normalizeUrl(match.groupValues[2], baseUrl)
        list.add(newSubtitleFile(lang, url))
    }

    Regex("""https?://[^"'\\\s<>]+?\.(?:vtt|srt|ass)(?:\?[^"'\\\s<>]*)?""", RegexOption.IGNORE_CASE)
        .findAll(clean).forEach { match ->
            list.add(newSubtitleFile("Subtitle", cleanEscaped(match.value)))
        }

    return list.distinctBy { it.url }
}

internal fun extractJsonVideoUrl(text: String): String? = runCatching {
    val json = JSONObject(text)
    listOf("file", "link", "videoSource", "securedLink", "url", "src")
        .map { json.optString(it) }
        .firstOrNull { it.isNotBlank() }
}.getOrNull()

internal suspend fun selectWorkingStreamUrl(candidates: List<String>, referer: String): String? {
    val distinct = candidates.filter { it.isNotBlank() }.distinct()
    if (distinct.isEmpty()) return null

    for (candidate in distinct) {
        if (!candidate.contains(".m3u8", ignoreCase = true)) return candidate
        val resp = runCatching {
            app.get(candidate, headers = buildHeaders(referer), timeout = 10L)
        }.getOrNull() ?: continue

        if (resp.code in 200..299 && resp.text.contains("#EXTM3U", ignoreCase = true)) {
            return candidate
        }
    }
    return distinct.firstOrNull()
}

internal fun resolveQualityFromResolution(width: Int = 0, height: Int = 0): Int = when {
    width >= 3800 || height >= 2000 -> Qualities.P2160.value
    width >= 2500 || height >= 1300 -> Qualities.P1440.value
    width >= 1800 || height >= 900 -> Qualities.P1080.value
    width >= 1200 || height >= 600 -> Qualities.P720.value
    width >= 900 || height >= 420 -> Qualities.P480.value
    width > 0 || height > 0 -> Qualities.P360.value
    else -> Qualities.Unknown.value
}

internal fun resolveQualityFromMeta(
    width: Int = 0,
    height: Int = 0,
    label: String? = null,
    quality: String? = null,
    url: String? = null
): Int {
    val fromRes = resolveQualityFromResolution(width, height)
    if (fromRes != Qualities.Unknown.value) return fromRes

    for (raw in listOfNotNull(label, quality, url)) {
        val text = raw.trim()
        if (text.isBlank()) continue
        val parsed = getQualityFromName(text)
        if (parsed != Qualities.Unknown.value) return parsed
        when {
            text.contains("2160", true) || text.contains("4k", true) || text.contains("uhd", true) -> return Qualities.P2160.value
            text.contains("1440", true) || text.contains("2k", true) -> return Qualities.P1440.value
            text.contains("1080", true) || text.contains("fhd", true) || text.contains("full hd", true) -> return Qualities.P1080.value
            text.contains("720", true) || text.equals("hd", true) -> return Qualities.P720.value
            text.contains("480", true) || text.equals("sd", true) -> return Qualities.P480.value
            text.contains("360", true) || text.equals("ld", true) -> return Qualities.P360.value
        }
    }
    return Qualities.Unknown.value
}

internal suspend fun emitExtractorLink(
    sourceName: String,
    rawUrl: String,
    referer: String,
    callback: (ExtractorLink) -> Unit,
    qualityOverride: Int? = null,
    displayNameOverride: String? = null,
    headersOverride: Map<String, String>? = null
) {
    val url = cleanEscaped(rawUrl).replace(".txt", ".m3u8")
    if (isJunkLink(url)) return

    val normalizedSource = when {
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
        else -> sourceName
    }

    val resolvedQuality = qualityOverride?.takeIf { it != Qualities.Unknown.value }
        ?: resolveQualityFromMeta(url = url)

    val displayName = displayNameOverride ?: normalizedSource
    val reqHeaders = headersOverride ?: buildHeaders(referer)
    val type = if (url.contains(".m3u8", ignoreCase = true)) {
        ExtractorLinkType.M3U8
    } else {
        ExtractorLinkType.VIDEO
    }

    if (type == ExtractorLinkType.M3U8) {
        val playlistResp = runCatching {
            app.get(url, headers = reqHeaders, referer = referer, timeout = 12L)
        }.getOrNull()

        if (playlistResp != null && playlistResp.code in 200..299 &&
            playlistResp.text.contains("#EXT-X-STREAM-INF", ignoreCase = true)
        ) {
            val hasSeparateAudio = playlistResp.text.contains("#EXT-X-MEDIA", ignoreCase = true) &&
                playlistResp.text.contains("TYPE=AUDIO", ignoreCase = true)
            val basePlaylistUrl = playlistResp.url.ifBlank { url }
            val lines = playlistResp.text.lines()
            val variants = mutableListOf<Pair<Int, String>>()
            val seenVariantUrls = LinkedHashSet<String>()
            var pendingQuality: Int? = null

            for (rawLine in lines) {
                val line = rawLine.trim()
                if (line.isBlank()) continue
                if (line.startsWith("#EXT-X-STREAM-INF", ignoreCase = true)) {
                    val resMatch = Regex("""RESOLUTION=(\d+)x(\d+)""", RegexOption.IGNORE_CASE).find(line)
                    val w = resMatch?.groupValues?.getOrNull(1)?.toIntOrNull() ?: 0
                    val h = resMatch?.groupValues?.getOrNull(2)?.toIntOrNull() ?: 0
                    val nameMatch = Regex("""NAME="([^"]+)"""", RegexOption.IGNORE_CASE).find(line)
                    pendingQuality = resolveQualityFromMeta(
                        width = w,
                        height = h,
                        label = nameMatch?.groupValues?.getOrNull(1)
                    ).takeIf { it != Qualities.Unknown.value } ?: resolvedQuality
                } else if (!line.startsWith("#") && pendingQuality != null) {
                    val variantUrl = normalizeUrl(line, basePlaylistUrl)
                    if (seenVariantUrls.add(variantUrl)) {
                        variants.add(pendingQuality to variantUrl)
                    }
                    pendingQuality = null
                }
            }

            if (variants.isNotEmpty()) {
                if (hasSeparateAudio) {
                    val distinctQualities = variants.map { it.first }.distinct().sortedDescending()
                    val baseMasterUrl = url.substringBefore("#")
                    Log.d("LKXR", "M3U8[$displayName] separate audio -> emit per-resolution master links=$distinctQualities")
                    distinctQualities.forEach { q ->
                        val taggedUrl = if (distinctQualities.size > 1) "$baseMasterUrl#lkxr_q=$q" else baseMasterUrl
                        callback(
                            newExtractorLink(normalizedSource, displayName, taggedUrl, ExtractorLinkType.M3U8) {
                                this.referer = referer
                                this.quality = q
                                this.headers = reqHeaders
                            }
                        )
                    }
                    return
                }
                Log.d("LKXR", "M3U8[$displayName] variants=${variants.map { it.first }}")
                variants.sortedByDescending { it.first }.forEach { (q, variantUrl) ->
                    callback(
                        newExtractorLink(normalizedSource, displayName, variantUrl, ExtractorLinkType.M3U8) {
                            this.referer = referer
                            this.quality = q
                            this.headers = reqHeaders
                        }
                    )
                }
                return
            }
        }
    }

    callback(
        newExtractorLink(normalizedSource, displayName, url, type) {
            this.referer = referer
            this.quality = resolvedQuality
            this.headers = reqHeaders
        }
    )
}

internal fun resolveInternalExtractor(url: String): ExtractorApi? = when {
    url.contains("abyssplayer.com", true) || url.contains("abyss.to", true) -> AbyssplayerExtractor()
    url.contains("emturbovid.com", true) -> EmturbovidExtractor()
    url.contains("turbovidhls.com", true) -> TurbovidhlsExtractor()
    url.contains("f16px.com", true) -> F16Extractor()
    url.contains("gn1r5n.org", true) -> Gn1r5nExtractor()
    url.contains("mfw09.org", true) -> CastExtractor()
    url.contains("ntwwju5fb.org", true) -> Ntwwju5fbExtractor()
    url.contains("videonode.de", true) -> VideonodeExtractor()
    url.contains("playeriframe.sbs", true) -> PlayerIframeExtractor()
    url.contains("playcdn.de", true) -> P2PExtractor()
    else -> null
}
