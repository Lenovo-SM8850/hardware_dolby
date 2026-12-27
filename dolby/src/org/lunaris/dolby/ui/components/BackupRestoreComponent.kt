/*
 * SPDX-License-Identifier: Apache-2.0
 */

@file:OptIn(androidx.compose.material3.ExperimentalMaterial3ExpressiveApi::class)

package org.lunaris.dolby.ui.components

import android.content.ActivityNotFoundException
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.SettingsBackupRestore
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import org.lunaris.dolby.R
import org.lunaris.dolby.utils.ToastHelper
import java.time.LocalDate

/** Opens the document pickers of the backup. */
class BackupRestoreActions(val backUp: () -> Unit, val restore: () -> Unit)

/**
 * The pickers and the confirmation before a restore. Belongs at the root of a screen: a list item
 * can be gone when the picker returns.
 */
@Composable
fun rememberBackupRestoreActions(
    onBackUp: (Uri) -> Unit,
    onRestore: (Uri) -> Unit
): BackupRestoreActions {
    val context = LocalContext.current
    var pickedBackup by rememberSaveable { mutableStateOf<Uri?>(null) }

    val backUpLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument("application/json")
    ) { uri -> uri?.let(onBackUp) }
    val restoreLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri -> pickedBackup = uri }

    pickedBackup?.let { uri ->
        ModernConfirmDialog(
            title = stringResource(R.string.dolby_restore_title),
            message = stringResource(R.string.dolby_restore_message),
            icon = Icons.Rounded.SettingsBackupRestore,
            isDestructive = true,
            onConfirm = {
                pickedBackup = null
                onRestore(uri)
            },
            onDismiss = { pickedBackup = null }
        )
    }

    return remember(context, backUpLauncher, restoreLauncher) {
        BackupRestoreActions(
            backUp = {
                try {
                    backUpLauncher.launch("dolby-settings-${LocalDate.now()}.json")
                } catch (e: ActivityNotFoundException) {
                    ToastHelper.showToast(context, context.getString(R.string.dolby_backup_failed))
                }
            },
            restore = {
                try {
                    // Not only JSON: some storage apps give the file another type.
                    restoreLauncher.launch(arrayOf("*/*"))
                } catch (e: ActivityNotFoundException) {
                    ToastHelper.showToast(context, context.getString(R.string.dolby_restore_failed))
                }
            }
        )
    }
}

@Composable
fun BackupRestoreCard(
    actions: BackupRestoreActions,
    enabled: Boolean,
    modifier: Modifier = Modifier
) {
    ModernSettingsCard(
        title = stringResource(R.string.dolby_backup_restore),
        subtitle = stringResource(R.string.dolby_backup_restore_summary),
        icon = Icons.Rounded.SettingsBackupRestore,
        modifier = modifier
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Button(
                onClick = actions.backUp,
                enabled = enabled,
                modifier = Modifier.weight(1f).heightIn(min = 48.dp),
                shapes = ButtonDefaults.shapes()
            ) {
                Text(
                    text = stringResource(R.string.dolby_backup),
                    style = MaterialTheme.typography.labelLargeEmphasized,
                    textAlign = TextAlign.Center
                )
            }
            FilledTonalButton(
                onClick = actions.restore,
                enabled = enabled,
                modifier = Modifier.weight(1f).heightIn(min = 48.dp),
                shapes = ButtonDefaults.shapes()
            ) {
                Text(
                    text = stringResource(R.string.dolby_restore),
                    style = MaterialTheme.typography.labelLargeEmphasized,
                    textAlign = TextAlign.Center
                )
            }
        }
    }
}
