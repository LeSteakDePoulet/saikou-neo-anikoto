package io.github.lesteakdepoulet.anikoto

import ani.saikou.neo.extension.api.Anime
import ani.saikou.neo.extension.api.Edition
import ani.saikou.neo.extension.api.Episode
import ani.saikou.neo.extension.api.HostRequest
import ani.saikou.neo.extension.api.HostResponse
import ani.saikou.neo.extension.api.HostServices
import ani.saikou.neo.extension.api.Server
import ani.saikou.neo.extension.api.SourceException
import ani.saikou.neo.extension.api.SourceExtension
import ani.saikou.neo.extension.api.Stream
import ani.saikou.neo.extension.api.SubtitleFormat
import ani.saikou.neo.extension.api.SubtitleTrack
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.jsoup.Jsoup
import org.jsoup.nodes.Element
import java.net.URI
import java.net.URLEncoder

class AnikotoSource : SourceExtension {
    override val siteUrl: String = "${MIRRORS.first()}/"

    private lateinit var host: HostServices
    private val json = Json { ignoreUnknownKeys = true }

    override fun attach(host: HostServices) {
        this.host = host
    }

    override suspend fun servers(episode: Episode): List<Server> {
        val queries = buildList {
            episode.anime.titles.english?.takeIf { it.isNotBlank() }?.let(::add)
            episode.anime.titles.romaji.takeIf { it.isNotBlank() }?.let(::add)
        }.distinct()

        if (queries.isEmpty()) return emptyList()

        for (baseUrl in MIRRORS) {
            val foundServers = tryMirror(baseUrl, queries, episode)
            if (foundServers != null) return foundServers
        }
        return emptyList()
    }

    private suspend fun tryMirror(
        baseUrl: String,
        queries: List<String>,
        episode: Episode,
    ): List<Server>? {
        var animePath: String? = null
        var mirrorReachable = false

        for (query in queries) {
            val vrf = AnikotoCrypto.vrfEncrypt(query)
            val searchUrl = "$baseUrl/filter?keyword=${urlEncode(query)}&page=1&vrf=$vrf"
            val response = runCatching { get(searchUrl, headers(baseUrl)) }.getOrNull() ?: continue
            if (response.status !in 200..299) continue
            mirrorReachable = true

            val doc = Jsoup.parse(response.body, baseUrl)
            animePath = pickBestAnimePath(doc.select("div.ani.items > div.item"), episode.anime)
            if (animePath != null) break
        }

        if (!mirrorReachable) return null
        if (animePath == null) return emptyList()

        val animeRes = get("$baseUrl$animePath", headers(baseUrl))
        if (animeRes.status !in 200..299) return emptyList()

        val animeDoc = Jsoup.parse(animeRes.body, baseUrl)
        val animeId = animeDoc.selectFirst("[data-id]")?.attr("data-id")
            ?: animeDoc.selectFirst("[data-tip]")?.attr("data-tip")
            ?: return emptyList()

        val epListUrl = "$baseUrl/ajax/episode/list/$animeId?vrf=${AnikotoCrypto.vrfEncrypt(animeId)}"
        val epListRes = get(epListUrl, ajaxHeaders("$baseUrl$animePath"))
        if (epListRes.status !in 200..299) return emptyList()

        val epHtml = parseResultHtml(epListRes.body) ?: return emptyList()
        val epDoc = Jsoup.parseBodyFragment(epHtml, baseUrl)
        val epElement = findEpisodeElement(epDoc.select("div.episodes ul > li > a"), episode.number)
            ?: return emptyList()

        val ids = epElement.attr("data-ids")
        val epNum = epElement.attr("data-num")
        val epUrl = "${EP_URL_SUFFIX_REGEX.replace(animePath, "")}/ep-$epNum"
        val malId = epElement.attr("data-mal")
        val slug = epElement.attr("data-slug")
        val ts = epElement.attr("data-timestamp")

        val servers = mutableListOf<Server>()

        if (ids.isNotBlank()) {
            val serverListUrl = "$baseUrl/ajax/server/list?servers=$ids"
            val serverListRes = get(serverListUrl, ajaxHeaders("$baseUrl$epUrl"))
            if (serverListRes.status in 200..299) {
                parseResultHtml(serverListRes.body)?.let { html ->
                    val serverDoc = Jsoup.parseBodyFragment(html, baseUrl)
                    servers.addAll(parseHtmlServers(serverDoc.select("div.servers > div.type"), baseUrl, epUrl))
                }
            }
        }

        if (malId.isNotBlank() && slug.isNotBlank() && ts.isNotBlank()) {
            servers.addAll(fetchMapperServers(baseUrl, epUrl, malId, slug, ts))
        }

        return servers
    }

