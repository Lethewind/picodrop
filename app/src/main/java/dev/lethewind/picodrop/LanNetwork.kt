package dev.lethewind.picodrop

import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import java.net.Inet4Address
import java.net.InetAddress
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.distinctUntilChanged

/** Do not expose the HTTP listener on cellular, VPN, or wildcard interfaces. */
internal fun ConnectivityManager.lanAddresses(): Flow<InetAddress?> = callbackFlow {
    val addresses = linkedMapOf<Network, InetAddress>()
    val request = NetworkRequest.Builder()
        .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
        .addTransportType(NetworkCapabilities.TRANSPORT_ETHERNET)
        .build()
    val callback = object : ConnectivityManager.NetworkCallback() {
        override fun onLinkPropertiesChanged(network: Network, properties: LinkProperties) {
            val address = properties.linkAddresses.map { it.address }.firstOrNull {
                it is Inet4Address && (it.isSiteLocalAddress || it.isLinkLocalAddress)
            }
            if (address == null) addresses.remove(network) else addresses[network] = address
            trySend(addresses.values.firstOrNull())
        }

        override fun onLost(network: Network) {
            addresses.remove(network)
            trySend(addresses.values.firstOrNull())
        }
    }
    trySend(null)
    registerNetworkCallback(request, callback)
    awaitClose { unregisterNetworkCallback(callback) }
}.distinctUntilChanged()
