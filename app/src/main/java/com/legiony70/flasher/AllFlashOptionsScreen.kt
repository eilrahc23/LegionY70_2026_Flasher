package com.legiony70.flasher

import java.io.File

data class FlashOptionsState(
    val firmwareLabel: String = "None loaded",
    val flashMode: FlashMode = FlashMode.FLASH_ALL,
    val rollbackRelation: RollbackRelation = RollbackRelation.EQUAL,
    val allowBootloaderChangeOnRollback: Boolean = false,
    val skipMd5Check: Boolean = false,
    val rootAfterFlash: Boolean = false,
    val rootTargetPartition: RootTargetPartition = RootTargetPartition.INIT_BOOT,
    val rootImagePath: String? = null,
    val activeSlot: String = "a",
    val autoVisibleLogs: Boolean = true,
    val showLogsPanel: Boolean = true,
    val saveLogsToPublicDownloads: Boolean = true,
    val saveFirmwareToPublicDownloads: Boolean = true,
    val useForegroundProgressNotification: Boolean = true,
    val unlockDataString: String = ""
)

object AllFlashOptionsHelper {
    fun shouldShowRollbackWarning(state: FlashOptionsState): Boolean =
        state.rollbackRelation == RollbackRelation.DOWNGRADE || state.flashMode == FlashMode.FLASH_ALL

    fun resolvedRootPartition(state: FlashOptionsState): String =
        if (state.activeSlot == "a" || state.activeSlot == "b") {
            "${state.rootTargetPartition.baseName}_${state.activeSlot}"
        } else {
            state.rootTargetPartition.baseName
        }

    fun selectedRootImageFile(state: FlashOptionsState): File? =
        state.rootImagePath?.takeIf { it.isNotBlank() }?.let(::File)

    fun toToolkitOptions(state: FlashOptionsState): FlashToolkitOptions =
        FlashToolkitOptions(
            flashMode = state.flashMode,
            rollbackRelation = state.rollbackRelation,
            allowBootloaderChangeOnRollback = state.allowBootloaderChangeOnRollback,
            skipMd5Check = state.skipMd5Check,
            rootAfterFlash = state.rootAfterFlash,
            rootTargetPartition = state.rootTargetPartition,
            rootImageFile = selectedRootImageFile(state),
            autoVisibleLogs = state.autoVisibleLogs,
            saveLogsToPublicDownloads = state.saveLogsToPublicDownloads,
            saveFirmwareToPublicDownloads = state.saveFirmwareToPublicDownloads,
            useForegroundProgressNotification = state.useForegroundProgressNotification
        )
}
