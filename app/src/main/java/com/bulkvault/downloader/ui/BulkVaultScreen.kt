package com.bulkvault.downloader.ui

import android.annotation.SuppressLint
import android.webkit.CookieManager
import android.webkit.JavascriptInterface
import android.webkit.WebChromeClient
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.viewinterop.AndroidView
import com.bulkvault.downloader.extractor.BunkrWebSnapshot
import com.bulkvault.downloader.extractor.GofileWebSession
import com.bulkvault.downloader.extractor.WebViewBridge
import com.bulkvault.downloader.extractor.WebViewTask
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Cancel
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.ClearAll
import androidx.compose.material.icons.filled.ContentPaste
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.ErrorOutline
import androidx.compose.material.icons.filled.Folder
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.SkipNext
import androidx.compose.material.icons.filled.Speed
import androidx.compose.material.icons.filled.Tune
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Slider
import androidx.compose.material3.Switch
import androidx.compose.material3.Tab
import androidx.compose.material3.TabRow
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.bulkvault.downloader.download.DownloadEngine
import com.bulkvault.downloader.model.DownloadFileItem
import com.bulkvault.downloader.model.FileStatus
import com.bulkvault.downloader.model.Platform
import com.bulkvault.downloader.model.QueueItem
import com.bulkvault.downloader.model.QueueStatus
import com.bulkvault.downloader.model.formatBytes
import com.bulkvault.downloader.model.formatSpeed
import com.bulkvault.downloader.ui.theme.AccentCyan
import com.bulkvault.downloader.ui.theme.AccentIndigo
import com.bulkvault.downloader.ui.theme.BgDark
import com.bulkvault.downloader.ui.theme.ErrorCoral
import com.bulkvault.downloader.ui.theme.SuccessGreen
import com.bulkvault.downloader.ui.theme.SurfaceDark
import com.bulkvault.downloader.ui.theme.SurfaceElevated
import com.bulkvault.downloader.ui.theme.TextMuted
import com.bulkvault.downloader.ui.theme.TextPrimary
import com.bulkvault.downloader.ui.theme.WarningAmber
import kotlin.math.roundToInt

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun BulkVaultScreen(
    engine: DownloadEngine,
    sharedText: String?,
    onSharedTextConsumed: () -> Unit
) {
    val state by engine.uiState.collectAsState()
    val webViewTask by WebViewBridge.currentTask.collectAsState()
    val clipboard = LocalClipboardManager.current

    var urlInput by remember { mutableStateOf("") }
    var passwordInput by remember { mutableStateOf("") }
    var customFolderInput by remember { mutableStateOf("") }
    var showPasswordField by remember { mutableStateOf(false) }
    var showFolderField by remember { mutableStateOf(false) }
    var showSettingsDialog by remember { mutableStateOf(false) }
    var showWebViewPreview by remember { mutableStateOf(false) }
    var selectedTab by remember { mutableIntStateOf(0) }

    LaunchedEffect(sharedText) {
        if (!sharedText.isNullOrBlank()) {
            urlInput = if (urlInput.isBlank()) sharedText else "$urlInput\n$sharedText"
            onSharedTextConsumed()
        }
    }

    Scaffold(
        containerColor = BgDark,
        topBar = {
            TopAppBar(
                colors = TopAppBarDefaults.topAppBarColors(containerColor = SurfaceDark),
                title = {
                    Column {
                        Text(
                            text = "BulkVault",
                            fontWeight = FontWeight.Bold,
                            fontSize = 20.sp,
                            color = TextPrimary
                        )
                        Text(
                            text = "Downloads/BulkVault/<Albüm>",
                            fontSize = 11.sp,
                            color = TextMuted
                        )
                    }
                },
                actions = {
                    if (state.isRunning || state.totalSpeedBytesPerSec > 0L) {
                        Row(
                            modifier = Modifier
                                .clip(RoundedCornerShape(20.dp))
                                .background(SurfaceElevated)
                                .padding(horizontal = 10.dp, vertical = 5.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Icon(
                                imageVector = Icons.Default.Speed,
                                contentDescription = null,
                                tint = AccentCyan,
                                modifier = Modifier.size(15.dp)
                            )
                            Spacer(modifier = Modifier.width(4.dp))
                            Text(
                                text = formatSpeed(state.totalSpeedBytesPerSec),
                                fontSize = 12.sp,
                                fontWeight = FontWeight.SemiBold,
                                color = AccentCyan
                            )
                        }
                        Spacer(modifier = Modifier.width(4.dp))
                    }
                    IconButton(onClick = { showSettingsDialog = true }) {
                        Icon(
                            imageVector = Icons.Default.Tune,
                            contentDescription = "Ayarlar",
                            tint = TextPrimary
                        )
                    }
                }
            )
        }
    ) { innerPadding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
                .padding(horizontal = 14.dp, vertical = 10.dp)
        ) {
            // Link Input Card
            Card(
                colors = CardDefaults.cardColors(containerColor = SurfaceDark),
                shape = RoundedCornerShape(16.dp),
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(modifier = Modifier.padding(14.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        OutlinedTextField(
                            value = urlInput,
                            onValueChange = { urlInput = it },
                            modifier = Modifier
                                .weight(1f)
                                .height(98.dp),
                            placeholder = {
                                Text(
                                    text = "Gofile.io veya Bunkr linklerini yapıştırın...",
                                    fontSize = 13.sp,
                                    color = TextMuted
                                )
                            },
                            maxLines = 5,
                            shape = RoundedCornerShape(12.dp)
                        )

                        FilledTonalButton(
                            onClick = {
                                val clip = clipboard.getText()?.text.orEmpty()
                                if (clip.isNotBlank()) {
                                    urlInput = if (urlInput.isBlank()) clip else "$urlInput\n$clip"
                                }
                            },
                            modifier = Modifier
                                .height(98.dp)
                                .width(80.dp),
                            shape = RoundedCornerShape(12.dp),
                            contentPadding = PaddingValues(horizontal = 6.dp, vertical = 8.dp)
                        ) {
                            Column(
                                horizontalAlignment = Alignment.CenterHorizontally,
                                verticalArrangement = Arrangement.Center
                            ) {
                                Icon(
                                    Icons.Default.ContentPaste,
                                    contentDescription = "Yapıştır",
                                    modifier = Modifier.size(22.dp)
                                )
                                Spacer(modifier = Modifier.height(4.dp))
                                Text("Yapıştır", fontSize = 12.sp, fontWeight = FontWeight.Medium)
                            }
                        }
                    }

                    if (showFolderField) {
                        Spacer(modifier = Modifier.height(8.dp))
                        OutlinedTextField(
                            value = customFolderInput,
                            onValueChange = { customFolderInput = it },
                            modifier = Modifier.fillMaxWidth(),
                            singleLine = true,
                            label = { Text("Özel Klasör Adı (boşsa otomatik)") },
                            leadingIcon = {
                                Icon(Icons.Default.Folder, contentDescription = null, modifier = Modifier.size(18.dp))
                            },
                            shape = RoundedCornerShape(12.dp)
                        )
                    }

                    if (showPasswordField) {
                        Spacer(modifier = Modifier.height(8.dp))
                        OutlinedTextField(
                            value = passwordInput,
                            onValueChange = { passwordInput = it },
                            modifier = Modifier.fillMaxWidth(),
                            singleLine = true,
                            label = { Text("Gofile Klasör Şifresi (isteğe bağlı)") },
                            leadingIcon = {
                                Icon(Icons.Default.Lock, contentDescription = null, modifier = Modifier.size(18.dp))
                            },
                            shape = RoundedCornerShape(12.dp)
                        )
                    }

                    Spacer(modifier = Modifier.height(10.dp))

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        FilterChip(
                            selected = showFolderField,
                            onClick = { showFolderField = !showFolderField },
                            label = { Text("Klasör", fontSize = 12.sp) },
                            leadingIcon = {
                                Icon(Icons.Default.Folder, contentDescription = null, modifier = Modifier.size(15.dp))
                            }
                        )

                        FilterChip(
                            selected = showPasswordField,
                            onClick = { showPasswordField = !showPasswordField },
                            label = { Text("Şifre", fontSize = 12.sp) },
                            leadingIcon = {
                                Icon(Icons.Default.Lock, contentDescription = null, modifier = Modifier.size(15.dp))
                            }
                        )

                        Button(
                            onClick = {
                                val added = engine.enqueueUrls(urlInput, passwordInput, customFolderInput)
                                if (added > 0) {
                                    urlInput = ""
                                    passwordInput = ""
                                    customFolderInput = ""
                                }
                            },
                            enabled = urlInput.isNotBlank(),
                            modifier = Modifier
                                .weight(1f)
                                .height(48.dp),
                            shape = RoundedCornerShape(12.dp),
                            contentPadding = PaddingValues(horizontal = 16.dp, vertical = 10.dp)
                        ) {
                            Icon(Icons.Default.Download, contentDescription = null, modifier = Modifier.size(22.dp))
                            Spacer(modifier = Modifier.width(6.dp))
                            Text("İndir", fontWeight = FontWeight.Bold, fontSize = 16.sp)
                        }
                    }
                }
            }

            Spacer(modifier = Modifier.height(10.dp))

            // Status & Action Bar
            Card(
                colors = CardDefaults.cardColors(containerColor = SurfaceDark),
                shape = RoundedCornerShape(14.dp),
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Text(
                            text = state.statusBanner,
                            fontSize = 12.sp,
                            color = TextPrimary,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f)
                        )
                        Spacer(modifier = Modifier.width(8.dp))
                        Text(
                            text = "${state.maxConcurrency}x paralel",
                            fontSize = 11.sp,
                            color = AccentCyan,
                            fontWeight = FontWeight.Medium
                        )
                    }

                    if (state.isRunning || state.queueItems.isNotEmpty() || state.fileItems.isNotEmpty()) {
                        Spacer(modifier = Modifier.height(8.dp))
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            if (state.isRunning) {
                                FilledTonalButton(
                                    onClick = { engine.togglePause() },
                                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 6.dp),
                                    modifier = Modifier.weight(1f)
                                ) {
                                    Icon(
                                        imageVector = if (state.isPaused) Icons.Default.PlayArrow else Icons.Default.Pause,
                                        contentDescription = null,
                                        modifier = Modifier.size(16.dp)
                                    )
                                    Spacer(modifier = Modifier.width(4.dp))
                                    Text(if (state.isPaused) "Devam Et" else "Duraklat", fontSize = 12.sp)
                                }

                                OutlinedButton(
                                    onClick = { engine.cancelAll() },
                                    colors = ButtonDefaults.outlinedButtonColors(contentColor = ErrorCoral),
                                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 6.dp)
                                ) {
                                    Icon(Icons.Default.Cancel, contentDescription = null, modifier = Modifier.size(16.dp))
                                    Spacer(modifier = Modifier.width(4.dp))
                                    Text("İptal", fontSize = 12.sp)
                                }
                            }

                            if (state.failedCount > 0 || state.queueItems.any { it.status == QueueStatus.FAILED }) {
                                FilledTonalButton(
                                    onClick = { engine.retryFailed() },
                                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 6.dp)
                                ) {
                                    Icon(Icons.Default.Refresh, contentDescription = null, modifier = Modifier.size(16.dp))
                                    Spacer(modifier = Modifier.width(4.dp))
                                    Text("Tekrar", fontSize = 12.sp)
                                }
                            }

                            if (state.completedCount > 0 || state.skippedCount > 0) {
                                OutlinedButton(
                                    onClick = { engine.clearCompleted() },
                                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 6.dp)
                                ) {
                                    Icon(Icons.Default.ClearAll, contentDescription = null, modifier = Modifier.size(16.dp))
                                    Spacer(modifier = Modifier.width(4.dp))
                                    Text("Temizle", fontSize = 12.sp)
                                }
                            }
                        }
                    }
                }
            }

            Spacer(modifier = Modifier.height(10.dp))

            // Active Chromium WebView resolver (intercepts live Gofile wt token / Bunkr DOM)
            webViewTask?.let { task ->
                androidx.compose.runtime.key(task) {
                    WebViewResolverHost(
                        task = task,
                        visible = showWebViewPreview,
                        onToggleVisible = { showWebViewPreview = !showWebViewPreview }
                    )
                }
                Spacer(modifier = Modifier.height(8.dp))
            }

            // Tabs: Kuyruk vs Dosyalar
            TabRow(
                selectedTabIndex = selectedTab,
                containerColor = SurfaceDark,
                contentColor = AccentCyan,
                modifier = Modifier.clip(RoundedCornerShape(12.dp))
            ) {
                Tab(
                    selected = selectedTab == 0,
                    onClick = { selectedTab = 0 },
                    text = { Text("Kuyruk (${state.queueItems.size})", fontSize = 13.sp) }
                )
                Tab(
                    selected = selectedTab == 1,
                    onClick = { selectedTab = 1 },
                    text = {
                        Text(
                            "Dosyalar (${state.completedCount + state.skippedCount}/${state.totalFileCount})",
                            fontSize = 13.sp
                        )
                    }
                )
            }

            Spacer(modifier = Modifier.height(8.dp))

            // List Content
            if (selectedTab == 0) {
                if (state.queueItems.isEmpty()) {
                    EmptyStateBox("Henüz kuyrukta link yok.\nYukarıya bir veya birden fazla Gofile.io / Bunkr linki yapıştırın.")
                } else {
                    LazyColumn(
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                        modifier = Modifier.fillMaxSize()
                    ) {
                        items(state.queueItems, key = { it.id }) { item ->
                            QueueItemCard(item)
                        }
                    }
                }
            } else {
                if (state.fileItems.isEmpty()) {
                    EmptyStateBox("Henüz çözülmüş dosya yok.\nKuyruğa bir albüm/klasör eklediğinizde tüm dosyalar burada görünür.")
                } else {
                    LazyColumn(
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                        modifier = Modifier.fillMaxSize()
                    ) {
                        items(state.fileItems, key = { it.id }) { file ->
                            FileItemCard(
                                item = file,
                                onCancel = { engine.cancelFile(file.id) }
                            )
                        }
                    }
                }
            }
        }
    }

    if (showSettingsDialog) {
        SettingsDialog(
            maxConcurrency = state.maxConcurrency,
            skipExisting = state.skipExisting,
            folderPerFile = state.folderPerFile,
            gofileWtSalt = state.gofileWtSalt,
            onConcurrencyChange = { engine.setMaxConcurrency(it) },
            onSkipExistingChange = { engine.setSkipExisting(it) },
            onFolderPerFileChange = { engine.setFolderPerFile(it) },
            onGofileWtSaltChange = { engine.setGofileWtSalt(it) },
            onDismiss = { showSettingsDialog = false }
        )
    }
}

