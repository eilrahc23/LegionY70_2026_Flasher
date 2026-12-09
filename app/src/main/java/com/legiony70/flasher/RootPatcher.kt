package com.legiony70.flasher

import android.content.Context
import android.net.Uri
import java.io.File
import java.io.FileOutputStream

object RootPatcher {

    enum class TargetPartition(val partitionName: String, val slotA: String, val slotB: String) {
        INIT_BOOT("init_boot", "init_boot_a", "init_boot_b"),
        BOOT("boot", "boot_a", "boot_b")
    }

    data class PatchResult(
        val success: Boolean,
        val outputImg: File?,
        val logText: String
    )

    fun patchBootImage(
        context: Context,
        stockImageUri: Uri,
        targetPartition: TargetPartition,
        keepVerity: Boolean = true,
        keepForceEncrypt: Boolean = true,
        onLog: ((String) -> Unit)? = null
    ): PatchResult {
        val log = StringBuilder()
        fun emit(line: String) {
            log.appendLine(line)
            onLog?.invoke(line)
        }

        val nativeLibDir = File(context.applicationInfo.nativeLibraryDir)
        val magiskBoot = File(nativeLibDir, "libmagiskboot.so")
        if (!magiskBoot.exists()) {
            val msg = "Error: libmagiskboot.so not found in ${nativeLibDir.absolutePath}"
            emit(msg)
            return PatchResult(false, null, log.toString())
        }

        val workDir = File(context.cacheDir, "root_patch_${targetPartition.partitionName}").apply {
            deleteRecursively()
            mkdirs()
        }

        val stockImg = File(workDir, "stock_${targetPartition.partitionName}.img")
        try {
            context.contentResolver.openInputStream(stockImageUri)?.use { input ->
                FileOutputStream(stockImg).use { output ->
                    input.copyTo(output)
                }
            } ?: run {
                emit("Error: Unable to open selected stock image URI.")
                return PatchResult(false, null, log.toString())
            }
        } catch (e: Exception) {
            emit("Error copying stock image: ${e.message}")
            return PatchResult(false, null, log.toString())
        }

        copyRootAssetsIfPresent(context, workDir, ::emit)

        val envExtra = buildMap {
            put("KEEPVERITY", if (keepVerity) "true" else "false")
            put("KEEPFORCEENCRYPT", if (keepForceEncrypt) "true" else "false")
            put("PATCHVBMETAFLAG", "false")
            val stubApk = File(workDir, "stub.apk")
            if (stubApk.exists()) put("STUBAPK", stubApk.absolutePath)
        }

        val unpackRes = runCmd(
            cmd = listOf(magiskBoot.absolutePath, "unpack", stockImg.absolutePath),
            workDir = workDir,
            envExtra = envExtra,
            onLine = ::emit
        )
        if (unpackRes != 0) {
            emit("Error: magiskboot unpack failed with exit code $unpackRes")
            return PatchResult(false, null, log.toString())
        }

        val ramdiskCpio = File(workDir, "ramdisk.cpio")
        if (ramdiskCpio.exists()) {
            val patchArgs = mutableListOf(magiskBoot.absolutePath, "cpio", ramdiskCpio.name)
            val initLd = File(workDir, "init-ld")
            if (initLd.exists()) {
                patchArgs.add("add 0750 init init-ld")
            }
            val cpioRes = runCmd(
                cmd = patchArgs,
                workDir = workDir,
                envExtra = envExtra,
                onLine = ::emit
            )
            if (cpioRes != 0) {
                emit("Warning: magiskboot cpio returned $cpioRes (continuing repack)")
            }
        }

        val repackRes = runCmd(
            cmd = listOf(magiskBoot.absolutePath, "repack", stockImg.absolutePath),
            workDir = workDir,
            envExtra = envExtra,
            onLine = ::emit
        )
        val outputImg = File(workDir, "new-boot.img")
        if (repackRes != 0 || !outputImg.exists() || outputImg.length() == 0L) {
            emit("Error: magiskboot repack failed or new-boot.img missing.")
            return PatchResult(false, null, log.toString())
        }

        listOf("header", "kernel", "ramdisk.cpio", "dtb", "dtbo", "stock_${targetPartition.partitionName}.img").forEach {
            File(workDir, it).delete()
        }

        emit("Patched image ready: ${outputImg.absolutePath} (${outputImg.length()} bytes)")
        return PatchResult(true, outputImg, log.toString())
    }

    private fun copyRootAssetsIfPresent(context: Context, destDir: File, onLine: (String) -> Unit) {
        val assetRoot = "root"
        val entries = try {
            context.assets.list(assetRoot) ?: emptyArray()
        } catch (_: Exception) {
            emptyArray()
        }
        for (name in entries) {
            try {
                val outFile = File(destDir, name)
                context.assets.open("$assetRoot/$name").use { input ->
                    FileOutputStream(outFile).use { output ->
                        input.copyTo(output)
                    }
                }
                if (name == "init-ld" || name.endsWith(".sh")) {
                    outFile.setExecutable(true, false)
                }
                onLine("Prepared root asset: $name")
            } catch (e: Exception) {
                onLine("Skipped asset $name: ${e.message}")
            }
        }
    }

    private fun runCmd(
        cmd: List<String>,
        workDir: File,
        envExtra: Map<String, String>,
        onLine: (String) -> Unit
    ): Int {
        onLine("$ ${cmd.joinToString(" ")}")
        val pb = ProcessBuilder(cmd)
            .directory(workDir)
            .redirectErrorStream(true)
        pb.environment().putAll(envExtra)
        val proc = pb.start()
        proc.inputStream.bufferedReader().useLines { lines ->
            lines.forEach { onLine(it) }
        }
        return proc.waitFor()
    }
}
