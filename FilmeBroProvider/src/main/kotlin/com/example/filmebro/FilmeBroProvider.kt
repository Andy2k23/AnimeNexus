package com.example.filmebro

import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.network.CloudflareKiller
import com.lagradost.cloudstream3.network.WebViewResolver
import com.lagradost.cloudstream3.utils.*
import org.jsoup.nodes.Element
import java.net.URLDecoder
import java.net.URLEncoder

class FilmeBroProvider : MainAPI() {
    override var mainUrl = "https://filmebro.com"
    override var name = "FilmeBro"
    override val hasMainPage = true
    override var lang = "ro"
    override val hasDownloadSupport = true
    override val supportedTypes = setOf(
        TvType.Movie,
        TvType.TvSeries,
        TvType.Anime
    )

    private val cfKiller by lazy { CloudflareKiller() }

    override val mainPage = mainPageOf(
        "filme/" to "Cele mai noi filme",
        "seriale/" to "Cele mai noi seriale",
        "episod/" to "Cele mai noi episoade",
        "gen/actiune/" to "Acțiune",
        "gen/animatie/" to "Animație",
        "gen/anime/" to "Anime",
        "gen/comedie/" to "Comedie",
        "gen/horror/" to "Horror",
        "gen/sci-fi/" to "Sci-Fi",
        "gen/thriller/" to "Thriller"
    )

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val url = if (page <= 1) {
            "$mainUrl/${request.data}"
        } else {
            "$mainUrl/${request.data}page/$page/"
        }

        val doc = app.get(url, interceptor = cfKiller).document
        val items = doc.select("main article").mapNotNull { it.toSearchResult() }

