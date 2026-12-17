package com.animenexus

import android.content.SharedPreferences
import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.LoadResponse.Companion.addMalId
import com.lagradost.cloudstream3.utils.*
import org.json.JSONObject
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit

class AnimeNexusProvider(private val prefs: SharedPreferences) : MainAPI() {
    override var mainUrl = "https://anime-nexus.io"
    override var name = "AnimeNexus"
    override val hasMainPage = true
    override var lang = "ro"
    override val supportedTypes = setOf(TvType.Anime)

    companion object {
        private val watchScheduler = Executors.newSingleThreadScheduledExecutor()
        @Volatile
        private var pendingWatchTask: ScheduledFuture<*>? = null

        @Volatile
        private var sessionCookies: Map<String, String> = emptyMap()
        @Volatile
        private var cachedSeries: List<NexusSeries>? = null
        private val cachedDocs = ConcurrentHashMap<String, Document>()

        fun clearSession() {
            sessionCookies = emptyMap()
            cachedSeries = null
            cachedDocs.clear()
        }
    }

    data class NexusSeries(
        val name: String,
        val link: String,
        val picture: String?,
        val date: String,
        val seenAmount: Long,
        val seriesRating: Double
    )

    override val mainPage = mainPageOf(
        "newest" to "Cele mai noi",
        "popular" to "Cele mai populare",
        "top_rated" to "Cel mai bun scor",
        "all" to "Toate Anime-urile (A-Z)"
    )

    private fun loadSavedCookies(): Map<String, String> {
        val raw = prefs.getString("saved_cookies", null) ?: return emptyMap()
        return try {
            val json = JSONObject(raw)
            val map = mutableMapOf<String, String>()
            val keys = json.keys()
            while (keys.hasNext()) {
                val k = keys.next()
                val v = json.optString(k, "")
                if (v.isNotBlank() && v != "deleted") {
                    map[k] = v
                }
            }
            map
        } catch (_: Exception) {
            emptyMap()
        }
    }

    private fun saveCookies(cookies: Map<String, String>) {
        val clean = cookies.filterValues { it.isNotBlank() && it != "deleted" }
        prefs.edit().putString("saved_cookies", JSONObject(clean).toString()).apply()
    }

    private suspend fun getSessionCookies(forceRefresh: Boolean = false): Map<String, String> {
        if (!forceRefresh) {
            val current = sessionCookies
            if (current.isNotEmpty()) return current
            val saved = loadSavedCookies()
            if (saved.isNotEmpty()) {
                sessionCookies = saved
                return saved
            }
        }

        val username = prefs.getString("username", "")?.trim().orEmpty()
        val password = prefs.getString("password", "").orEmpty()

        if (username.isBlank() || password.isBlank()) {
            throw ErrorLoadingException("Configurează contul din Settings -> Extensions -> AnimeNexus (rotița de setări).")
        }

        val initCookies = app.get("$mainUrl/").cookies
        val loginRes = app.post(
            "$mainUrl/nexus/login_account",
            data = mapOf(
                "referer" to "$mainUrl/",
                "loginUsername" to username,
                "loginPassword" to password,
                "loginRememberme" to "on"
            ),
            headers = mapOf(
                "Origin" to mainUrl,
                "Referer" to "$mainUrl/",
                "X-Requested-With" to "XMLHttpRequest"
            ),
            cookies = initCookies,
            allowRedirects = false
        )

        val merged = (initCookies + loginRes.cookies)
            .filterValues { it.isNotBlank() && it != "deleted" }

        val portalRes = app.get(
            "$mainUrl/nexus/portal-serii/anime",
            headers = mapOf("Referer" to "$mainUrl/"),
            cookies = merged
        )

        val finalCookies = (merged + portalRes.cookies)
            .filterValues { it.isNotBlank() && it != "deleted" }

        sessionCookies = finalCookies
        saveCookies(finalCookies)
        return finalCookies
    }

    private suspend fun getSeriesDoc(url: String, cookies: Map<String, String>): Document {
        val key = url.trimEnd('/')
        cachedDocs[key]?.let { return it }
        val doc = app.get(url, cookies = cookies).document
        cachedDocs[key] = doc
        return doc
    }

    private suspend fun fetchSeriesJson(cookies: Map<String, String>): String {
        val headers = mapOf(
            "Origin" to mainUrl,
            "Accept" to "application/json, text/javascript, */*; q=0.01",
            "X-Requested-With" to "XMLHttpRequest",
            "Referer" to "$mainUrl/nexus/portal-serii/anime"
        )
        return app.post(
            "$mainUrl/nexus/series_portal/full_data",
            data = mapOf("type" to "anime"),
            headers = headers,
            cookies = cookies
        ).text.trim()
    }