@Composable
private fun QueueItemCard(item: QueueItem) {
    val badgeColor = when (item.platform) {
        Platform.GOFILE -> AccentCyan
        Platform.BUNKR -> AccentIndigo
        Platform.UNKNOWN -> TextMuted
    }
    val statusColor = when (item.status) {
        QueueStatus.COMPLETED -> SuccessGreen
        QueueStatus.FAILED -> ErrorCoral
        QueueStatus.DOWNLOADING, QueueStatus.RESOLVING -> AccentCyan
        QueueStatus.CANCELLED -> WarningAmber
        QueueStatus.PENDING -> TextMuted
    }

    Card(
        colors = CardDefaults.cardColors(containerColor = SurfaceDark),
        shape = RoundedCornerShape(14.dp),
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(modifier = Modifier.padding(12.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        text = item.platform.displayName,
                        fontSize = 11.sp,
                        fontWeight = FontWeight.Bold,
                        color = badgeColor,
                        modifier = Modifier
                            .clip(RoundedCornerShape(6.dp))
                            .background(badgeColor.copy(alpha = 0.16f))
                            .padding(horizontal = 8.dp, vertical = 3.dp)
                    )
                    Spacer(modifier = Modifier.width(8.dp))
                    Text(
                        text = item.folderName.ifBlank { item.url },
                        fontSize = 14.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = TextPrimary,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.width(180.dp)
                    )
                }

                Text(
                    text = item.status.labelTr,
                    fontSize = 12.sp,
                    fontWeight = FontWeight.Medium,
                    color = statusColor
                )
            }

            if (item.folderName.isNotBlank()) {
                Spacer(modifier = Modifier.height(4.dp))
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Icon(
                        imageVector = Icons.Default.Folder,
                        contentDescription = null,
                        tint = AccentCyan,
                        modifier = Modifier.size(13.dp)
                    )
                    Spacer(modifier = Modifier.width(4.dp))
                    Text(
                        text = "Download/BulkVault/${item.folderName}/",
                        fontSize = 11.sp,
                        color = AccentCyan,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }

            if (item.status == QueueStatus.RESOLVING && item.statusDetail.isNotBlank()) {
                Spacer(modifier = Modifier.height(6.dp))
                LinearProgressIndicator(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(4.dp)
                        .clip(RoundedCornerShape(2.dp)),
                    color = AccentCyan,
                    trackColor = SurfaceElevated
                )
                Spacer(modifier = Modifier.height(4.dp))
                Text(
                    text = item.statusDetail,
                    fontSize = 11.sp,
                    color = AccentCyan
                )
            }

            if (item.totalFiles > 0) {
                Spacer(modifier = Modifier.height(8.dp))
                val done = item.completedFiles + item.skippedFiles
                LinearProgressIndicator(
                    progress = { (done.toFloat() / item.totalFiles.toFloat()).coerceIn(0f, 1f) },
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(6.dp)
                        .clip(RoundedCornerShape(3.dp)),
                    color = statusColor,
                    trackColor = SurfaceElevated
                )
                Spacer(modifier = Modifier.height(4.dp))
                Text(
                    text = "$done / ${item.totalFiles} dosya • ${item.skippedFiles} atlandı • ${item.failedFiles} hata",
                    fontSize = 11.sp,
                    color = TextMuted
                )
            }

            if (!item.errorMessage.isNullOrBlank()) {
                Spacer(modifier = Modifier.height(4.dp))
                Text(
                    text = item.errorMessage,
                    fontSize = 12.sp,
                    color = ErrorCoral
                )
            }
        }
    }
}

