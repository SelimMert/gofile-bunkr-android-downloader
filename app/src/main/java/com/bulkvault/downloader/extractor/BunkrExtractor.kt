package com.bulkvault.downloader.extractor

import com.bulkvault.downloader.model.ExtractedFile
import com.bulkvault.downloader.model.ExtractionResult
import com.bulkvault.downloader.model.sanitizePathSegment
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import org.jsoup.parser.Parser
import java.io.IOException
import java.net.ConnectException
import java.net.SocketTimeoutException
import java.net.URI
import java.net.URLDecoder
import java.net.URLEncoder
import java.net.UnknownHostException
import java.util.Base64
import java.util.LinkedHashSet
import java.util.concurrent.atomic.AtomicInteger
import javax.net.ssl.SSLException

data class BunkrAlbumEntry(
    val id: String,
    val name: String,
    val sizeBytes: Long = -1L
)

/**
 * Direct Kotlin port of Lysagxra/BunkrDownloader:
 * - Domain fallback to bunkr.cr on HTTP 403 (DDoS-Guard) or legacy Bunkr domains
 * - Exact album/item scraping (nav.pagination, after:absolute item links)
 * - Exact signing pipeline (inline var jsCDN -> dl.bunkr.cr/api/_001_v2 -> sign-1sze5u7f.cdn.cr/sign)
 * - Cloudflare __cf_email__ decryption, UTF-8 mojibake repair, collision-safe filename merging
 * - Saves each album into its own clean folder: Download/BulkVault/<AlbumName> (<AlbumId>)/
 */
class BunkrExtractor(private val client: OkHttpClient) {

    companion object {
        // Exact headers & endpoints from Lysagxra/BunkrDownloader src/config.py
        const val USER_AGENT =
            "Mozilla/5.0 (X11; Ubuntu; Linux x86_64; rv:136.0) Gecko/20100101 Firefox/136.0"
        private const val SIGN_API_URL = "https://sign-1sze5u7f.cdn.cr/sign"
        private const val DOWNLOAD_API_URL = "https://dl.bunkr.cr/api/_001_v2"
        const val DOWNLOAD_REFERER = "https://dl.bunkrr.cr/"
        private const val FALLBACK_DOMAIN = "bunkr.cr"
        private const val SECRET_KEY_BASE = "SECRET_KEY_"

        private const val RESOLVE_CONCURRENCY = 3
        private const val API_MAX_RETRIES = 3
        private const val API_BASE_DELAY_MS = 1500L

        private val LEGACY_DOMAINS = setOf(
            "bunkr.ax", "bunkr.cat", "bunkr.ru", "bunkrr.ru",
            "bunkr.su", "bunkrr.su", "bunkr.la", "bunkr.is", "bunkr.to"
        )

        private val JS_VARS_REGEX =
            Regex("""var\s+(\w+)\s*=\s*(".*?"|'.*?'|[^;]+);""", RegexOption.DOT_MATCHES_ALL)
        private val UNICODE_ESCAPE_REGEX = Regex("""\\u([0-9a-fA-F]{4})""")
    }

    suspend fun extract(
        url: String,
        onProgress: (String) -> Unit = {}
    ): ExtractionResult = withContext(Dispatchers.IO) {
        val normalized = normalizeUrl(url)
        val parsed = normalized.toHttpUrlOrNull()
            ?: throw IllegalArgumentException("Geçersiz Bunkr linki: $url")

        try {
            val path = parsed.encodedPath
            if (path.startsWith("/a/")) {
                extractAlbum(normalized, onProgress)
            } else {
                onProgress("Bunkr dosya sayfası açılıyor...")
                val single = resolveSingleFilePage(normalized, "Bunkr_Tekli")
                    ?: throw IOException("Bunkr dosya linki çözülemedi: $normalized")
                onProgress("Hazır: 1 dosya (${single.fileName})")
                ExtractionResult(folderName = single.relativeFolder, files = listOf(single))
            }
        } catch (netEx: Exception) {
            if (isNetworkOrBlockError(netEx)) {
                throw IOException(
                    "Bunkr'a bağlanılamadı (${friendlyNetworkError(netEx)}). Ağ engeli veya VPN/DNS bağlantısını kontrol edin."
                )
            }
            throw netEx
        }
    }