    private fun pickBestAnimePath(items: List<Element>, anime: Anime): String? {
        val targetTitles = buildList {
            add(anime.titles.romaji)
            anime.titles.english?.let(::add)
            anime.titles.native?.let(::add)
            addAll(anime.titles.synonyms)
        }.map(::normalizeTitle).filter { it.isNotEmpty() }.toSet()

        var bestFallback: String? = null
        for (item in items) {
            val a = item.selectFirst("a.name") ?: continue
            val href = a.attr("href").substringBefore("?").trim()
            if (href.isBlank()) continue
            val rawPath = if (href.startsWith("http", ignoreCase = true)) {
                runCatching { URI(href).path }.getOrNull().orEmpty()
            } else {
                href
            }
            if (rawPath.isBlank()) continue
            val path = EP_URL_SUFFIX_REGEX.replace(rawPath, "")
            if (bestFallback == null) bestFallback = path

            val en = normalizeTitle(a.text())
            val jp = normalizeTitle(a.attr("data-jp"))
            if (en in targetTitles || jp in targetTitles) {
                return path
            }
        }
        return bestFallback
    }

    private fun findEpisodeElement(elements: List<Element>, number: Int): Element? {
        val targetFloat = number.toFloat()
        return elements.firstOrNull { el ->
            val raw = el.attr("data-num")
            raw.toIntOrNull() == number || raw.toFloatOrNull() == targetFloat
        }
    }

    private fun parseHtmlServers(
        typeElements: List<Element>,
        baseUrl: String,
        epUrl: String,
    ): List<Server> {
        val result = mutableListOf<Server>()
        for (typeElem in typeElements) {
            val edition = resolveEdition(typeElem)
            for (li in typeElem.select("li")) {
                if (li.hasClass("download-icon")) continue
                val serverId = li.attr("data-link-id")
                if (serverId.isBlank()) continue
                val serverName = li.text().trim()
                if (serverName.isBlank()) continue
                result.add(
                    Server(
                        id = encodeServerId(baseUrl, epUrl, serverName, serverId),
                        name = serverName,
                        edition = edition,
                        runtime = null,
                    ),
                )
            }
        }
        return result
    }

    private suspend fun fetchMapperServers(
        baseUrl: String,
        epUrl: String,
        malId: String,
        slug: String,
        ts: String,
    ): List<Server> {
        val apiUrl = "$MAPPER_URL/mal/$malId/$slug/$ts"
        val res = runCatching {
            get(
                apiUrl,
                mapOf(
                    "Accept" to "application/json, text/javascript, */*; q=0.01",
                    "Referer" to "$baseUrl/",
                    "Origin" to baseUrl,
                ),
            )
        }.getOrNull() ?: return emptyList()

        if (res.status !in 200..299) return emptyList()

        val root = runCatching { json.parseToJsonElement(res.body).jsonObject }.getOrNull() ?: return emptyList()
        val result = mutableListOf<Server>()

        for ((key, value) in root) {
            if (key.equals("status", ignoreCase = true)) continue
            val obj = value as? JsonObject ?: continue
            val serverName = mapMapperServerName(key)

            val subUrl = (obj["sub"] as? JsonObject)?.get("url")?.jsonPrimitive?.contentOrNull
            if (!subUrl.isNullOrBlank()) {
                result.add(
                    Server(
                        id = encodeServerId(baseUrl, epUrl, serverName, subUrl),
                        name = serverName,
                        edition = Edition.HardSub,
                        runtime = null,
                    ),
                )
            }

            val dubUrl = (obj["dub"] as? JsonObject)?.get("url")?.jsonPrimitive?.contentOrNull
            if (!dubUrl.isNullOrBlank()) {
                result.add(
                    Server(
                        id = encodeServerId(baseUrl, epUrl, serverName, dubUrl),
                        name = serverName,
                        edition = Edition.Dub,
                        runtime = null,
                    ),
                )
            }
        }
        return result
    }

