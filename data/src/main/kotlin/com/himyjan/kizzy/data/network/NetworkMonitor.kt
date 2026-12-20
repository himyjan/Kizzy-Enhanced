package com.himyjan.kizzy.data.network

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import androidx.core.content.ContextCompat
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Tracks whether the device has an active upstream network across Wi-Fi,
 * cellular (3G/4G/5G/LTE), or Ethernet/USB tethering. Emits false when
 * completely offline (e.g. airplane mode) so RPC sockets can pause cleanly.
 */
@Singleton
class NetworkMonitor @Inject constructor(
    @ApplicationContext context: Context,
) {
    private val appContext = context.applicationContext
    private val connectivityManager =
        appContext.getSystemService(ConnectivityManager::class.java)

    /** ACCESS_NETWORK_STATE is normal (not dangerous), but can still be absent from a
     * library consumer or revoked in restricted profiles. Check once up front so every
     * ConnectivityManager read degrades to "unknown/offline" instead of throwing. */
    private val hasNetworkStatePermission =
        ContextCompat.checkSelfPermission(
            appContext,
            Manifest.permission.ACCESS_NETWORK_STATE,
        ) == PackageManager.PERMISSION_GRANTED

    private val _isOnline = MutableStateFlow(computeOnline())
    val isOnline: StateFlow<Boolean> = _isOnline.asStateFlow()

    private val networkCallback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) = refresh()
        override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) = refresh()
        override fun onLost(network: Network) = refresh()
        override fun onUnavailable() = refresh()
    }

    init {
        // Listen across Wi-Fi, cellular, and Ethernet/USB tether transports.
        val request = NetworkRequest.Builder()
            .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
            .addTransportType(NetworkCapabilities.TRANSPORT_CELLULAR)
            .addTransportType(NetworkCapabilities.TRANSPORT_ETHERNET)
            .build()
        if (hasNetworkStatePermission) {
            runCatching {
                connectivityManager?.registerNetworkCallback(request, networkCallback)
            }.onFailure {
                // Callback registration unavailable — keep polling via refresh() only.
            }
        }
        refresh()
    }

    fun refresh() {
        _isOnline.value = computeOnline()
    }

    private fun computeOnline(): Boolean {
        if (!hasNetworkStatePermission) return false
        return runCatching {
            val cm = connectivityManager ?: return@runCatching false
            val active = cm.activeNetwork ?: return@runCatching false
            val caps = cm.getNetworkCapabilities(active) ?: return@runCatching false
            val hasTransport = caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) ||
                caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) ||
                caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)
            hasTransport &&
                caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
                caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
        }.getOrDefault(false)
    }
}