    private suspend fun getAllSeries(): List<NexusSeries> {
        cachedSeries?.let { if (it.isNotEmpty()) return it }

        var responseText = ""
        for (attempt in 1..3) {
            val cookies = getSessionCookies(forceRefresh = attempt > 1)
            responseText = fetchSeriesJson(cookies)
            if (responseText.startsWith("{")) break
        }

        if (!responseText.startsWith("{")) {
            clearSession()
            prefs.edit().remove("saved_cookies").apply()
            throw ErrorLoadingException("Răspuns non-JSON: ${responseText.take(150)}")
        }

        val json = JSONObject(responseText)
        val arr = json.optJSONArray("response")
        if (arr == null || arr.length() == 0) {
            clearSession()
            prefs.edit().remove("saved_cookies").apply()
            throw ErrorLoadingException("JSON fără listă: ${responseText.take(200)}")
        }

        val list = mutableListOf<NexusSeries>()
        for (i in 0 until arr.length()) {
            val obj = arr.optJSONObject(i) ?: continue
            val name = obj.optString("name", "")
            val link = obj.optString("link", "")
            if (name.isBlank() || link.isBlank()) continue

            val picture = obj.optString("picture", "").ifBlank { null }
            val date = obj.optString("date", "")
            val seenAmount = obj.optString("seen_amount", "0").toLongOrNull() ?: 0L
            val seriesRating = obj.optDouble("series_rating", 0.0).let { if (it.isNaN()) 0.0 else it }

            list.add(NexusSeries(name, link, picture, date, seenAmount, seriesRating))
        }

        if (list.isNotEmpty()) {
            cachedSeries = list
        }
        return list
    }

    private fun NexusSeries.toSearchResult(): SearchResponse {
        val title = this.name.replace("✓", "").replace("🕒", "").trim()
        val href = "$mainUrl/nexus/anime/${this.link}"
        val poster = this.picture?.replace("http://", "https://")

        return newAnimeSearchResponse(title, href, TvType.Anime) {
            this.posterUrl = poster
        }
    }

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val allSeries = getAllSeries()
        val sorted = when (request.data) {
            "newest" -> allSeries.sortedByDescending { it.date }
            "popular" -> allSeries.sortedByDescending { it.seenAmount }
            "top_rated" -> allSeries.sortedByDescending { it.seriesRating }
            else -> allSeries
        }

        val pageSize = 40
        val start = (page - 1) * pageSize
        if (start >= sorted.size) {
            return newHomePageResponse(request.name, emptyList(), hasNext = false)
        }

