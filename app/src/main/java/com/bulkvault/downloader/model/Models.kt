package com.bulkvault.downloader.model

import java.util.Locale
import java.util.UUID

enum class Platform(val displayName: String) {
    GOFILE("Gofile.io"),
    BUNKR("Bunkr"),
    UNKNOWN("Bilinmeyen")
}

enum class QueueStatus(val labelTr: String) {
    PENDING("Sırada"),
    RESOLVING("Link çözülüyor"),
    DOWNLOADING("İndiriliyor"),
    COMPLETED("Tamamlandı"),
    FAILED("Hata"),
    CANCELLED("İptal edildi")
}

enum class FileStatus(val labelTr: String) {
    QUEUED("Bekliyor"),
    DOWNLOADING("İndiriliyor"),
    COMPLETED("Tamamlandı"),
    SKIPPED("Mevcut (Atlandı)"),
    FAILED("Hata"),
    CANCELLED("İptal edildi")
}

data class QueueItem(
    val id: String = UUID.randomUUID().toString(),
    val url: String,
    val platform: Platform = detectPlatform(url),
    val password: String? = null,
    val customFolderName: String? = null,
    val status: QueueStatus = QueueStatus.PENDING,
    val statusDetail: String = "",
    val folderName: String = "",
    val totalFiles: Int = 0,
    val completedFiles: Int = 0,
    val skippedFiles: Int = 0,
    val failedFiles: Int = 0,
    val errorMessage: String? = null
)

data class DownloadFileItem(
    val id: String = UUID.randomUUID().toString(),
    val queueItemId: String,
    val platform: Platform,
    val fileName: String,
    val relativeFolder: String,
    val downloadUrl: String,
    val headers: Map<String, String> = emptyMap(),
    val totalBytes: Long = -1L,
    val downloadedBytes: Long = 0L,
    val speedBytesPerSec: Long = 0L,
    val status: FileStatus = FileStatus.QUEUED,
    val errorMessage: String? = null
) {
    val progress: Float
        get() = when {
            status == FileStatus.COMPLETED || status == FileStatus.SKIPPED -> 1f
            totalBytes > 0L -> (downloadedBytes.toFloat() / totalBytes.toFloat()).coerceIn(0f, 1f)
            else -> 0f
        }
}

data class ExtractedFile(
    val fileName: String,
    val relativeFolder: String,
    val downloadUrl: String,
    val sizeBytes: Long = -1L,
    val headers: Map<String, String> = emptyMap()
)

data class ExtractionResult(
    val folderName: String,
    val files: List<ExtractedFile>
)

data class DownloaderUiState(
    val queueItems: List<QueueItem> = emptyList(),
    val fileItems: List<DownloadFileItem> = emptyList(),
    val isRunning: Boolean = false,
    val isPaused: Boolean = false,
    val maxConcurrency: Int = 3,
    val skipExisting: Boolean = true,
    val folderPerFile: Boolean = false,
    val gofileWtSalt: String = "12af056dacea0b",
    val totalSpeedBytesPerSec: Long = 0L,
    val statusBanner: String = "Hazır — Gofile.io veya Bunkr linklerini yapıştırın"
) {
    val activeCount: Int get() = fileItems.count { it.status == FileStatus.DOWNLOADING }
    val completedCount: Int get() = fileItems.count { it.status == FileStatus.COMPLETED }
    val skippedCount: Int get() = fileItems.count { it.status == FileStatus.SKIPPED }
    val failedCount: Int get() = fileItems.count { it.status == FileStatus.FAILED }
    val totalFileCount: Int get() = fileItems.size
}

fun detectPlatform(url: String): Platform {
    val lower = url.trim().lowercase(Locale.US)
    return when {
        lower.contains("gofile.io") -> Platform.GOFILE
        Regex("""https?://([a-z0-9-]+\.)*bunkrr?\.[a-z]{2,10}/""").containsMatchIn(lower) -> Platform.BUNKR
        lower.contains("bunkr") -> Platform.BUNKR
        else -> Platform.UNKNOWN
    }
}

fun sanitizePathSegment(raw: String, fallback: String = "BulkVault"): String {
    val cleaned = raw
        .replace(Regex("""[\\/:*?"<>|\r\n\t]"""), "_")
        .replace(Regex("""\s+"""), " ")
        .trim()
        .trimEnd('.')
        .take(100)
    return if (cleaned.isBlank()) fallback else cleaned
}

fun formatBytes(bytes: Long): String {
    if (bytes < 0L) return "?"
    if (bytes < 1024L) return "$bytes B"
    val kb = bytes / 1024.0
    if (kb < 1024.0) return String.format(Locale.US, "%.1f KB", kb)
    val mb = kb / 1024.0
    if (mb < 1024.0) return String.format(Locale.US, "%.1f MB", mb)
    val gb = mb / 1024.0
    return String.format(Locale.US, "%.2f GB", gb)
}

fun formatSpeed(bytesPerSec: Long): String {
    if (bytesPerSec <= 0L) return "0 KB/s"
    return "${formatBytes(bytesPerSec)}/s"
}
