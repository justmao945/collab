package app.collab.scanner

import android.content.Context
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import androidx.camera.core.Preview
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.core.content.ContextCompat
import androidx.lifecycle.LifecycleOwner
import app.collab.R
import app.collab.UiText
import java.io.Closeable
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * CameraX Preview + ImageAnalysis + ZXing QR scanner controller.
 * Delivers at most one result per lifecycle; stop()/close() unbind the camera and release the
 * analyzer without retaining any frames.
 */
class QrScannerController(context: Context) : Closeable {

    private val appContext = context.applicationContext
    private val mainExecutor = ContextCompat.getMainExecutor(appContext)
    private val analysisExecutor = Executors.newSingleThreadExecutor()

    private val accepting = AtomicBoolean(false)
    private val armGeneration = AtomicInteger(0)
    private val bindGeneration = AtomicInteger(0)

    private var started = false
    private var closed = false
    private var cameraProvider: ProcessCameraProvider? = null
    private var imageAnalysis: ImageAnalysis? = null
    private var onQrScanned: ((String) -> Unit)? = null
    private var onReady: (() -> Unit)? = null
    private var onError: ((UiText) -> Unit)? = null

    private val analyzer = ImageAnalysis.Analyzer { imageProxy ->
        analyze(imageProxy)
    }

    fun start(
        lifecycleOwner: LifecycleOwner,
        previewView: PreviewView,
        onQrScanned: (String) -> Unit,
        onReady: () -> Unit,
        onError: (UiText) -> Unit,
    ) {
        if (closed || started) return
        started = true
        this.onQrScanned = onQrScanned
        this.onReady = onReady
        this.onError = onError
        accepting.set(true)
        armGeneration.incrementAndGet()
        val token = bindGeneration.incrementAndGet()

        val future = ProcessCameraProvider.getInstance(appContext)
        future.addListener({
            if (closed || !started || token != bindGeneration.get()) return@addListener
            try {
                val provider = future.get()
                val preview = Preview.Builder().build().apply {
                    setSurfaceProvider(previewView.surfaceProvider)
                }
                val analysis = ImageAnalysis.Builder()
                    .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                    .build()
                analysis.setAnalyzer(analysisExecutor, analyzer)
                provider.unbindAll()
                provider.bindToLifecycle(
                    lifecycleOwner,
                    CameraSelector.DEFAULT_BACK_CAMERA,
                    preview,
                    analysis,
                )
                cameraProvider = provider
                imageAnalysis = analysis
                this.onReady?.invoke()
            } catch (e: Exception) {
                handleFailure(token)
            }
        }, mainExecutor)
    }

    /**
     * Re-enable analysis of the next frame after a successful scan; used to continue after a
     * cooldown while the ViewModel stays on the scanner screen and shows a message.
     */
    fun rearm() {
        if (closed || !started) return
        armGeneration.incrementAndGet()
        accepting.set(true)
        imageAnalysis?.setAnalyzer(analysisExecutor, analyzer)
    }

    /** Pause analysis while a modal prompt owns the scan result; does not unbind the camera. */
    fun pauseAnalysis() {
        if (closed) return
        accepting.set(false)
        armGeneration.incrementAndGet()
        runCatching { imageAnalysis?.clearAnalyzer() }
    }

    fun stop() {
        if (closed) return
        started = false
        bindGeneration.incrementAndGet()
        accepting.set(false)
        armGeneration.incrementAndGet()
        runCatching { imageAnalysis?.clearAnalyzer() }
        imageAnalysis = null
        runCatching { cameraProvider?.unbindAll() }
        cameraProvider = null
        onQrScanned = null
        onReady = null
        onError = null
    }

    override fun close() {
        if (closed) return
        stop()
        closed = true
        analysisExecutor.shutdown()
    }

    private fun handleFailure(token: Int) {
        if (closed || token != bindGeneration.get()) return
        started = false
        accepting.set(false)
        armGeneration.incrementAndGet()
        bindGeneration.incrementAndGet()
        runCatching { imageAnalysis?.clearAnalyzer() }
        imageAnalysis = null
        runCatching { cameraProvider?.unbindAll() }
        cameraProvider = null
        val callback = onError
        onQrScanned = null
        onReady = null
        onError = null
        callback?.invoke(UiText(R.string.camera_start_failed))
    }

    private fun analyze(imageProxy: ImageProxy) {
        if (closed || !started || !accepting.get()) {
            imageProxy.close()
            return
        }
        val frameGeneration = armGeneration.get()
        val result = try {
            decodeFrame(imageProxy)
        } catch (_: Exception) {
            null
        } finally {
            imageProxy.close()
        }
        if (result == null) return
        mainExecutor.execute {
            if (closed || !started || frameGeneration != armGeneration.get()) return@execute
            if (accepting.compareAndSet(true, false)) {
                // Stop analysis immediately after one scan; wait for the UI to leave or rearm after cooldown.
                armGeneration.incrementAndGet()
                runCatching { imageAnalysis?.clearAnalyzer() }
                onQrScanned?.invoke(result)
            }
        }
    }

    private fun decodeFrame(imageProxy: ImageProxy): String? {
        val plane = imageProxy.planes.firstOrNull() ?: return null
        val yPlane = plane.buffer.duplicate().apply { rewind() }
        return QrLumaDecoder.decodeYPlane(
            yPlane = yPlane,
            width = imageProxy.width,
            height = imageProxy.height,
            rowStride = plane.rowStride,
            pixelStride = plane.pixelStride,
            rotationDegrees = imageProxy.imageInfo.rotationDegrees,
        )
    }
}