        val items = sorted.drop(start).take(pageSize).map { it.toSearchResult() }
        return newHomePageResponse(request.name, items, hasNext = start + pageSize < sorted.size)
    }

    override suspend fun search(query: String): List<SearchResponse> {
        val allSeries = getAllSeries()
        return allSeries
            .filter { it.name.contains(query, ignoreCase = true) }
            .take(50)
            .map { it.toSearchResult() }
    }

    private fun findInfoValueElement(doc: Document, labelPrefix: String): Element? {
        val labelEl = doc.select("div.bold, strong, b, dt").firstOrNull {
            it.ownText().trim().startsWith(labelPrefix, ignoreCase = true) ||
                it.text().trim().startsWith(labelPrefix, ignoreCase = true)
        } ?: return null

        labelEl.nextElementSibling()?.let { return it }

        val parentRow = labelEl.parent()
        val children = parentRow?.children()
        if (children != null && children.size >= 2) {
            val idx = children.indexOf(labelEl)
            if (idx in 0 until children.size - 1) {
                return children[idx + 1]
            }
        }
        return null
    }

    private fun extractMalId(doc: Document): Int? {
        val malHref = doc.selectFirst("a[href*=myanimelist.net/anime/]")?.attr("href")
            ?: findInfoValueElement(doc, "Link extern")?.text()
            ?: return null

        return Regex("""myanimelist\.net/anime/(\d+)""")
            .find(malHref)
            ?.groupValues
            ?.getOrNull(1)
            ?.toIntOrNull()
    }

    private fun parseEpisodes(
        doc: Document,
        seasonNumber: Int
    ): List<Episode> {
        return doc.select("div.episode-list a.btn.text-primary, div.episode-list a.btn.text-danger")
            .mapIndexed { index, el ->
                val epHref = fixUrl(el.attr("href"))
                val epText = el.text().trim()
                val epNum = epText.substringBefore(" -").trim().toIntOrNull() ?: (index + 1)

                val isFiller = el.hasClass("text-danger")
                val prefix = if (isFiller) "[FILLER] " else ""

                newEpisode(epHref) {
                    this.name = "$prefix$epText"
                    this.season = seasonNumber
                    this.episode = epNum
                }
            }
    }

    override suspend fun load(url: String): LoadResponse {
        val cookies = getSessionCookies()
        val doc = getSeriesDoc(url, cookies)

        // 1. Calculam numarul sezonului curent numarand pasii inapoi pe "Serie anterioara",
        //    FARA sa inlocuim pagina curenta cu Sezonul 1.
        var tempDoc = doc
        val visitedBack = mutableSetOf(url.trimEnd('/'))
        var stepsBack = 0

        while (stepsBack < 10) {
            val prevEl = findInfoValueElement(tempDoc, "Serie anterioar")
                ?: findInfoValueElement(tempDoc, "Serie precedent")
            val prevHref = prevEl?.selectFirst("a[href]")?.attr("href")?.let { fixUrl(it) } ?: break
            val normalized = prevHref.trimEnd('/')
            if (normalized in visitedBack) break
            visitedBack.add(normalized)

            try {
                tempDoc = getSeriesDoc(prevHref, cookies)
                stepsBack++
            } catch (_: Exception) {
                break
            }
        }

        val currentSeason = stepsBack + 1

        // 2. Metadatele si MAL ID-ul strict ale sezonului curent
        val title = doc.selectFirst("div.page-title h1, h1")?.text()?.trim() ?: "Necunoscut"
        val poster = fixUrlNull(doc.selectFirst("img.series-frame-image")?.attr("src"))
        val malId = extractMalId(doc)

        val plot = findInfoValueElement(doc, "Descriere")?.text()?.trim()

        val genres = findInfoValueElement(doc, "Genuri")?.text()
            ?.split(",")
            ?.map { it.trim() }
            ?.filter { it.isNotBlank() }
            .orEmpty()

        val themes = findInfoValueElement(doc, "Teme")?.text()
            ?.split(",")
            ?.map { it.trim() }
            ?.filter { it.isNotBlank() }
            .orEmpty()

        val tags = (genres + themes).distinct()

        val year = findInfoValueElement(doc, "Data lans")?.text()
            ?.let { Regex("""\b(19\d{2}|20\d{2})\b""").find(it)?.value?.toIntOrNull() }

        val duration = findInfoValueElement(doc, "Durat")?.text()
            ?.let { Regex("""\d+""").find(it)?.value?.toIntOrNull() }

        // 3. Episoadele strict ale acestui sezon, marcate cu numarul corect de sezon
        val episodes = parseEpisodes(doc, seasonNumber = currentSeason)

        // 4. Legaturi rapide catre Serie anterioara, Serie urmatoare si Serii alternative (cu poster din cache)
        val relatedList = mutableListOf<SearchResponse>()
        val addedUrls = mutableSetOf(url.trimEnd('/'))

        fun addRelatedFromLabel(labelPrefix: String, tagPrefix: String = "") {
            findInfoValueElement(doc, labelPrefix)
                ?.select("a[href]")
                ?.forEach { a ->
                    val relHref = fixUrl(a.attr("href"))
                    val normalized = relHref.trimEnd('/')
                    val relTitle = a.text().trim()
                    if (relTitle.isNotBlank() && relHref.contains("/nexus/") && normalized !in addedUrls) {
                        addedUrls.add(normalized)
                        val displayTitle = if (tagPrefix.isNotBlank()) "$tagPrefix $relTitle" else relTitle
                        val slug = relHref.substringAfter("/nexus/anime/").substringBefore("/").trim()
                        val relPoster = cachedSeries
                            ?.firstOrNull { it.link.equals(slug, ignoreCase = true) }
                            ?.picture
                            ?.replace("http://", "https://")

                        relatedList.add(
                            newAnimeSearchResponse(displayTitle, relHref, TvType.Anime) {
                                this.posterUrl = relPoster
                            }
                        )
                    }
                }
        }

        addRelatedFromLabel("Serie anterioar", "[Anterior]")
        addRelatedFromLabel("Serie precedent", "[Anterior]")
        addRelatedFromLabel("Serie urm", "[Următor]")
        addRelatedFromLabel("Serii alternative")

        return newAnimeLoadResponse(title, url, TvType.Anime) {
            this.posterUrl = poster
            this.plot = plot
            this.tags = tags
            this.year = year
            this.duration = duration
            this.recommendations = relatedList
            addMalId(malId)
            addEpisodes(DubStatus.Subbed, episodes)
        }
    }

    private fun scheduleMarkEpisodeWatched(
        doc: Document,
        episodeUrl: String,
        cookies: Map<String, String>,
        delayMinutes: Long = 10L
    ) {
        try {
            val html = doc.html()

            fun extractParam(vararg names: String): String? {
                for (n in names) {
                    Regex("""$n\s*[:=]\s*['"]([^'"]+)['"]""").find(html)?.groupValues?.getOrNull(1)?.let {
                        if (it.isNotBlank()) return it.trim()
                    }
                    Regex("""$n\s*[:=]\s*(\d+)""").find(html)?.groupValues?.getOrNull(1)?.let {
                        if (it.isNotBlank()) return it.trim()
                    }
                    doc.selectFirst("input[name=$n], #$n")?.attr("value")?.trim()?.let {
                        if (it.isNotBlank()) return it
                    }
                }
                return null
            }

            val seriesId = extractParam("watchedSeriesId", "seriesId", "series_id") ?: return
            val seriesLink = extractParam("watchedLink", "seriesLink", "series_link")
                ?: Regex("""/nexus/anime/([^/]+)""").find(episodeUrl)?.groupValues?.getOrNull(1)
                ?: return
            val epNumber = extractParam("watchedNumber", "episodeNumber", "ep_number")
                ?: Regex("""(\d+)(?:/?$|\?)""").find(episodeUrl)?.groupValues?.getOrNull(1)
                ?: return
            val seriesName = extractParam("watchedSeriesName", "seriesName", "series_name")
                ?: doc.selectFirst("div.page-title h1, h1")?.text()?.substringBefore(" -")?.trim()
                ?: ""

            // Anuleaza timer-ul anterior daca ai schimbat episodul intre timp
            pendingWatchTask?.cancel(false)

            val cookieHeader = cookies.entries.joinToString("; ") { "${it.key}=${it.value}" }
            val formBody = listOf(
                "watchedSeriesId" to seriesId,
                "watchedLink" to seriesLink,
                "watchedNumber" to epNumber,
                "watchedSeriesName" to seriesName,
                "manual" to "0"
            ).joinToString("&") { (k, v) ->
                "${URLEncoder.encode(k, "UTF-8")}=${URLEncoder.encode(v, "UTF-8")}"
            }

            pendingWatchTask = watchScheduler.schedule({
                try {
                    val conn = URL("$mainUrl/nexus/ep_seen/watched_episode").openConnection() as HttpURLConnection
                    conn.requestMethod = "POST"
                    conn.doOutput = true
                    conn.connectTimeout = 10000
                    conn.readTimeout = 10000
                    conn.setRequestProperty("Content-Type", "application/x-www-form-urlencoded; charset=UTF-8")
                    conn.setRequestProperty("Origin", mainUrl)
                    conn.setRequestProperty("Referer", episodeUrl)
                    conn.setRequestProperty("X-Requested-With", "XMLHttpRequest")
                    if (cookieHeader.isNotBlank()) {
                        conn.setRequestProperty("Cookie", cookieHeader)
                    }
                    conn.outputStream.use { it.write(formBody.toByteArray(Charsets.UTF_8)) }
                    conn.responseCode
                    conn.disconnect()
                } catch (_: Exception) {
                }
            }, delayMinutes, TimeUnit.MINUTES)
        } catch (_: Exception) {
        }
    }

    private suspend fun extractMp4Upload(
        embedUrl: String,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val doc = app.get(
            url = embedUrl,
            referer = "$mainUrl/"
        ).document

        val videoUrl = doc.selectFirst("video[src]")?.attr("src")
            ?.takeIf { it.isNotBlank() }
            ?: Regex("""src="(https?://[^"]+\.mp4[^"]*)"""")
                .find(doc.html())
                ?.groupValues
                ?.getOrNull(1)
            ?: return false

        callback.invoke(
            newExtractorLink(
                source = "Mp4Upload",
                name = "Mp4Upload",
                url = videoUrl,
                type = ExtractorLinkType.VIDEO
            ) {
                this.referer = "https://www.mp4upload.com/"
                this.quality = Qualities.Unknown.value
            }
        )
        return true
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val cookies = getSessionCookies()
        val doc = app.get(data, cookies = cookies).document

        scheduleMarkEpisodeWatched(doc, data, cookies, delayMinutes = 10L)

        val iframeUrls = doc.select("div.iframe_source iframe, iframe")
            .mapNotNull { iframe ->
                val raw = iframe.attr("data-src").ifBlank { iframe.attr("src") }.trim()
                if (raw.isNotBlank()) fixUrl(raw) else null
            }

        val mp4RegexUrls = Regex("""https?://(?:www\.)?mp4upload\.com/embed-[a-zA-Z0-9]+\.html""")
            .findAll(doc.html())
            .map { it.value }
            .toList()

        val allUrls = (iframeUrls + mp4RegexUrls).distinct()

        allUrls.amap { url ->
            try {
                if (url.contains("mp4upload.com", ignoreCase = true)) {
                    val extracted = extractMp4Upload(url, callback)
                    if (!extracted) {
                        loadExtractor(url, "$mainUrl/", subtitleCallback, callback)
                    }
                } else {
                    loadExtractor(url, "$mainUrl/", subtitleCallback, callback)
                }
            } catch (_: Exception) {
            }
        }
        return true
    }
}
