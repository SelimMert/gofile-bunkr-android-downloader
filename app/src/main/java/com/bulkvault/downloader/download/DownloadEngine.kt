package com.bulkvault.downloader.download

import android.content.Context
import android.content.Intent
import android.os.Build
import com.bulkvault.downloader.extractor.BunkrExtractor
import com.bulkvault.downloader.extractor.GofileExtractor
import com.bulkvault.downloader.model.DownloadFileItem
import com.bulkvault.downloader.model.DownloaderUiState
import com.bulkvault.downloader.model.FileStatus
import com.bulkvault.downloader.model.Platform
import com.bulkvault.downloader.model.QueueItem
import com.bulkvault.downloader.model.QueueStatus
import com.bulkvault.downloader.model.detectPlatform
import com.bulkvault.downloader.model.sanitizePathSegment
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

class DownloadEngine private constructor(private val appContext: Context) {

    companion object {
        @Volatile
        private var INSTANCE: DownloadEngine? = null

        fun getInstance(context: Context): DownloadEngine {
            return INSTANCE ?: synchronized(this) {
                INSTANCE ?: DownloadEngine(context.applicationContext).also { INSTANCE = it }
            }
        }
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val prefs = appContext.getSharedPreferences("bulkvault_prefs", Context.MODE_PRIVATE)

    private val apiClient: OkHttpClient = OkHttpClient.Builder()
        .protocols(listOf(Protocol.HTTP_1_1))
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(15, TimeUnit.SECONDS)
        .writeTimeout(10, TimeUnit.SECONDS)
        .callTimeout(20, TimeUnit.SECONDS)
        .retryOnConnectionFailure(true)
        .followRedirects(true)
        .followSslRedirects(true)
        .build()

    private val httpClient: OkHttpClient = OkHttpClient.Builder()
        .protocols(listOf(Protocol.HTTP_1_1))
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .writeTimeout(30, TimeUnit.SECONDS)
        .retryOnConnectionFailure(true)
        .followRedirects(true)
        .followSslRedirects(true)
        .build()

    private val gofileExtractor = GofileExtractor(apiClient)
    private val bunkrExtractor = BunkrExtractor(apiClient)
    private val storage = DownloadStorage(appContext)

    private val _uiState = MutableStateFlow(
        DownloaderUiState(
            folderPerFile = prefs.getBoolean("folder_per_file", false),
            gofileWtSalt = run {
                val saved = prefs.getString("gofile_wt_salt", GofileExtractor.DEFAULT_WT_SALT)
                    ?.trim()
                    .orEmpty()
                if (saved.isBlank() || saved in GofileExtractor.RETIRED_SALTS) {
                    prefs.edit().putString("gofile_wt_salt", GofileExtractor.DEFAULT_WT_SALT).apply()
                    GofileExtractor.DEFAULT_WT_SALT
                } else {
                    saved
                }
            }
        )
    )
    val uiState: StateFlow<DownloaderUiState> = _uiState.asStateFlow()

    private val isPausedFlow = MutableStateFlow(false)
    private val activeFileJobs = ConcurrentHashMap<String, Job>()
    private var processorJob: Job? = null

    fun setMaxConcurrency(count: Int) {
        val clamped = count.coerceIn(1, 6)
        _uiState.update { it.copy(maxConcurrency = clamped) }
    }

    fun setSkipExisting(enabled: Boolean) {
        _uiState.update { it.copy(skipExisting = enabled) }
    }

    fun setFolderPerFile(enabled: Boolean) {
        prefs.edit().putBoolean("folder_per_file", enabled).apply()
        _uiState.update { it.copy(folderPerFile = enabled) }
    }

    fun setGofileWtSalt(salt: String) {
        val cleaned = salt.trim().ifBlank { GofileExtractor.DEFAULT_WT_SALT }
        prefs.edit().putString("gofile_wt_salt", cleaned).apply()
        _uiState.update { it.copy(gofileWtSalt = cleaned) }
    }

    fun enqueueUrls(
        rawInput: String,
        password: String? = null,
        customFolderName: String? = null
    ): Int {
        val urls = rawInput
            .split(Regex("""[\s\r\n]+"""))
            .map { it.trim() }
            .filter { it.startsWith("http://", ignoreCase = true) || it.startsWith("https://", ignoreCase = true) }
            .distinct()

        if (urls.isEmpty()) return 0

        val cleanCustomFolder = customFolderName?.trim()?.takeIf { it.isNotBlank() }
        val newItems = urls.map { url ->
            QueueItem(
                url = url,
                platform = detectPlatform(url),
                password = password?.takeIf { it.isNotBlank() },
                customFolderName = cleanCustomFolder
            )
        }

        _uiState.update { state ->
            state.copy(
                queueItems = state.queueItems + newItems,
                statusBanner = "${newItems.size} link kuyruğa eklendi"
            )
        }

        startProcessingIfNeeded()
        return newItems.size
    }

    fun togglePause() {
        val nextPaused = !isPausedFlow.value
        isPausedFlow.value = nextPaused
        _uiState.update { state ->
            state.copy(
                isPaused = nextPaused,
                totalSpeedBytesPerSec = if (nextPaused) 0L else state.totalSpeedBytesPerSec,
                statusBanner = if (nextPaused) "İndirmeler duraklatıldı" else "İndirmeler devam ediyor..."
            )
        }
    }

    fun cancelFile(fileId: String) {
        activeFileJobs[fileId]?.cancel()
        updateFile(fileId) {
            it.copy(
                status = FileStatus.CANCELLED,
                speedBytesPerSec = 0L,
                errorMessage = "Kullanıcı tarafından iptal edildi"
            )
        }
        recalcStats()
    }

    fun cancelAll() {
        isPausedFlow.value = false
        processorJob?.cancel()
        processorJob = null
        activeFileJobs.values.forEach { it.cancel() }
        activeFileJobs.clear()
        com.bulkvault.downloader.extractor.WebViewBridge.cancelActive()
        runCatching { apiClient.dispatcher.cancelAll() }
        runCatching { httpClient.dispatcher.cancelAll() }

        _uiState.update { state ->
            state.copy(
                isRunning = false,
                isPaused = false,
                totalSpeedBytesPerSec = 0L,
                statusBanner = "Tüm indirmeler iptal edildi",
                queueItems = state.queueItems.map { q ->
                    if (q.status == QueueStatus.PENDING || q.status == QueueStatus.RESOLVING || q.status == QueueStatus.DOWNLOADING) {
                        q.copy(status = QueueStatus.CANCELLED)
                    } else q
                },
                fileItems = state.fileItems.map { f ->
                    if (f.status == FileStatus.QUEUED || f.status == FileStatus.DOWNLOADING) {
                        f.copy(status = FileStatus.CANCELLED, speedBytesPerSec = 0L)
                    } else f
                }
            )
        }
    }

    fun retryFailed() {
        var hasWork = false
        _uiState.update { state ->
            val updatedQueue = state.queueItems.map { q ->
                if (q.status == QueueStatus.FAILED || q.status == QueueStatus.CANCELLED) {
                    hasWork = true
                    q.copy(status = QueueStatus.PENDING, errorMessage = null)
                } else q
            }
            val updatedFiles = state.fileItems.map { f ->
                if (f.status == FileStatus.FAILED || f.status == FileStatus.CANCELLED) {
                    hasWork = true
                    f.copy(status = FileStatus.QUEUED, downloadedBytes = 0L, speedBytesPerSec = 0L, errorMessage = null)
                } else f
            }
            state.copy(
                queueItems = updatedQueue,
                fileItems = updatedFiles,
                statusBanner = if (hasWork) "Başarısız öğeler yeniden deneniyor..." else state.statusBanner
            )
        }
        if (hasWork) {
            isPausedFlow.value = false
            startProcessingIfNeeded()
        }
    }

    fun clearCompleted() {
        _uiState.update { state ->
            val activeQueueIds = state.queueItems
                .filter { it.status != QueueStatus.COMPLETED && it.status != QueueStatus.CANCELLED }
                .map { it.id }
                .toSet()

            state.copy(
                queueItems = state.queueItems.filter { it.id in activeQueueIds },
                fileItems = state.fileItems.filter {
                    it.status != FileStatus.COMPLETED && it.status != FileStatus.SKIPPED && it.status != FileStatus.CANCELLED
                }
            )
        }
    }

    private fun startProcessingIfNeeded() {
        if (processorJob?.isActive == true) return
        startForegroundServiceSafe()

        processorJob = scope.launch {
            _uiState.update { it.copy(isRunning = true, isPaused = isPausedFlow.value) }
            try {
                while (true) {
                    waitIfPaused()

                    // 1. First process any already-queued retry files
                    val pendingFiles = _uiState.value.fileItems.filter { it.status == FileStatus.QUEUED }
                    if (pendingFiles.isNotEmpty()) {
                        downloadFileBatch(pendingFiles)
                    }

                    // 2. Pick next PENDING album/folder link from the queue
                    val nextQueueItem = _uiState.value.queueItems.firstOrNull { it.status == QueueStatus.PENDING }
                        ?: break

                    processQueueItem(nextQueueItem)
                }

                _uiState.update { state ->
                    state.copy(
                        isRunning = false,
                        totalSpeedBytesPerSec = 0L,
                        statusBanner = "Tamamlandı: ${state.completedCount} indirildi, ${state.skippedCount} atlandı, ${state.failedCount} hata"
                    )
                }
            } catch (_: CancellationException) {
                _uiState.update { it.copy(isRunning = false, totalSpeedBytesPerSec = 0L) }
            } catch (e: Exception) {
                _uiState.update {
                    it.copy(
                        isRunning = false,
                        totalSpeedBytesPerSec = 0L,
                        statusBanner = "Beklenmeyen hata: ${e.message}"
                    )
                }
            }
        }
    }

    private suspend fun processQueueItem(item: QueueItem) {
        updateQueueItem(item.id) {
            it.copy(
                status = QueueStatus.RESOLVING,
                statusDetail = "${item.platform.displayName} bağlantısı kuruluyor...",
                errorMessage = null
            )
        }
        _uiState.update { it.copy(statusBanner = "${item.platform.displayName} linki çözülüyor...") }

        val onProgress: (String) -> Unit = { detail ->
            updateQueueItem(item.id) { it.copy(statusDetail = detail) }
            _uiState.update { it.copy(statusBanner = detail) }
        }

        try {
            val extraction = when (item.platform) {
                Platform.GOFILE -> gofileExtractor.extract(
                    url = item.url,
                    password = item.password,
                    wtSalt = _uiState.value.gofileWtSalt,
                    onProgress = onProgress
                )
                Platform.BUNKR -> bunkrExtractor.extract(
                    url = item.url,
                    onProgress = onProgress
                )
                Platform.UNKNOWN -> throw IllegalArgumentException("Desteklenmeyen site. Sadece Gofile.io ve Bunkr desteklenir.")
            }

            val customRoot = item.customFolderName?.let { sanitizePathSegment(it, extraction.folderName) }
            val resolvedRootFolder = customRoot ?: extraction.folderName
            val perFileFolder = _uiState.value.folderPerFile

            val existingUrls = _uiState.value.fileItems.map { it.downloadUrl }.toSet()
            val newFileItems = extraction.files
                .distinctBy { it.downloadUrl }
                .filter { it.downloadUrl !in existingUrls }
                .map { f ->
                    val baseFolder = if (customRoot != null) {
                        val suffix = f.relativeFolder.removePrefix(extraction.folderName).trimStart('/')
                        if (suffix.isBlank()) customRoot else "$customRoot/$suffix"
                    } else {
                        f.relativeFolder
                    }
                    val finalFolder = if (perFileFolder) {
                        val fileFolder = sanitizePathSegment(f.fileName.substringBeforeLast('.'), "Dosya")
                        "$baseFolder/$fileFolder"
                    } else {
                        baseFolder
                    }
                    DownloadFileItem(
                        queueItemId = item.id,
                        platform = item.platform,
                        fileName = f.fileName,
                        relativeFolder = finalFolder,
                        downloadUrl = f.downloadUrl,
                        headers = f.headers,
                        totalBytes = f.sizeBytes,
                        status = FileStatus.QUEUED
                    )
                }

            if (newFileItems.isEmpty()) {
                updateQueueItem(item.id) {
                    it.copy(
                        status = QueueStatus.COMPLETED,
                        statusDetail = "",
                        folderName = resolvedRootFolder,
                        totalFiles = extraction.files.size,
                        skippedFiles = extraction.files.size
                    )
                }
                return
            }

            updateQueueItem(item.id) {
                it.copy(
                    status = QueueStatus.DOWNLOADING,
                    statusDetail = "",
                    folderName = resolvedRootFolder,
                    totalFiles = newFileItems.size
                )
            }

            _uiState.update { state ->
                state.copy(
                    fileItems = state.fileItems + newFileItems,
                    statusBanner = "$resolvedRootFolder: ${newFileItems.size} dosya indiriliyor..."
                )
            }

            val batchError = downloadFileBatch(newFileItems)

            val allForQueue = _uiState.value.fileItems.filter { it.queueItemId == item.id }
            val completed = allForQueue.count { it.status == FileStatus.COMPLETED }
            val skipped = allForQueue.count { it.status == FileStatus.SKIPPED }
            val failed = allForQueue.count { it.status == FileStatus.FAILED }
            val cancelled = allForQueue.count { it.status == FileStatus.CANCELLED }

            val finalStatus = when {
                cancelled == allForQueue.size && allForQueue.isNotEmpty() -> QueueStatus.CANCELLED
                failed > 0 && completed == 0 && skipped == 0 -> QueueStatus.FAILED
                else -> QueueStatus.COMPLETED
            }

            updateQueueItem(item.id) {
                it.copy(
                    status = finalStatus,
                    statusDetail = "",
                    completedFiles = completed,
                    skippedFiles = skipped,
                    failedFiles = failed,
                    errorMessage = if (completed == 0 && failed > 0) batchError else it.errorMessage
                )
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (e: Exception) {
            val errMsg = e.message?.takeIf { it.isNotBlank() } ?: e.javaClass.simpleName
            updateQueueItem(item.id) {
                it.copy(
                    status = QueueStatus.FAILED,
                    statusDetail = "",
                    errorMessage = errMsg
                )
            }
            _uiState.update {
                it.copy(statusBanner = "Hata (${item.platform.displayName}): $errMsg")
            }
        }
    }

    private suspend fun downloadFileBatch(files: List<DownloadFileItem>): String? = coroutineScope {
        val semaphore = Semaphore(_uiState.value.maxConcurrency)
        val consecutiveFailures = AtomicInteger(0)
        val aborted = AtomicBoolean(false)
        val firstError = AtomicReference<String?>(null)

        files.map { file ->
            async(Dispatchers.IO) {
                semaphore.withPermit {
                    waitIfPaused()
                    if (aborted.get()) {
                        updateFile(file.id) {
                            it.copy(
                                status = FileStatus.FAILED,
                                speedBytesPerSec = 0L,
                                errorMessage = "Art arda bağlantı hatası nedeniyle durduruldu"
                            )
                        }
                        refreshQueueProgress(file.queueItemId)
                        return@withPermit
                    }
                    val job = coroutineContext[Job]
                    if (job != null) activeFileJobs[file.id] = job
                    try {
                        downloadSingleFile(file)
                        val updated = _uiState.value.fileItems.firstOrNull { it.id == file.id }
                        if (updated?.status == FileStatus.COMPLETED || updated?.status == FileStatus.SKIPPED) {
                            consecutiveFailures.set(0)
                        } else if (updated?.status == FileStatus.FAILED) {
                            val host = runCatching {
                                java.net.URI(file.downloadUrl).host
                            }.getOrNull().orEmpty()
                            val detail = if (host.isNotBlank()) "$host: ${updated.errorMessage}" else updated.errorMessage
                            firstError.compareAndSet(null, detail)
                            if (consecutiveFailures.incrementAndGet() >= 5) {
                                aborted.set(true)
                            }
                        }
                    } finally {
                        activeFileJobs.remove(file.id)
                        recalcStats()
                    }
                }
            }
        }.awaitAll()

        firstError.get()
    }

    private suspend fun downloadSingleFile(file: DownloadFileItem) = withContext(Dispatchers.IO) {
        // Check if already exists and skipExisting is enabled
        if (_uiState.value.skipExisting && storage.existsNonEmpty(file.relativeFolder, file.fileName)) {
            updateFile(file.id) {
                it.copy(status = FileStatus.SKIPPED, speedBytesPerSec = 0L)
            }
            refreshQueueProgress(file.queueItemId)
            return@withContext
        }

        updateFile(file.id) {
            it.copy(status = FileStatus.DOWNLOADING, errorMessage = null)
        }

        var handle: DownloadStorage.TargetHandle? = null
        var call: okhttp3.Call? = null
        val jobHandle = coroutineContext[Job]?.invokeOnCompletion { cause ->
            if (cause is CancellationException) {
                runCatching { call?.cancel() }
            }
        }
        try {
            val reqBuilder = Request.Builder().url(file.downloadUrl).get()
            file.headers.forEach { (k, v) -> reqBuilder.header(k, v) }

            call = httpClient.newCall(reqBuilder.build())
            call.execute().use { response ->
                if (!response.isSuccessful) {
                    throw IOException("HTTP ${response.code}")
                }
                val contentType = response.header("Content-Type").orEmpty().lowercase()
                val lowerName = file.fileName.lowercase()
                val expectsHtml = lowerName.endsWith(".html") || lowerName.endsWith(".htm")
                if (!expectsHtml && contentType.startsWith("text/html")) {
                    throw IOException("Dosya yerine HTML sayfası döndü (erişim engeli, bot kontrolü veya süresi dolmuş link)")
                }
                val body = response.body ?: throw IOException("Boş yanıt gövdesi")
                val contentLength = body.contentLength()
                if (contentLength > 0L) {
                    updateFile(file.id) { it.copy(totalBytes = contentLength) }
                }

                handle = storage.openForWrite(file.relativeFolder, file.fileName)
                val out = handle!!.outputStream
                val input = body.byteStream()
                val chunkSize = getAdaptiveChunkSize(contentLength)
                val buffer = ByteArray(chunkSize)

                var downloaded = 0L
                var windowBytes = 0L
                var lastTickMs = System.currentTimeMillis()

                while (true) {
                    waitIfPaused()
                    val read = input.read(buffer)
                    if (read == -1) break
                    out.write(buffer, 0, read)
                    downloaded += read
                    windowBytes += read

                    val now = System.currentTimeMillis()
                    val elapsed = now - lastTickMs
                    if (elapsed >= 400L) {
                        val speed = (windowBytes * 1000L) / elapsed.coerceAtLeast(1L)
                        updateFile(file.id) {
                            it.copy(
                                downloadedBytes = downloaded,
                                speedBytesPerSec = speed
                            )
                        }
                        recalcStats()
                        windowBytes = 0L
                        lastTickMs = now
                    }
                }

                handle!!.commit()
                handle = null

                updateFile(file.id) {
                    it.copy(
                        downloadedBytes = downloaded,
                        totalBytes = if (it.totalBytes <= 0L) downloaded else it.totalBytes,
                        speedBytesPerSec = 0L,
                        status = FileStatus.COMPLETED
                    )
                }
                refreshQueueProgress(file.queueItemId)
            }
        } catch (ce: CancellationException) {
            handle?.abort()
            updateFile(file.id) {
                it.copy(status = FileStatus.CANCELLED, speedBytesPerSec = 0L)
            }
            refreshQueueProgress(file.queueItemId)
            throw ce
        } catch (e: Exception) {
            handle?.abort()
            updateFile(file.id) {
                it.copy(
                    status = FileStatus.FAILED,
                    speedBytesPerSec = 0L,
                    errorMessage = e.message ?: "İndirme hatası"
                )
            }
            refreshQueueProgress(file.queueItemId)
        } finally {
            jobHandle?.dispose()
        }
    }

    private fun getAdaptiveChunkSize(fileSizeBytes: Long): Int {
        val kb = 1024
        val mb = 1024L * 1024L
        return when {
            fileSizeBytes < 0L -> 64 * kb
            fileSizeBytes < 1L * mb -> 8 * kb
            fileSizeBytes < 10L * mb -> 16 * kb
            fileSizeBytes < 50L * mb -> 64 * kb
            fileSizeBytes < 100L * mb -> 128 * kb
            fileSizeBytes < 250L * mb -> 256 * kb
            else -> 512 * kb
        }
    }

    private suspend fun waitIfPaused() {
        if (isPausedFlow.value) {
            isPausedFlow.first { !it }
        }
    }

    private fun updateQueueItem(id: String, transform: (QueueItem) -> QueueItem) {
        _uiState.update { state ->
            state.copy(queueItems = state.queueItems.map { if (it.id == id) transform(it) else it })
        }
    }

    private fun updateFile(id: String, transform: (DownloadFileItem) -> DownloadFileItem) {
        _uiState.update { state ->
            state.copy(fileItems = state.fileItems.map { if (it.id == id) transform(it) else it })
        }
    }

    private fun refreshQueueProgress(queueItemId: String) {
        val files = _uiState.value.fileItems.filter { it.queueItemId == queueItemId }
        val completed = files.count { it.status == FileStatus.COMPLETED }
        val skipped = files.count { it.status == FileStatus.SKIPPED }
        val failed = files.count { it.status == FileStatus.FAILED }
        updateQueueItem(queueItemId) {
            it.copy(
                completedFiles = completed,
                skippedFiles = skipped,
                failedFiles = failed
            )
        }
    }

    private fun recalcStats() {
        _uiState.update { state ->
            val totalSpeed = if (state.isPaused) {
                0L
            } else {
                state.fileItems
                    .filter { it.status == FileStatus.DOWNLOADING }
                    .sumOf { it.speedBytesPerSec }
            }
            state.copy(totalSpeedBytesPerSec = totalSpeed)
        }
    }

    private fun startForegroundServiceSafe() {
        try {
            val intent = Intent(appContext, DownloadForegroundService::class.java)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                appContext.startForegroundService(intent)
            } else {
                appContext.startService(intent)
            }
        } catch (_: Exception) {
            // Foreground service optional if OS restricts background start
        }
    }
}
