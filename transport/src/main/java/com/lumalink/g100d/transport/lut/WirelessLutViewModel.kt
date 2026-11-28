package com.lumalink.g100d.transport.lut

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.lumalink.g100d.protocol.CameraAccessGate
import com.lumalink.g100d.core.diagnostics.Diagnostics
import java.io.File
import java.io.IOException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal data class WirelessLutState(
    val busy: Boolean = false,
    val slots: List<WirelessLutSession.Slot> = emptyList(),
    val progress: Int? = null,
    val message: String? = null,
    val pairedSsid: String? = null,
    val canJoin: Boolean = false,
    val uploadResults: Map<String, String> = emptyMap(),
    val savedCameras: List<WirelessLutSession.SavedCamera> = emptyList(),
    val reverifySsid: String? = null,
    val pendingCertificateSsid: String? = null,
)

internal class WirelessLutViewModel(application: Application) : AndroidViewModel(application) {
    private val app = application
    private val files = File(application.filesDir, "luts")
    private val state = MutableStateFlow(WirelessLutState(savedCameras = WirelessLutSession.savedCameras(app)))
    val ui = state.asStateFlow()
    private var linked: WirelessLutSession? = null
    private var gallery: LabGalleryProtocol? = null

    fun attachGallery(attach: (LabGalleryProtocol, suspend () -> Unit) -> Unit) {
        val camera = linked?.takeUnless { it.wifiLost } ?: return
        val registration = prepared?.registration ?: return
        val key = android.util.Base64.encodeToString(registration.fingerprint,
            android.util.Base64.NO_WRAP or android.util.Base64.URL_SAFE)
        val protocol = gallery ?: LabGalleryProtocol(camera, key).also { gallery = it }
        attach(protocol) { camera.awaitWifiLoss() }
    }
    private var watchWifi: Job? = null
    private var prepared: WirelessLutSession.PreparedWifi? = null
    private var certificateDecision: CompletableDeferred<Boolean>? = null

    fun decideCertificateUpdate(confirmed: Boolean) {
        certificateDecision?.complete(confirmed)
    }

    private suspend fun confirmCertificateUpdate(ssid: String): Boolean {
        val decision = CompletableDeferred<Boolean>()
        certificateDecision = decision
        state.value = state.value.copy(pendingCertificateSsid = ssid, message = "相机证书已变化，请确认是否继续验证")
        return try {
            withTimeoutOrNull(20_000) { decision.await() } == true
        } finally {
            certificateDecision = null
            state.value = state.value.copy(pendingCertificateSsid = null)
        }
    }

    fun reset(): Boolean? {
        if (state.value.busy) return null
        val usedCamera = linked != null || prepared != null
        closeSession()
        prepared?.close()
        prepared = null
        state.value = preparedState()
        if (usedCamera) Diagnostics.info("LUT：主动断开相机热点和蓝牙会话")
        return usedCamera
    }

    fun pair(expectedSsid: String? = null) = operate("正在搜索处于配对状态的 S5 II") {
        closeSession()
        prepared?.close()
        prepared = null
        prepared = try {
            WirelessLutSession.prepareWifi(app, expectedSsid = expectedSsid) { stage ->
                state.value = state.value.copy(message = stage)
            }
        } catch (error: IOException) {
            Diagnostics.warn("LUT 蓝牙配对失败：${error.message}")
            throw error
        }
        if (prepared?.passphrase != null) return@operate connectPrepared(manual = false)
        preparedState(
            if (prepared?.registrationUnconfirmed == true) "已读取相机热点。请连接 Wi-Fi 验证 LUT 会话。"
            else "蓝牙配对完成，请连接相机 Wi-Fi",
        )
    }

    fun reconnect(saved: WirelessLutSession.SavedCamera?) = operate("正在查找已配对相机") {
        closeSession()
        prepared?.close()
        prepared = null
        val existing = saved?.let { WirelessLutSession.savedWifi(app, it) }
        if (existing != null) {
            prepared = existing
            try {
                return@operate connectPrepared(manual = true)
            } catch (error: IOException) {
                Diagnostics.info("LUT 已配对重连：现有热点不可用，转到蓝牙发现（${error.message}）")
                prepared = null
                state.value = preparedState("正在通过蓝牙查找已配对相机").copy(busy = true)
            }
        }
        prepared = WirelessLutSession.prepareWifi(app, register = false, saved = saved,
            confirmCertificateChange = ::confirmCertificateUpdate) { stage ->
            state.value = state.value.copy(message = stage)
        }
        connectPrepared(manual = prepared?.passphrase == null)
    }

    fun connect(manual: Boolean) = operate("正在加入相机热点") {
        connectPrepared(manual)
    }

    private suspend fun connectPrepared(manual: Boolean): WirelessLutState {
        closeSession()
        val wifi = prepared ?: throw IOException("请先在拾光里配对相机蓝牙")
        val connection = WirelessLutSession.connect(app, wifi, manual) {
            state.value = preparedState("已加入相机热点，正在建立 LUT 会话").copy(busy = true)
        }
        return try {
            val slots = withContext(Dispatchers.IO) { connection.slots() }
            WirelessLutSession.rememberCamera(app, wifi.registration)
            linked = connection
            watchWifi = viewModelScope.launch {
                connection.awaitWifiLoss()
                Diagnostics.warn("LUT：Android 报告相机热点已断开")
                if (linked === connection && !state.value.busy) {
                    linked = null
                    connection.close()
                    state.value = preparedState("相机热点已断开，请重新连接相机 Wi-Fi")
                }
            }
            Diagnostics.info("LUT：会话已建立，读取到 ${slots.size} 个槽位")
            preparedState("相机 LUT 已连接").copy(slots = slots)
        } catch (error: Exception) {
            connection.close()
            throw error
        }
    }

