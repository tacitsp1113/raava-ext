package com.raava

import com.lagradost.cloudstream3.SubtitleFile
import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.utils.ExtractorApi
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.M3u8Helper
import com.lagradost.cloudstream3.utils.fixUrl

class GoodstreamExtractor : ExtractorApi() {
    override var name = "Goodstream"
    override val mainUrl = "https://goodstream.one"
    override val requiresReferer = false

    override suspend fun getUrl(
        url: String,
        referer: String?,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ) {
        app.get(url).document.select("script").map { script ->
            if (script.data().contains(Regex("sources: \\[\\{file:"))) {
                val urlRegex = Regex("""file:\s*"([^"]+\.m3u8[^"]*)"""")
                urlRegex.find(script.data())?.groupValues?.get(1)?.let { link ->
                    M3u8Helper.generateM3u8(
                        this.name,
                        fixUrl(link),
                        "$mainUrl/",
                    ).forEach(callback)
                }
            }
        }
    }
}
