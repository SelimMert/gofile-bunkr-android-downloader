package com.bulkvault.downloader

import com.bulkvault.downloader.extractor.BunkrExtractor
import com.bulkvault.downloader.extractor.GofileExtractor
import com.bulkvault.downloader.model.ExtractedFile
import com.bulkvault.downloader.model.Platform
import com.bulkvault.downloader.model.detectPlatform
import com.bulkvault.downloader.model.sanitizePathSegment
import okhttp3.OkHttpClient
import org.json.JSONObject
import org.jsoup.Jsoup
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Base64
import java.util.LinkedHashSet

class ExtractorUnitTest {

    private val client = OkHttpClient()
    private val gofile = GofileExtractor(client)
    private val bunkr = BunkrExtractor(client)

    @Test
    fun detectPlatform_recognizesSupportedHosts() {
        assertEquals(Platform.GOFILE, detectPlatform("https://gofile.io/d/AbCd1234"))
        assertEquals(Platform.BUNKR, detectPlatform("https://bunkr.cr/a/TestAlbum"))
        assertEquals(Platform.BUNKR, detectPlatform("https://bunkr.si/f/Video123"))
        assertEquals(Platform.BUNKR, detectPlatform("https://get.bunkrr.su/file/999"))
        assertEquals(Platform.UNKNOWN, detectPlatform("https://example.com/file.mp4"))
    }

    @Test
    fun sanitizePathSegment_stripsIllegalChars() {
        assertEquals("Album_2026_ _Test_", sanitizePathSegment("Album/2026: *Test?"))
        assertEquals("Fallback", sanitizePathSegment("   ...   ", "Fallback"))
    }

    @Test
    fun gofile_extractsLiveSecretFromWtObfJs() {
        val sampleObfJs = """
            function generateWT(_0x521b81){var _0xccc762={'\x56\x6b\x47\x79\x70':'\x31\x32\x61\x66\x30\x35\x36\x64\x61\x63\x65\x61\x30\x62'};return _sha256(_0x521b81);}
        """.trimIndent()
        assertEquals("12af056dacea0b", gofile.extractSecretFromWtObfJs(sampleObfJs))
    }

    @Test
    fun gofile_extractContentIdAndDynamicWt() {
        assertEquals("xYz987_a", gofile.extractContentId("https://gofile.io/d/xYz987_a/?foo=1"))
        val wt1 = gofile.generateDynamicWt("tok123", epochSeconds = 1_700_000_000L, salt = "12af056dacea0b")
        val wt2 = gofile.generateDynamicWt("tok123", epochSeconds = 1_700_000_100L, salt = "12af056dacea0b")
        val wtNextSlot = gofile.generateDynamicWt("tok123", epochSeconds = 1_700_014_400L, salt = "12af056dacea0b")
        assertEquals(64, wt1.length)
        assertEquals(wt1, wt2)
        assertNotEquals(wt1, wtNextSlot)
    }

    @Test
    fun gofile_parseFolderChildren_matchesLysagxraDownloadHeadersWithoutAuthLeak() {
        val sample = JSONObject(
            """
            {
              "name": "My Folder",
              "type": "folder",
              "children": {
                "f1": {
                  "type": "file",
                  "name": "video.mp4",
                  "size": 123456,
                  "link": "https://store1.gofile.io/download/web/abc/video.mp4"
                },
                "d1": {
                  "type": "folder",
                  "id": "sub-uuid-1",
                  "name": "Sub"
                }
              }
            }
            """.trimIndent()
        )

        val files = mutableListOf<ExtractedFile>()
        val subs = mutableListOf<String>()
        gofile.parseFolderChildren(sample, "guestTok", "My Folder", files, subs)

        assertEquals(1, files.size)
        assertEquals("video.mp4", files[0].fileName)
        assertEquals(123456L, files[0].sizeBytes)
        assertEquals("accountToken=guestTok", files[0].headers["Cookie"])
        assertNull(files[0].headers["Authorization"])
        assertEquals("https://store1.gofile.io/download/web/abc/video.mp4/", files[0].headers["Referer"])
        assertEquals("https://store1.gofile.io/download/web/abc/video.mp4", files[0].headers["Origin"])
        assertEquals("Mozilla/5.0", files[0].headers["User-Agent"])
        assertEquals(listOf("sub-uuid-1"), subs)
    }

    @Test
    fun gofile_parseSingleFileObject() {
        val singleFile = JSONObject(
            """
            {
              "type": "file",
              "name": "single_clip.mp4",
              "size": 9999,
              "link": "https://store2.gofile.io/download/web/xyz/single_clip.mp4"
            }
            """.trimIndent()
        )

        val files = mutableListOf<ExtractedFile>()
        gofile.parseFolderChildren(singleFile, "tok", "Gofile_xyz", files, mutableListOf())
        assertEquals(1, files.size)
        assertEquals("single_clip.mp4", files[0].fileName)
        assertEquals("https://store2.gofile.io/download/web/xyz/single_clip.mp4", files[0].downloadUrl)
    }

