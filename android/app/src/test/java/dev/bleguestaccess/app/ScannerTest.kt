package dev.bleguestaccess.app

import com.google.zxing.BarcodeFormat
import com.google.zxing.PlanarYUVLuminanceSource
import com.google.zxing.qrcode.QRCodeWriter
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ScannerTest {
    @Test
    fun `reads the code from a camera picture`() {
        val text = SimulatedHouse().qrCode
        val code = QRCodeWriter().encode(text, BarcodeFormat.QR_CODE, 300, 300)
        val (width, height) = 1280 to 720
        // Cameras may add bytes at the end of each row.
        val stride = 1344
        val picture = ByteArray(stride * height) { 110 }
        for (y in 0 until 300) for (x in 0 until 300) {
            picture[(y + 200) * stride + x + 500] = if (code[x, y]) 40 else -56
        }
        fun source(data: ByteArray) =
            PlanarYUVLuminanceSource(data, stride, height, 0, 0, width, height, false)
        assertEquals(text, readQrCode(source(picture)))
        assertNull(readQrCode(source(ByteArray(stride * height))))
    }
}