@Composable
private fun FileItemCard(
    item: DownloadFileItem,
    onCancel: () -> Unit
) {
    val statusColor = when (item.status) {
        FileStatus.COMPLETED -> SuccessGreen
        FileStatus.SKIPPED -> WarningAmber
        FileStatus.DOWNLOADING -> AccentCyan
        FileStatus.FAILED -> ErrorCoral
        FileStatus.CANCELLED -> TextMuted
        FileStatus.QUEUED -> TextMuted
    }

    Card(
        colors = CardDefaults.cardColors(containerColor = SurfaceDark),
        shape = RoundedCornerShape(14.dp),
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(modifier = Modifier.padding(12.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Icon(
                    imageVector = when (item.status) {
                        FileStatus.COMPLETED -> Icons.Default.CheckCircle
                        FileStatus.SKIPPED -> Icons.Default.SkipNext
                        FileStatus.FAILED -> Icons.Default.ErrorOutline
                        else -> Icons.Default.Download
                    },
                    contentDescription = null,
                    tint = statusColor,
                    modifier = Modifier.size(18.dp)
                )
                Spacer(modifier = Modifier.width(8.dp))
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = item.fileName,
                        fontSize = 13.sp,
                        fontWeight = FontWeight.Medium,
                        color = TextPrimary,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Icon(
                            imageVector = Icons.Default.Folder,
                            contentDescription = null,
                            tint = TextMuted,
                            modifier = Modifier.size(12.dp)
                        )
                        Spacer(modifier = Modifier.width(4.dp))
                        Text(
                            text = item.relativeFolder,
                            fontSize = 11.sp,
                            color = TextMuted,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                }

                if (item.status == FileStatus.DOWNLOADING) {
                    IconButton(onClick = onCancel, modifier = Modifier.size(28.dp)) {
                        Icon(
                            imageVector = Icons.Default.Cancel,
                            contentDescription = "İptal",
                            tint = ErrorCoral,
                            modifier = Modifier.size(18.dp)
                        )
                    }
                } else {
                    Text(
                        text = item.status.labelTr,
                        fontSize = 11.sp,
                        color = statusColor,
                        fontWeight = FontWeight.Medium
                    )
                }
            }

            if (item.status == FileStatus.DOWNLOADING || item.status == FileStatus.COMPLETED) {
                Spacer(modifier = Modifier.height(8.dp))
                LinearProgressIndicator(
                    progress = { item.progress },
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(5.dp)
                        .clip(RoundedCornerShape(3.dp)),
                    color = statusColor,
                    trackColor = SurfaceElevated
                )
                Spacer(modifier = Modifier.height(4.dp))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Text(
                        text = "${formatBytes(item.downloadedBytes)} / ${formatBytes(item.totalBytes)}",
                        fontSize = 11.sp,
                        color = TextMuted
                    )
                    if (item.status == FileStatus.DOWNLOADING) {
                        Text(
                            text = formatSpeed(item.speedBytesPerSec),
                            fontSize = 11.sp,
                            fontWeight = FontWeight.SemiBold,
                            color = AccentCyan
                        )
                    }
                }
            }

            if (!item.errorMessage.isNullOrBlank()) {
                Spacer(modifier = Modifier.height(4.dp))
                Text(text = item.errorMessage, fontSize = 11.sp, color = ErrorCoral)
            }
        }
    }
}

