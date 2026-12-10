package com.legiony70.flasher

import java.io.File

data class FlashOptionsState(
    val firmwareLabel: String = "None loaded",
    val flashMode: FlashMode = FlashMode.FLASH_ALL,
    val rollbackRelation: RollbackRelation = RollbackRelation.EQUAL,
    val allowBootloaderChangeOnRollback: Boolean = false,
    val skipMd5Check: Boolean = false,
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

        if (state.activeSlot == "a" || state.activeSlot == "b") {
        } else {
        }


    fun toToolkitOptions(state: FlashOptionsState): FlashToolkitOptions =
        FlashToolkitOptions(
            flashMode = state.flashMode,
            rollbackRelation = state.rollbackRelation,
            allowBootloaderChangeOnRollback = state.allowBootloaderChangeOnRollback,
            skipMd5Check = state.skipMd5Check,
            autoVisibleLogs = state.autoVisibleLogs,
            saveLogsToPublicDownloads = state.saveLogsToPublicDownloads,
            saveFirmwareToPublicDownloads = state.saveFirmwareToPublicDownloads,
            useForegroundProgressNotification = state.useForegroundProgressNotification
        )
}
