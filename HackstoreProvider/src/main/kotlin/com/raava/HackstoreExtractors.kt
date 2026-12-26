package com.raava

import android.util.Log
import com.lagradost.cloudstream3.SubtitleFile
import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.extractors.StreamWishExtractor
import com.lagradost.cloudstream3.utils.ExtractorApi
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.JsUnpacker
import com.lagradost.cloudstream3.utils.newExtractorLink

private val userAgent =
    "Mozilla/5.0 (Windows NT 10.0; Win64; x64; rv:157.0) Gecko/20100101 Firefox/157.0"

class VideoApp : ExtractorApi() {
    override val name            = "VideoApp"
    override val mainUrl         = "https://videoapp.zip"
    override val requiresReferer = false

    override suspend fun getUrl(
        url: String,
        referer: String?,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ) {
        val document = app.get(
            url,
            headers = mapOf("User-Agent" to userAgent)
        ).document

        val iframe   = document.selectFirst("iframe") ?: return
        val embedUrl = iframe.attr("src").ifEmpty { return }
        Log.d("Vimeos", "embedUrl=$embedUrl")
        VimeosExtractor().getUrl(embedUrl, url, subtitleCallback, callback)
    }
}

class Goodstream : ExtractorApi() {
    override val name            = "Goodstream"
    override val mainUrl         = "https://goodstream.one"
    override val requiresReferer = false

    override suspend fun getUrl(
        url: String,
        referer: String?,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ) {
        val html = app.get(
            url,
            headers = mapOf(
                "User-Agent" to userAgent,
                "Referer"    to (referer ?: "$mainUrl/")
            )
        ).text

        val m3u8 = Regex("""file:\s*["'](https?://[^"']+\.m3u8[^"']*)["']""").find(html)?.groupValues?.get(1)
            ?: return
        Log.d("Vimeos", "m3u8=$m3u8")

        callback(
            newExtractorLink(name, name, m3u8, ExtractorLinkType.M3U8) {
                this.referer = "$mainUrl/"
                this.headers = mapOf(
                    "User-Agent" to userAgent,
                    "Referer"    to "$mainUrl/"
                )
            }
        )
    }
}

class Hlswish : StreamWishExtractor() {
    override val name            = "Streamwish"
    override val mainUrl         = "https://hlswish.com"
    override val requiresReferer = true
}


fun fixHostsLinks(url: String): String {
    return url
        .replaceFirst(Regex("""https?://(?:www\.)?(?:repacklab\.com|fraudulentwelfare\.com|yodabox\.net|launchprivilege\.com|simpelt\.com|metatube\.cc|bigwarp\.io|audioclip\.net|playvoe\.com|voe-unblock\.com)"""), "https://voe.sx")
        .replaceFirst(Regex("""https?://(?:www\.)?(?:hglink\.to|swdyu\.com|cybervynx\.com|dumbalag\.com)"""), "https://streamwish.to")
        .replaceFirst(Regex("""https?://(?:www\.)?(?:mivalyo\.com|dinisglows\.com|dhtpre\.com)"""), "https://vidhidepro.com")
        .replaceFirst("https://filemoon.link", "https://filemoon.sx")
        .replaceFirst("https://sblona.com", "https://watchsb.com")
        .replaceFirst("https://lulu.st", "https://lulustream.com")
        .replaceFirst("https://uqload.io", "https://uqload.com")
        .replaceFirst("https://do7go.com", "https://dood.la")
}