    internal fun normalizeUrl(rawUrl: String): String {
        var trimmed = rawUrl.trim()
        if (!trimmed.startsWith("http://", ignoreCase = true) && !trimmed.startsWith("https://", ignoreCase = true)) {
            trimmed = "https://$trimmed"
        }
        val parsed = trimmed.toHttpUrlOrNull() ?: return trimmed
        val builder = parsed.newBuilder().removeAllQueryParameters("page")
        if (parsed.host.lowercase() in LEGACY_DOMAINS) {
            builder.host(FALLBACK_DOMAIN)
        }
        return builder.build().toString().trimEnd('/')
    }

    internal fun replaceDomainWithFallback(url: String): String {
        val parsed = url.toHttpUrlOrNull() ?: return url
        return parsed.newBuilder().host(FALLBACK_DOMAIN).build().toString()
    }

    internal fun buildDownloadHeaders(): Map<String, String> = mapOf(
        "User-Agent" to USER_AGENT,
        "Connection" to "keep-alive",
        "Referer" to DOWNLOAD_REFERER
    )

    private suspend fun extractAlbum(
        albumUrl: String,
        onProgress: (String) -> Unit
    ): ExtractionResult {
        val baseAlbumUrl = albumUrl.substringBefore("?").trimEnd('/')
        onProgress("Bunkr albümü açılıyor...")

        var firstDoc = try {
            fetchDocumentWithFallback(baseAlbumUrl)
        } catch (e: Exception) {
            onProgress("Bunkr tarayıcı motoruyla açılıyor...")
            val snap = WebViewBridge.resolveBunkr(baseAlbumUrl) ?: throw e
            Jsoup.parse(snap.html, snap.finalUrl)
        }

        // Use the actual final URL after any fallback/redirect so pagination & relative links stay on the working domain
        val activeAlbumUrl = firstDoc.location().substringBefore("?").trimEnd('/').ifBlank { baseAlbumUrl }
        val activeHost = activeAlbumUrl.toHttpUrlOrNull()?.let { "${it.scheme}://${it.host}" }
            ?: baseAlbumUrl.toHttpUrlOrNull()?.let { "${it.scheme}://${it.host}" }
            ?: "https://$FALLBACK_DOMAIN"

        val albumId = activeAlbumUrl.substringAfter("/a/").substringBefore("/")
        val rawTitle = extractAlbumName(firstDoc)
        val uniqueLabel = if (!rawTitle.isNullOrBlank() && !rawTitle.equals(albumId, ignoreCase = true)) {
            "$rawTitle ($albumId)"
        } else {
            "Bunkr_$albumId"
        }
        val folderName = sanitizePathSegment(uniqueLabel, "Bunkr_$albumId")

        // Collect all item page links (exact Lysagxra/BunkrDownloader logic)
        val itemPageUrls = LinkedHashSet<String>()
        collectItemLinks(firstDoc, activeHost, itemPageUrls)

        if (itemPageUrls.isEmpty()) {
            onProgress("Bunkr albümü tarayıcı motoruyla yeniden okunuyor...")
            WebViewBridge.resolveBunkr(activeAlbumUrl)?.let { snap ->
                firstDoc = Jsoup.parse(snap.html, snap.finalUrl)
                val snapHost = snap.finalUrl.toHttpUrlOrNull()?.let { "${it.scheme}://${it.host}" } ?: activeHost
                collectItemLinks(firstDoc, snapHost, itemPageUrls)
            }
        }

        val nextPages = extractNextAlbumPages(firstDoc, activeAlbumUrl)
        for ((idx, pageUrl) in nextPages.withIndex()) {
            onProgress("$folderName • Sayfa ${idx + 2}/${nextPages.size + 1} taranıyor (${itemPageUrls.size} öğe)...")
            val pageDoc = try {
                fetchDocumentWithFallback(pageUrl)
            } catch (_: Exception) {
                continue
            }
            val pageHost = pageDoc.location().toHttpUrlOrNull()?.let { "${it.scheme}://${it.host}" } ?: activeHost
            collectItemLinks(pageDoc, pageHost, itemPageUrls)
        }

        if (itemPageUrls.isNotEmpty()) {
            val totalItems = itemPageUrls.size
            val processedCount = AtomicInteger(0)
            val foundCount = AtomicInteger(0)
            val semaphore = Semaphore(RESOLVE_CONCURRENCY)

            onProgress("$folderName • $totalItems öğe bulundu, indirme linkleri imzalanıyor...")
            val extractedFiles = coroutineScope {
                itemPageUrls.map { itemUrl ->
                    async(Dispatchers.IO) {
                        semaphore.withPermit {
                            val resolved = try {
                                resolveSingleFilePage(itemUrl, folderName)
                            } catch (_: Exception) {
                                null
                            }
                            val count = processedCount.incrementAndGet()
                            val ok = if (resolved != null) foundCount.incrementAndGet() else foundCount.get()
                            onProgress("$folderName • Çözülüyor: $count/$totalItems ($ok hazır)")
                            resolved
                        }
                    }
                }.awaitAll().filterNotNull().distinctBy { it.downloadUrl }
            }

            if (extractedFiles.isNotEmpty()) {
                onProgress("Hazır: ${extractedFiles.size} dosya ($folderName)")
                return ExtractionResult(folderName = folderName, files = extractedFiles)
            }
        }

        // Fallback: gallery-dl ?advanced=1 window.albumFiles
        val advancedUrl = "$activeAlbumUrl?advanced=1"
        val advDoc = try { fetchDocumentWithFallback(advancedUrl) } catch (_: Exception) { null }
        val entries = advDoc?.let { parseAlbumFilesJs(it.html()) }.orEmpty()
        if (entries.isNotEmpty()) {
            val total = entries.size
            val done = AtomicInteger(0)
            val ready = AtomicInteger(0)
            val semaphore = Semaphore(RESOLVE_CONCURRENCY)
            onProgress("$folderName • $total öğe (gelişmiş mod), linkler alınıyor...")

            val files = coroutineScope {
                entries.map { entry ->
                    async(Dispatchers.IO) {
                        semaphore.withPermit {
                            val unsigned = fetchDownloadApiUrl(entry.id)
                            val signed = unsigned?.let {
                                signMediaUrl(cdnUrl = null, unsignedUrl = it, itemUrl = advancedUrl)
                            }
                            val c = done.incrementAndGet()
                            val ok = if (!signed.isNullOrBlank()) ready.incrementAndGet() else ready.get()
                            onProgress("$folderName • Çözülüyor: $c/$total ($ok hazır)")
                            signed?.let { url ->
                                val urlName = extractFileNameFromUrl(url)
                                val merged = formatItemFilename(entry.name, urlName)
                                ExtractedFile(
                                    fileName = sanitizePathSegment(merged, "bunkr_${entry.id}"),
                                    relativeFolder = folderName,
                                    downloadUrl = url,
                                    sizeBytes = entry.sizeBytes,
                                    headers = buildDownloadHeaders()
                                )
                            }
                        }
                    }
                }.awaitAll().filterNotNull().distinctBy { it.downloadUrl }
            }
            if (files.isNotEmpty()) {
                onProgress("Hazır: ${files.size} dosya ($folderName)")
                return ExtractionResult(folderName = folderName, files = files)
            }
        }

        throw IOException("Bunkr albümünden indirilebilir dosya linki alınamadı (albüm boş, silinmiş veya DDoS-Guard engelli olabilir).")
    }

