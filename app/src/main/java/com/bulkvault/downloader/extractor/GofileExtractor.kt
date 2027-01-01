package com.bulkvault.downloader.extractor

import com.bulkvault.downloader.model.ExtractedFile
import com.bulkvault.downloader.model.ExtractionResult
import com.bulkvault.downloader.model.sanitizePathSegment
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.io.IOException
import java.net.ConnectException
import java.net.SocketTimeoutException
import java.net.URLEncoder
import java.net.UnknownHostException
import java.security.MessageDigest
import javax.net.ssl.SSLException

/**
 * Direct Kotlin port of Lysagxra/GoFileDownloader enhanced with live secret
 * extraction from https://gofile.io/js/wt.obf.js so retired secrets are never sent
 * (Gofile server auto-bans IPs for 1h on invalid X-Website-Token signatures).
 */
class GofileExtractor(private val client: OkHttpClient) {

    companion object {
        private const val GOFILE_API = "https://api.gofile.io"
        private const val GOFILE_API_ACCOUNTS = "$GOFILE_API/accounts"
        private const val WT_SCRIPT_URL = "https://gofile.io/js/wt.obf.js"
        private const val SITE_ROOT = "https://gofile.io"

        // Exact constants from Lysagxra/GoFileDownloader src/config.py
        const val USER_AGENT = "Mozilla/5.0"
        const val LOCALE = "en-US"
        const val TOKEN_WINDOW_SEC = 14400L
        const val DEFAULT_WT_SALT = "12af056dacea0b"

        // Free/guest max page size from Gofile's displayPrefs.js (1000 is Premium-only)
        private const val PAGE_SIZE = 100
        private const val MAX_PAGES = 100
        private const val LIVE_SALT_TTL_MS = 3L * 60L * 60L * 1000L // 3h (< Gofile's 6h cap)

        // Retired secrets that must never be reused from old SharedPreferences
        val RETIRED_SALTS = setOf("5d4f7g8sd45fsd", "9844d94d963d30")
    }

    @Volatile
    private var cachedGuestToken: String? = null

    @Volatile
    private var cachedLiveSalt: String? = null

    @Volatile
    private var cachedLiveSaltAtMs: Long = 0L

    suspend fun extract(
        url: String,
        password: String? = null,
        wtSalt: String = DEFAULT_WT_SALT,
        onProgress: (String) -> Unit = {}
    ): ExtractionResult = withContext(Dispatchers.IO) {
        val contentId = extractContentId(url)
            ?: throw IllegalArgumentException("Geçersiz Gofile.io linki: $url")

        val passwordHash = password?.takeIf { it.isNotBlank() }?.let { sha256(it) }

        try {
            // Step 1: Obtain current live salt from https://gofile.io/js/wt.obf.js (never send retired salts!)
            onProgress("Gofile güncel anahtarı doğrulanıyor...")
            val activeSalt = resolveActiveSalt(wtSalt)

            // Step 2: Create anonymous guest token (POST /accounts with COMMON_HEADERS, matching Lysagxra)
            onProgress("Gofile bağlantısı kuruluyor...")
            val token = getOrCreateGuestToken(forceRefresh = false)

            // Step 3: Fetch folder / file tree recursively
            onProgress("Klasör içeriği okunuyor ($contentId)...")
            val files = mutableListOf<ExtractedFile>()
            val visitedIds = mutableSetOf<String>()
            val topLevelCount = IntArray(1)

            val rootName = parseLinksRecursive(
                contentId = contentId,
                token = token,
                passwordHash = passwordHash,
                activeSalt = activeSalt,
                parentPath = "",
                isRoot = true,
                outFiles = files,
                topLevelCount = topLevelCount,
                visitedIds = visitedIds,
                allowTokenRetry = true,
                onProgress = onProgress
            )

            val uniqueFiles = files.distinctBy { it.downloadUrl }
            if (uniqueFiles.isEmpty()) {
                throw IOException("Gofile klasöründe indirilebilir dosya bulunamadı.")
            }

            val subCount = (uniqueFiles.size - topLevelCount[0]).coerceAtLeast(0)
            val summary = if (subCount > 0) {
                "Hazır: ${uniqueFiles.size} dosya (${topLevelCount[0]} üst + $subCount alt klasör)"
            } else {
                "Hazır: ${uniqueFiles.size} dosya"
            }
            onProgress(summary)

            ExtractionResult(
                folderName = sanitizePathSegment(rootName, "Gofile_$contentId"),
                files = uniqueFiles
            )
        } catch (netEx: Exception) {
            if (isNetworkOrBlockError(netEx)) {
                throw IOException(
                    "Gofile'a bağlanılamadı (${friendlyNetworkError(netEx)}). Ağ engeli veya VPN bağlantısını kontrol edin."
                )
            }
            throw netEx
        }
    }

