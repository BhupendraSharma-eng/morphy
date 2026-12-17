package bhupendra.morphy.ui

import android.view.SurfaceHolder
import android.view.SurfaceView
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.SecureFlagPolicy
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import bhupendra.morphy.pilot.inspectSample
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import org.morphy.host.ICatalogInspection

@Composable
internal fun CatalogPreviewButton() {
    var open by remember { mutableStateOf(false) }
    TextButton(onClick = { open = true }) { Text("Preview demo workspace") }
    if (!open) return
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    DisposableEffect(lifecycle) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_PAUSE || event == Lifecycle.Event.ON_STOP) open = false
        }
        lifecycle.addObserver(observer)
        onDispose { lifecycle.removeObserver(observer) }
    }
    Dialog(onDismissRequest = { open = false }, properties = DialogProperties(
        securePolicy = SecureFlagPolicy.SecureOn, usePlatformDefaultWidth = false,
    )) {
        Surface(shape = MaterialTheme.shapes.extraLarge, modifier = Modifier
            .padding(20.dp).widthIn(max = 400.dp).fillMaxWidth().fillMaxHeight(.88f)) {
            Column(Modifier.padding(16.dp), horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("Demo workspace", style = MaterialTheme.typography.titleLarge)
                Text("Read-only sample · up to 30 seconds", style = MaterialTheme.typography.bodyMedium)
                val scope = rememberCoroutineScope()
                var status by remember { mutableStateOf("Connecting…") }
                var done by remember { mutableStateOf(false) }
                Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
                    if (!done) AndroidView(modifier = Modifier.aspectRatio(9f / 16f),
                        factory = { context ->
                            SurfaceView(context).apply {
                                setSecure(true)
                                isFocusable = false
                                holder.setFixedSize(720, 1280)
                                holder.addCallback(object : SurfaceHolder.Callback {
                                    var job: Job? = null
                                    override fun surfaceCreated(h: SurfaceHolder) = Unit
                                    override fun surfaceChanged(h: SurfaceHolder, format: Int, w: Int, height: Int) {
                                        if (job != null || w != 720 || height != 1280) return
                                        job = scope.launch {
                                            val result = try {
                                                inspectSample(context, h.surface) { status = "Viewing sample" }
                                            } catch (cancel: CancellationException) {
                                                throw cancel
                                            } catch (_: Exception) { ICatalogInspection.UNAVAILABLE }
                                            status = when (result) {
                                                ICatalogInspection.TIMEOUT -> "Preview ended"
                                                ICatalogInspection.BUSY -> "Another task is running"
                                                ICatalogInspection.REVOKED -> "Preview disconnected"
                                                else -> "Preview unavailable on this build"
                                            }
                                            done = true
                                        }
                                    }
                                    override fun surfaceDestroyed(h: SurfaceHolder) {
                                        job?.cancel()
                                        if (!done) open = false
                                    }
                                })
                            }
                        })
                }
                Text(status, style = MaterialTheme.typography.bodyMedium)
                Button(onClick = { open = false }) { Text(if (done) "Close" else "Stop preview") }
            }
        }
    }
}