    /**
     * Exact port of Lysagxra/BunkrDownloader src/crawlers/api_utils.py + crawler_utils.py:
     * 1. Extract inline `var jsCDN = ...`
     * 2. If missing, extract `data-file-id` from `<script>` and POST dl.bunkr.cr/api/_001_v2 {"id": fileId}
     * 3. Sign via GET sign-1sze5u7f.cdn.cr/sign?path=<mediaPath> -> ?token=...&ex=...
     * 4. Format collision-safe filename combining page h1 (with __cf_email__ + mojibake fix) & URL slug
     */
    private suspend fun resolveSingleFilePage(itemUrl: String, folderName: String): ExtractedFile? {
        val doc = fetchDocumentWithFallback(itemUrl)
        val originalName = extractItemFilename(doc)

        val pageVars = extractPageVars(doc)
        val cdnUrl = pageVars["jsCDN"]?.takeIf { it.startsWith("http") }

        val fileId = if (pageVars.isEmpty()) extractFileId(doc) else null
        val unsignedUrl = if (!fileId.isNullOrBlank()) fetchDownloadApiUrl(fileId) else null

        var finalUrl = signMediaUrl(cdnUrl = cdnUrl, unsignedUrl = unsignedUrl, itemUrl = itemUrl)

        if (finalUrl.isNullOrBlank()) {
            finalUrl = extractDirectUrlFromHtml(doc)
        }
        if (finalUrl.isNullOrBlank()) return null

        val urlFileName = extractFileNameFromUrl(finalUrl)
        val combinedName = if (originalName.isNotBlank() && urlFileName.isNotBlank()) {
            formatItemFilename(originalName, urlFileName)
        } else {
            originalName.ifBlank { urlFileName.ifBlank { "bunkr_file" } }
        }
        val safeFileName = sanitizePathSegment(combinedName, "bunkr_file")

        val targetFolder = if (folderName == "Bunkr_Tekli") {
            val base = safeFileName.substringBeforeLast('.').ifBlank { "Bunkr_Tekli" }
            sanitizePathSegment(base, "Bunkr_Tekli")
        } else {
            folderName
        }

        return ExtractedFile(
            fileName = safeFileName,
            relativeFolder = targetFolder,
            downloadUrl = finalUrl,
            sizeBytes = -1L,
            headers = buildDownloadHeaders()
        )
    }

