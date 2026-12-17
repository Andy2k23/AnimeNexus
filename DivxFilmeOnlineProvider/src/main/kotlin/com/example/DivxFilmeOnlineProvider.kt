package com.example.divxfilmeonline

import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.LoadResponse.Companion.addActors
import com.lagradost.cloudstream3.network.WebViewResolver
import com.lagradost.cloudstream3.utils.*
import org.json.JSONArray
import org.json.JSONObject
import org.jsoup.nodes.Element
import java.net.URI
import java.net.URLDecoder

class DivxFilmeOnlineProvider : MainAPI() {
    override var mainUrl = "https://divxfilmeonlinehd.net"
    override var name = "DivXFilmeOnline"
    override val hasMainPage = true
    override var lang = "ro"
    override val supportedTypes = setOf(TvType.Movie, TvType.TvSeries)

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val document = app.get(mainUrl).document
        val homeLists = mutableListOf<HomePageList>()

        val sections = listOf(
            "Filme în tendințe" to "#grid-filme article.card",
            "Seriale în tendințe" to "#grid-seriale article.card",
            "Ultimele filme adăugate" to "#grid-ultimele-filme article.card",
            "Ultimele seriale adăugate" to "#grid-ultimele-seriale article.card"
        )

        for ((title, selector) in sections) {
            val items = document.select(selector).mapNotNull { it.toSearchResult() }
            if (items.isNotEmpty()) {
                homeLists.add(HomePageList(title, items))
            }
        }