    internal fun extractContentId(url: String): String? {
        val cleaned = url.trim().substringBefore("?").substringBefore("#").trimEnd('/')
        val match = Regex("""gofile\.io/d/([A-Za-z0-9_-]+)""", RegexOption.IGNORE_CASE).find(cleaned)
        return match?.groupValues?.getOrNull(1)
    }

    internal fun generateDynamicWt(
        accountToken: String,
        epochSeconds: Long = System.currentTimeMillis() / 1000L,
        userAgent: String = USER_AGENT,
        language: String = LOCALE,
        salt: String = DEFAULT_WT_SALT
    ): String {
        val timeWindow = epochSeconds / TOKEN_WINDOW_SEC
        val raw = "$userAgent::$language::$accountToken::$timeWindow::$salt"
        return sha256(raw)
    }

    /**
     * Extracts the live hex-escaped secret literal from https://gofile.io/js/wt.obf.js
     * inside `function generateWT(...)`. Returns null if the script format changes.
     */
    internal fun extractSecretFromWtObfJs(jsSource: String): String? {
        val fnStart = jsSource.indexOf("function generateWT")
        if (fnStart == -1) return null
        val fnSlice = jsSource.substring(fnStart, (fnStart + 2200).coerceAtMost(jsSource.length))
        val hexLiteralRegex = Regex("""['"]((?:\\x[0-9a-fA-F]{2}){10,32})['"]""")
        val byteRegex = Regex("""\\x([0-9a-fA-F]{2})""")

        for (match in hexLiteralRegex.findAll(fnSlice)) {
            val decoded = buildString {
                for (b in byteRegex.findAll(match.groupValues[1])) {
                    append(b.groupValues[1].toInt(16).toChar())
                }
            }
            // Gofile wt secrets are lowercase hex/alphanumeric strings (e.g. 12af056dacea0b)
            if (decoded.matches(Regex("""^[0-9a-fA-F]{10,32}$"""))) {
                return decoded
            }
        }
        return null
    }

    private fun resolveActiveSalt(userConfiguredSalt: String): String {
        val custom = userConfiguredSalt.trim()
        if (custom.isNotBlank() && custom != DEFAULT_WT_SALT && custom !in RETIRED_SALTS) {
            return custom
        }

        val now = System.currentTimeMillis()
        val cached = cachedLiveSalt
        if (cached != null && (now - cachedLiveSaltAtMs) < LIVE_SALT_TTL_MS) {
            return cached
        }

        val fetched = try {
            val req = Request.Builder()
                .url(WT_SCRIPT_URL)
                .get()
                .header("User-Agent", USER_AGENT)
                .header("Accept", "*/*")
                .header("Referer", "$SITE_ROOT/")
                .build()
            client.newCall(req).execute().use { resp ->
                if (resp.isSuccessful) {
                    val body = resp.body?.string().orEmpty()
                    extractSecretFromWtObfJs(body)
                } else null
            }
        } catch (_: Exception) {
            null
        }

        if (!fetched.isNullOrBlank()) {
            cachedLiveSalt = fetched
            cachedLiveSaltAtMs = now
            return fetched
        }
        return DEFAULT_WT_SALT
    }

    // Exact match to Lysagxra/GoFileDownloader src/gofile_utils.py: get_account_token()
    private fun getOrCreateGuestToken(forceRefresh: Boolean): String {
        if (!forceRefresh) {
            cachedGuestToken?.let { return it }
        }

        val request = Request.Builder()
            .url(GOFILE_API_ACCOUNTS)
            .post(ByteArray(0).toRequestBody(null))
            .header("User-Agent", USER_AGENT)
            .header("Accept", "*/*")
            .header("Connection", "keep-alive")
            .build()

        client.newCall(request).execute().use { response ->
            val body = response.body?.string().orEmpty()
            if (!response.isSuccessful) {
                throw IOException("Gofile bağlantısı açılamadı (HTTP ${response.code})")
            }
            val json = JSONObject(body)
            if (json.optString("status") != "ok") {
                throw IOException("Gofile hesap hatası: ${json.optString("status")}")
            }
            val token = json.getJSONObject("data").getString("token")
            cachedGuestToken = token
            return token
        }
    }

