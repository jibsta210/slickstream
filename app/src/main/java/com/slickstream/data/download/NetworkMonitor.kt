package com.slickstream.data.download

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.util.Log
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Whether the device has a network at all. Deliberately not NET_CAPABILITY_VALIDATED: networks that
 * block Google's connectivity check never validate, and downloads there would wait forever.
 */
@Singleton
class NetworkMonitor @Inject constructor(
    @ApplicationContext private val context: Context,
) {
    /** Registered on first use, which is always a download worker, never the main thread. */
    private val online: MutableStateFlow<Boolean> by lazy {
        val state = MutableStateFlow(true)
        try {
            val manager = context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
            state.value = manager.activeNetwork
                ?.let { manager.getNetworkCapabilities(it) }
                ?.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) == true
            manager.registerDefaultNetworkCallback(object : ConnectivityManager.NetworkCallback() {
                override fun onCapabilitiesChanged(network: Network, capabilities: NetworkCapabilities) {
                    state.value = capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                }

                override fun onLost(network: Network) {
                    state.value = false
                }
            })
        } catch (t: Throwable) {
            // Without a working callback "offline" could never clear, so assume online.
            Log.w("NetworkMonitor", "network callback unavailable", t)
            state.value = true
        }
        state
    }

    fun isOnline(): Boolean = online.value

    suspend fun awaitOnline() {
        online.first { it }
    }
}
