package org.lineageos.pcfiles.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.EnhancedEncryption
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import org.lineageos.pcfiles.FilesDialog
import org.lineageos.pcfiles.FilesViewModel
import org.lineageos.pcfiles.R
import org.lineageos.pcfiles.core.NameProblem
import org.lineageos.pcfiles.core.Paths
import org.lineageos.pcfiles.core.VaultPasswordProblem
import org.lineageos.pcfiles.core.VaultRules

private val PASSWORD_PROBLEMS: Map<VaultPasswordProblem, Int> = mapOf(
    VaultPasswordProblem.TOO_SHORT to R.string.vault_password_short,
    VaultPasswordProblem.MISMATCH to R.string.vault_password_mismatch,
)

/** A new vault: its folder's name, the password and the password again. */
@Composable
internal fun NewVaultDialog(vm: FilesViewModel, dialog: FilesDialog.NewVault) {
    var name by remember { mutableStateOf(dialog.suggested) }
    var password by remember { mutableStateOf("") }
    var confirm by remember { mutableStateOf("") }
    val focus = remember { FocusRequester() }
    val nameProblem = vm.checkName(dialog.dir, name)
    val passwordProblem = VaultRules.checkPassword(password, confirm)
    val canCreate = nameProblem == null && passwordProblem == null && !vm.isVaultWorking
    val create = { if (canCreate) vm.createVault(dialog.dir, name, password) }
    LaunchedEffect(Unit) { focus.requestFocus() }
    DialogFrame(
        icon = Icons.Filled.EnhancedEncryption,
        onDismissRequest = { vm.dialog = null },
        title = { Text(stringResource(R.string.dialog_new_vault)) },
        text = {
            // AlertDialog squeezes its text slot when the content is taller than the window: without the scroll the
            // last field lost height and its dots were cut off. Scrolling keeps every field at full height.
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(stringResource(R.string.dialog_new_vault_text))
                OutlinedTextField(
                    value = name,
                    onValueChange = { name = it },
                    label = { Text(stringResource(R.string.vault_name)) },
                    singleLine = true,
                    isError = nameProblem != null && nameProblem != NameProblem.EMPTY,
                    supportingText = NAME_PROBLEMS[nameProblem]?.let { id -> { Text(stringResource(id)) } },
                    modifier = Modifier.fillMaxWidth().focusRequester(focus),
                )
                PasswordField(R.string.vault_password, password, null, ImeAction.Next, {}) { password = it }
                PasswordField(
                    R.string.vault_password_again,
                    confirm,
                    PASSWORD_PROBLEMS[passwordProblem].takeIf { confirm.isNotEmpty() || password.isNotEmpty() },
                    ImeAction.Done,
                    create,
                ) { confirm = it }
            }
        },
        confirmButton = { TextButton(onClick = create, enabled = canCreate) { Text(stringResource(R.string.action_create)) } },
        dismissButton = { TextButton(onClick = { vm.dialog = null }) { Text(stringResource(R.string.action_cancel)) } },
    )
}

/** The password of a locked vault; a wrong one asks again with the error under the field. */
@Composable
internal fun UnlockVaultDialog(vm: FilesViewModel, dialog: FilesDialog.UnlockVault) {
    var password by remember(dialog) { mutableStateOf("") }
    val focus = remember { FocusRequester() }
    val canUnlock = password.isNotEmpty() && !vm.isVaultWorking
    val unlock = { if (canUnlock) vm.unlockVault(dialog.path, password, dialog.inNewTab) }
    LaunchedEffect(dialog) { focus.requestFocus() }
    DialogFrame(
        icon = Icons.Filled.Lock,
        onDismissRequest = { vm.dialog = null },
        title = { Text(stringResource(R.string.dialog_unlock_vault, Paths.name(dialog.path))) },
        text = {
            PasswordField(
                R.string.vault_password,
                password,
                R.string.vault_password_wrong.takeIf { dialog.isWrongPassword },
                ImeAction.Done,
                unlock,
                Modifier.focusRequester(focus),
            ) { password = it }
        },
        confirmButton = { TextButton(onClick = unlock, enabled = canUnlock) { Text(stringResource(R.string.action_unlock)) } },
        dismissButton = { TextButton(onClick = { vm.dialog = null }) { Text(stringResource(R.string.action_cancel)) } },
    )
}

@Composable
private fun PasswordField(
    label: Int,
    value: String,
    error: Int?,
    imeAction: ImeAction,
    onDone: () -> Unit,
    modifier: Modifier = Modifier,
    onChange: (String) -> Unit,
) {
    OutlinedTextField(
        value = value,
        onValueChange = onChange,
        label = { Text(stringResource(label)) },
        singleLine = true,
        isError = error != null,
        supportingText = error?.let { id -> { Text(stringResource(id)) } },
        visualTransformation = PasswordVisualTransformation(),
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password, imeAction = imeAction),
        keyboardActions = KeyboardActions(onDone = { onDone() }),
        modifier = modifier.fillMaxWidth(),
    )
}