    // Exact port of Lysagxra/BunkrDownloader src/misc/url_utils.py: get_album_name()
    internal fun extractAlbumName(doc: Document): String? {
        val candidate = doc.selectFirst("div.text-subs.font-semibold h1")?.text()
            ?: doc.selectFirst("h1.truncate")?.text()
            ?: doc.selectFirst("h1")?.text()
            ?: doc.selectFirst("meta[property=og:title]")?.attr("content")
            ?: doc.title().substringBefore("|").substringBefore("-")
        val trimmed = candidate.trim()
        if (trimmed.isBlank()) return null
        val unescaped = Parser.unescapeEntities(trimmed, false)
        return repairMojibake(unescaped)
    }

    // Exact port of Lysagxra/BunkrDownloader src/crawlers/crawler_utils.py: get_item_filename()
    internal fun extractItemFilename(doc: Document): String {
        val h1 = doc.selectFirst("h1.text-subs.font-semibold")
            ?: doc.selectFirst("h1.truncate")
            ?: doc.selectFirst("h1")
            ?: return doc.selectFirst("meta[property=og:title]")?.attr("content")?.trim().orEmpty()

        val clone = h1.clone()
        for (cfTag in clone.select(".__cf_email__[data-cfemail]")) {
            val hex = cfTag.attr("data-cfemail")
            decryptCfEmail(hex)?.let { cfTag.text(it) }
        }
        return repairMojibake(clone.text().trim())
    }

