package com.example.desenflix

import android.util.Base64
import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.LoadResponse.Companion.addImdbId
import com.lagradost.cloudstream3.LoadResponse.Companion.addMalId
import com.lagradost.cloudstream3.utils.*
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import java.math.BigInteger
import java.net.URI
import java.net.URLEncoder
import java.security.KeyPairGenerator
import java.security.Signature
import java.security.interfaces.ECPublicKey
import java.security.spec.ECGenParameterSpec
import java.util.concurrent.ConcurrentHashMap
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec
import kotlin.math.abs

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

    private val imdbCache = ConcurrentHashMap<String, String>()
    private val malCache = ConcurrentHashMap<String, Int>()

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

        val isAnime = url.contains("/anime/", ignoreCase = true) ||
            tags?.any { it.equals("Anime", ignoreCase = true) } == true

        // Extragem direct din HTML (0 ms): IMDb ID și titlul original (alternateName)
        val (pageImdbId, alternateName) = extractSchemaAndLinks(document)

        val episodeElements = document.select("#dfx-episodes details.dfx-episode-card")

        return if (episodeElements.isNotEmpty()) {
            val episodes = mutableListOf<Episode>()
            var currentSeason = 1
            var firstEmbedUrl: String? = null

            document.select("#dfx-episodes > *").forEach { el ->
                when {
                    el.hasClass("dfx-episode-season") -> {
                        currentSeason = Regex("""\d+""").find(el.text())?.value?.toIntOrNull()
                            ?: currentSeason
                    }
                    el.hasClass("dfx-episode-card") -> {
                        val embedUrl = el.attr("data-src").trim()
                        if (embedUrl.isNotEmpty()) {
                            if (firstEmbedUrl == null) firstEmbedUrl = embedUrl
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

            val cleanTitle = cleanTitleForLookup(title)
            val slugTitle = extractTitleFromEmbedSlug(firstEmbedUrl)
            val imdbId = pageImdbId ?: lookupImdbId(alternateName ?: cleanTitle, slugTitle, year, isMovie = false)
            val malId = if (isAnime) lookupMalId(alternateName ?: cleanTitle, slugTitle, year) else null

            newTvSeriesLoadResponse(
                title,
                url,
                if (isAnime) TvType.Anime else TvType.TvSeries,
                episodes
            ) {
                this.posterUrl = poster
                this.backgroundPosterUrl = backgroundPoster
                this.plot = description
                this.year = year
                this.score = score
                this.tags = tags
                this.recommendations = recommendations
                if (!imdbId.isNullOrBlank()) addImdbId(imdbId)
                if (malId != null) addMalId(malId)
            }
        } else {
            val movieEmbed = document.selectFirst("iframe#dfx-main-player")
                ?.let { it.attr("data-dfx-player-src").ifEmpty { it.attr("src") } }
                ?.trim()
                ?: return null

            val cleanTitle = cleanTitleForLookup(title)
            val slugTitle = extractTitleFromEmbedSlug(movieEmbed)
            val imdbId = pageImdbId ?: lookupImdbId(alternateName ?: cleanTitle, slugTitle, year, isMovie = true)

            newMovieLoadResponse(title, url, TvType.Movie, "$url|$movieEmbed") {
                this.posterUrl = poster
                this.backgroundPosterUrl = backgroundPoster
                this.plot = description
                this.year = year
                this.score = score
                this.tags = tags
                this.recommendations = recommendations
                if (!imdbId.isNullOrBlank()) addImdbId(imdbId)
            }
        }
    }

    // ==================== METADATA EXTRACTION (SKIP INTRO) ====================

    private fun extractSchemaAndLinks(document: Document): Pair<String?, String?> {
        var imdbId: String? = null
        var alternateName: String? = null

        // 1. Direct din .dfx-media-links (ex. https://www.imdb.com/title/tt0417299/)
        val imdbHref = document.selectFirst(".dfx-media-links a[href*=imdb.com/title/]")?.attr("href")
        if (!imdbHref.isNullOrBlank()) {
            imdbId = Regex("""tt\d+""").find(imdbHref)?.value
        }

        // 2. Din JSON-LD #dfx-media-schema (alternateName + sameAs)
        val schemaText = document.selectFirst("script#dfx-media-schema")?.data()?.trim()
        if (!schemaText.isNullOrBlank()) {
            try {
                val json = JSONObject(schemaText)
                alternateName = json.optString("alternateName").trim().ifEmpty { null }
                if (imdbId == null) {
                    val sameAs = json.optJSONArray("sameAs")
                    if (sameAs != null) {
                        for (i in 0 until sameAs.length()) {
                            val link = sameAs.optString(i)
                            if (link.contains("imdb.com/title/")) {
                                imdbId = Regex("""tt\d+""").find(link)?.value
                                if (imdbId != null) break
                            }
                        }
                    }
                }
            } catch (_: Exception) {
            }
        }

        return imdbId to alternateName
    }

    private fun cleanTitleForLookup(raw: String): String {
        return raw
            .replace(Regex("""\((?:Dublat|Subtitrat)[^)]*\)""", RegexOption.IGNORE_CASE), "")
            .replace(Regex("""\b(?:Dublat|Subtitrat)\s+[îi]n\s+Rom[âa]n[ăa]\b""", RegexOption.IGNORE_CASE), "")
            .replace(Regex("""\s+"""), " ")
            .trim(' ', '-', '–', ':')
    }

    private fun extractTitleFromEmbedSlug(embedUrl: String?): String? {
        if (embedUrl.isNullOrBlank()) return null
        val slug = Regex("""/(?:e|d|v)/[a-zA-Z0-9]+/([^/?#]+)""")
            .find(embedUrl)?.groupValues?.getOrNull(1)
            ?: return null

        val cut = slug
            .replace(Regex("""(?i)[-_](?:s\d+e\d+|ep(?:isod(?:ul)?)?[-_]?\d+|\d+x\d+|sezon(?:ul)?[-_]?\d+).*$"""), "")
            .replace(Regex("""(?i)[-_](?:dublat|subtitrat|romana|ro|hd|720p|1080p).*$"""), "")
            .replace(Regex("""[-_]+"""), " ")
            .trim()

        return cut.takeIf { it.length >= 3 }
    }

    private suspend fun lookupImdbId(
        pageTitle: String,
        slugTitle: String?,
        year: Int?,
        isMovie: Boolean
    ): String? {
        val cacheKey = "${slugTitle ?: pageTitle}|$year|$isMovie"
        imdbCache[cacheKey]?.let { return it.ifEmpty { null } }

        val queries = listOfNotNull(pageTitle, slugTitle)
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .distinct()

        for (q in queries) {
            try {
                val encoded = URLEncoder.encode(q, "UTF-8").replace("+", "%20")
                val resp = app.get(
                    "https://v3.sg.media-imdb.com/suggestion/x/$encoded.json",
                    timeout = 3L
                )
                if (resp.code != 200) continue
                val items = JSONObject(resp.text).optJSONArray("d") ?: continue

                var fallbackId: String? = null
                for (i in 0 until items.length()) {
                    val item = items.optJSONObject(i) ?: continue
                    val id = item.optString("id")
                    if (!id.startsWith("tt")) continue

                    val qid = item.optString("qid")
                    val typeMatches = if (isMovie) {
                        qid.equals("movie", true) || qid.equals("tvMovie", true)
                    } else {
                        qid.equals("tvSeries", true) || qid.equals("tvMiniSeries", true)
                    }
                    if (!typeMatches) continue

                    val itemYear = item.optInt("y", -1)
                    if (year != null && itemYear > 0 && abs(itemYear - year) <= 1) {
                        imdbCache[cacheKey] = id
                        return id
                    }
                    if (fallbackId == null) fallbackId = id
                }

                if (fallbackId != null) {
                    imdbCache[cacheKey] = fallbackId
                    return fallbackId
                }
            } catch (_: Exception) {
            }
        }

        imdbCache[cacheKey] = ""
        return null
    }

    private suspend fun lookupMalId(
        pageTitle: String,
        slugTitle: String?,
        year: Int?
    ): Int? {
        val cacheKey = "${slugTitle ?: pageTitle}|$year"
        malCache[cacheKey]?.let { return it.takeIf { id -> id > 0 } }

        val queries = listOfNotNull(pageTitle, slugTitle)
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .distinct()

        for (q in queries) {
            try {
                val encoded = URLEncoder.encode(q, "UTF-8")
                val resp = app.get(
                    "https://api.jikan.moe/v4/anime?q=$encoded&limit=5",
                    timeout = 3L
                )
                if (resp.code != 200) continue
                val data = JSONObject(resp.text).optJSONArray("data") ?: continue

                var fallbackId: Int? = null
                for (i in 0 until data.length()) {
                    val item = data.optJSONObject(i) ?: continue
                    val id = item.optInt("mal_id", -1)
                    if (id <= 0) continue

                    val itemYear = item.optInt("year", -1)
                    if (year != null && itemYear > 0 && abs(itemYear - year) <= 1) {
                        malCache[cacheKey] = id
                        return id
                    }
                    if (fallbackId == null) fallbackId = id
                }

                if (fallbackId != null) {
                    malCache[cacheKey] = fallbackId
                    return fallbackId
                }
            } catch (_: Exception) {
            }
        }

        malCache[cacheKey] = -1
        return null
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val parts = data.split("|", limit = 2)
        val embedUrl = parts.getOrNull(1)?.trim() ?: parts.getOrNull(0)?.trim().orEmpty()
        if (embedUrl.isEmpty()) return false

        var foundLink = false

        if (extractByseNative(embedUrl, callback)) {
            foundLink = true
        }

        if (!foundLink) {
            loadExtractor(embedUrl, "$mainUrl/", subtitleCallback) { link ->
                foundLink = true
                callback(link)
            }
        }

        return foundLink
    }

    // ==================== BYSE NATIVE EXTRACTOR ====================

    private val jsonMediaType = "application/json; charset=utf-8".toMediaType()
    private val ua = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"

    private suspend fun extractByseNative(
        embedUrl: String,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        return try {
            val uri = URI(embedUrl)
            val embedOrigin = "${uri.scheme}://${uri.host}"
            val code = Regex("""/(?:e|d|v)/([a-zA-Z0-9]+)""").find(uri.path)?.groupValues?.getOrNull(1)
                ?: return false

            val baseHeaders = mapOf(
                "User-Agent" to ua,
                "Accept" to "application/json, text/plain, */*",
                "Referer" to embedUrl,
                "Origin" to embedOrigin,
                "x-embed-origin" to "desenflix.online",
                "x-embed-parent" to embedUrl,
                "x-embed-referer" to "$mainUrl/"
            )

            // 1. Details -> aflăm domeniul real de API
            val detailsResp = app.get("$embedOrigin/api/videos/$code/embed/details", headers = baseHeaders)
            if (detailsResp.code != 200) return false
            val detailsJson = JSONObject(detailsResp.text)
            val frameUrl = detailsJson.optString("embed_frame_url").ifEmpty { embedUrl }
            val apiUri = URI(frameUrl)
            val apiOrigin = "${apiUri.scheme}://${apiUri.host}"

            val sessionCookies = mutableMapOf<String, String>()
            sessionCookies.putAll(detailsResp.cookies)

            // 1b. Pre-încărcăm frameUrl ca browserul
            val frameResp = app.get(
                frameUrl,
                headers = mapOf(
                    "User-Agent" to ua,
                    "Accept" to "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8",
                    "Referer" to embedUrl,
                    "Sec-Fetch-Dest" to "iframe",
                    "Sec-Fetch-Mode" to "navigate",
                    "Sec-Fetch-Site" to "cross-site"
                )
            )
            sessionCookies.putAll(frameResp.cookies)

            val apiHeaders = mapOf(
                "User-Agent" to ua,
                "Accept" to "*/*",
                "Accept-Language" to "en-US,en;q=0.9,ro;q=0.8",
                "Referer" to frameUrl,
                "Origin" to apiOrigin,
                "Sec-Fetch-Dest" to "empty",
                "Sec-Fetch-Mode" to "cors",
                "Sec-Fetch-Site" to "same-origin",
                "x-embed-origin" to "desenflix.online",
                "x-embed-parent" to embedUrl,
                "x-embed-referer" to "$mainUrl/"
            )

            // 2. Challenge
            val challengeResp = app.post(
                "$apiOrigin/api/videos/access/challenge",
                headers = apiHeaders,
                cookies = sessionCookies,
                requestBody = "".toRequestBody(null)
            )
            if (challengeResp.code != 200) return false
            sessionCookies.putAll(challengeResp.cookies)
            val challengeJson = JSONObject(challengeResp.text)
            val challengeId = challengeJson.getString("challenge_id")
            val nonce = challengeJson.getString("nonce")

            // 3. Attest
            val keyPairGen = KeyPairGenerator.getInstance("EC")
            keyPairGen.initialize(ECGenParameterSpec("secp256r1"))
            val keyPair = keyPairGen.generateKeyPair()
            val pubKey = keyPair.public as ECPublicKey

            val sigInstance = Signature.getInstance("SHA256withECDSA")
            sigInstance.initSign(keyPair.private)
            sigInstance.update(nonce.toByteArray(Charsets.UTF_8))
            val rawSig = derToP1363(sigInstance.sign())

            val publicJwk = JSONObject().apply {
                put("kty", "EC")
                put("crv", "P-256")
                put("x", b64UrlEncode(toFixed32Bytes(pubKey.w.affineX)))
                put("y", b64UrlEncode(toFixed32Bytes(pubKey.w.affineY)))
            }

            val attestBody = JSONObject().apply {
                put("viewer_id", "")
                put("device_id", "")
                put("challenge_id", challengeId)
                put("nonce", nonce)
                put("signature", b64UrlEncode(rawSig))
                put("public_key", publicJwk)
                put("client", JSONObject().apply {
                    put("user_agent", ua)
                    put("platform", "Windows")
                    put("pixel_ratio", 1)
                    put("screen_width", 1920)
                    put("screen_height", 1080)
                    put("color_depth", 24)
                    put("languages", JSONArray(listOf("en-US", "en", "ro")))
                    put("timezone", "Europe/Bucharest")
                    put("hardware_concurrency", 8)
                    put("device_memory", 8)
                    put("touch_points", 0)
                    put("pointer_type", "fine,hover")
                    put("environment", JSONObject().apply {
                        put("wd", "false")
                        put("gl", 0)
                        put("pt", 0)
                        put("pf", "Win32")
                        put("ow", 1920)
                        put("oh", 1040)
                        put("av", true)
                        put("sc", true)
                    })
                })
                put("storage", JSONObject())
                put("attributes", JSONObject().apply { put("entropy", "high") })
            }

            val attestResp = app.post(
                "$apiOrigin/api/videos/access/attest",
                headers = apiHeaders,
                cookies = sessionCookies,
                requestBody = attestBody.toString().toRequestBody(jsonMediaType)
            )
            if (attestResp.code != 200) return false
            sessionCookies.putAll(attestResp.cookies)
            val attestJson = JSONObject(attestResp.text)
            val viewerId = attestJson.getString("viewer_id")
            val deviceId = attestJson.getString("device_id")
            sessionCookies["byse_viewer_id"] = viewerId
            sessionCookies["byse_device_id"] = deviceId

            val fingerprintObj = JSONObject().apply {
                put("token", attestJson.getString("token"))
                put("viewer_id", viewerId)
                put("device_id", deviceId)
                put("confidence", attestJson.optDouble("confidence", 0.9))
            }

            // 4. Captcha
            val captchaResp = app.post(
                "$apiOrigin/api/videos/$code/embed/captcha",
                headers = apiHeaders,
                cookies = sessionCookies,
                requestBody = "{}".toRequestBody(jsonMediaType)
            )
            if (captchaResp.code != 200) return false
            sessionCookies.putAll(captchaResp.cookies)
            val captchaJson = JSONObject(captchaResp.text)
            val powNonce = captchaJson.getString("pow_nonce")
            val powDifficulty = captchaJson.getInt("pow_difficulty")
            val powToken = captchaJson.getString("pow_token")

            // 5. PoW
            val solution = solveBysePow(powNonce, powDifficulty) ?: return false

            // 6. Verify
            val verifyBody = JSONObject().apply {
                put("pow_token", powToken)
                put("solution", solution)
                put("fingerprint", fingerprintObj)
            }
            val verifyResp = app.post(
                "$apiOrigin/api/videos/$code/embed/captcha/verify",
                headers = apiHeaders,
                cookies = sessionCookies,
                requestBody = verifyBody.toString().toRequestBody(jsonMediaType)
            )
            if (verifyResp.code != 200) return false
            sessionCookies.putAll(verifyResp.cookies)
            val captchaToken = JSONObject(verifyResp.text).getString("token")

            // 7. Playback
            val playbackHeaders = apiHeaders + mapOf("x-captcha-token" to captchaToken)
            val playbackBody = JSONObject().apply { put("fingerprint", fingerprintObj) }
            val playbackResp = app.post(
                "$apiOrigin/api/videos/$code/embed/playback",
                headers = playbackHeaders,
                cookies = sessionCookies,
                requestBody = playbackBody.toString().toRequestBody(jsonMediaType)
            )
            if (playbackResp.code != 200) return false
            val playbackObj = JSONObject(playbackResp.text).getJSONObject("playback")

            // 8. Decrypt + unescape \u0026 -> &
            val decrypted = decryptBysePlayback(playbackObj) ?: return false
            val m3u8Url = extractM3u8Url(decrypted) ?: return false

            val streamHeaders = mapOf(
                "User-Agent" to ua,
                "Origin" to apiOrigin,
                "Referer" to "$apiOrigin/"
            )

            var emitted = false
            M3u8Helper.generateM3u8(
                source = name,
                streamUrl = m3u8Url,
                referer = "$apiOrigin/",
                headers = streamHeaders
            ).forEach { link ->
                emitted = true
                callback(link)
            }

            if (!emitted) {
                callback(
                    newExtractorLink(
                        source = name,
                        name = "$name (HLS)",
                        url = m3u8Url,
                        type = ExtractorLinkType.M3U8
                    ) {
                        this.referer = "$apiOrigin/"
                        this.headers = streamHeaders
                    }
                )
                emitted = true
            }
            emitted
        } catch (e: Exception) {
            android.util.Log.e("DesenFlix", "Byse native error: ${e.message}")
            false
        }
    }

    private fun extractM3u8Url(decrypted: String): String? {
        try {
            val json = JSONObject(decrypted)
            val sources = json.optJSONArray("sources")
            if (sources != null) {
                for (i in 0 until sources.length()) {
                    val url = sources.optJSONObject(i)?.optString("url").orEmpty()
                    if (url.contains(".m3u8")) return url
                }
            }
        } catch (_: Exception) {
        }
        val unescaped = decrypted
            .replace("\\u0026", "&")
            .replace("\\u003d", "=")
            .replace("\\/", "/")
        return Regex("""https?://[^"'\s]+\.m3u8[^"'\s]*""").find(unescaped)?.value
    }

    private fun decryptBysePlayback(playback: JSONObject): String? {
        val iv = b64UrlDecode(playback.getString("iv"))
        val payload = b64UrlDecode(playback.getString("payload"))
        val keyPartsJson = playback.getJSONArray("key_parts")

        val decodedParts = (0 until keyPartsJson.length()).map {
            b64UrlDecode(keyPartsJson.getString(it))
        }

        val sixteenByteParts = decodedParts.filter { it.size == 16 }
        val candidates = mutableListOf<ByteArray>()
        if (sixteenByteParts.size >= 2) {
            candidates.add(sixteenByteParts[0] + sixteenByteParts[1])
            candidates.add(sixteenByteParts[1] + sixteenByteParts[0])
        }
        if (decodedParts.size >= 2 && decodedParts[0].size + decodedParts[1].size == 32) {
            candidates.add(decodedParts[0] + decodedParts[1])
        }

        for (key in candidates) {
            try {
                val cipher = Cipher.getInstance("AES/GCM/NoPadding")
                cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(128, iv))
                return String(cipher.doFinal(payload), Charsets.UTF_8)
            } catch (_: Exception) {
            }
        }
        return null
    }

    private fun solveBysePow(nonce: String, difficulty: Int): String? {
        if (difficulty <= 0) return "0"
        val prefixLen = nonce.length + 1
        val buf = ByteArray(prefixLen + 16)
        for (i in nonce.indices) buf[i] = (nonce[i].code and 0xFF).toByte()
        buf[prefixLen - 1] = ':'.code.toByte()

        val state = IntArray(512)
        val out = IntArray(8)

        for (counter in 0 until 2_000_000) {
            val numStr = counter.toString()
            for (j in numStr.indices) buf[prefixLen + j] = numStr[j].code.toByte()
            bysePowHash(buf, prefixLen + numStr.length, state, out)
            if (countLeadingZeroBits(out) >= difficulty) {
                return numStr
            }
        }
        return null
    }

    private fun bysePowHash(input: ByteArray, len: Int, ue: IntArray, out: IntArray) {
        var r = 1779033703
        var n = -1150833019
        var o = 1013904242
        var s = -1521486534

        for (a in 0 until len + 8) {
            if (a < len) {
                r += (input[a].toInt() and 0xFF)
                r = (r shl 7) or (r ushr 25)
            }
            r += n; s = s xor r; s = (s shl 16) or (s ushr 16)
            o += s; n = n xor o; n = (n shl 12) or (n ushr 20)
            r += n; s = s xor r; s = (s shl 8) or (s ushr 24)
            o += s; n = n xor o; n = (n shl 7) or (n ushr 25)
        }

        for (a in 0 until 512) {
            r += n; s = s xor r; s = (s shl 16) or (s ushr 16)
            o += s; n = n xor o; n = (n shl 12) or (n ushr 20)
            r += n; s = s xor r; s = (s shl 8) or (s ushr 24)
            o += s; n = n xor o; n = (n shl 7) or (n ushr 25)
            ue[a] = r xor o
        }

        for (pass in 0 until 2) {
            for (l in 0 until 512) {
                var h = ue[l] + ue[ue[l] and 511]
                h = (h shl 13) or (h ushr 19)
                h = h xor (ue[(l + 1) and 511] * -1640531535)
                ue[l] = h
                r = r xor h
                r += n; s = s xor r; s = (s shl 16) or (s ushr 16)
                o += s; n = n xor o; n = (n shl 12) or (n ushr 20)
                r += n; s = s xor r; s = (s shl 8) or (s ushr 24)
                o += s; n = n xor o; n = (n shl 7) or (n ushr 25)
            }
        }

        for (a in 0 until 8) {
            r += n; s = s xor r; s = (s shl 16) or (s ushr 16)
            o += s; n = n xor o; n = (n shl 12) or (n ushr 20)
            r += n; s = s xor r; s = (s shl 8) or (s ushr 24)
            o += s; n = n xor o; n = (n shl 7) or (n ushr 25)
            var l = r
            val h = a * 64
            for (g in 0 until 64) {
                val m = ue[h + g]
                l += m
                l = (l shl 5) or (l ushr 27)
                l = l xor (m * -2048144777)
            }
            out[a] = l xor o
        }
    }

    private fun countLeadingZeroBits(words: IntArray): Int {
        var total = 0
        for (w in words) {
            if (w == 0) {
                total += 32
            } else {
                return total + Integer.numberOfLeadingZeros(w)
            }
        }
        return total
    }

    private fun derToP1363(der: ByteArray): ByteArray {
        var offset = 2
        if (der[1].toInt() and 0x80 != 0) offset += (der[1].toInt() and 0x7F)
        val rLen = der[offset + 1].toInt() and 0xFF
        val rBytes = der.copyOfRange(offset + 2, offset + 2 + rLen)
        offset += 2 + rLen
        val sLen = der[offset + 1].toInt() and 0xFF
        val sBytes = der.copyOfRange(offset + 2, offset + 2 + sLen)
        return toFixed32Bytes(BigInteger(1, rBytes)) + toFixed32Bytes(BigInteger(1, sBytes))
    }

    private fun toFixed32Bytes(value: BigInteger): ByteArray {
        val raw = value.toByteArray()
        return when {
            raw.size == 32 -> raw
            raw.size > 32 -> raw.copyOfRange(raw.size - 32, raw.size)
            else -> ByteArray(32 - raw.size) + raw
        }
    }

    private fun b64UrlEncode(bytes: ByteArray): String =
        Base64.encodeToString(bytes, Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING)

    private fun b64UrlDecode(str: String): ByteArray =
        Base64.decode(str, Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING)
}
