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

        var found = false
        var subsLoaded = false

        for ((serverName, rawUrl) in players) {
            val fixedUrl = if (rawUrl.startsWith("//")) "https:$rawUrl" else rawUrl

            if (!subsLoaded) {
                loadSubtitlesFromParam(fixedUrl, subtitleCallback)
                subsLoaded = true
            }

            if (extractFromEmbed(fixedUrl, serverName, data, callback)) {
                found = true
            } else if (loadExtractor(fixedUrl, data, subtitleCallback, callback)) {
                found = true
            }
        }

        return found
    }