    // Exact match to Lysagxra/GoFileDownloader downloader.py: _prepare_headers(include_auth=True)
    private fun queryContentJson(
        contentId: String,
        token: String,
        passwordHash: String?,
        wt: String,
        page: Int
    ): Pair<Int, JSONObject> {
        val urlBuilder = StringBuilder(
            "$GOFILE_API/contents/${URLEncoder.encode(contentId, "UTF-8")}?cache=true&page=$page&pageSize=$PAGE_SIZE&sortField=createTime&sortDirection=1"
        )
        if (!passwordHash.isNullOrBlank()) {
            urlBuilder.append("&password=").append(URLEncoder.encode(passwordHash, "UTF-8"))
        }

        val request = Request.Builder()
            .url(urlBuilder.toString())
            .get()
            .header("User-Agent", USER_AGENT)
            .header("Accept", "*/*")
            .header("Connection", "keep-alive")
            .header("Sec-Fetch-Dest", "empty")
            .header("Sec-Fetch-Mode", "cors")
            .header("Sec-Fetch-Site", "same-site")
            .header("Pragma", "no-cache")
            .header("Cache-Control", "no-cache")
            .header("Authorization", "Bearer $token")
            .header("X-Website-Token", wt)
            .header("X-BL", LOCALE)
            .build()

        client.newCall(request).execute().use { response ->
            val body = response.body?.string().orEmpty()
            if (body.isBlank()) {
                throw IOException("Gofile API boş yanıt döndürdü (HTTP ${response.code})")
            }
            return response.code to JSONObject(body)
        }
    }

    /**
     * Exact match to Lysagxra/GoFileDownloader downloader.py: _prepare_headers(url=download_link, include_auth=False).
     * Critically, Authorization is NOT included on file download requests.
     */
    internal fun buildDownloadHeaders(token: String, downloadUrl: String): Map<String, String> {
        val adjustedReferer = if (downloadUrl.endsWith("/")) downloadUrl else "$downloadUrl/"
        val headers = mutableMapOf(
            "User-Agent" to USER_AGENT,
            "Accept" to "*/*",
            "Connection" to "keep-alive",
            "Sec-Fetch-Dest" to "empty",
            "Sec-Fetch-Mode" to "cors",
            "Sec-Fetch-Site" to "same-site",
            "Pragma" to "no-cache",
            "Cache-Control" to "no-cache",
            "Referer" to adjustedReferer,
            "Origin" to downloadUrl
        )
        if (token.isNotBlank()) {
            headers["Cookie"] = "accountToken=$token"
        }
        return headers
    }