    override suspend fun stream(server: Server): Stream {
        val (baseUrl, epUrl, serverName, serverId) = decodeServerId(server.id)

        val embedLink = if (serverId.startsWith("http")) {
            serverId
        } else {
            val res = get("$baseUrl/ajax/server?get=$serverId", ajaxHeaders("$baseUrl$epUrl"))
            if (res.status !in 200..299) {
                throw SourceException.SourceDown("Server API returned HTTP ${res.status}")
            }
            val root = runCatching { json.parseToJsonElement(res.body).jsonObject }.getOrNull()
                ?: throw SourceException.SourceDown("Invalid server API response")
            val resultObj = root["result"] as? JsonObject
                ?: throw SourceException.NotFound("Missing result in server response")
            resultObj["url"]?.jsonPrimitive?.contentOrNull
                ?: throw SourceException.NotFound("Missing embed URL")
        }

        return when {
            isDirectPlaylist(embedLink) -> extractDirectM3u8(embedLink, "$baseUrl/")
            isMegaPlayServer(serverName) || isMegaPlayUrl(embedLink) -> extractFromMegaPlay(embedLink, baseUrl)
            else -> throw SourceException.NotFound("Unsupported server: $serverName")
        }
    }

    private suspend fun extractFromMegaPlay(embedUrl: String, baseUrl: String): Stream {
        val pageRes = get(
            embedUrl,
            mapOf(
                "Accept" to "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8",
                "X-Requested-With" to "XMLHttpRequest",
                "Referer" to "$baseUrl/",
            ),
        )
        if (pageRes.status !in 200..299) {
            throw SourceException.SourceDown("MegaPlay page returned HTTP ${pageRes.status}")
        }

        val mediaId = DATA_ID_REGEX.find(pageRes.body)?.groupValues?.get(1)?.trim()?.takeIf { it.isNotEmpty() }
            ?: FILE_ID_REGEX.find(pageRes.body)?.groupValues?.get(1)
            ?: throw SourceException.NotFound("Failed to find MegaPlay media ID")

        val getSourcesUrl = buildMegaPlayGetSourcesUrl(embedUrl, mediaId)
        val sourcesRes = get(
            getSourcesUrl,
            mapOf(
                "Accept" to "application/json,*/*",
                "X-Requested-With" to "XMLHttpRequest",
                "Referer" to embedUrl,
            ),
        )
        if (sourcesRes.status !in 200..299) {
            throw SourceException.SourceDown("MegaPlay getSources returned HTTP ${sourcesRes.status}")
        }

        val root = runCatching { json.parseToJsonElement(sourcesRes.body).jsonObject }.getOrNull()
            ?: throw SourceException.SourceDown("Invalid MegaPlay JSON response")

        val enc = root["enc"]?.jsonPrimitive?.contentOrNull
        val sourceUrl = extractSourcesField(root["sources"])
        val m3u8Url = AnikotoCrypto.processMegaPlaySource(enc, sourceUrl)
            ?: throw SourceException.NotFound("Failed to decrypt or find MegaPlay source")

        val subtitles = parseSubtitles(root["tracks"] as? JsonArray)
        val embedHost = runCatching { URI(embedUrl).host }.getOrNull() ?: "megaplay.buzz"
        val streamHeaders = mapOf(
            "Referer" to "https://$embedHost/",
            "Origin" to "https://$embedHost",
        )

        val playlistRes = get(m3u8Url, streamHeaders)
        if (playlistRes.status !in 200..299) {
            throw SourceException.SourceDown("HLS playlist returned HTTP ${playlistRes.status}")
        }
        val qualities = AnikotoHls.parse(playlistRes.body, m3u8Url)
        if (qualities.isEmpty()) {
            throw SourceException.NotFound("No playable qualities found in HLS playlist")
        }

        return Stream(
            qualities = qualities,
            subtitles = subtitles,
            headers = streamHeaders,
        )
    }

