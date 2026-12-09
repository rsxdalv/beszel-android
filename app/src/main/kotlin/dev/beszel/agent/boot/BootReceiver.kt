package dev.beszel.agent.boot

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import dev.beszel.agent.graph

/**
 * BOOT_COMPLETED / MY_PACKAGE_REPLACED. Restores ALWAYS_ON when the user had it running (and "start on boot" is on for
 * a reboot) and makes sure a SLEEPY schedule exists. Both are exempt from the Android 12+ "no foreground service from
 * the background" rule. Does its work synchronously (a few preference reads and one `startForegroundService`).
 */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val isBoot = when (intent.action) {
            Intent.ACTION_BOOT_COMPLETED -> true
            Intent.ACTION_MY_PACKAGE_REPLACED -> false
            else -> return
        }
        context.graph.controller.onBootOrUpdate(isBoot)
    }
}
