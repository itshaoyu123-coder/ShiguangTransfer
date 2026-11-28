package com.lumalink.g100d.transport.ui

import android.graphics.Bitmap
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import com.lumalink.g100d.transport.lut.LabCatalogue
import com.lumalink.g100d.transport.lut.LabConnectionException
import com.lumalink.g100d.transport.lut.LabDetail
import com.lumalink.g100d.transport.lut.LabLut
import com.lumalink.g100d.transport.lut.LutLibraryViewModel
import com.lumalink.g100d.transport.lut.WirelessLutViewModel
import com.lumalink.g100d.ui.theme.LocalGradientPalette
import java.io.IOException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withContext

internal enum class LutDestination(val title: String) {
    OFFICIAL("官方 LUT 库"),
    LOCAL("导入本地 LUT"),
    CAMERA("LUT 传输"),
}

@Composable
internal fun LutLibraryPage(
    destination: LutDestination,
    beforePairing: () -> ConnectViewModel.LutConnectionReadiness,
    onNavigate: (LutDestination) -> Unit,
    onDismiss: () -> Unit,
    wireless: WirelessLutViewModel,
    library: LutLibraryViewModel = viewModel(),
) {
    val online = destination == LutDestination.OFFICIAL
    var query by rememberSaveable { mutableStateOf("") }
    var attempt by remember { mutableIntStateOf(0) }
    var entries by remember { mutableStateOf(emptyList<LabLut>()) }
    var loaded by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var cached by remember { mutableStateOf(false) }
    var selectedId by rememberSaveable { mutableStateOf<String?>(null) }
    var queuedFile by rememberSaveable { mutableStateOf<String?>(null) }
    val selected = entries.firstOrNull { it.id == selectedId }
    val ui by library.uiState.collectAsStateWithLifecycle()
    val wirelessState by wireless.ui.collectAsStateWithLifecycle()
    val palette = LocalGradientPalette.current
    BackHandler {
        if (online && selectedId != null) selectedId = null else onDismiss()
    }

    LaunchedEffect(queuedFile, wirelessState.slots, wirelessState.busy) {
        val file = queuedFile ?: return@LaunchedEffect
        if (wirelessState.busy) return@LaunchedEffect
        val slot = wirelessState.slots.firstOrNull { it.writable } ?: return@LaunchedEffect
        queuedFile = null
        wireless.upload(slot.id, file)
    }

    DisposableEffect(online, attempt) {
        val internet = if (online) library.catalogue.keepInternetAvailable() else null
        onDispose { internet?.close() }
    }

    LaunchedEffect(online, attempt) {
        if (!online || loaded) return@LaunchedEffect
        error = null
        if (entries.isEmpty()) {
            entries = withContext(Dispatchers.IO) { library.catalogue.loadCached() }
            cached = entries.isNotEmpty()
        }
        try {
            val showLivePages = !cached
            entries = runInterruptible(Dispatchers.IO) {
                library.catalogue.list { page ->
                    if (showLivePages && !Thread.currentThread().isInterrupted) entries = page
                }
            }
            cached = false
            loaded = true
        } catch (failure: LabConnectionException) {
            error = failure.message
        } catch (_: IOException) {
            error = "暂时无法读取松下 LUT 目录，请重试。"
        } catch (_: org.json.JSONException) {
            error = "松下 LUT 目录返回了无法读取的数据，请重试。"
        }
    }

    Column(
        Modifier.fillMaxSize().background(Brush.verticalGradient(palette.colors())).safeDrawingPadding()
            .padding(horizontal = 18.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text(destination.title, style = MaterialTheme.typography.headlineSmall, modifier = Modifier.weight(1f))
            TextButton(onClick = onDismiss) { Text("返回") }
        }
        if (!online) {
            LocalLutLibrary(
                library = library,
                forCamera = destination == LutDestination.CAMERA,
                beforePairing = beforePairing,
                wireless = wireless,
                openCameraImport = { onNavigate(LutDestination.CAMERA) },
                openOfficialLibrary = { onNavigate(LutDestination.OFFICIAL) },
                queuedFile = queuedFile,
                cancelQueuedFile = { queuedFile = null },
            )
        } else {
            OutlinedTextField(
                value = query, onValueChange = { query = it }, singleLine = true,
                label = { Text("搜索名称或作者") }, modifier = Modifier.fillMaxWidth(),
            )
            if (ui.busy) LinearProgressIndicator(Modifier.fillMaxWidth())
            ui.message?.let { message ->
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(message, Modifier.weight(1f),
                        color = if (ui.isError) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary)
                }
            }
            val errorMessage = error
            if (errorMessage != null) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(errorMessage, modifier = Modifier.weight(1f))
                    TextButton(onClick = { attempt++ }) { Text("重试") }
                }
                if (cached) Text("显示上次加载的目录", style = MaterialTheme.typography.labelMedium)
            } else if (!loaded) {
                LinearProgressIndicator(Modifier.fillMaxWidth())
            }
            val visible = remember(entries, query) {
                val term = query.trim()
                entries.filter { it.title.contains(term, true) || it.author.contains(term, true) }
            }
            if (loaded && visible.isEmpty()) Text(if (query.isBlank()) "目录暂无内容" else "没有找到匹配的 LUT")
            LazyVerticalGrid(
                columns = GridCells.Adaptive(145.dp),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                items(visible, key = { it.id }) { lut ->
                    Card(Modifier.clickable { selectedId = lut.id }) {
                        LabImage(library.catalogue, lut.imagePath, Modifier.fillMaxWidth().aspectRatio(1.5f))
                        Column(Modifier.padding(10.dp), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                            Text(lut.title, maxLines = 2, overflow = TextOverflow.Ellipsis)
                            Text(lut.author, maxLines = 1, overflow = TextOverflow.Ellipsis,
                                style = MaterialTheme.typography.bodySmall)
                        }
                    }
                }
            }
        }
    }

    if (online && selected != null) {
        var detail by remember(selected.id) { mutableStateOf<LabDetail?>(null) }
        var detailError by remember(selected.id) { mutableStateOf(false) }
        var detailAttempt by remember(selected.id) { mutableIntStateOf(0) }
        LaunchedEffect(selected.id, detailAttempt) {
            detailError = false
            try {
                detail = withContext(Dispatchers.IO) { library.catalogue.detail(selected.id) }
            } catch (_: IOException) {
                detailError = true
            }
        }
        AlertDialog(
            onDismissRequest = { selectedId = null },
            title = { Text(selected.title) },
            text = {
                Column(Modifier.heightIn(max = 360.dp).verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    LabImage(library.catalogue, selected.imagePath, Modifier.fillMaxWidth().aspectRatio(1.5f))
                    Text(selected.author)
                    if (ui.busy) LinearProgressIndicator(Modifier.fillMaxWidth())
                    if (ui.isError) ui.message?.let { Text(it, color = MaterialTheme.colorScheme.error) }
                    when {
                        detailError -> TextButton(onClick = { detailAttempt++ }) { Text("重试加载详情") }
                        detail == null -> LinearProgressIndicator(Modifier.fillMaxWidth())
                        else -> detail?.let {
                            if (it.photoStyle.isNotBlank()) Text("照片风格 · ${it.photoStyle}")
                            if (it.overview.isNotBlank()) Text(it.overview)
                            if (!it.hasGrid33) Text("此 LUT 暂无 33 点文件")
                        }
                    }
                }
            },
            confirmButton = {
                val localFile = ui.downloadedByCode[selected.id]?.takeIf { it in ui.files }
                if (localFile != null) {
                    TextButton(
                        enabled = !ui.busy && !wirelessState.busy,
                        onClick = {
                            queuedFile = localFile
                            selectedId = null
                            onNavigate(LutDestination.CAMERA)
                        },
                    ) { Text("导入相机") }
                } else {
                    TextButton(
                        enabled = detail?.hasGrid33 == true && !ui.busy,
                        onClick = { library.downloadCube(selected) },
                    ) { Text("下载到本机") }
                }
            },
            dismissButton = { TextButton(onClick = { selectedId = null }) { Text("返回") } },
        )
    }
}

@Composable
private fun LabImage(catalogue: LabCatalogue, path: String, modifier: Modifier) {
    val bitmap by produceState<Bitmap?>(null, path) {
        value = null
        try {
            value = withContext(Dispatchers.IO) { catalogue.thumbnail(path) }
        } catch (_: IOException) {
            // The catalogue remains usable when a sample image cannot load.
        }
    }
    Box(modifier.background(MaterialTheme.colorScheme.surfaceVariant)) {
        bitmap?.let { Image(it.asImageBitmap(), null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop) }
    }
}
