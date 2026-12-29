package app.palimpsest.ui

import android.graphics.Bitmap
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.zIndex
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.key
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import android.view.TextureView
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.widthIn
import androidx.compose.material3.Slider
import androidx.compose.ui.text.style.TextOverflow
import android.graphics.SurfaceTexture
import android.media.MediaPlayer
import android.view.Surface as ViewSurface
import app.palimpsest.MemorySource
import app.palimpsest.InMemoryCamera
import app.palimpsest.R
import app.palimpsest.VoiceRecorder
import app.palimpsest.ffi.AttachmentInfo
import kotlinx.coroutines.delay

val AttachmentInfo.isImage get() = mime.startsWith("image/")
val AttachmentInfo.isAudio get() = mime.startsWith("audio/")
val AttachmentInfo.isVideo get() = mime.startsWith("video/")

/** 1.2 MB, 340 KB, 12 B. */
fun formatSize(bytes: Long): String = when {
    bytes >= 1024 * 1024 -> "%.1f MB".format(bytes / 1048576.0)
    bytes >= 1024 -> "${bytes / 1024} KB"
    else -> "$bytes B"
}

fun formatDuration(ms: Long): String {
    val s = (ms / 1000).coerceAtLeast(0)
    return "%d:%02d".format(s / 60, s % 60)
}