    private fun parseLinksRecursive(
        contentId: String,
        token: String,
        passwordHash: String?,
        activeSalt: String,
        parentPath: String,
        isRoot: Boolean,
        outFiles: MutableList<ExtractedFile>,
        topLevelCount: IntArray,
        visitedIds: MutableSet<String>,
        allowTokenRetry: Boolean,
        onProgress: (String) -> Unit
    ): String {
        if (!visitedIds.add(contentId)) {
            return sanitizePathSegment(contentId, "Gofile_$contentId")
        }

        var currentToken = token
        var folderName = sanitizePathSegment(contentId, "Gofile_$contentId")
        var currentRelativePath = if (parentPath.isBlank()) folderName else "$parentPath/$folderName"
        val subFolders = mutableListOf<String>()

        var page = 1
        while (page <= MAX_PAGES) {
            val wt = generateDynamicWt(currentToken, salt = activeSalt)
            var (httpCode, json) = queryContentJson(contentId, currentToken, passwordHash, wt, page)
            var status = json.optString("status")

            if (allowTokenRetry && (httpCode == 401 || status == "error-token" || status == "error-wrongToken")) {
                currentToken = getOrCreateGuestToken(forceRefresh = true)
                val retryWt = generateDynamicWt(currentToken, salt = activeSalt)
                val retry = queryContentJson(contentId, currentToken, passwordHash, retryWt, page)
                httpCode = retry.first
                json = retry.second
                status = json.optString("status")
            }

            if (status != "ok") {
                val friendly = when {
                    status.contains("notFound", ignoreCase = true) -> "Gofile klasörü bulunamadı veya silinmiş."
                    status.contains("password", ignoreCase = true) -> "Bu Gofile klasörü şifre korumalı. Lütfen şifre girin."
                    status.contains("rateLimit", ignoreCase = true) -> "Gofile hız limiti aşıldı, biraz bekleyip tekrar deneyin."
                    status.contains("notPremium", ignoreCase = true) -> "Gofile token doğrulaması reddedildi (HTTP $httpCode)."
                    else -> "Gofile hatası: $status (HTTP $httpCode)"
                }
                throw IOException(friendly)
            }

            val data = json.getJSONObject("data")
            val hasPassword = data.has("password") && data.optBoolean("password", false)
            val passwordStatus = data.optString("passwordStatus")
            if ((hasPassword && passwordStatus != "passwordOk") ||
                passwordStatus == "passwordRequired" ||
                passwordStatus == "passwordWrong"
            ) {
                throw IOException("Bu Gofile klasörü şifreli. Lütfen geçerli şifreyi girin.")
            }

            if (data.optBoolean("canAccess", true).not()) {
                throw IOException("Bu Gofile içeriğine erişim izni yok (gizli veya süresi dolmuş).")
            }

            // Single-file link (Lysagxra: if data["type"] != "folder")
            if (data.optString("type") == "file") {
                val directLink = data.optString("link")
                val name = sanitizePathSegment(data.optString("name", "file_$contentId"), "file_$contentId")
                val baseName = name.substringBeforeLast('.').ifBlank { contentId }
                val singleFolder = if (parentPath.isBlank()) {
                    sanitizePathSegment("$baseName ($contentId)", "Gofile_$contentId")
                } else parentPath
                if (directLink.isNotBlank()) {
                    outFiles.add(
                        ExtractedFile(
                            fileName = name,
                            relativeFolder = singleFolder,
                            downloadUrl = directLink,
                            sizeBytes = data.optLong("size", -1L),
                            headers = buildDownloadHeaders(currentToken, directLink)
                        )
                    )
                    if (isRoot) topLevelCount[0]++
                }
                return singleFolder
            }

            if (page == 1) {
                val rawName = data.optString("name", contentId).trim()
                val code = data.optString("code").ifBlank { contentId }.trim()
                val uniqueRootLabel = if (isRoot && rawName.isNotBlank() && !rawName.equals(code, ignoreCase = true)) {
                    "$rawName ($code)"
                } else {
                    rawName.ifBlank { "Gofile_$code" }
                }
                folderName = sanitizePathSegment(uniqueRootLabel, "Gofile_$code")
                currentRelativePath = if (parentPath.isBlank()) folderName else "$parentPath/$folderName"
            }

            val beforeCount = outFiles.size
            parseFolderChildren(data, currentToken, currentRelativePath, outFiles, subFolders)
            if (isRoot) topLevelCount[0] += (outFiles.size - beforeCount)
            onProgress("$folderName: ${outFiles.size} dosya bulundu (sayfa $page)")

            val hasNextPage = json.optJSONObject("metadata")?.optBoolean("hasNextPage", false)
                ?: data.optBoolean("hasNextPage", false)
            if (!hasNextPage) break
            page++
        }

        for (subId in subFolders.distinct()) {
            if (subId in visitedIds) continue
            try {
                parseLinksRecursive(
                    contentId = subId,
                    token = currentToken,
                    passwordHash = passwordHash,
                    activeSalt = activeSalt,
                    parentPath = currentRelativePath,
                    isRoot = false,
                    outFiles = outFiles,
                    topLevelCount = topLevelCount,
                    visitedIds = visitedIds,
                    allowTokenRetry = allowTokenRetry,
                    onProgress = onProgress
                )
            } catch (_: Exception) {
                // Skip locked or inaccessible subfolder while continuing rest of album
            }
        }

        return folderName
    }

    internal fun parseFolderChildren(
        data: JSONObject,
        token: String,
        currentRelativePath: String,
        outFiles: MutableList<ExtractedFile>,
        outSubFolderIds: MutableList<String>
    ) {
        if (data.optString("type") == "file") {
            val directLink = data.optString("link")
            val name = sanitizePathSegment(data.optString("name", "file"), "file")
            if (directLink.isNotBlank()) {
                outFiles.add(
                    ExtractedFile(
                        fileName = name,
                        relativeFolder = currentRelativePath,
                        downloadUrl = directLink,
                        sizeBytes = data.optLong("size", -1L),
                        headers = buildDownloadHeaders(token, directLink)
                    )
                )
            }
            return
        }

        val children = data.optJSONObject("children") ?: data.optJSONObject("contents") ?: return
        val keys = children.keys()

        while (keys.hasNext()) {
            val childKey = keys.next()
            val item = children.optJSONObject(childKey) ?: continue
            when (item.optString("type")) {
                "folder" -> {
                    val subId = item.optString("id").ifBlank { item.optString("code") }
                    if (subId.isNotBlank()) outSubFolderIds.add(subId)
                }
                "file" -> {
                    val directLink = item.optString("link")
                    val name = sanitizePathSegment(item.optString("name", "file_$childKey"), "file_$childKey")
                    val size = item.optLong("size", -1L)
                    if (directLink.isNotBlank()) {
                        outFiles.add(
                            ExtractedFile(
                                fileName = name,
                                relativeFolder = currentRelativePath,
                                downloadUrl = directLink,
                                sizeBytes = size,
                                headers = buildDownloadHeaders(token, directLink)
                            )
                        )
                    }
                }
            }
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

    private fun sha256(input: String): String {
        val bytes = MessageDigest.getInstance("SHA-256").digest(input.toByteArray(Charsets.UTF_8))
        return bytes.joinToString("") { "%02x".format(it) }
    }
}
