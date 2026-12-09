package com.eilrahc23.legiony70.flasher

import android.content.Context
import android.os.Environment
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ensureActive
import java.io.File
import java.io.FileOutputStream
import java.security.MessageDigest
import java.util.zip.ZipInputStream
import kotlin.coroutines.coroutineContext

enum class FlashMode(val label: String) {
FLASH_ALL("Flash All (Flash All Partitions from XML)")
}

enum class RollbackRelation(val tag: String, val label: String) {
UPGRADE("upgrade", "Upgrade (Newer Build / Higher ARB)"),
EQUAL("equal", "Equal (Same Build / Re-flash)"),
DOWNGRADE("downgrade", "Downgrade / Rollback (Older Build / Lower ARB)")
}

enum class RootTargetPartition(val baseName: String) {
INIT_BOOT("init_boot"),
BOOT("boot")
}

data class FlashPartitionStep(
val partition: String,
val file: File,
val expectedMd5: String? = null,
val isBootloaderOrGpt: Boolean = false,
val isPostFlashRoot: Boolean = false
)

data class FlashToolkitOptions(
val flashMode: FlashMode = FlashMode.FLASH_ALL,
val rollbackRelation: RollbackRelation = RollbackRelation.EQUAL,
val allowBootloaderChangeOnRollback: Boolean = false,
val skipMd5Check: Boolean = false,
val rootAfterFlash: Boolean = false,
val rootTargetPartition: RootTargetPartition = RootTargetPartition.INIT_BOOT,
val rootImageFile: File? = null,
val autoVisibleLogs: Boolean = true,
val saveLogsToPublicDownloads: Boolean = true,
val saveFirmwareToPublicDownloads: Boolean = true,
val useForegroundProgressNotification: Boolean = true
)

data class FlashPlanResult(
val steps: List<FlashPartitionStep>,
val warnings: List<String>,
val logFile: File?,
val md5Skipped: Boolean,
val rootQueued: Boolean
)

fun interface FastbootCommandRunner {
suspend fun runFastboot(args: List<String>): Pair<Boolean, String>
}

object LegionFlashPlanner {

const val ROLLBACK_BOOTLOADER_WARNING =
    "WARNING (Rollback & Bootloader): Kapag nag-ro-rollback gamit ang Flash All, " +
        "huwag hayaang ma-unlock o mag-iba nang biglaan ang bootloader state maliban kung " +
        "sinasadya at verified ang firmware/ARB. Ang maling bootloader o rollback handling ay " +
        "pwedeng mag-trigger ng security rejection, bootloop, o lock state issue."

fun publicDownloadsDir(): File =
    Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)

fun publicLogsDir(): File =
    File(publicDownloadsDir(), "LegionY70_Logs").apply { mkdirs() }

fun createSessionLogFile(
    context: Context,
    relation: RollbackRelation,
    saveToPublicDownloads: Boolean,
    timestamp: String
): File {
    val baseDir = if (saveToPublicDownloads) {
        publicLogsDir()
    } else {
        File(context.getExternalFilesDir(null) ?: context.filesDir, "LegionY70_Logs").apply {
            mkdirs()
        }
    }
    return File(baseDir, "legion_y70_2026_${relation.tag}_$timestamp.log")
}

fun buildPlan(
    context: Context,
    rawSteps: List<FlashPartitionStep>,
    activeSlotSuffix: String,
    options: FlashToolkitOptions,
    timestamp: String,
    onLog: (String) -> Unit
): FlashPlanResult {
    val warnings = mutableListOf<String>()
    val logFile = createSessionLogFile(
        context = context,
        relation = options.rollbackRelation,
        saveToPublicDownloads = options.saveLogsToPublicDownloads,
        timestamp = timestamp
    )

    fun emit(msg: String) {
        onLog(msg)
        runCatching { logFile.appendText("$msg\n") }
    }

    emit("[LOG] Session log: ${logFile.absolutePath}")
    emit("[MODE] ${options.flashMode.label} \vert{} Relation:${options.rollbackRelation.label}")

    val isRollback = options.rollbackRelation == RollbackRelation.DOWNGRADE
    if (isRollback || options.flashMode == FlashMode.FLASH_ALL) {
        warnings += ROLLBACK_BOOTLOADER_WARNING
        emit(ROLLBACK_BOOTLOADER_WARNING)
    }

    if (options.skipMd5Check) {
        emit("[MD5] Skip MD5 Check is ENABLED (repeat/2nd-time flash). Skipping checksum scan.")
    } else {
        emit("[MD5] Verifying partition file checksums...")
        for (step in rawSteps) {
            val expected = step.expectedMd5?.trim()?.lowercase()
            if (!expected.isNullOrEmpty()) {
                if (!step.file.exists()) {
                    error("Missing firmware file: ${step.file.absolutePath}")
                }
                val actual = computeMd5Hex(step.file)
                if (actual != expected) {
                    error("MD5 mismatch for ${step.file.name}: expected $expected, got$actual")
                }
            }
        }
        emit("[MD5] All MD5 checksums verified.")
    }

    val plannedSteps = rawSteps.filterNot { step ->
        val isGptOrBootloader = step.isBootloaderOrGpt ||
            step.partition.startsWith("gpt") ||
            step.partition.startsWith("bootloader")

        if (isGptOrBootloader && isRollback && !options.allowBootloaderChangeOnRollback) {
            emit("[GUARD] Skipping ${step.partition} during downgrade unless bootloader change is explicitly confirmed.")
            true
        } else {
            false
        }
    }.toMutableList()

    var rootQueued = false
    if (options.rootAfterFlash) {
        val rootImg = options.rootImageFile
        require(rootImg != null && rootImg.exists()) {
            "Root after Flash is enabled, but no valid patched init_boot.img or boot.img was selected."
        }
        val targetPartition = if (activeSlotSuffix == "a" || activeSlotSuffix == "b") {
            "${options.rootTargetPartition.baseName}_$activeSlotSuffix"
        } else {
            options.rootTargetPartition.baseName
        }
        plannedSteps += FlashPartitionStep(
            partition = targetPartition,
            file = rootImg,
            expectedMd5 = null,
            isBootloaderOrGpt = false,
            isPostFlashRoot = true
        )
        rootQueued = true
        emit("[ROOT] Queued patched ${rootImg.name} -> '$targetPartition' after main flash.")
    }

    return FlashPlanResult(
        steps = plannedSteps,
        warnings = warnings,
        logFile = logFile,
        md5Skipped = options.skipMd5Check,
        rootQueued = rootQueued
    )
}

