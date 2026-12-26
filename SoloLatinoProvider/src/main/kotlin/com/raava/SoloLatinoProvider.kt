package com.raava

import android.util.Log
import android.webkit.CookieManager
import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.network.CloudflareKiller
import com.lagradost.cloudstream3.network.WebViewResolver
import com.lagradost.cloudstream3.utils.AppUtils.parseJson
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.newExtractorLink
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import org.jsoup.nodes.Element
import org.jsoup.select.Elements
import java.net.URLDecoder
import java.security.MessageDigest
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.TimeZone


class SoloLatinoProvider : MainAPI() {
    override var mainUrl = "https://sololatino.net"
    override var name = "SoloLatino"
    override var lang = "mx"
    override val hasMainPage = true
    override val hasChromecastSupport = true
    override val hasDownloadSupport = true
    override val supportedTypes = setOf(
        TvType.Movie,
        TvType.TvSeries,
        TvType.Anime,
        TvType.Cartoon,
    )

    override val mainPage = mainPageOf(
        "peliculas" to "Peliculas",
        "series" to "Series",
        "animes" to "Animes",
        "peliculas?genero=animacion&sort=popular" to "Cartoons",
    )

    private val cfKiller by lazy { CloudflareKiller() }
    private val cfMutex = Mutex()
    private val chromeUa = "Mozilla/5.0 (Linux; Android 14; Pixel 7) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/137.0.0.0 Mobile Safari/537.36"
    private val debugLog = true

    private fun readWebViewCookies(): Map<String, String> {
        val map = mutableMapOf<String, String>()
        runCatching {
            CookieManager.getInstance().getCookie(mainUrl)?.split(";")?.forEach { pair ->
                val idx = pair.indexOf('=')
                if (idx > 0) {
                    val k = pair.substring(0, idx).trim()
                    val v = pair.substring(idx + 1).trim()
                    if (k.isNotEmpty()) map[k] = v
                }
            }
        }
        return map
    }

    private suspend fun getWithCf(
        url: String,
        headers: Map<String, String> = emptyMap(),
        cookies: Map<String, String> = emptyMap()
    ): com.lagradost.nicehttp.NiceResponse {
        val mergedHeaders = mapOf("User-Agent" to chromeUa) + headers
        val mergedCookies = readWebViewCookies() + cookies
        val fast = runCatching {
            app.get(url, headers = mergedHeaders, cookies = mergedCookies)
        }.getOrNull()
        if (fast != null && fast.code in 200..399 && !fast.text.contains("Just a moment", ignoreCase = true)) {
            return fast
        }
        return cfMutex.withLock {
            val freshCookies = readWebViewCookies() + cookies
            val retry = runCatching {
                app.get(url, headers = mergedHeaders, cookies = freshCookies)
            }.getOrNull()
            if (retry != null && retry.code in 200..399 && !retry.text.contains("Just a moment", ignoreCase = true)) {
                return@withLock retry
            }
            withTimeoutOrNull(20_000L) {
                app.get(url, headers = mergedHeaders, cookies = freshCookies, interceptor = cfKiller)
            } ?: (retry ?: fast ?: app.get(url, headers = mergedHeaders, cookies = freshCookies))
        }
    }

