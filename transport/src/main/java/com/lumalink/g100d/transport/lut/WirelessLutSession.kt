package com.lumalink.g100d.transport.lut

import android.content.Context
import android.os.SystemClock
import com.lumalink.g100d.transport.transfer.JPEG_TAIL_BYTES
import com.lumalink.g100d.transport.transfer.jpegEndOffsetFromEnd
import java.io.IOException
import java.io.OutputStream
import java.net.Proxy
import java.security.MessageDigest
import java.security.cert.CertificateException
import java.security.cert.X509Certificate
import java.util.UUID
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLContext
import javax.net.ssl.X509TrustManager
import okhttp3.ConnectionPool
import okhttp3.HttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONException
import org.json.JSONObject
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext

/**
 * Camera-side LUMIX Lab LUT exchange. Wire reference: Pixelshop protocol report
 * and LumixLutService. This client never shares cookies or trust with other HTTP clients.
 * https://github.com/PixelStudioforEveryone/Pixelshop/blob/main/docs/protocol-reports/01-panasonic-lumix-lab.md
 */
internal class WirelessLutSession private constructor(
    private val wifi: LutWifi,
    private val base: HttpUrl,
    private val http: OkHttpClient,
    private val identity: UUID,
) : AutoCloseable {
    private var token: String? = null
    val wifiLost: Boolean get() = wifi.lost.isCompleted
    suspend fun awaitWifiLoss() = wifi.lost.await()

    suspend fun upload(slot: Int, name: String, cube: ByteArray, onProgress: (Int) -> Unit): List<Slot> {
        val current = slots().singleOrNull { it.id == slot }
        if (current?.writable != true) throw IOException("该槽位已发生变化，请重新读取空槽")
        if (CubeLutValidator.validate(cube.inputStream(), 2..33) != null) throw IOException("机身支持 2 至 33 点的 3D .cube")
        val prepare = json("lut/send-prepare", JSONObject()
            .put("FileSize", cube.size).put("LutId", slot).put("filename", name))
        requireSuccess(prepare, "相机拒绝准备写入")
        val blockSize = prepare.optInt("bufsize").takeIf { it in 1..CubeLutValidator.MAX_BYTES }
            ?: throw IOException("相机返回的分块长度无效")

        var offset = 0
        val deadline = SystemClock.elapsedRealtime() + 120_000
        try {
            while (offset < cube.size) {
                if (SystemClock.elapsedRealtime() >= deadline) throw IOException("写入等待超时")
                val count = minOf(blockSize, cube.size - offset)
                val reply = request("lut/send", cube.toRequestBody(BINARY, offset, count),
                    transferIndex = offset / blockSize)
                requireSuccess(parse(reply), "相机拒绝接收 LUT 数据")
                offset += count
                onProgress(offset * 100 / cube.size)
            }
            // The camera can acknowledge the final chunk before committing it to the LUT library.
            delay(2200)
            val snapshot = slots()
            val saved = snapshot.singleOrNull { it.id == slot }
            if (saved == null || saved.name.isBlank()) throw IOException("槽位仍为空")
            val received = fetchFile(slot)
            if (!MessageDigest.isEqual(received, cube)) {
                com.lumalink.g100d.core.diagnostics.Diagnostics.info(
                    "LUT 槽位 ${slot - 1} 读回 ${received.size} 字节，原文件 ${cube.size} 字节")
                throw LutReadBackMismatch(snapshot, "相机已收录槽位 ${slot - 1}。读回内容与原文件不同，请在机身确认效果。")
            }
            return snapshot
        } catch (error: LutReadBackMismatch) {
            throw error
        } catch (_: LutSessionExpired) {
            throw LutSessionExpired("写入时相机会话失效，请先在机身检查槽位 ${slot - 1}，再重新连接")
        } catch (error: IOException) {
            throw IOException("无法确认写入结果，请在相机 LUT 库检查槽位 ${slot - 1}（${error.message}）", error)
        }
    }

    internal data class Slot(val id: Int, val type: Int, val name: String, val hasNameField: Boolean) {
        val userSlot: Boolean get() = id in 2..40 && type == 3
        val deletable: Boolean get() = userSlot && hasNameField && name.isNotBlank()
        val writable: Boolean get() = userSlot && hasNameField && name.isBlank()
    }

    fun download(slot: Slot): ByteArray {
        val current = slots().singleOrNull { it.id == slot.id }
        if (current == null || !current.userSlot || current.name.isBlank() || current.name != slot.name) {
            throw IOException("相机槽位已变化，请刷新列表")
        }
        return fetchFile(slot.id)
    }

    suspend fun delete(slot: Slot): List<Slot> {
        if (!slot.deletable || slots().singleOrNull { it.id == slot.id } != slot) {
            throw IOException("相机槽位已变化，请刷新列表后重新选择")
        }
        try {
            requireSuccess(json("lut/delete", JSONObject().put("LutId", slot.id)), "相机拒绝删除 LUT")
            val snapshot = slots()
            if (snapshot.singleOrNull { it.id == slot.id }?.writable == true) return snapshot
        } catch (_: LutSessionExpired) {
            throw LutSessionExpired("删除时会话失效。请重新连接后检查槽位 ${slot.id - 1}")
        } catch (error: IOException) {
            throw IOException("无法确认删除结果，请刷新并检查槽位 ${slot.id - 1}（${error.message}）", error)
        }
        throw IOException("相机未确认槽位 ${slot.id - 1} 已清空，请刷新列表")
    }

    fun rename(slot: Slot, name: String): List<Slot> {
        if (!validCameraLutName(name)) throw IOException("请输入可打印的英文、数字或符号")
        if (!slot.deletable || slots().singleOrNull { it.id == slot.id } != slot) {
            throw IOException("相机槽位已变化，请刷新列表后重新选择")
        }
        requireSuccess(json("lut/rename", JSONObject().put("LutId", slot.id).put("LutRename", name)),
            "相机拒绝修改 LUT 名称")
        return slots()
    }

    internal data class RearrangeResult(val slots: List<Slot>, val confirmed: Boolean)

    fun rearrange(source: Slot, target: Slot): RearrangeResult {
        if (!source.deletable || !target.userSlot || !target.hasNameField || source.id == target.id) {
            throw IOException("请选择有效的相机自定义 LUT 槽位")
        }
        val before = slots()
        if (before.singleOrNull { it.id == source.id } != source || before.singleOrNull { it.id == target.id } != target) {
            throw IOException("相机槽位已变化，请刷新后再排序")
        }
        val submission = try {
            requireSuccess(json("lut/rearrange", JSONObject()
                .put("PrimeId", source.id).put("DestinationId", target.id)), "相机拒绝调整 LUT 顺序")
            null
        } catch (error: IOException) {
            error
        }
        val observed = try {
            slots()
        } catch (error: IOException) {
            throw IOException("无法读回槽位，请刷新相机 LUT 确认顺序", submission ?: error)
        }
        val originalNames = before.filter { it.userSlot }.map { it.name }.sorted()
        val visibleNames = observed.filter { it.userSlot }.map { it.name }.sorted()
        val atDestination = observed.singleOrNull { it.id == target.id }?.name == source.name
        val changed = observed != before
        if (submission != null && !changed) {
            throw IOException("机身顺序未改变（${submission.message}）", submission)
        }
        return RearrangeResult(observed, atDestination && originalNames == visibleNames && (changed || submission == null))
    }

    private fun fetchFile(id: Int): ByteArray =
        request("lut/file", JSONObject().put("LutId", id).toString().toRequestBody(JSON),
            accept = "application/octet-stream", limit = CubeLutValidator.MAX_BYTES)

    fun slots(): List<Slot> {
        val array = json("lut/info", JSONObject()).optJSONArray("DataList")
            ?: throw IOException("相机未返回 LUT 槽位")
        val result = List(array.length()) { index ->
            val item = array.optJSONObject(index) ?: throw IOException("相机槽位数据无效")
            Slot(item.optInt("LutId", -1), item.optInt("LutType", -1),
                if (item.isNull("LutName")) "" else item.optString("LutName"), item.has("LutName"))
        }
        if (result.isEmpty() || result.map { it.id }.toSet().size != result.size) {
            throw IOException("相机槽位清单不完整")
        }
        return result.sortedBy(Slot::id)
    }

    internal data class PhotoEntry(
        val id: String,
        val name: String,
        val type: Int,
        val size: Long,
        val rawSize: Long,
        val captureTime: Long?,
    ) {
        val canSaveJpeg: Boolean get() = id.isNotBlank() && type in 2..3 && size >= 4
    }

    internal data class PhotoDirectory(val card: Int, val count: Int?, val entries: List<PhotoEntry>)

    private var selectedPhotoCard: Int? = null

    private fun selectPhotoCard(card: Int) {
        require(card in 1..2)
        val selected = JSONObject().put("CurrentSd", "SD$card")
        selectedPhotoCard = null
        galleryJson("current-sd", selected.toString().toRequestBody(JSON), dataRequired = false)
        selectedPhotoCard = card
    }

    fun photoDirectory(card: Int, before: Int? = null): PhotoDirectory {
        return try {
            readPhotoDirectory(card, before)
        } catch (failure: IOException) {
            if (before != null || (failure !is LutSessionExpired &&
                    (failure as? CameraBusinessError)?.status != 403)) throw failure
            com.lumalink.g100d.core.diagnostics.Diagnostics.warn(
                "Lab SD$card 目录被拒绝（${failure.message}），在现有热点上重新认证一次")
            authenticate()
            readPhotoDirectory(card, null)
        }
    }

    private fun galleryJson(step: String, body: RequestBody, dataRequired: Boolean = true): JSONObject {
        return try {
            parse(request("media/gallery/$step", body), dataRequired)
        } catch (error: CameraBusinessError) {
            throw CameraBusinessError(error.status, "目录 $step 返回 ${error.status}")
        }
    }

    private fun readPhotoDirectory(card: Int, before: Int?): PhotoDirectory {
        // Wire reference: Pixelshop LumixImportPrototype, /media/gallery and /media/image.
        if (before == null || selectedPhotoCard != card) selectPhotoCard(card)
        val count = before ?: try {
            galleryJson("count", "".toRequestBody(JSON)).optInt("Count", -1).takeIf { it >= 0 }
        } catch (error: LutSessionExpired) {
            throw error
        } catch (error: IOException) {
            com.lumalink.g100d.core.diagnostics.Diagnostics.warn("Lab 图传目录计数：${error.message}")
            null
        }
        if (count == 0) return PhotoDirectory(card, count, emptyList())
        val limit = minOf(count ?: 50, 50)
        val query = JSONObject().put("StartIndex", ((count ?: 0) - limit).coerceAtLeast(0))
            .put("Limit", limit).put("Rating", JSONObject.NULL)
        val page = galleryJson("info", query.toString().toRequestBody(JSON))
        val entries = page.optJSONArray("DataList") ?: throw IOException("Lab 图传目录缺少清单")
        val dateFormats = if (before == null) linkedSetOf<String>() else null
        val photos = List(entries.length()) { index ->
            val item = entries.optJSONObject(index) ?: throw IOException("Lab 图传目录条目格式无效")
            val id = if (item.isNull("ImageId")) "" else item.optString("ImageId")
            val name = (if (item.isNull("OriginalFileName")) "" else item.optString("OriginalFileName"))
                .ifBlank { id.ifBlank { "未命名文件" } }
            val precise = item.optString("DateWithMs", "")
            val date = item.optString("Date", "")
            val time = item.optString("Time", "")
            val captureTime = labCaptureDate(precise, date, time)
            if (captureTime == null && dateFormats != null && dateFormats.size < 3) {
                dateFormats += listOf(precise, date, time).joinToString("/") { value ->
                    value.take(32).map { ch -> if (ch in "-:.,/ +TZ") ch else '#' }.joinToString("")
                        .ifEmpty { "empty" }
                }
            }
            PhotoEntry(id, name, item.optInt("Type"), item.optLong("Size"), item.optLong("RawSize"), captureTime)
        }
        if (!dateFormats.isNullOrEmpty()) {
            com.lumalink.g100d.core.diagnostics.Diagnostics.info(
                "Lab SD$card 目录日期样式 DateWithMs/Date/Time：${dateFormats.joinToString(" | ")}")
        }
        return PhotoDirectory(card, count, photos.asReversed())
    }

    fun photoThumbnail(card: Int, photo: PhotoEntry): ByteArray {
        if (selectedPhotoCard != card) selectPhotoCard(card)
        val payload = JSONObject().put("ImageId", photo.id).put("ThumbnailCategory", 1)
        return request("media/gallery/thumbnail", payload.toString().toRequestBody(JSON),
            accept = "binary/octet-stream", limit = 2 * 1024 * 1024)
    }

    fun savePhoto(card: Int, photo: PhotoEntry, raw: Boolean, destination: OutputStream) {
        val size = if (raw) photo.rawSize else photo.size
        require(size >= 4 && photo.id.isNotBlank())
        require(raw || photo.canSaveJpeg)
        val auth = token ?: throw LutSessionExpired()
        if (selectedPhotoCard != card) selectPhotoCard(card)
        val payload = JSONObject().put("ImageId", photo.id).put("Type", if (raw) 1 else 2).put("ImageSize", 1)
        val url = base.newBuilder().encodedPath("/media/image").build()
        val client = http.newBuilder().callTimeout(0, TimeUnit.SECONDS).build()
        val buffer = ByteArray(64 * 1024)
        var offset = 0L
        val jpegTail = if (raw) null else ByteArray(minOf(size, JPEG_TAIL_BYTES.toLong()).toInt())
        val tailStart = size - (jpegTail?.size ?: 0)
        while (offset < size) {
            val end = offset + minOf(16L * 1024 * 1024, size - offset) - 1
            val request = Request.Builder().url(url)
                .header("Authorization", "'Bearer $auth'")
                .header("Accept", "binary/octet-stream")
                .header("Range", "bytes=$offset-$end")
                .post(payload.toString().toRequestBody(BINARY)).build()
            client.newCall(request).execute().use { response ->
                if (response.code == 401 || response.code == 403) selectedPhotoCard = null
                if (response.code == 401) throw LutSessionExpired()
                val boundary = when (response.code) {
                    206 -> {
                        val range = response.header("Content-Range")
                        if (range != "bytes $offset-$end/${size}") {
                            throw IOException("相机返回了不匹配的原片分段范围")
                        }
                        end + 1
                    }
                    200 -> {
                        if (offset != 0L) throw IOException("相机忽略了续传范围")
                        size
                    }
                    else -> throw IOException("相机下载原片返回 HTTP ${response.code}")
                }
                val source = response.body?.source() ?: throw IOException("相机没有返回原片")
                if (!raw && offset == 0L && (!source.request(3) || source.buffer[0] != 0xff.toByte() ||
                    source.buffer[1] != 0xd8.toByte() || source.buffer[2] != 0xff.toByte())
                ) throw IOException("相机返回的文件不是 JPEG")
                while (offset < boundary) {
                    val chunk = source.read(buffer, 0, minOf(buffer.size.toLong(), boundary - offset).toInt())
                    if (chunk < 0) throw IOException("原片提前结束（收到 $offset 字节，目录标注 ${size} 字节）")
                    destination.write(buffer, 0, chunk)
                    if (jpegTail != null && offset + chunk > tailStart) {
                        val copyFrom = maxOf(offset, tailStart)
                        buffer.copyInto(
                            jpegTail, destinationOffset = (copyFrom - tailStart).toInt(),
                            startIndex = (copyFrom - offset).toInt(), endIndex = chunk,
                        )
                    }
                    offset += chunk
                }
                if (!source.exhausted()) throw IOException("相机返回了超出预期的原片数据")
            }
        }
        if (jpegTail != null && jpegEndOffsetFromEnd(jpegTail) == null) {
            throw IOException("JPEG 原片尾部未找到结束标记")
        }
    }

    private fun json(path: String, body: JSONObject): JSONObject =
        parse(request(path, body.toString().toRequestBody(JSON)))

    private fun parse(bytes: ByteArray, dataRequired: Boolean = true): JSONObject {
        val reply = try {
            JSONObject(bytes.decodeToString())
        } catch (error: JSONException) {
            throw IOException("相机返回了无效的 JSON 响应", error)
        }
        val status = reply.optJSONObject("Header")?.optInt("ResponseCode", 200) ?: 200
        if (status == 401) throw LutSessionExpired()
        if (status != 200) throw CameraBusinessError(status, "相机返回业务错误 $status")
        return reply.optJSONObject("Data")
            ?: if (!dataRequired && reply.optJSONObject("Header")?.has("ResponseCode") == true) JSONObject()
            else throw IOException("相机响应缺少数据")
    }

    private fun requireSuccess(result: JSONObject, message: String) {
        if (result.optInt("Result", -1) != 0) throw IOException(message)
    }

    private fun request(
        path: String,
        body: RequestBody,
        accept: String = "application/json",
        transferIndex: Int? = null,
        limit: Int = 128 * 1024,
        includeToken: Boolean = true,
    ): ByteArray {
        val builder = Request.Builder().url(base.newBuilder().encodedPath("/$path").build())
            .header("Accept", accept).post(body)
        if (includeToken) token?.let { builder.header("Authorization", "'Bearer $it'") }
        transferIndex?.let { builder.header("transID", it.toString()) }
        http.newCall(builder.build()).execute().use { response ->
            if (response.code == 401 && token != null) throw LutSessionExpired()
            if (!response.isSuccessful) throw CameraBusinessError(response.code, "相机返回 HTTP ${response.code}（$path）")
            val source = response.body?.source() ?: throw IOException("相机未返回数据（$path）")
            if (source.request(limit.toLong() + 1)) throw IOException("相机响应过大（$path）")
            return source.readByteArray()
        }
    }

    private fun authenticate() {
        selectedPhotoCard = null
        val body = JSONObject().put("AppInfo", LutCameraBluetooth.APP_PROFILE)
            .put("FriendlyName", LutCameraBluetooth.CLIENT_NAME)
            .put("Uuid", identity.toString().replace("-", "")).toString().toRequestBody(JSON)
        val fresh = parse(request("auth", body, includeToken = false)).optString("AuthToken")
        if (fresh.isBlank()) throw IOException("相机未建立 Lab 会话")
        token = fresh
    }

    override fun close() {
        token = null
        http.connectionPool.evictAll()
        wifi.close()
    }

    internal data class Registration(
        val ssid: String,
        val host: String,
        val identity: UUID,
        val fingerprint: ByteArray,
        val expiresAt: Long,
        val cameraKey: String? = null,
    )

    internal data class SavedCamera(val ssid: String, val pin: String, val cameraKey: String?)

    internal class PreparedWifi(
        val registration: Registration,
        val passphrase: String?,
        private val bluetooth: LutCameraBluetooth.Pairing?,
    ) : AutoCloseable {
        val registrationUnconfirmed: Boolean get() = bluetooth?.registrationUnconfirmed == true
        override fun close() { bluetooth?.close() }
    }

    companion object {
        private val JSON = "application/json".toMediaType()
        private val BINARY = "application/octet-stream".toMediaType()

        private fun preferences(context: Context) =
            context.getSharedPreferences("wireless_lut", Context.MODE_PRIVATE)

        fun savedCameras(context: Context): List<SavedCamera> =
            preferences(context).getStringSet("verified_cameras", emptySet()).orEmpty().mapNotNull { record ->
                val ssid = record.substringBefore('|')
                val metadata = record.substringAfter('|', "")
                val pin = metadata.substringBefore('|')
                val key = metadata.substringAfter('|', "").takeIf(::isStableCameraKey)
                if (LutCameraBluetooth.isS5iiHotspot(ssid) && decodePin(pin)?.size == 32) SavedCamera(ssid, pin, key)
                else null
            }.sortedBy { it.ssid }

        fun rememberCamera(context: Context, camera: Registration) {
            if (!LutCameraBluetooth.isS5iiHotspot(camera.ssid)) return
            val pin = android.util.Base64.encodeToString(camera.fingerprint, android.util.Base64.NO_WRAP)
            val existing = savedCameras(context)
            val key = camera.cameraKey?.takeIf(::isStableCameraKey)
                ?: existing.firstOrNull { it.ssid == camera.ssid && it.pin == pin }?.cameraKey
            val stored = (existing.filterNot { it.ssid == camera.ssid }
                + SavedCamera(camera.ssid, pin, key))
                .map { "${it.ssid}|${it.pin}|${it.cameraKey.orEmpty()}" }.toSet()
            preferences(context).edit().putStringSet("verified_cameras", stored).apply()
        }

        private fun isStableCameraKey(value: String): Boolean =
            value.length == 8 && value.all { it in '0'..'9' || it.lowercaseChar() in 'a'..'f' }

        private fun decodePin(pin: String): ByteArray? =
            runCatching { android.util.Base64.decode(pin, android.util.Base64.NO_WRAP) }.getOrNull()

        fun savedWifi(context: Context, saved: SavedCamera): PreparedWifi? {
            val identity = preferences(context).getString("identity", null)?.let(UUID::fromString) ?: return null
            val pin = decodePin(saved.pin)?.takeIf { it.size == 32 } ?: return null
            return PreparedWifi(Registration(saved.ssid, "192.168.54.1", identity,
                pin, SystemClock.elapsedRealtime() + 180_000), null, null)
        }

        suspend fun prepareWifi(
            context: Context,
            register: Boolean = true,
            saved: SavedCamera? = null,
            expectedSsid: String? = null,
            confirmCertificateChange: suspend (String) -> Boolean = { false },
            onStage: (String) -> Unit,
        ): PreparedWifi {
            val prefs = preferences(context)
            val identity = prefs.getString("identity", null)?.let(UUID::fromString)
                ?: if (register) UUID.randomUUID().also { prefs.edit().putString("identity", it.toString()).apply() }
                else throw IOException("这次安装还没有相机配对记录，请先配对")
            val bluetooth = LutCameraBluetooth(context)
            val targetKey = expectedSsid?.let { ssid -> savedCameras(context).firstOrNull { it.ssid == ssid }?.cameraKey }
            val pairing = if (register) bluetooth.register(identity, expectedSsid, targetKey, onStage)
                else bluetooth.reconnect(identity, saved?.ssid, saved?.let { decodePin(it.pin) }, saved?.cameraKey,
                    confirmCertificateChange, onStage)
            if (expectedSsid != null && pairing.ssid != expectedSsid) {
                pairing.close()
                throw IOException("找到的相机不是 $expectedSsid，请让目标相机进入配对页面后重试")
            }
            return PreparedWifi(Registration(pairing.ssid, "192.168.54.1", identity,
                pairing.fingerprint, SystemClock.elapsedRealtime() + 180_000, pairing.cameraKey), pairing.passphrase, pairing)
        }

        suspend fun connect(
            context: Context,
            prepared: PreparedWifi,
            manual: Boolean,
            onHotspotJoined: () -> Unit,
        ): WirelessLutSession {
            val registration = prepared.registration
            if (registration.expiresAt <= SystemClock.elapsedRealtime()) throw IOException("相机热点信息已超时，请选择已配对相机重新连接")
            val fingerprint = registration.fingerprint
            val trust = object : X509TrustManager {
                override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
                override fun checkClientTrusted(chain: Array<X509Certificate>, authType: String) {
                    throw CertificateException("Client certificate is unsupported")
                }
                override fun checkServerTrusted(chain: Array<X509Certificate>, authType: String) {
                    val leaf = chain.firstOrNull() ?: throw CertificateException("Camera did not send a certificate")
                    val digest = MessageDigest.getInstance("SHA-256").digest(leaf.encoded)
                    if (!MessageDigest.isEqual(digest, fingerprint)) throw CertificateException("Camera fingerprint changed")
                }
            }
            val tls = SSLContext.getInstance("TLS").apply { init(null, arrayOf(trust), null) }
            val wifi = LutWifi.open(context, registration.ssid, registration.host,
                if (manual) null else prepared.passphrase)
            onHotspotJoined()
            val http = OkHttpClient.Builder().socketFactory(wifi.network.socketFactory)
                .sslSocketFactory(tls.socketFactory, trust)
                // The AP uses an IP address and a self-signed certificate. The BLE pin authenticates the peer.
                .hostnameVerifier { host, _ -> host == registration.host }
                .proxy(Proxy.NO_PROXY).followRedirects(false).followSslRedirects(false)
                .retryOnConnectionFailure(false).protocols(listOf(Protocol.HTTP_1_1))
                .connectionPool(ConnectionPool(1, 1, TimeUnit.MINUTES))
                .connectTimeout(8, TimeUnit.SECONDS).readTimeout(12, TimeUnit.SECONDS)
                .writeTimeout(12, TimeUnit.SECONDS).callTimeout(18, TimeUnit.SECONDS).build()
            val base = HttpUrl.Builder().scheme("https").host(registration.host).build()
            val session = WirelessLutSession(wifi, base, http, registration.identity)
            try {
                withContext(Dispatchers.IO) { session.authenticate() }
                return session
            } catch (error: Exception) {
                session.close()
                if (error is IOException) {
                    throw IOException("已加入热点，但 LUT 握手失败：${error.message ?: "无响应"}", error)
                }
                throw error
            }
        }
    }
}

private class CameraBusinessError(val status: Int, message: String) : IOException(message)

internal class LutReadBackMismatch(val slots: List<WirelessLutSession.Slot>, message: String) : IOException(message)

internal class LutSessionExpired(message: String = "相机 LUT 会话已失效，请重新连接") : IOException(message)

internal fun validCameraLutName(name: String): Boolean = name.isNotBlank() && name.all { it in ' '..'~' }
