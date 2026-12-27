package com.example.security

import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.webkit.MimeTypeMap
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.mozilla.geckoview.WebResponse
import java.io.File
import java.io.FileOutputStream
import java.net.URLDecoder
import java.util.Locale

data class DownloadMetadata(
    val fileName: String,
    val mimeType: String,
    val contentLengthBytes: Long,
    val originHost: String
)

sealed class DownloadResult {
    data class Success(val fileName: String, val savedLocation: String) : DownloadResult()
    data class Failure(val message: String) : DownloadResult()
}

/**
 * Streams WebResponse.body directly from GeckoView into MediaStore.Downloads (API 29+)
 * or app-scoped Downloads directory (API 24-28):
 * - Preserves Gecko session cookies & authentication
 * - Requires zero legacy storage permissions
 * - Prevents leaking Private Mode download history to Android system DownloadManager
 */
object DownloadHelper {

    private val UNSAFE_FILENAME_CHARS = Regex("[\\\\/:*?\"<>|\\p{Cntrl}]")

    fun extractMetadata(response: WebResponse): DownloadMetadata {
        val headers = response.headers
        val contentDisposition = headers.entries.firstOrNull {
            it.key.equals("Content-Disposition", ignoreCase = true)
        }?.value
        val rawContentType = headers.entries.firstOrNull {
            it.key.equals("Content-Type", ignoreCase = true)
        }?.value?.substringBefore(';')?.trim()?.lowercase(Locale.ROOT)
        val contentLength = headers.entries.firstOrNull {
            it.key.equals("Content-Length", ignoreCase = true)
        }?.value?.trim()?.toLongOrNull() ?: -1L

        val guessedName = parseFilenameFromDisposition(contentDisposition)
            ?: parseFilenameFromUri(response.uri)
            ?: "download_${System.currentTimeMillis()}"

        val sanitizedName = sanitizeFileName(guessedName)
        val mimeType = resolveMimeType(rawContentType, sanitizedName)
        val finalName = ensureExtension(sanitizedName, mimeType)

        return DownloadMetadata(
            fileName = finalName,
            mimeType = mimeType,
            contentLengthBytes = contentLength,
            originHost = UrlSecurityHelper.extractHost(response.uri)
        )
    }

    suspend fun saveResponseToDownloads(
        context: Context,
        response: WebResponse,
        metadata: DownloadMetadata
    ): DownloadResult = withContext(Dispatchers.IO) {
        val inputStream = response.body
            ?: return@withContext DownloadResult.Failure("Không có luồng dữ liệu tệp để tải xuống.")

        return@withContext try {
            inputStream.use { source ->
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    val resolver = context.contentResolver
                    val values = ContentValues().apply {
                        put(MediaStore.Downloads.DISPLAY_NAME, metadata.fileName)
                        put(MediaStore.Downloads.MIME_TYPE, metadata.mimeType)
                        put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS)
                        put(MediaStore.Downloads.IS_PENDING, 1)
                    }
                    val itemUri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                        ?: return@withContext DownloadResult.Failure("Không thể tạo tệp trong thư mục Downloads.")

                    try {
                        resolver.openOutputStream(itemUri)?.use { out ->
                            source.copyTo(out, bufferSize = 32 * 1024)
                            out.flush()
                        } ?: throw IllegalStateException("Không thể mở luồng ghi tệp.")

                        val completedValues = ContentValues().apply {
                            put(MediaStore.Downloads.IS_PENDING, 0)
                        }
                        resolver.update(itemUri, completedValues, null, null)
                        DownloadResult.Success(metadata.fileName, "Downloads/${metadata.fileName}")
                    } catch (t: Throwable) {
                        resolver.delete(itemUri, null, null)
                        throw t
                    }
                } else {
                    val dir = context.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS)
                        ?: context.filesDir
                    if (!dir.exists()) dir.mkdirs()
                    val outFile = createUniqueFile(dir, metadata.fileName)
                    FileOutputStream(outFile).use { out ->
                        source.copyTo(out, bufferSize = 32 * 1024)
                        out.flush()
                    }
                    DownloadResult.Success(outFile.name, outFile.absolutePath)
                }
            }
        } catch (t: Throwable) {
            DownloadResult.Failure(t.localizedMessage ?: "Lỗi khi lưu tệp tải xuống.")
        }
    }

    fun formatByteSize(bytes: Long): String {
        if (bytes <= 0L) return ""
        val units = arrayOf("B", "KB", "MB", "GB")
        var value = bytes.toDouble()
        var idx = 0
        while (value >= 1024.0 && idx < units.lastIndex) {
            value /= 1024.0
            idx++
        }
        return if (idx == 0) "${bytes} B" else String.format(Locale.US, "%.1f %s", value, units[idx])
    }

    private fun parseFilenameFromDisposition(disposition: String?): String? {
        if (disposition.isNullOrBlank()) return null
        val starMatch = Regex("filename\\*\\s*=\\s*(?:UTF-8''|utf-8'')([^;\\r\\n]+)", RegexOption.IGNORE_CASE)
            .find(disposition)
        if (starMatch != null) {
            return runCatching { URLDecoder.decode(starMatch.groupValues[1].trim(), "UTF-8") }
                .getOrNull()
        }
        val plainMatch = Regex("filename\\s*=\\s*\"?([^\";\\r\\n]+)\"?", RegexOption.IGNORE_CASE)
            .find(disposition)
        return plainMatch?.groupValues?.get(1)?.trim()
    }

    private fun parseFilenameFromUri(uriString: String): String? {
        val last = runCatching { Uri.parse(uriString).lastPathSegment }.getOrNull()
        return last?.takeIf { it.isNotBlank() && it != "/" }
    }

    private fun sanitizeFileName(raw: String): String {
        val noTraversal = raw.replace("..", "_")
        val cleaned = UNSAFE_FILENAME_CHARS.replace(noTraversal, "_").trim('.', ' ')
        return cleaned.take(120).ifBlank { "download_${System.currentTimeMillis()}" }
    }

    private fun resolveMimeType(headerMime: String?, fileName: String): String {
        if (!headerMime.isNullOrBlank() && headerMime != "application/octet-stream") {
            return headerMime
        }
        val ext = fileName.substringAfterLast('.', "").lowercase(Locale.ROOT)
        if (ext.isNotEmpty()) {
            MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext)?.let { return it }
        }
        return headerMime ?: "application/octet-stream"
    }

    private fun ensureExtension(fileName: String, mimeType: String): String {
        if (fileName.contains('.')) return fileName
        val ext = MimeTypeMap.getSingleton().getExtensionFromMimeType(mimeType)
        return if (!ext.isNullOrBlank()) "$fileName.$ext" else fileName
    }

    private fun createUniqueFile(dir: File, desiredName: String): File {
        var candidate = File(dir, desiredName)
        if (!candidate.exists()) return candidate
        val base = desiredName.substringBeforeLast('.', desiredName)
        val ext = desiredName.substringAfterLast('.', "")
        var counter = 1
        while (candidate.exists()) {
            val nextName = if (ext.isNotEmpty()) "${base}_$counter.$ext" else "${base}_$counter"
            candidate = File(dir, nextName)
            counter++
        }
        return candidate
    }
}