        return newHomePageResponse(homeLists, hasNext = false)
    }

    private fun Element.toSearchResult(): SearchResponse? {
        val title = selectFirst("strong.title a")?.text()?.trim() ?: return null
        val href = fixUrl(selectFirst("a.poster")?.attr("href") ?: return null)
        val posterUrl = fixUrlNull(selectFirst("a.poster img")?.attr("src"))
        val quality = selectFirst("span.quality")?.text()?.trim()
        val year = selectFirst("span.year")?.text()?.trim()?.toIntOrNull()

        return if (href.contains("/serial/")) {
            newTvSeriesSearchResponse(title, href, TvType.TvSeries) {
                this.posterUrl = posterUrl
                this.year = year
            }
        } else {
            newMovieSearchResponse(title, href, TvType.Movie) {
                this.posterUrl = posterUrl
                this.year = year
                addQuality(quality ?: "")
            }
        }
    }

    override suspend fun search(query: String): List<SearchResponse> {
        val url = "$mainUrl/livesearch?q=${query.trim().replace(" ", "+")}"
        val document = app.get(url, headers = mapOf("X-Requested-With" to "XMLHttpRequest")).document

        return document.select("a.film, .film").mapNotNull { el ->
            val href = fixUrl(el.attr("href").ifBlank { el.selectFirst("a")?.attr("href") ?: return@mapNotNull null })
            val title = el.selectFirst(".film-name")?.text()?.trim() ?: return@mapNotNull null
            val posterUrl = fixUrlNull(el.selectFirst(".film-poster img")?.attr("src"))
            val quality = el.selectFirst(".quality")?.text()?.trim()

            if (href.contains("/serial/")) {
                newTvSeriesSearchResponse(title, href, TvType.TvSeries) {
                    this.posterUrl = posterUrl
                }
            } else {
                newMovieSearchResponse(title, href, TvType.Movie) {
                    this.posterUrl = posterUrl
                    addQuality(quality ?: "")
                }
            }
        }
    }

    override suspend fun load(url: String): LoadResponse? {
        val document = app.get(url).document

        val title = document.selectFirst(".details-body h2")?.text()?.trim()
            ?: document.selectFirst("h1")?.text()?.replace(Regex("Online Subtitrat.*", RegexOption.IGNORE_CASE), "")?.trim()
            ?: return null

        val poster = fixUrlNull(document.selectFirst("figure.poster img")?.attr("src"))
        val backdrop = fixUrlNull(document.selectFirst("meta[property=og:image]")?.attr("content"))
        val plot = document.selectFirst(".details-body > p")?.text()?.trim()
        val score = Score.from10(document.selectFirst(".rating span span")?.text()?.trim())

        val year = document.select(".meta dl").firstOrNull {
            it.selectFirst("dt")?.text()?.contains("An", ignoreCase = true) == true
        }?.selectFirst("dd")?.text()?.trim()?.toIntOrNull()

        val tags = document.select(".meta dl").firstOrNull {
            it.selectFirst("dt")?.text()?.contains("Genuri", ignoreCase = true) == true
        }?.select("dd a")?.map { it.text().trim() }

        val actors = document.select(".actors a").map { Actor(it.text().trim()) }

        val isSeries = url.contains("/serial/") || document.select("details.season").isNotEmpty()

        return if (isSeries) {
            val episodes = document.select("details.season article.ep-card").mapNotNull { ep ->
                val epUrl = fixUrl(ep.selectFirst("a.poster")?.attr("href") ?: return@mapNotNull null)
                val seasonNum = ep.attr("data-se").toIntOrNull()
                val epNum = ep.attr("data-ep-no").toIntOrNull()
                val epName = ep.attr("data-ep").ifBlank { null }
                val epDesc = ep.attr("data-ov").ifBlank { null }
                val epPoster = fixUrlNull(ep.attr("data-bd").ifBlank { ep.selectFirst("a.poster img")?.attr("src") })

                newEpisode(epUrl) {
                    this.name = epName
                    this.season = seasonNum
                    this.episode = epNum
                    this.description = epDesc
                    this.posterUrl = epPoster
                }
            }

            newTvSeriesLoadResponse(title, url, TvType.TvSeries, episodes) {
                this.posterUrl = poster
                this.backgroundPosterUrl = backdrop
                this.plot = plot
                this.year = year
                this.score = score
                this.tags = tags
                addActors(actors)
            }
        } else {
            newMovieLoadResponse(title, url, TvType.Movie, url) {
                this.posterUrl = poster
                this.backgroundPosterUrl = backdrop
                this.plot = plot
                this.year = year
                this.score = score
                this.tags = tags
                addActors(actors)
            }
        }
    }

    private suspend fun loadSubtitlesFromParam(embedUrl: String, subtitleCallback: (SubtitleFile) -> Unit) {
        val subParam = Regex("""(?:sub\.info|subget)=([^&]+)""").find(embedUrl)?.groupValues?.getOrNull(1)
            ?: return
        val subJsonUrl = try {
            URLDecoder.decode(subParam, "UTF-8")
        } catch (_: Exception) {
            subParam
        }

        try {
            val jsonText = app.get(subJsonUrl, referer = mainUrl).text.trim()
            if (jsonText.startsWith("[")) {
                val arr = JSONArray(jsonText)
                for (i in 0 until arr.length()) {
                    val obj = arr.optJSONObject(i) ?: continue
                    val file = obj.optString("file").ifBlank { obj.optString("url") }.trim()
                    val label = obj.optString("label").ifBlank { "Română" }.trim()
                    if (file.startsWith("http")) {
                        subtitleCallback.invoke(newSubtitleFile(label, file))
                    }
                }
            } else if (jsonText.startsWith("{")) {
                val obj = JSONObject(jsonText)
                val file = obj.optString("file").ifBlank { obj.optString("url") }.trim()
                val label = obj.optString("label").ifBlank { "Română" }.trim()
                if (file.startsWith("http")) {
                    subtitleCallback.invoke(newSubtitleFile(label, file))
                }
            }
        } catch (_: Exception) {
        }
    }

    private suspend fun extractFromEmbed(
        embedUrl: String,
        sourceName: String,
        pageUrl: String,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val m3u8Regex = Regex("""https?://[^\s"'<>\\]+?\.m3u8[^\s"'<>\\]*""")
        val candidates = mutableSetOf<String>()

        var currentOrigin = try {
            val uri = URI(embedUrl)
            "${uri.scheme}://${uri.host}/"
        } catch (_: Exception) {
            embedUrl
        }

        // 1. Extragere rapidă din HTML / JsUnpacker (Vidmoly etc.)
        try {
            val res = app.get(
                embedUrl,
                headers = mapOf(
                    "Referer" to pageUrl,
                    "Sec-Fetch-Dest" to "iframe",
                    "Sec-Fetch-Mode" to "navigate",
                    "Sec-Fetch-Site" to "cross-site"
                )
            )
            var html = res.text
            var currentUrl = res.url

            val innerIframe = Regex("""<iframe[^>]+src=["']((?:https?:)?//[^"']+)["']""", RegexOption.IGNORE_CASE)
                .find(html)?.groupValues?.getOrNull(1)
                ?.let { if (it.startsWith("//")) "https:$it" else it }

            if (innerIframe != null && !innerIframe.contains("google") && !innerIframe.contains("facebook")) {
                val innerRes = app.get(
                    innerIframe,
                    headers = mapOf(
                        "Referer" to currentUrl,
                        "Sec-Fetch-Dest" to "iframe",
                        "Sec-Fetch-Mode" to "navigate"
                    )
                )
                html = innerRes.text
                currentUrl = innerRes.url
            }

            currentOrigin = try {
                val uri = URI(currentUrl)
                "${uri.scheme}://${uri.host}/"
            } catch (_: Exception) {
                currentUrl
            }

            m3u8Regex.findAll(html).forEach { candidates.add(it.value.replace("\\/", "/")) }

            val unpacked = getAndUnpack(html)
            m3u8Regex.findAll(unpacked).forEach { candidates.add(it.value.replace("\\/", "/")) }
        } catch (_: Exception) {
        }

        // 2. Fallback cu WebViewResolver direct pe pagina divxfilmeonlinehd.net (păstrează iframe-ul real)
        if (candidates.isEmpty()) {
            try {
                val resolver = WebViewResolver(
                    interceptUrl = Regex("""(?:master|index)[^"' ]*\.m3u8"""),
                    script = """
                        (function() {
                            let clicked = false;
                            const timer = setInterval(() => {
                                const playBtn = document.getElementById('player-play');
                                if (playBtn && !clicked) {
                                    clicked = true;
                                    playBtn.click();
                                    clearInterval(timer);
                                }
                            }, 800);
                        })();
                    """.trimIndent(),
                    useOkhttp = false,
                    timeout = 20_000L
                )
                val resolved = app.get(
                    pageUrl,
                    interceptor = resolver
                )
                if (resolved.url.contains(".m3u8")) {
                    candidates.add(resolved.url)
                }
            } catch (_: Exception) {
            }
        }

        var found = false
        for (m3u8 in candidates) {
            try {
                M3u8Helper.generateM3u8(
                    source = sourceName,
                    streamUrl = m3u8,
                    referer = currentOrigin
                ).forEach { link ->
                    callback.invoke(link)
                    found = true
                }
            } catch (_: Exception) {
            }
        }
        return found
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val pageRes = app.get(data)
        val html = pageRes.text
        val document = pageRes.document

        val token = document.selectFirst("section.player")?.attr("data-token")
            ?.takeIf { it.isNotBlank() } ?: return false

        val postKey = Regex("""fd\.append\(\s*['"]([^'"]+)['"]\s*,\s*token\s*\)""")
            .find(html)?.groupValues?.getOrNull(1)
            ?: if (data.contains("/film/")) "players" else "players_show"

        val response = app.post(
            url = "$mainUrl/ajax/ajax.php",
            data = mapOf(postKey to token),
            headers = mapOf(
                "Referer" to data,
                "Origin" to mainUrl,
                "X-Requested-With" to "XMLHttpRequest"
            ),
            cookies = pageRes.cookies
        ).text.trim()

        val players = mutableListOf<Pair<String, String>>()
        try {
            if (response.startsWith("[")) {
                val arr = JSONArray(response)
                for (i in 0 until arr.length()) {
                    val obj = arr.optJSONObject(i) ?: continue
                    val link = obj.optString("link").trim()
                    val name = obj.optString("name").ifBlank { obj.optString("key") }.ifBlank { "Server ${i + 1}" }
                    if (link.isNotBlank()) players.add(name to link)
                }
            } else if (response.startsWith("{")) {
                val obj = JSONObject(response)
                val link = obj.optString("link").trim()
                val name = obj.optString("name").ifBlank { "Server" }
                if (link.isNotBlank()) players.add(name to link)
            }
        } catch (_: Exception) {
            return false
        }

        players.firstOrNull { (_, rawUrl) ->
            rawUrl.contains("sub.info=") || rawUrl.contains("subget=")
        }?.second?.let { rawUrl ->
            val fixedUrl = if (rawUrl.startsWith("//")) "https:$rawUrl" else rawUrl
            loadSubtitlesFromParam(fixedUrl, subtitleCallback)
        }

        var found = false

        players.amap { (serverName, rawUrl) ->
            val fixedUrl = if (rawUrl.startsWith("//")) "https:$rawUrl" else rawUrl

            if (extractFromEmbed(fixedUrl, serverName, data, callback)) {
                found = true
            } else if (loadExtractor(fixedUrl, data, subtitleCallback, callback)) {
                found = true
            }
        }

        return found
    }
}
