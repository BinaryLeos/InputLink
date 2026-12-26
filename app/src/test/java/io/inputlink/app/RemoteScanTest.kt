package io.inputlink.app

import com.google.zxing.BarcodeFormat
import com.google.zxing.PlanarYUVLuminanceSource
import com.google.zxing.RGBLuminanceSource
import com.google.zxing.qrcode.QRCodeWriter
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class RemoteScanTest {
    private val message = "inputlink://pair?host=192.0.2.1&port=40150&id=demo"
    private val size = 320
    private val qr = QRCodeWriter().encode(message, BarcodeFormat.QR_CODE, size, size)

    @Test fun albumImageAndBlankImage() {
        val pixels = IntArray(size * size) { if (qr[it % size, it / size]) 0xff000000.toInt() else -1 }
        assertEquals(message, scanQr(RGBLuminanceSource(size, size, pixels)))
        pixels.fill(-1)
        assertNull(scanQr(RGBLuminanceSource(size, size, pixels)))
    }

    @Test fun portraitQrInSidewaysCameraFrame() {
        val width = 1280
        val height = 720
        val nv21 = ByteArray(width * height * 3 / 2) { -1 }
        for (x in 0 until size) for (y in 0 until size) if (qr[x, y]) {
            nv21[(x + 200) * width + 480 + size - 1 - y] = 0
        }
        assertEquals(message, scanQr(
            PlanarYUVLuminanceSource(nv21, width, height, 0, 0, width, height, false)
        ))
    }
}
