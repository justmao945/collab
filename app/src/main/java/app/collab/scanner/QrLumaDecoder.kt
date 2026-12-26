package app.collab.scanner

import com.google.zxing.BarcodeFormat
import com.google.zxing.BinaryBitmap
import com.google.zxing.DecodeHintType
import com.google.zxing.MultiFormatReader
import com.google.zxing.PlanarYUVLuminanceSource
import com.google.zxing.ReaderException
import com.google.zxing.common.HybridBinarizer
import java.nio.ByteBuffer

/**
 * Pure-JVM ZXing QR decoder for CameraX Y-plane luminance frames. Keeping CameraX pixel access
 * out of this object makes the decode path unit-testable without bundled native scanner code.
 */
object QrLumaDecoder {
    private val hints: Map<DecodeHintType, Any> = mapOf(
        DecodeHintType.POSSIBLE_FORMATS to listOf(BarcodeFormat.QR_CODE),
        DecodeHintType.TRY_HARDER to true,
    )

    internal data class LumaFrame(val data: ByteArray, val width: Int, val height: Int)

    /**
     * Decodes one YUV_420_888 Y-plane buffer. [rotationDegrees] is the clockwise rotation needed
     * to make the frame upright (CameraX `ImageInfo.rotationDegrees`).
     */
    fun decodeYPlane(
        yPlane: ByteBuffer,
        width: Int,
        height: Int,
        rowStride: Int,
        pixelStride: Int,
        rotationDegrees: Int,
    ): String? {
        if (width <= 0 || height <= 0 || rowStride < width || pixelStride < 1) return null
        val luma = ByteArray(width * height)
        val limit = yPlane.limit()
        if (pixelStride == 1 && rowStride == width) {
            if (limit < luma.size) return null
            for (i in luma.indices) luma[i] = yPlane.get(i)
        } else {
            var out = 0
            for (row in 0 until height) {
                val rowBase = row * rowStride
                for (col in 0 until width) {
                    val index = rowBase + col * pixelStride
                    if (index >= limit) return null
                    luma[out++] = yPlane.get(index)
                }
            }
        }
        return decodeLuma(luma, width, height, rotationDegrees)
    }

    internal fun decodeLuma(luma: ByteArray, width: Int, height: Int, rotationDegrees: Int): String? {
        val upright = rotateClockwise(luma, width, height, rotationDegrees) ?: return null
        tryDecode(upright.data, upright.width, upright.height)?.let { return it }
        // `collab-node qr` prints light modules on a dark terminal background; retry inverted.
        for (i in upright.data.indices) {
            upright.data[i] = upright.data[i].toInt().xor(0xFF).toByte()
        }
        return tryDecode(upright.data, upright.width, upright.height)
    }

    internal fun rotateClockwise(
        source: ByteArray,
        width: Int,
        height: Int,
        rotationDegrees: Int,
    ): LumaFrame? {
        if (width <= 0 || height <= 0 || source.size < width * height) return null
        val normalized = ((rotationDegrees % 360) + 360) % 360
        if (normalized == 0) {
            return LumaFrame(source.copyOf(width * height), width, height)
        }
        if (normalized != 90 && normalized != 180 && normalized != 270) return null
        val out = ByteArray(width * height)
        var i = 0
        when (normalized) {
            90 -> {
                // Output is height-wide and width-high.
                for (y in 0 until height) {
                    for (x in 0 until width) {
                        out[x * height + (height - 1 - y)] = source[i++]
                    }
                }
                return LumaFrame(out, height, width)
            }
            180 -> {
                for (y in 0 until height) {
                    for (x in 0 until width) {
                        out[(height - 1 - y) * width + (width - 1 - x)] = source[i++]
                    }
                }
                return LumaFrame(out, width, height)
            }
            else -> {
                // 270 degrees clockwise (90 counter-clockwise): output is height-wide and width-high.
                for (y in 0 until height) {
                    for (x in 0 until width) {
                        out[(width - 1 - x) * height + y] = source[i++]
                    }
                }
                return LumaFrame(out, height, width)
            }
        }
    }

    private fun tryDecode(luma: ByteArray, width: Int, height: Int): String? {
        return try {
            val source = PlanarYUVLuminanceSource(luma, width, height, 0, 0, width, height, false)
            val bitmap = BinaryBitmap(HybridBinarizer(source))
            MultiFormatReader().decode(bitmap, hints).text?.takeIf { it.isNotBlank() }
        } catch (_: ReaderException) {
            null
        }
    }
}
