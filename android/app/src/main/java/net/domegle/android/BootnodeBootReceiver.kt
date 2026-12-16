package net.domegle.android

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import androidx.core.content.ContextCompat
import net.domegle.android.core.Config

class BootnodeBootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        if (intent?.action != Intent.ACTION_BOOT_COMPLETED) return
        if (!Config(context).bootnodeEnabled) return
        ContextCompat.startForegroundService(context, Intent(context, BootnodeService::class.java))
    }
}