    internal fun decryptCfEmail(cfEmailHex: String): String? {
        return try {
            if (cfEmailHex.length < 4 || cfEmailHex.length % 2 != 0) return null
            val key = cfEmailHex.substring(0, 2).toInt(16)
            val bytes = ByteArray((cfEmailHex.length - 2) / 2)
            for (i in bytes.indices) {
                val b = cfEmailHex.substring(2 + i * 2, 4 + i * 2).toInt(16)
                bytes[i] = (b xor key).toByte()
            }
            String(bytes, Charsets.UTF_8)
        } catch (_: Exception) {
            null
        }
    }

    private fun repairMojibake(text: String): String {
        if (!text.any { it.code in 0xC2..0xF4 }) return text
        return try {
            val raw = text.toByteArray(Charsets.ISO_8859_1)
            val decoded = String(raw, Charsets.UTF_8)
            if (decoded.contains('\uFFFD')) text else decoded
        } catch (_: Exception) {
            text
        }
    }

    // Exact port of Lysagxra/BunkrDownloader src/crawlers/crawler_utils.py: _format_item_filename()
    internal fun formatItemFilename(originalFilename: String, urlBasedFilename: String): String {
        val orig = originalFilename.trim()
        val urlName = urlBasedFilename.trim()
        if (orig.isBlank()) return urlName.ifBlank { "bunkr_file" }
        if (urlName.isBlank() || orig == urlName) return orig

        val origDot = orig.lastIndexOf('.')
        val urlDot = urlName.lastIndexOf('.')
        val origBase = if (origDot > 0) orig.substring(0, origDot) else orig
        val origExt = if (origDot > 0) orig.substring(origDot) else if (urlDot > 0) urlName.substring(urlDot) else ""
        val urlBase = if (urlDot > 0) urlName.substring(0, urlDot) else urlName

        if (urlBase == origBase || urlBase.startsWith("$origBase-") || urlBase.startsWith("${origBase}_")) {
            return if (urlDot > 0) urlName else "$urlBase$origExt"
        }
        val cleanOrigBase = sanitizePathSegment(origBase, "file")
        return "$cleanOrigBase-$urlBase$origExt"
    }

    internal fun unescapeJsPath(value: String): String {
        val unicodeDecoded = UNICODE_ESCAPE_REGEX.replace(value) { match ->
            match.groupValues[1].toInt(16).toChar().toString()
        }
        return unicodeDecoded.replace("\\/", "/").replace("\\\\", "\\")
    }

    internal fun extractPageVars(doc: Document): Map<String, String> {
        for (script in doc.select("script")) {
            val content = script.data()
            if (content.contains("var jsCDN")) {
                val result = mutableMapOf<String, String>()
                for (match in JS_VARS_REGEX.findAll(content)) {
                    val key = match.groupValues[1]
                    val rawVal = match.groupValues[2].trim().trim('\'', '"')
                    result[key] = unescapeJsPath(rawVal)
                }
                return result
            }
        }
        return emptyMap()
    }

    private fun extractFileId(doc: Document): String? {
        return doc.selectFirst("script[data-file-id]")?.attr("data-file-id")
            ?: doc.selectFirst("[data-file-id]")?.attr("data-file-id")
            ?: Regex("""/file/(\d+)""").find(doc.html())?.groupValues?.getOrNull(1)
    }

    // Exact port of Lysagxra/BunkrDownloader: POST https://dl.bunkr.cr/api/_001_v2 {"id": fileId} with retries
    private suspend fun fetchDownloadApiUrl(fileId: String): String? {
        val payload = JSONObject().put("id", fileId).toString()
        for (attempt in 1..API_MAX_RETRIES) {
            try {
                val req = Request.Builder()
                    .url(DOWNLOAD_API_URL)
                    .post(payload.toRequestBody("application/json".toMediaType()))
                    .header("User-Agent", USER_AGENT)
                    .header("Accept", "application/json")
                    .header("Accept-Encoding", "gzip, deflate")
                    .build()

                client.newCall(req).execute().use { resp ->
                    if (resp.isSuccessful) {
                        val body = resp.body?.string().orEmpty()
                        if (body.isNotBlank()) {
                            val json = JSONObject(body)
                            val mediafiles = json.optString("mediafiles")
                            val path = json.optString("path")
                            if (mediafiles.startsWith("http") && path.isNotBlank()) {
                                val parsed = URI(mediafiles)
                                val normalizedPath = if (path.startsWith("/")) path else "/$path"
                                return "${parsed.scheme}://${parsed.authority}$normalizedPath"
                            }
                            val parsedUrl = parseBunkrApiJson(json)
                            if (!parsedUrl.isNullOrBlank()) return parsedUrl
                        }
                    }
                }
            } catch (_: Exception) {
                // Retry with backoff
            }
            if (attempt < API_MAX_RETRIES) {
                delay(API_BASE_DELAY_MS * (1L shl (attempt - 1)))
            }
        }
        return null
    }

