package com.raava

import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.loadExtractor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import org.jsoup.nodes.Element
import java.net.URLEncoder

class SeriesKaoProvider : MainAPI() {
    override var mainUrl = "https://serieskao.top"
    override var name = "SeriesKao"
    override var lang = "mx"
    override val hasMainPage = true
    override val hasChromecastSupport = true
    override val hasDownloadSupport = true
    override val supportedTypes = setOf(TvType.Movie, TvType.TvSeries, TvType.Anime)

    override val mainPage = mainPageOf(
        "peliculas" to "Películas",
        "series" to "Series",
        "animes" to "Animes"
    )

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val url = if (page <= 1) "$mainUrl/${request.data}" else "$mainUrl/${request.data}/page/$page"
        val doc = app.get(url, referer = "$mainUrl/").document
        val items = doc.select("article, li.TPostMv, div.Post, div.movie-item, a.poster").mapNotNull { it.toSearchResult() }
        val hasNext = doc.selectFirst("a.next, a[rel=next], a[href*='/page/${page + 1}']") != null
        return newHomePageResponse(HomePageList(request.name, items, false), hasNext = hasNext)
    }

    private fun Element.toSearchResult(): SearchResponse? {
        val a = if (tagName() == "a") this else selectFirst("a[href]") ?: return null
        val href = fixUrl(a.attr("href"))
        if (!href.contains("/pelicula/") && !href.contains("/serie/") && !href.contains("/anime/")) return null

        val title = selectFirst("h2, h3, .Title, .title")?.text()?.trim()
            ?: a.attr("title").ifBlank { null }
            ?: selectFirst("img")?.attr("alt")?.trim()?.ifBlank { null }
            ?: return null

        val poster = selectFirst("img")?.let {
            it.attr("data-src").ifBlank { it.attr("src") }
        }?.let { fixUrlNull(it) }

        return when {
            href.contains("/anime/") -> newAnimeSearchResponse(title, href, TvType.Anime) { this.posterUrl = poster }
            href.contains("/serie/") -> newTvSeriesSearchResponse(title, href, TvType.TvSeries) { this.posterUrl = poster }
            else -> newMovieSearchResponse(title, href, TvType.Movie) { this.posterUrl = poster }
        }
    }

    override suspend fun search(query: String): List<SearchResponse> {
        val encoded = URLEncoder.encode(query.trim(), "UTF-8")
        val doc = app.get("$mainUrl/search?s=$encoded", referer = "$mainUrl/").document
        return doc.select("article, li.TPostMv, div.Post, div.movie-item, a.poster").mapNotNull { it.toSearchResult() }
    }

    override suspend fun load(url: String): LoadResponse? {
        val doc = app.get(url, referer = "$mainUrl/").document
        val title = doc.selectFirst("h1, .Title, meta[property=og:title]")?.let {
            if (it.tagName() == "meta") it.attr("content") else it.text()
        }?.trim()?.ifBlank { null } ?: return null

        val poster = doc.selectFirst("meta[property=og:image]")?.attr("content")?.let { fixUrlNull(it) }
            ?: doc.selectFirst("figure img, .poster img, img.wp-post-image")?.let {
                it.attr("data-src").ifBlank { it.attr("src") }
            }?.let { fixUrlNull(it) }

        val plot = doc.selectFirst("meta[property=og:description]")?.attr("content")?.trim()
            ?: doc.selectFirst(".Description p, .sinopsis, .synopsis")?.text()?.trim()

        val year = Regex("""(19|20)\d{2}""").find(
            doc.selectFirst(".year, .date, .meta")?.text().orEmpty()
        )?.value?.toIntOrNull()

        val isSeries = url.contains("/serie/") || url.contains("/anime/")
        if (!isSeries) {
            return newMovieLoadResponse(title, url, TvType.Movie, url) {
                this.posterUrl = poster
                this.plot = plot
                this.year = year
            }
        }

        val episodes = mutableListOf<Episode>()
        val seenUrls = mutableSetOf<String>()

        doc.select("a[href]").forEach { a ->
            val epHref = fixUrl(a.attr("href"))
            if (epHref == url || !seenUrls.add(epHref)) return@forEach
            val match = Regex("""(\d+)\s*[xX]\s*(\d+)""").find(a.text() + " " + epHref)
                ?: Regex("""temporada[-/](\d+).*?episodio[-/](\d+)""", RegexOption.IGNORE_CASE).find(epHref)
            if (match != null) {
                val sNum = match.groupValues[1].toIntOrNull() ?: 1
                val eNum = match.groupValues[2].toIntOrNull() ?: 1
                episodes.add(
                    newEpisode(epHref) {
                        this.name = "T${sNum}E${eNum}"
                        this.season = sNum
                        this.episode = eNum
                    }
                )
            }
        }

        if (episodes.isEmpty()) {
            val slug = url.trimEnd('/').substringAfterLast('/')
            val kind = if (url.contains("/anime/")) "anime" else "serie"
            for (seasonNum in 1..3) {
                var foundInSeason = false
                for (epNum in 1..30) {
                    val apiUrl = "$mainUrl/api/episodio/$kind/$slug/$seasonNum/$epNum"
                    val res = runCatching { app.get(apiUrl, referer = url) }.getOrNull() ?: break
                    if (res.code != 200 || res.text.length < 30 || !res.text.contains("http")) {
                        if (epNum == 1) break else break
                    }
                    foundInSeason = true
                    episodes.add(
                        newEpisode(apiUrl) {
                            this.name = "T${seasonNum}E${epNum}"
                            this.season = seasonNum
                            this.episode = epNum
                        }
                    )
                }
                if (!foundInSeason) break
            }
        }

        val tvType = if (url.contains("/anime/")) TvType.Anime else TvType.TvSeries
        return newTvSeriesLoadResponse(title, url, tvType, episodes) {
            this.posterUrl = poster
            this.plot = plot
            this.year = year
        }
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val html = app.get(data, referer = "$mainUrl/").text
        val doc = org.jsoup.Jsoup.parse(html)
        val candidateUrls = linkedSetOf<String>()

        doc.select("iframe[src], iframe[data-src], [data-link], [data-url], [data-src]").forEach { el ->
            val raw = el.attr("src").ifBlank {
                el.attr("data-src").ifBlank {
                    el.attr("data-link").ifBlank { el.attr("data-url") }
                }
            }.trim()
            if (raw.startsWith("http") || raw.startsWith("//")) {
                candidateUrls.add(if (raw.startsWith("//")) "https:$raw" else raw)
            }
        }

        Regex("""https?://(?:www\.)?embed69\.org/f/[^\s"'<>]+""").findAll(html).forEach {
            candidateUrls.add(it.value)
        }
        Regex("""https?://[^\s"'<>]+/vidurl/[^\s"'<>]+""").findAll(html).forEach {
            candidateUrls.add(it.value)
        }

        var found = false
        for (url in candidateUrls) {
            when {
                url.contains("embed69.org") -> {
                    if (resolveEmbed69Page(url, data, subtitleCallback, callback)) found = true
                }
                url.contains("/vidurl/") -> {
                    val subHtml = runCatching { app.get(url, referer = data).text }.getOrNull().orEmpty()
                    val subEmbeds = Regex("""https?://[^\s"'<>]+""").findAll(subHtml).map { it.value }.toList()
                    for (embed in subEmbeds) {
                        if (embed.contains("embed69.org")) {
                            if (resolveEmbed69Page(embed, url, subtitleCallback, callback)) found = true
                        } else if (loadExtractor(embed, url, subtitleCallback, callback)) {
                            found = true
                        }
                    }
                }
                else -> {
                    if (loadExtractor(url, data, subtitleCallback, callback)) found = true
                }
            }
        }

        if (html.contains("dataLink")) {
            if (parseDataLinkJson(html, data, subtitleCallback, callback)) found = true
        }

        return found
    }

    private suspend fun resolveEmbed69Page(
        embedUrl: String,
        referer: String,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val html = runCatching { app.get(embedUrl, referer = referer).text }.getOrNull() ?: return false
        return parseDataLinkJson(html, embedUrl, subtitleCallback, callback)
    }

    private suspend fun parseDataLinkJson(
        html: String,
        referer: String,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val match = Regex("""let\s+dataLink\s*=\s*(\[[\s\S]*?\]);""").find(html) ?: return false
        val arr = runCatching { JSONArray(match.groupValues[1]) }.getOrNull() ?: return false
        val encryptedLinks = mutableListOf<String>()
        val directLinks = mutableListOf<String>()

        for (i in 0 until arr.length()) {
            val langObj = arr.optJSONObject(i) ?: continue
            val embeds = langObj.optJSONArray("sortedEmbeds") ?: continue
            for (j in 0 until embeds.length()) {
                val item = embeds.optJSONObject(j) ?: continue
                val link = item.optString("link").trim()
                if (link.isBlank()) continue
                if (link.startsWith("http")) directLinks.add(link) else encryptedLinks.add(link)
            }
        }

        var found = false
        for (direct in directLinks) {
            if (loadExtractor(direct, referer, subtitleCallback, callback)) found = true
        }

        if (encryptedLinks.isNotEmpty()) {
            val payload = JSONObject().put("links", JSONArray(encryptedLinks)).toString()
            val decRes = runCatching {
                app.post(
                    "https://embed69.org/api/decrypt",
                    headers = mapOf(
                        "Content-Type" to "application/json",
                        "Referer" to referer,
                        "Origin" to "https://embed69.org"
                    ),
                    requestBody = payload.toRequestBody("application/json".toMediaType())
                ).text
            }.getOrNull()

            if (!decRes.isNullOrBlank()) {
                val decJson = runCatching { JSONObject(decRes) }.getOrNull()
                val linksArr = decJson?.optJSONArray("links")
                if (linksArr != null) {
                    for (k in 0 until linksArr.length()) {
                        val entry = linksArr.opt(k)
                        val resolvedUrl = when (entry) {
                            is JSONObject -> entry.optString("link")
                            is String -> entry
                            else -> ""
                        }
                        if (resolvedUrl.startsWith("http")) {
                            if (loadExtractor(resolvedUrl, referer, subtitleCallback, callback)) found = true
                        }
                    }
                }
            }
        }

        return found
    }
}
