package com.lumalink.g100d.transport.lut

import com.lumalink.g100d.protocol.*
import java.io.IOException
import java.io.OutputStream
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runInterruptible

internal class LabGalleryProtocol(
    private val session: WirelessLutSession,
    private val cameraKey: String,
) : CameraGalleryProtocol {
    override val baseUrl = "https://192.168.54.1"
    val model = CameraModel("DC-S5M2")
    private data class Entry(val card: Int, val photo: WirelessLutSession.PhotoEntry, val raw: Boolean)
    private val entries = ConcurrentHashMap<String, Entry>()
    @Volatile var card = 1
        private set
    @Volatile private var preparedPage: WirelessLutSession.PhotoDirectory? = null

    suspend fun probeCard(target: Int): WirelessLutSession.PhotoDirectory? =
        CameraAccessGate.withGalleryCamera {
            runInterruptible(Dispatchers.IO) { session.photoDirectory(target) }
        }

    fun activateCard(page: WirelessLutSession.PhotoDirectory) {
        preparedPage = page
        card = page.card
    }

    override suspend fun handshake() = LumixResult.Success(model)
    override suspend fun readStatus() = LumixResult.Failure(LumixError.Unsupported("Lab camera status"))
    override suspend fun capabilities() = setOf(LumixCapability.BROWSE, LumixCapability.THUMBNAIL, LumixCapability.DOWNLOAD)
    override suspend fun readModel() = model
    override suspend fun readContentInfo() = LumixResult.Failure(LumixError.Unsupported("Lab content info"))
    override suspend fun requestCameraAccess(onStatus: (String) -> Unit) = LumixResult.Success(null)
    override suspend fun enterPlaybackMode() = LumixResult.Success(Unit)
    override suspend fun prepareTransferAccess(allowUserAccessRequest: Boolean, forceReauthorize: Boolean) = LumixResult.Success(Unit)
    override suspend fun openPreviewConnection(file: CameraFile, rangeEnd: Long?) =
        LumixResult.Failure(LumixError.Unsupported("Legacy preview connection"))
    override suspend fun openFileConnection(file: CameraFile, rangeStart: Long?, rangeEnd: Long?) =
        LumixResult.Failure(LumixError.Unsupported("Legacy download connection"))
    override suspend fun browse(directory: String) = browseNewest(onProgress = {})

    override suspend fun browseNewest(
        resume: Boolean,
        beforePage: suspend () -> Unit,
        onProgress: suspend (CameraBrowseProgress) -> Unit,
    ): LumixResult<List<CameraFile>> {
        val selectedCard = card
        val files = linkedMapOf<String, CameraFile>()
        var remaining: Int? = null
        var scanned = 0
        var total: Int? = null
        try {
            do {
                beforePage()
                val cursor = remaining
                val cached = preparedPage?.takeIf { cursor == null && it.card == selectedCard }
                if (cached != null) preparedPage = null
                val page = cached ?: CameraAccessGate.withScanCamera {
                    runInterruptible(Dispatchers.IO) { session.photoDirectory(selectedCard, cursor) }
                } ?: run {
                    kotlinx.coroutines.delay(80)
                    null
                }
                if (page == null) continue
                if (cursor == null) total = page.count
                val records = page.entries
                if (records.isEmpty() && (page.count ?: 0) > 0) throw IOException("相机返回了空的照片页")
                for (photo in records) {
                    if (photo.canSaveJpeg) addFile(files, selectedCard, photo, raw = false)
                    if (photo.id.isNotBlank() && photo.type in setOf(1, 3, 7) && photo.rawSize >= 4) {
                        addFile(files, selectedCard, photo, raw = true)
                    }
                }
                scanned += records.size
                remaining = page.count?.let { (it - 50).coerceAtLeast(0) } ?: 0
                onProgress(CameraBrowseProgress(files.values.toList(), total, scanned, complete = remaining == 0))
            } while (remaining != 0)
            return LumixResult.Success(files.values.toList())
        } catch (error: IOException) {
            com.lumalink.g100d.core.diagnostics.Diagnostics.warn(
                "Lab SD$selectedCard 目录失败，已读 $scanned 项：${error.message}")
            return LumixResult.Failure(LumixError.Offline(error.message ?: "Lab 照片读取失败", error))
        }
    }

    private fun addFile(files: MutableMap<String, CameraFile>, card: Int, photo: WirelessLutSession.PhotoEntry, raw: Boolean) {
        val path = "/lab/$cameraKey/SD$card/${android.net.Uri.encode(photo.id)}/${if (raw) "raw" else "jpg"}"
        entries[path] = Entry(card, photo, raw)
        val extension = if (raw) "RW2" else "JPG"
        val stem = photo.name.substringAfterLast('/').substringAfterLast('\\').substringBeforeLast('.')
            .filter { it >= ' ' }.take(100).ifBlank { "LUMIX" }
        files[path] = CameraFile(path, "$stem.$extension", if (raw) photo.rawSize else photo.size,
            capturedAtEpochSeconds = photo.captureTime,
            kind = if (raw) MediaKind.RAW else MediaKind.JPEG, thumbnailPath = "$path/thumb")
    }

    suspend fun preview(file: CameraFile, maxBytes: Int): ByteArray? {
        val thumbnail = file.path.endsWith("/thumb")
        val entry = entries[file.path.removeSuffix("/thumb")] ?: return null
        return try {
            runInterruptible(Dispatchers.IO) {
                if (thumbnail) session.photoThumbnail(entry.card, entry.photo)
                else if (entry.raw || entry.photo.size > maxBytes) null
                else java.io.ByteArrayOutputStream().use { output ->
                    session.savePhoto(entry.card, entry.photo, false, output)
                    output.toByteArray()
                }
            }
        } catch (_: IOException) {
            null
        }
    }

    fun save(file: CameraFile, destination: OutputStream) {
        val entry = entries[file.path] ?: throw IOException("此照片不在当前相机会话，请重新选择")
        if (file.sizeBytes != (if (entry.raw) entry.photo.rawSize else entry.photo.size)) {
            throw IOException("相机原片大小已发生变化，请重新选择")
        }
        session.savePhoto(entry.card, entry.photo, entry.raw, destination)
    }
}
