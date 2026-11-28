package com.lumalink.g100d.transport.lut

import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.Context
import android.os.Build
import java.io.IOException
import java.nio.ByteBuffer
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import com.lumalink.g100d.core.diagnostics.Diagnostics
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeoutOrNull

/** Implements the application registration exchange documented by Pixelshop's LUMIX Lab report. */
@SuppressLint("MissingPermission")
internal class LutCameraBluetooth(private val context: Context) {
    class Pairing(
        val ssid: String,
        val passphrase: String?,
        val fingerprint: ByteArray,
        val registrationUnconfirmed: Boolean,
        val cameraKey: String,
        private val release: () -> Unit,
    ) : AutoCloseable {
        private val closed = AtomicBoolean(false)
        override fun close() { if (closed.compareAndSet(false, true)) release() }
    }
    private class Candidate(val gatt: BluetoothGatt, val peer: GattPeer, val cameraKey: String)
    private class Advertisement(
        val device: BluetoothDevice,
        val isS5ii: Boolean,
        val identity: String,
        val connectable: Boolean,
    )

    suspend fun register(
        identity: UUID,
        expectedSsid: String?,
        savedCameraKey: String?,
        onStage: (String) -> Unit,
    ): Pairing {
        fun report(stage: String) {
            Diagnostics.info("LUT 蓝牙：$stage")
            onStage(stage)
        }
        report("正在搜索处于配对状态的 S5 II")
        try {
            return try {
                register(identity, scan(savedCameraKey).filter { savedCameraKey == null || it.identity == savedCameraKey }, ::report)
            } catch (_: RetryableDiscovery) {
                // LE addresses can rotate when the camera enters its pairing screen.
                delay(900)
                report("首次未建立蓝牙服务，正在重新搜索 S5 II")
                register(identity, scan(savedCameraKey).filter { savedCameraKey == null || it.identity == savedCameraKey }, ::report)
            }
        } catch (handoff: RegistrationHandoff) {
            val savedSsid = expectedSsid.takeIf { savedCameraKey != null && handoff.cameraKey == savedCameraKey }
            return recoverRegistration(handoff, savedSsid, ::report)
        }
    }

    suspend fun reconnect(
        identity: UUID,
        ssid: String?,
        fingerprint: ByteArray?,
        savedCameraKey: String?,
        confirmCertificateChange: suspend (String) -> Boolean,
        onStage: (String) -> Unit,
    ): Pairing {
        fun report(stage: String) {
            Diagnostics.info("LUT 已配对重连：$stage")
            onStage(stage)
        }
        report("正在查找 S5 II")
        val devices = scan(savedCameraKey).filter {
            it.connectable && it.isS5ii && (savedCameraKey == null || it.identity == savedCameraKey)
        }
        if (devices.size != 1) {
            throw IOException(if (devices.isEmpty()) "未发现可识别的 S5 II 广播"
                else "发现多台 S5 II，请只保留目标相机开启蓝牙")
        }
        val device = devices.single()
        val peer = GattPeer()
        val gatt = device.device.connectGatt(context, false, peer, BluetoothDevice.TRANSPORT_LE)
            ?: throw IOException("Android 未能发起蓝牙连接")
        var retained = false
        try {
            withTimeoutOrNull(7500) { peer.awaitServices(gatt) }
                ?: throw IOException("建立蓝牙服务超时")
            val pairing = peer.register(gatt, identity, device.identity, ::report, validate = { details ->
                if (!isS5iiHotspot(details.ssid) || (ssid != null && ssid != details.ssid)) {
                    throw IOException("相机热点名称与保存的记录不一致")
                }
                if (fingerprint != null && !java.security.MessageDigest.isEqual(fingerprint, details.fingerprint)) {
                    if (savedCameraKey == null || ssid == null) throw SavedCameraCertificateChanged(details.ssid)
                    if (!confirmCertificateChange(details.ssid)) throw IOException("未确认相机证书更新")
                    report("已读到这台相机的当前证书，正在准备 Wi-Fi 验证")
                }
            }) {
                peer.markClosing()
                release(gatt)
            }
            retained = true
            return pairing
        } catch (error: RegistrationHandoff) {
            throw IOException("相机在蓝牙确认后断开。如果机身仍显示由手机控制，请先结束机身的 Wi-Fi 控制，再重连。", error)
        } finally {
            if (!retained) release(gatt)
        }
    }

