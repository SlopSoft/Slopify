package slopsoft.slopify

import android.Manifest
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.PersistableBundle
import android.view.HapticFeedbackConstants
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.camera.core.ImageProxy
import androidx.camera.view.CameraController
import androidx.camera.view.LifecycleCameraController
import androidx.camera.view.PreviewView
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.google.zxing.PlanarYUVLuminanceSource
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.util.concurrent.Executors

private val Context.clipboard get() = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager

private suspend fun Context.share(qr: InviteQr) {
    val uri =
        withContext(Dispatchers.IO) {
            val folder = File(cacheDir, "invites").apply { mkdirs() }
            folder.listFiles()?.filter { it.lastModified() < System.currentTimeMillis() - 86400000L }?.forEach { it.delete() }
            val file = File.createTempFile("Slopify-", ".png", folder)
            val bitmap = Bitmap.createBitmap(qr.pixels(), qr.width, qr.width, Bitmap.Config.ARGB_8888)
            file.outputStream().use { check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)) }
            FileProvider.getUriForFile(this@share, "$packageName.invitations", file)
        }
    val send =
        Intent(Intent.ACTION_SEND).apply {
            type = "image/png"
            putExtra(Intent.EXTRA_STREAM, uri)
            clipData = ClipData.newUri(contentResolver, "Slopify", uri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
    startActivity(Intent.createChooser(send, null))
}

@Composable
internal actual fun InviteActions(
    invite: Invitation,
    qr: InviteQr?,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var status by remember { mutableStateOf("") }
    Button(enabled = qr != null, onClick = {
        scope.launch {
            runCatching { context.share(checkNotNull(qr)) }.onFailure { status = "Не удалось отправить QR" }
        }
    }) { Text("Поделиться") }
    TextButton(onClick = {
        val clip = ClipData.newPlainText("Slopify", invite.link)
        if (android.os.Build.VERSION.SDK_INT >= 24) {
            clip.description.extras = PersistableBundle().apply { putBoolean("android.content.extra.IS_SENSITIVE", true) }
        }
        context.clipboard.setPrimaryClip(clip)
        status = "Ссылка скопирована"
    }) { Text("Копировать ссылку") }
    if (status.isNotEmpty()) Text(status)
}

private fun Context.readQr(uri: Uri): String? {
    val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, options) }
    if (options.outWidth <= 0 || options.outHeight <= 0) return null
    options.inSampleSize = 1
    while (maxOf(options.outWidth, options.outHeight) / options.inSampleSize > 2048) options.inSampleSize *= 2
    options.inJustDecodeBounds = false
    val bitmap = contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, options) } ?: return null
    val pixels = IntArray(bitmap.width * bitmap.height)
    bitmap.getPixels(pixels, 0, bitmap.width, 0, 0, bitmap.width, bitmap.height)
    return decodeQr(bitmap.width, bitmap.height, pixels)
}

@Composable
internal actual fun InviteInput(
    enabled: Boolean,
    receive: (text: String, fromImage: Boolean) -> Unit,
) {
    val context = LocalContext.current
    val view = LocalView.current
    val scope = rememberCoroutineScope()
    var scanning by remember { mutableStateOf(false) }
    var permitted by remember { mutableStateOf(false) }
    var reading by remember { mutableStateOf(false) }

    fun finish(link: String?) {
        scanning = false
        if (link != null &&
            (parseInvitation(link) != null || parseQuickLogin(link) != null)
        ) {
            view.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
        }
        receive(link.orEmpty(), true)
    }
    val permission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { permitted = it }
    val gallery =
        rememberLauncherForActivityResult(ActivityResultContracts.PickVisualMedia()) { uri ->
            if (uri != null) {
                reading = true
                scope.launch {
                    val result = withContext(Dispatchers.IO) { runCatching { context.readQr(uri) }.getOrNull() }
                    reading = false
                    finish(result)
                }
            }
        }
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        OutlinedButton(modifier = Modifier.fillMaxWidth(), enabled = enabled && !reading, onClick = {
            permitted = ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED
            scanning = true
            if (!permitted) permission.launch(Manifest.permission.CAMERA)
        }) { Text(if (reading) "Распознавание…" else "Сканировать QR") }
        TextButton(modifier = Modifier.fillMaxWidth(), enabled = enabled && !reading, onClick = {
            receive(
                context.clipboard.primaryClip
                    ?.getItemAt(0)
                    ?.text
                    ?.toString()
                    ?.trim()
                    .orEmpty(),
                false,
            )
        }) { Text("Вставить ссылку") }
    }
    if (scanning && enabled) {
        AlertDialog(
            onDismissRequest = { scanning = false },
            title = { Text("Сканировать QR") },
            text = {
                if (permitted) {
                    CameraPreview(::finish)
                } else {
                    Text("Для сканирования разрешите доступ к камере или выберите изображение из галереи.")
                }
            },
            confirmButton = {
                Button(onClick = {
                    scanning = false
                    gallery.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly))
                }) { Text("Из галереи") }
            },
            dismissButton = { TextButton(onClick = { scanning = false }) { Text("Отмена") } },
        )
    }
}

