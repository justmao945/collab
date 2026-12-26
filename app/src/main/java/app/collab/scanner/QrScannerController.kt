package app.collab.scanner

import android.content.Context
import androidx.camera.core.CameraSelector
import androidx.camera.core.ExperimentalGetImage
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import androidx.camera.core.Preview
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.core.content.ContextCompat
import androidx.lifecycle.LifecycleOwner
import app.collab.R
import app.collab.UiText
import com.google.mlkit.vision.barcode.BarcodeScanner
import com.google.mlkit.vision.barcode.BarcodeScannerOptions
import com.google.mlkit.vision.barcode.BarcodeScanning
import com.google.mlkit.vision.barcode.common.Barcode
import com.google.mlkit.vision.common.InputImage
import java.io.Closeable
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * CameraX Preview + ImageAnalysis + bundled ML Kit QR scanner controller.
 * Delivers at most one result per lifecycle; stop()/close() unbind the camera and release the
 * analyzer without retaining any frames.
 */
class QrScannerController(context: Context) : Closeable {

    private val appContext = context.applicationContext
    private val mainExecutor = ContextCompat.getMainExecutor(appContext)
    private val analysisExecutor = Executors.newSingleThreadExecutor()
    private val scanner: BarcodeScanner = BarcodeScanning.getClient(
        BarcodeScannerOptions.Builder()
            .setBarcodeFormats(Barcode.FORMAT_QR_CODE)
            .build(),
    )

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
        runCatching { scanner.close() }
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

    @androidx.annotation.OptIn(ExperimentalGetImage::class)
    private fun analyze(imageProxy: ImageProxy) {
        if (closed || !started || !accepting.get()) {
            imageProxy.close()
            return
        }
        val mediaImage = imageProxy.image
        if (mediaImage == null) {
            imageProxy.close()
            return
        }
        val frameGeneration = armGeneration.get()
        try {
            val inputImage = InputImage.fromMediaImage(
                mediaImage,
                imageProxy.imageInfo.rotationDegrees,
            )
            scanner.process(inputImage)
                .addOnSuccessListener(mainExecutor) { barcodes ->
                    if (closed || !started || frameGeneration != armGeneration.get()) {
                        return@addOnSuccessListener
                    }
                    var rawValue: String? = null
                    for (barcode in barcodes) {
                        val value = barcode.rawValue
                        if (!value.isNullOrBlank()) {
                            rawValue = value
                            break
                        }
                    }
                    val result = rawValue
                    if (result != null && accepting.compareAndSet(true, false)) {
                        // Stop analysis immediately after one scan; wait for the UI to leave or rearm after cooldown.
                        armGeneration.incrementAndGet()
                        runCatching { imageAnalysis?.clearAnalyzer() }
                        onQrScanned?.invoke(result)
                    }
                }
                .addOnCompleteListener(mainExecutor) {
                    imageProxy.close()
                }
        } catch (e: Exception) {
            imageProxy.close()
        }
    }
}
