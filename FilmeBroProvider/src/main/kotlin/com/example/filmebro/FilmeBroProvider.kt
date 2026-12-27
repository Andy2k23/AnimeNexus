package com.example.filmebro

import android.util.Base64
import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.network.CloudflareKiller
import com.lagradost.cloudstream3.utils.*
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import org.jsoup.Jsoup
import org.jsoup.nodes.Element
import java.math.BigInteger
import java.net.URI
import java.net.URLDecoder
import java.net.URLEncoder
import java.security.KeyPairGenerator
import java.security.Signature
import java.security.interfaces.ECPublicKey
import java.security.spec.ECGenParameterSpec
import java.util.Collections
import java.util.concurrent.atomic.AtomicBoolean
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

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

                // 2. Fallback JSON exact ca în data-post-value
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

                var foundLinkForServer = false

                // Server 2 (Byse / byselapuix / ahetxy / bxpway) -> Extractor nativ (ca la DesenFlix)
                if (isByseLike(iframeSrc)) {
                    if (extractByseNative(iframeSrc, index, callback)) {
                        foundLinkForServer = true
                        foundAnyLink.set(true)
                    }
                }

                // Extractoare globale (StreamPlay etc.) dacă nu a fost rezolvat nativ
                if (!foundLinkForServer) {
                    loadExtractor(iframeSrc, "$mainUrl/", subtitleCallback) { link ->
                        foundLinkForServer = true
                        foundAnyLink.set(true)
                        callback(link)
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

    // ==================== BYSE NATIVE EXTRACTOR ====================

    private val jsonMediaType = "application/json; charset=utf-8".toMediaType()
    private val ua = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"

    private suspend fun extractByseNative(
        embedUrl: String,
        serverIndex: Int,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        return try {
            val uri = URI(embedUrl)
            val embedOrigin = "${uri.scheme}://${uri.host}"
            val code = Regex("""/(?:e|d|v|mwi)/([a-zA-Z0-9]+)""").find(uri.path)?.groupValues?.getOrNull(1)
                ?: return false

            val baseHeaders = mapOf(
                "User-Agent" to ua,
                "Accept" to "application/json, text/plain, */*",
                "Referer" to embedUrl,
                "Origin" to embedOrigin,
                "x-embed-origin" to "filmebro.com",
                "x-embed-parent" to embedUrl,
                "x-embed-referer" to "$mainUrl/"
            )

            // 1. Details -> aflăm domeniul real de API (ex. ahetxy.org)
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
                "x-embed-origin" to "filmebro.com",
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
            val sourceLabel = "${this.name} - Byse (Server ${serverIndex + 1})"

            var emitted = false
            M3u8Helper.generateM3u8(
                source = sourceLabel,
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
                        source = sourceLabel,
                        name = "$sourceLabel (HLS)",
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
            android.util.Log.e("FilmeBro", "Byse native error: ${e.message}")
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
