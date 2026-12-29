package org.lineageos.pcfiles.shares

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import org.lineageos.pcfiles.services

/**
 * At login (the user's storage is unlocked): reconnects the shares marked to connect by themselves, and shares the
 * folders on the network again when sharing was left on.
 */
class ShareBootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        context.services.shares.connectAutomatic()
        context.services.server.onBoot()
    }
}