@Composable
private fun EmptyStateBox(message: String) {
    Box(
        modifier = Modifier
            .fillMaxSize()
            .padding(24.dp),
        contentAlignment = Alignment.Center
    ) {
        Text(
            text = message,
            color = TextMuted,
            fontSize = 13.sp,
            style = MaterialTheme.typography.bodyMedium
        )
    }
}

@Composable
private fun SettingsDialog(
    maxConcurrency: Int,
    skipExisting: Boolean,
    folderPerFile: Boolean,
    gofileWtSalt: String,
    onConcurrencyChange: (Int) -> Unit,
    onSkipExistingChange: (Boolean) -> Unit,
    onFolderPerFileChange: (Boolean) -> Unit,
    onGofileWtSaltChange: (String) -> Unit,
    onDismiss: () -> Unit
) {
    var saltText by remember(gofileWtSalt) { mutableStateOf(gofileWtSalt) }

    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = SurfaceDark,
        title = { Text("İndirme Ayarları", color = TextPrimary, fontWeight = FontWeight.Bold) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(14.dp)) {
                Column {
                    Text(
                        text = "Eşzamanlı (Paralel) İndirme: $maxConcurrency dosya",
                        color = TextPrimary,
                        fontSize = 14.sp
                    )
                    Slider(
                        value = maxConcurrency.toFloat(),
                        onValueChange = { onConcurrencyChange(it.roundToInt()) },
                        valueRange = 1f..6f,
                        steps = 4
                    )
                    Text(
                        text = "Not: Çok yüksek değerler Gofile/Bunkr hız limitine takılabilir (Önerilen: 3).",
                        color = TextMuted,
                        fontSize = 11.sp
                    )
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text("Mevcut dosyaları atla", color = TextPrimary, fontSize = 14.sp)
                        Text(
                            "Aynı albüm klasöründe zaten inmiş dosyalar tekrar indirilmez.",
                            color = TextMuted,
                            fontSize = 11.sp
                        )
                    }
                    Switch(
                        checked = skipExisting,
                        onCheckedChange = onSkipExistingChange
                    )
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text("Her dosya için ayrı alt klasör", color = TextPrimary, fontSize = 14.sp)
                        Text(
                            "Kapalıyken linkteki tüm dosyalar tek klasöre (zip açar gibi), açıkken her dosya kendi adıyla ayrı alt klasöre iner.",
                            color = TextMuted,
                            fontSize = 11.sp
                        )
                    }
                    Switch(
                        checked = folderPerFile,
                        onCheckedChange = onFolderPerFileChange
                    )
                }

                Column {
                    OutlinedTextField(
                        value = saltText,
                        onValueChange = {
                            saltText = it
                            onGofileWtSaltChange(it)
                        },
                        singleLine = true,
                        label = { Text("Gofile WT Salt (Gelişmiş)", fontSize = 12.sp) },
                        modifier = Modifier.fillMaxWidth(),
                        shape = RoundedCornerShape(10.dp)
                    )
                    Spacer(modifier = Modifier.height(2.dp))
                    Text(
                        text = "Gofile token doğrulama hatası verirse güncel salt değeri buradan değiştirilebilir.",
                        color = TextMuted,
                        fontSize = 10.sp
                    )
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) {
                Text("Tamam", color = AccentCyan)
            }
        }
    )
}

