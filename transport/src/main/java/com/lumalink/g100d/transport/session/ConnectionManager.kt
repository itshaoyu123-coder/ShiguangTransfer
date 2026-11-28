/* Modified 2026-10-30 by Shiguang Transfer contributors.
 * Based on LumaLink progressive.3, Apache-2.0. See docs/CHANGES_SHIGUANG_0.2.0.md. */
package com.lumalink.g100d.transport.session

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.wifi.WifiManager
import android.net.wifi.WifiNetworkSpecifier
import androidx.annotation.RequiresPermission
import com.lumalink.g100d.core.diagnostics.Diagnostics
import com.lumalink.g100d.protocol.CameraModel
import com.lumalink.g100d.protocol.CameraStatus
import com.lumalink.g100d.protocol.HostGuard
import com.lumalink.g100d.protocol.LumixEndpoints
import com.lumalink.g100d.protocol.CameraSessionStore
import com.lumalink.g100d.protocol.LumixHttpProtocol
import com.lumalink.g100d.protocol.LumixLogger
import com.lumalink.g100d.protocol.LumixResult
import com.lumalink.g100d.protocol.LumixError
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

data class CameraSession(
    val protocol: com.lumalink.g100d.protocol.CameraGalleryProtocol,
    val model: CameraModel,
    val status: CameraStatus?,
    val baseUrl: String,
)

sealed interface CameraConnectionState {
    data object Disconnected : CameraConnectionState
    data class Connecting(val ssid: String) : CameraConnectionState
    data class Handshaking(val ssid: String) : CameraConnectionState
    data class Connected(val session: CameraSession) : CameraConnectionState
    data class Error(val message: String, val photoEndpointUnavailable: Boolean = false) : CameraConnectionState
}

internal enum class PhotoDisconnectReason(val label: String) {
    USER("手动断开图传"),
    REPLACE_NETWORK("发起新图传连接"),
    LUT_PAIRING("切换到 LUT 蓝牙配对"),
    WIFI_LOST("相机热点掉线"),
}

class ConnectionManager(context: Context) {

    private val appContext = context.applicationContext
    private val connectivityManager =
        appContext.getSystemService(ConnectivityManager::class.java)
    private val wifiManager = appContext.getSystemService(WifiManager::class.java)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    private val _state = MutableStateFlow<CameraConnectionState>(CameraConnectionState.Disconnected)
    val state: StateFlow<CameraConnectionState> = _state.asStateFlow()

    private val _session = MutableStateFlow<CameraSession?>(null)
    val session: StateFlow<CameraSession?> = _session.asStateFlow()

    private var callback: ConnectivityManager.NetworkCallback? = null
    private var boundNetwork: Network? = null
    private var timeoutJob: Job? = null
    private var handshakeJob: Job? = null
    private var sharedWifiWatch: Job? = null
    private var connectionGeneration = 0L

    private val logger = object : LumixLogger {
        private val lastBrowseSummary = java.util.concurrent.atomic.AtomicLong(-15_000L)

        override fun log(entry: com.lumalink.g100d.protocol.LumixHttpLogEntry) {
            if (entry.error == null && entry.statusCode?.let { it in 200..299 } == true &&
                (entry.url.endsWith("/CDS_control") || entry.url.endsWith("/cam.cgi?mode=getstate"))) return
            Diagnostics.logHttp(
                method = entry.method,
                url = entry.url,
                statusCode = entry.statusCode,
                durationMs = entry.durationMs,
                error = entry.error,
            )
        }

        override fun logBody(url: String, body: String) {
            when (url) {
                "upnp-request-start", "upnp-parse", "upnp-newest", "upnp-page" -> return
                "upnp-attempt" -> if ("-> HTTP 200" in body) return
                "session-heartbeat" -> if (body == "result=ok") return
                "preview-stage" -> if (body.startsWith("headers-start")) return
                "preview-access" -> if (body.startsWith("direct=2") && "recovery=0" in body) return
                "upnp-page-result" -> {
                    val now = android.os.SystemClock.elapsedRealtime()
                    val previous = lastBrowseSummary.get()
                    if (now - previous < 15_000 || !lastBrowseSummary.compareAndSet(previous, now)) return
                }
                else -> if (url.endsWith("/CDS_control") && body.startsWith("HTTP 200 headers:")) return
            }
            Diagnostics.info("响应体 $url: ${body.take(1500)}")
        }
    }

