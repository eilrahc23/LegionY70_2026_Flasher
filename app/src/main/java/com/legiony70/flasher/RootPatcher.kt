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

        val workDir = File(context.codeCacheDir, "root_patch_${targetPartition.partitionName}").apply {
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

        val stagedMagiskBoot = File(workDir, "magiskboot")
        try {
            magiskBoot.inputStream().use { inp -> stagedMagiskBoot.outputStream().use { out -> inp.copyTo(out) } }
            stagedMagiskBoot.setExecutable(true, false)
        } catch (e: Exception) {
            emit("Error staging magiskboot: ${e.message}")
            return PatchResult(false, null, log.toString())
        }

        val envExtra = buildMap {
                put("BOOTMODE", "false")
                put("KEEPVERITY", if (keepVerity) "true" else "false")
                put("KEEPFORCEENCRYPT", if (keepForceEncrypt) "true" else "false")
                put("PATCHVBMETAFLAG", "false")
                put("PATH", "/system/bin:/sbin:${workDir.absolutePath}")
                val stubApk = File(workDir, "stub.apk")
                if (stubApk.exists()) put("STUBAPK", stubApk.absolutePath)
            }
        workDir.listFiles()?.forEach { f ->
            if (f.isFile) {
                try { f.setExecutable(true, false) } catch (_: Exception) {}
                if (f.name == "boot_patch.sh") {
                    try {
                        val rawSh = f.readText(Charsets.UTF_8)
                        val fixedSh = rawSh.replace(Regex("[0-9]*>?/proc/self/fd/[A-Za-z0-9_/-]*"), "/dev/null")
                            .replace("/proc/self/fd/", "/dev/null")
                            .replace("./magiskboot", magiskBoot.absolutePath)
                        f.writeText(fixedSh, Charsets.UTF_8)
                    } catch (_: Exception) {}
                }
            }
        }
        val bootPatchSh = File(workDir, "boot_patch.sh")
        val initBin = File(workDir, "magiskinit")
        if (bootPatchSh.exists() && initBin.exists() && initBin.length() > 0L) {
            
            val scriptStock = File(workDir, "stock_boot.img")
        stockImg.copyTo(scriptStock, overwrite = true)
        emit("Staged stock_boot.img size: ${scriptStock.length()} bytes")
            val shRes = runCmd(
                cmd = listOf("/system/bin/sh", bootPatchSh.absolutePath, scriptStock.name),
                workDir = workDir,
                envExtra = envExtra,
                onLine = ::emit
            )
            val patchedOut = File(workDir, "new-boot.img")
            if (shRes == 0 && patchedOut.exists() && patchedOut.length() > 0L) {
                emit("Patched image ready via boot_patch.sh: ${patchedOut.absolutePath} (${patchedOut.length()} bytes)")
                val exported = exportToDownloadsToolkit(patchedOut, ::emit)
                return PatchResult(true, exported, log.toString())
            } else {
                emit("boot_patch.sh exit=$shRes; attempting direct repack from orig_stock_boot.img...")
                val backupStock = File(workDir, "orig_stock_boot.img")
                if (!backupStock.exists() && stockImg.exists()) {
                    try { stockImg.copyTo(backupStock, overwrite = true) } catch (_: Exception) {}
                }
                val srcForRepack = if (backupStock.exists() && backupStock.length() > 0L) backupStock else stockImg
                val unpackCode = runCmd(
                    cmd = listOf(magiskBoot.absolutePath, "unpack", srcForRepack.absolutePath),
                    workDir = workDir,
                    envExtra = envExtra,
                    onLine = ::emit
                )
                val ramdiskFile = File(workDir, "ramdisk.cpio")
                val initBinFile = File(workDir, "magiskinit")
                if (unpackCode == 0 && ramdiskFile.exists() && initBinFile.exists()) {
                    runCmd(
                        cmd = listOf(magiskBoot.absolutePath, "cpio", ramdiskFile.absolutePath, "add 750 init ${initBinFile.absolutePath}"),
                        workDir = workDir,
                        envExtra = envExtra,
                        onLine = ::emit
                    )
                    val repCode = runCmd(
                        cmd = listOf(magiskBoot.absolutePath, "repack", srcForRepack.absolutePath),
                        workDir = workDir,
                        envExtra = envExtra,
                        onLine = ::emit
                    )
                    if (repCode == 0 && patchedOut.exists() && patchedOut.length() > 0L) {
                        emit("Patched image ready via fallback repack: ${patchedOut.absolutePath} (${patchedOut.length()} bytes)")
                        val exported = exportToDownloadsToolkit(patchedOut, ::emit)
                        return PatchResult(true, exported, log.toString())
                    }
                }
                emit("Error: boot_patch.sh failed (exit=$shRes) and fallback repack did not produce new-boot.img.")
                return PatchResult(false, null, log.toString())
            }
        } else {
            emit("Warning: magiskinit/boot_patch.sh missing in assets/root; falling back to raw repack.")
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
        val exported = exportToDownloadsToolkit(outputImg, ::emit)
        return PatchResult(true, exported, log.toString())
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


    private fun exportToDownloadsToolkit(patchedFile: File, onLine: (String) -> Unit): File {
        return try {
            val dlDir = File(
                android.os.Environment.getExternalStoragePublicDirectory(android.os.Environment.DIRECTORY_DOWNLOADS),
                "LegionY70_Toolkit"
            )
            if (!dlDir.exists()) dlDir.mkdirs()
            val outTarget = File(dlDir, "patched_init_boot.img")
            patchedFile.copyTo(outTarget, overwrite = true)
            onLine("Exported patched image to: ${outTarget.absolutePath} (${outTarget.length()} bytes)")
            outTarget
        } catch (e: Exception) {
            onLine("Warning: could not copy to Download/LegionY70_Toolkit (${e.message}), keeping ${patchedFile.absolutePath}")
            patchedFile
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
