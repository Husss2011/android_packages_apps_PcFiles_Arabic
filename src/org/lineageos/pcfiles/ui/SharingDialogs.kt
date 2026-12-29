package org.lineageos.pcfiles.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.Lan
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.lineageos.pcfiles.FilesDialog
import org.lineageos.pcfiles.FilesViewModel
import org.lineageos.pcfiles.R
import org.lineageos.pcfiles.core.LanNetworks
import org.lineageos.pcfiles.core.Paths
import org.lineageos.pcfiles.core.ServerAccounts
import org.lineageos.pcfiles.core.ServerFailure
import org.lineageos.pcfiles.core.ServerNames
import org.lineageos.pcfiles.core.ServerPaths
import org.lineageos.pcfiles.core.ServerShare
import org.lineageos.pcfiles.core.ServerShareProblem
import org.lineageos.pcfiles.core.ServerShareRules
import org.lineageos.pcfiles.core.ServerStatus
import org.lineageos.pcfiles.core.StorageRoots
import org.lineageos.pcfiles.server.ServerManager
import org.lineageos.pcui.scroll.desktopVerticalScroll

private val SERVER_FAILURES: Map<ServerFailure, Int> = mapOf(
    ServerFailure.BAD_PATH to R.string.sharing_failed_path,
    ServerFailure.NAME_TAKEN to R.string.name_exists,
    ServerFailure.TOO_MANY to R.string.sharing_failed_too_many,
    ServerFailure.NO_SHARES to R.string.sharing_nothing,
    ServerFailure.NO_ACCOUNT to R.string.sharing_problem_no_account,
    ServerFailure.UNSUPPORTED to R.string.sharing_unsupported,
    ServerFailure.DENIED to R.string.sharing_failed_denied,
    ServerFailure.FAILED to R.string.sharing_failed_generic,
)

private val SHARE_PROBLEMS: Map<ServerShareProblem, Int> = mapOf(
    ServerShareProblem.NO_NAME to R.string.share_problem_no_name,
    ServerShareProblem.BAD_NAME to R.string.sharing_problem_bad_name,
    ServerShareProblem.NAME_TAKEN to R.string.name_exists,
    ServerShareProblem.NO_ACCOUNT to R.string.sharing_problem_no_account,
)

/** The user name the account form starts with when there is no account yet. */
private const val DEFAULT_ACCOUNT = "pc"

/** The Sharing page: the switch, what the server is doing, the computer's name, the account and the shared folders. */
@Composable
fun SharingDialog(vm: FilesViewModel) {
    val server = vm.services.server
    val isEnabled by server.isEnabled.collectAsState()
    val status by server.status.collectAsState()
    val computerName by server.computerName.collectAsState()
    var name by remember { mutableStateOf(computerName) }
    LaunchedEffect(Unit) { withContext(Dispatchers.IO) { server.refresh() } }
    fun close() {
        val typed = name.trim().uppercase()
        if (typed != computerName && ServerNames.isValid(typed)) server.setComputerName(typed)
        vm.dialog = null
    }
    DialogFrame(
        icon = Icons.Filled.Lan,
        onDismissRequest = ::close,
        title = { Text(stringResource(R.string.dialog_sharing)) },
        text = {
            Column(Modifier.heightIn(max = 560.dp).desktopVerticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Row(Modifier.fillMaxWidth().clickable { server.setEnabled(!isEnabled) }, verticalAlignment = Alignment.CenterVertically) {
                    Text(stringResource(R.string.sharing_switch), Modifier.weight(1f), style = MaterialTheme.typography.bodyLarge)
                    Switch(checked = isEnabled, onCheckedChange = server::setEnabled)
                }
                SharingStateLine(server, isEnabled, status)
                Field(
                    R.string.sharing_computer_name, name,
                    hint = stringResource(if (ServerNames.isValid(name.trim())) R.string.sharing_computer_name_hint else R.string.sharing_problem_bad_computer_name),
                ) { name = it }
                SharingAddress(server, name.trim().uppercase())
                SectionTitle(R.string.sharing_account)
                AccountForm(server, status)
                SectionTitle(R.string.sharing_folders)
                if (status.shares.isEmpty()) Text(stringResource(R.string.sharing_empty), style = MaterialTheme.typography.bodyMedium)
                status.shares.forEach { share -> ServerShareRow(vm, share) }
            }
        },
        confirmButton = { TextButton(onClick = ::close) { Text(stringResource(R.string.action_done)) } },
    )
}