    @RequiresPermission(
        anyOf = [
            Manifest.permission.NEARBY_WIFI_DEVICES,
            Manifest.permission.ACCESS_FINE_LOCATION,
        ],
    )
    @SuppressLint("MissingPermission")
    fun connect(ssid: String, password: String, baseUrl: String) {
        if (photoConnectInProgress()) return
        disconnect(PhotoDisconnectReason.REPLACE_NETWORK)
        val generation = connectionGeneration

        val cleanSsid = ssid.trim().trim('"')
        cameraCredentialsError(cleanSsid, password)?.let {
            _state.value = CameraConnectionState.Error(it)
            return
        }
        if (cleanSsid.isBlank()) {
            _state.value = CameraConnectionState.Error("请输入相机 SSID")
            return
        }
        val cleanBaseUrl = normalizeBaseUrl(baseUrl)
        if (cleanBaseUrl == null) {
            _state.value = CameraConnectionState.Error("相机地址必须是本地地址（如 192.168.54.1）")
            return
        }

        // If the phone is already on the camera hotspot (for example the user
        // joined it manually), binding the existing Wi-Fi network is more
        // reliable than asking the system for a new specifier.
        val currentSsid = runCatching {
            wifiManager.connectionInfo.ssid?.trim('"')
        }.getOrNull()
        if (!currentSsid.isNullOrBlank() && currentSsid.equals(cleanSsid, ignoreCase = true)) {
            val network = findWifiNetwork()
            if (network != null) {
                Diagnostics.info("已连接到目标 SSID $currentSsid，直接绑定现有网络")
                _state.value = CameraConnectionState.Connecting(cleanSsid)
                bindAndHandshake(network, cleanSsid, cleanBaseUrl)
                return
            }
        }

        Diagnostics.info("请求连接相机热点 SSID=$cleanSsid 地址=$cleanBaseUrl")
        _state.value = CameraConnectionState.Connecting(cleanSsid)

        val specifierBuilder = WifiNetworkSpecifier.Builder().setSsid(cleanSsid)
        if (password.isNotBlank()) {
            specifierBuilder.setWpa2Passphrase(password)
        }

        val request = NetworkRequest.Builder()
            .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
            .removeCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            .setNetworkSpecifier(specifierBuilder.build())
            .build()

        val networkCallback = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                scope.launch {
                    if (generation != connectionGeneration) return@launch
                    Diagnostics.info("系统已加入相机热点")
                    bindAndHandshake(network, cleanSsid, cleanBaseUrl)
                }
            }

            override fun onUnavailable() {
                scope.launch {
                    if (generation != connectionGeneration) return@launch
                    handshakeJob?.cancel()
                    timeoutJob?.cancel()
                    cleanupNetwork()
                    Diagnostics.warn("系统未能加入相机热点（onUnavailable）")
                    _state.value = CameraConnectionState.Error(
                        "未能加入相机热点。请在系统弹窗中允许连接，并确认相机 Wi-Fi 已开启。",
                    )
                }
            }

