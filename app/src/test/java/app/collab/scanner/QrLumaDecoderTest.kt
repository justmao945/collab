package app.collab.scanner

import com.google.zxing.BarcodeFormat
import com.google.zxing.EncodeHintType
import com.google.zxing.qrcode.QRCodeWriter
import java.nio.ByteBuffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class QrLumaDecoderTest {
    private val payload = """{"v":2,"nodeId":"node-1","name":"Node","key":"AQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQE=","endpoints":[{"type":"lan","url":"ws://192.168.1.20:7443"}],"code":"one-time"}"""

    private fun qrLuma(size: Int = 320, inverted: Boolean = false): ByteArray {
        val matrix = QRCodeWriter().encode(
            payload,
            BarcodeFormat.QR_CODE,
            size,
            size,
            mapOf(EncodeHintType.MARGIN to 4),
        )
        val luma = ByteArray(size * size)
        for (y in 0 until size) {
            for (x in 0 until size) {
                val darkModule = matrix[x, y]
                val lowLuma = if (inverted) !darkModule else darkModule
                luma[y * size + x] = if (lowLuma) 0 else 0xFF.toByte()
            }
        }
        return luma
    }

    @Test
    fun decodesYPlaneWithRowPadding() {
        val size = 320
        val rowStride = 352
        val upright = qrLuma(size)
        val padded = ByteArray(rowStride * size) { 0x7F }
        for (row in 0 until size) {
            System.arraycopy(upright, row * size, padded, row * rowStride, size)
        }
        val decoded = QrLumaDecoder.decodeYPlane(
            yPlane = ByteBuffer.wrap(padded),
            width = size,
            height = size,
            rowStride = rowStride,
            pixelStride = 1,
            rotationDegrees = 0,
        )
        assertEquals(payload, decoded)
    }

    @Test
    fun decodesAllCameraRotations() {
        val size = 320
        val upright = qrLuma(size)
        for (rotation in listOf(0, 90, 180, 270)) {
            // Simulate a sensor frame that needs `rotation` degrees clockwise to become upright.
            val sensor = QrLumaDecoder.rotateClockwise(upright, size, size, (360 - rotation) % 360)!!
            val decoded = QrLumaDecoder.decodeYPlane(
                yPlane = ByteBuffer.wrap(sensor.data),
                width = sensor.width,
                height = sensor.height,
                rowStride = sensor.width,
                pixelStride = 1,
                rotationDegrees = rotation,
            )
            assertEquals("rotation $rotation", payload, decoded)
        }
    }

    @Test
    fun decodesInvertedTerminalQr() {
        val size = 320
        val inverted = qrLuma(size, inverted = true)
        assertEquals(
            payload,
            QrLumaDecoder.decodeYPlane(
                yPlane = ByteBuffer.wrap(inverted),
                width = size,
                height = size,
                rowStride = size,
                pixelStride = 1,
                rotationDegrees = 0,
            ),
        )
    }

    @Test
    fun returnsNullWhenNoQrIsPresent() {
        val size = 96
        val blank = ByteArray(size * size) { 0x80.toByte() }
        assertNull(
            QrLumaDecoder.decodeYPlane(ByteBuffer.wrap(blank), size, size, size, 1, 0),
        )
        assertNull(QrLumaDecoder.decodeYPlane(ByteBuffer.wrap(ByteArray(0)), 0, 0, 0, 1, 0))
    }

    @Test
    fun rotateClockwiseMapsPixels() {
        val source = byteArrayOf(1, 2, 3, 4, 5, 6) // 2 wide x 3 high
        val rotated = QrLumaDecoder.rotateClockwise(source, 2, 3, 90)!!
        assertEquals(3, rotated.width)
        assertEquals(2, rotated.height)
        assertTrue(rotated.data.contentEquals(byteArrayOf(5, 3, 1, 6, 4, 2)))
    }
}