        return newHomePageResponse(
            list = HomePageList(request.name, items),
            hasNext = items.isNotEmpty()
        )
    }

    private fun Element.toSearchResult(): SearchResponse? {
        val linkEl = this.selectFirst("h3 a") ?: this.selectFirst("figure a") ?: return null
        val title = linkEl.text().trim().ifEmpty { linkEl.attr("title").trim() }
        val href = fixUrlNull(linkEl.attr("href")) ?: return null
        val posterUrl = fixUrlNull(
            this.selectFirst("figure img")?.attr("src")
                ?: this.selectFirst("figure img")?.attr("data-src")
        )
        val year = this.selectFirst("span[data-year]")?.attr("data-year")?.toIntOrNull()
        val score = Score.from10(this.selectFirst("span[data-rating]")?.attr("data-rating"))
        val dataType = this.selectFirst("span[data-type]")?.attr("data-type")?.lowercase()

        val isMovie = dataType == "film" || href.contains("/filme/")

        return if (isMovie) {
            newMovieSearchResponse(title, href, TvType.Movie) {
                this.posterUrl = posterUrl
                this.year = year
                this.score = score
            }
        } else {
            newTvSeriesSearchResponse(title, href, TvType.TvSeries) {
                this.posterUrl = posterUrl
                this.year = year
                this.score = score
            }
        }
    }

    override suspend fun search(query: String): List<SearchResponse> {
        val encoded = URLEncoder.encode(query, "UTF-8").replace("+", "%20")

        // 1. Ruta standard GET
        val getDoc = app.get("$mainUrl/search/$encoded/", interceptor = cfKiller).document
        val getResults = getDoc.select("main article").mapNotNull { it.toSearchResult() }
        if (getResults.isNotEmpty()) return getResults

        // 2. Fallback pe live-search AJAX
        val ajaxPath = getDoc.selectFirst("#search-input")?.attr("mishka-post")
            ?: "/wp-admin/admin-ajax.php?action=3c75c29632506d6b17567e52d291f92e&handler=t6RLpiKcSvawnEsMc1vhaq8yOq57ahmzptEDPANsNTk"

        val ajaxDoc = app.post(
            url = fixUrl(ajaxPath),
            data = mapOf("search" to query),
            headers = mapOf(
                "Referer" to "$mainUrl/",
                "Origin" to mainUrl,
                "Accept" to "text/html, application/json"
            ),
            interceptor = cfKiller
        ).document

        return ajaxDoc.select("article").mapNotNull { it.toSearchResult() }
    }

    override suspend fun load(url: String): LoadResponse? {
        val doc = app.get(url, interceptor = cfKiller).document
        val postSection = doc.selectFirst("section#post") ?: doc

        val seriesTitle = postSection.selectFirst("a[href*='/seriale/']")?.text()?.trim()
        val pageTitle = postSection.selectFirst("h1")?.text()?.trim()
            ?: doc.selectFirst("meta[property='og:title']")?.attr("content")?.trim()
            ?: return null

        val poster = fixUrlNull(postSection.selectFirst("figure img")?.attr("src"))
        val backgroundPoster = fixUrlNull(postSection.selectFirst("div[data-gallery] img")?.attr("src")) ?: poster
        val description = postSection.selectFirst("p")?.text()?.trim()

        val seasonContainers = doc.select("div[id^=season-]")

        return if (seasonContainers.isNotEmpty()) {
            val episodes = mutableListOf<Episode>()

            seasonContainers.forEach { seasonDiv ->
                val seasonNum = Regex("""season-(\d+)""").find(seasonDiv.id())
                    ?.groupValues?.getOrNull(1)?.toIntOrNull() ?: 1

                seasonDiv.select("a[href]").forEachIndexed { idx, epLink ->
                    val epUrl = fixUrl(epLink.attr("href"))
                    val epTitle = epLink.selectFirst("h4")?.text()?.trim()
                        ?: epLink.attr("title").trim()
                    val epPoster = fixUrlNull(epLink.selectFirst("img")?.attr("src"))
                    val epNum = Regex("""episodul[- ](\d+)""", RegexOption.IGNORE_CASE)
                        .find(epTitle)?.groupValues?.getOrNull(1)?.toIntOrNull()
                        ?: Regex("""episodul-(\d+)""", RegexOption.IGNORE_CASE)
                            .find(epUrl)?.groupValues?.getOrNull(1)?.toIntOrNull()
                        ?: (idx + 1)

                    episodes.add(
                        newEpisode(epUrl) {
                            this.name = epTitle
                            this.season = seasonNum
                            this.episode = epNum
                            this.posterUrl = epPoster
                        }
                    )
                }
            }

            newTvSeriesLoadResponse(seriesTitle ?: pageTitle, url, TvType.TvSeries, episodes) {
                this.posterUrl = poster
                this.backgroundPosterUrl = backgroundPoster
                this.plot = description
            }
        } else {
            newMovieLoadResponse(pageTitle, url, TvType.Movie, url) {
                this.posterUrl = poster
                this.backgroundPosterUrl = backgroundPoster
                this.plot = description
            }
        }
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val doc = app.get(data, interceptor = cfKiller).document

        val postId = doc.selectFirst("section#post")?.attr("data-post-id")
            ?: Regex(""""post_id"\s*:\s*"([^"]+)"""").find(doc.html())?.groupValues?.getOrNull(1)
            ?: return false

        val ajaxPath = doc.selectFirst("button[data-player-play]")?.attr("mishka-post")
            ?: "/wp-admin/admin-ajax.php?action=3c75c29632506d6b17567e52d291f92e&handler=-JK_ZGiWlMgeSvuRuh0trQ"
        val ajaxUrl = fixUrl(ajaxPath)

        val serverIndices = doc.select("div.players-buttons button[data-player-index]")
            .mapNotNull { it.attr("data-player-index").toIntOrNull() }
            .ifEmpty { listOf(0, 1, 2) }

        val addedSubs = mutableSetOf<String>()

        serverIndices.amap { index ->
            try {
                val response = app.post(
                    url = ajaxUrl,
                    data = mapOf(
                        "post_id" to postId,
                        "player_index" to index.toString()
                    ),
                    headers = mapOf(
                        "Referer" to data,
                        "Origin" to mainUrl,
                        "Accept" to "text/html, application/json"
                    ),
                    interceptor = cfKiller
                ).document

                val iframeSrc = response.selectFirst("iframe")?.attr("src")?.trim() ?: return@amap

                // 1. Extrage subtitrarea .vtt / .srt dacă e pasată în URL (?sub=...)
                Regex("""[?&]sub=([^&]+)""").find(iframeSrc)?.groupValues?.getOrNull(1)?.let { rawSub ->
                    val subUrl = URLDecoder.decode(rawSub, "UTF-8")
                    if (subUrl.startsWith("http") && addedSubs.add(subUrl)) {
                        subtitleCallback.invoke(
                            newSubtitleFile(
                                lang = "Română",
                                url = subUrl
                            )
                        )
                    }
                }

                // 2. Extracție directă pentru Vidmoly (.biz / .org / .to / .net)
                if (iframeSrc.contains("vidmoly.", ignoreCase = true)) {
                    val vidmolyHtml = app.get(
                        url = iframeSrc,
                        headers = mapOf("Referer" to "$mainUrl/")
                    ).text

                    val m3u8Url = Regex("""file\s*:\s*["'](https?://[^"']+\.m3u8[^"']*)["']""")
                        .find(vidmolyHtml)?.groupValues?.getOrNull(1)

                    if (!m3u8Url.isNullOrBlank()) {
                        M3u8Helper.generateM3u8(
                            source = "${this.name} - Vidmoly (Server ${index + 1})",
                            streamUrl = m3u8Url,
                            referer = iframeSrc.substringBefore("/embed-") + "/"
                        ).forEach(callback)
                        return@amap
                    }
                }

                // 3. Încearcă direct extractoarele globale (StreamPlay etc.)
                var extracted = loadExtractor(iframeSrc, "$mainUrl/", subtitleCallback, callback)

                // 4. Normalizare pentru oglinzile Byse (ex: byselapuix.com -> byse.sx / filemoon.sx)
                if (!extracted && (iframeSrc.contains("byse", ignoreCase = true) || iframeSrc.contains("bxpway", ignoreCase = true))) {
                    val path = iframeSrc.substringAfter("://").substringAfter("/", "")
                    if (path.isNotBlank()) {
                        extracted = loadExtractor("https://byse.sx/$path", "$mainUrl/", subtitleCallback, callback)
                        if (!extracted) {
                            extracted = loadExtractor("https://filemoon.sx/$path", "$mainUrl/", subtitleCallback, callback)
                        }
                    }
                }

                // 5. Fallback pe WebViewResolver dacă tot nu a fost rezolvat
                if (!extracted) {
                    val resolver = WebViewResolver(
                        interceptUrl = Regex("""(\.m3u8|\.mp4|master\.txt)""", RegexOption.IGNORE_CASE),
                        additionalUrls = listOf(Regex("""\.vtt(\?|$)""", RegexOption.IGNORE_CASE)),
                        timeout = 15_000L
                    )
                    val resolved = app.get(
                        url = iframeSrc,
                        referer = "$mainUrl/",
                        interceptor = resolver
                    )
                    val streamUrl = resolved.url
                    if (streamUrl.contains(".m3u8", ignoreCase = true) || streamUrl.contains(".mp4", ignoreCase = true)) {
                        callback.invoke(
                            newExtractorLink(
                                source = this.name,
                                name = "${this.name} (Server ${index + 1})",
                                url = streamUrl,
                                type = if (streamUrl.contains(".m3u8", ignoreCase = true)) ExtractorLinkType.M3U8 else ExtractorLinkType.VIDEO
                            ) {
                                this.referer = iframeSrc
                                this.quality = Qualities.Unknown.value
                            }
                        )
                    }
                }
            } catch (e: Exception) {
                e.printStackTrace()
            }
        }

        return true
    }
}
