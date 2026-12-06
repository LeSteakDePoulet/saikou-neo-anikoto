package io.github.lesteakdepoulet.anikoto

import ani.saikou.neo.extension.api.Anime
import ani.saikou.neo.extension.api.AnimeIds
import ani.saikou.neo.extension.api.AnimeTitles
import ani.saikou.neo.extension.api.Edition
import ani.saikou.neo.extension.api.Episode
import ani.saikou.neo.extension.api.ExtractionRequest
import ani.saikou.neo.extension.api.ExtractionResult
import ani.saikou.neo.extension.api.HostRequest
import ani.saikou.neo.extension.api.HostResponse
import ani.saikou.neo.extension.api.HostServices
import ani.saikou.neo.extension.api.Season
import ani.saikou.neo.extension.api.StreamFormat
import ani.saikou.neo.extension.api.SubtitleFormat
import kotlinx.coroutines.test.runTest
import java.nio.charset.StandardCharsets
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class AnikotoSourceTest {
    private class FakeHostServices(
        private val handler: (HostRequest) -> HostResponse,
    ) : HostServices {
        override suspend fun http(request: HostRequest): HostResponse = handler(request)

        override suspend fun extract(request: ExtractionRequest): ExtractionResult =
            error("Not used in unit test")
    }

    @Test
    fun vrfEncryptProducesUrlEncodedNonEmptyToken() {
        val vrf1 = AnikotoCrypto.vrfEncrypt("naruto")
        val vrf2 = AnikotoCrypto.vrfEncrypt("naruto")
        assertTrue(vrf1.isNotEmpty())
        assertEquals(vrf1, vrf2)
    }

    @Test
    fun processMegaPlaySourceDecryptsAndSignsToken() {
        val plainJson = """{"file":"https://cdn.example.com/0123456789abcdef0123456789abcdef/fedcba9876543210fedcba9876543210/master.m3u8"}"""
        val keyBytes = ByteArray(32)
        val keySrc = "i?LMTAx0Q6,:}50U".toByteArray(StandardCharsets.UTF_8)
        System.arraycopy(keySrc, 0, keyBytes, 0, keySrc.size)
        val iv = "W0;27ToaUpl_P%'c".toByteArray(StandardCharsets.UTF_8)
        val cipher = Cipher.getInstance("AES/CBC/PKCS5Padding")
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(keyBytes, "AES"), IvParameterSpec(iv))
        val enc = AnikotoCrypto.base64UrlEncode(cipher.doFinal(plainJson.toByteArray(StandardCharsets.UTF_8)), pad = true)

        val result = AnikotoCrypto.processMegaPlaySource(enc, null, nowSeconds = 1700000000L)
        assertNotNull(result)
        assertTrue(result.startsWith("https://cdn.example.com/0123456789abcdef0123456789abcdef/fedcba9876543210fedcba9876543210/master.m3u8?token="))
    }

    @Test
    fun hlsParserExtractsMasterVariantsAndResolvesRelativeUrls() {
        val master = """
            #EXTM3U
            #EXT-X-STREAM-INF:BANDWIDTH=800000,RESOLUTION=640x360
            360p/index.m3u8
            #EXT-X-STREAM-INF:BANDWIDTH=2800000,RESOLUTION=1920x1080
            https://cdn.example.com/1080p/index.m3u8
        """.trimIndent()

        val qualities = AnikotoHls.parse(master, "https://cdn.example.com/hls/master.m3u8")
        assertEquals(2, qualities.size)
        assertEquals(1080, qualities[0].height)
        assertEquals("https://cdn.example.com/1080p/index.m3u8", qualities[0].url)
        assertEquals(2800000, qualities[0].bitrate)
        assertEquals(StreamFormat.Hls, qualities[0].format)
        assertEquals(360, qualities[1].height)
        assertEquals("https://cdn.example.com/hls/360p/index.m3u8", qualities[1].url)
    }

    @Test
    fun serversAndStreamEndToEndWithMockedHost() = runTest {
        val searchHtml = """
            <div class="ani items">
              <div class="item">
                <a class="name d-title" href="https://anikototv.bz/watch/sample-show-123/ep-1" data-jp="Sample Show">Sample Show</a>
              </div>
            </div>
        """.trimIndent()

        val animeHtml = """<div data-id="999"></div>"""

        val epListJson = """
            {"result": "<div class='episodes'><ul><li><a data-num='1' data-ids='s1,s2' data-mal='42' data-slug='sample-show' data-timestamp='1700000000'>1</a></li></ul></div>"}
        """.trimIndent()

        val serverListJson = """
            {"result": "<div class='servers'><div class='type' data-type='sub'><label>Sub</label><ul><li data-link-id='link-1'>HD-1</li></ul></div><div class='type' data-type='dub'><label>Dub</label><ul><li data-link-id='link-2'>Vidstream-2</li></ul></div></div>"}
        """.trimIndent()

        val mapperJson = """
            {"status":200,"animepahe":{"sub":{"url":"https://cdn.example.com/direct/playlist.m3u8"}}}
        """.trimIndent()

        val serverEmbedJson = """{"result":{"url":"https://megaplay.buzz/stream/s-2/abc?s=1"}}"""
        val megaPlayHtml = """<div id="megaplay-player" data-id="555123"></div>"""
        val megaPlaySourcesJson = """
            {
              "sources": [{"file": "https://cdn.example.com/video/master.m3u8"}],
              "tracks": [
                {"file": "https://cdn.example.com/sub/en.vtt", "label": "English", "kind": "captions"},
                {"file": "https://cdn.example.com/sub/en.ass", "label": "English", "kind": "captions"},
                {"file": "https://cdn.example.com/thumbs.vtt", "label": "", "kind": "thumbnails"}
              ]
            }
        """.trimIndent()
        val masterM3u8 = """
            #EXTM3U
            #EXT-X-STREAM-INF:BANDWIDTH=2000000,RESOLUTION=1280x720
            720.m3u8
        """.trimIndent()

        val source = AnikotoSource()
        source.attach(
            FakeHostServices { req ->
                val url = req.url
                when {
                    url.contains("/filter?") -> HostResponse(200, body = searchHtml)
                    url.endsWith("/watch/sample-show-123") -> HostResponse(200, body = animeHtml)
                    url.contains("/ajax/episode/list/999") -> HostResponse(200, body = epListJson)
                    url.contains("/ajax/server/list?servers=s1,s2") -> HostResponse(200, body = serverListJson)
                    url.contains("mapper.nekostream.site") -> HostResponse(200, body = mapperJson)
                    url.contains("/ajax/server?get=link-1") -> HostResponse(200, body = serverEmbedJson)
                    url.startsWith("https://megaplay.buzz/stream/s-2/") -> HostResponse(200, body = megaPlayHtml)
                    url.startsWith("https://megaplay.buzz/stream/getSources") -> HostResponse(200, body = megaPlaySourcesJson)
                    url == "https://cdn.example.com/video/master.m3u8" -> HostResponse(200, body = masterM3u8)
                    url == "https://cdn.example.com/direct/playlist.m3u8" -> HostResponse(200, body = masterM3u8)
                    else -> HostResponse(404)
                }
            },
        )

        val episode = Episode(
            anime = Anime(
                ids = AnimeIds(anilist = 1, mal = 42, anidb = null, kitsu = null),
                titles = AnimeTitles(romaji = "Sample Show", english = "Sample Show", native = null, synonyms = emptyList()),
                season = Season.Spring,
                year = 2020,
            ),
            number = 1,
        )

        val servers = source.servers(episode)
        assertEquals(3, servers.size)
        assertEquals("HD-1", servers[0].name)
        assertEquals(Edition.Sub, servers[0].edition)
        assertEquals("Vidstream-2", servers[1].name)
        assertEquals(Edition.Dub, servers[1].edition)
        assertEquals("Kiwi-Stream", servers[2].name)
        assertEquals(Edition.HardSub, servers[2].edition)

        val megaPlayStream = source.stream(servers[0])
        assertEquals(1, megaPlayStream.qualities.size)
        assertEquals(720, megaPlayStream.qualities[0].height)
        assertEquals("https://cdn.example.com/video/720.m3u8", megaPlayStream.qualities[0].url)
        assertEquals(1, megaPlayStream.subtitles.size)
        assertEquals(SubtitleFormat.Ass, megaPlayStream.subtitles[0].format)

        val directStream = source.stream(servers[2])
        assertEquals(1, directStream.qualities.size)
        assertEquals("https://cdn.example.com/direct/720.m3u8", directStream.qualities[0].url)
    }
}
