package fr.neezer.mobile.feature.remote

import com.google.zxing.BarcodeFormat
import com.google.zxing.EncodeHintType
import com.google.zxing.PlanarYUVLuminanceSource
import com.google.zxing.qrcode.QRCodeWriter
import com.google.zxing.qrcode.decoder.ErrorCorrectionLevel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** A camera frame (its grey plane, rows wider than the picture) and what is read in it. */
class QrReadTest {
    private val width = 1280
    private val height = 720
    private val stride = 1344
    private val link = "https://neezer.example/ecran/ABC234"

    /** [turn]: quarter turns, as a phone held upright films. */
    private fun frame(turn: Int = 0): PlanarYUVLuminanceSource {
        val side = 260
        val code = QRCodeWriter().encode(
            link,
            BarcodeFormat.QR_CODE,
            side,
            side,
            mapOf(EncodeHintType.ERROR_CORRECTION to ErrorCorrectionLevel.M),
        )
        // A dim room with some grain, and the television's white square in it.
        val grey = ByteArray(stride * height) { (60 + it * 31 % 23).toByte() }
        for (y in 0 until side) {
            for (x in 0 until side) {
                val (cx, cy) = when (turn) {
                    1 -> y to side - 1 - x
                    2 -> side - 1 - x to side - 1 - y
                    else -> x to y
                }
                val grain = (x * 7 + y * 13) % 19
                grey[(200 + y) * stride + 700 + x] = ((if (code.get(cx, cy)) 45 else 205) + grain).toByte()
            }
        }
        return PlanarYUVLuminanceSource(grey, stride, height, 0, 0, width, height, false)
    }

    @Test
    fun the_code_is_read_whichever_way_the_phone_is_held() {
        for (turn in 0..2) assertEquals("turn $turn", link, readQr(frame(turn)))
    }

    @Test
    fun a_frame_without_one_says_nothing() {
        val grey = ByteArray(stride * height) { (it * 31 % 255).toByte() }
        assertNull(readQr(PlanarYUVLuminanceSource(grey, stride, height, 0, 0, width, height, false)))
    }
}