/** What the server does now, in one line. */
@Composable
private fun SharingStateLine(server: ServerManager, isEnabled: Boolean, status: ServerStatus) {
    val networks by server.networks.collectAsState()
    val failure by server.failure.collectAsState()
    val isPublic = LanNetworks.isOnlyPublic(networks)
    val text = when {
        !status.isSupported -> stringResource(R.string.sharing_unsupported)
        !isEnabled -> stringResource(R.string.sharing_off)
        isPublic -> stringResource(R.string.sharing_public_warning)
        status.isServing -> pluralStringResource(R.plurals.sharing_on, status.shares.size, status.shares.size)
        status.shares.isEmpty() -> stringResource(R.string.sharing_nothing)
        failure != null -> stringResource(SERVER_FAILURES.getValue(failure ?: ServerFailure.FAILED))
        else -> stringResource(R.string.sharing_waiting)
    }
    val isWarning = !status.isSupported || (isEnabled && (isPublic || failure != null))
    Text(
        text,
        style = MaterialTheme.typography.bodyMedium,
        color = if (isWarning) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
    )
}

/** "On the other device, open \\NAME or \\192.168.1.5": the addresses of the private networks. */
@Composable
private fun SharingAddress(server: ServerManager, name: String) {
    val networks by server.networks.collectAsState()
    val addresses = listOf(name.takeIf(ServerNames::isValid)) + LanNetworks.privateOf(networks).map { it.ipv4 }
    val text = addresses.filterNotNull().distinct().joinToString(stringResource(R.string.sharing_address_or)) { "\\\\$it" }
    if (text.isEmpty()) return
    Text(stringResource(R.string.sharing_address, text), style = MaterialTheme.typography.bodySmall)
}

@Composable
private fun SectionTitle(text: Int) {
    Text(
        stringResource(text),
        style = MaterialTheme.typography.titleSmall,
        fontWeight = FontWeight.SemiBold,
        modifier = Modifier.padding(top = 8.dp),
    )
}

/** The account of the folders with a password: one user name and password for all of them. */
@Composable
private fun AccountForm(server: ServerManager, status: ServerStatus) {
    val scope = rememberCoroutineScope()
    var user by remember(status.account) { mutableStateOf(status.account.ifEmpty { DEFAULT_ACCOUNT }) }
    var password by remember { mutableStateOf("") }
    var message by remember { mutableStateOf<Int?>(null) }
    val hasAccount = status.account.isNotEmpty()
    Field(R.string.sharing_user, user) { user = it }
    Field(
        R.string.share_password, password, KeyboardType.Password, isSecret = true,
        hint = stringResource(R.string.sharing_password_saved).takeIf { hasAccount },
    ) { password = it }
    TextButton(
        onClick = {
            val problem = accountProblem(user.trim(), password)
            message = problem
            if (problem != null) return@TextButton
            scope.launch {
                val failure = withContext(Dispatchers.IO) { server.setAccount(user.trim(), password) }
                message = failure?.let(SERVER_FAILURES::getValue) ?: R.string.sharing_account_saved
                if (failure == null) password = ""
            }
        },
    ) { Text(stringResource(R.string.action_save_account)) }
    message?.let { Text(stringResource(it), style = MaterialTheme.typography.bodySmall) }
}

/** The text for a user name or password that cannot be saved, or null. */
private fun accountProblem(user: String, password: String): Int? = listOf(
    !ServerAccounts.isValidName(user) to R.string.sharing_problem_bad_user,
    !ServerAccounts.isValidPassword(password) to R.string.sharing_problem_no_password,
).firstOrNull { it.first }?.second

