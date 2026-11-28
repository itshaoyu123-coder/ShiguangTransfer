package com.lumalink.g100d.transport.lut

import android.app.Application
import android.content.ContentResolver
import android.net.Uri
import android.provider.OpenableColumns
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import java.io.File
import java.io.IOException
import java.io.InputStream
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal data class LutLibraryState(
    val files: List<String> = emptyList(),
    val busy: Boolean = false,
    val message: String? = null,
    val isError: Boolean = false,
    val downloadedByCode: Map<String, String> = emptyMap(),
)

internal class LutLibraryViewModel(application: Application) : AndroidViewModel(application) {
    val catalogue = LabCatalogue(application)
    private val resolver = application.contentResolver
    private val preferences = application.getSharedPreferences("lut_library", android.content.Context.MODE_PRIVATE)
    private val directory = File(application.filesDir, "luts")
    private val mutableState = MutableStateFlow(LutLibraryState())
    val uiState: StateFlow<LutLibraryState> = mutableState.asStateFlow()

    init {
        val initial = mutableState.value
        viewModelScope.launch {
            val loaded = withContext(Dispatchers.IO) {
                LutLibraryState(files = cubeFiles().map { it.name })
            }
            mutableState.compareAndSet(initial, loaded)
        }
    }

    fun deleteLocal(name: String) = runOperation("无法删除本机 LUT") {
        synchronized(storageLock) {
            val file = cubeFiles().firstOrNull { it.name == name }
            if (file == null || !file.delete()) throw IOException("无法删除本机 LUT")
        }
        OperationResult("已删除本机 LUT · $name")
    }

    fun moveLocal(name: String, target: String) = runOperation("无法保存 LUT 顺序") {
        synchronized(storageLock) {
            val names = cubeFiles().map { it.name }.toMutableList()
            val from = names.indexOf(name)
            val to = names.indexOf(target)
            if (from >= 0 && to >= 0 && from != to) {
                names.add(to, names.removeAt(from))
                if (!preferences.edit().putString("order", org.json.JSONArray(names).toString()).commit()) {
                    throw IOException("无法保存 LUT 顺序")
                }
            }
        }
        OperationResult("本机 LUT 顺序已保存")
    }

    fun importCube(uri: Uri) = runOperation("无法读取或保存文件，请重新选择 .cube 文件") {
        if (uri.scheme != ContentResolver.SCHEME_CONTENT) {
            return@runOperation OperationResult("请通过系统文件选择器打开 .cube 文件", isError = true)
        }
        importFromDocument(uri)
    }

    fun exportCube(name: String, uri: Uri) = runOperation("保存失败，请检查存储位置后重试") {
        val source = cubeFiles().firstOrNull { it.name == name }
            ?: return@runOperation OperationResult("找不到这个 LUT，请重新导入", isError = true)
        if (uri.scheme != ContentResolver.SCHEME_CONTENT) {
            return@runOperation OperationResult("无法使用所选的保存位置", isError = true)
        }

        source.inputStream().use { input ->
            val output = resolver.openOutputStream(uri, "wt") ?: throw IOException("No output stream")
            output.use { input.copyTo(it) }
        }
        OperationResult("已将 LUT 保存到所选位置")
    }

    fun downloadCube(lut: LabLut) = runOperation("下载失败，请检查网络后重试", lut.id) {
        saveCube("${lut.title}.cube") { catalogue.download(lut.id).inputStream() }
    }

    suspend fun saveFromCamera(name: String, bytes: ByteArray): String {
        val originalName = if (name.endsWith(".cube", ignoreCase = true)) name else "$name.cube"
        val result = withContext(Dispatchers.IO) {
            saveCube(originalName, 2..33) { bytes.inputStream() }
        }
        if (result.isError) throw IOException(result.text)
        val names = withContext(Dispatchers.IO) { cubeFiles().map { it.name } }
        mutableState.update { it.copy(files = names) }
        return result.text
    }

    fun clearMessage() {
        mutableState.value = mutableState.value.copy(message = null, isError = false)
    }