    // Exact port of Lysagxra/BunkrDownloader: GET https://sign-1sze5u7f.cdn.cr/sign?path=... with retries
    private suspend fun signMediaUrl(cdnUrl: String?, unsignedUrl: String?, itemUrl: String): String? {
        if (cdnUrl.isNullOrBlank() && unsignedUrl.isNullOrBlank()) return null

        val mediaPath = if (!cdnUrl.isNullOrBlank()) {
            runCatching { URI(cdnUrl).path }.getOrNull()
        } else {
            val slug = runCatching {
                URI(unsignedUrl ?: itemUrl).path.substringAfterLast('/')
            }.getOrNull()
            if (!slug.isNullOrBlank()) "/storage/media/$slug" else null
        }

        val baseUrl = cdnUrl ?: unsignedUrl ?: return null
        if (mediaPath.isNullOrBlank()) return baseUrl

        val encodedPath = URLEncoder.encode(mediaPath, "UTF-8")
        for (attempt in 1..API_MAX_RETRIES) {
            try {
                val req = Request.Builder()
                    .url("$SIGN_API_URL?path=$encodedPath")
                    .get()
                    .header("User-Agent", USER_AGENT)
                    .header("Accept", "application/json")
                    .build()

                client.newCall(req).execute().use { resp ->
                    if (resp.isSuccessful) {
                        val body = resp.body?.string().orEmpty()
                        if (body.isNotBlank()) {
                            return buildSignedCdnUrl(baseUrl, JSONObject(body))
                        }
                    }
                }
            } catch (_: Exception) {
                // Retry with backoff
            }
            if (attempt < API_MAX_RETRIES) {
                delay(API_BASE_DELAY_MS * (1L shl (attempt - 1)))
            }
        }
        return cdnUrl ?: unsignedUrl
    }

    internal fun buildSignedCdnUrl(baseUrl: String, signJson: JSONObject): String {
        val token = signJson.optString("token")
        val ex = signJson.optString("ex")
        return if (token.isNotBlank() && ex.isNotBlank()) {
            val sep = if (baseUrl.contains("?")) "&" else "?"
            "$baseUrl${sep}token=$token&ex=$ex"
        } else {
            baseUrl
        }
    }

    // Exact port of Lysagxra/BunkrDownloader: extract_next_album_pages()
    internal fun extractNextAlbumPages(doc: Document, baseAlbumUrl: String): List<String> {
        val nav = doc.selectFirst("nav.pagination") ?: return emptyList()
        val numbers = Regex("""\d+""").findAll(nav.text()).mapNotNull { it.value.toIntOrNull() }.toList()
        val maxPage = numbers.maxOrNull() ?: return emptyList()
        if (maxPage <= 1) return emptyList()
        return (2..maxPage.coerceAtMost(100)).map { page -> "$baseAlbumUrl?page=$page" }
    }

