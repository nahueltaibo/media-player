package ca.taibo.mediaplayer

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.os.Build
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/** Whether the default network is free to use: false on mobile data and other metered networks. */
class UnmeteredWatcher(context: Context) {
    private val manager = context.getSystemService(ConnectivityManager::class.java)
    private val _unmetered = MutableStateFlow(current())
    val unmetered: StateFlow<Boolean> = _unmetered.asStateFlow()

    init {
        manager.registerDefaultNetworkCallback(object : ConnectivityManager.NetworkCallback() {
            override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) {
                _unmetered.value = free(caps)
            }

            override fun onLost(network: Network) {
                _unmetered.value = current()
            }
        })
    }

    // With no network at all there is nothing to hold back.
    private fun current() = manager.activeNetwork?.let(manager::getNetworkCapabilities)?.let(::free) ?: true

    private fun free(caps: NetworkCapabilities) = caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED) ||
        (Build.VERSION.SDK_INT >= 30 && caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_TEMPORARILY_NOT_METERED))
}