    private fun runOperation(errorMessage: String, catalogueId: String? = null, action: () -> OperationResult) {
        val previous = mutableState.value
        if (previous.busy) return
        mutableState.value = previous.copy(busy = true, message = null, isError = false)
        viewModelScope.launch {
            mutableState.value = withContext(Dispatchers.IO) {
                try {
                    val result = action()
                    val downloaded = if (catalogueId != null && result.fileName != null) {
                        previous.downloadedByCode + (catalogueId to result.fileName)
                    } else previous.downloadedByCode
                    previous.copy(
                        files = cubeFiles().map { it.name },
                        busy = false,
                        message = result.text,
                        isError = result.isError,
                        downloadedByCode = downloaded,
                    )
                } catch (error: LabConnectionException) {
                    previous.copy(busy = false, message = error.message ?: errorMessage, isError = true)
                } catch (_: IOException) {
                    previous.copy(busy = false, message = errorMessage, isError = true)
                } catch (_: SecurityException) {
                    previous.copy(busy = false, message = errorMessage, isError = true)
                } catch (_: IllegalArgumentException) {
                    previous.copy(busy = false, message = errorMessage, isError = true)
                }
            }
        }
    }

    private fun importFromDocument(uri: Uri): OperationResult {
        val displayName = resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
            ?.use { cursor ->
                val index = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                if (index >= 0 && cursor.moveToFirst()) cursor.getString(index)?.trim() else null
            }
        if (!displayName.isNullOrEmpty() && !displayName.endsWith(".cube", ignoreCase = true)) {
            return OperationResult("请选择扩展名为 .cube 的文件", isError = true)
        }
        return saveCube(displayName.orEmpty()) {
            resolver.openInputStream(uri) ?: throw IOException("No input stream")
        }
    }

    private fun saveCube(displayName: String, acceptedGrid: IntRange = 33..33, open: () -> InputStream): OperationResult {
        val stem = displayName.dropLast(5)
            .filterNot { it.isISOControl() || it in "/\\:*?\"<>|" }
            .take(48).trim().trim('.').ifBlank { "LUT" }

        if (!directory.isDirectory && !directory.mkdirs() && !directory.isDirectory) {
            throw IOException("Cannot create LUT directory")
        }
        val staged = File.createTempFile("import-", ".tmp", directory)
        try {
            val source = open()
            val copied = source.use { input ->
                staged.outputStream().use copy@{ output ->
                    val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
                    var total = 0
                    var count = input.read(buffer)
                    while (count != -1) {
                        if (count == 0) throw IOException("Input stream made no progress")
                        total += count
                        if (total > CubeLutValidator.MAX_BYTES) return@copy false
                        output.write(buffer, 0, count)
                        count = input.read(buffer)
                    }
                    true
                }
            }
            if (!copied) return OperationResult("LUT 文件超过 8 MB", isError = true)

            val issue = staged.inputStream().use { CubeLutValidator.validate(it, acceptedGrid) }
            when (issue) {
                CubeLutIssue.NOT_33_POINT -> return OperationResult(
                    if (acceptedGrid.first == 33) "仅支持 33 点 3D .cube LUT" else "机身文件不是 2 至 33 点的 3D .cube",
                    isError = true,
                )
                CubeLutIssue.MALFORMED -> return OperationResult("文件格式错误或 LUT 数据不完整", isError = true)
                CubeLutIssue.TOO_LARGE -> return OperationResult("LUT 文件或数据行过长", isError = true)
                null -> Unit
            }
            return commit(staged, stem)
        } finally {
            staged.delete()
        }
    }

    private fun commit(staged: File, stem: String): OperationResult = synchronized(storageLock) {
        var destination = File(directory, "$stem.cube")
        var suffix = 2
        while (destination.exists()) {
            if (destination.hasSameBytes(staged)) {
                return@synchronized OperationResult("已在 LUT 库中 · ${destination.name}", fileName = destination.name)
            }
            destination = File(directory, "$stem (${suffix++}).cube")
        }
        if (!staged.renameTo(destination)) throw IOException("Cannot save LUT")
        OperationResult("已导入 · ${destination.name}", fileName = destination.name)
    }

    private fun cubeFiles(): List<File> {
        val order = runCatching {
            val stored = org.json.JSONArray(preferences.getString("order", "[]") ?: "[]")
            List(stored.length()) { stored.getString(it) }.withIndex().associate { it.value to it.index }
        }.getOrDefault(emptyMap())
        return directory.listFiles { file -> file.isFile && file.extension.equals("cube", ignoreCase = true) }
            .orEmpty().sortedWith(compareBy<File> { order[it.name] ?: Int.MAX_VALUE }.thenBy { it.name.lowercase() })
    }

    private fun File.hasSameBytes(other: File): Boolean {
        if (length() != other.length()) return false
        return inputStream().buffered().use { first ->
            other.inputStream().buffered().use { second ->
                var byte = first.read()
                while (byte == second.read()) {
                    if (byte == -1) return true
                    byte = first.read()
                }
                false
            }
        }
    }

    private data class OperationResult(val text: String, val isError: Boolean = false, val fileName: String? = null)

    private companion object {
        val storageLock = Any()
    }
}
