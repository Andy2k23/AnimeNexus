package com.example.divxfilmeonline

import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.LoadResponse.Companion.addActors
import com.lagradost.cloudstream3.utils.*
import org.json.JSONArray
import org.json.JSONObject
import org.jsoup.nodes.Element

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

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val document = app.get(data).document
        val token = document.selectFirst("section.player")?.attr("data-token")
            ?.takeIf { it.isNotBlank() } ?: return false

        val response = app.post(
            url = "$mainUrl/ajax/ajax.php",
            data = mapOf("players_show" to token),
            headers = mapOf(
                "Referer" to data,
                "X-Requested-With" to "XMLHttpRequest"
            )
        ).text.trim()

        val links = mutableListOf<String>()
        try {
            if (response.startsWith("[")) {
                val arr = JSONArray(response)
                for (i in 0 until arr.length()) {
                    val link = arr.optJSONObject(i)?.optString("link")?.trim()
                    if (!link.isNullOrBlank()) links.add(link)
                }
            } else if (response.startsWith("{")) {
                val link = JSONObject(response).optString("link").trim()
                if (link.isNotBlank()) links.add(link)
            }
        } catch (_: Exception) {
            return false
        }

        var found = false
        for (embedUrl in links) {
            val fixedUrl = if (embedUrl.startsWith("//")) "https:$embedUrl" else embedUrl
            if (loadExtractor(fixedUrl, data, subtitleCallback, callback)) {
                found = true
            }
        }

        return found
    }
}
