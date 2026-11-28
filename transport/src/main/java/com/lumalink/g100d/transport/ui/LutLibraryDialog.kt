package com.lumalink.g100d.transport.ui

import androidx.compose.animation.core.animate
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.ui.zIndex
import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.gestures.detectDragGesturesAfterLongPress
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.lumalink.g100d.transport.lut.LutLibraryViewModel
import com.lumalink.g100d.transport.lut.WirelessLutSession
import com.lumalink.g100d.transport.lut.WirelessLutViewModel
import com.lumalink.g100d.transport.lut.validCameraLutName

@Composable
internal fun LocalLutLibrary(
    library: LutLibraryViewModel,
    forCamera: Boolean,
    beforePairing: () -> ConnectViewModel.LutConnectionReadiness,
    wireless: WirelessLutViewModel,
    openCameraImport: () -> Unit,
    openOfficialLibrary: () -> Unit,
    queuedFile: String?,
    cancelQueuedFile: () -> Unit,
) {
    val ui by library.uiState.collectAsStateWithLifecycle()
    val transfer by wireless.ui.collectAsStateWithLifecycle()
    val context = LocalContext.current
    var cameraTab by rememberSaveable(forCamera) { mutableStateOf(false) }
    var pendingLocalDelete by remember { mutableStateOf<String?>(null) }
    val listState = rememberLazyListState()
    pendingLocalDelete?.let { name ->
        AlertDialog(onDismissRequest = { pendingLocalDelete = null }, title = { Text("删除本机 LUT？") },
            text = { Text(name) },
            confirmButton = { TextButton(onClick = { pendingLocalDelete = null; library.deleteLocal(name) }) { Text("删除") } },
            dismissButton = { TextButton(onClick = { pendingLocalDelete = null }) { Text("取消") } })
    }
    var pendingDelete by remember { mutableStateOf<WirelessLutSession.Slot?>(null) }
    var pendingRename by remember { mutableStateOf<WirelessLutSession.Slot?>(null) }
    var pendingReverify by rememberSaveable { mutableStateOf<String?>(null) }
    var pendingConnection by rememberSaveable { mutableStateOf<String?>(null) }
    var showSavedCameras by remember { mutableStateOf(false) }
    var permissionDenied by rememberSaveable { mutableStateOf(false) }
    var pendingWrite by rememberSaveable { mutableStateOf<String?>(null) }
    var targetId by rememberSaveable { mutableStateOf<Int?>(null) }
    var pendingExport by rememberSaveable { mutableStateOf<String?>(null) }
    val permissions = when {
        Build.VERSION.SDK_INT >= 33 -> arrayOf(
            Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_CONNECT, Manifest.permission.NEARBY_WIFI_DEVICES,
        )
        Build.VERSION.SDK_INT >= 31 -> arrayOf(
            Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_CONNECT, Manifest.permission.ACCESS_FINE_LOCATION,
        )
        else -> arrayOf(Manifest.permission.ACCESS_FINE_LOCATION)
    }
    var modeSwitchMessage by rememberSaveable { mutableStateOf<String?>(null) }
    fun beginConnection(request: String) {
        if (wireless.ui.value.busy) return
        modeSwitchMessage = when (beforePairing()) {
            ConnectViewModel.LutConnectionReadiness.READY -> null
            ConnectViewModel.LutConnectionReadiness.SWITCH_CAMERA_MODE ->
                "已结束拾光的照片连接。请在机身退出 Wi-Fi 控制，再打开蓝牙。首次连接请进蓝牙配对页，然后回这里点连接。"
            ConnectViewModel.LutConnectionReadiness.PHOTO_TRANSFER_ACTIVE -> "请等照片导入结束后再切换连接。"
        }
        if (modeSwitchMessage != null) return
        when {
            request.startsWith("reverify:") -> wireless.pair(request.removePrefix("reverify:"))
            request == "new" -> wireless.pair()
            request == "existing" -> wireless.reconnect(null)
            else -> transfer.savedCameras.firstOrNull { it.ssid == request }?.let(wireless::reconnect)
        }
    }
    val permissionRequest = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { grants ->
        permissionDenied = permissions.any {
            grants[it] != true && ContextCompat.checkSelfPermission(context, it) != PackageManager.PERMISSION_GRANTED
        }
        val request = pendingConnection
        pendingConnection = null
        if (!permissionDenied && request != null) beginConnection(request)
    }
    fun requestConnection(request: String) {
        permissionDenied = false
        if (permissions.all { ContextCompat.checkSelfPermission(context, it) == PackageManager.PERMISSION_GRANTED }) {
            beginConnection(request)
        } else {
            pendingConnection = request
            permissionRequest.launch(permissions)
        }
    }
    val openDocument = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        uri?.let(library::importCube)
    }
    val createDocument = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/octet-stream")) { uri ->
        val name = pendingExport
        pendingExport = null
        if (name != null && uri != null) library.exportCube(name, uri)
    }

    transfer.pendingCertificateSsid?.let { ssid ->
        AlertDialog(
            onDismissRequest = { wireless.decideCertificateUpdate(false) },
            title = { Text("验证相机当前证书") },
            text = { Text("已找到保存的相机 $ssid。请确认正在连接的是手边的相机。拾光会用当前蓝牙读取的指纹验证 Wi-Fi 证书，成功后更新记录。") },
            confirmButton = {
                TextButton(onClick = { wireless.decideCertificateUpdate(true) }) { Text("继续验证") }
            },
            dismissButton = {
                TextButton(onClick = { wireless.decideCertificateUpdate(false) }) { Text("取消") }
            },
        )
    }
    pendingReverify?.let { ssid ->
        AlertDialog(
            onDismissRequest = { pendingReverify = null },
            title = { Text("重新验证相机") },
            text = {
                Text("请确认机身热点名为 $ssid，并打开「蓝牙 → 配对」。拾光将在证书验证成功并读到相机槽位后更新记录。")
            },
            confirmButton = {
                TextButton(onClick = { pendingReverify = null; requestConnection("reverify:$ssid") }) { Text("开始验证") }
            },
            dismissButton = { TextButton(onClick = { pendingReverify = null }) { Text("取消") } },
        )
    }
    pendingRename?.let { slot ->
        var name by rememberSaveable(slot.id, slot.name) { mutableStateOf(slot.name) }
        val proposedName = name.trim()
        val valid = validCameraLutName(proposedName)
        AlertDialog(
            onDismissRequest = { pendingRename = null },
            title = { Text("修改相机 LUT 名称") },
            text = {
                OutlinedTextField(
                    value = name,
                    onValueChange = { name = it },
                    label = { Text("槽位 ${slot.id - 1} 的名称") },
                    supportingText = { Text("可用英文、数字、空格和常见符号") },
                    singleLine = true,
                    isError = proposedName.isNotEmpty() && !valid,
                )
            },
            confirmButton = {
                TextButton(onClick = { pendingRename = null; wireless.rename(slot, proposedName) },
                    enabled = valid && proposedName != slot.name && !transfer.busy && slot in transfer.slots) {
                    Text("保存")
                }
            },
            dismissButton = { TextButton(onClick = { pendingRename = null }) { Text("取消") } },
        )
    }

    pendingDelete?.let { slot ->
        AlertDialog(
            onDismissRequest = { pendingDelete = null },
            title = { Text("删除相机 LUT？") },
            text = { Text("将从相机槽位 ${slot.id - 1} 删除「${slot.name}」。") },
            confirmButton = {
                TextButton(onClick = {
                    pendingDelete = null
                    wireless.delete(slot)
                }, enabled = !transfer.busy && slot in transfer.slots) {
                    Text("删除", color = MaterialTheme.colorScheme.error)
                }
            },
            dismissButton = { TextButton(onClick = { pendingDelete = null }) { Text("取消") } },
        )
    }

    val emptySlots = transfer.slots.filter { it.writable }
    val userSlots = transfer.slots.filter { it.userSlot }
    val working = ui.busy || transfer.busy
    var movingSlotId by remember { mutableStateOf<Int?>(null) }
    var targetSlotId by remember { mutableStateOf<Int?>(null) }
    var dragged by remember { mutableFloatStateOf(0f) }
    var rowSpan by remember { mutableFloatStateOf(0f) }
    var landingOffset by remember { mutableStateOf<Float?>(null) }
    var slotsBeforeMove by remember { mutableStateOf<List<WirelessLutSession.Slot>?>(null) }
    val cameraOrderUpdated = slotsBeforeMove?.let { !transfer.busy && it != transfer.slots } == true
    LaunchedEffect(cameraTab, landingOffset, transfer.busy, cameraOrderUpdated) {
        val offset = landingOffset
        if (cameraTab && offset == null) return@LaunchedEffect
        if (cameraTab && !cameraOrderUpdated) {
            if (!transfer.busy) targetSlotId = null
            animate(dragged, if (transfer.busy) offset ?: 0f else 0f, animationSpec = tween(180)) { value, _ ->
                dragged = value
            }
            if (transfer.busy) return@LaunchedEffect
        }
        dragged = 0f
        movingSlotId = null
        targetSlotId = null
        landingOffset = null
        slotsBeforeMove = null
    }
    LazyColumn(state = listState, verticalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
        if (forCamera) {
            item {
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    FilterChip(selected = !cameraTab, onClick = { cameraTab = false }, label = { Text("本机 LUT") })
                    FilterChip(selected = cameraTab, onClick = { cameraTab = true }, label = { Text("相机 LUT") })
                    TextButton(onClick = openOfficialLibrary, enabled = !working) { Text("官方 LUT 库") }
                }
            }
            if (queuedFile != null && !transfer.busy) item {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        if (transfer.slots.isNotEmpty() && emptySlots.isEmpty()) "没有空槽 · $queuedFile"
                        else "待发送 · $queuedFile",
                        modifier = Modifier.weight(1f),
                    )
                    TextButton(onClick = cancelQueuedFile) { Text("取消") }
                }
            }
            item {
                OutlinedCard(Modifier.fillMaxWidth()) {
                    Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        modeSwitchMessage?.let { Text(it, color = MaterialTheme.colorScheme.primary) }
                        val ssid = transfer.pairedSsid
                        if (transfer.slots.isNotEmpty()) {
                            Text("S5 II · LUT 已连接", style = MaterialTheme.typography.titleMedium)
                            Text("自定义槽位 ${userSlots.count { it.name.isNotBlank() }} / ${userSlots.size} 已使用")
                            Row {
                                TextButton(onClick = wireless::refresh, enabled = !working) { Text("刷新相机 LUT") }
                                TextButton(onClick = { wireless.reset() }, enabled = !working) { Text("断开连接") }
                            }
                        } else if (ssid != null) {
                            Text("相机热点 · $ssid", style = MaterialTheme.typography.titleMedium)
                            if (!transfer.canJoin) {
                                Text("在手机 Wi-Fi 设置中加入这个热点，然后返回拾光。")
                            }
                            Button(onClick = { wireless.connect(manual = !transfer.canJoin) },
                                enabled = !transfer.busy) {
                                Text(if (transfer.canJoin) "连接相机 Wi-Fi" else "使用当前 Wi-Fi")
                            }
                        } else {
                            Text("S5 II 无线连接", style = MaterialTheme.typography.titleMedium)
                        }
                        if (transfer.slots.isEmpty()) {
                            Box {
                                Button(onClick = {
                                    if (transfer.savedCameras.isEmpty()) requestConnection("existing")
                                    else showSavedCameras = true
                                }, enabled = !working) { Text("连接已配对相机") }
                                DropdownMenu(expanded = showSavedCameras, onDismissRequest = { showSavedCameras = false }) {
                                    transfer.savedCameras.forEach { camera ->
                                        DropdownMenuItem(text = { Text(camera.ssid) }, onClick = {
                                            showSavedCameras = false
                                            requestConnection(camera.ssid)
                                        })
                                    }
                                }
                            }
                            TextButton(onClick = { requestConnection("new") }, enabled = !working) {
                                Text("配对新相机")
                            }
                            Text("首次配对时，请在相机上打开蓝牙配对页面。", style = MaterialTheme.typography.bodySmall)
                        }
                        if (permissionDenied) Text("请授予拾光附近设备权限后重试")
                        if (transfer.busy) {
                            val progress = transfer.progress
                            if (progress == null || progress == 100) LinearProgressIndicator(Modifier.fillMaxWidth())
                            else LinearProgressIndicator(progress = { progress / 100f }, modifier = Modifier.fillMaxWidth())
                        }
                        transfer.message?.let { Text(it, Modifier.semantics { liveRegion = LiveRegionMode.Polite }) }
                        transfer.reverifySsid?.let { ssid ->
                            TextButton(onClick = { pendingReverify = ssid }, enabled = !working) {
                                Text("重新验证这台相机")
                            }
                        }
                    }
                }
            }
        }

        if (forCamera && cameraTab) {
            if (transfer.slots.isEmpty() && !transfer.busy) item { Text("连接后可以查看相机槽位。") }
            if (transfer.slots.any { it.deletable }) item {
                Text("长按自定义 LUT，上下拖动调整顺序", style = MaterialTheme.typography.bodySmall)
            }
            items(transfer.slots, key = { "slot-${it.id}" }) { slot ->
                val sourceId = movingSlotId
                val targetId = targetSlotId
                val isMoving = sourceId == slot.id && !cameraOrderUpdated
                val shift = when {
                    sourceId == null || targetId == null || cameraOrderUpdated -> 0f
                    targetId < sourceId && slot.id in targetId until sourceId -> rowSpan
                    targetId > sourceId && slot.id in (sourceId + 1)..targetId -> -rowSpan
                    else -> 0f
                }
                val neighborOffset = key(transfer.slots) {
                    animateFloatAsState(shift, tween(180), label = "LUT slot placement")
                }
                OutlinedCard(Modifier.fillMaxWidth()
                    .zIndex(if (isMoving) 1f else 0f)
                    .graphicsLayer { translationY = if (isMoving) dragged else neighborOffset.value }
                    .pointerInput(slot, working, transfer.slots) {
                        if (working || !slot.deletable) return@pointerInput
                        val slotKey = "slot-${slot.id}"
                        detectDragGesturesAfterLongPress(
                            onDragStart = {
                                if (movingSlotId == null) movingSlotId = slot.id
                            },
                            onDragEnd = {
                                if (movingSlotId == slot.id) {
                                    val rows = listState.layoutInfo.visibleItemsInfo
                                    val source = rows.firstOrNull { it.key == slotKey }
                                    val target = transfer.slots.firstOrNull { it.id == targetSlotId }
                                    val row = rows.firstOrNull { it.key == "slot-${target?.id}" }
                                    if (source != null && row != null && target != null && !wireless.ui.value.busy) {
                                        slotsBeforeMove = transfer.slots
                                        landingOffset = if (target.id < slot.id) (row.offset - source.offset).toFloat()
                                            else (row.offset + row.size - source.offset - source.size).toFloat()
                                        wireless.rearrange(slot, target)
                                    } else {
                                        targetSlotId = null
                                        landingOffset = 0f
                                    }
                                }
                            },
                            onDragCancel = {
                                if (movingSlotId == slot.id && landingOffset == null) {
                                    targetSlotId = null
                                    landingOffset = 0f
                                }
                            },
                        ) { change, amount ->
                            if (movingSlotId == slot.id && landingOffset == null) {
                                change.consume()
                                dragged += amount.y
                                val layout = listState.layoutInfo
                                val rows = layout.visibleItemsInfo
                                val source = rows.firstOrNull { it.key == slotKey }
                                if (source != null) {
                                    rowSpan = (source.size + layout.mainAxisItemSpacing).toFloat()
                                    val center = source.offset + source.size / 2f + dragged
                                    val row = rows.filter { (it.key as? String)?.startsWith("slot-") == true }
                                        .minByOrNull { kotlin.math.abs(it.offset + it.size / 2f - center) }
                                    val id = (row?.key as? String)?.removePrefix("slot-")?.toIntOrNull()
                                    targetSlotId = transfer.slots.firstOrNull {
                                        it.id == id && it.id != slot.id && it.userSlot && it.hasNameField
                                    }?.id
                                }
                            }
                        }
                    }) {
                    Row(Modifier.padding(horizontal = 12.dp, vertical = 4.dp).heightIn(min = 52.dp),
                        verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f).padding(vertical = 7.dp)) {
                            Text(
                                slot.name.ifBlank { if (slot.writable) "空槽" else if (slot.userSlot) "状态未知" else "机身内置 LUT" },
                                style = MaterialTheme.typography.titleMedium,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis,
                            )
                            if (slot.userSlot) {
                                Text("槽位 ${slot.id - 1}", style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant)
                            } else Text("内置", style = MaterialTheme.typography.bodySmall)
                        }
                        if (slot.deletable) {
                            TextButton(onClick = { wireless.download(slot, library) }, enabled = !working) {
                                Text("保存到本机")
                            }
                            var actionsOpen by remember { mutableStateOf(false) }
                            Box {
                                TextButton(onClick = { actionsOpen = true }, enabled = !working) { Text("更多") }
                                DropdownMenu(expanded = actionsOpen, onDismissRequest = { actionsOpen = false }) {
                                    DropdownMenuItem(text = { Text("修改名称") }, onClick = {
                                        actionsOpen = false
                                        pendingRename = slot
                                    }, enabled = !working)
                                    DropdownMenuItem(text = { Text("删除", color = MaterialTheme.colorScheme.error) }, onClick = {
                                        actionsOpen = false
                                        pendingDelete = slot
                                    }, enabled = !working)
                                }
                            }
                        }
                    }
                }
            }
        } else {
            item {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(onClick = {
                        library.clearMessage()
                        openDocument.launch(arrayOf("*/*"))
                    }, enabled = !working) { Text("导入 33 点 .cube") }
                    if (!forCamera && ui.files.isNotEmpty()) TextButton(onClick = openCameraImport) { Text("LUT 传输") }
                }
            }
            if (ui.busy) item { LinearProgressIndicator(Modifier.fillMaxWidth()) }
            ui.message?.let { message ->
                item {
                    Text(message, Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                        color = if (ui.isError) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary)
                }
            }
            if (ui.files.isEmpty() && !ui.busy) item { Text("暂无本机 LUT") }
            if (forCamera && transfer.slots.isNotEmpty() && emptySlots.isEmpty() && !transfer.busy) {
                item { Text("相机没有可写入的空槽") }
            }
            items(ui.files, key = { "local-$it" }) { name ->
                var dragged by remember { mutableFloatStateOf(0f) }
                OutlinedCard(Modifier.fillMaxWidth().graphicsLayer { translationY = dragged }
                    .pointerInput(name, working) {
                        if (working) return@pointerInput
                        detectDragGesturesAfterLongPress(
                            onDragEnd = {
                                val rows = listState.layoutInfo.visibleItemsInfo
                                val source = rows.firstOrNull { it.key == "local-$name" }
                                if (source != null && dragged != 0f) {
                                    val center = source.offset + source.size / 2f + dragged
                                    val target = rows.filter { (it.key as? String)?.startsWith("local-") == true }
                                        .minByOrNull { kotlin.math.abs(it.offset + it.size / 2f - center) }
                                    val targetName = (target?.key as? String)?.removePrefix("local-")
                                    if (targetName != null && targetName != name) library.moveLocal(name, targetName)
                                }
                                dragged = 0f
                            },
                            onDragCancel = { dragged = 0f },
                        ) { change, amount -> change.consume(); dragged += amount.y }
                    }) {
                    Column(Modifier.padding(horizontal = 12.dp, vertical = 7.dp)) {
                        Text(name, maxLines = 2, overflow = TextOverflow.Ellipsis)
                        transfer.uploadResults[name]?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
                        if (!forCamera) TextButton(onClick = { pendingLocalDelete = name }, enabled = !working) { Text("删除") }
                        if (forCamera) {
                            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                if (emptySlots.isNotEmpty()) {
                                    TextButton(onClick = { pendingWrite = name; targetId = emptySlots.first().id },
                                        enabled = !working) { Text("发送到相机") }
                                }
                                var options by remember { mutableStateOf(false) }
                                Box {
                                    TextButton(onClick = { options = true }, enabled = !working) { Text("更多") }
                                    DropdownMenu(expanded = options, onDismissRequest = { options = false }) {
                                        DropdownMenuItem(text = { Text("删除本机 LUT") }, onClick = {
                                            options = false
                                            pendingLocalDelete = name
                                        })
                                        DropdownMenuItem(text = { Text("导出到 SD 卡") }, onClick = {
                                            options = false
                                            library.clearMessage()
                                            pendingExport = name
                                            createDocument.launch(sdCardFileName(name))
                                        })
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    val name = pendingWrite
    val target = targetId
    if (forCamera && name != null && emptySlots.isNotEmpty()) {
        AlertDialog(
            onDismissRequest = { pendingWrite = null },
            title = { Text("选择相机空槽") },
            text = {
                Column {
                    Text(name)
                    LazyColumn(Modifier.heightIn(max = 240.dp)) {
                        items(emptySlots, key = { it.id }) { slot ->
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                RadioButton(selected = target == slot.id, onClick = { targetId = slot.id })
                                Text("槽位 ${slot.id - 1}")
                            }
                        }
                    }
                }
            },
            confirmButton = {
                TextButton(
                    onClick = { pendingWrite = null; target?.let { wireless.upload(it, name) } },
                    enabled = !working && emptySlots.any { it.id == target },
                ) { Text("写入相机") }
            },
            dismissButton = { TextButton(onClick = { pendingWrite = null }) { Text("取消") } },
        )
    }
}

private fun sdCardFileName(name: String): String {
    val stem = name.substringBeforeLast('.')
    val ascii = stem.filter { it in 'A'..'Z' || it in 'a'..'z' || it in '0'..'9' }
    if (ascii == stem && ascii.length in 1..8) return "$ascii.cube"
    val prefix = ascii.take(4).ifEmpty { "LUT" }
    val suffix = (stem.hashCode() and 0xffff).toString(16).padStart(4, '0')
    return "$prefix$suffix.cube"
}
