package dev.beszel.agent.service

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network

/**
 * Calls [onChange] when the default network changes (Wi-Fi <-> mobile, back online after an outage), so the agent can
 * drop its probably dead socket and reconnect at once instead of waiting for the ping timeout.
 *
 * The very first `onAvailable` that Android delivers right after registration only reports the network that already
 * existed; it is ignored when we were online at registration (otherwise every service start would kill its own first
 * connection attempt).
 */
class NetworkWatcher(context: Context, private val onChange: () -> Unit) {
    private val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
    private var registered = false
    private var initialPending = false

    private val callback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) {
            val skip = synchronized(this@NetworkWatcher) { initialPending.also { initialPending = false } }
            if (!skip) onChange()
        }
    }

    @Synchronized
    fun start() {
        if (registered) return
        initialPending = cm.activeNetwork != null
        cm.registerDefaultNetworkCallback(callback)
        registered = true
    }

    @Synchronized
    fun stop() {
        if (!registered) return
        registered = false
        try { cm.unregisterNetworkCallback(callback) } catch (_: IllegalArgumentException) { }
    }

    val isRegistered: Boolean @Synchronized get() = registered
}
