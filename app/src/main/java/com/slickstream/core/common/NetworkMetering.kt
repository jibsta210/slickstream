package com.slickstream.core.common

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities

/**
 * True when the Wi-Fi quality cap applies, false on metered mobile data. Shared by the player and the
 * details prewarm so both pick the same source.
 */
fun Context.isOnUnmeteredNetwork(): Boolean {
    val cm = getSystemService(ConnectivityManager::class.java) ?: return true
    val caps = cm.getNetworkCapabilities(cm.activeNetwork) ?: return true
    // Authoritative: the system's own "not metered" signal (handles metered Wi-Fi correctly).
    if (caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED)) return true
    // Wi-Fi / Ethernet use the "Wi-Fi" cap; cellular uses the mobile-data cap.
    return caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) ||
        caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)
}