    private suspend fun extractDirectM3u8(m3u8Url: String, referer: String): Stream {
        val streamHeaders = mapOf("Referer" to referer)
        val playlistRes = get(m3u8Url, streamHeaders)
        if (playlistRes.status !in 200..299) {
            throw SourceException.SourceDown("HLS playlist returned HTTP ${playlistRes.status}")
        }
        val qualities = AnikotoHls.parse(playlistRes.body, m3u8Url)
        if (qualities.isEmpty()) {
            throw SourceException.NotFound("No playable qualities found in HLS playlist")
        }
        return Stream(
            qualities = qualities,
            headers = streamHeaders,
        )
    }

    private fun extractSourcesField(element: JsonElement?): String? = when (element) {
        is JsonObject -> element["file"]?.jsonPrimitive?.contentOrNull
        is JsonArray -> when (val first = element.firstOrNull()) {
            is JsonObject -> first["file"]?.jsonPrimitive?.contentOrNull
            is JsonPrimitive -> first.contentOrNull
            else -> null
        }
        is JsonPrimitive -> element.contentOrNull
        else -> null
    }

    private fun parseSubtitles(tracks: JsonArray?): List<SubtitleTrack> {
        if (tracks == null) return emptyList()
        data class RawTrack(val file: String, val label: String)

        val rawTracks = tracks.mapNotNull { el ->
            val obj = el as? JsonObject ?: return@mapNotNull null
            val kind = obj["kind"]?.jsonPrimitive?.contentOrNull ?: ""
            val label = obj["label"]?.jsonPrimitive?.contentOrNull ?: ""
            val file = obj["file"]?.jsonPrimitive?.contentOrNull ?: ""
            if (label.isBlank() || file.isBlank() || kind == "thumbnails") return@mapNotNull null
            RawTrack(file, label)
        }

        return rawTracks
            .sortedByDescending { it.file.substringBefore('?').endsWith(".ass", ignoreCase = true) }
            .distinctBy { it.label.lowercase() }
            .map { track ->
                val cleanPath = track.file.substringBefore('?').lowercase()
                val format = when {
                    cleanPath.endsWith(".ass") -> SubtitleFormat.Ass
                    cleanPath.endsWith(".srt") -> SubtitleFormat.Srt
                    else -> SubtitleFormat.Vtt
                }
                SubtitleTrack(
                    url = track.file,
                    language = null,
                    label = track.label,
                    format = format,
                )
            }
    }

    private fun buildMegaPlayGetSourcesUrl(embedUrl: String, id: String): String {
        val uri = runCatching { URI(embedUrl) }.getOrNull()
        val scheme = uri?.scheme ?: "https"
        val hostName = uri?.host ?: "megaplay.buzz"
        val sParam = uri?.rawQuery
            ?.split('&')
            ?.firstOrNull { it.startsWith("s=") }
            ?.substringAfter("s=")

        return buildString {
            append("$scheme://$hostName/stream/getSources?id=${urlEncode(id)}&st=other")
            if (!sParam.isNullOrEmpty()) {
                append("&s=$sParam")
            }
        }
    }

