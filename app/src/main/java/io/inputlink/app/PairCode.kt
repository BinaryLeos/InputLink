package io.inputlink.app

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import android.net.ConnectivityManager
import com.google.zxing.BarcodeFormat
import com.google.zxing.EncodeHintType
import com.google.zxing.qrcode.QRCodeWriter
import java.net.Inet4Address

internal object PairCode {
    private const val PREFIX = "inputlink://pair/1/"

    fun create(context: Context): String? {
        if (Link.number == 0 || Link.id.isBlank()) return null
        val cm = context.getSystemService(ConnectivityManager::class.java) ?: return null
        val addresses = cm.getLinkProperties(cm.activeNetwork)?.linkAddresses ?: return null
        val host = addresses.map { it.address }.firstOrNull {
            it is Inet4Address && !it.isLoopbackAddress && LanWire.isLocal(it)
        }?.hostAddress ?: return null
        return PREFIX + host + "/" + Link.number + "/" + Link.id
    }

    fun parse(input: String): Peer? = runCatching {
        require(input.length < 192 && input.startsWith(PREFIX))
        val parts = input.substring(PREFIX.length).split('/')
        require(parts.size == 3 && LanWire.idPattern.matches(parts[2]))
        val host = LanWire.endpoint(parts[0])
        require(host is Inet4Address && !host.isLoopbackAddress)
        val port = parts[1].toInt()
        require(port in 1..65535)
        Peer(parts[2], "扫码设备", parts[0], port)
    }.getOrNull()

    fun render(value: String): Bitmap {
        val bits = QRCodeWriter().encode(value, BarcodeFormat.QR_CODE, 480, 480,
            mapOf(EncodeHintType.MARGIN to 4))
        val colors = IntArray(bits.width * bits.height) {
            if (bits[it % bits.width, it / bits.width]) 0xff122135.toInt() else Color.WHITE
        }
        return Bitmap.createBitmap(colors, bits.width, bits.height, Bitmap.Config.ARGB_8888)
    }
}
