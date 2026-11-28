package com.lumalink.g100d.transport.lut

import android.annotation.SuppressLint
import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.wifi.WifiInfo
import android.net.wifi.WifiNetworkSpecifier
import java.io.IOException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeoutOrNull

/** Owns only the hotspot request created by LUT transfer. It never binds the app process. */
internal class LutWifi private constructor(
    val network: Network,
    val lost: CompletableDeferred<Unit>,
    private val release: () -> Unit,
) : AutoCloseable {
    override fun close() {
        lost.complete(Unit)
        release()
    }

    companion object {
        @SuppressLint("MissingPermission")
        @Suppress("DEPRECATION")
        suspend fun open(context: Context, ssid: String, host: String, passphrase: String?): LutWifi {
            val connectivity = context.getSystemService(ConnectivityManager::class.java)
            val candidates = connectivity.allNetworks.mapNotNull { network ->
                val caps = connectivity.getNetworkCapabilities(network) ?: return@mapNotNull null
                if (!caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) return@mapNotNull null
                val reported = (caps.transportInfo as? WifiInfo)?.ssid?.trim('"')
                val name = reported?.takeUnless { it.isBlank() || it.startsWith("<") }
                if (name == ssid) return@mapNotNull network to true
                val link = connectivity.getLinkProperties(network)
                val localRoute = link?.routes?.any { it.gateway?.hostAddress == host } == true ||
                    link?.linkAddresses?.any { it.address.hostAddress?.startsWith("192.168.54.") == true } == true
                if (name == null && localRoute) network to false else null
            }
            val existing = candidates.firstOrNull { it.second }?.first
                ?: candidates.singleOrNull()?.first
            if (existing != null) {
                val loss = CompletableDeferred<Unit>()
                val watcher = object : ConnectivityManager.NetworkCallback() {
                    override fun onLost(network: Network) {
                        if (network == existing) loss.complete(Unit)
                    }
                }
                connectivity.registerNetworkCallback(NetworkRequest.Builder()
                    .addTransportType(NetworkCapabilities.TRANSPORT_WIFI).build(), watcher)
                if (connectivity.getNetworkCapabilities(existing) == null) loss.complete(Unit)
                return LutWifi(existing, loss) { runCatching { connectivity.unregisterNetworkCallback(watcher) } }
            }
            if (passphrase == null) throw IOException("请先在手机 Wi-Fi 设置中加入 $ssid")

            val request = NetworkRequest.Builder().addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
                .removeCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                .setNetworkSpecifier(WifiNetworkSpecifier.Builder().setSsid(ssid)
                    .setWpa2Passphrase(passphrase).build())
                .build()
            val result = CompletableDeferred<Network>()
            val loss = CompletableDeferred<Unit>()
            var selected: Network? = null
            val callback = object : ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: Network) {
                    if (!result.isCompleted) {
                        selected = network
                        result.complete(network)
                    }
                }

                override fun onLost(network: Network) {
                    if (network == selected) loss.complete(Unit)
                }

                override fun onUnavailable() {
                    result.completeExceptionally(IOException("系统未能加入相机热点，请确认系统连接弹窗"))
                }
            }
            val release = { runCatching { connectivity.unregisterNetworkCallback(callback) }; Unit }
            try {
                connectivity.requestNetwork(request, callback)
                val network = withTimeoutOrNull(28_000) { result.await() }
                    ?: throw IOException("等待加入相机热点超时")
                return LutWifi(network, loss, release)
            } catch (error: Exception) {
                release()
                throw error
            }
        }
    }
}