    private suspend fun recoverRegistration(
        handoff: RegistrationHandoff,
        savedSsid: String?,
        report: (String) -> Unit,
    ): Pairing {
        report("相机结束了注册时的蓝牙连接，正在重新查找同一台相机")
        delay(900)
        var problem: IOException? = null
        val selected = try {
            scan(handoff.cameraKey).singleOrNull { it.identity == handoff.cameraKey }
        } catch (error: IOException) {
            problem = error
            null
        }
        val peer = GattPeer()
        val fresh = selected?.device?.connectGatt(context, false, peer, BluetoothDevice.TRANSPORT_LE)
        var retained = false
        var details = handoff.hotspot
        if (fresh != null) {
            try {
                peer.awaitServices(fresh)
                val hotspot = details ?: run {
                    val challenge = peer.read(fresh, INITIAL)
                    val ssid = try {
                        peer.readHotspot(fresh)
                    } catch (error: GattOperationFailed) {
                        if (error.status != 128 || savedSsid == null) throw error
                        report("相机拒绝重新读取热点名称，使用这台相机已保存的热点名称")
                        savedSsid
                    }
                    peer.readDetails(fresh, challenge, knownSsid = ssid).also { details = it }
                }
                peer.enableHotspotNotifications(fresh)
                // Continue the Wi-Fi handoff on the identified camera without resubmitting a BLE registration.
                report("已重新找到同一台相机，正在开启相机热点")
                val pairing = peer.openHotspot(fresh, hotspot, true, handoff.cameraKey) {
                    peer.markClosing()
                    release(fresh)
                }
                retained = true
                return pairing
            } catch (error: IOException) {
                problem = error
            } finally {
                if (!retained) release(fresh)
            }
        }
        if (details != null) {
            report("蓝牙已断开，已读取到的热点仍可用于验证 LUT 会话")
            return Pairing(details.ssid, details.passphrase, details.fingerprint, true, handoff.cameraKey) {}
        }
        throw IOException("确认注册后相机断开蓝牙（19），未能恢复热点信息" +
            (problem?.message?.let { "：$it" } ?: ""), problem ?: handoff)
    }

    private suspend fun register(identity: UUID, devices: List<Advertisement>, report: (String) -> Unit): Pairing {
        if (devices.isEmpty()) throw RetryableDiscovery("未发现松下蓝牙广播，请在 S5 II 上进入「蓝牙 → 配对」并保持在该页面")
        report("已发现松下蓝牙广播，正在连接并读取服务")
        var match: Candidate? = null
        var discoveryError: IOException? = null
        try {
            for (device in devices) {
                val peer = GattPeer()
                val gatt = device.device.connectGatt(context, false, peer, BluetoothDevice.TRANSPORT_LE) ?: continue
                try {
                    val matches = withTimeoutOrNull(7500) {
                        peer.awaitServices(gatt)
                        device.isS5ii || isS5iiHotspot(peer.readHotspot(gatt))
                    } ?: throw IOException("读取相机蓝牙热点信息超时")
                    if (matches) {
                        if (match != null) throw MultipleCameras()
                        match = Candidate(gatt, peer, device.identity)
                    }
                } catch (error: IOException) {
                    discoveryError = error
                } finally {
                    if (match?.gatt !== gatt) release(gatt)
                }
            }
            val target = match ?: throw RetryableDiscovery("已发现松下蓝牙设备，但未读到匹配的 S5 II 热点"
                + (discoveryError?.message?.let { "（$it）" } ?: ""))
            val pairing = target.peer.register(target.gatt, identity, target.cameraKey, report) {
                target.peer.markClosing()
                release(target.gatt)
            }
            match = null
            return pairing
        } catch (_: MultipleCameras) {
            throw IOException("发现多台 S5 II，请只让要使用的相机处于蓝牙配对状态")
        } finally {
            match?.let { release(it.gatt) }
        }
    }