@SuppressLint("SetJavaScriptEnabled")
@Composable
private fun WebViewResolverHost(
    task: WebViewTask,
    visible: Boolean,
    onToggleVisible: () -> Unit
) {
    Card(
        colors = CardDefaults.cardColors(containerColor = SurfaceDark),
        shape = RoundedCornerShape(12.dp),
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(modifier = Modifier.padding(10.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Text(
                    text = "${task.label} çalışıyor...",
                    fontSize = 12.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = AccentCyan
                )
                TextButton(
                    onClick = onToggleVisible,
                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp)
                ) {
                    Text(if (visible) "Gizle" else "Göster", fontSize = 11.sp, color = TextPrimary)
                }
            }

            Box(
                modifier = if (visible) {
                    Modifier
                        .fillMaxWidth()
                        .height(220.dp)
                        .clip(RoundedCornerShape(8.dp))
                } else {
                    Modifier
                        .fillMaxWidth()
                        .height(1.dp)
                        .alpha(0f)
                }
            ) {
                AndroidView(
                    modifier = Modifier.fillMaxSize(),
                    factory = { ctx ->
                        WebView(ctx).apply {
                            settings.javaScriptEnabled = true
                            settings.domStorageEnabled = true
                            settings.databaseEnabled = true
                            settings.loadsImagesAutomatically = false
                            settings.blockNetworkImage = true
                            settings.userAgentString =
                                "Mozilla/5.0 (Linux; Android 14; Pixel 8) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Mobile Safari/537.36"

                            val cookieMgr = CookieManager.getInstance()
                            cookieMgr.setAcceptCookie(true)
                            cookieMgr.setAcceptThirdPartyCookies(this, true)

                            webChromeClient = WebChromeClient()

                            val userAgent = settings.userAgentString.orEmpty()
                            val bridge = object {
                                @Volatile
                                var capturedToken: String? = null

                                @Volatile
                                var capturedWt: String? = null

                                @Volatile
                                var capturedLang: String = "en-US"

                                @JavascriptInterface
                                fun onGofileHeader(token: String?, wt: String?, lang: String?) {
                                    if (!token.isNullOrBlank()) {
                                        capturedToken = token.removePrefix("Bearer ").trim()
                                    }
                                    if (!wt.isNullOrBlank()) {
                                        capturedWt = wt.trim()
                                    }
                                    if (!lang.isNullOrBlank()) {
                                        capturedLang = lang.trim()
                                    }
                                }

                                @JavascriptInterface
                                fun onGofileContent(jsonBody: String?) {
                                    val goTask = task as? WebViewTask.Gofile ?: return
                                    if (goTask.deferred.isCompleted) return
                                    if (jsonBody.isNullOrBlank() || !jsonBody.contains("\"status\"")) return
                                    val cookies = runCatching {
                                        CookieManager.getInstance().getCookie("https://gofile.io/")
                                    }.getOrNull().orEmpty()
                                    val tokenFromCookie = Regex("""accountToken=([^;]+)""")
                                        .find(cookies)?.groupValues?.getOrNull(1)
                                    goTask.deferred.complete(
                                        GofileWebSession(
                                            contentJson = jsonBody,
                                            accountToken = capturedToken ?: tokenFromCookie,
                                            websiteToken = capturedWt,
                                            userAgent = userAgent,
                                            language = capturedLang,
                                            cookies = cookies
                                        )
                                    )
                                }

                                @JavascriptInterface
                                fun onBunkrHtml(html: String?, finalUrl: String?) {
                                    val bTask = task as? WebViewTask.Bunkr ?: return
                                    if (bTask.deferred.isCompleted || html.isNullOrBlank()) return
                                    val looksReady = html.contains("/f/") ||
                                        html.contains("/v/") ||
                                        html.contains("/i/") ||
                                        html.contains("/d/") ||
                                        html.contains("<video") ||
                                        html.contains("czmDownloadz")
                                    if (!looksReady) return
                                    val urlStr = finalUrl.orEmpty().ifBlank { task.url }
                                    val cookies = runCatching {
                                        CookieManager.getInstance().getCookie(urlStr)
                                    }.getOrNull().orEmpty()
                                    bTask.deferred.complete(
                                        BunkrWebSnapshot(
                                            html = html,
                                            finalUrl = urlStr,
                                            cookies = cookies,
                                            userAgent = userAgent
                                        )
                                    )
                                }
                            }

                            addJavascriptInterface(bridge, "BulkVaultBridge")

                            val gofileHookJs = """
                                (function() {
                                  if (window.__bvHooked) return;
                                  window.__bvHooked = true;
                                  function reportHeaders(h) {
                                    try {
                                      var tok = '', wt = '', lang = navigator.language || 'en-US';
                                      if (h) {
                                        if (typeof h.get === 'function') {
                                          tok = h.get('Authorization') || h.get('authorization') || '';
                                          wt = h.get('X-Website-Token') || h.get('x-website-token') || '';
                                          lang = h.get('X-BL') || h.get('x-bl') || lang;
                                        } else {
                                          for (var k in h) {
                                            var lk = k.toLowerCase();
                                            if (lk === 'authorization') tok = h[k];
                                            if (lk === 'x-website-token') wt = h[k];
                                            if (lk === 'x-bl') lang = h[k];
                                          }
                                        }
                                      }
                                      if (!tok) {
                                        try { tok = localStorage.getItem('accountToken') || ''; } catch(e){}
                                      }
                                      window.BulkVaultBridge.onGofileHeader(tok, wt, lang);
                                    } catch(e){}
                                  }
                                  var origFetch = window.fetch;
                                  if (origFetch) {
                                    window.fetch = function(input, init) {
                                      var u = typeof input === 'string' ? input : (input && input.url ? input.url : '');
                                      if (u.indexOf('api.gofile.io/contents/') !== -1) {
                                        reportHeaders((init && init.headers) || (input && input.headers));
                                        try {
                                          var m = u.match(/[?&]wt=([^&]+)/);
                                          if (m) window.BulkVaultBridge.onGofileHeader('', decodeURIComponent(m[1]), navigator.language || 'en-US');
                                        } catch(e){}
                                      }
                                      return origFetch.apply(this, arguments).then(function(resp) {
                                        try {
                                          if (u.indexOf('api.gofile.io/contents/') !== -1) {
                                            resp.clone().text().then(function(txt) {
                                              window.BulkVaultBridge.onGofileContent(txt);
                                            }).catch(function(){});
                                          }
                                        } catch(e){}
                                        return resp;
                                      });
                                    };
                                  }
                                  var origOpen = XMLHttpRequest.prototype.open;
                                  var origSetHeader = XMLHttpRequest.prototype.setRequestHeader;
                                  var origSend = XMLHttpRequest.prototype.send;
                                  XMLHttpRequest.prototype.open = function(method, url) {
                                    this.__bvUrl = url || '';
                                    this.__bvHeaders = {};
                                    return origOpen.apply(this, arguments);
                                  };
                                  XMLHttpRequest.prototype.setRequestHeader = function(k, v) {
                                    try { if (this.__bvHeaders) this.__bvHeaders[k] = v; } catch(e){}
                                    return origSetHeader.apply(this, arguments);
                                  };
                                  XMLHttpRequest.prototype.send = function() {
                                    var self = this;
                                    if (self.__bvUrl && self.__bvUrl.indexOf('api.gofile.io/contents/') !== -1) {
                                      reportHeaders(self.__bvHeaders);
                                      self.addEventListener('load', function() {
                                        try { window.BulkVaultBridge.onGofileContent(self.responseText); } catch(e){}
                                      });
                                    }
                                    return origSend.apply(this, arguments);
                                  };
                                })();
                            """.trimIndent()

                            webViewClient = object : WebViewClient() {
                                override fun onPageStarted(
                                    view: WebView?,
                                    url: String?,
                                    favicon: android.graphics.Bitmap?
                                ) {
                                    super.onPageStarted(view, url, favicon)
                                    if (task is WebViewTask.Gofile) {
                                        view?.evaluateJavascript(gofileHookJs, null)
                                    }
                                }

                                override fun onPageFinished(view: WebView?, url: String?) {
                                    super.onPageFinished(view, url)
                                    if (task is WebViewTask.Gofile) {
                                        view?.evaluateJavascript(gofileHookJs, null)
                                    } else if (task is WebViewTask.Bunkr) {
                                        view?.evaluateJavascript(
                                            "(function poll(n){ var h = document.documentElement.outerHTML; window.BulkVaultBridge.onBunkrHtml(h, location.href); if(n>0 && h.indexOf('/f/')===-1 && h.indexOf('/v/')===-1 && h.indexOf('<video')===-1){ setTimeout(function(){ poll(n-1); }, 1200); } })(10);",
                                            null
                                        )
                                    }
                                }
                            }

                            loadUrl(task.url)
                        }
                    },
                    onRelease = { webView ->
                        runCatching {
                            webView.stopLoading()
                            webView.removeJavascriptInterface("BulkVaultBridge")
                            webView.destroy()
                        }
                    }
                )
            }
        }
    }
}
