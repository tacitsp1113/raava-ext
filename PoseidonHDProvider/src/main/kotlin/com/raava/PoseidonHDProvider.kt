package com.raava

import android.util.Base64
import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.loadExtractor
import org.json.JSONObject
import org.jsoup.nodes.Element

class PoseidonHDProvider : MainAPI() {
    override var mainUrl = "https://www.poseidonhd2.co"
    override var name = "PoseidonHD"
    override var lang = "mx"
    override val hasMainPage = true
    override val hasChromecastSupport = true
    override val hasDownloadSupport = true
    override val supportedTypes = setOf(TvType.Movie, TvType.TvSeries)

    override val mainPage = mainPageOf(
        "peliculas" to "Películas",
        "series" to "Series",
        "peliculas/estrenos" to "Estrenos"
    )

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val url = if (page <= 1) "$mainUrl/${request.data}" else "$mainUrl/${request.data}/page/$page"
        val doc = app.get(url, referer = "$mainUrl/").document
        val items = doc.select("li.TPostMv, article.TPost, div.MovieList li").mapNotNull { it.toSearchResult() }
        val hasNext = doc.selectFirst("a.next, a[rel=next], a[href*='/page/${page + 1}']") != null
        return newHomePageResponse(HomePageList(request.name, items, false), hasNext = hasNext)
    }

    private fun Element.toSearchResult(): SearchResponse? {
        val a = selectFirst("a[href]") ?: return null
        val href = fixUrl(a.attr("href"))
        val title = selectFirst(".Title, h2, h3")?.text()?.trim()
            ?: a.attr("title").ifBlank { null } ?: return null
        val poster = selectFirst("img")?.let {
            it.attr("data-src").ifBlank { it.attr("src") }
        }?.let { fixUrlNull(it) }
        val isSeries = href.contains("/serie/")
        return if (isSeries) {
            newTvSeriesSearchResponse(title, href, TvType.TvSeries) { this.posterUrl = poster }
        } else {
            newMovieSearchResponse(title, href, TvType.Movie) { this.posterUrl = poster }
        }
    }

    override suspend fun search(query: String): List<SearchResponse> {
        val encoded = java.net.URLEncoder.encode(query.trim(), "UTF-8")
        val doc = app.get("$mainUrl/search?q=$encoded", referer = "$mainUrl/").document
        return doc.select("li.TPostMv, article.TPost, div.MovieList li").mapNotNull { it.toSearchResult() }
    }

    override suspend fun load(url: String): LoadResponse? {
        val doc = app.get(url, referer = "$mainUrl/").document
        val nextJsonStr = doc.selectFirst("script#__NEXT_DATA__")?.data().orEmpty()
        val nextJson = runCatching { JSONObject(nextJsonStr) }.getOrNull()
        val pageProps = nextJson?.optJSONObject("props")?.optJSONObject("pageProps")

        val isSeries = url.contains("/serie/")
        if (isSeries) {
            val serieObj = pageProps?.optJSONObject("thisSerie") ?: pageProps?.optJSONObject("serie")
            val titles = serieObj?.optJSONObject("titles")
            val title = titles?.optString("name")?.ifBlank { null }
                ?: doc.selectFirst("h1")?.text()?.trim() ?: return null
            val plot = serieObj?.optString("overview") ?: doc.selectFirst(".Description p")?.text()
            val poster = serieObj?.optJSONObject("images")?.optString("poster")?.let { fixUrlNull(it) }
                ?: doc.selectFirst("figure img")?.attr("src")?.let { fixUrlNull(it) }
            val year = serieObj?.optString("releaseDate")?.take(4)?.toIntOrNull()

            val episodes = mutableListOf<Episode>()
            val seasonsArr = serieObj?.optJSONArray("seasons")
            if (seasonsArr != null) {
                for (i in 0 until seasonsArr.length()) {
                    val sObj = seasonsArr.optJSONObject(i) ?: continue
                    val sNum = sObj.optInt("number", 1)
                    val epsArr = sObj.optJSONArray("episodes") ?: continue
                    for (j in 0 until epsArr.length()) {
                        val ep = epsArr.optJSONObject(j) ?: continue
                        val epNum = ep.optInt("number", j + 1)
                        val epTitle = ep.optString("title", "Episodio $epNum")
                        val epImg = ep.optString("image").ifBlank { null }?.let { fixUrlNull(it) }
                        val epUrl = "${url.trimEnd('/')}/temporada/$sNum/episodio/$epNum"
                        episodes.add(
                            newEpisode(epUrl) {
                                this.name = epTitle
                                this.season = sNum
                                this.episode = epNum
                                this.posterUrl = epImg
                            }
                        )
                    }
                }
            }

            if (episodes.isEmpty()) {
                doc.select("a[href*=/temporada/][href*=/episodio/]").forEach { a ->
                    val epUrl = fixUrl(a.attr("href"))
                    val m = Regex("""/temporada/(\d+)/episodio/(\d+)""").find(epUrl)
                    val sNum = m?.groupValues?.get(1)?.toIntOrNull() ?: 1
                    val eNum = m?.groupValues?.get(2)?.toIntOrNull() ?: 1
                    episodes.add(newEpisode(epUrl) {
                        this.name = a.text().trim().ifBlank { "Episodio $eNum" }
                        this.season = sNum
                        this.episode = eNum
                    })
                }
            }

            return newTvSeriesLoadResponse(title, url, TvType.TvSeries, episodes) {
                this.posterUrl = poster
                this.plot = plot
                this.year = year
            }
        } else {
            val movObj = pageProps?.optJSONObject("thisMovie") ?: pageProps?.optJSONObject("movie")
            val titles = movObj?.optJSONObject("titles")
            val title = titles?.optString("name")?.ifBlank { null }
                ?: doc.selectFirst("h1")?.text()?.trim() ?: return null
            val plot = movObj?.optString("overview") ?: doc.selectFirst(".Description p")?.text()
            val poster = movObj?.optJSONObject("images")?.optString("poster")?.let { fixUrlNull(it) }
                ?: doc.selectFirst("figure img")?.attr("src")?.let { fixUrlNull(it) }
            val year = movObj?.optString("releaseDate")?.take(4)?.toIntOrNull()

            return newMovieLoadResponse(title, url, TvType.Movie, url) {
                this.posterUrl = poster
                this.plot = plot
                this.year = year
            }
        }
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val doc = app.get(data, referer = "$mainUrl/").document
        val nextJsonStr = doc.selectFirst("script#__NEXT_DATA__")?.data().orEmpty()
        val nextJson = runCatching { JSONObject(nextJsonStr) }.getOrNull() ?: return false
        val pageProps = nextJson.optJSONObject("props")?.optJSONObject("pageProps") ?: return false

        val videosObj = pageProps.optJSONObject("episode")?.optJSONObject("videos")
            ?: pageProps.optJSONObject("thisMovie")?.optJSONObject("videos")
            ?: pageProps.optJSONObject("movie")?.optJSONObject("videos")
            ?: return false

        val playerLinks = mutableListOf<String>()
        for (langKey in listOf("latino", "subtitulado", "castellano", "espanol")) {
            val arr = videosObj.optJSONArray(langKey) ?: continue
            for (i in 0 until arr.length()) {
                val item = arr.optJSONObject(i) ?: continue
                val result = item.optString("result", "")
                if (result.startsWith("http")) playerLinks.add(result)
            }
        }

        playerLinks.distinct().amap { playerUrl ->
            val targetUrl = unwrapPoseidon(playerUrl, data)
            if (targetUrl.startsWith("http")) {
                loadExtractor(targetUrl, data, subtitleCallback, callback)
            }
        }
        return true
    }

    private suspend fun unwrapPoseidon(playerUrl: String, referer: String): String {
        val res = app.get(playerUrl, referer = referer)
        if (res.url.startsWith("http") && !res.url.contains("poseidonhd2.co")) return res.url
        val html = res.text
        val mDirect =
            Regex("""(?:var|let|const)\s+url\s*=\s*['"](https?://[^'"]+)['"]""", RegexOption.IGNORE_CASE).find(html)?.groupValues?.get(1)
                ?: Regex("""window\.location(?:\.href)?\s*=\s*['"](https?://[^'"]+)['"]""", RegexOption.IGNORE_CASE).find(html)?.groupValues?.get(1)
                ?: Regex("""location\.replace\(\s*['"](https?://[^'"]+)['"]\s*\)""", RegexOption.IGNORE_CASE).find(html)?.groupValues?.get(1)
                ?: Regex("""<iframe[^>]+src=['"](https?://[^'"]+)['"]""", RegexOption.IGNORE_CASE).find(html)?.groupValues?.get(1)
        if (!mDirect.isNullOrBlank() && !mDirect.contains("poseidonhd2.co")) {
            return mDirect.replace("\\/", "/")
        }
        val b64 = Regex("""['"](aHR0c[A-Za-z0-9+/=]{16,})['"]""").find(html)?.groupValues?.get(1)
        if (!b64.isNullOrBlank()) {
            val dec = runCatching { String(Base64.decode(b64, Base64.DEFAULT), Charsets.UTF_8).trim() }.getOrNull()
            if (!dec.isNullOrBlank() && dec.startsWith("http") && !dec.contains("poseidonhd2.co")) return dec
        }
        return ""
    }
}