suspend fun executePlan(
    plan: FlashPlanResult,
    runner: FastbootCommandRunner,
    onLog: (String) -> Unit,
    onProgress: (current: Int, total: Int, label: String) -> Unit
): Boolean {
    val total = plan.steps.size
    if (total == 0) {
        val msg = "[FLASH] No partitions in plan."
        onLog(msg)
        plan.logFile?.appendText("$msg\n")
        return false
    }

    plan.steps.forEachIndexed { index, step ->
        coroutineContext.ensureActive()
        val stepNum = index + 1
        val prefix = if (step.isPostFlashRoot) "ROOT" else "FLASH"
        val line = "[$prefix $stepNum/$total] ${step.partition} <-${step.file.name}"
        onLog(line)
        plan.logFile?.appendText("$line\n")
        onProgress(stepNum, total, "${step.partition} (${step.file.name})")

        val (ok, output) = runner.runFastboot(listOf("flash", step.partition, step.file.absolutePath))
        if (output.isNotBlank()) {
            val trimmed = output.trim()
            onLog(trimmed)
            plan.logFile?.appendText("$trimmed\n")
        }
        if (!ok) {
            val errLine = "[ERROR] Failed flashing ${step.partition}."
            onLog(errLine)
            plan.logFile?.appendText("$errLine\n")
            return false
        }
    }

    val doneLine = "[DONE] Completed all $total flash steps."
    onLog(doneLine)
    plan.logFile?.appendText("$doneLine\n")
    return true
}

suspend fun extractZipCancellable(
    zipFile: File,
    destDir: File,
    onProgress: (percent: Int, currentEntry: String) -> Unit
): File {
    destDir.mkdirs()
    val totalBytes = zipFile.length().coerceAtLeast(1L)
    var processedBytes = 0L

    try {
        ZipInputStream(zipFile.inputStream().buffered()).use { zis ->
            var entry = zis.nextEntry
            while (entry != null) {
                coroutineContext.ensureActive()
                val cleanName = entry.name.replace('\\', '/')
                val outFile = File(destDir, cleanName)
                if (!outFile.canonicalPath.startsWith(destDir.canonicalPath + File.separator) &&
                    outFile.canonicalPath != destDir.canonicalPath
                ) {
                    throw SecurityException("Blocked zip slip entry: ${entry.name}")
                }

                if (entry.isDirectory) {
                    outFile.mkdirs()
                } else {
                    outFile.parentFile?.mkdirs()
                    FileOutputStream(outFile).use { fos ->
                        val buf = ByteArray(DEFAULT_BUFFER_SIZE)
                        var n = zis.read(buf)
                        while (n != -1) {
                            coroutineContext.ensureActive()
                            fos.write(buf, 0, n)
                            processedBytes += n
                            val pct = ((processedBytes * 100) / totalBytes).toInt().coerceIn(0, 100)
                            onProgress(pct, entry.name)
                            n = zis.read(buf)
                        }
                    }
                }
                zis.closeEntry()
                entry = zis.nextEntry
            }
        }
        onProgress(100, "Extraction complete")
        return destDir
    } catch (ce: CancellationException) {
        throw ce
    }
}

fun computeMd5Hex(file: File): String {
    val digest = MessageDigest.getInstance("MD5")
    file.inputStream().buffered(DEFAULT_BUFFER_SIZE).use { input ->
        val buf = ByteArray(DEFAULT_BUFFER_SIZE)
        var read = input.read(buf)
        while (read != -1) {
            digest.update(buf, 0, read)
            read = input.read(buf)
        }
    }
    return digest.digest().joinToString("") { "%02x".format(it) }
}
}