    private fun logDebug(msg: String) {
        if (debugLog) Log.d("SoloLatino", msg)
    }

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val separator = if (request.data.contains("?")) "&" else "?"
        val document = getWithCf("$mainUrl/${request.data}${separator}page=$page").document
        val home = document.select("div.card")
            .mapNotNull { it.toSearchResult() }
        val hasNext = document.selectFirst("a[href*='page=']:contains(›)") != null
        return newHomePageResponse(
            list = HomePageList(
                name = request.name,
                list = home,
                isHorizontalImages = false
            ),
            hasNext = hasNext
        )
    }

    /** Clean whitespace and malformed characters from href attributes the site emits. */
    private fun String?.cleanHref(): String? =
        this?.trim()?.replace(" ", "%20")

    private fun Element.toSearchResult(): SearchResponse {
        val title = this.selectFirst("div.card__info p.card__title")?.text() ?: "xd"
        val link = this.selectFirst("a")?.attr("href")?.cleanHref() ?: "xd"
        val img = this.selectFirst("a div.card__poster-wrap img.card__poster")?.attr("src")
        val type = if (link.contains("/pelicula/")) TvType.Movie else TvType.TvSeries
        return newMovieSearchResponse(title, link, type) {
            this.posterUrl = img
        }
    }

    override suspend fun search(query: String): List<SearchResponse> {
        val document = getWithCf("$mainUrl/buscar?q=${java.net.URLEncoder.encode(query.trim(), "UTF-8")}").document
        val results =
            document.select("div.card").mapNotNull { it.toSearchResult() }
        return results
    }

    class MainTemporada(elements: Map<String, List<MainTemporadaElement>>) :
        HashMap<String, List<MainTemporadaElement>>(elements)

    data class MainTemporadaElement(
        val title: String? = null,
        val image: String? = null,
        val season: Int? = null,
        val episode: Int? = null
    )

    override suspend fun load(url: String): LoadResponse? {
        val doc = getWithCf(url).document
        val tvType = if (url.contains("/pelicula/")) TvType.Movie else TvType.TvSeries
        val title = doc.selectFirst(".w-44")?.attr("alt")?.ifBlank { null }
            ?: doc.selectFirst("h1")?.text()?.trim() ?: return null
        val poster = doc.selectFirst(".w-44")?.attr("src")
        val backimage = doc.selectFirst(".detail-hero__bg")?.attr("style")?.substringAfter("url('")?.substringBefore("');")
        val description = doc.selectFirst("p.text-sm.leading-relaxed.max-w-2xl")?.text() ?: ""
        val year = doc.selectFirst("div.flex.flex-wrap.items-center.text-sm span")?.text()?.toIntOrNull()
        val tags = doc.select("div.flex-1.min-w-0 a[href*=/genero/]").map { it.text() }
        val recommendations = doc.select("div[id*=scroll-related] div.card").mapNotNull { it.toSearchResult() }
        val episodes = doc.select("div[data-season-panel]").flatMap {
            val season = it.attr("data-season-panel").toIntOrNull()
            it.select("a.ep-item").mapIndexed { idx, it ->
                val url = it.attr("href").cleanHref()
                val title = it.selectFirst("p.text-sm.font-semibold.text-white.leading-tight")?.text()
                val img = it.selectFirst("img.ep-thumb")?.attr("src")
                newEpisode(url){
                        this.name = title
                        this.season = season
                        this.episode = idx+1
                        this.posterUrl = img
                    }
            }
        }

        return when (tvType) {
            TvType.TvSeries -> {
                newTvSeriesLoadResponse(
                    title,
                    url, tvType, episodes,
                ) {
                    this.posterUrl = poster
                    this.backgroundPosterUrl = backimage ?: poster
                    this.plot = description
                    this.tags = tags
                    this.year = year
                    this.recommendations = recommendations
                }
            }

            TvType.Movie -> {
                newMovieLoadResponse(title, url, tvType, url) {
                    this.posterUrl = poster
                    this.backgroundPosterUrl = backimage ?: poster
                    this.plot = description
                    this.tags = tags
                    this.year = year
                    this.recommendations = recommendations
                }
            }

            else -> null
        }
    }


    private fun computeSlRender(token: String, clockOffsetMs: Long): String {
        val minuteBucket = (System.currentTimeMillis() + clockOffsetMs) / 60000L
        val raw = "$token:$minuteBucket:sololatino_render_shield_2026"
        val hash = MessageDigest.getInstance("SHA-256")
            .digest(raw.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
        return hash.substring(0, 16)
    }

    private fun parseServerOffsetMs(dateHeader: String?): Long {
        if (dateHeader.isNullOrBlank()) return 0L
        return runCatching {
            val fmt = SimpleDateFormat("EEE, dd MMM yyyy HH:mm:ss zzz", Locale.US).apply {
                timeZone = TimeZone.getTimeZone("GMT")
            }
            val parsed = fmt.parse(dateHeader.trim()) ?: return 0L
            parsed.time - System.currentTimeMillis()
        }.getOrDefault(0L)
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val pageRes = getWithCf(data, headers = mapOf("User-Agent" to chromeUa))
        val doc = pageRes.document
        var clockOffsetMs = parseServerOffsetMs(pageRes.headers["Date"])

        val sessionCookies = pageRes.cookies.toMutableMap()
        runCatching {
            CookieManager.getInstance().getCookie(mainUrl)?.split(";")?.forEach { pair ->
                val idx = pair.indexOf('=')
                if (idx > 0) {
                    val k = pair.substring(0, idx).trim()
                    val v = pair.substring(idx + 1).trim()
                    if (k.isNotEmpty() && !sessionCookies.containsKey(k)) {
                        sessionCookies[k] = v
                    }
                }
            }
        }
        val cfUserAgent = runCatching {
            pageRes.okhttpResponse.request.header("User-Agent")
        }.getOrNull()?.takeIf { it.isNotBlank() && !it.startsWith("okhttp", ignoreCase = true) } ?: chromeUa

        if (!sessionCookies.containsKey("XSRF-TOKEN")) {
            val csrfRes = getWithCf("$mainUrl/sanctum/csrf-cookie", cookies = sessionCookies)
            sessionCookies.putAll(csrfRes.cookies)
            clockOffsetMs = parseServerOffsetMs(csrfRes.headers["Date"])
        }
        val xsrfToken = sessionCookies["XSRF-TOKEN"]?.let { raw ->
            try {
                URLDecoder.decode(raw, "UTF-8")
            } catch (e: Exception) {
                raw
            }
        } ?: ""

        val csrfMeta = doc.selectFirst("meta[name=csrf-token]")?.attr("content").orEmpty()
        val cookieHeader = sessionCookies.entries.joinToString("; ") { "${it.key}=${it.value}" }

        // Language groups ("mx" -> Latino) each hold their own server buttons
        val langGroups: List<Pair<String, Elements>> = doc.select("div[data-lang-group]")
            .mapNotNull { group ->
                val buttons = group.select("button[data-server-btn], button.server-btn")
                if (buttons.isEmpty()) null else group.attr("data-lang-group") to buttons
            }
            .takeIf { it.isNotEmpty() }
            ?: listOf(lang to doc.select("button[data-server-btn], button.server-btn"))

        val orderedGroups = langGroups.sortedBy { (g, _) -> if (g.equals("mx", true)) 0 else 1 }

        var foundAny = false
        for ((groupLang, buttons) in orderedGroups) {
            logDebug("group=$groupLang buttons=${buttons.size} xsrf=${xsrfToken.isNotBlank()} cookies=${sessionCookies.keys}")
            for (btn in buttons.take(4)) {
                val serverName = btn.text()
                val token = btn.attr("data-player-token")
                logDebug("btn='$serverName' tokenLen=${token.length}")
                if (token.isNotBlank()) {
                    val slRender = computeSlRender(token, clockOffsetMs)
                    val jsonPayload = JSONObject().put("t", token).toString()
                    val reqBuilder = Request.Builder()
                        .url("$mainUrl/api/player-url")
                        .post(jsonPayload.toRequestBody("application/json; charset=utf-8".toMediaType()))
                        .header("User-Agent", cfUserAgent)
                        .header("Accept", "application/json")
                        .header("Accept-Language", "es-MX,es;q=0.9,en;q=0.8")
                        .header("Content-Type", "application/json")
                        .header("X-Requested-With", "XMLHttpRequest")
                        .header("Sec-Fetch-Site", "same-origin")
                        .header("Sec-Fetch-Mode", "cors")
                        .header("Sec-Fetch-Dest", "empty")
                        .header("X-SL-Render", slRender)
                        .header("Origin", mainUrl)
                        .header("Referer", data)
                    if (xsrfToken.isNotBlank()) reqBuilder.header("X-XSRF-TOKEN", xsrfToken)
                    if (csrfMeta.isNotBlank()) reqBuilder.header("X-CSRF-TOKEN", csrfMeta)
                    if (cookieHeader.isNotBlank()) reqBuilder.header("Cookie", cookieHeader)

                    val (postCode, postBody) = runCatching {
                        app.baseClient.newCall(reqBuilder.build()).execute().use { resp ->
                            resp.code to (resp.body.string())
                        }
                    }.getOrElse { e -> -1 to (e.message ?: "err") }

                    logDebug("post code=$postCode body=${postBody.take(180)}")
                    val response = if (postCode in 200..299 && postBody.isNotBlank()) {
                        runCatching { parseJson<PlayerResponse>(postBody) }.getOrNull()
                    } else null
                    response?.let { resolved ->
                        val url = when {
                            resolved.url.startsWith("//") -> "https:${resolved.url}"
                            resolved.url.startsWith("/") -> "$mainUrl${resolved.url}"
                            resolved.url.startsWith("http") -> resolved.url
                            else -> null
                        }
                        if (url != null) {
                            foundAny = true
                            when {
                                resolved.type == "mp4" -> callback.invoke(
                                    newExtractorLink(
                                        normalizeSourceServer(serverName),
                                        standardSourceName(groupLang, serverName),
                                        url
                                    )
                                )
                                url.startsWith("https://embed69.org/") -> {
                                    Embed69Extractor.load(url, data, subtitleCallback, callback)
                                }
                                url.startsWith("https://player.pelisserieshoy.com/") -> {
                                    PelisserieshoyExtractor.load(url, subtitleCallback, callback)
                                }
                                url.startsWith("https://xupalace.org/video") -> {
                                    val regex = """(go_to_player|go_to_playerVast)\('(.*?)'""".toRegex()
                                    for (m in regex.findAll(app.get(url).document.html())) {
                                        loadSourceNameExtractor(groupLang, m.groupValues[2], data, subtitleCallback, callback)
                                    }
                                }
                                else -> {
                                    app.get(url).document.selectFirst("iframe")?.attr("src")?.let {
                                        loadSourceNameExtractor(groupLang, it, data, subtitleCallback, callback)
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }

        // Respaldo con WebViewResolver si /api/player-url fue bloqueado
        if (!foundAny) {
            val embedUrl = cfMutex.withLock {
                val resolver = WebViewResolver(
                    interceptUrl = Regex("""(?:embed69\.org/f/|player\.pelisserieshoy\.com/f/|xupalace\.org/video)""", RegexOption.IGNORE_CASE),
                    additionalUrls = emptyList(),
                    useOkhttp = false,
                    timeout = 12_000L
                )
                resolver.resolveUsingWebView(data, "$mainUrl/").first?.url?.toString()
            }
            if (!embedUrl.isNullOrBlank()) {
                when {
                    embedUrl.startsWith("https://embed69.org/") ->
                        Embed69Extractor.load(embedUrl, data, subtitleCallback, callback)
                    embedUrl.startsWith("https://player.pelisserieshoy.com/") ->
                        PelisserieshoyExtractor.load(embedUrl, subtitleCallback, callback)
                    embedUrl.startsWith("https://xupalace.org/video") -> {
                        val regex = """(go_to_player|go_to_playerVast)\('(.*?)'""".toRegex()
                        regex.findAll(app.get(embedUrl).document.html()).map { it.groupValues[2] }
                            .toList().amap {
                                loadSourceNameExtractor(lang, it, data, subtitleCallback, callback)
                            }
                    }
                }
            }
        }
        return true
    }
}

data class PlayerResponse(
    val url: String = "",
    val type: String = "",
)