package com.rsync.app.ui.screens.vaults

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.CleaningServices
import androidx.compose.material.icons.rounded.Delete
import androidx.compose.material.icons.rounded.DeleteSweep
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import com.rsync.app.t
import com.rsync.app.ui.components.AppTextField
import com.rsync.app.ui.components.SectionHeader
import com.rsync.app.ui.theme.AppTheme
import com.rsync.shared.crypto.PassphrasePolicy

/** Inline recovery-key form shown under a locked vault when the user chooses key recovery. */
@Composable
internal fun VaultRecoveryForm(
    recoveryInput: String,
    onRecoveryInputChange: (String) -> Unit,
    recoverNewPass: String,
    onRecoverNewPassChange: (String) -> Unit,
    busy: Boolean,
    onSubmit: () -> Unit
) {
    Column(verticalArrangement = Arrangement.spacedBy(AppTheme.spacing.sm)) {
        AppTextField(
            value = recoveryInput,
            onValueChange = onRecoveryInputChange,
            label = t("recovery_key_input"),
            modifier = Modifier.fillMaxWidth()
        )
        AppTextField(
            value = recoverNewPass,
            onValueChange = onRecoverNewPassChange,
            label = t("new_passphrase"),
            modifier = Modifier.fillMaxWidth(),
            visualTransformation = PasswordVisualTransformation(),
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password)
        )
        Button(
            onClick = onSubmit,
            enabled = !busy && recoveryInput.isNotBlank() && recoverNewPass.isNotEmpty(),
            shape = MaterialTheme.shapes.small,
            modifier = Modifier.fillMaxWidth().height(44.dp)
        ) { Text(t("recover_with_key")) }
    }
}

/**
 * Expandable policy, cleanup, key-management, and destructive-action section inside [VaultCard].
 */
