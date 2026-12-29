package org.lineageos.pcfiles.server

import android.app.Application
import android.content.Context
import android.os.Build
import android.provider.Settings
import java.util.UUID
import kotlin.concurrent.thread
import kotlinx.coroutines.flow.MutableStateFlow
import org.lineageos.pcfiles.core.LanNetwork
import org.lineageos.pcfiles.core.ServerDaemon
import org.lineageos.pcfiles.core.ServerFailure
import org.lineageos.pcfiles.core.ServerNames
import org.lineageos.pcfiles.core.ServerShare
import org.lineageos.pcfiles.core.ServerStatus
import org.lineageos.pcfiles.shares.DaemonLink

/**
 * Sharing folders on the network (README, "Sharing folders"). pc-sharesd keeps the shares and the account (it is
 * root, the server's files are root's) and starts the kernel's SMB server; this app keeps the switch and the
 * computer's name, and [SharingService] runs the server while the switch is on and the PC is on a private network.
 * Off by default. Every call that talks to pc-sharesd blocks: run it off the main thread.
 */
class ServerManager(private val app: Application) {
    private val prefs = app.getSharedPreferences("server", Context.MODE_PRIVATE)

    val isEnabled = MutableStateFlow(prefs.getBoolean(KEY_ENABLED, false))
    val computerName = MutableStateFlow(prefs.getString(KEY_NAME, null)?.takeIf(ServerNames::isValid) ?: defaultName())
    val status = MutableStateFlow(ServerStatus())

    /** The local networks the PC is on, while [SharingService] runs. */
    val networks = MutableStateFlow<List<LanNetwork>>(emptyList())

    /** Why the server did not start the last time it was asked to; null when it did. */
    val failure = MutableStateFlow<ServerFailure?>(null)

    /** The same id every time, so Windows keeps one entry for this PC under Network. */
    val endpointId: String
        get() = prefs.getString(KEY_ENDPOINT, null) ?: UUID.randomUUID().toString().also {
            prefs.edit().putString(KEY_ENDPOINT, it).apply()
        }

    fun refresh(): ServerStatus {
        val answer = DaemonLink.ask(ServerDaemon.buildStatus())
        return (answer?.let { ServerDaemon.parseStatus(it.lines) } ?: ServerStatus()).also { status.value = it }
    }

    /** Adds or changes a share; [oldName] is the share being changed. */
    fun saveShare(share: ServerShare, oldName: String?): ServerFailure? = change(ServerDaemon.buildExport(share, oldName))

    fun removeShare(name: String): ServerFailure? = change(ServerDaemon.buildUnexport(name))

    fun setAccount(user: String, password: String): ServerFailure? = change(ServerDaemon.buildAccount(user, password))

    fun shareOf(relativePath: String): ServerShare? = status.value.shares.firstOrNull { it.path == relativePath }

    fun setEnabled(value: Boolean) {
        prefs.edit().putBoolean(KEY_ENABLED, value).apply()
        isEnabled.value = value
        if (value) return SharingService.start(app)
        SharingService.stop(app)
        // The service stops the server too; this covers a service that is not running.
        thread(isDaemon = true, name = "pcfiles-server-stop") { pause() }
    }

    fun setComputerName(name: String) {
        prefs.edit().putString(KEY_NAME, name).apply()
        computerName.value = name
        if (isEnabled.value) SharingService.start(app)
    }

    /** At login: the switch was left on. */
    fun onBoot() {
        if (isEnabled.value) SharingService.start(app)
    }

    /** Starts the server on these interfaces, or keeps it as it is when nothing changed. */
    fun serve(ifaces: List<String>): ServerFailure? {
        val result = ask(ServerDaemon.buildStart(computerName.value, ifaces))
        failure.value = result.takeUnless { it == ServerFailure.NO_SHARES }
        refresh()
        return result
    }

    fun pause() {
        ask(ServerDaemon.buildStop())
        refresh()
    }

    private fun change(request: String): ServerFailure? {
        val result = ask(request)
        refresh()
        // The service starts a server that had nothing to share, and the address of a new share is announced.
        if (result == null && isEnabled.value) SharingService.start(app)
        return result
    }

    private fun ask(request: String): ServerFailure? {
        val answer = DaemonLink.ask(request) ?: return ServerFailure.FAILED
        return ServerDaemon.parseResult(answer.result)
    }

    private fun defaultName(): String =
        ServerNames.fromDeviceName(Settings.Global.getString(app.contentResolver, Settings.Global.DEVICE_NAME) ?: Build.MODEL)

    private companion object {
        const val KEY_ENABLED = "enabled"
        const val KEY_NAME = "computer_name"
        const val KEY_ENDPOINT = "endpoint"
    }
}
