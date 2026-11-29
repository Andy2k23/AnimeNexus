package com.example.subsro

import android.content.Context
import com.fasterxml.jackson.annotation.JsonProperty
import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.subtitles.AbstractSubApi
import com.lagradost.cloudstream3.subtitles.SubtitleEntity
import com.lagradost.cloudstream3.subtitles.SubtitleResource
import com.lagradost.cloudstream3.subtitles.SubtitleSearch
import java.io.File
import java.util.zip.ZipInputStream

class SubsRoProvider(private val context: Context) : AbstractSubApi {
    override val name = "Subs.ro"
    override val idPrefix = "subsro"

    private val apiUrl = "https://api.subs.ro/v1.0"
    // Opțional: citește din SharedPreferences dacă adaugi meniu de setări
    private val apiKey: String? = null

    private fun getHeaders(): Map<String, String> {
        return if (!apiKey.isNullOrBlank()) {
            mapOf("X-Subs-Api-Key" to apiKey)
        } else {
            emptyMap()
        }
    }

    override suspend fun search(query: SubtitleSearch): List<SubtitleEntity>? {
        val (searchField, value) = when {
            !query.imdbId.isNullOrBlank() -> "imdbid" to query.imdbId!!
            query.tmdbId != null -> "tmdbid" to query.tmdbId.toString()
            else -> "title" to query.query
        }

        // Mapare simplă a limbii (implicit "ro" dacă nu e specificată)
        val lang = query.lang?.lowercase() ?: "ro"
        val url = "$apiUrl/search/$searchField/$value?language=$lang"

        val response = app.get(url, headers = getHeaders()).parsedSafe<SearchResponse>()
            ?: return emptyList()

        return response.items?.map { item ->
            SubtitleEntity(
                idPrefix = idPrefix,
                name = "${item.title ?: "Subtitrare"} (${item.year ?: ""}) - ${item.translator ?: "Anonim"}",
                lang = item.language ?: lang,
                data = item.id.toString(),
                source = name,
                type = query.type,
                seasonNumber = query.seasonNumber,
                epNumber = query.epNumber,
                year = item.year
            )
        }
    }

    override suspend fun SubtitleResource.getResources(data: SubtitleEntity) {
        val downloadUrl = "$apiUrl/subtitle/${data.data}/download"
        val response = app.get(downloadUrl, headers = getHeaders())
        val bytes = response.body.bytes()

        // Exemplu de extragere pentru arhive ZIP în folderul cache
        val cacheDir = File(context.cacheDir, "subsro_${data.data}")
        cacheDir.mkdirs()

        val extractedSrt = extractZip(bytes, cacheDir, data.seasonNumber, data.epNumber)
        if (extractedSrt != null) {
            addUrl(extractedSrt.absolutePath)
        }
    }

    private fun extractZip(
        bytes: ByteArray,
        destDir: File,
        season: Int?,
        episode: Int?
    ): File? {
        var fallbackFile: File? = null
        val epRegex = if (season != null && episode != null) {
            Regex("S0?${season}E0?${episode}", RegexOption.IGNORE_CASE)
        } else null

        ZipInputStream(bytes.inputStream()).use { zis ->
            var entry = zis.nextEntry
            while (entry != null) {
                if (!entry.isDirectory && (entry.name.endsWith(".srt", true) || entry.name.endsWith(".vtt", true))) {
                    val outFile = File(destDir, File(entry.name).name)
                    outFile.writeBytes(zis.readBytes())

                    if (epRegex != null && epRegex.containsMatchIn(entry.name)) {
                        return outFile
                    }
                    if (fallbackFile == null) fallbackFile = outFile
                }
                entry = zis.nextEntry
            }
        }
        return fallbackFile
    }

    data class SearchResponse(
        @JsonProperty("status") val status: Int? = null,
        @JsonProperty("count") val count: Int? = null,
        @JsonProperty("items") val items: List<SubtitleItem>? = null
    )

    data class SubtitleItem(
        @JsonProperty("id") val id: Int,
        @JsonProperty("title") val title: String? = null,
        @JsonProperty("year") val year: Int? = null,
        @JsonProperty("translator") val translator: String? = null,
        @JsonProperty("language") val language: String? = null,
        @JsonProperty("downloadLink") val downloadLink: String? = null
    )
}