    private class MultipleCameras : Exception()
    private class RetryableDiscovery(message: String) : IOException(message)
    private class GattOperationFailed(val status: Int, step: String) :
        IOException("相机蓝牙操作失败（$status，$step）")
    private class GattDisconnected(val status: Int) :
        IOException("相机蓝牙连接已断开（状态 $status）")
    private class HotspotDetails(val ssid: String, val passphrase: String?, val fingerprint: ByteArray)
    private class RegistrationHandoff(val cameraKey: String, val hotspot: HotspotDetails?, cause: IOException) :
        IOException("相机在确认注册后结束了蓝牙连接", cause)

    private fun release(gatt: BluetoothGatt) {
        runCatching { gatt.disconnect() }
        runCatching { gatt.close() }
    }

    private suspend fun scan(targetKey: String? = null): List<Advertisement> {
        val adapter = context.getSystemService(BluetoothManager::class.java)?.adapter
        val scanner = adapter?.bluetoothLeScanner ?: throw IOException("请打开手机蓝牙和相机蓝牙")
        val found = Channel<Advertisement>(Channel.UNLIMITED)
        val callback = object : ScanCallback() {
            override fun onScanResult(callbackType: Int, result: ScanResult) {
                val record = result.scanRecord ?: return
                val identified = advertisedModel(record.bytes) == 3 ||
                    record.deviceName?.let(::isS5iiHotspot) == true
                val manufacturerData = record.getManufacturerSpecificData(58)
                if (manufacturerData != null ||
                    record.serviceUuids.orEmpty().any { it.uuid == SCAN_SERVICE } || identified
                ) {
                    val identity = pairingAdvertisementIdentity(manufacturerData) ?: result.device.address
                    found.trySend(Advertisement(result.device, identified, identity, result.isConnectable))
                }
            }

            override fun onScanFailed(errorCode: Int) {
                found.close(IOException("蓝牙搜索失败（$errorCode）"))
            }
        }
        val devices = linkedMapOf<String, Advertisement>()
        scanner.startScan(null, ScanSettings.Builder().setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY).build(), callback)
        try {
            withTimeoutOrNull(8000) {
                for (device in found) {
                    val prior = devices[device.identity]
                    val best = if (prior?.connectable == true && !device.connectable) prior else device
                    val candidate = Advertisement(
                        best.device,
                        device.isS5ii || prior?.isS5ii == true,
                        device.identity,
                        best.connectable,
                    )
                    devices[device.identity] = candidate
                    if (candidate.identity == targetKey && candidate.connectable && candidate.isS5ii) {
                        Diagnostics.info("LUT 蓝牙：命中已保存的相机广播，提前结束搜索")
                        return@withTimeoutOrNull
                    }
                }
            }
        } finally {
            scanner.stopScan(callback)
            found.close()
        }
        return devices.values.sortedWith(compareByDescending<Advertisement> { it.isS5ii }
            .thenByDescending { it.connectable }).take(4)
    }

    private class GattPeer : BluetoothGattCallback() {
        private data class Event(val operation: String, val status: Int, val bytes: ByteArray = byteArrayOf())
        private val events = Channel<Event>(Channel.UNLIMITED)
        private val ready = CompletableDeferred<Unit>()
        private val tracking = AtomicBoolean(false)

        fun markClosing() { tracking.set(false) }

        override fun onConnectionStateChange(gatt: BluetoothGatt, status: Int, newState: Int) {
            when (newState) {
                BluetoothProfile.STATE_CONNECTED -> events.trySend(Event("connected", status))
                BluetoothProfile.STATE_DISCONNECTED -> {
                    if (tracking.getAndSet(false)) Diagnostics.warn("LUT：配对后的蓝牙链路断开（状态 $status）")
                    events.close(GattDisconnected(status))
                }
            }
        }

        override fun onServicesDiscovered(gatt: BluetoothGatt, status: Int) {
            events.trySend(Event("services", status))
        }

        override fun onMtuChanged(gatt: BluetoothGatt, mtu: Int, status: Int) {
            events.trySend(Event("mtu", status, byteArrayOf((mtu shr 8).toByte(), mtu.toByte())))
        }

        @Suppress("DEPRECATION", "OVERRIDE_DEPRECATION")
        override fun onCharacteristicRead(gatt: BluetoothGatt, characteristic: BluetoothGattCharacteristic, status: Int) {
            onCharacteristicRead(gatt, characteristic, characteristic.value ?: byteArrayOf(), status)
        }

        override fun onCharacteristicRead(
            gatt: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
            value: ByteArray,
            status: Int,
        ) {
            events.trySend(Event("read:${characteristic.uuid}", status, value.copyOf()))
        }

        override fun onCharacteristicWrite(gatt: BluetoothGatt, characteristic: BluetoothGattCharacteristic, status: Int) {
            events.trySend(Event("write:${characteristic.uuid}", status))
        }

        override fun onDescriptorWrite(gatt: BluetoothGatt, descriptor: BluetoothGattDescriptor, status: Int) {
            events.trySend(Event("notify:${descriptor.characteristic.uuid}", status))
        }

        @Suppress("DEPRECATION", "OVERRIDE_DEPRECATION")
        override fun onCharacteristicChanged(gatt: BluetoothGatt, characteristic: BluetoothGattCharacteristic) {
            onCharacteristicChanged(gatt, characteristic, characteristic.value ?: byteArrayOf())
        }

        override fun onCharacteristicChanged(
            gatt: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
            value: ByteArray,
        ) {
            val flag = value.firstOrNull()?.toInt()
            if ((characteristic.uuid == AP_STATE && flag == 3) ||
                (characteristic.uuid == MODE_RESULT && flag == 0)
            ) ready.complete(Unit)
        }

        suspend fun await(operation: String): ByteArray {
            val timeoutMs = if (operation == "write:$PAIRING_CONFIRM") 20_000L else 6_000L
            return withTimeoutOrNull(timeoutMs) {
                var event = events.receive()
                while (event.operation != operation) event = events.receive()
                if (event.status != BluetoothGatt.GATT_SUCCESS) throw GattOperationFailed(event.status, step(operation))
                event.bytes
            } ?: throw IOException("等待相机蓝牙响应超时（${step(operation)}）")
        }

        private fun step(operation: String): String = when {
            operation == "connected" -> "连接相机"
            operation == "services" -> "发现服务"
            operation == "mtu" -> "协商传输长度"
            operation == "read:$WIFI_SSID" -> "读取热点名称"
            operation == "read:$FINGERPRINT" -> "读取相机证书"
            operation == "write:$APP_UUID" -> "写入客户端身份"
            operation == "write:$APP_INFORMATION" -> "写入应用资料"
            operation == "write:$FRIENDLY_NAME" -> "写入设备名称"
            operation == "write:$PAIRING_CONFIRM" -> "确认注册"
            operation == "write:$ACTION_MODE" -> "开启相机热点"
            operation.startsWith("read:") -> "读取配对数据"
            operation.startsWith("write:") -> "注册拾光"
            else -> "订阅相机通知"
        }

        suspend fun read(gatt: BluetoothGatt, uuid: UUID): ByteArray {
            if (!gatt.readCharacteristic(characteristic(gatt, uuid))) throw IOException("无法读取相机蓝牙数据")
            return await("read:$uuid")
        }

        suspend fun readHotspot(gatt: BluetoothGatt): String =
            read(gatt, WIFI_SSID).decodeToString().trim { it == '\u0000' || it.isWhitespace() }

        suspend fun awaitServices(gatt: BluetoothGatt) {
            await("connected")
            if (!gatt.discoverServices()) throw IOException("无法发现相机蓝牙服务")
            await("services")
            if (gatt.getService(SERVICE) == null) throw IOException("相机未提供 LUT 配对服务")
        }

        suspend fun readDetails(
            gatt: BluetoothGatt,
            challenge: ByteArray,
            knownSsid: String? = null,
        ): HotspotDetails {
            val ssid = knownSsid ?: readHotspot(gatt)
            if (ssid.isBlank()) throw IOException("相机未返回 Wi-Fi 热点名称")
            val fingerprint = cameraFingerprint(read(gatt, FINGERPRINT))
            val passphrase = try {
                wifiPassphrase(read(gatt, WIFI_PASSWORD), challenge)
            } catch (_: IOException) {
                null
            }
            return HotspotDetails(ssid, passphrase, fingerprint)
        }

        suspend fun enableHotspotNotifications(gatt: BluetoothGatt) {
            for (id in listOf(AP_STATE, MODE_RESULT)) {
                try {
                    enableNotification(gatt, id)
                } catch (error: IOException) {
                    Diagnostics.warn("LUT 热点通知未启用：${error.message}")
                }
            }
        }

        suspend fun negotiateMtu(gatt: BluetoothGatt): Int {
            val mtu = if (gatt.requestMtu(57)) {
                val response = await("mtu")
                ((response[0].toInt() and 0xff) shl 8) or (response[1].toInt() and 0xff)
            } else 23
            Diagnostics.info("LUT 蓝牙：协商传输长度 MTU=$mtu")
            return mtu
        }

        suspend fun register(
            gatt: BluetoothGatt,
            identity: UUID,
            cameraKey: String,
            report: (String) -> Unit,
            validate: suspend (HotspotDetails) -> Unit = {},
            release: () -> Unit,
        ): Pairing {
            report("蓝牙服务已连接，正在读取配对数据")
            val mtu = negotiateMtu(gatt)
            val notifications = gatt.getService(SERVICE)?.characteristics.orEmpty()
                .filter { it.properties and (BluetoothGattCharacteristic.PROPERTY_NOTIFY or BluetoothGattCharacteristic.PROPERTY_INDICATE) != 0 }
                .map { it.uuid }
            for (id in (notifications + AP_STATE + MODE_RESULT).distinct()) {
                try {
                    enableNotification(gatt, id)
                } catch (error: IOException) {
                    Diagnostics.warn("LUT 蓝牙订阅未完成：${error.message}")
                }
            }
            val challenge = read(gatt, INITIAL)
            if (challenge.size < 4) throw IOException("相机蓝牙注册数据不完整")
            val uuidBytes = ByteBuffer.allocate(16).putLong(identity.mostSignificantBits)
                .putLong(identity.leastSignificantBits).array()
            report("正在写入客户端身份")
            write(gatt, APP_UUID, registrationValue(uuidBytes, challenge))
            report("正在写入应用资料")
            val profile = APP_PROFILE.encodeToByteArray().copyOf(32)
            if (mtu >= 35) write(gatt, APP_INFORMATION, profile)
            else {
                write(gatt, APP_INFORMATION, profile.copyOfRange(0, 20))
                write(gatt, APP_INFORMATION, profile.copyOfRange(20, profile.size))
            }
            report("正在写入设备名称")
            write(gatt, FRIENDLY_NAME, registrationValue(CLIENT_NAME.encodeToByteArray(), challenge))
            report("正在确认注册。如相机出现确认提示，请在机身确认。")
            val unconfirmed = try {
                write(gatt, PAIRING_CONFIRM, byteArrayOf(2))
                false
            } catch (error: GattOperationFailed) {
                // A generic GATT error on this specific write is ambiguous. A registered
                // camera can reject a repeat commit while leaving its GATT link usable.
                if (error.status != GATT_ERROR) throw error
                true
            } catch (error: GattDisconnected) {
                if (error.status == REMOTE_DISCONNECT) throw RegistrationHandoff(cameraKey, null, error)
                throw error
            }
            report(
                if (unconfirmed) "注册返回 133，正在检查当前蓝牙连接能否继续"
                else "注册已回复，正在读取相机热点和证书",
            )
            var previous: HotspotDetails? = null
            try {
                val details = readDetails(gatt, challenge).also { previous = it }
                validate(details)
                report("正在等待相机开启热点")
                return openHotspot(gatt, details, unconfirmed, cameraKey, release)
            } catch (error: IOException) {
                if (error is GattDisconnected && error.status == REMOTE_DISCONNECT) {
                    throw RegistrationHandoff(cameraKey, previous, error)
                }
                if (error is SavedCameraCertificateChanged) throw error
                if (unconfirmed) throw IOException("确认注册返回 133，无法继续：${error.message}", error)
                throw error
            }
        }

        suspend fun openHotspot(
            gatt: BluetoothGatt,
            details: HotspotDetails,
            unconfirmed: Boolean,
            cameraKey: String,
            release: () -> Unit,
        ): Pairing {
            write(gatt, ACTION_MODE, byteArrayOf(1))
            if (withTimeoutOrNull(12_000) { ready.await() } == null) delay(600)
            currentCoroutineContext().ensureActive()
            tracking.set(true)
            Diagnostics.info("LUT 蓝牙已读取热点与证书，保留蓝牙用于 LUT 会话")
            return Pairing(details.ssid, details.passphrase, details.fingerprint, unconfirmed, cameraKey, release)
        }

        @Suppress("DEPRECATION")
        private suspend fun write(gatt: BluetoothGatt, uuid: UUID, value: ByteArray) {
            val item = characteristic(gatt, uuid)
            val type = if (item.properties and BluetoothGattCharacteristic.PROPERTY_WRITE != 0) {
                BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
            } else BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE
            val started = if (Build.VERSION.SDK_INT >= 33) {
                gatt.writeCharacteristic(item, value, type) == 0
            } else {
                item.writeType = type
                item.value = value
                gatt.writeCharacteristic(item)
            }
            if (!started) throw IOException("无法向相机提交蓝牙操作（${step("write:$uuid")}）")
            await("write:$uuid")
        }

        @Suppress("DEPRECATION")
        private suspend fun enableNotification(gatt: BluetoothGatt, uuid: UUID) {
            val item = gatt.getService(SERVICE)?.getCharacteristic(uuid) ?: return
            val descriptor = item.getDescriptor(CCC) ?: return
            if (!gatt.setCharacteristicNotification(item, true)) return
            val value = if (item.properties and BluetoothGattCharacteristic.PROPERTY_INDICATE != 0) {
                BluetoothGattDescriptor.ENABLE_INDICATION_VALUE
            } else BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
            val started = if (Build.VERSION.SDK_INT >= 33) {
                gatt.writeDescriptor(descriptor, value) == 0
            } else {
                descriptor.value = value
                gatt.writeDescriptor(descriptor)
            }
            if (started) await("notify:$uuid")
        }

        private fun characteristic(gatt: BluetoothGatt, id: UUID): BluetoothGattCharacteristic =
            gatt.getService(SERVICE)?.getCharacteristic(id) ?: throw IOException("相机缺少所需的蓝牙服务")
    }

    companion object {
        private const val GATT_ERROR = 0x85
        private const val REMOTE_DISCONNECT = 0x13
        const val APP_PROFILE = "LUMIX LUT Creators APP 3.0.1"
        const val CLIENT_NAME = "Shiguang"
        private val SERVICE = UUID.fromString("1fe71b85-8344-4e6a-bf1a-ac7acdb3f8af")
        private val SCAN_SERVICE = UUID.fromString("054ac620-3214-11e6-ac0d-0002a5d5c51b")
        private val WIFI_SSID = UUID.fromString("657edba2-5bc8-42dd-974f-21871d7dbcd1")
        private val WIFI_PASSWORD = UUID.fromString("42d509f7-f122-4816-92d1-5e402d9453cb")
        private val INITIAL = UUID.fromString("239c7203-922f-43e9-bdf1-6d1fedf6f43f")
        private val APP_INFORMATION = UUID.fromString("ed8b1352-5aa7-4155-b7c9-521292dd1932")
        private val FRIENDLY_NAME = UUID.fromString("05a797b6-9c2f-4d18-99a7-fa61a3880bfe")
        private val PAIRING_CONFIRM = UUID.fromString("36f99090-e79b-4060-9ac7-89f3f8bf88d5")
        private val APP_UUID = UUID.fromString("bff12e7f-5944-4eb6-a90f-48d8786157ea")
        private val ACTION_MODE = UUID.fromString("7644371c-1ddc-4b16-832f-f07c322e311b")
        private val AP_STATE = UUID.fromString("dcba3a74-80bc-4919-8ef4-0c9f99cc20dd")
        private val MODE_RESULT = UUID.fromString("6c875728-7636-425e-818a-f1d93a39e075")
        private val FINGERPRINT = UUID.fromString("1be8a9e3-178b-46c4-b6b3-43d4a5311fc1")
        private val CCC = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")
        private val S5II_HOTSPOT = Regex("^(?:(?:LUMIX|PANASONIC|DC)[ _-])?S5M2(?!X).+", RegexOption.IGNORE_CASE)

        internal fun isS5iiHotspot(ssid: String): Boolean = S5II_HOTSPOT.matches(ssid)

        internal fun pairingAdvertisementIdentity(data: ByteArray?): String? {
            if (data?.size != 6) return null
            val serial = data.copyOfRange(2, 6)
            if (serial.all { it.toInt() == 0 }) return null
            return serial.joinToString("") { (it.toInt() and 0xff).toString(16).padStart(2, '0') }
        }

        internal fun advertisedModel(payload: ByteArray): Int? {
            var offset = 0
            while (offset < payload.size) {
                val length = payload[offset].toInt() and 0xff
                val end = offset + 1 + length
                if (length == 0 || end > payload.size) break
                val type = payload[offset + 1].toInt() and 0xff
                if ((type == 8 || type == 9) && length >= 3 && payload[end - 2].toInt() == 10) {
                    return payload[end - 1].toInt() and 0xff
                }
                offset = end
            }
            return null
        }

        internal fun wifiPassphrase(encrypted: ByteArray, challenge: ByteArray): String? {
            if (encrypted.isEmpty() || encrypted.size % 4 != 0 || challenge.size < 4) return null
            val decoded = ByteArray(encrypted.size) { index ->
                val source = index / 4 * 4 + 3 - index % 4
                (encrypted[source].toInt() xor challenge[source % 4].toInt()).toByte()
            }
            val size = decoded[0].toInt() and 0xff
            if (size !in 8..63 || size >= decoded.size) return null
            return decoded.copyOfRange(1, 1 + size).decodeToString()
                .takeIf { password -> password.all { it in ' '..'~' } }
        }

        internal fun registrationValue(value: ByteArray, challenge: ByteArray): ByteArray {
            val padded = (value.size + 3) / 4 * 4
            val encoded = ByteArray(padded + 4) { 0xff.toByte() }
            encoded[0] = value.size.toByte()
            value.copyInto(encoded, destinationOffset = 1)
            encoded.fill(0, fromIndex = value.size + 1, toIndex = padded + 1)
            return ByteArray(encoded.size) { index ->
                (encoded[index / 4 * 4 + 3 - index % 4].toInt() xor challenge[index % 4].toInt()).toByte()
            }
        }

        private fun cameraFingerprint(value: ByteArray): ByteArray {
            val hex = value.decodeToString().filterNot { it.isWhitespace() || it == ':' || it == '\u0000' }
            if (hex.length == 64 && hex.all { it.digitToIntOrNull(16) != null }) {
                return ByteArray(32) { hex.substring(it * 2, it * 2 + 2).toInt(16).toByte() }
            }
            if (value.size == 32) return value
            throw IOException("相机未提供可验证的证书指纹")
        }
    }
}

internal class SavedCameraCertificateChanged(val ssid: String) : IOException("相机证书与保存的记录不一致")
