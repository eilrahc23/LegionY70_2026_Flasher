package com.legiony70.flasher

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

data class FlashPartitionStep(
val partition: String,
val file: File,
val expectedMd5: String? = null,
val isBootloaderOrGpt: Boolean = false,
)

data class FlashToolkitOptions(
val flashMode: FlashMode = FlashMode.FLASH_ALL,
val rollbackRelation: RollbackRelation = RollbackRelation.EQUAL,
val allowBootloaderChangeOnRollback: Boolean = false,
val skipMd5Check: Boolean = false,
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
            runCatching { logFile.appendText(msg + "\n") }
    }

    emit("[LOG] Session log: ${logFile.absolutePath}")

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

    return FlashPlanResult(
        steps = plannedSteps,
        warnings = emptyList(),
        logFile = null,
        md5Skipped = false
    )
}
private fun computeMd5Hex(file: File): String {
    val digest = MessageDigest.getInstance("MD5")
    file.inputStream().use { input ->
        val buf = ByteArray(8192)
        while (true) {
            val read = input.read(buf)
            if (read <= 0) break
            digest.update(buf, 0, read)
        }
    }
    return digest.digest().joinToString("") { "%02x".format(it) }
}
}