    fun refresh() = operate("正在刷新相机 LUT") {
        val connection = linked ?: throw IOException("请先连接相机 LUT")
        preparedState("相机 LUT 已刷新").copy(slots = withContext(Dispatchers.IO) { connection.slots() })
    }

    fun download(slot: WirelessLutSession.Slot, library: LutLibraryViewModel) =
        operate("正在从相机读取 LUT") {
            val connection = linked ?: throw IOException("请先连接相机 LUT")
            val bytes = withContext(Dispatchers.IO) { connection.download(slot) }
            val result = library.saveFromCamera(slot.name, bytes)
            preparedState(result).copy(slots = state.value.slots)
        }

    fun delete(slot: WirelessLutSession.Slot) = operate("正在删除槽位 ${slot.id - 1} 的 LUT") {
        val connection = linked ?: throw IOException("请先连接相机 LUT")
        val slots = withContext(Dispatchers.IO) { connection.delete(slot) }
        preparedState("已删除槽位 ${slot.id - 1} 的 LUT").copy(slots = slots)
    }

    fun rename(slot: WirelessLutSession.Slot, newName: String) = operate("正在修改相机 LUT 名称") {
        val connection = linked ?: throw IOException("请先连接相机 LUT")
        val slots = withContext(Dispatchers.IO) { connection.rename(slot, newName) }
        val actualName = slots.singleOrNull { it.id == slot.id }?.name
        val message = if (actualName == newName) "已改名为「$actualName」"
            else "已重新读取槽位 ${slot.id - 1}，请核对机身显示的名称"
        preparedState(message).copy(slots = slots)
    }

    fun rearrange(source: WirelessLutSession.Slot, target: WirelessLutSession.Slot) =
        operate("正在调整相机 LUT 顺序") {
            val connection = linked ?: throw IOException("请先连接相机 LUT")
            val result = withContext(Dispatchers.IO) { connection.rearrange(source, target) }
            val message = if (result.confirmed) "已将「${source.name}」移到槽位 ${target.id - 1}"
                else "已刷新机身槽位，请核对调整后的顺序"
            preparedState(message).copy(slots = result.slots)
        }

    fun upload(slot: Int, storedName: String) = operate("正在准备写入空槽 ${slot - 1}", storedName) {
        val connection = linked ?: throw IOException("请先连接相机 LUT")
        val slots = withContext(Dispatchers.IO) {
            val source = files.listFiles()?.firstOrNull { it.isFile && it.name == storedName }
                ?: throw IOException("找不到这个 LUT，请重新导入")
            if (source.length() !in 1L..CubeLutValidator.MAX_BYTES.toLong()) throw IOException("LUT 文件大小无效")
            val stem = source.nameWithoutExtension.filter { it in 'A'..'Z' || it in 'a'..'z' || it in '0'..'9' }
                .take(24).ifBlank { "ShiguangLUT" }
            connection.upload(slot, "$stem.cube", source.readBytes()) { percent ->
                state.value = state.value.copy(progress = percent,
                    message = if (percent == 100) "正在从相机读回确认" else "正在发送到空槽 ${slot - 1}")
            }
        }
        preparedState("已写入相机槽位 ${slot - 1}，读回文件与原文件一致")
            .copy(slots = slots)
    }

    private fun operate(message: String, uploadName: String? = null, action: suspend () -> WirelessLutState) {
        if (state.value.busy) return
        state.value = state.value.copy(busy = true, progress = null, message = message, reverifySsid = null)
        viewModelScope.launch {
            val next = try {
                CameraAccessGate.withGalleryCamera { action() }
                    ?: state.value.copy(busy = false, message = "相机正在导入照片，照片传输结束后可重试")
            } catch (error: SavedCameraCertificateChanged) {
                Diagnostics.warn("LUT 已配对重连：${error.message}")
                preparedState(error.message).copy(reverifySsid = error.ssid)
            } catch (error: LutReadBackMismatch) {
                Diagnostics.warn("LUT 写入校验：${error.message}")
                preparedState(error.message).copy(slots = error.slots)
            } catch (error: LutSessionExpired) {
                closeSession()
                preparedState(error.message)
            } catch (error: IOException) {
                val message = error.message ?: "相机 LUT 操作失败"
                Diagnostics.warn("LUT 操作未完成：$message")
                state.value.copy(busy = false, progress = null, message = message)
            } catch (_: SecurityException) {
                state.value.copy(busy = false, progress = null, message = "无法访问相机蓝牙或 Wi-Fi，请授予附近设备权限")
            } catch (_: IllegalArgumentException) {
                state.value.copy(busy = false, progress = null, message = "相机返回的数据无法识别")
            }
            val results = if (uploadName == null || next.message == null) state.value.uploadResults
                else state.value.uploadResults + (uploadName to next.message)
            state.value = if (linked?.wifiLost == true) {
                closeSession()
                preparedState(listOfNotNull(next.message, "相机热点已断开").joinToString("。"))
            } else if (linked == null) {
                preparedState(next.message).copy(reverifySsid = next.reverifySsid)
            } else {
                next.copy(uploadResults = results)
            }
        }
    }

    private fun closeSession() {
        gallery = null
        watchWifi?.cancel()
        watchWifi = null
        linked?.close()
        linked = null
    }

    private fun preparedState(message: String? = null) = WirelessLutState(
        message = message,
        pairedSsid = prepared?.registration?.ssid,
        canJoin = prepared?.passphrase != null,
        savedCameras = WirelessLutSession.savedCameras(app),
    )

    override fun onCleared() {
        closeSession()
        prepared?.close()
    }
}