    internal fun collectItemLinks(doc: Document, hostPage: String, out: LinkedHashSet<String>) {
        // Primary selector from Lysagxra/BunkrDownloader crawler_utils.py
        for (a in doc.select("a[href]")) {
            val cls = a.className()
            if (cls.contains("after:absolute") && cls.contains("after:inset-0")) {
                val href = a.attr("href").trim()
                val full = when {
                    href.startsWith("http") -> href
                    href.startsWith("/") -> "$hostPage$href"
                    else -> ""
                }
                if (full.startsWith("http")) out.add(full)
            }
        }

        // Standard /f/, /v/, /i/, /d/ fallback selectors
        val selectors = listOf(
            "a[href*=\"/f/\"]",
            "a[href*=\"/v/\"]",
            "a[href*=\"/i/\"]",
            "a[href*=\"/d/\"]",
            ".grid-images a[href]",
            ".theItem a[href]"
        )
        for (selector in selectors) {
            for (el in doc.select(selector)) {
                val absUrl = el.absUrl("href").trim()
                if (absUrl.startsWith("http") &&
                    (absUrl.contains("/f/") || absUrl.contains("/v/") || absUrl.contains("/i/") || absUrl.contains("/d/"))
                ) {
                    out.add(absUrl)
                }
            }
        }
    }

    internal fun parseAlbumFilesJs(html: String): List<BunkrAlbumEntry> {
        val marker = "window.albumFiles = ["
        val startIdx = html.indexOf(marker)
        if (startIdx == -1) return emptyList()
        val afterStart = html.substring(startIdx + marker.length)
        val scriptEnd = afterStart.indexOf("</script>")
        val block = if (scriptEnd != -1) afterStart.substring(0, scriptEnd) else afterStart

        val entries = mutableListOf<BunkrAlbumEntry>()
        val objectRegex = Regex("""\{([^}]+)\}""")
        val idRegex = Regex("""\bid\s*:\s*["']?(\d+)["']?""")
        val originalRegex = Regex("""\boriginal\s*:\s*["']((?:\\.|[^"'])*)["']""")
        val nameRegex = Regex("""\bname\s*:\s*["']((?:\\.|[^"'])*)["']""")
        val sizeRegex = Regex("""\bsize\s*:\s*(\d+)""")

        for (match in objectRegex.findAll(block)) {
            val obj = match.groupValues[1]
            val id = idRegex.find(obj)?.groupValues?.getOrNull(1)?.trim() ?: continue
            val rawName = originalRegex.find(obj)?.groupValues?.getOrNull(1)
                ?: nameRegex.find(obj)?.groupValues?.getOrNull(1)
                ?: "bunkr_$id"
            val unescaped = rawName.replace("\\'", "'").replace("\\\"", "\"").replace("\\\\", "\\")
            val size = sizeRegex.find(obj)?.groupValues?.getOrNull(1)?.toLongOrNull() ?: -1L
            entries.add(BunkrAlbumEntry(id = id, name = unescaped, sizeBytes = size))
        }
        return entries
    }

    internal fun parseBunkrApiJson(json: JSONObject): String? {
        val rawUrl = json.optString("url")
        if (rawUrl.isBlank()) return null
        return if (json.optBoolean("encrypted", false)) {
            val timestamp = json.optLong("timestamp", 0L)
            if (timestamp <= 0L) return null
            decryptBunkrUrl(rawUrl, timestamp)
        } else {
            rawUrl
        }
    }

    internal fun decryptBunkrUrl(encryptedBase64: String, timestamp: Long): String? {
        return try {
            val secretKey = "$SECRET_KEY_BASE${timestamp / 3600L}".toByteArray(Charsets.UTF_8)
            val encryptedBytes = Base64.getMimeDecoder().decode(encryptedBase64)
            val decrypted = ByteArray(encryptedBytes.size)
            for (i in encryptedBytes.indices) {
                decrypted[i] = (encryptedBytes[i].toInt() xor secretKey[i % secretKey.size].toInt()).toByte()
            }
            val result = String(decrypted, Charsets.UTF_8)
            if (result.startsWith("http")) result else null
        } catch (_: Exception) {
            null
        }
    }