private fun ImageProxy.readQr(): String? {
    val plane = planes.first()
    val data = ByteArray(plane.buffer.remaining())
    plane.buffer.get(data)
    return decodeQr(PlanarYUVLuminanceSource(data, plane.rowStride, height, 0, 0, width, height, false))
}

@Composable
private fun CameraPreview(receive: (String) -> Unit) {
    val context = LocalContext.current
    val owner = LocalLifecycleOwner.current
    val preview = remember(context) { PreviewView(context).apply { implementationMode = PreviewView.ImplementationMode.COMPATIBLE } }
    val current by rememberUpdatedState(receive)
    var failed by remember { mutableStateOf(false) }
    DisposableEffect(owner, preview) {
        val main = ContextCompat.getMainExecutor(context)
        val executor = Executors.newSingleThreadExecutor()
        var active = true
        val camera = LifecycleCameraController(context)
        try {
            camera.setEnabledUseCases(CameraController.IMAGE_ANALYSIS)
            var lastFrame = 0L
            camera.setImageAnalysisAnalyzer(executor) { frame ->
                val now = android.os.SystemClock.elapsedRealtime()
                if (now - lastFrame < 150) {
                    frame.close()
                    return@setImageAnalysisAnalyzer
                }
                lastFrame = now
                val result = frame.use { runCatching { it.readQr() }.getOrNull() }
                if (result != null) {
                    main.execute {
                        if (active) {
                            active = false
                            current(result)
                        }
                    }
                }
            }
            preview.controller = camera
            camera.bindToLifecycle(owner)
            val ready = camera.initializationFuture
            ready.addListener({ if (active && runCatching { ready.get() }.isFailure) failed = true }, main)
        } catch (_: RuntimeException) {
            failed = true
        }
        onDispose {
            active = false
            camera.clearImageAnalysisAnalyzer()
            preview.controller = null
            camera.unbind()
            executor.shutdown()
        }
    }
    if (failed) {
        Text("Камера недоступна. Выберите QR из галереи.")
        return
    }
    val accent = MaterialTheme.colorScheme.primary
    Box(Modifier.fillMaxWidth().aspectRatio(1f)) {
        AndroidView(factory = { preview }, modifier = Modifier.fillMaxSize())
        Canvas(Modifier.fillMaxSize()) {
            val edge = size.width * 0.1f
            val side = size.width - 2 * edge
            drawRect(Color.Black.copy(alpha = 0.5f), Offset(edge / 2, edge / 2), Size(side + edge, side + edge), style = Stroke(edge))
            val dash = side / 5
            drawRect(
                accent,
                Offset(edge, edge),
                Size(side, side),
                style = Stroke(3.dp.toPx(), pathEffect = PathEffect.dashPathEffect(floatArrayOf(2 * dash, 3 * dash), dash)),
            )
        }
    }
}

internal actual typealias InviteQr = JvmInviteQr

internal actual fun encodeInvite(link: String): InviteQr = encodeJvmInvite(link)