/** Thumbnail loaded from the core on demand (and cached by the view model). */
@Composable
fun Thumbnail(id: String, load: suspend (String) -> Bitmap?, modifier: Modifier = Modifier) {
    val bitmap by produceState<Bitmap?>(null, id) { value = load(id) }
    Box(modifier.background(MaterialTheme.colorScheme.surfaceContainerHighest), contentAlignment = Alignment.Center) {
        val b = bitmap
        if (b != null) {
            Image(b.asImageBitmap(), null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
        } else {
            Icon(ImageIcon, null, tint = MaterialTheme.colorScheme.outline)
        }
    }
}

/**
 * Photos and voice notes not placed in the text. Tap opens or plays; long press lifts an item,
 * to put it elsewhere in the strip or (a photo, while editing) into the text. A photo dragged
 * out of the text can be dropped back here. In edit mode a × removes an item.
 */
@Composable
fun AttachmentStrip(
    attachments: List<AttachmentInfo>,
    playingId: String?,
    loadThumb: suspend (String) -> Bitmap?,
    editable: Boolean,
    drag: PhotoDrag,
    onOpenImage: (AttachmentInfo) -> Unit,
    onToggleVoice: (AttachmentInfo) -> Unit,
    onRemove: (AttachmentInfo) -> Unit,
    onOpenVideo: (AttachmentInfo) -> Unit = {},
    onOpenFile: (AttachmentInfo) -> Unit = {},
) {
    val fromText = drag.item?.docKey != null
    if (attachments.isEmpty() && !fromText) return
    val density = androidx.compose.ui.platform.LocalDensity.current
    SideEffect {
        drag.stripOrder = attachments.map { it.attachmentId }
        drag.slop = with(density) { 24.dp.toPx() }
    }
    DisposableEffect(Unit) { onDispose { drag.strip = null } }
    Row(
        Modifier
            .fillMaxWidth()
            .onGloballyPositioned { drag.strip = it.boundsInRoot() }
            .horizontalScroll(rememberScrollState(), enabled = drag.item == null)
            .padding(vertical = 8.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        if (attachments.isEmpty()) {
            Box(
                Modifier.height(96.dp).border(2.dp, MaterialTheme.colorScheme.outlineVariant, rounded(14.dp))
                    .padding(horizontal = 20.dp),
                contentAlignment = Alignment.Center,
            ) {
                Text(stringResource(R.string.strip_drop_here), color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
        for (a in attachments) {
            key(a.attachmentId) {
                DisposableEffect(a.attachmentId) { onDispose { drag.stripItems.remove(a.attachmentId) } }
                val coords = remember { arrayOfNulls<androidx.compose.ui.layout.LayoutCoordinates>(1) }
                val haptic = androidx.compose.ui.platform.LocalHapticFeedback.current
                val lifted = drag.item?.let { it.id == a.attachmentId && it.docKey == null } == true
                Box(
                    Modifier
                        .onGloballyPositioned {
                            coords[0] = it
                            drag.stripItems[a.attachmentId] = it.boundsInRoot()
                        }
                        .graphicsLayer { alpha = if (lifted) 0.3f else 1f }
                        .pointerInput(a.attachmentId) {
                            detectTapGestures(
                                onTap = {
                                    when {
                                        a.isImage -> onOpenImage(a)
                                        a.isVideo -> onOpenVideo(a)
                                        a.isAudio -> onToggleVoice(a)
                                        else -> onOpenFile(a)
                                    }
                                },
                            )
                        }
                        .dragHandle(drag, coords, DragItem(a.attachmentId, null, a.isImage)) {
                            haptic.performHapticFeedback(androidx.compose.ui.hapticfeedback.HapticFeedbackType.LongPress)
                        },
                ) {
                    AttachmentTile(a, playingId == a.attachmentId, loadThumb)
                    if (editable && !lifted) {
                        Surface(
                            shape = CircleShape,
                            color = MaterialTheme.colorScheme.surface.copy(alpha = 0.85f),
                            modifier = Modifier.align(Alignment.TopEnd).padding(4.dp).size(24.dp).clip(CircleShape).clickable { onRemove(a) },
                        ) {
                            Box(contentAlignment = Alignment.Center) {
                                Icon(Icons.Filled.Close, stringResource(R.string.delete), Modifier.size(14.dp))
                            }
                        }
                    }
                }
            }
        }
    }
}

/** One strip item, drawn only: taps and drags are handled by the strip. */
@Composable
private fun AttachmentTile(a: AttachmentInfo, playing: Boolean, loadThumb: suspend (String) -> Bitmap?) {
    val shape = rounded(14.dp)
    if (a.isImage) {
        Thumbnail(a.attachmentId, loadThumb, Modifier.size(96.dp).clip(shape))
    } else if (a.isVideo) {
        val ratio = if (a.width > 0 && a.height > 0) a.width.toFloat() / a.height else 1f
        Box(Modifier.height(96.dp).width((96 * ratio.coerceIn(0.75f, 1.8f)).dp).clip(shape)) {
            if (a.hasThumbnail) {
                Thumbnail(a.attachmentId, loadThumb, Modifier.fillMaxSize())
            } else {
                Box(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.surfaceContainerHigh))
            }
            Surface(shape = CircleShape, color = Color.Black.copy(alpha = 0.5f), modifier = Modifier.align(Alignment.Center).size(36.dp)) {
                Box(contentAlignment = Alignment.Center) { Icon(Icons.Filled.PlayArrow, stringResource(R.string.play), tint = Color.White) }
            }
            if (a.durationMs > 0) {
                Text(
                    formatDuration(a.durationMs),
                    color = Color.White,
                    style = MaterialTheme.typography.labelSmall,
                    modifier = Modifier.align(Alignment.BottomEnd).padding(6.dp)
                        .background(Color.Black.copy(alpha = 0.5f), RoundedCornerShape(4.dp)).padding(horizontal = 4.dp),
                )
            }
        }
    } else if (!a.isAudio) {
        Surface(shape = shape, color = MaterialTheme.colorScheme.surfaceContainerHigh, modifier = Modifier.height(96.dp).widthIn(min = 120.dp, max = 200.dp)) {
            Column(Modifier.padding(horizontal = 14.dp, vertical = 12.dp), verticalArrangement = Arrangement.SpaceBetween) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Icon(FileIcon, null, Modifier.size(22.dp), tint = MaterialTheme.colorScheme.primary)
                    Spacer(Modifier.width(6.dp))
                    Text(
                        a.name.substringAfterLast('.', "").uppercase().take(5),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Text(a.name.ifEmpty { a.mime }, style = MaterialTheme.typography.bodyMedium, maxLines = 2, overflow = TextOverflow.Ellipsis)
                Text(formatSize(a.size), style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
    } else {
        Surface(
            shape = shape,
            color = if (playing) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surfaceContainerHigh,
            modifier = Modifier.height(96.dp),
        ) {
            Row(Modifier.padding(horizontal = 16.dp), verticalAlignment = Alignment.CenterVertically) {
                Icon(if (playing) PauseIcon else Icons.Filled.PlayArrow, stringResource(R.string.play), Modifier.size(32.dp))
                Spacer(Modifier.width(8.dp))
                Column(Modifier.widthIn(max = 150.dp)) {
                    Icon(if (a.name.isEmpty()) MicIcon else FileIcon, null, Modifier.size(18.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
                    Text(formatDuration(a.durationMs), style = MaterialTheme.typography.titleMedium)
                    if (a.name.isNotEmpty()) {
                        Text(a.name, style = MaterialTheme.typography.labelSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                }
            }
        }
    }
}

/** A photo placed in the text (read mode); tap opens it full screen. */
@OptIn(ExperimentalFoundationApi::class)
@Composable
fun EmbeddedPhoto(
    a: AttachmentInfo,
    load: suspend (String) -> Bitmap?,
    onOpen: () -> Unit,
    modifier: Modifier = Modifier,
    onLongPress: (() -> Unit)? = null,
) {
    val bitmap by produceState<Bitmap?>(null, a.attachmentId) { value = load(a.attachmentId) }
    val ratio = if (a.width > 0 && a.height > 0) a.width.toFloat() / a.height else 4f / 3f
    Box(
        modifier.aspectRatio(ratio.coerceIn(0.5f, 3f)).clip(rounded(14.dp))
            .background(MaterialTheme.colorScheme.surfaceContainerHighest).combinedClickable(onClick = onOpen, onLongClick = onLongPress),
    ) {
        bitmap?.let { Image(it.asImageBitmap(), null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop) }
    }
}
@Composable
fun RemoveAttachmentDialog(onConfirm: () -> Unit, onDismiss: () -> Unit) {
    AlertDialog(
        onDismissRequest = onDismiss,
        text = { Text(stringResource(R.string.attachment_remove_confirm)) },
        confirmButton = { TextButton(onClick = onConfirm) { Text(stringResource(R.string.delete), color = MaterialTheme.colorScheme.error) } },
        dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.cancel)) } },
    )
}

/** Before a photo or a video leaves the vault as a plain file. */
@Composable
fun SaveCopyDialog(onConfirm: () -> Unit, onDismiss: () -> Unit) {
    AlertDialog(
        onDismissRequest = onDismiss,
        icon = { Icon(DownloadIcon, null) },
        title = { Text(stringResource(R.string.file_save_copy)) },
        text = { Text(stringResource(R.string.media_save_hint)) },
        confirmButton = { TextButton(onClick = onConfirm) { Text(stringResource(R.string.save)) } },
        dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.cancel)) } },
    )
}

/**
 * Full-screen photo with pinch-zoom and pan. Decoded in memory, never written to a file
 * unless the user asks for a copy ([onSave]).
 */
@Composable
fun ImageViewer(id: String, load: suspend (String) -> Bitmap?, onSave: (() -> Unit)?, onClose: () -> Unit) {
    val bitmap by produceState<Bitmap?>(null, id) { value = load(id) }
    var scale by remember { mutableFloatStateOf(1f) }
    var offset by remember { mutableStateOf(Offset.Zero) }
    Dialog(onDismissRequest = onClose, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Box(Modifier.fillMaxSize().background(Color.Black), contentAlignment = Alignment.Center) {
            val b = bitmap
            if (b == null) {
                CircularProgressIndicator()
            } else {
                Image(
                    b.asImageBitmap(), null,
                    Modifier.fillMaxSize()
                        .pointerInput(Unit) {
                            detectTransformGestures { _, pan, zoom, _ ->
                                scale = (scale * zoom).coerceIn(1f, 6f)
                                offset = if (scale == 1f) Offset.Zero else offset + pan
                            }
                        }
                        .graphicsLayer(scaleX = scale, scaleY = scale, translationX = offset.x, translationY = offset.y),
                    contentScale = ContentScale.Fit,
                )
            }
            IconButton(onClick = onClose, modifier = Modifier.align(Alignment.TopStart).systemBarsPadding().padding(8.dp)) {
                Icon(Icons.Filled.Close, stringResource(R.string.close), tint = Color.White)
            }
            if (onSave != null) {
                IconButton(onClick = onSave, modifier = Modifier.align(Alignment.TopEnd).systemBarsPadding().padding(8.dp)) {
                    Icon(DownloadIcon, stringResource(R.string.file_save_copy), tint = Color.White)
                }
            }
        }
    }
}

/**
 * In-app camera: Camera2 captures straight into memory (no file, nothing in the gallery).
 * [onCaptured] gets the JPEG bytes and the rotation to apply.
 */
@Composable
fun CameraCapture(onCaptured: (ByteArray, Int) -> Unit, onClose: () -> Unit) {
    val context = LocalContext.current
    val camera = remember { InMemoryCamera(context) }
    var busy by remember { mutableStateOf(false) }
    var aspect by remember { mutableFloatStateOf(3f / 4f) }
    var failed by remember { mutableStateOf(false) }
    DisposableEffect(Unit) { onDispose { camera.close() } }
    Dialog(onDismissRequest = onClose, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Box(Modifier.fillMaxSize().background(Color.Black), contentAlignment = Alignment.Center) {
            AndroidView(
                modifier = Modifier.fillMaxWidth().aspectRatio(aspect),
                factory = { ctx ->
                    TextureView(ctx).also { view ->
                        camera.open(
                            view,
                            onReady = { a -> view.post { aspect = a } },
                            onError = { view.post { failed = true } },
                        )
                    }
                },
            )
            if (failed) Text(stringResource(R.string.camera_failed), color = Color.White)
            IconButton(onClick = onClose, modifier = Modifier.align(Alignment.TopStart).systemBarsPadding().padding(8.dp)) {
                Icon(Icons.Filled.Close, stringResource(R.string.close), tint = Color.White)
            }
            Box(
                Modifier.align(Alignment.BottomCenter).systemBarsPadding().padding(bottom = 32.dp).size(76.dp)
                    .border(4.dp, Color.White, CircleShape).padding(8.dp).clip(CircleShape)
                    .background(if (busy) Color.Gray else Color.White)
                    .combinedClickableShutter(enabled = !busy && !failed) {
                        busy = true
                        val main = android.os.Handler(android.os.Looper.getMainLooper())
                        camera.capture(
                            onJpeg = { bytes -> main.post { onCaptured(bytes, camera.rotation) } },
                            onError = { main.post { busy = false } },
                        )
                    },
            )
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
private fun Modifier.combinedClickableShutter(enabled: Boolean, onClick: () -> Unit) =
    combinedClickable(enabled = enabled, onClick = onClick)

/** Records while shown; Done hands the AAC bytes over, Cancel throws them away. */
@Composable
fun VoiceRecordDialog(onDone: (ByteArray, Long) -> Unit, onDismiss: () -> Unit) {
    val context = LocalContext.current
    val recorder = remember { VoiceRecorder(context) }
    var elapsed by remember { mutableLongStateOf(0L) }
    var failed by remember { mutableStateOf(false) }
    DisposableEffect(Unit) {
        runCatching { recorder.start() }.onFailure { failed = true }
        onDispose { recorder.cancel() }
    }
    LaunchedEffect(Unit) {
        while (true) {
            elapsed = recorder.elapsedMs
            delay(200)
        }
    }
    AlertDialog(
        onDismissRequest = {},
        icon = { Icon(MicIcon, null, tint = MaterialTheme.colorScheme.error) },
        title = { Text(stringResource(if (failed) R.string.voice_failed else R.string.voice_recording)) },
        text = {
            Text(
                formatDuration(elapsed) + " / " + formatDuration(VoiceRecorder.MAX_DURATION_MS.toLong()),
                style = MaterialTheme.typography.displaySmall,
                modifier = Modifier.fillMaxWidth(),
            )
        },
        confirmButton = {
            TextButton(onClick = {
                val result = recorder.stop()
                if (result != null) onDone(result.audio, result.durationMs) else onDismiss()
            }, enabled = !failed) { Text(stringResource(R.string.done)) }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.cancel)) } },
    )
}

/**
 * A video, played full screen from memory ([MemorySource]): nothing is written out. Tap
 * pauses and resumes; the slider seeks.
 */
@Composable
fun VideoPlayer(a: AttachmentInfo, load: suspend (String) -> ByteArray?, onSave: () -> Unit, onClose: () -> Unit) {
    val bytes by produceState<ByteArray?>(null, a.attachmentId) { value = load(a.attachmentId) }
    val player = remember { arrayOfNulls<MediaPlayer>(1) }
    var playing by remember { mutableStateOf(false) }
    var duration by remember { mutableLongStateOf(a.durationMs) }
    var position by remember { mutableLongStateOf(0L) }
    var seeking by remember { mutableStateOf<Float?>(null) }
    var failed by remember { mutableStateOf(false) }
    DisposableEffect(Unit) {
        onDispose {
            player[0]?.let { runCatching { it.stop() }; it.release() }
            player[0] = null
            bytes?.fill(0)
        }
    }
    LaunchedEffect(playing) {
        while (playing) {
            player[0]?.let { p -> runCatching { position = p.currentPosition.toLong() } }
            delay(200)
        }
    }
    Dialog(onDismissRequest = onClose, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Box(Modifier.fillMaxSize().background(Color.Black).systemBarsPadding()) {
            val data = bytes
            if (data == null || failed) {
                if (failed) {
                    Text(stringResource(R.string.video_failed), color = Color.White, modifier = Modifier.align(Alignment.Center).padding(24.dp))
                } else {
                    CircularProgressIndicator(Modifier.align(Alignment.Center))
                }
            } else {
                val ratio = if (a.width > 0 && a.height > 0) a.width.toFloat() / a.height else 16f / 9f
                AndroidView(
                    factory = { context ->
                        TextureView(context).apply {
                            surfaceTextureListener = object : TextureView.SurfaceTextureListener {
                                override fun onSurfaceTextureAvailable(texture: SurfaceTexture, w: Int, h: Int) {
                                    runCatching {
                                        val p = MediaPlayer()
                                        p.setDataSource(MemorySource(data))
                                        p.setSurface(ViewSurface(texture))
                                        p.setOnCompletionListener {
                                            playing = false
                                            position = duration
                                        }
                                        p.prepare()
                                        if (p.duration > 0) duration = p.duration.toLong()
                                        p.start()
                                        player[0] = p
                                        playing = true
                                    }.onFailure { failed = true }
                                }

                                override fun onSurfaceTextureSizeChanged(texture: SurfaceTexture, w: Int, h: Int) = Unit
                                override fun onSurfaceTextureDestroyed(texture: SurfaceTexture): Boolean {
                                    player[0]?.let { runCatching { it.stop() }; it.release() }
                                    player[0] = null
                                    playing = false
                                    return true
                                }

                                override fun onSurfaceTextureUpdated(texture: SurfaceTexture) = Unit
                            }
                        }
                    },
                    modifier = Modifier.align(Alignment.Center).fillMaxWidth().aspectRatio(ratio.coerceIn(0.3f, 3f))
                        .pointerInput(Unit) {
                            detectTapGestures {
                                val p = player[0] ?: return@detectTapGestures
                                if (p.isPlaying) {
                                    p.pause()
                                    playing = false
                                } else {
                                    if (position >= duration && duration > 0) p.seekTo(0)
                                    p.start()
                                    playing = true
                                }
                            }
                        },
                )
                if (!playing) {
                    Icon(Icons.Filled.PlayArrow, null, Modifier.align(Alignment.Center).size(64.dp), tint = Color.White.copy(alpha = 0.8f))
                }
                Column(Modifier.align(Alignment.BottomCenter).fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp)) {
                    Slider(
                        value = seeking ?: if (duration > 0) (position.toFloat() / duration).coerceIn(0f, 1f) else 0f,
                        onValueChange = { seeking = it },
                        onValueChangeFinished = {
                            seeking?.let { f ->
                                val to = (f * duration).toLong()
                                player[0]?.seekTo(to.toInt())
                                position = to
                            }
                            seeking = null
                        },
                    )
                    Text(
                        formatDuration(seeking?.let { (it * duration).toLong() } ?: position) + " / " + formatDuration(duration),
                        color = Color.White,
                        style = MaterialTheme.typography.labelMedium,
                    )
                }
            }
            Row(Modifier.align(Alignment.TopEnd).padding(8.dp)) {
                IconButton(onClick = onSave) { Icon(DownloadIcon, stringResource(R.string.file_save_copy), tint = Color.White) }
                IconButton(onClick = onClose) { Icon(Icons.Filled.Close, stringResource(R.string.close), tint = Color.White) }
            }
        }
    }
}

/** An attached file: open it in another app (from memory) or save a plain copy. */
@Composable
fun FileDialog(a: AttachmentInfo, onOpen: () -> Unit, onSave: () -> Unit, onDismiss: () -> Unit) {
    AlertDialog(
        onDismissRequest = onDismiss,
        icon = { Icon(FileIcon, null) },
        title = { Text(a.name.ifEmpty { a.mime }, maxLines = 2, overflow = TextOverflow.Ellipsis) },
        text = {
            Column {
                Text(a.mime + " · " + formatSize(a.size), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                Spacer(Modifier.height(12.dp))
                Row(
                    Modifier.fillMaxWidth().clip(rounded(12.dp)).clickable(onClick = onOpen).padding(vertical = 12.dp, horizontal = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Icon(OpenInNewIcon, null, tint = MaterialTheme.colorScheme.primary)
                    Spacer(Modifier.width(16.dp))
                    Text(stringResource(R.string.file_open_with), style = MaterialTheme.typography.bodyLarge)
                }
                Row(
                    Modifier.fillMaxWidth().clip(rounded(12.dp)).clickable(onClick = onSave).padding(vertical = 12.dp, horizontal = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Icon(DownloadIcon, null, tint = MaterialTheme.colorScheme.primary)
                    Spacer(Modifier.width(16.dp))
                    Text(stringResource(R.string.file_save_copy), style = MaterialTheme.typography.bodyLarge)
                }
                Spacer(Modifier.height(8.dp))
                Text(stringResource(R.string.file_leaves_hint), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.close)) } },
    )
}
