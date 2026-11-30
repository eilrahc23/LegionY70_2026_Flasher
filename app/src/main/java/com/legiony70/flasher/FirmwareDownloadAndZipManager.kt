package com.legiony70.flasher

import android.content.Context
import android.os.Build
import android.os.Environment
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLDecoder
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import java.util.zip.ZipFile
import java.util.zip.ZipInputStream

data class MirrorBuildItem(
    val display: String,
    val fileName: String,
    val url: String,
    val channel: String,
    val arbTag: String
)

object FirmwareDownloadAndZipManager {

    private const val GLOBAL_ROOT = "https://mirrors.lolinet.com/firmware/lenomola/2026/avr/official/"
    private const val CN_ROOT = "https://mirrors.lolinet.com/firmware/lenomola/2026/avr_retcn/official/RETCN/"

    fun hasPublicStorageAccess(): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            Environment.isExternalStorageManager()
        } else {
            true
        }
    }

    fun getToolkitRootDir(): File {
        val root = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS), "LegionY70_Toolkit")
        if (!root.exists()) root.mkdirs()
        return root
    }

    fun getFirmwareDir(@Suppress("UNUSED_PARAMETER") context: Context): File {
        val baseDir = File(getToolkitRootDir(), "FIRMWARE")
        if (!baseDir.exists()) baseDir.mkdirs()
        return baseDir
    }

    private fun fetchHtml(urlStr: String, timeoutMs: Int = 10000): String? {
        return try {
            val conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = timeoutMs
                readTimeout = timeoutMs
                setRequestProperty("User-Agent", "Mozilla/5.0 (Linux; Android 15)")
                instanceFollowRedirects = true
            }
            if (conn.responseCode in 200..299) {
                conn.inputStream.bufferedReader().use { it.readText() }
            } else null
        } catch (_: Exception) {
            null
        }
    }

    private fun parseZips(html: String, pageUrl: String, chanName: String, fwDir: File): List<MirrorBuildItem> {
        val results = mutableListOf<MirrorBuildItem>()
        val seen = mutableSetOf<String>()
        val regex = Regex("href=\"([^\"]+\\.zip)\"", RegexOption.IGNORE_CASE)
        for (m in regex.findAll(html)) {
            val href = m.groupValues[1]
            val rawName = href.substringAfterLast('/')
            val fileName = URLDecoder.decode(rawName, "UTF-8")
            if (fileName.isBlank() || !seen.add("$chanName|$fileName")) continue

            val fullUrl = when {
                href.startsWith("http://", true) || href.startsWith("https://", true) -> href
                href.startsWith("/") -> "https://mirrors.lolinet.com$href"
                else -> pageUrl + href.removePrefix("./")
            }

            val arbTag = when {
                Regex("A17|_17_").containsMatchIn(fileName) -> "[A17 | ARB 5]"
                fileName.contains("65-11-18") -> "[A16 | ARB 0]"
                fileName.contains("65-25-3-4") -> "[A16 | ARB 1]"
                fileName.contains("65-48-7") || fileName.contains("65-64-4") -> "[A16 | ARB 2]"
                Regex("_16_|W3WW").containsMatchIn(fileName) -> "[A16]"
                else -> "[STOCK]"
            }
            val savedTag = if (File(fwDir, fileName).exists()) "[SAVED] " else ""
            results.add(MirrorBuildItem("$savedTag[$chanName] $arbTag $fileName", fileName, fullUrl, chanName, arbTag))
        }
        return results
    }

    fun fetchChannelBuilds(context: Context, channelChoiceIndex: Int): List<MirrorBuildItem> {
        val fwDir = getFirmwareDir(context)
        return when (channelChoiceIndex) {
            0 -> { // All Global Channels
                val list = mutableListOf<MirrorBuildItem>()
                for (ch in listOf("RETAIL", "RETEU", "RETIN", "TELEU")) {
                    val u = "$GLOBAL_ROOT$ch/"
                    val html = fetchHtml(u) ?: continue
                    list.addAll(parseZips(html, u, ch, fwDir))
                }
                list
            }
            1 -> fetchHtml(CN_ROOT)?.let { parseZips(it, CN_ROOT, "RETCN", fwDir) } ?: emptyList()
            2 -> fetchHtml("${GLOBAL_ROOT}TELEU/")?.let { parseZips(it, "${GLOBAL_ROOT}TELEU/", "TELEU", fwDir) } ?: emptyList()
            3 -> fetchHtml("${GLOBAL_ROOT}RETAIL/")?.let { parseZips(it, "${GLOBAL_ROOT}RETAIL/", "RETAIL", fwDir) } ?: emptyList()
            4 -> fetchHtml("${GLOBAL_ROOT}RETEU/")?.let { parseZips(it, "${GLOBAL_ROOT}RETEU/", "RETEU", fwDir) } ?: emptyList()
            5 -> fetchHtml("${GLOBAL_ROOT}RETIN/")?.let { parseZips(it, "${GLOBAL_ROOT}RETIN/", "RETIN", fwDir) } ?: emptyList()
            else -> emptyList()
        }
    }

    fun downloadFile(
        urlStr: String,
        destFile: File,
        cancelFlag: AtomicBoolean,
        onProgress: (Long, Long, Int) -> Unit
    ): Boolean {
        val partFile = File(destFile.parentFile, "${destFile.name}.part")
        var conn: HttpURLConnection? = null
        try {
            conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = 20000
                readTimeout = 30000
                setRequestProperty("User-Agent", "Mozilla/5.0 (Linux; Android 15)")
                instanceFollowRedirects = true
            }
            if (conn.responseCode !in 200..299) return false

            val total = conn.contentLengthLong
            var downloaded = 0L
            var lastUiMs = 0L

            BufferedInputStream(conn.inputStream, 65536).use { input ->
                FileOutputStream(partFile).use { output ->
                    val buf = ByteArray(65536)
                    while (true) {
                        if (cancelFlag.get()) {
                            partFile.delete()
                            return false
                        }
                        val read = input.read(buf)
                        if (read <= 0) break
                        output.write(buf, 0, read)
                        downloaded += read

                        val now = System.currentTimeMillis()
                        if (now - lastUiMs >= 200) {
                            val pct = if (total > 0) ((downloaded * 100) / total).toInt().coerceIn(0, 100) else 0
                            onProgress(downloaded, total, pct)
                            lastUiMs = now
                        }
                    }
                    output.flush()
                }
            }

            if (destFile.exists()) destFile.delete()
            return partFile.renameTo(destFile)
        } catch (_: Exception) {
            partFile.delete()
            return false
        } finally {
            conn?.disconnect()
        }
    }

    private class CountingInputStream(
        private val delegate: InputStream,
        private val onBytesRead: (Long) -> Unit
    ) : InputStream() {
        private var totalRead = 0L
        override fun read(): Int {
            val b = delegate.read()
            if (b != -1) {
                totalRead++
                onBytesRead(totalRead)
            }
            return b
        }
        override fun read(b: ByteArray, off: Int, len: Int): Int {
            val n = delegate.read(b, off, len)
            if (n > 0) {
                totalRead += n
                onBytesRead(totalRead)
            }
            return n
        }
        override fun close() = delegate.close()
    }

    fun extractZipFileFast(
        zipFile: File,
        destDir: File,
        cancelFlag: AtomicBoolean,
        onProgress: (String, Int) -> Unit
    ): File? {
        if (!destDir.exists()) destDir.mkdirs()
        val canonicalDest = destDir.canonicalPath
        val foundXml = AtomicReference<File?>(null)
        val extractedBytes = AtomicLong(0L)
        val completedFiles = AtomicInteger(0)
        val lastUiMs = AtomicLong(0L)

        ZipFile(zipFile).use { zf ->
            val entries = zf.entries().toList()
            var totalBytes = 0L
            for (e in entries) {
                val outFile = File(destDir, e.name)
                if (!outFile.canonicalPath.startsWith(canonicalDest)) {
                    throw SecurityException("Blocked Zip Slip entry: ${e.name}")
                }
                if (e.isDirectory) {
                    outFile.mkdirs()
                } else {
                    outFile.parentFile?.mkdirs()
                    if (e.size > 0) totalBytes += e.size
                }
            }

            val fileEntries = entries.filter { !it.isDirectory }
            val totalFiles = maxOf(1, fileEntries.size)
            val workers = Runtime.getRuntime().availableProcessors().coerceIn(2, 4)
            val pool = Executors.newFixedThreadPool(workers)
            val futures = mutableListOf<Future<*>>()

            try {
                for (entry in fileEntries) {
                    futures.add(pool.submit {
                        if (cancelFlag.get()) return@submit
                        val outFile = File(destDir, entry.name)
                        val buf = ByteArray(1024 * 1024) // 1MB buffer
                        zf.getInputStream(entry).use { rawIn ->
                            BufferedOutputStream(FileOutputStream(outFile), 1024 * 1024).use { bos ->
                                while (true) {
                                    if (cancelFlag.get()) return@submit
                                    val read = rawIn.read(buf)
                                    if (read <= 0) break
                                    bos.write(buf, 0, read)
                                    val done = extractedBytes.addAndGet(read.toLong())
                                    val now = System.currentTimeMillis()
                                    val prev = lastUiMs.get()
                                    if (now - prev >= 200 && lastUiMs.compareAndSet(prev, now)) {
                                        val pct = if (totalBytes > 0) {
                                            ((done * 100) / totalBytes).toInt().coerceIn(1, 99)
                                        } else {
                                            ((completedFiles.get() * 100) / totalFiles).coerceIn(1, 99)
                                        }
                                        onProgress(outFile.name, pct)
                                    }
                                }
                                bos.flush()
                            }
                        }
                        val doneFiles = completedFiles.incrementAndGet()
                        val pct = if (totalBytes > 0) {
                            ((extractedBytes.get() * 100) / totalBytes).toInt().coerceIn(1, 99)
                        } else {
                            ((doneFiles * 100) / totalFiles).coerceIn(1, 99)
                        }
                        onProgress(outFile.name, pct)
                        if (outFile.name.equals("flashfile.xml", ignoreCase = true)) {
                            foundXml.set(outFile)
                        }
                    })
                }
                for (f in futures) f.get()
                if (cancelFlag.get()) {
                    destDir.deleteRecursively()
                    return null
                }
                onProgress("Finalizing...", 99)
            } finally {
                pool.shutdownNow()
            }
        }
        if (cancelFlag.get()) {
            destDir.deleteRecursively()
            return null
        }
        return foundXml.get()
    }

    fun extractZipStream(
        inputStream: InputStream,
        totalZipBytes: Long,
        destDir: File,
        cancelFlag: AtomicBoolean,
        onProgress: (String, Int) -> Unit
    ): File? {
        if (!destDir.exists()) destDir.mkdirs()
        val canonicalDest = destDir.canonicalPath
        var count = 0
        var foundXml: File? = null
        var currentEntryName = "Archive"
        var lastUiMs = 0L

        val countingIn = CountingInputStream(inputStream) { compressedRead ->
            val now = System.currentTimeMillis()
            if (now - lastUiMs >= 200) {
                lastUiMs = now
                val pct = if (totalZipBytes > 0) {
                    ((compressedRead * 100) / totalZipBytes).toInt().coerceIn(1, 99)
                } else {
                    (10 + (count * 2)).coerceAtMost(95)
                }
                onProgress(currentEntryName, pct)
            }
        }

        ZipInputStream(BufferedInputStream(countingIn, 1024 * 1024)).use { zis ->
            val buf = ByteArray(1024 * 1024) // 1MB buffer
            while (true) {
                if (cancelFlag.get()) break
                val entry = zis.nextEntry ?: break
                val outFile = File(destDir, entry.name)
                if (!outFile.canonicalPath.startsWith(canonicalDest)) {
                    throw SecurityException("Blocked Zip Slip entry: ${entry.name}")
                }
                if (entry.isDirectory) {
                    outFile.mkdirs()
                } else {
                    currentEntryName = outFile.name
                    outFile.parentFile?.mkdirs()
                    BufferedOutputStream(FileOutputStream(outFile), 1024 * 1024).use { bos ->
                        while (true) {
                            if (cancelFlag.get()) break
                            val read = zis.read(buf)
                            if (read <= 0) break
                            bos.write(buf, 0, read)
                        }
                        bos.flush()
                    }
                    count++
                    if (outFile.name.equals("flashfile.xml", ignoreCase = true)) {
                        foundXml = outFile
                    }
                }
                zis.closeEntry()
            }
        }
        if (cancelFlag.get()) {
            destDir.deleteRecursively()
            return null
        }
        onProgress("Finalizing...", 99)
        return foundXml
    }
}