            override fun onLost(network: Network) {
                scope.launch {
                    if (generation == connectionGeneration && network == boundNetwork) {
                        Diagnostics.warn("相机 Wi-Fi 网络丢失，自动断开")
                        disconnect(PhotoDisconnectReason.WIFI_LOST)
                        _state.value = CameraConnectionState.Error("相机热点已断开，请在相机开启 Wi-Fi 后点「重新连接」。")
                    }
                }
            }
        }

        callback = networkCallback
        try {
            connectivityManager.requestNetwork(request, networkCallback)
        } catch (error: SecurityException) {
            cleanupNetwork()
            Diagnostics.error("requestNetwork 权限失败：${error.message}")
            _state.value = CameraConnectionState.Error("缺少 Wi-Fi 权限：${error.message}")
            return
        } catch (error: IllegalArgumentException) {
            cleanupNetwork()
            Diagnostics.error("requestNetwork 参数失败：${error.message}")
            _state.value = CameraConnectionState.Error("Wi-Fi 参数无效：${error.message}")
            return
        }

        timeoutJob = scope.launch {
            delay(60_000)
            if (generation == connectionGeneration && _state.value is CameraConnectionState.Connecting) {
                Diagnostics.warn("连接等待超时：系统未交付可用的相机 Wi-Fi 网络")
                cleanupNetwork()
                _state.value = CameraConnectionState.Error("连接超时。请确认相机处于 Wi-Fi 待连接状态。")
            }
        }
    }

    /**
     * Fallback for devices where WifiNetworkSpecifier is unreliable: the user
     * joins the camera hotspot in system Settings, then taps this action.
     */
    @RequiresPermission(
        anyOf = [
            Manifest.permission.NEARBY_WIFI_DEVICES,
            Manifest.permission.ACCESS_FINE_LOCATION,
        ],
    )
    @SuppressLint("MissingPermission")
    fun useCurrentWifi(baseUrl: String) {
        if (photoConnectInProgress()) return
        disconnect(PhotoDisconnectReason.REPLACE_NETWORK)
        val cleanBaseUrl = normalizeBaseUrl(baseUrl)
        if (cleanBaseUrl == null) {
            _state.value = CameraConnectionState.Error("相机地址必须是本地地址（如 192.168.54.1）")
            return
        }
        val network = findWifiNetwork()
        if (network == null) {
            _state.value = CameraConnectionState.Error(
                "当前没有可用的 Wi-Fi。请先在系统设置中加入相机热点，再回来点击此按钮。",
            )
            return
        }
        Diagnostics.info("使用当前 Wi-Fi：${describeNetwork(network)}")
        val currentSsid = runCatching {
            wifiManager.connectionInfo.ssid?.trim('"')
        }.getOrNull()
            ?.takeUnless { it.startsWith("<") || it.isBlank() }
            .orEmpty()
            .ifBlank { "当前 Wi-Fi" }
        Diagnostics.info("当前 SSID：$currentSsid")
        _state.value = CameraConnectionState.Connecting(currentSsid)
        bindAndHandshake(network, currentSsid, cleanBaseUrl)
    }

    internal fun attachLab(protocol: com.lumalink.g100d.transport.lut.LabGalleryProtocol, awaitLoss: suspend () -> Unit) {
        if (session.value?.protocol === protocol) return
        disconnect(PhotoDisconnectReason.REPLACE_NETWORK)
        val session = CameraSession(protocol, protocol.model, null, protocol.baseUrl)
        _session.value = session
        _state.value = CameraConnectionState.Connected(session)
        sharedWifiWatch = scope.launch {
            awaitLoss()
            if (_session.value === session) disconnect(PhotoDisconnectReason.WIFI_LOST)
        }
    }

    @SuppressLint("MissingPermission")
    @Suppress("DEPRECATION")
    internal fun useJoinedCameraWifi(baseUrl: String): String? {
        if (photoConnectInProgress()) return null
        val ssid = runCatching { wifiManager.connectionInfo.ssid?.trim('"') }.getOrNull() ?: return null
        if (!Regex("^(?:LUMIX|PANASONIC|DC[-_]|S5M2|G100D|S9[-_]|GH7[-_])", RegexOption.IGNORE_CASE)
                .containsMatchIn(ssid)) return null
        val networks = connectivityManager.allNetworks.mapNotNull { network ->
            val capabilities = connectivityManager.getNetworkCapabilities(network) ?: return@mapNotNull null
            if (!capabilities.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) return@mapNotNull null
            network to (capabilities.transportInfo as? android.net.wifi.WifiInfo)?.ssid?.trim('"')
        }
        val network = networks.firstOrNull { it.second == ssid }?.first
            ?: networks.singleOrNull()?.takeIf { it.second.isNullOrBlank() || it.second == "<unknown ssid>" }?.first
            ?: return null
        val url = normalizeBaseUrl(baseUrl) ?: return null
        disconnect(PhotoDisconnectReason.REPLACE_NETWORK)
        _state.value = CameraConnectionState.Connecting(ssid)
        Diagnostics.info("使用已加入的相机热点 $ssid")
        bindAndHandshake(network, ssid, url)
        return ssid
    }

    private var ssidHint: String? = null

    private fun photoConnectInProgress(): Boolean {
        val current = _state.value
        val pending = current is CameraConnectionState.Connecting || current is CameraConnectionState.Handshaking
        if (pending) Diagnostics.info("图传连接仍在进行，忽略重复请求")
        return pending
    }

    private fun bindAndHandshake(network: Network, ssid: String, baseUrl: String) {
        if (boundNetwork == network && (_state.value is CameraConnectionState.Handshaking || _state.value is CameraConnectionState.Connected)) return
        handshakeJob?.cancel()
        ssidHint = ssid
        val generation = connectionGeneration
        handshakeJob = scope.launch {
            timeoutJob?.cancel()
            val bound = connectivityManager.bindProcessToNetwork(network)
            Diagnostics.info(
                "bindProcessToNetwork=$bound ${describeNetwork(network)}",
            )
            if (!bound) {
                cleanupNetwork()
                _state.value = CameraConnectionState.Error("无法绑定相机 Wi-Fi 网络")
                return@launch
            }
            boundNetwork = network
            logWifiLink()
            _state.value = CameraConnectionState.Handshaking(ssid)
            handshake(baseUrl, generation)
        }
    }

    @SuppressLint("MissingPermission")
    private fun logWifiLink() {
        runCatching {
            val info = wifiManager.connectionInfo
            val rx = if (android.os.Build.VERSION.SDK_INT >= 30) {
                " rx=${info.rxLinkSpeedMbps}Mbps"
            } else {
                ""
            }
            Diagnostics.info(
                "Wi-Fi 链路：freq=${info.frequency}MHz link=${info.linkSpeed}Mbps$rx" +
                    if (info.frequency >= 4900) "（5GHz）" else "（2.4GHz）",
            )
        }.onFailure { Diagnostics.warn("读取 Wi-Fi 链路失败：${it.message}") }
    }

    private fun findWifiNetwork(): Network? {
        val active = connectivityManager.activeNetwork
        if (active != null &&
            connectivityManager.getNetworkCapabilities(active)
                ?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true
        ) {
            return active
        }
        return connectivityManager.allNetworks.firstOrNull { network ->
            connectivityManager.getNetworkCapabilities(network)
                ?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true
        }
    }

    private fun describeNetwork(network: Network): String {
        val link = connectivityManager.getLinkProperties(network)
        val addresses = link?.linkAddresses?.joinToString(",") { it.address.hostAddress.orEmpty() }
        val dns = link?.dnsServers?.joinToString(",") { it.hostAddress.orEmpty() }
        return "if=${link?.interfaceName ?: "?"} addrs=$addresses dns=$dns"
    }

    private suspend fun handshake(baseUrl: String, generation: Long) {
        // Panasonic models do not share one AP subnet. G100D uses
        // 192.168.54.1; several LUMIX Sync bodies use 192.168.11.1 or
        // 192.168.1.1. Try the user's address first, then common fallbacks.
        val candidates = linkedSetOf(
            baseUrl,
            "http://192.168.54.1",
            "http://192.168.11.1",
            "http://192.168.1.1",
        )
        var lastError: String? = null

        for (candidate in candidates) {
            if (generation != connectionGeneration) return
            CameraSessionStore.clear()
            val protocol = LumixHttpProtocol(candidate, logger = logger)
            val timeout = if (candidate == baseUrl) 20_000L else 8_000L
            val result = withTimeoutOrNull(timeout) { protocol.handshake() }
            if (generation != connectionGeneration) return
            if (result == null) {
                lastError = "${candidate.removePrefix("http://")} 无响应"
                continue
            }
            if (result is LumixResult.Failure) {
                if (candidate == baseUrl && result.error is LumixError.PhotoEndpointUnavailable) {
                    cleanupNetwork()
                    _state.value = CameraConnectionState.Error(
                        "相机热点已连上，照片传输模式未开启。请在相机结束当前 Wi-Fi 连接，" +
                            "可以改用 Lab 连接，或在相机上切换到「用智能手机控制」。",
                        photoEndpointUnavailable = true,
                    )
                    Diagnostics.warn("照片握手：已确认相机响应，三个 cam.cgi 请求均为 HTTP 404")
                    return
                }
                lastError = result.error.message ?: "未知协议错误"
                continue
            }
            if (result is LumixResult.Success) {
                val status = withTimeoutOrNull(8_000) { protocol.readStatus() }
                    ?.let { if (it is LumixResult.Success) it.value else null }
                if (generation != connectionGeneration) return
                val resolvedModel = if (result.value.model == "LUMIX") {
                    modelFromSsid(ssidHint) ?: result.value
                } else {
                    result.value
                }
                val session = CameraSession(
                    protocol = protocol,
                    model = resolvedModel,
                    status = status,
                    baseUrl = candidate,
                )
                _session.value = session
                Diagnostics.info(
                    "设备可达，待相机授权：${resolvedModel.model} / 固件 ${resolvedModel.firmware ?: "未知"} / $candidate",
                )
                _state.value = CameraConnectionState.Connected(session)
                return
            }
        }

        cleanupNetwork()
        Diagnostics.error("握手失败：$lastError")
        _state.value = CameraConnectionState.Error(
            "已加入相机热点，但握手失败：${lastError ?: "未知协议错误"}",
        )
    }

    fun updateModel(model: com.lumalink.g100d.protocol.CameraModel) {
        val current = _session.value ?: return
        val updated = current.copy(model = model)
        _session.value = updated
        _state.value = CameraConnectionState.Connected(updated)
        Diagnostics.info("已更新相机型号：${model.model}")
    }

    internal fun disconnect(reason: PhotoDisconnectReason = PhotoDisconnectReason.USER) {
        val previous = _state.value
        connectionGeneration++
        val stage = when (previous) {
            is CameraConnectionState.Connecting -> "等待系统加入热点"
            is CameraConnectionState.Handshaking -> "图传握手"
            is CameraConnectionState.Connected -> "图传已连接"
            else -> null
        }
        if (stage != null) Diagnostics.info("断开相机会话（${reason.label}，原阶段：$stage）")
        ssidHint = null
        CameraSessionStore.clear()
        timeoutJob?.cancel()
        timeoutJob = null
        handshakeJob?.cancel()
        handshakeJob = null
        cleanupNetwork()
        _session.value = null
        _state.value = CameraConnectionState.Disconnected
    }

    private fun cleanupNetwork() {
        sharedWifiWatch?.cancel()
        sharedWifiWatch = null
        callback?.let { networkCallback ->
            runCatching { connectivityManager.unregisterNetworkCallback(networkCallback) }
        }
        callback = null
        if (boundNetwork != null) {
            runCatching { connectivityManager.bindProcessToNetwork(null) }
        }
        boundNetwork = null
    }

    private fun modelFromSsid(ssid: String?): com.lumalink.g100d.protocol.CameraModel? {
        val upper = ssid?.uppercase().orEmpty()
        val patterns = listOf(
            "G100D", "S5M2X", "S5M2", "GH5M2", "G9M2", "GH7", "GH6", "S1R", "S1H",
            "S1", "S5", "S9", "G7", "ZS99", "TZ99",
        )
        val model = patterns.firstOrNull { upper.contains(it) } ?: return null
        return com.lumalink.g100d.protocol.CameraModel(model = model)
    }

    private fun normalizeBaseUrl(value: String): String? {
        val trimmed = value.trim().ifBlank { LumixEndpoints.DEFAULT_BASE_URL }.trimEnd('/')
        val withScheme = if (trimmed.startsWith("http://") || trimmed.startsWith("https://")) {
            trimmed
        } else {
            "http://$trimmed"
        }
        val host = withScheme
            .removePrefix("http://")
            .removePrefix("https://")
            .substringBefore('/')
            .substringBefore(':')
        if (!HostGuard.isLocalHost(host)) return null
        return withScheme
    }
}
