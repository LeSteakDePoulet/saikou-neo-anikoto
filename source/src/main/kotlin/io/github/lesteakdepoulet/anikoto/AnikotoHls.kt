package io.github.lesteakdepoulet.anikoto

import ani.saikou.neo.extension.api.Quality
import ani.saikou.neo.extension.api.StreamFormat
import java.net.URI

internal object AnikotoHls {
    private val RESOLUTION_REGEX = Regex("""RESOLUTION=\d+x(\d+)""", RegexOption.IGNORE_CASE)
    private val BANDWIDTH_REGEX = Regex("""BANDWIDTH=(\d+)""", RegexOption.IGNORE_CASE)
    private val NAME_HEIGHT_REGEX = Regex("""NAME="(\d+)p?"""", RegexOption.IGNORE_CASE)

    fun parse(playlistContent: String, masterUrl: String): List<Quality> {
        val lines = playlistContent.lines().map { it.trim() }
        val baseUri = URI(masterUrl)
        val qualities = mutableListOf<Quality>()

        var i = 0
        while (i < lines.size) {
            val line = lines[i]
            if (line.startsWith("#EXT-X-STREAM-INF:", ignoreCase = true)) {
                val height = RESOLUTION_REGEX.find(line)?.groupValues?.get(1)?.toIntOrNull()
                    ?: NAME_HEIGHT_REGEX.find(line)?.groupValues?.get(1)?.toIntOrNull()
                    ?: 720
                val bitrate = BANDWIDTH_REGEX.find(line)?.groupValues?.get(1)?.toIntOrNull()

                var nextUriLine: String? = null
                var j = i + 1
                while (j < lines.size) {
                    val candidate = lines[j]
                    if (candidate.isNotEmpty() && !candidate.startsWith("#")) {
                        nextUriLine = candidate
                        break
                    }
                    j++
                }
                if (nextUriLine != null && height > 0) {
                    val resolvedUrl = baseUri.resolve(nextUriLine).toString()
                    qualities.add(
                        Quality(
                            height = height,
                            url = resolvedUrl,
                            format = StreamFormat.Hls,
                            bitrate = bitrate,
                        ),
                    )
                }
                i = j + 1
            } else {
                i++
            }
        }

        if (qualities.isEmpty() && playlistContent.contains("#EXTM3U", ignoreCase = true)) {
            return listOf(
                Quality(
                    height = 1080,
                    url = masterUrl,
                    format = StreamFormat.Hls,
                ),
            )
        }

        return qualities
            .distinctBy { it.height to it.url }
            .sortedByDescending { it.height }
    }
}