/** A shared folder: its name, where it is, who may open it; edit and stop sharing. */
@Composable
private fun ServerShareRow(vm: FilesViewModel, share: ServerShare) {
    val scope = rememberCoroutineScope()
    val root = StorageRoots.primary(vm.roots)?.path
    val folder = root?.let { ServerPaths.absoluteOf(share, it) }.orEmpty()
    val access = stringResource(
        when {
            share.isGuest -> R.string.sharing_access_guest_short
            share.isReadOnly -> R.string.sharing_access_password_read_only
            else -> R.string.sharing_access_password_read_write
        },
    )
    Row(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(10.dp)).padding(start = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            Text(share.name, style = MaterialTheme.typography.bodyLarge, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(
                "$folder. $access",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
        }
        IconButton(onClick = { vm.dialog = FilesDialog.ShareFolder(folder, share) }, enabled = folder.isNotEmpty()) {
            Icon(Icons.Filled.Edit, contentDescription = stringResource(R.string.action_sharing_options), modifier = Modifier.size(18.dp))
        }
        IconButton(onClick = { scope.launch(Dispatchers.IO) { vm.services.server.removeShare(share.name) } }) {
            Icon(Icons.Filled.Delete, contentDescription = stringResource(R.string.action_stop_sharing), modifier = Modifier.size(18.dp))
        }
    }
}

/** Share a folder on the network, or change how it is shared: its name, who may open it, read only. */
@Composable
fun ShareFolderDialog(vm: FilesViewModel, dialog: FilesDialog.ShareFolder) {
    val server = vm.services.server
    val status by server.status.collectAsState()
    val existing = dialog.existing
    val scope = rememberCoroutineScope()
    val relative = StorageRoots.primary(vm.roots)?.path?.let { ServerPaths.relativeOf(dialog.path, it) }
    var name by remember(dialog) {
        mutableStateOf(existing?.name ?: ServerShareRules.suggestName(Paths.name(dialog.path), status.shares))
    }
    var isGuest by remember(dialog) { mutableStateOf(existing?.isGuest ?: false) }
    var isReadOnly by remember(dialog) { mutableStateOf(existing?.isReadOnly ?: true) }
    var user by remember(dialog) { mutableStateOf(DEFAULT_ACCOUNT) }
    var password by remember(dialog) { mutableStateOf("") }
    var isChecked by remember(dialog) { mutableStateOf(false) }
    var failure by remember(dialog) { mutableStateOf<Int?>(null) }
    var isWorking by remember(dialog) { mutableStateOf(false) }
    val needsAccount = !isGuest && status.account.isEmpty()
    val share = ServerShare(name.trim(), relative.orEmpty(), isReadOnly = isReadOnly || isGuest, isGuest = isGuest)
    val problem = ServerShareRules.check(share, status.shares, existing?.name, hasAccount = true)?.let(SHARE_PROBLEMS::getValue)
        ?: accountProblem(user.trim(), password).takeIf { needsAccount }
        ?: R.string.sharing_failed_path.takeIf { relative == null }
    fun save() {
        isChecked = true
        if (problem != null || isWorking) return
        isWorking = true
        scope.launch {
            val result = withContext(Dispatchers.IO) {
                val accountFailure = if (needsAccount) server.setAccount(user.trim(), password) else null
                accountFailure ?: server.saveShare(share, existing?.name)
            }
            isWorking = false
            failure = result?.let(SERVER_FAILURES::getValue)
            if (result != null) return@launch
            // Sharing a folder is asking for the server: the switch turns on with it.
            if (!server.isEnabled.value) server.setEnabled(true)
            vm.dialog = null
        }
    }
    fun stopSharing() {
        val current = existing ?: return
        scope.launch {
            val result = withContext(Dispatchers.IO) { server.removeShare(current.name) }
            failure = result?.let(SERVER_FAILURES::getValue)
            if (result == null) vm.dialog = null
        }
    }
    DialogFrame(
        icon = Icons.Filled.Lan,
        onDismissRequest = { vm.dialog = null },
        title = { Text(stringResource(R.string.dialog_share_folder)) },
        text = {
            Column(Modifier.heightIn(max = 520.dp).desktopVerticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(dialog.path, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                Field(R.string.sharing_share_name, name) { name = it }
                SectionTitle(R.string.sharing_access)
                RadioRow(R.string.sharing_access_password, !isGuest) { isGuest = false }
                RadioRow(R.string.sharing_access_guest, isGuest) { isGuest = true }
                if (!isGuest) CheckRow(R.string.sharing_read_only, isReadOnly) { isReadOnly = it }
                if (needsAccount) {
                    Text(stringResource(R.string.sharing_account_needed), style = MaterialTheme.typography.bodyMedium)
                    Field(R.string.sharing_user, user) { user = it }
                    Field(R.string.share_password, password, KeyboardType.Password, isSecret = true) { password = it }
                }
                if (isEnabledHint(server, existing)) Text(stringResource(R.string.sharing_turns_on), style = MaterialTheme.typography.bodySmall)
                (failure ?: problem.takeIf { isChecked })?.let { Text(stringResource(it), color = MaterialTheme.colorScheme.error) }
            }
        },
        confirmButton = {
            Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                if (existing != null) TextButton(onClick = ::stopSharing) { Text(stringResource(R.string.action_stop_sharing)) }
                TextButton(onClick = { vm.dialog = null }) { Text(stringResource(R.string.action_cancel)) }
                TextButton(onClick = ::save, enabled = !isWorking) {
                    Text(stringResource(if (existing == null) R.string.action_share_folder else R.string.action_save))
                }
            }
        },
    )
}

/** A new share while the switch is off says that sharing turns on. */
@Composable
private fun isEnabledHint(server: ServerManager, existing: ServerShare?): Boolean {
    val isEnabled by server.isEnabled.collectAsState()
    return !isEnabled && existing == null
}

@Composable
private fun RadioRow(label: Int, selected: Boolean, onSelect: () -> Unit) {
    Row(Modifier.fillMaxWidth().clickable(onClick = onSelect), verticalAlignment = Alignment.CenterVertically) {
        RadioButton(selected = selected, onClick = onSelect)
        Text(stringResource(label))
    }
}