    @Test
    fun bunkr_extractsJsCdnVarsAndBuildsSignedUrl() {
        val html = """
            <html><body>
              <script>
                var jsCDN = "https:\/\/prxp-b.cdn.cr\/storage\/media\/demo\u002eclip.mp4";
              </script>
            </body></html>
        """.trimIndent()
        val doc = Jsoup.parse(html, "https://bunkr.cr/f/demo")
        val vars = bunkr.extractPageVars(doc)
        assertEquals("https://prxp-b.cdn.cr/storage/media/demo.clip.mp4", vars["jsCDN"])

        val signed = bunkr.buildSignedCdnUrl(
            vars["jsCDN"]!!,
            JSONObject("""{"token":"abc123","ex":"1800000000"}""")
        )
        assertEquals("https://prxp-b.cdn.cr/storage/media/demo.clip.mp4?token=abc123&ex=1800000000", signed)
    }

    @Test
    fun bunkr_extractsPaginationAndItemLinks() {
        val html = """
            <html><body>
              <div class="grid-images">
                <a class="after:absolute after:z-10 after:inset-0" href="/f/item1">Item 1</a>
                <a href="/v/item2">Item 2</a>
                <a href="/f/item1">Duplicate</a>
                <a href="/other/ignore">Ignore</a>
              </div>
              <nav class="pagination">1 2 3 4</nav>
            </body></html>
        """.trimIndent()
        val doc = Jsoup.parse(html, "https://bunkr.cr/a/test")
        val links = LinkedHashSet<String>()
        bunkr.collectItemLinks(doc, "https://bunkr.cr", links)

        assertEquals(2, links.size)
        assertTrue(links.contains("https://bunkr.cr/f/item1"))
        assertTrue(links.contains("https://bunkr.cr/v/item2"))
        assertFalse(links.contains("https://bunkr.cr/other/ignore"))

        val pages = bunkr.extractNextAlbumPages(doc, "https://bunkr.cr/a/test")
        assertEquals(
            listOf(
                "https://bunkr.cr/a/test?page=2",
                "https://bunkr.cr/a/test?page=3",
                "https://bunkr.cr/a/test?page=4"
            ),
            pages
        )
    }

    @Test
    fun bunkr_decryptsXorEncryptedApiUrl() {
        val ts = 1_735_000_000L
        val originalUrl = "https://cdn.bunkr.cr/sample/video.mp4"
        val key = "SECRET_KEY_${ts / 3600L}".toByteArray(Charsets.UTF_8)
        val rawBytes = originalUrl.toByteArray(Charsets.UTF_8)
        val encBytes = ByteArray(rawBytes.size) { i ->
            (rawBytes[i].toInt() xor key[i % key.size].toInt()).toByte()
        }
        val b64 = Base64.getEncoder().encodeToString(encBytes)

        val json = JSONObject()
            .put("encrypted", true)
            .put("timestamp", ts)
            .put("url", b64)

        assertEquals(originalUrl, bunkr.decryptBunkrUrl(b64, ts))
        assertEquals(originalUrl, bunkr.parseBunkrApiJson(json))
    }

    @Test
    fun bunkr_normalizesLegacyDomainsAndPageQuery() {
        assertEquals("https://bunkr.cr/a/TestAlbum", bunkr.normalizeUrl("https://bunkr.cr/a/TestAlbum?page=3"))
        assertEquals("https://bunkr.cr/a/Legacy1", bunkr.normalizeUrl("https://bunkrr.su/a/Legacy1/"))
        assertEquals("https://bunkr.cr/a/SiAlbum", bunkr.replaceDomainWithFallback("https://bunkr.si/a/SiAlbum"))
    }

    @Test
    fun bunkr_decryptsCfEmailAndMergesCollisionSafeFilenames() {
        // Key 0x2a XOR "a@b.c" -> 0x4b, 0x6a, 0x48, 0x04, 0x49
        assertEquals("a@b.c", bunkr.decryptCfEmail("2a4b6a480449"))
        assertEquals("photo-AbCd1234.jpg", bunkr.formatItemFilename("photo.jpg", "photo-AbCd1234.jpg"))
        assertEquals("photo-xyz999.jpg", bunkr.formatItemFilename("photo.jpg", "xyz999.jpg"))
        assertEquals("same.mp4", bunkr.formatItemFilename("same.mp4", "same.mp4"))

        val headers = bunkr.buildDownloadHeaders()
        assertEquals("https://dl.bunkrr.cr/", headers["Referer"])
        assertEquals(BunkrExtractor.USER_AGENT, headers["User-Agent"])
    }
}