@Composable
internal fun VaultCardAdvancedSection(
    retention: String,
    onRetentionChange: (String) -> Unit,
    maxVersions: String,
    onMaxVersionsChange: (String) -> Unit,
    oldPass: String,
    onOldPassChange: (String) -> Unit,
    newPass: String,
    onNewPassChange: (String) -> Unit,
    hasRecoveryEnvelope: Boolean,
    showTrashStepUpRetry: Boolean,
    busy: Boolean,
    onSavePolicy: () -> Unit,
    onEstimatePurge: () -> Unit,
    onRequestPurgeHistory: () -> Unit,
    onRequestEmptyTrash: () -> Unit,
    onRetryEmptyTrash: () -> Unit,
    onEnrollRecoveryKey: () -> Unit,
    onChangePassphrase: () -> Unit,
    onRequestDeleteVault: () -> Unit
) {
    Column(
        modifier = Modifier.padding(top = AppTheme.spacing.sm),
        verticalArrangement = Arrangement.spacedBy(AppTheme.spacing.md)
    ) {
        Row(
            horizontalArrangement = Arrangement.spacedBy(AppTheme.spacing.sm),
            verticalAlignment = Alignment.CenterVertically
        ) {
            AppTextField(
                value = retention,
                onValueChange = { onRetentionChange(it.filter { c -> c.isDigit() }) },
                label = t("retention_days"),
                modifier = Modifier.weight(1f),
                keyboardOptions = KeyboardOptions(
                    keyboardType = KeyboardType.Number,
                    imeAction = ImeAction.Next
                )
            )
            AppTextField(
                value = maxVersions,
                onValueChange = { onMaxVersionsChange(it.filter { c -> c.isDigit() }) },
                label = t("max_versions"),
                modifier = Modifier.weight(1f),
                keyboardOptions = KeyboardOptions(
                    keyboardType = KeyboardType.Number,
                    imeAction = ImeAction.Done
                )
            )
            FilledTonalButton(
                onClick = onSavePolicy,
                enabled = !busy,
                shape = MaterialTheme.shapes.small,
                modifier = Modifier.height(48.dp)
            ) {
                Text(t("save_policy"), style = MaterialTheme.typography.labelMedium)
            }
        }
        Row(horizontalArrangement = Arrangement.spacedBy(AppTheme.spacing.sm)) {
            OutlinedButton(
                onClick = onEstimatePurge,
                enabled = !busy,
                shape = MaterialTheme.shapes.small,
                modifier = Modifier.height(40.dp)
            ) {
                Icon(Icons.Rounded.CleaningServices, contentDescription = null, modifier = Modifier.size(15.dp))
                Spacer(Modifier.width(AppTheme.spacing.xs))
                Text(t("estimate_purge"), style = MaterialTheme.typography.labelMedium)
            }
            OutlinedButton(
                onClick = onRequestPurgeHistory,
                enabled = !busy,
                shape = MaterialTheme.shapes.small,
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.error.copy(alpha = 0.5f)),
                colors = ButtonDefaults.outlinedButtonColors(
                    contentColor = MaterialTheme.colorScheme.error
                ),
                modifier = Modifier.height(40.dp)
            ) {
                Icon(Icons.Rounded.DeleteSweep, contentDescription = null, modifier = Modifier.size(15.dp))
                Spacer(Modifier.width(AppTheme.spacing.xs))
                Text(t("purge_history"), style = MaterialTheme.typography.labelMedium)
            }
        }
        // Emptying the trash is irreversible: always confirm
        // (this used to fire deleted_only purge on a bare tap).
        TextButton(
            onClick = onRequestEmptyTrash,
            enabled = !busy,
            colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.error)
        ) {
            Icon(Icons.Rounded.DeleteSweep, contentDescription = null, modifier = Modifier.size(15.dp))
            Spacer(Modifier.width(AppTheme.spacing.xs))
            Text(t("purge_deleted_only"), style = MaterialTheme.typography.labelMedium)
        }
        if (showTrashStepUpRetry) {
            Text(
                t("err_step_up_required"),
                style = MaterialTheme.typography.bodySmall,
                color = AppTheme.colors.warn
            )
            TextButton(
                onClick = onRetryEmptyTrash,
                enabled = !busy
            ) {
                Text(t("trash_step_up_retry"), style = MaterialTheme.typography.labelMedium)
            }
        }
        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
        SectionHeader(title = t("key_section"))
        Text(
            if (hasRecoveryEnvelope) t("has_recovery") else t("no_recovery"),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        FilledTonalButton(
            onClick = onEnrollRecoveryKey,
            enabled = !busy,
            shape = MaterialTheme.shapes.small,
            modifier = Modifier.height(40.dp)
        ) { Text(t("enroll_recovery"), style = MaterialTheme.typography.labelMedium) }
        AppTextField(
            value = oldPass,
            onValueChange = onOldPassChange,
            label = t("old_passphrase"),
            modifier = Modifier.fillMaxWidth(),
            visualTransformation = PasswordVisualTransformation(),
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password)
        )
        AppTextField(
            value = newPass,
            onValueChange = onNewPassChange,
            label = t("new_passphrase"),
            modifier = Modifier.fillMaxWidth(),
            visualTransformation = PasswordVisualTransformation(),
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password)
        )
        if (newPass.isNotEmpty() && !PassphrasePolicy.assess(newPass).acceptableForNew) {
            Text(
                t("passphrase_weak_hint"),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.error
            )
        }
        FilledTonalButton(
            onClick = onChangePassphrase,
            enabled = !busy && oldPass.isNotEmpty() && newPass.isNotEmpty(),
            shape = MaterialTheme.shapes.small,
            modifier = Modifier.height(40.dp)
        ) { Text(t("change_passphrase"), style = MaterialTheme.typography.labelMedium) }
        TextButton(
            onClick = onRequestDeleteVault,
            enabled = !busy,
            colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.error)
        ) {
            Icon(Icons.Rounded.Delete, contentDescription = null, modifier = Modifier.size(16.dp))
            Spacer(Modifier.width(AppTheme.spacing.xs))
            Text(t("delete_space"), style = MaterialTheme.typography.labelMedium)
        }
    }
}
