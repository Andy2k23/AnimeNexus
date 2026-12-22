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
