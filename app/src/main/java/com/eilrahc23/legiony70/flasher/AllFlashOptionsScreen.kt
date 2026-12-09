package com.eilrahc23.legiony70.flasher

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.FilterChip
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import java.io.File

@Composable
fun AllFlashOptionsScreen(
state: LegionFlasherUiState,
onSelectFlashMode: (FlashMode) -> Unit,
onSelectRollbackRelation: (RollbackRelation) -> Unit,
onToggleAllowBootloaderChange: (Boolean) -> Unit,
onToggleSkipMd5: (Boolean) -> Unit,
onToggleRootAfterFlash: (Boolean) -> Unit,
onSelectRootPartition: (RootTargetPartition) -> Unit,
onPickRootImageClick: () -> Unit,
onToggleAutoVisibleLogs: (Boolean) -> Unit,
onToggleSaveLogsPublic: (Boolean) -> Unit,
onToggleSaveFirmwarePublic: (Boolean) -> Unit,
onToggleForegroundNotif: (Boolean) -> Unit,
onUnlockDataChange: (String) -> Unit,
onCopyUnlockStringOnly: () -> Unit,
onCancelZipClick: () -> Unit,
onStartFlashClick: () -> Unit,
modifier: Modifier = Modifier
) {
val busy = state.isFlashing || state.isExtractingZip

Column(
    modifier = modifier
        .fillMaxSize()
        .verticalScroll(rememberScrollState())
        .padding(12.dp),
    verticalArrangement = Arrangement.spacedBy(10.dp)
) {
    Text(
        text = "Legion Y70 (2026) Flash Options (${state.firmwareLabel})",
        style = MaterialTheme.typography.titleMedium,
        fontWeight = FontWeight.Bold
    )

    Text("Flash Mode", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Bold)
    FlashMode.entries.forEach { mode ->
        FilterChip(
            selected = state.flashMode == mode,
            onClick = { onSelectFlashMode(mode) },
            enabled = !busy,
            label = { Text(mode.label) },
            modifier = Modifier.fillMaxWidth()
        )
    }

    Text("Build Relation (Log Tag)", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Bold)
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        RollbackRelation.entries.forEach { rel ->
            FilterChip(
                selected = state.rollbackRelation == rel,
                onClick = { onSelectRollbackRelation(rel) },
                enabled = !busy,
                label = { Text(rel.tag) }
            )
        }
    }

    if (state.rollbackRelation == RollbackRelation.DOWNGRADE || state.flashMode == FlashMode.FLASH_ALL) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .background(Color(0xFF3A2400), RoundedCornerShape(8.dp))
                .border(1.dp, Color(0xFFFFB300), RoundedCornerShape(8.dp))
                .padding(10.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            Text(
                text = "Rollback & Bootloader Warning",
                color = Color(0xFFFFD54F),
                fontWeight = FontWeight.Bold
            )
            Text(
                text = LegionFlashPlanner.ROLLBACK_BOOTLOADER_WARNING,
                color = Color(0xFFFFECB3),
                style = MaterialTheme.typography.bodySmall
            )
            Row(verticalAlignment = Alignment.CenterVertically) {
                Checkbox(
                    checked = state.allowBootloaderChangeOnRollback,
                    onCheckedChange = onToggleAllowBootloaderChange,
                    enabled = !busy
                )
                Text(
                    text = "Allow bootloader/gpt change on rollback if explicitly intended",
                    color = Color(0xFFFFECB3),
                    style = MaterialTheme.typography.bodySmall
                )
            }
        }
    }

    OptionSwitchRow(
        title = "Skip MD5 Check (Repeat Flash)",
        subtitle = "Laktawan ang MD5 scan kung 2nd time na ipa-flash ang verified package",
        checked = state.skipMd5Check,
        enabled = !busy,
        onCheckedChange = onToggleSkipMd5
    )

    OptionSwitchRow(
        title = "Root after Flash (init_boot / boot)",
        subtitle = "Flash patched image on active slot (${state.activeSlot}) after main flash",
        checked = state.rootAfterFlash,
        enabled = !busy,
        onCheckedChange = onToggleRootAfterFlash
    )

    if (state.rootAfterFlash) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .border(1.dp, MaterialTheme.colorScheme.outlineVariant, RoundedCornerShape(8.dp))
                .padding(10.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                RootTargetPartition.entries.forEach { target ->
                    FilterChip(
                        selected = state.rootTargetPartition == target,
                        onClick = { onSelectRootPartition(target) },
                        enabled = !busy,
                        label = { Text("${target.baseName}_${state.activeSlot}") }
                    )
                }
            }
            OutlinedButton(
                onClick = onPickRootImageClick,
                enabled = !busy,
                modifier = Modifier.fillMaxWidth()
            ) {
                val label = state.rootImagePath?.let { File(it).name } ?: "Pick Patched init_boot.img / boot.img"
                Text(label)
            }
        }
    }

    OptionSwitchRow(
        title = "Save Logs to Download/LegionY70_Logs",
        subtitle = "Store session logs in public Downloads folder",
        checked = state.saveLogsToPublicDownloads,
        enabled = !busy,
        onCheckedChange = onToggleSaveLogsPublic
    )
    OptionSwitchRow(
        title = "Save Firmware Downloads to Public Storage",
        subtitle = "Store downloaded firmware packages in public Downloads",
        checked = state.saveFirmwareToPublicDownloads,
        enabled = !busy,
        onCheckedChange = onToggleSaveFirmwarePublic
    )
    OptionSwitchRow(
        title = "Auto-Visible Flashing Logs",
        subtitle = "Automatically show live log panel when flashing or logging",
        checked = state.autoVisibleLogs,
        enabled = !busy,
        onCheckedChange = onToggleAutoVisibleLogs
    )
    OptionSwitchRow(
        title = "Foreground Service Progress Notification",
        subtitle = "Show ongoing progress notification during long flash/extract tasks",
        checked = state.useForegroundProgressNotification,
        enabled = !busy,
        onCheckedChange = onToggleForegroundNotif
    )

    OutlinedTextField(
        value = state.unlockDataString,
        onValueChange = onUnlockDataChange,
        enabled = !busy,
        label = { Text("Unlock Data String (Plain String Only)") },
        modifier = Modifier.fillMaxWidth(),
        singleLine = true
    )
    OutlinedButton(
        onClick = onCopyUnlockStringOnly,
        enabled = !busy && state.unlockDataString.isNotBlank(),
        modifier = Modifier.fillMaxWidth()
    ) {
        Text("Copy Unlock Data (String Only)")
    }

    if (state.isExtractingZip) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .border(1.dp, MaterialTheme.colorScheme.outlineVariant, RoundedCornerShape(8.dp))
                .padding(10.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            Text("Extracting ZIP: ${state.zipProgressPercent}% — ${state.zipCurrentEntry}")
            LinearProgressIndicator(
                progress = { state.zipProgressPercent / 100f },
                modifier = Modifier.fillMaxWidth()
            )
            OutlinedButton(onClick = onCancelZipClick, modifier = Modifier.fillMaxWidth()) {
                Text("Cancel ZIP Extraction")
            }
        }
    }

    if (state.isFlashing && state.progressTotal > 0) {
        Text("Flashing ${state.progressCurrent}/${state.progressTotal}: ${state.progressLabel}")
        LinearProgressIndicator(
            progress = { state.progressCurrent.toFloat() / state.progressTotal.toFloat() },
            modifier = Modifier.fillMaxWidth()
        )
    }

    Button(
        onClick = onStartFlashClick,
        enabled = !busy,
        modifier = Modifier.fillMaxWidth()
    ) {
        Text(if (state.isFlashing) "Flashing..." else "Start Flash")
    }

    if (state.showLogsPanel) {
        LazyColumn(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = 140.dp, max = 260.dp)
                .background(Color(0xFF101318), RoundedCornerShape(8.dp))
                .padding(8.dp),
            verticalArrangement = Arrangement.spacedBy(2.dp)
        ) {
            items(state.logs) { line ->
                Text(
                    text = line,
                    color = Color(0xFFE6EDF3),
                    fontFamily = FontFamily.Monospace,
                    style = MaterialTheme.typography.bodySmall
                )
            }
        }
    }
}
}

@Composable
private fun OptionSwitchRow(
title: String,
subtitle: String,
checked: Boolean,
enabled: Boolean,
onCheckedChange: (Boolean) -> Unit
) {
Row(
    modifier = Modifier.fillMaxWidth(),
    horizontalArrangement = Arrangement.SpaceBetween,
    verticalAlignment = Alignment.CenterVertically
) {
    Column(modifier = Modifier.weight(1f).padding(end = 8.dp)) {
        Text(title, fontWeight = FontWeight.Medium)
        Text(subtitle, style = MaterialTheme.typography.bodySmall)
    }
    Switch(checked = checked, onCheckedChange = onCheckedChange, enabled = enabled)
}
}
