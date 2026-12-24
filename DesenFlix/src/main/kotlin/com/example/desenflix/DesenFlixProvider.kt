package com.example.desenflix

import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.network.WebViewResolver
import com.lagradost.cloudstream3.utils.*
import org.jsoup.nodes.Element
import java.net.URLEncoder

class DesenFlixProvider : MainAPI() {
    override var mainUrl = "https://desenflix.online"
    override var name = "DesenFlix"
    override val hasMainPage = true
    override var lang = "ro"
    override val supportedTypes = setOf(
        TvType.TvSeries,
        TvType.Movie,
        TvType.Cartoon,
        TvType.Anime
    )

    override val mainPage = mainPageOf(
        "$mainUrl/seriale/page/" to "Seriale",
        "$mainUrl/filme-dublate/page/" to "Filme Dublate",
        "$mainUrl/anime/page/" to "Anime"
    )

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val url = if (page == 1) request.data.removeSuffix("page/") else "${request.data}$page/"
        val document = app.get(url).document
        val home = document.select("a.dfx-pc").mapNotNull { it.toSearchResult() }
        return newHomePageResponse(request.name, home)
    }

    private fun Element.toSearchResult(): SearchResponse? {
        val href = fixUrlNull(this.attr("href")) ?: return null
        val title = this.selectFirst(".dfx-pc-title")?.text()?.trim()
            ?: this.selectFirst("img")?.attr("alt")?.trim()
            ?: return null
        val posterUrl = fixUrlNull(this.selectFirst("img")?.attr("src"))

        return newTvSeriesSearchResponse(title, href, TvType.TvSeries) {
            this.posterUrl = posterUrl
        }
    }

    override suspend fun search(query: String): List<SearchResponse> {
        val encodedQuery = URLEncoder.encode(query.trim(), "UTF-8")
        val document = app.get("$mainUrl/?s=$encodedQuery").document
        return document.select("a.dfx-pc").mapNotNull { it.toSearchResult() }
    }

    override suspend fun load(url: String): LoadResponse? {
        val document = app.get(url).document

        val title = document.selectFirst(".dfx-media-head h2")?.text()?.trim()
            ?: document.selectFirst("h1.entry-title")?.text()?.trim()
            ?: return null

        val poster = fixUrlNull(
            document.selectFirst("meta[property=og:image]")?.attr("content")
                ?: document.selectFirst(".dfx-media-poster img")?.attr("src")
        )

        val backdropStyle = document.selectFirst(".dfx-media-backdrop")?.attr("style").orEmpty()
        val backgroundPoster = Regex("""--dfx-media-backdrop-desktop:\s*url\(([^)]+)\)""")
            .find(backdropStyle)
            ?.groupValues?.getOrNull(1)
            ?.trim('"', '\'', ' ')

        val description = document.selectFirst(".dfx-media-overview")?.text()?.trim()
        val kicker = document.selectFirst(".dfx-media-kicker")?.text().orEmpty()
        val year = Regex("""\b(19|20)\d{2}\b""").find(kicker)?.value?.toIntOrNull()

        val chips = document.select(".dfx-media-chips span")
        val score = chips.firstOrNull()?.text()
            ?.replace("IMDb", "", ignoreCase = true)
            ?.trim()
            ?.let { Score.from10(it) }

        val tags = chips.getOrNull(1)?.text()
            ?.split(",")
            ?.map { it.trim() }
            ?.filter { it.isNotEmpty() }

        val recommendations = document.select(".dfx-rel-grid a.dfx-pc")
            .mapNotNull { it.toSearchResult() }

        val episodeElements = document.select("#dfx-episodes details.dfx-episode-card")

        return if (episodeElements.isNotEmpty()) {
            val episodes = mutableListOf<Episode>()
            var currentSeason = 1

            document.select("#dfx-episodes > *").forEach { el ->
                when {
                    el.hasClass("dfx-episode-season") -> {
                        currentSeason = Regex("""\d+""").find(el.text())?.value?.toIntOrNull()
                            ?: currentSeason
                    }
                    el.hasClass("dfx-episode-card") -> {
                        val embedUrl = el.attr("data-src").trim()
                        if (embedUrl.isNotEmpty()) {
                            val summaryText = el.selectFirst("summary")?.text()?.trim().orEmpty()
                            val dataTitle = el.attr("data-title").trim()
                            val epNum = Regex("""Episodul\s+(\d+)""", RegexOption.IGNORE_CASE)
                                .find(summaryText.ifEmpty { dataTitle })
                                ?.groupValues?.getOrNull(1)?.toIntOrNull()

                            val cleanName = summaryText
                                .replace(Regex("""^Episodul\s+\d+\s*[–-]\s*""", RegexOption.IGNORE_CASE), "")
                                .trim()
                                .ifEmpty { dataTitle }

                            episodes.add(
                                newEpisode("$url|$embedUrl") {
                                    this.name = cleanName
                                    this.season = currentSeason
                                    this.episode = epNum
                                }
                            )
                        }
                    }
                }
            }

            newTvSeriesLoadResponse(title, url, TvType.TvSeries, episodes) {
                this.posterUrl = poster
                this.backgroundPosterUrl = backgroundPoster
                this.plot = description
                this.year = year
                this.score = score
                this.tags = tags
                this.recommendations = recommendations
            }
        } else {
            val movieEmbed = document.selectFirst("iframe#dfx-main-player")
                ?.let { it.attr("data-dfx-player-src").ifEmpty { it.attr("src") } }
                ?.trim()
                ?: return null

            newMovieLoadResponse(title, url, TvType.Movie, "$url|$movieEmbed") {
                this.posterUrl = poster
                this.backgroundPosterUrl = backgroundPoster
                this.plot = description
                this.year = year
                this.score = score
                this.tags = tags
                this.recommendations = recommendations
            }
        }
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val parts = data.split("|", limit = 2)
        val pageUrl = parts.getOrNull(0)?.trim().orEmpty().ifEmpty { "$mainUrl/" }
        val embedUrl = parts.getOrNull(1)?.trim() ?: parts.getOrNull(0)?.trim().orEmpty()

        var foundLink = false

        // 1. Încearcă extractorul standard (pentru alte servere non-Byse)
        loadExtractor(embedUrl, "$mainUrl/", subtitleCallback) { link ->
            foundLink = true
            callback(link)
        }

        // 2. Încarcă pagina desenflix.online în WebView și injectează iframe-ul Byse cu referrerpolicy corect
        if (!foundLink && embedUrl.isNotEmpty()) {
            try {
                val safeEmbed = embedUrl.replace("'", "\\'")
                val resolver = WebViewResolver(
                    interceptUrl = Regex("""(\.m3u8|master\.txt)"""),
                    script = """
                        (function() {
                            if (window.__dfxInjected) return;
                            window.__dfxInjected = true;
                            document.body.innerHTML = '<iframe src="$safeEmbed" referrerpolicy="strict-origin-when-cross-origin" style="position:fixed;inset:0;width:100vw;height:100vh;border:0;" allow="autoplay; fullscreen; encrypted-media" allowfullscreen></iframe>';
                        })();
                    """.trimIndent(),
                    useOkhttp = false,
                    timeout = 25_000L
                )

                val response = app.get(pageUrl, interceptor = resolver)
                val streamUrl = response.url
                android.util.Log.d("DesenFlix", "WebView intercepted: $streamUrl")

                if (streamUrl.contains(".m3u8", ignoreCase = true) ||
                    streamUrl.contains("master.txt", ignoreCase = true)
                ) {
                    val m3u8Referer = response.headers["Referer"]
                        ?: response.headers["referer"]
                        ?: "https://ahetxy.org/"

                    M3u8Helper.generateM3u8(
                        source = name,
                        streamUrl = streamUrl,
                        referer = m3u8Referer
                    ).forEach { link ->
                        foundLink = true
                        callback(link)
                    }
                }
            } catch (e: Exception) {
                android.util.Log.e("DesenFlix", "WebView error: ${e.message}")
            }
        }

        return foundLink
    }
}
