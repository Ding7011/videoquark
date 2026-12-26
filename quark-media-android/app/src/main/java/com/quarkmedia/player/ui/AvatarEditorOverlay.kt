package com.quarkmedia.player.ui

import android.content.ActivityNotFoundException
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.ClipOp
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipPath
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.media3.common.util.UnstableApi
import com.quarkmedia.player.data.local.*
import com.quarkmedia.player.ui.theme.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal data class AvatarEditRequest(
    val accountId: String,
    val accountAddedAt: Long,
    val requestId: Long
)

@UnstableApi
@Composable
internal fun InWindowAvatarEditorOverlay(
    model: AppSessionViewModel,
    request: AvatarEditRequest,
    onDismiss: () -> Unit
) {
    val accounts by model.savedAccounts.collectAsStateWithLifecycle()
    val avatarSnapshot by model.avatarSnapshot.collectAsStateWithLifecycle()
    val account = accounts.firstOrNull {
        it.accountId == request.accountId && it.addedAt == request.accountAddedAt
    }

    LaunchedEffect(account) {
        if (account == null) onDismiss()
    }
    if (account == null) return

    val savedConfig = remember(request.requestId, avatarSnapshot.loaded) {
        avatarSnapshot.configFor(account.accountId)
    }
    val liveSavedConfig = avatarSnapshot.configFor(account.accountId)

    var draftMode by remember(request.requestId) { mutableStateOf(savedConfig.mode) }
    var draftPresetId by remember(request.requestId) { mutableStateOf(savedConfig.presetId) }
    var draftText by remember(request.requestId) { mutableStateOf(savedConfig.customText) }
    var draftColorIndex by remember(request.requestId) { mutableIntStateOf(savedConfig.colorIndex) }
    var croppingBitmap by remember(request.requestId) { mutableStateOf<Bitmap?>(null) }
    var pendingJpegBytes by remember(request.requestId) { mutableStateOf<ByteArray?>(null) }
    var pendingPreviewBitmap by remember(request.requestId) { mutableStateOf<Bitmap?>(null) }
    var confirmingDeleteImage by remember(request.requestId) { mutableStateOf(false) }
    var busy by remember(request.requestId) { mutableStateOf(false) }
    var feedback by remember(request.requestId) { mutableStateOf<String?>(null) }

    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val currentAccounts by rememberUpdatedState(accounts)
    val currentRequest by rememberUpdatedState(request)
    var launchedPickerRequestId by remember { mutableLongStateOf(-1L) }

    fun isTargetStillValid(expectedReqId: Long = currentRequest.requestId): Boolean {
        if (currentRequest.requestId != expectedReqId) return false
        return currentAccounts.any {
            it.accountId == currentRequest.accountId && it.addedAt == currentRequest.accountAddedAt
        }
    }

    fun replaceCroppingBitmap(next: Bitmap?) {
        val old = croppingBitmap
        croppingBitmap = next
        if (old != null && old !== next && !old.isRecycled) old.recycle()
    }

    fun replacePendingPreview(bytes: ByteArray?, preview: Bitmap?) {
        val old = pendingPreviewBitmap
        pendingJpegBytes = bytes
        pendingPreviewBitmap = preview
        if (old != null && old !== preview && !old.isRecycled) old.recycle()
    }

    DisposableEffect(request.requestId) {
        onDispose {
            val crop = croppingBitmap
            croppingBitmap = null
            if (crop != null && !crop.isRecycled) crop.recycle()
            val prev = pendingPreviewBitmap
            pendingPreviewBitmap = null
            pendingJpegBytes = null
            if (prev != null && !prev.isRecycled) prev.recycle()
        }
    }

    fun handlePickedUri(uri: Uri?) {
        val expectedId = launchedPickerRequestId
        launchedPickerRequestId = -1L
        if (uri == null || !isTargetStillValid(expectedId)) return
        busy = true
        feedback = null
        confirmingDeleteImage = false
        scope.launch {
            try {
                val decoded = decodeSampledAvatarSource(context, uri)
                if (!isTargetStillValid(expectedId)) {
                    decoded?.recycle()
                    return@launch
                }
                if (decoded == null) {
                    feedback = "无法读取所选图片，请更换其他图片或使用内置头像"
                } else {
                    replaceCroppingBitmap(decoded)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                if (isTargetStillValid(expectedId)) {
                    feedback = "图片读取失败，请重试"
                }
            } finally {
                if (isTargetStillValid(expectedId)) busy = false
            }
        }
    }

    val photoPicker = rememberLauncherForActivityResult(ActivityResultContracts.PickVisualMedia()) { uri ->
        handlePickedUri(uri)
    }
    val fallbackPicker = rememberLauncherForActivityResult(ActivityResultContracts.GetContent()) { uri ->
        handlePickedUri(uri)
    }

    fun launchImagePicker() {
        if (busy) return
        feedback = null
        confirmingDeleteImage = false
        launchedPickerRequestId = request.requestId
        try {
            photoPicker.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly))
        } catch (_: ActivityNotFoundException) {
            try {
                fallbackPicker.launch("image/*")
            } catch (_: ActivityNotFoundException) {
                launchedPickerRequestId = -1L
                feedback = "当前设备无可用相册选择器，可使用内置头像或文字头像"
            }
        } catch (_: Exception) {
            try {
                fallbackPicker.launch("image/*")
            } catch (_: Exception) {
                launchedPickerRequestId = -1L
                feedback = "无法打开系统相册，请使用内置头像或文字头像"
            }
        }
    }

    BackHandler {
        if (busy) return@BackHandler
        if (croppingBitmap != null) {
            replaceCroppingBitmap(null)
        } else {
            onDismiss()
        }
    }

    val palette = QuarkTheme.palette
    val hasSavedImage = liveSavedConfig.imageVersionFile != null &&
        model.avatarStore.resolveImageFile(account.accountId, liveSavedConfig.imageVersionFile) != null
    val hasEffectiveCustomImage = pendingJpegBytes != null || hasSavedImage
    val canSave = !busy && croppingBitmap == null &&
        (draftMode != AvatarMode.CUSTOM_IMAGE || hasEffectiveCustomImage)

    val previewConfig = AccountAvatarConfig(
        mode = draftMode,
        presetId = draftPresetId,
        customText = sanitizeAvatarText(draftText),
        colorIndex = draftColorIndex,
        imageVersionFile = liveSavedConfig.imageVersionFile
    )

    BoxWithConstraints(Modifier.fillMaxSize()) {
        val compact = maxWidth < AdaptiveLayout.CompactMaxWidth
        // Full-window dim scrim; consumes all outside pointer events to prevent leaking behind.
        Box(
            Modifier
                .fillMaxSize()
                .background(Color.Black.copy(alpha = 0.45f))
                .pointerInput(request.requestId) {
                    awaitEachGesture {
                        val down = awaitFirstDown(requireUnconsumed = false)
                        down.consume()
                        var event = awaitPointerEvent()
                        while (event.changes.any { it.pressed }) {
                            event.changes.forEach { it.consume() }
                            event = awaitPointerEvent()
                        }
                        event.changes.forEach { it.consume() }
                        if (!busy) {
                            if (croppingBitmap != null) replaceCroppingBitmap(null) else onDismiss()
                        }
                    }
                }
        )

        val panelShape = if (compact) {
            RoundedCornerShape(topStart = 24.dp, topEnd = 24.dp)
        } else {
            RoundedCornerShape(24.dp)
        }
        val panelAlignment = if (compact) Alignment.BottomCenter else Alignment.Center
        val panelModifier = if (compact) {
            Modifier
                .align(panelAlignment)
                .fillMaxWidth()
                .heightIn(max = maxHeight * 0.90f)
                .windowInsetsPadding(QuarkInsets.BottomBar)
        } else {
            Modifier
                .align(panelAlignment)
                .windowInsetsPadding(QuarkInsets.SafeDrawing)
                .padding(horizontal = 24.dp, vertical = 20.dp)
                .widthIn(max = 520.dp)
                .fillMaxWidth()
                .heightIn(max = maxHeight * 0.88f)
        }

        Surface(
            modifier = panelModifier.pointerInput(request.requestId) {
                awaitPointerEventScope {
                    while (true) {
                        val event = awaitPointerEvent()
                        event.changes.forEach { if (!it.isConsumed) it.consume() }
                    }
                }
            },
            shape = panelShape,
            color = palette.card,
            contentColor = palette.ink,
            shadowElevation = 12.dp,
            border = BorderStroke(0.5.dp, palette.rule)
        ) {
            Column(Modifier.fillMaxWidth()) {
                // Header
                Row(
                    Modifier
                        .fillMaxWidth()
                        .padding(start = 20.dp, end = 8.dp, top = 14.dp, bottom = 10.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = if (croppingBitmap != null) "裁剪头像 · ${account.label}" else "修改「${account.label}」的头像",
                        style = MaterialTheme.typography.titleLarge,
                        color = palette.ink,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f).semantics { heading() }
                    )
                    IconButton(
                        enabled = !busy,
                        onClick = {
                            if (croppingBitmap != null) replaceCroppingBitmap(null) else onDismiss()
                        },
                        modifier = Modifier.size(QuarkSpacing.MinTouchTarget)
                    ) {
                        Icon(QuarkIcons.Clear, contentDescription = "关闭头像编辑", tint = palette.sub)
                    }
                }
                HorizontalDivider(thickness = 0.5.dp, color = palette.rule)

                val activeCropBitmap = croppingBitmap
                if (activeCropBitmap != null) {
                    CircularAvatarCropperBody(
                        bitmap = activeCropBitmap,
                        busy = busy,
                        onCancel = { replaceCroppingBitmap(null) },
                        onConfirmCrop = { viewportPx, scale, offX, offY ->
                            val reqId = request.requestId
                            busy = true
                            feedback = null
                            scope.launch {
                                try {
                                    val jpeg = renderCroppedAvatarJpeg(activeCropBitmap, viewportPx, scale, offX, offY)
                                    val preview = jpeg?.let { bytes ->
                                        withContext(Dispatchers.Default) {
                                            BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
                                        }
                                    }
                                    if (!isTargetStillValid(reqId)) {
                                        preview?.recycle()
                                        return@launch
                                    }
                                    if (jpeg == null || preview == null) {
                                        preview?.recycle()
                                        feedback = "裁剪失败，请重试"
                                    } else {
                                        replacePendingPreview(jpeg, preview)
                                        replaceCroppingBitmap(null)
                                        draftMode = AvatarMode.CUSTOM_IMAGE
                                    }
                                } catch (e: CancellationException) {
                                    throw e
                                } catch (_: Exception) {
                                    if (isTargetStillValid(reqId)) feedback = "裁剪失败，请重试"
                                } finally {
                                    if (isTargetStillValid(reqId)) busy = false
                                }
                            }
                        }
                    )
                } else {
                    Column(
                        Modifier
                            .weight(1f, fill = false)
                            .fillMaxWidth()
                            .verticalScroll(rememberScrollState())
                            .padding(horizontal = 20.dp, vertical = 16.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(16.dp)
                    ) {
                        // Live circular preview
                        AccountAvatar(
                            account = account,
                            size = 76.dp,
                            configOverride = previewConfig,
                            previewBitmapOverride = if (draftMode == AvatarMode.CUSTOM_IMAGE) pendingPreviewBitmap else null
                        )

                        // Mode selector row
                        LazyRow(
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            val modes = listOf(
                                AvatarMode.FOLLOW_QUARK to "跟随夸克",
                                AvatarMode.BUILTIN to "内置头像",
                                AvatarMode.TEXT to "文字头像",
                                AvatarMode.CUSTOM_IMAGE to "自选图片"
                            )
                            items(modes.size) { index ->
                                val (modeOption, title) = modes[index]
                                FilterChip(
                                    selected = draftMode == modeOption,
                                    onClick = {
                                        draftMode = modeOption
                                        feedback = null
                                        confirmingDeleteImage = false
                                    },
                                    label = { Text(title) }
                                )
                            }
                        }

                        // Mode-specific controls
                        when (draftMode) {
                            AvatarMode.FOLLOW_QUARK -> {
                                Surface(
                                    modifier = Modifier.fillMaxWidth(),
                                    shape = RoundedCornerShape(14.dp),
                                    color = palette.well
                                ) {
                                    Text(
                                        text = buildString {
                                            append("使用夸克账号官方头像；若官方头像为空或加载失败，将自动显示备注或昵称首字。")
                                            if (hasSavedImage) {
                                                append("\n已保存的自选图片不会被删除，随时可切回复用。")
                                            }
                                        },
                                        style = MaterialTheme.typography.bodySmall,
                                        color = palette.sub,
                                        modifier = Modifier.padding(14.dp)
                                    )
                                }
                            }

                            AvatarMode.BUILTIN -> {
                                BuiltinAvatarGrid(
                                    selectedId = draftPresetId,
                                    onSelect = { draftPresetId = it }
                                )
                            }

                            AvatarMode.TEXT -> {
                                TextAvatarControls(
                                    accountLabel = account.label,
                                    customText = draftText,
                                    colorIndex = draftColorIndex,
                                    onTextChange = { draftText = sanitizeAvatarText(it) },
                                    onColorChange = { draftColorIndex = it }
                                )
                            }

                            AvatarMode.CUSTOM_IMAGE -> {
                                CustomImageControls(
                                    busy = busy,
                                    hasSavedImage = hasSavedImage,
                                    hasPendingImage = pendingJpegBytes != null,
                                    confirmingDelete = confirmingDeleteImage,
                                    onPickImage = ::launchImagePicker,
                                    onRequestDelete = { confirmingDeleteImage = true },
                                    onCancelDelete = { confirmingDeleteImage = false },
                                    onConfirmDelete = {
                                        val reqId = request.requestId
                                        confirmingDeleteImage = false
                                        if (!hasSavedImage) {
                                            replacePendingPreview(null, null)
                                            draftMode = AvatarMode.FOLLOW_QUARK
                                            return@CustomImageControls
                                        }
                                        busy = true
                                        feedback = null
                                        scope.launch {
                                            try {
                                                val ok = if (isTargetStillValid(reqId)) {
                                                    model.avatarStore.deleteCustomImage(account.accountId)
                                                } else false
                                                if (!isTargetStillValid(reqId)) return@launch
                                                if (ok) {
                                                    replacePendingPreview(null, null)
                                                    draftMode = AvatarMode.FOLLOW_QUARK
                                                    feedback = "已删除本机自选图片（不影响相册原图）"
                                                } else {
                                                    feedback = "删除失败，请重试"
                                                }
                                            } finally {
                                                if (isTargetStillValid(reqId)) busy = false
                                            }
                                        }
                                    }
                                )
                            }
                        }

                        if (feedback != null) {
                            Text(
                                text = feedback!!,
                                style = MaterialTheme.typography.bodySmall,
                                color = palette.alert,
                                modifier = Modifier.fillMaxWidth()
                            )
                        }
                    }

                    HorizontalDivider(thickness = 0.5.dp, color = palette.rule)
                    Row(
                        Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 20.dp, vertical = 14.dp),
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        OutlinedButton(
                            onClick = onDismiss,
                            enabled = !busy,
                            modifier = Modifier.weight(1f).heightIn(min = 46.dp),
                            shape = RoundedCornerShape(14.dp)
                        ) { Text("取消") }
                        Button(
                            onClick = {
                                val reqId = request.requestId
                                busy = true
                                feedback = null
                                scope.launch {
                                    try {
                                        if (!isTargetStillValid(reqId)) return@launch
                                        val ok = if (draftMode == AvatarMode.CUSTOM_IMAGE && pendingJpegBytes != null) {
                                            model.avatarStore.commitCroppedImage(
                                                accountId = account.accountId,
                                                jpegBytes = pendingJpegBytes!!,
                                                presetId = draftPresetId,
                                                customText = draftText,
                                                colorIndex = draftColorIndex
                                            )
                                        } else {
                                            model.avatarStore.saveDisplayConfig(
                                                accountId = account.accountId,
                                                mode = draftMode,
                                                presetId = draftPresetId,
                                                customText = draftText,
                                                colorIndex = draftColorIndex
                                            )
                                        }
                                        if (!isTargetStillValid(reqId)) return@launch
                                        if (ok) {
                                            onDismiss()
                                        } else {
                                            feedback = "保存失败，已保留原头像，请重试"
                                        }
                                    } catch (e: CancellationException) {
                                        throw e
                                    } catch (_: Exception) {
                                        if (isTargetStillValid(reqId)) feedback = "保存失败，已保留原头像，请重试"
                                    } finally {
                                        if (isTargetStillValid(reqId)) busy = false
                                    }
                                }
                            },
                            enabled = canSave,
                            modifier = Modifier.weight(1f).heightIn(min = 46.dp),
                            shape = RoundedCornerShape(14.dp)
                        ) {
                            if (busy) {
                                CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp, color = palette.onBrand)
                            } else {
                                Text("保存", fontWeight = FontWeight.SemiBold)
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun BuiltinAvatarGrid(
    selectedId: String,
    onSelect: (String) -> Unit
) {
    val palette = QuarkTheme.palette
    val rows = remember { BuiltinAvatarPresets.all.chunked(4) }
    Column(
        Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        rows.forEach { rowItems ->
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                rowItems.forEach { preset ->
                    val selected = preset.id == selectedId
                    Column(
                        modifier = Modifier
                            .weight(1f)
                            .clip(RoundedCornerShape(14.dp))
                            .background(if (selected) palette.tint else Color.Transparent)
                            .clickable { onSelect(preset.id) }
                            .padding(vertical = 8.dp, horizontal = 4.dp)
                            .semantics { contentDescription = "内置头像 ${preset.label}" },
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        Box(Modifier.size(56.dp)) {
                            Image(
                                painter = painterResource(preset.drawableRes),
                                contentDescription = null,
                                contentScale = ContentScale.Crop,
                                modifier = Modifier
                                    .fillMaxSize()
                                    .clip(CircleShape)
                                    .border(
                                        width = if (selected) 2.5.dp else 0.8.dp,
                                        color = if (selected) palette.brand else palette.rule,
                                        shape = CircleShape
                                    )
                            )
                            if (selected) {
                                Box(
                                    Modifier
                                        .align(Alignment.BottomEnd)
                                        .size(18.dp)
                                        .clip(CircleShape)
                                        .background(palette.brand)
                                        .border(1.5.dp, palette.card, CircleShape),
                                    contentAlignment = Alignment.Center
                                ) {
                                    Icon(QuarkIcons.Check, null, Modifier.size(11.dp), tint = palette.onBrand)
                                }
                            }
                        }
                        Text(
                            text = preset.label,
                            style = MaterialTheme.typography.labelSmall,
                            color = if (selected) palette.brand else palette.sub,
                            fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
                            maxLines = 1
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun TextAvatarControls(
    accountLabel: String,
    customText: String,
    colorIndex: Int,
    onTextChange: (String) -> Unit,
    onColorChange: (Int) -> Unit
) {
    val palette = QuarkTheme.palette
    val swatches = avatarColorSwatches(palette.isDark)
    val autoInitial = remember(accountLabel) { accountInitial(accountLabel) }

    Column(
        Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        OutlinedTextField(
            value = customText,
            onValueChange = onTextChange,
            singleLine = true,
            label = { Text("头像文字（1–2 个字）") },
            placeholder = { Text("留空自动显示「$autoInitial」") },
            supportingText = { Text("留空时跟随账号备注或昵称首字，手动填写后不受改备注影响") },
            trailingIcon = if (customText.isNotEmpty()) {
                {
                    IconButton(onClick = { onTextChange("") }) {
                        Icon(QuarkIcons.Clear, contentDescription = "清空文字", Modifier.size(18.dp))
                    }
                }
            } else null,
            modifier = Modifier.fillMaxWidth()
        )
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("背景颜色", style = MaterialTheme.typography.labelMedium, color = palette.sub)
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                swatches.forEachIndexed { index, color ->
                    val selected = index == colorIndex
                    Box(
                        modifier = Modifier
                            .size(44.dp)
                            .clip(CircleShape)
                            .clickable { onColorChange(index) }
                            .semantics { contentDescription = "头像底色 ${index + 1}" },
                        contentAlignment = Alignment.Center
                    ) {
                        Box(
                            modifier = Modifier
                                .size(34.dp)
                                .clip(CircleShape)
                                .background(color)
                                .border(
                                    width = if (selected) 2.5.dp else 0.8.dp,
                                    color = if (selected) palette.ink else palette.posterBorder,
                                    shape = CircleShape
                                ),
                            contentAlignment = Alignment.Center
                        ) {
                            if (selected) {
                                Icon(QuarkIcons.Check, null, Modifier.size(16.dp), tint = Color.White)
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun CustomImageControls(
    busy: Boolean,
    hasSavedImage: Boolean,
    hasPendingImage: Boolean,
    confirmingDelete: Boolean,
    onPickImage: () -> Unit,
    onRequestDelete: () -> Unit,
    onCancelDelete: () -> Unit,
    onConfirmDelete: () -> Unit
) {
    val palette = QuarkTheme.palette
    Column(
        Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Surface(
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(14.dp),
            color = palette.well
        ) {
            Text(
                text = when {
                    hasPendingImage -> "已完成裁剪，点击下方「保存」正式生效。"
                    hasSavedImage -> "当前可直接使用已保存的裁剪图，也可重新选图替换或单独删除。"
                    else -> "从本机相册选择一张图片并裁剪为圆形头像；图片仅保存在本机 Kino 私有目录，不会上传到夸克。"
                },
                style = MaterialTheme.typography.bodySmall,
                color = palette.sub,
                modifier = Modifier.padding(14.dp)
            )
        }
        FilledTonalButton(
            onClick = onPickImage,
            enabled = !busy,
            modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
            shape = RoundedCornerShape(14.dp)
        ) {
            Text(if (hasSavedImage || hasPendingImage) "重新选择图片" else "从相册选择图片")
        }
        if (hasSavedImage || hasPendingImage) {
            if (confirmingDelete) {
                Surface(
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(14.dp),
                    color = palette.alert.copy(alpha = 0.08f),
                    border = BorderStroke(0.8.dp, palette.alert.copy(alpha = 0.35f))
                ) {
                    Column(
                        Modifier.fillMaxWidth().padding(14.dp),
                        verticalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        Text(
                            "确认删除该账号在本机保存的裁剪头像？不会删除系统相册中的原图。",
                            style = MaterialTheme.typography.bodySmall,
                            color = palette.ink
                        )
                        Row(
                            Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(10.dp)
                        ) {
                            OutlinedButton(
                                onClick = onCancelDelete,
                                enabled = !busy,
                                modifier = Modifier.weight(1f)
                            ) { Text("取消") }
                            Button(
                                onClick = onConfirmDelete,
                                enabled = !busy,
                                colors = ButtonDefaults.buttonColors(containerColor = palette.alert),
                                modifier = Modifier.weight(1f)
                            ) { Text("确认删除", color = palette.onAlert) }
                        }
                    }
                }
            } else {
                TextButton(
                    onClick = onRequestDelete,
                    enabled = !busy,
                    modifier = Modifier.fillMaxWidth().heightIn(min = 44.dp)
                ) {
                    Text("删除自选图片", color = palette.alert)
                }
            }
        }
    }
}

@Composable
private fun ColumnScope.CircularAvatarCropperBody(
    bitmap: Bitmap,
    busy: Boolean,
    onCancel: () -> Unit,
    onConfirmCrop: (viewportPx: Float, scale: Float, offsetX: Float, offsetY: Float) -> Unit
) {
    val palette = QuarkTheme.palette
    val imageBitmap = remember(bitmap) { bitmap.asImageBitmap() }
    var viewportPx by remember(bitmap) { mutableFloatStateOf(0f) }
    var scale by remember(bitmap) { mutableFloatStateOf(1f) }
    var offsetX by remember(bitmap) { mutableFloatStateOf(0f) }
    var offsetY by remember(bitmap) { mutableFloatStateOf(0f) }

    fun clampOffsets(nextScale: Float, nextX: Float, nextY: Float) {
        if (viewportPx <= 0f) {
            scale = nextScale.coerceIn(1f, 4f)
            return
        }
        val clampedScale = nextScale.coerceIn(1f, 4f)
        val bounds = computeAvatarCropBounds(bitmap.width, bitmap.height, viewportPx, clampedScale)
        scale = clampedScale
        offsetX = nextX.coerceIn(-bounds.maxOffsetX, bounds.maxOffsetX)
        offsetY = nextY.coerceIn(-bounds.maxOffsetY, bounds.maxOffsetY)
    }

    Column(
        Modifier
            .weight(1f, fill = false)
            .fillMaxWidth()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 20.dp, vertical = 16.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        Text(
            "拖动图片或双指缩放，调整圆形裁剪区域",
            style = MaterialTheme.typography.bodySmall,
            color = palette.sub
        )
        Box(
            modifier = Modifier
                .size(240.dp)
                .clip(RoundedCornerShape(18.dp))
                .background(Color.Black)
                .clipToBounds()
                .onSizeChanged { viewportPx = it.width.toFloat() }
                .pointerInput(bitmap) {
                    detectTransformGestures { _, pan, zoom, _ ->
                        clampOffsets(scale * zoom, offsetX + pan.x, offsetY + pan.y)
                    }
                },
            contentAlignment = Alignment.Center
        ) {
            Image(
                bitmap = imageBitmap,
                contentDescription = "裁剪预览图",
                contentScale = ContentScale.Crop,
                modifier = Modifier
                    .fillMaxSize()
                    .graphicsLayer {
                        scaleX = scale
                        scaleY = scale
                        translationX = offsetX
                        translationY = offsetY
                    }
            )
            Canvas(Modifier.fillMaxSize()) {
                val circlePath = Path().apply {
                    addOval(Rect(0f, 0f, size.width, size.height))
                }
                clipPath(circlePath, ClipOp.Difference) {
                    drawRect(Color.Black.copy(alpha = 0.52f))
                }
                drawCircle(
                    color = Color.White.copy(alpha = 0.9f),
                    radius = size.minDimension / 2f - 1.dp.toPx(),
                    style = Stroke(width = 2.dp.toPx())
                )
            }
        }

        Row(
            Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Text("缩放", style = MaterialTheme.typography.labelMedium, color = palette.sub)
            Slider(
                value = scale,
                onValueChange = { next -> clampOffsets(next, offsetX, offsetY) },
                valueRange = 1f..4f,
                modifier = Modifier.weight(1f)
            )
            TextButton(
                enabled = !busy,
                onClick = {
                    scale = 1f
                    offsetX = 0f
                    offsetY = 0f
                }
            ) { Text("重置") }
        }
    }

    HorizontalDivider(thickness = 0.5.dp, color = palette.rule)
    Row(
        Modifier
            .fillMaxWidth()
            .padding(horizontal = 20.dp, vertical = 14.dp),
        horizontalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        OutlinedButton(
            onClick = onCancel,
            enabled = !busy,
            modifier = Modifier.weight(1f).heightIn(min = 46.dp),
            shape = RoundedCornerShape(14.dp)
        ) { Text("取消选图") }
        Button(
            onClick = {
                val vp = if (viewportPx > 0f) viewportPx else 240f
                onConfirmCrop(vp, scale, offsetX, offsetY)
            },
            enabled = !busy,
            modifier = Modifier.weight(1f).heightIn(min = 46.dp),
            shape = RoundedCornerShape(14.dp)
        ) {
            if (busy) {
                CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp, color = palette.onBrand)
            } else {
                Text("确认裁剪", fontWeight = FontWeight.SemiBold)
            }
        }
    }
}
