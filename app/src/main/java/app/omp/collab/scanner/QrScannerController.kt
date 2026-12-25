package app.omp.collab.scanner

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
 * CameraX Preview + ImageAnalysis + ML Kit bundled QR 扫描控制器。
 * 生命周期内只交付一次结果；stop()/close() 会解绑相机并释放分析器，不保存任何画面。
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
    private var onError: ((String) -> Unit)? = null

    private val analyzer = ImageAnalysis.Analyzer { imageProxy ->
        analyze(imageProxy)
    }

    fun start(
        lifecycleOwner: LifecycleOwner,
        previewView: PreviewView,
        onQrScanned: (String) -> Unit,
        onReady: () -> Unit,
        onError: (String) -> Unit,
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
     * 识别成功后重新允许分析下一帧；用于 ViewModel 留在扫码页并提示时的冷却后继续。
     */
    fun rearm() {
        if (closed || !started) return
        armGeneration.incrementAndGet()
        accepting.set(true)
        imageAnalysis?.setAnalyzer(analysisExecutor, analyzer)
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
        callback?.invoke("无法启动相机，请检查相机是否被占用")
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
                        // 识别一次后立即停止分析，等待 UI 决定离开或冷却后 rearm。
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
