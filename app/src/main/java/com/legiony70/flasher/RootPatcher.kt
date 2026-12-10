package com.legiony70.flasher

import android.content.Context
import android.net.Uri
import android.os.Environment
import java.io.File
import java.io.FileOutputStream
import java.util.Locale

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

    private fun isPrePatchedName(name: String): Boolean {
        val low = name.lowercase(Locale.ROOT)
        return low.contains("sukisu") ||
            low.contains("kernelsu") ||
            low.contains("ksu") ||
            low.contains("patched") ||
            low.contains("magisk")
    }

    private fun resolveDisplayName(context: Context, uri: Uri): String {
        if (uri.scheme == "file") {
            return File(uri.path ?: "").name
        }
        return try {
            context.contentResolver.query(uri, null, null, null, null)?.use { cursor ->
                val idx = cursor.getColumnIndex(android.provider.OpenableColumns.DISPLAY_NAME)
                if (idx >= 0 && cursor.moveToFirst()) cursor.getString(idx) else null
            } ?: (uri.lastPathSegment ?: "selected_image.img")
        } catch (_: Exception) {
            uri.lastPathSegment ?: "selected_image.img"
        }
    }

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

        val workDir = File(context.codeCacheDir, "root_patch_${targetPartition.partitionName}").apply {
            deleteRecursively()
            mkdirs()
        }

        val sourceName = resolveDisplayName(context, stockImageUri)
        val stockImg = File(workDir, "stock_${targetPartition.partitionName}.img")
        try {
            context.contentResolver.openInputStream(stockImageUri)?.use { input ->
                FileOutputStream(stockImg).use { output ->
                    input.copyTo(output)
                }
            } ?: run {
                emit("Error: Unable to open selected image URI.")
                return PatchResult(false, null, log.toString())
            }
        } catch (e: Exception) {
            emit("Error copying image: ${e.message}")
            return PatchResult(false, null, log.toString())
        }

        if (!stockImg.exists() || stockImg.length() == 0L) {
            emit("Error: Selected image is empty.")
            return PatchResult(false, null, log.toString())
        }

        // Kung pre-patched / SukiSU image na ang pinili, huwag nang i-repack ulit para hindi ma-corrupt
        if (isPrePatchedName(sourceName)) {
            emit("[SukiSU/Pre-Patched] Detected pre-patched image '$sourceName' (${stockImg.length()} bytes). Staging directly without re-packing.")
            val stagedDirect = File(workDir, "patched_${targetPartition.partitionName}.img")
            stockImg.copyTo(stagedDirect, overwrite = true)
            val exported = exportToDownloadsToolkit(stagedDirect, targetPartition, ::emit)
            return PatchResult(true, exported, log.toString())
        }

        val nativeLibDir = File(context.applicationInfo.nativeLibraryDir)
        val magiskBoot = File(nativeLibDir, "libmagiskboot.so")
        if (!magiskBoot.exists()) {
            val msg = "Error: libmagiskboot.so not found in ${nativeLibDir.absolutePath}"
            emit(msg)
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
                        val fixedSh = rawSh
                            .replace(Regex("[0-9]*>?/proc/self/fd/[A-Za-z0-9_/-]*"), "/dev/null")
                            .replace("/proc/self/fd/", "/dev/null")
                            .replace("./magiskboot", magiskBoot.absolutePath)
                        f.writeText(fixedSh, Charsets.UTF_8)
                    } catch (_: Exception) {}
                }
            }
        }

        val bootPatchSh = File(workDir, "boot_patch.sh")
        val initBin = File(workDir, "magiskinit")
        val patchedOut = File(workDir, "new-boot.img")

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
            if (shRes == 0 && patchedOut.exists() && patchedOut.length() > 0L) {
                emit("Patched image ready via boot_patch.sh: ${patchedOut.absolutePath} (${patchedOut.length()} bytes)")
                val exported = exportToDownloadsToolkit(patchedOut, targetPartition, ::emit)
                return PatchResult(true, exported, log.toString())
            }
            emit("boot_patch.sh exit=$shRes; attempting unpack + init inject + repack fallback...")
        } else {
            emit("Warning: magiskinit/boot_patch.sh missing in assets/root; running safe unpack + repack check.")
        }

        val unpackCode = runCmd(
            cmd = listOf(magiskBoot.absolutePath, "unpack", stockImg.absolutePath),
            workDir = workDir,
            envExtra = envExtra,
            onLine = ::emit
        )
        if (unpackCode != 0) {
            emit("Error: magiskboot unpack failed (exit=$unpackCode). Supply a pre-patched SukiSU/Magisk ${targetPartition.partitionName}.img to avoid bootloop.")
            return PatchResult(false, null, log.toString())
        }

        val ramdiskFile = File(workDir, "ramdisk.cpio")
        if (initBin.exists() && initBin.length() > 0L && ramdiskFile.exists()) {
            runCmd(
                cmd = listOf(magiskBoot.absolutePath, "cpio", ramdiskFile.absolutePath, "add 750 init ${initBin.absolutePath}"),
                workDir = workDir,
                envExtra = envExtra,
                onLine = ::emit
            )
        }

        val repCode = runCmd(
            cmd = listOf(magiskBoot.absolutePath, "repack", stockImg.absolutePath),
            workDir = workDir,
            envExtra = envExtra,
            onLine = ::emit
        )
        if (repCode != 0 || !patchedOut.exists() || patchedOut.length() == 0L) {
            emit("Error: magiskboot repack failed or new-boot.img missing.")
            return PatchResult(false, null, log.toString())
        }

        listOf("header", "kernel", "ramdisk.cpio", "dtb", "dtbo", "stock_${targetPartition.partitionName}.img", "stock_boot.img").forEach {
            File(workDir, it).delete()
        }

        emit("Patched image ready: ${patchedOut.absolutePath} (${patchedOut.length()} bytes)")
        val exported = exportToDownloadsToolkit(patchedOut, targetPartition, ::emit)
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

    private fun exportToDownloadsToolkit(
        patchedFile: File,
        targetPartition: TargetPartition,
        onLine: (String) -> Unit
    ): File {
        return try {
            val dlDir = File(
                Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS),
                "LegionY70_Toolkit"
            )
            if (!dlDir.exists()) dlDir.mkdirs()
            val outName = if (targetPartition == TargetPartition.INIT_BOOT) {
                "patched_init_boot.img"
            } else {
                "patched_${targetPartition.partitionName}.img"
            }
            val outTarget = File(dlDir, outName)
            patchedFile.copyTo(outTarget, overwrite = true)
            onLine("Exported image to: ${outTarget.absolutePath} (${outTarget.length()} bytes)")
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
