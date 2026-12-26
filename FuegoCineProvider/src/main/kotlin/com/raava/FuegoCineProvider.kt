package com.raava

import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.Qualities
import com.lagradost.cloudstream3.utils.loadExtractor
import com.lagradost.cloudstream3.utils.newExtractorLink
import org.json.JSONObject
import org.jsoup.nodes.Element
import java.net.URLEncoder

class FuegoCineProvider : MainAPI() {
    override var mainUrl = "https://fuegocine.com"
    override var name = "FuegoCine"
    override var lang = "mx"
    override val hasMainPage = true
    override val hasChromecastSupport = true
    override val hasDownloadSupport = true
    override val supportedTypes = setOf(TvType.Movie, TvType.TvSeries)

    override val mainPage = mainPageOf(
        "movies" to "Películas",
        "shows" to "Series"
    )

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val url = if (page <= 1) "$mainUrl/${request.data}" else "$mainUrl/${request.data}?page=$page"
        val doc = app.get(url, referer = "$mainUrl/").document
        val items = doc.select("a[href*='/movies/details/'], a[href*='/shows/details/'], article, div.card")
            .mapNotNull { it.toSearchResult() }
            .distinctBy { it.url }
        val hasNext = doc.selectFirst("a[rel=next], a.next, a[href*='page=${page + 1}']") != null
        return newHomePageResponse(HomePageList(request.name, items, false), hasNext = hasNext)
    }

    private fun Element.toSearchResult(): SearchResponse? {
        val a = if (tagName() == "a") this else selectFirst("a[href*='/movies/details/'], a[href*='/shows/details/']") ?: return null
        val href = fixUrl(a.attr("href"))
        if (!href.contains("/movies/details/") && !href.contains("/shows/details/")) return null

        val title = selectFirst("h2, h3, .title, .card-title")?.text()?.trim()
            ?: a.attr("title").ifBlank { null }
            ?: selectFirst("img")?.attr("alt")?.trim()?.ifBlank { null }
            ?: return null

        val poster = selectFirst("img")?.let {
            it.attr("data-src").ifBlank { it.attr("src") }
        }?.let { fixUrlNull(it) }

        return if (href.contains("/shows/")) {
            newTvSeriesSearchResponse(title, href, TvType.TvSeries) { this.posterUrl = poster }
        } else {
            newMovieSearchResponse(title, href, TvType.Movie) { this.posterUrl = poster }
        }
    }

    override suspend fun search(query: String): List<SearchResponse> {
        val encoded = URLEncoder.encode(query.trim(), "UTF-8")
        val doc = app.get("$mainUrl/search_elastic?s=$encoded", referer = "$mainUrl/").document
        return doc.select("a[href*='/movies/details/'], a[href*='/shows/details/'], article, div.card")
            .mapNotNull { it.toSearchResult() }
            .distinctBy { it.url }
    }

    override suspend fun load(url: String): LoadResponse? {
        val doc = app.get(url, referer = "$mainUrl/").document
        val title = doc.selectFirst("h1, meta[property=og:title]")?.let {
            if (it.tagName() == "meta") it.attr("content") else it.text()
        }?.trim()?.ifBlank { null } ?: return null

        val poster = doc.selectFirst("meta[property=og:image]")?.attr("content")?.let { fixUrlNull(it) }
            ?: doc.selectFirst("img.poster, .poster img")?.let {
                it.attr("data-src").ifBlank { it.attr("src") }
            }?.let { fixUrlNull(it) }

        val plot = doc.selectFirst("meta[property=og:description]")?.attr("content")?.trim()
            ?: doc.selectFirst("p.description, .synopsis")?.text()?.trim()

        val year = Regex("""(19|20)\d{2}""").find(doc.text())?.value?.toIntOrNull()

        if (url.contains("/movies/details/")) {
            val watchUrl = url.replace("/movies/details/", "/movies/watch/")
            return newMovieLoadResponse(title, url, TvType.Movie, watchUrl) {
                this.posterUrl = poster
                this.plot = plot
                this.year = year
            }
        }

        val episodes = mutableListOf<Episode>()
        val seen = mutableSetOf<String>()

        fun collectEpisodes(rootDoc: org.jsoup.nodes.Document) {
            rootDoc.select("a[href]").forEach { a ->
                val epHref = fixUrl(a.attr("href"))
                val m = Regex("""(\d+)\s*[xX]\s*(\d+)""").find(a.text() + " " + epHref) ?: return@forEach
                if (!seen.add(epHref)) return@forEach
                val sNum = m.groupValues[1].toIntOrNull() ?: 1
                val eNum = m.groupValues[2].toIntOrNull() ?: 1
                episodes.add(
                    newEpisode(epHref) {
                        this.name = "T${sNum}E${eNum}"
                        this.season = sNum
                        this.episode = eNum
                    }
                )
            }
        }

        collectEpisodes(doc)
        if (episodes.isEmpty()) {
            val seasonLinks = doc.select("a[href*='/seasons/']").map { fixUrl(it.attr("href")) }.distinct()
            for (sUrl in seasonLinks) {
                val sDoc = runCatching { app.get(sUrl, referer = url).document }.getOrNull() ?: continue
                collectEpisodes(sDoc)
            }
        }

        return newTvSeriesLoadResponse(title, url, TvType.TvSeries, episodes) {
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
        val embedUrls = linkedSetOf<String>()

        doc.select("iframe[src], iframe[data-src], [data-src]").forEach { el ->
            val src = el.attr("src").ifBlank { el.attr("data-src") }.trim()
            if (src.startsWith("http") || src.startsWith("//")) {
                embedUrls.add(if (src.startsWith("//")) "https:$src" else src)
            }
        }

        Regex("""https?://[^\s"'<>]*(?:videro|embedorigin)[^\s"'<>]*""").findAll(html).forEach {
            embedUrls.add(it.value.replace("\\/", "/"))
        }

        var found = false
        for (embedUrl in embedUrls) {
            if (embedUrl.contains("embedorigin")) {
                if (resolveEmbedOrigin(embedUrl, data, callback)) found = true
            } else {
                if (loadExtractor(embedUrl, "$mainUrl/", subtitleCallback, callback)) found = true
            }
        }

        return found
    }

    private suspend fun resolveEmbedOrigin(
        embedUrl: String,
        referer: String,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val html = runCatching { app.get(embedUrl, referer = referer).text }.getOrNull() ?: return false
        val origin = Regex("""^(https?://[^/]+)""").find(embedUrl)?.groupValues?.get(1) ?: return false

        val directM3u8 = Regex("""https?://[^\s"'<>]+\.m3u8[^\s"'<>]*""").find(html)?.value
        if (!directM3u8.isNullOrBlank()) {
            callback.invoke(
                newExtractorLink(
                    source = "EmbedOrigin",
                    name = "EmbedOrigin",
                    url = directM3u8,
                    type = ExtractorLinkType.M3U8
                ) {
                    this.referer = "$origin/"
                    this.quality = Qualities.P1080.value
                }
            )
            return true
        }

        val videoId = Regex("""/embed/([a-zA-Z0-9_-]+)""").find(embedUrl)?.groupValues?.get(1)
            ?: Regex("""data-id=["']([^"']+)["']""").find(html)?.groupValues?.get(1)
            ?: return false

        val beatRes = runCatching {
            app.post(
                "$origin/app/v1/play/$videoId/beat",
                headers = mapOf(
                    "Referer" to embedUrl,
                    "Origin" to origin,
                    "X-Requested-With" to "XMLHttpRequest"
                )
            ).text
        }.getOrNull().orEmpty()

        val json = runCatching { JSONObject(beatRes) }.getOrNull()
        val streamUrl = json?.optString("url")?.ifBlank { null }
            ?: json?.optString("file")?.ifBlank { null }
            ?: Regex("""https?://[^\s"'<>]+\.(?:m3u8|mp4)[^\s"'<>]*""").find(beatRes)?.value
            ?: return false

        val isM3u8 = streamUrl.contains(".m3u8")
        callback.invoke(
            newExtractorLink(
                source = "EmbedOrigin",
                name = "EmbedOrigin",
                url = streamUrl,
                type = if (isM3u8) ExtractorLinkType.M3U8 else ExtractorLinkType.VIDEO
            ) {
                this.referer = "$origin/"
                this.quality = Qualities.P1080.value
            }
        )
        return true
    }
}
