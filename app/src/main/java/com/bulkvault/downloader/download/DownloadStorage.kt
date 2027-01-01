package com.bulkvault.downloader.download

import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.webkit.MimeTypeMap
import com.bulkvault.downloader.model.sanitizePathSegment
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.OutputStream

class DownloadStorage(private val context: Context) {

    companion object {
        private const val ROOT_FOLDER = "BulkVault"
    }

    interface TargetHandle {
        val outputStream: OutputStream
        fun commit()
        fun abort()
    }

    private fun sanitizeRelativeFolder(relativeFolder: String): String {
        val segments = relativeFolder
            .split('/', '\\')
            .map { it.trim() }
            .filter { it.isNotBlank() && it != "." && it != ".." }
            .map { sanitizePathSegment(it, "Album") }
        return if (segments.isEmpty()) ROOT_FOLDER else "$ROOT_FOLDER/${segments.joinToString("/")}"
    }

    fun existsNonEmpty(relativeFolder: String, fileName: String): Boolean {
        val safeName = sanitizePathSegment(fileName, "file")
        val subPath = sanitizeRelativeFolder(relativeFolder)

        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val relPathWithSlash = "${Environment.DIRECTORY_DOWNLOADS}/$subPath/"
            val relPathNoSlash = "${Environment.DIRECTORY_DOWNLOADS}/$subPath"
            val projection = arrayOf(MediaStore.Downloads._ID, MediaStore.Downloads.SIZE)
            val selection =
                "${MediaStore.Downloads.DISPLAY_NAME} = ? AND (${MediaStore.Downloads.RELATIVE_PATH} = ? OR ${MediaStore.Downloads.RELATIVE_PATH} = ?) AND ${MediaStore.Downloads.IS_PENDING} = 0"
            val args = arrayOf(safeName, relPathWithSlash, relPathNoSlash)

            context.contentResolver.query(
                MediaStore.Downloads.EXTERNAL_CONTENT_URI,
                projection,
                selection,
                args,
                null
            )?.use { cursor ->
                if (cursor.moveToFirst()) {
                    val sizeIdx = cursor.getColumnIndex(MediaStore.Downloads.SIZE)
                    val size = if (sizeIdx >= 0) cursor.getLong(sizeIdx) else 0L
                    size > 0L
                } else {
                    false
                }
            } ?: false
        } else {
            @Suppress("DEPRECATION")
            val downloadsDir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
            val targetFile = File(File(downloadsDir, subPath), safeName)
            targetFile.exists() && targetFile.length() > 0L
        }
    }

    fun openForWrite(relativeFolder: String, fileName: String): TargetHandle {
        val safeName = sanitizePathSegment(fileName, "file")
        val subPath = sanitizeRelativeFolder(relativeFolder)
        val mimeType = guessMimeType(safeName)

        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val values = ContentValues().apply {
                put(MediaStore.Downloads.DISPLAY_NAME, safeName)
                put(MediaStore.Downloads.MIME_TYPE, mimeType)
                put(MediaStore.Downloads.RELATIVE_PATH, "${Environment.DIRECTORY_DOWNLOADS}/$subPath/")
                put(MediaStore.Downloads.IS_PENDING, 1)
            }
            val resolver = context.contentResolver
            val uri: Uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                ?: throw IOException("MediaStore dosyası oluşturulamadı: $safeName")
            val stream = resolver.openOutputStream(uri, "w")
                ?: run {
                    resolver.delete(uri, null, null)
                    throw IOException("Dosya yazma akışı açılamadı: $safeName")
                }

            object : TargetHandle {
                override val outputStream: OutputStream = stream

                override fun commit() {
                    try {
                        stream.flush()
                    } finally {
                        stream.close()
                    }
                    val doneValues = ContentValues().apply {
                        put(MediaStore.Downloads.IS_PENDING, 0)
                    }
                    resolver.update(uri, doneValues, null, null)
                }

                override fun abort() {
                    runCatching { stream.close() }
                    runCatching { resolver.delete(uri, null, null) }
                }
            }
        } else {
            @Suppress("DEPRECATION")
            val downloadsDir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
            val dir = File(downloadsDir, subPath)
            if (!dir.exists() && !dir.mkdirs()) {
                throw IOException("Klasör oluşturulamadı: ${dir.absolutePath}")
            }
            val tempFile = File(dir, "$safeName.part")
            val finalFile = File(dir, safeName)
            val stream = FileOutputStream(tempFile)

            object : TargetHandle {
                override val outputStream: OutputStream = stream

                override fun commit() {
                    try {
                        stream.flush()
                    } finally {
                        stream.close()
                    }
                    if (finalFile.exists()) finalFile.delete()
                    if (!tempFile.renameTo(finalFile)) {
                        throw IOException("Dosya yeniden adlandırılamadı: $safeName")
                    }
                }

                override fun abort() {
                    runCatching { stream.close() }
                    runCatching { if (tempFile.exists()) tempFile.delete() }
                }
            }
        }
    }

    private fun guessMimeType(fileName: String): String {
        val ext = fileName.substringAfterLast('.', "").lowercase()
        if (ext.isBlank()) return "application/octet-stream"
        return MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext) ?: "application/octet-stream"
    }
}
