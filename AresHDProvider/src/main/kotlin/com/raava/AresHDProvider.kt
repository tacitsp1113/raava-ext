package com.raava

import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.loadExtractor
import org.jsoup.nodes.Element

class AresHDProvider : MainAPI() {
    override var mainUrl = "https://areshd.com"
    override var name = "AresHD"
    override var lang = "mx"
    override val hasMainPage = true
    override val hasChromecastSupport = true
    override val hasDownloadSupport = true
    override val supportedTypes = setOf(TvType.Movie, TvType.TvSeries)

    override val mainPage = mainPageOf(
        "peliculas" to "Películas",
        "series" to "Series",
        "tendencias" to "Tendencias"
    )

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val url = if (page <= 1) "$mainUrl/${request.data}" else "$mainUrl/${request.data}/page/$page"
        val doc = app.get(url, referer = "$mainUrl/").document
        val items = doc.select("a.Posters-link").mapNotNull { it.toSearchResult() }
        val hasNext = doc.selectFirst("a.next, a[href*='/page/${page + 1}']") != null
        return newHomePageResponse(HomePageList(request.name, items, false), hasNext = hasNext)
    }

    private fun Element.toSearchResult(): SearchResponse? {
        val href = fixUrl(attr("href"))
        if (href.isBlank()) return null
        val title = selectFirst(".listing-content p")?.text()?.trim()
            ?: selectFirst("img")?.attr("alt")?.trim() ?: return null
        val poster = selectFirst("img")?.let {
            it.attr("data-src").ifBlank { it.attr("src") }
        }?.let { fixUrlNull(it) }
        return if (href.contains("/serie/")) {
            newTvSeriesSearchResponse(title, href, TvType.TvSeries) { this.posterUrl = poster }
        } else {
            newMovieSearchResponse(title, href, TvType.Movie) { this.posterUrl = poster }
        }
    }

    override suspend fun search(query: String): List<SearchResponse> {
        val q = java.net.URLEncoder.encode(query.trim(), "UTF-8")
        val doc = app.get("$mainUrl/search/$q", referer = "$mainUrl/").document
        return doc.select("a.Posters-link").mapNotNull { it.toSearchResult() }
    }

    override suspend fun load(url: String): LoadResponse? {
        val doc = app.get(url, referer = "$mainUrl/").document
        val title = doc.selectFirst("h1")?.text()?.trim() ?: return null
        val poster = doc.selectFirst("img.img-fluid, figure img, .poster img")?.attr("src")?.let { fixUrlNull(it) }
        val plot = doc.selectFirst("p.lead, .sinopsis, .description")?.text()?.trim()
        val year = Regex("""\b(19\d\d|20\d\d)\b""").find(doc.text())?.groupValues?.get(1)?.toIntOrNull()

        if (url.contains("/serie/")) {
            val slug = Regex("""/serie/([^/?#]+)""").find(url)?.groupValues?.get(1)
            val episodes = doc.select("a[href*='/episodio/']").mapIndexed { idx, a ->
                val epHref = fixUrl(a.attr("href"))
                val m = Regex("""temporada-(\d+)-episodio-(\d+)""").find(epHref)
                val sNum = m?.groupValues?.get(1)?.toIntOrNull() ?: 1
                val eNum = m?.groupValues?.get(2)?.toIntOrNull() ?: (idx + 1)
                newEpisode(epHref) {
                    this.name = a.text().trim().ifBlank { "Episodio $eNum" }
                    this.season = sNum
                    this.episode = eNum
                }
            }.ifEmpty {
                if (!slug.isNullOrBlank()) {
                    listOf(newEpisode("$mainUrl/episodio/$slug-temporada-1-episodio-1") {
                        this.season = 1
                        this.episode = 1
                    })
                } else emptyList()
            }
            return newTvSeriesLoadResponse(title, url, TvType.TvSeries, episodes) {
                this.posterUrl = poster
                this.plot = plot
                this.year = year
            }
        }

        return newMovieLoadResponse(title, url, TvType.Movie, url) {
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
        val doc = app.get(data, referer = "$mainUrl/").document
        val trUrls = doc.select("li.pres[data-tr]").mapNotNull { li ->
            val raw = li.attr("data-tr").trim()
            if (raw.isBlank()) null else fixUrl(raw)
        }.distinct()

        trUrls.amap { trUrl ->
            val html = app.get(trUrl, referer = data).text
            val embedUrl = Regex("""var\s+url\s*=\s*['"]([^'"]+)['"]""", RegexOption.IGNORE_CASE)
                .find(html)?.groupValues?.get(1)?.trim() ?: return@amap
            if (embedUrl.startsWith("http")) {
                loadExtractor(embedUrl, data, subtitleCallback, callback)
            }
        }
        return true
    }
}
