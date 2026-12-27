package com.example.filmebro

import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.network.CloudflareKiller
import com.lagradost.cloudstream3.utils.*
import org.jsoup.Jsoup
import org.jsoup.nodes.Element
import java.net.URLDecoder
import java.net.URLEncoder
import java.util.Collections
import java.util.concurrent.atomic.AtomicBoolean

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
        val base = request.data.trimStart('/')
        val url = if (page <= 1) "$mainUrl/$base" else "$mainUrl/${base.trimEnd('/')}/page/$page/"

        val doc = app.get(url, interceptor = cfKiller).document
        val items = doc.select("main article").mapNotNull { it.toSearchResult() }

        return newHomePageResponse(
            list = HomePageList(request.name, items),
            hasNext = items.isNotEmpty()
        )
    }

    private fun Element.toSearchResult(): SearchResponse? {
        val linkEl = selectFirst("h3 a") ?: selectFirst("figure a") ?: return null
        val title = linkEl.text().trim().ifEmpty { linkEl.attr("title").trim() }
        val href = fixUrlNull(linkEl.attr("href")) ?: return null

        val imgEl = selectFirst("figure img")
        val posterUrl = fixUrlNull(
            imgEl?.attr("data-src")?.ifBlank { null }
                ?: imgEl?.attr("data-lazy-src")?.ifBlank { null }
                ?: imgEl?.attr("src")
        )
        val year = selectFirst("span[data-year]")?.attr("data-year")?.toIntOrNull()
        val score = Score.from10(selectFirst("span[data-rating]")?.attr("data-rating"))
        val dataType = selectFirst("span[data-type]")?.attr("data-type")?.lowercase()

        val type = when {
            dataType == "film" || href.contains("/filme/") -> TvType.Movie
            dataType == "anime" || href.contains("/anime/") || href.contains("/gen/anime/") -> TvType.Anime
            else -> TvType.TvSeries
        }

        return when (type) {
            TvType.Movie -> newMovieSearchResponse(title, href, TvType.Movie) {
                this.posterUrl = posterUrl
                this.year = year
                this.score = score
            }
            TvType.Anime -> newAnimeSearchResponse(title, href, TvType.Anime) {
                this.posterUrl = posterUrl
                this.score = score
            }
            else -> newTvSeriesSearchResponse(title, href, TvType.TvSeries) {
                this.posterUrl = posterUrl
                this.year = year
                this.score = score
            }
        }
    }

    override suspend fun search(query: String): List<SearchResponse> {
        val encoded = URLEncoder.encode(query.trim(), "UTF-8").replace("+", "%20")

        // 1. Ruta standard GET
        val getDoc = app.get("$mainUrl/search/$encoded/", interceptor = cfKiller).document
        val getResults = getDoc.select("main article").mapNotNull { it.toSearchResult() }
        if (getResults.isNotEmpty()) return getResults

        // 2. Fallback pe live-search AJAX
        val ajaxPath = getDoc.selectFirst("#search-input")?.attr("mishka-post")
            ?.ifBlank { null }
            ?: "/wp-admin/admin-ajax.php?action=3c75c29632506d6b17567e52d291f92e&handler=t6RLpiKcSvawnEsMc1vhaq8yOq57ahmzptEDPANsNTk"

        val ajaxResponse = app.post(
            url = fixUrl(ajaxPath),
            data = mapOf("search" to query),
            headers = mapOf(
                "Referer" to "$mainUrl/",
                "Origin" to mainUrl,
                "X-Requested-With" to "XMLHttpRequest",
                "Accept" to "text/html, application/json"
            ),
            interceptor = cfKiller
        ).text

        val ajaxDoc = Jsoup.parse(ajaxResponse.replace("\\/", "/"))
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

            val isAnime = url.contains("/anime/") || doc.select("a[href*='/gen/anime/']").isNotEmpty()
            val tvType = if (isAnime) TvType.Anime else TvType.TvSeries

            newTvSeriesLoadResponse(seriesTitle ?: pageTitle, url, tvType, episodes) {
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

        val postId = doc.selectFirst("section#post")?.attr("data-post-id")?.ifBlank { null }
            ?: Regex(""""post_id"\s*:\s*"([^"]+)"""").find(doc.html())?.groupValues?.getOrNull(1)
            ?: return false

        val ajaxPath = doc.selectFirst("button[data-player-play]")?.attr("mishka-post")
            ?.ifBlank { null }
            ?: "/wp-admin/admin-ajax.php?action=3c75c29632506d6b17567e52d291f92e&handler=-JK_ZGiWlMgeSvuRuh0trQ"
        val ajaxUrl = fixUrl(ajaxPath)

        val serverIndices = doc.select("div.players-buttons button[data-player-index]")
            .mapNotNull { it.attr("data-player-index").toIntOrNull() }
            .distinct()
            .ifEmpty { listOf(0, 1, 2) }

        val addedSubs = Collections.synchronizedSet(mutableSetOf<String>())
        val foundAnyLink = AtomicBoolean(false)

        serverIndices.amap { index ->
            try {
                val commonHeaders = mapOf(
                    "Referer" to data,
                    "Origin" to mainUrl,
                    "X-Requested-With" to "XMLHttpRequest",
                    "Accept" to "text/html, application/json"
                )

                // 1. Încearcă form-data (standard WordPress admin-ajax)
                var rawResponse = app.post(
                    url = ajaxUrl,
                    data = mapOf(
                        "post_id" to postId,
                        "player_index" to index.toString()
                    ),
                    headers = commonHeaders,
                    interceptor = cfKiller
                ).text

                var iframeSrc = extractIframeUrl(rawResponse)

                // 2. Fallback JSON exact ca în data-post-value dacă nu a venit iframe
                if (iframeSrc.isNullOrBlank()) {
                    rawResponse = app.post(
                        url = ajaxUrl,
                        json = mapOf(
                            "post_id" to postId,
                            "player_index" to index
                        ),
                        headers = commonHeaders,
                        interceptor = cfKiller
                    ).text
                    iframeSrc = extractIframeUrl(rawResponse)
                }

                if (iframeSrc.isNullOrBlank()) return@amap

                // Subtitrare pasată în query (?sub=...)
                Regex("""[?&]sub=([^&]+)""").find(iframeSrc)?.groupValues?.getOrNull(1)?.let { rawSub ->
                    val subUrl = URLDecoder.decode(rawSub, "UTF-8")
                    if (subUrl.startsWith("http") && addedSubs.add(subUrl)) {
                        subtitleCallback.invoke(newSubtitleFile(lang = "Română", url = subUrl))
                    }
                }

                // Vidmoly direct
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
                        ).forEach { link ->
                            foundAnyLink.set(true)
                            callback(link)
                        }
                        return@amap
                    }
                }

                // Încearcă mai întâi extractoarele globale direct pe iframeSrc
                var foundLinkForServer = false
                loadExtractor(iframeSrc, "$mainUrl/", subtitleCallback) { link ->
                    foundLinkForServer = true
                    foundAnyLink.set(true)
                    callback(link)
                }

                // Server 2 (Byse / byselapuix / ahetxy / bxpway) -> delegare dinamică spre StreamPlay
                if (!foundLinkForServer && isByseLike(iframeSrc)) {
                    val code = Regex("""/(?:e|mwi|d|v)/([a-zA-Z0-9]+)""")
                        .find(iframeSrc)?.groupValues?.getOrNull(1)

                    if (code != null) {
                        val byseExtractors = extractorApis.filter { api ->
                            val n = api.name.lowercase()
                            val u = api.mainUrl.lowercase()
                            n.contains("byse") || u.contains("byse") || n.contains("f16px") || u.contains("f16px")
                        }

                        for (extractor in byseExtractors) {
                            if (foundLinkForServer) break
                            val targetUrl = "${extractor.mainUrl.trimEnd('/')}/e/$code"

                            extractor.getSafeUrl(targetUrl, "$mainUrl/", subtitleCallback) { link ->
                                foundLinkForServer = true
                                foundAnyLink.set(true)
                                callback(link)
                            }

                            if (!foundLinkForServer) {
                                extractor.getSafeUrl(targetUrl, iframeSrc, subtitleCallback) { link ->
                                    foundLinkForServer = true
                                    foundAnyLink.set(true)
                                    callback(link)
                                }
                            }
                        }

                        // Fallback pe mirror-uri cunoscute
                        if (!foundLinkForServer) {
                            val mirrors = listOf(
                                "https://bysevepoin.com/e/$code",
                                "https://bysekoze.com/e/$code",
                                "https://bysebuho.com/e/$code",
                                "https://byse.sx/e/$code"
                            )
                            for (mirrorUrl in mirrors) {
                                if (foundLinkForServer) break
                                loadExtractor(mirrorUrl, "$mainUrl/", subtitleCallback) { link ->
                                    foundLinkForServer = true
                                    foundAnyLink.set(true)
                                    callback(link)
                                }
                            }
                        }
                    }
                }
            } catch (e: Exception) {
                e.printStackTrace()
            }
        }

        return foundAnyLink.get()
    }

    private fun extractIframeUrl(rawResponse: String): String? {
        val normalized = rawResponse.replace("\\/", "/")
        val iframe = Jsoup.parse(normalized).selectFirst("iframe")
        return iframe?.attr("src")?.trim()?.ifBlank { null }
            ?: iframe?.attr("data-src")?.trim()?.ifBlank { null }
            ?: Regex("""https?://[^\s"'<>]+/(?:e|embed|mwi|v)/[^\s"'<>]+""").find(normalized)?.value
    }

    private fun isByseLike(url: String): Boolean {
        val lower = url.lowercase()
        return lower.contains("byse") ||
            lower.contains("bxpway") ||
            lower.contains("ahetxy") ||
            lower.contains("f16px")
    }
}
