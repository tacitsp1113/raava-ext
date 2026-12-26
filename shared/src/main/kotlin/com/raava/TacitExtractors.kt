package com.raava

import android.util.Base64
import com.lagradost.cloudstream3.SubtitleFile
import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.newSubtitleFile
import com.lagradost.cloudstream3.network.WebViewResolver
import com.lagradost.cloudstream3.plugins.Plugin
import com.lagradost.cloudstream3.utils.ExtractorApi
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.JsUnpacker
import com.lagradost.cloudstream3.utils.M3u8Helper
import com.lagradost.cloudstream3.utils.Qualities
import com.lagradost.cloudstream3.utils.fixUrl
import com.lagradost.cloudstream3.utils.newExtractorLink
import org.json.JSONObject
import org.jsoup.Jsoup
import java.net.URI
import java.security.MessageDigest
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

private const val TACIT_UA =
    "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/137.0.0.0 Safari/537.36"

/**
 * Extractor unificado de Vimeos (soporta reto form#playback + XVSPlaybackGuard + X-XVS-Playback).
 */
open class Vimeos : ExtractorApi() {
    override val name = "Vimeos"
    override val mainUrl = "https://vimeos.net"
    override val requiresReferer = true

    override suspend fun getUrl(
        url: String,
        referer: String?,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ) {
        val embedUrl = normalizeEmbedUrl(url)
        val origin = runCatching {
            val u = URI(embedUrl)
            "${u.scheme}://${u.authority}"
        }.getOrDefault(mainUrl)

        val getRes = app.get(
            embedUrl,
            headers = mapOf(
                "User-Agent" to TACIT_UA,
                "Referer" to (referer ?: "$origin/")
            )
        )
        var html = getRes.text

        // Superar reto automático <form id="playback">
        if (html.contains("id=\"playback\"", ignoreCase = true) || html.contains("id='playback'", ignoreCase = true)) {
            val doc = Jsoup.parse(html, embedUrl)
            val form = doc.selectFirst("form#playback")
            if (form != null) {
                val action = form.attr("action").ifBlank { embedUrl }
                val postUrl = runCatching { URI(embedUrl).resolve(action).toString() }.getOrDefault(embedUrl)
                val fields = form.select("input[name]").associate { it.attr("name") to it.attr("value") }
                if (fields.isNotEmpty()) {
                    val cookies = getRes.headers.values("set-cookie")
                        .joinToString("; ") { it.substringBefore(";").trim() }
                    val postHeaders = mutableMapOf(
                        "User-Agent" to TACIT_UA,
                        "Referer" to embedUrl,
                        "Origin" to origin
                    )
                    if (cookies.isNotBlank()) postHeaders["Cookie"] = cookies
                    val postRes = app.post(postUrl, data = fields, headers = postHeaders)
                    if (postRes.text.isNotBlank()) html = postRes.text
                }
            }
        }

        val packed = Regex("""eval\(function\(p,a,c,k,e,[dr]\)[\s\S]+?\.split\('\|'\)\)\)""")
            .find(html)?.value
        val unpacked = packed?.let { JsUnpacker(it).unpack() }.orEmpty()
        val corpus = if (unpacked.isNotBlank()) "$unpacked\n$html" else html

        val xvsCred = Regex("""XVSPlaybackGuard\.create\(\s*\{[^}]*"credential"\s*:\s*"([0-9a-f]{64})"""", RegexOption.IGNORE_CASE)
            .find(corpus)?.groupValues?.get(1)
        val xvsUrl = Regex("""XVSPlaybackGuard\.create\(\s*\{[^}]*"url"\s*:\s*"([^"]+\.m3u8[^"]*)"""", RegexOption.IGNORE_CASE)
            .find(corpus)?.groupValues?.get(1)?.replace("\\/", "/")

        val streamUrl = xvsUrl ?: (
            Regex("""sources:\s*\[\s*\{\s*file:\s*["']([^"']+\.m3u8[^"']*)["']""", RegexOption.IGNORE_CASE).find(corpus)?.groupValues?.get(1)
                ?: Regex("""file\s*:\s*["']([^"']+\.m3u8[^"']*)["']""", RegexOption.IGNORE_CASE).find(corpus)?.groupValues?.get(1)
                ?: Regex("""["'](https?://[^"'\s\\]+\.m3u8[^"'\s\\]*)["']""", RegexOption.IGNORE_CASE).find(corpus)?.groupValues?.get(1)
            )?.replace("\\/", "/")

        if (streamUrl.isNullOrBlank()) return

        Regex(""""(https?://[^"]+\.vtt)"""", RegexOption.IGNORE_CASE)
            .findAll(corpus)
            .map { it.groupValues[1].replace("\\/", "/") }
            .distinct()
            .forEach { subUrl ->
                val lang = subUrl.substringAfterLast("_").substringBeforeLast(".vtt").ifBlank { "spa" }
                subtitleCallback(newSubtitleFile(lang = lang, url = subUrl))
            }

        val outHeaders = mutableMapOf(
            "User-Agent" to TACIT_UA,
            "Referer" to "$origin/",
            "Origin" to origin
        )
        if (!xvsCred.isNullOrBlank()) {
            outHeaders["X-XVS-Playback"] = xvsCred
        }

        M3u8Helper.generateM3u8(
            name,
            fixUrl(streamUrl),
            "$origin/",
            headers = outHeaders
        ).forEach(callback)
    }

    private fun normalizeEmbedUrl(url: String): String {
        val clean = url.substringBefore("#").trim()
        return if (!clean.contains("/embed-") && Regex("""vimeos\.(?:net|zip)/""", RegexOption.IGNORE_CASE).containsMatchIn(clean)) {
            val id = clean.substringAfterLast("/")
            "$mainUrl/embed-$id"
        } else {
            clean
        }
    }
}

class VimeosExtractor : Vimeos()

/**
 * Extractor de Vidara (vidara.to/api/stream).
 */
class VidaraExtractor : ExtractorApi() {
    override val name = "Vidara"
    override val mainUrl = "https://vidara.to"
    override val requiresReferer = true

    override suspend fun getUrl(
        url: String,
        referer: String?,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ) {
        val clean = url.substringBefore("#").trim()
        val uri = runCatching { URI(clean) }.getOrNull() ?: return
        val origin = "${uri.scheme}://${uri.authority}"
        val filecode = uri.path.trimEnd('/').substringAfterLast('/').removeSuffix(".html")
        if (filecode.isBlank()) return

        val res = app.post(
            "$origin/api/stream",
            json = mapOf(
                "filecode" to filecode,
                "device" to "desktop",
                "codecs" to emptyList<String>()
            ),
            headers = mapOf(
                "User-Agent" to TACIT_UA,
                "Content-Type" to "application/json",
                "Origin" to origin,
                "Referer" to "$origin/e/$filecode"
            )
        ).text

        val json = runCatching { JSONObject(res) }.getOrNull() ?: return
        val streamUrl = json.optString("streaming_url", "")
        if (!streamUrl.startsWith("http")) return

        val subs = json.optJSONArray("subtitles")
        if (subs != null) {
            for (i in 0 until subs.length()) {
                val item = subs.optJSONObject(i) ?: continue
                val subUrl = item.optString("url", "")
                if (subUrl.startsWith("http")) {
                    val lang = item.optString("lang", item.optString("label", "spa")).ifBlank { "spa" }
                    subtitleCallback(newSubtitleFile(lang = lang, url = subUrl))
                }
            }
        }

        val outHeaders = mapOf(
            "User-Agent" to TACIT_UA,
            "Referer" to "$origin/",
            "Origin" to origin
        )
        M3u8Helper.generateM3u8(name, streamUrl, "$origin/", headers = outHeaders).forEach(callback)
    }
}

/**
 * Extractor de Videro (videro.my -> hls_url VOD para permitir seek).
 */
class VideroExtractor : ExtractorApi() {
    override val name = "Videro"
    override val mainUrl = "https://videro.my"
    override val requiresReferer = true

    override suspend fun getUrl(
        url: String,
        referer: String?,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ) {
        val id = Regex("""videro\.[a-z]+/(?:e|v|d|embed)/([A-Za-z0-9]+)""", RegexOption.IGNORE_CASE)
            .find(url)?.groupValues?.get(1) ?: return

        val infoText = app.get(
            "$mainUrl/api/videos/public/$id",
            headers = mapOf("User-Agent" to TACIT_UA, "Referer" to "$mainUrl/e/$id")
        ).text
        val json = runCatching { JSONObject(infoText) }.getOrNull() ?: return
        if (json.optString("status", "ready") != "ready") return

        val hlsPath = json.optString("hls_url", "")
        val streamUrl = when {
            hlsPath.startsWith("http") -> hlsPath
            hlsPath.isNotBlank() -> "$mainUrl${if (hlsPath.startsWith("/")) "" else "/"}$hlsPath"
            else -> "$mainUrl/api/videos/download/$id"
        }

        val headers = mapOf(
            "User-Agent" to TACIT_UA,
            "Referer" to "$mainUrl/",
            "Origin" to mainUrl
        )
        val isM3u8 = streamUrl.contains(".m3u8")
        callback(
            newExtractorLink(
                name,
                name,
                streamUrl,
                if (isM3u8) ExtractorLinkType.M3U8 else ExtractorLinkType.VIDEO
            ) {
                this.referer = "$mainUrl/"
                this.quality = Qualities.P720.value
                this.headers = headers
            }
        )
    }
}

/**
 * Extractor para VidHigh / Vsembed (vidhigh-player.com, vidhigh-embed.com, vidhigh-stream.com, vsembed.com).
 * Usa protocolo AES-128-CBC /api/stream/tracking con respaldo de WebViewResolver.
 */
open class VidHighExtractor : ExtractorApi() {
    override val name = "VidHide"
    override val mainUrl = "https://vidhigh-player.com"
    override val requiresReferer = true

    override suspend fun getUrl(
        url: String,
        referer: String?,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ) {
        val decoded = tryTrackingProtocol(url)
        if (decoded != null) {
            val uri = runCatching { URI(url) }.getOrNull()
            val origin = if (uri != null) "${uri.scheme}://${uri.authority}" else mainUrl
            val headers = mapOf(
                "User-Agent" to TACIT_UA,
                "Referer" to url,
                "Origin" to origin
            )
            M3u8Helper.generateM3u8(name, decoded, origin, headers = headers).forEach(callback)
            return
        }

        // Respaldo con WebViewResolver (WebKit de Android)
        val resolver = WebViewResolver(
            interceptUrl = Regex("""\.(?:m3u8|txt|mp4)(?:\?|$)""", RegexOption.IGNORE_CASE),
            additionalUrls = emptyList(),
            useOkhttp = false,
            timeout = 12_000L
        )
        val intercepted = resolver.resolveUsingWebView(url, referer).first
        val finalUrl = intercepted?.url?.toString()
        if (!finalUrl.isNullOrBlank()) {
            val isM3u8 = finalUrl.contains(".m3u8") || finalUrl.contains(".txt")
            callback(
                newExtractorLink(
                    name,
                    name,
                    finalUrl,
                    if (isM3u8) ExtractorLinkType.M3U8 else ExtractorLinkType.VIDEO
                ) {
                    this.referer = url
                    this.quality = Qualities.P720.value
                }
            )
        }
    }

    private suspend fun tryTrackingProtocol(pageUrl: String): String? {
        return runCatching {
            val uri = URI(pageUrl)
            val slug = uri.path.trim('/').substringAfterLast('/')
            if (slug.isBlank()) return null

            val keyPrefix = listOf("𝕊", "𝔼", "𝕮", "𝚁", "𝔼", "𝚃", "𝓚", "𝓔", "𝓨", "𝟙", "𝟚", "𝟛")
                .joinToString("") { Integer.toHexString(it.codePointAt(0)) }
            val dayHex = (System.currentTimeMillis() / 86400000L).toString(16)
            val keyHex = (keyPrefix + dayHex).take(32).padEnd(32, '0')

            val ivPrefix = listOf("🔐", "🗝️", "🔑", "🚪", "🛡️", "⚡")
                .joinToString("") { Integer.toHexString(it.codePointAt(0)) }
            val hostHex = uri.host.toByteArray(Charsets.UTF_8).joinToString("") { "%02x".format(it) }
            val ivHex = (ivPrefix + hostHex).take(32).padEnd(32, '0')

            val key = SecretKeySpec(hexToBytes(keyHex), "AES")
            val iv = IvParameterSpec(hexToBytes(ivHex))

            val enc = Cipher.getInstance("AES/CBC/PKCS5Padding")
            enc.init(Cipher.ENCRYPT_MODE, key, iv)
            val cHex = enc.doFinal(slug.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }

            val origin = "${uri.scheme}://${uri.authority}"
            val res = app.get(
                "$origin/api/stream/tracking?c=$cHex&ld=1&transport=body",
                headers = mapOf("User-Agent" to TACIT_UA, "Referer" to pageUrl)
            )
            val encHex = res.headers["x-tracking"]?.takeIf { it.length >= 32 } ?: res.text.trim()
            if (!Regex("""^[0-9a-f]{32,}$""", RegexOption.IGNORE_CASE).matches(encHex)) return null

            val dec = Cipher.getInstance("AES/CBC/PKCS5Padding")
            dec.init(Cipher.DECRYPT_MODE, key, iv)
            val plain = String(dec.doFinal(hexToBytes(encHex)), Charsets.UTF_8)
            val streamObj = JSONObject(plain).optJSONObject("stream") ?: return null
            val rawUrl = streamObj.optString("tiktok", "").ifBlank {
                streamObj.optString("tiktok_alt", "").ifBlank {
                    if (uri.host.contains("vidhigh-", ignoreCase = true)) streamObj.optString("hls", "") else ""
                }
            }
            rawUrl.takeIf { it.startsWith("http") }
        }.getOrNull()
    }

    private fun hexToBytes(hex: String): ByteArray {
        val clean = hex.trim()
        return ByteArray(clean.length / 2) { i ->
            clean.substring(i * 2, i * 2 + 2).toInt(16).toByte()
        }
    }
}

class VidHighEmbedExtractor : VidHighExtractor() {
    override val mainUrl = "https://vidhigh-embed.com"
}

class VidHighStreamExtractor : VidHighExtractor() {
    override val mainUrl = "https://vidhigh-stream.com"
}

class VsembedExtractor : VidHighExtractor() {
    override val name = "StreamWish"
    override val mainUrl = "https://vsembed.com"
}

/**
 * Extractor unificado de VOE con soporte para permanentToken, ALTCHA PoW, decoder matemático y WebViewResolver.
 */
open class VoeExtractor : ExtractorApi() {
    override val name = "VOE"
    override val mainUrl = "https://voe.sx"
    override val requiresReferer = false

    override suspend fun getUrl(
        url: String,
        referer: String?,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ) {
        try {
            val headers = mapOf("User-Agent" to TACIT_UA, "Referer" to url)
            var currentUrl = url
            var response = app.get(currentUrl, headers = headers)
            var html = response.text

            // 1. Seguir permanentToken redirect si existe
            if (html.contains("permanentToken", ignoreCase = true)) {
                val redirectMatch = Regex("""window\.location\.href\s*=\s*['"]([^'"]+)['"]""").find(html)?.groupValues?.get(1)
                if (!redirectMatch.isNullOrBlank()) {
                    currentUrl = if (redirectMatch.startsWith("http")) redirectMatch else URI(currentUrl).resolve(redirectMatch).toString()
                    response = app.get(currentUrl, headers = headers)
                    html = response.text
                }
            }

            // 2. Superar reto Anubis PoW o ALTCHA (SHA-256 / PBKDF2) si está presente
            if (html.contains("anubis_challenge", ignoreCase = true)) {
                val anubisHtml = solveAnubisChallenge(currentUrl, html, headers)
                if (!anubisHtml.isNullOrBlank()) html = anubisHtml
            }
            if (html.contains("altcha", ignoreCase = true) && html.contains("challenge", ignoreCase = true)) {
                val solvedHtml = solveAltchaChallenge(currentUrl, html, headers)
                if (!solvedHtml.isNullOrBlank()) html = solvedHtml
            }

            // 3. Decoder matemático de VOE
            val arrayMatch = Regex("""json">\s*\[\s*['"]([^'"]+)['"]\s*\]\s*</script>\s*<script[^>]*src=['"]([^'"]+)['"]""").find(html)
            if (arrayMatch != null) {
                val encodedData = arrayMatch.groupValues[1]
                val loaderPath = arrayMatch.groupValues[2]
                val loaderUrl = if (loaderPath.startsWith("http")) loaderPath else URI(currentUrl).resolve(loaderPath).toString()
                val loaderCode = app.get(loaderUrl, headers = headers).text
                val patternsMatch = Regex("""(\[(?:'[^']{1,10}'[\s,]*){4,12}\])""").find(loaderCode)
                    ?: Regex("""(\[(?:"[^"]{1,10}"[,\s]*){4,12}\])""").find(loaderCode)
                if (patternsMatch != null) {
                    val decodedJson = voeDecode(encodedData, patternsMatch.groupValues[1])
                    if (decodedJson != null) {
                        val directUrl = decodedJson.optString("source", "").ifEmpty {
                            decodedJson.optString("direct_access_url", "")
                        }
                        if (directUrl.isNotBlank()) {
                            emitVoeLink(directUrl, currentUrl, headers, callback)
                            return
                        }
                    }
                }
            }

            // 4. Patrón directo en HTML
            val directMatch = Regex("""['"](?:mp4|hls)['"]\s*:\s*['"]([^'"]+)['"]""").find(html)?.groupValues?.get(1)
                ?: Regex("""file:\s*['"]([^'"]+\.m3u8[^'"]*)['"]""").find(html)?.groupValues?.get(1)
            if (!directMatch.isNullOrBlank()) {
                emitVoeLink(directMatch, currentUrl, headers, callback)
                return
            }

            // 5. Respaldo WebViewResolver (Android WebKit)
            val resolver = WebViewResolver(
                interceptUrl = Regex("""\.(?:m3u8|mp4)(?:\?|$)""", RegexOption.IGNORE_CASE),
                additionalUrls = emptyList(),
                useOkhttp = false,
                timeout = 12_000L
            )
            val intercepted = resolver.resolveUsingWebView(currentUrl, referer).first
            val webUrl = intercepted?.url?.toString()
            if (!webUrl.isNullOrBlank()) {
                emitVoeLink(webUrl, currentUrl, headers, callback)
            }
        } catch (_: Exception) {
        }
    }

    private suspend fun emitVoeLink(
        directUrl: String,
        refererUrl: String,
        headers: Map<String, String>,
        callback: (ExtractorLink) -> Unit
    ) {
        val isM3u8 = directUrl.contains(".m3u8")
        callback(
            newExtractorLink(
                name,
                name,
                directUrl,
                if (isM3u8) ExtractorLinkType.M3U8 else ExtractorLinkType.VIDEO
            ) {
                this.referer = refererUrl
                this.quality = Qualities.P1080.value
                this.headers = headers
            }
        )
    }

    private suspend fun solveAnubisChallenge(
        pageUrl: String,
        html: String,
        headers: Map<String, String>
    ): String? {
        return runCatching {
            val jsonStr = Regex("""<script[^>]*id=["']anubis_challenge["'][^>]*>([\s\S]*?)</script>""", RegexOption.IGNORE_CASE)
                .find(html)?.groupValues?.get(1)?.trim() ?: return null
            val obj = JSONObject(jsonStr)
            val challenge = obj.optString("challenge", "")
            val rules = obj.optJSONObject("rules")
            val difficulty = rules?.optInt("difficulty", 4) ?: 4
            if (challenge.isBlank()) return null

            val prefix = "0".repeat(difficulty.coerceIn(1, 8))
            val digest = MessageDigest.getInstance("SHA-256")
            var nonce = 0L
            var solvedHash = ""
            while (nonce < 4_000_000L) {
                val h = digest.digest("$challenge$nonce".toByteArray(Charsets.UTF_8))
                    .joinToString("") { "%02x".format(it) }
                if (h.startsWith(prefix)) {
                    solvedHash = h
                    break
                }
                nonce++
            }
            if (solvedHash.isBlank()) return null

            val uri = URI(pageUrl)
            val origin = "${uri.scheme}://${uri.authority}"
            val passUrl = "$origin/.within.website/x/cmd/anubis/api/pass-challenge" +
                "?response=$solvedHash&nonce=$nonce&redir=${java.net.URLEncoder.encode(pageUrl, "UTF-8")}&elapsedTime=120"
            app.get(passUrl, headers = headers).text
        }.getOrNull()
    }

    private suspend fun solveAltchaChallenge(
        pageUrl: String,
        html: String,
        headers: Map<String, String>
    ): String? {
        return runCatching {
            val chUrl = Regex("""challengeurl\s*=\s*["']([^"']+)["']""", RegexOption.IGNORE_CASE)
                .find(html)?.groupValues?.get(1) ?: return null
            val absChUrl = URI(pageUrl).resolve(chUrl).toString()
            val chJson = JSONObject(app.get(absChUrl, headers = headers).text)
            val algo = chJson.optString("algorithm", "SHA-256")
            val salt = chJson.optString("salt", "")
            val challenge = chJson.optString("challenge", "")
            val maxNumber = chJson.optInt("maxnumber", 100000)
            if (salt.isBlank() || challenge.isBlank()) return null

            var solvedNum = -1
            if (algo.contains("PBKDF2", ignoreCase = true)) {
                val params = chJson.optJSONObject("parameters")
                val cost = params?.optInt("cost", 1000) ?: 1000
                val keyPrefix = params?.optString("keyPrefix", "") ?: ""
                val nonceHex = params?.optString("nonce", "") ?: ""
                val saltBytes = hexToBytesSafe(salt)
                val mac = Mac.getInstance("HmacSHA256")
                for (n in 0..maxNumber) {
                    val password = "$nonceHex$n".toByteArray(Charsets.UTF_8)
                    val derived = pbkdf2Sha256(mac, password, saltBytes, cost, 32)
                    val hex = derived.joinToString("") { "%02x".format(it) }
                    if (keyPrefix.isNotEmpty() && hex.startsWith(keyPrefix, ignoreCase = true)) {
                        solvedNum = n
                        break
                    }
                }
            } else {
                val digest = MessageDigest.getInstance("SHA-256")
                for (n in 0..maxNumber) {
                    val hash = digest.digest("$salt$n".toByteArray(Charsets.UTF_8))
                        .joinToString("") { "%02x".format(it) }
                    if (hash.equals(challenge, ignoreCase = true)) {
                        solvedNum = n
                        break
                    }
                }
            }
            if (solvedNum < 0) return null

            val payloadJson = JSONObject().apply {
                put("algorithm", algo)
                put("challenge", challenge)
                put("number", solvedNum)
                put("salt", salt)
                put("signature", chJson.optString("signature", ""))
            }
            val token = Base64.encodeToString(payloadJson.toString().toByteArray(Charsets.UTF_8), Base64.NO_WRAP)
            app.post(pageUrl, data = mapOf("altcha" to token), headers = headers).text
        }.getOrNull()
    }

    private fun pbkdf2Sha256(mac: Mac, password: ByteArray, salt: ByteArray, iterations: Int, keyLen: Int): ByteArray {
        mac.init(SecretKeySpec(password, "HmacSHA256"))
        val u = mac.doFinal(salt + byteArrayOf(0, 0, 0, 1))
        val result = u.copyOf()
        var prev = u
        for (i in 2..iterations) {
            prev = mac.doFinal(prev)
            for (j in result.indices) result[j] = (result[j].toInt() xor prev[j].toInt()).toByte()
        }
        return result.copyOf(keyLen)
    }

    private fun hexToBytesSafe(hex: String): ByteArray {
        val clean = hex.trim()
        if (clean.length % 2 != 0) return clean.toByteArray(Charsets.UTF_8)
        return runCatching {
            ByteArray(clean.length / 2) { i -> clean.substring(i * 2, i * 2 + 2).toInt(16).toByte() }
        }.getOrElse { clean.toByteArray(Charsets.UTF_8) }
    }

    private fun voeDecode(encoded: String, patternsArrayStr: String): JSONObject? {
        return try {
            val patterns = Regex("""['"]([^'"]+)['"]""")
                .findAll(patternsArrayStr)
                .map { it.groupValues[1] }
                .toList()

            val rot13 = StringBuilder()
            for (ch in encoded) {
                val code = ch.code
                val shifted = when {
                    code in 65..90 -> (code - 52) % 26 + 65
                    code in 97..122 -> (code - 84) % 26 + 97
                    else -> code
                }
                rot13.append(shifted.toChar())
            }

            var cleaned = rot13.toString()
            for (pat in patterns) {
                if (pat.isNotEmpty()) cleaned = cleaned.replace(pat, "")
            }

            val b64Step1 = String(Base64.decode(cleaned, Base64.DEFAULT), Charsets.UTF_8)
            val shiftedBack = StringBuilder()
            for (ch in b64Step1) {
                shiftedBack.append(((ch.code - 3 + 256) % 256).toChar())
            }
            val reversed = shiftedBack.reverse().toString()
            val finalJsonStr = String(Base64.decode(reversed, Base64.DEFAULT), Charsets.UTF_8)
            JSONObject(finalJsonStr)
        } catch (_: Exception) {
            null
        }
    }
}

fun Plugin.registerTacitExtractors() {
    registerExtractorAPI(Vimeos())
    registerExtractorAPI(VoeExtractor())
    registerExtractorAPI(VidaraExtractor())
    registerExtractorAPI(VideroExtractor())
    registerExtractorAPI(VidHighExtractor())
    registerExtractorAPI(VidHighEmbedExtractor())
    registerExtractorAPI(VidHighStreamExtractor())
    registerExtractorAPI(VsembedExtractor())
}
