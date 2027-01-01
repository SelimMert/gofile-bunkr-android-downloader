package com.bulkvault.downloader.extractor

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withTimeoutOrNull

data class GofileWebSession(
    val contentJson: String?,
    val accountToken: String?,
    val websiteToken: String?,
    val userAgent: String,
    val language: String,
    val cookies: String
)

data class BunkrWebSnapshot(
    val html: String,
    val finalUrl: String,
    val cookies: String,
    val userAgent: String
)

sealed class WebViewTask(val url: String, val label: String) {
    class Gofile(
        url: String,
        val contentId: String,
        val deferred: CompletableDeferred<GofileWebSession?>
    ) : WebViewTask(url, "Gofile.io tarayıcı çözücü")

    class Bunkr(
        url: String,
        val deferred: CompletableDeferred<BunkrWebSnapshot?>
    ) : WebViewTask(url, "Bunkr tarayıcı çözücü")
}

object WebViewBridge {
    private val _currentTask = MutableStateFlow<WebViewTask?>(null)
    val currentTask: StateFlow<WebViewTask?> = _currentTask.asStateFlow()

    suspend fun resolveGofile(
        url: String,
        contentId: String,
        timeoutMs: Long = 28_000L
    ): GofileWebSession? {
        val deferred = CompletableDeferred<GofileWebSession?>()
        val task = WebViewTask.Gofile(url, contentId, deferred)
        _currentTask.value = task
        return try {
            withTimeoutOrNull(timeoutMs) { deferred.await() }
        } finally {
            if (_currentTask.value === task) {
                _currentTask.value = null
            }
        }
    }

    suspend fun resolveBunkr(
        url: String,
        timeoutMs: Long = 22_000L
    ): BunkrWebSnapshot? {
        val deferred = CompletableDeferred<BunkrWebSnapshot?>()
        val task = WebViewTask.Bunkr(url, deferred)
        _currentTask.value = task
        return try {
            withTimeoutOrNull(timeoutMs) { deferred.await() }
        } finally {
            if (_currentTask.value === task) {
                _currentTask.value = null
            }
        }
    }

    fun cancelActive() {
        val task = _currentTask.value ?: return
        when (task) {
            is WebViewTask.Gofile -> task.deferred.complete(null)
            is WebViewTask.Bunkr -> task.deferred.complete(null)
        }
        _currentTask.value = null
    }
}