    internal fun extractDirectUrlFromHtml(doc: Document): String? {
        val candidates = listOfNotNull(
            doc.selectFirst("video source[src]")?.absUrl("src"),
            doc.selectFirst("video[src]")?.absUrl("src"),
            doc.selectFirst("a#czmDownloadz[href]")?.absUrl("href"),
            doc.selectFirst("a.btn-main[href]")?.absUrl("href"),
            doc.selectFirst("a[download][href]")?.absUrl("href"),
            doc.selectFirst("a[href*=\"get.bunkrr\"]")?.absUrl("href"),
            doc.selectFirst("a[href*=\"get.bunkr\"]")?.absUrl("href"),
            doc.selectFirst("a[href*=\"dl.bunkr\"]")?.absUrl("href"),
            doc.selectFirst("a[href*=\"cdn.cr\"]")?.absUrl("href"),
            doc.selectFirst("img.max-h-full[src]")?.absUrl("src"),
            doc.selectFirst("figure img[src]")?.absUrl("src")
        )
        return candidates.firstOrNull { it.startsWith("http") && !it.endsWith(".svg") }
    }

    /**
     * Exact match to Lysagxra/BunkrDownloader fetch_page():
     * Automatically swaps domain to bunkr.cr on HTTP 403 (DDoS-Guard) or connection error.
     */
    private suspend fun fetchDocumentWithFallback(url: String): Document {
        var currentUrl = url
        var triedFallback = false
        var lastError: Exception? = null

        for (attempt in 1..3) {
            try {
                val req = Request.Builder()
                    .url(currentUrl)
                    .get()
                    .header("User-Agent", USER_AGENT)
                    .header("Accept", "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8")
                    .build()

                var switchToFallback: String? = null
                val parsedDoc: Document? = client.newCall(req).execute().use { response ->
                    if (response.code == 403 && !triedFallback) {
                        triedFallback = true
                        val fallback = replaceDomainWithFallback(currentUrl)
                        if (fallback != currentUrl) {
                            switchToFallback = fallback
                            return@use null
                        }
                    }
                    val html = response.body?.string().orEmpty()
                    if (!response.isSuccessful) {
                        val reason = when (response.code) {
                            403 -> "DDoS-Guard isteği engelledi (HTTP 403)"
                            500 -> "Bunkr sunucu hatası (HTTP 500)"
                            502 -> "Bunkr ağ geçidi hatası / çevrimdışı (HTTP 502)"
                            else -> "Bunkr sayfası açılamadı (HTTP ${response.code})"
                        }
                        throw IOException(reason)
                    }
                    Jsoup.parse(html, response.request.url.toString())
                }
                if (switchToFallback != null) {
                    currentUrl = switchToFallback!!
                    continue
                }
                if (parsedDoc != null) return parsedDoc
            } catch (e: IOException) {
                lastError = e
                if (!triedFallback) {
                    triedFallback = true
                    val fallback = replaceDomainWithFallback(currentUrl)
                    if (fallback != currentUrl) {
                        currentUrl = fallback
                        continue
                    }
                }
                if (attempt < 3) {
                    delay(1200L * attempt)
                }
            }
        }
        throw lastError ?: IOException("Bunkr sayfası açılamadı: $url")
    }

    private fun extractFileNameFromUrl(url: String): String {
        val path = url.substringBefore("?").substringAfterLast("/")
        return try {
            URLDecoder.decode(path, "UTF-8")
        } catch (_: Exception) {
            path
        }
    }

    private fun isNetworkOrBlockError(e: Exception): Boolean {
        return e is UnknownHostException ||
            e is ConnectException ||
            e is SSLException ||
            e is SocketTimeoutException
    }

    private fun friendlyNetworkError(e: Exception): String {
        return when (e) {
            is UnknownHostException -> "Alan adı çözümlenemedi"
            is SSLException -> "SSL/sertifika hatası"
            is SocketTimeoutException -> "Bağlantı zaman aşımı"
            is ConnectException -> "Sunucuya bağlanılamadı"
            else -> e.message ?: e.javaClass.simpleName
        }
    }
}