    private suspend fun get(url: String, headers: Map<String, String>): HostResponse {
        val response = host.http(HostRequest(url = url, headers = headers))
        if (response.status == 429) {
            throw SourceException.RateLimited(message = "Rate limited by $url")
        }
        if (response.status == 403) {
            throw SourceException.Blocked(message = "Access denied (HTTP 403) for $url")
        }
        return response
    }

    private fun parseResultHtml(body: String): String? =
        runCatching {
            json.parseToJsonElement(body).jsonObject["result"]?.jsonPrimitive?.contentOrNull
        }.getOrNull()

    private fun headers(baseUrl: String): Map<String, String> = mapOf("Referer" to "$baseUrl/")

    private fun ajaxHeaders(referer: String): Map<String, String> = mapOf(
        "Accept" to "application/json, text/javascript, */*; q=0.01",
        "Referer" to referer,
        "X-Requested-With" to "XMLHttpRequest",
    )

    private fun resolveEdition(typeElem: Element): Edition {
        val label = typeElem.selectFirst("label")?.text().orEmpty().lowercase()
        val dataType = typeElem.attr("data-type").lowercase()
        val value = label.ifEmpty { dataType }
        return when (value) {
            "dub", "a-dub", "adub" -> Edition.Dub
            "h-sub", "hsub" -> Edition.HardSub
            else -> Edition.Sub
        }
    }

    private fun mapMapperServerName(key: String): String = when {
        key.equals("gogoanime", ignoreCase = true) -> "Vidstream"
        key.equals("anivibe", ignoreCase = true) -> "Vibe-Stream"
        key.equals("animepahe", ignoreCase = true) -> "Kiwi-Stream"
        key.startsWith("Kiwi-Stream", ignoreCase = true) -> "Kiwi-Stream"
        else -> key.replaceFirstChar { it.uppercase() }
    }

    private fun isMegaPlayServer(serverName: String): Boolean {
        val name = serverName.lowercase().replace(" ", "").replace("-", "")
        return name in setOf("vidstream2", "hd1", "hd2") ||
            name.contains("vidstream") ||
            name.contains("hd1") ||
            name.contains("hd2")
    }

    private fun isDirectPlaylist(url: String): Boolean =
        url.substringBefore('?').endsWith(".m3u8", ignoreCase = true)

    private fun isMegaPlayUrl(url: String): Boolean =
        url.contains("/stream/", ignoreCase = true)

    private fun normalizeTitle(title: String): String =
        title.lowercase().replace(NON_ALNUM_REGEX, "")

    private fun urlEncode(value: String): String = URLEncoder.encode(value, "UTF-8")

    private fun encodeServerId(
        baseUrl: String,
        epUrl: String,
        serverName: String,
        serverId: String,
    ): String = listOf(baseUrl, epUrl, serverName, serverId).joinToString(SEP)

    private fun decodeServerId(encoded: String): List<String> {
        val parts = encoded.split(SEP, limit = 4)
        if (parts.size != 4) throw SourceException.NotFound("Invalid server id")
        return parts
    }

    companion object {
        private val MIRRORS = listOf(
            "https://anikototv.bz",
            "https://anikoto.cz",
            "https://anikoto.me",
            "https://anikoto.net",
            "https://anikototv.se",
        )
        private const val MAPPER_URL = "https://mapper.nekostream.site/api"
        private const val SEP = "\u0000"

        private val EP_URL_SUFFIX_REGEX = Regex("""/ep-\d+$""")
        private val NON_ALNUM_REGEX = Regex("""[^a-z0-9]""")
        private val DATA_ID_REGEX = Regex("""data-id=["']([^"']+)["']""", RegexOption.IGNORE_CASE)
        private val FILE_ID_REGEX = Regex("""File\s+(\d+)""", RegexOption.IGNORE_CASE)
    }
}
