package com.eilrahc23.legiony70.flasher

import android.app.DownloadManager
import android.content.Context
import android.net.Uri
import android.os.Environment
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import kotlin.coroutines.coroutineContext

object MiuiSafeRomDownloader {

fun enqueueViaDownloadManager(
    context: Context,
    url: String,
    fileName: String,
    saveToPublicDownloads: Boolean = true
): Long {
    val dm = context.getSystemService(Context.DOWNLOAD_SERVICE) as DownloadManager
    val request = DownloadManager.Request(Uri.parse(url.trim()))
        .setTitle(fileName)
        .setDescription("Downloading firmware package")
        .setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED)
        .setAllowedOverMetered(true)
        .setAllowedOverRoaming(true)

    if (saveToPublicDownloads) {
        request.setDestinationInExternalPublicDir(Environment.DIRECTORY_DOWNLOADS, fileName)
    } else {
        val subDir = File(context.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS), "ROMs").apply {
            mkdirs()
        }
        request.setDestinationUri(Uri.fromFile(File(subDir, fileName)))
    }

    return dm.enqueue(request)
}

suspend fun downloadDirectWithChecks(
    url: String,
    destFile: File,
    onLog: (String) -> Unit,
    onProgress: (percent: Int, downloadedBytes: Long, totalBytes: Long) -> Unit
): Result<File> = withContext(Dispatchers.IO) {
    var conn: HttpURLConnection? = null
    try {
        destFile.parentFile?.mkdirs()
        val tmpFile = File(destFile.parentFile, "${destFile.name}.part")
        if (tmpFile.exists()) tmpFile.delete()

        conn = (URL(url.trim()).openConnection() as HttpURLConnection).apply {
            instanceFollowRedirects = true
            connectTimeout = 20_000
            readTimeout = 30_000
            requestMethod = "GET"
            setRequestProperty("User-Agent", "Mozilla/5.0 (Linux; Android 15)")
            setRequestProperty("Accept", "*/*")
        }

        conn.connect()
        val code = conn.responseCode
        val contentType = conn.contentType ?: "unknown"
        val totalBytes = conn.contentLengthLong
        onLog("[DL] HTTP $code | Type: $contentType | Size: ${if (totalBytes > 0) totalBytes else -1}")

        if (code !in 200..299) {
            return@withContext Result.failure(IllegalStateException("Download failed with HTTP $code"))
        }
        if (contentType.contains("text/html", ignoreCase = true)) {
            return@withContext Result.failure(
                IllegalStateException("Server returned HTML instead of ROM file (possible block/redirect)")
            )
        }

        var downloaded = 0L
        conn.inputStream.buffered(DEFAULT_BUFFER_SIZE).use { input ->
            FileOutputStream(tmpFile).use { out ->
                val buf = ByteArray(DEFAULT_BUFFER_SIZE)
                var read = input.read(buf)
                var lastPct = -1
                while (read != -1) {
                    coroutineContext.ensureActive()
                    out.write(buf, 0, read)
                    downloaded += read
                    val pct = if (totalBytes > 0) {
                        ((downloaded * 100) / totalBytes).toInt().coerceIn(0, 100)
                    } else {
                        0
                    }
                    if (pct != lastPct || totalBytes <= 0) {
                        lastPct = pct
                        onProgress(pct, downloaded, totalBytes)
                    }
                    read = input.read(buf)
                }
            }
        }

        if (destFile.exists()) destFile.delete()
        if (!tmpFile.renameTo(destFile)) {
            return@withContext Result.failure(IllegalStateException("Failed to finalize file ${destFile.name}"))
        }

        onLog("[DL] Saved ROM to ${destFile.absolutePath} ($downloaded bytes)")
        Result.success(destFile)
    } catch (ce: CancellationException) {
        throw ce
    } catch (ex: Exception) {
        onLog("[DL ERROR] ${ex.message ?: ex.javaClass.simpleName}")
        Result.failure(ex)
    } finally {
        conn?.disconnect()
    }
}
}
