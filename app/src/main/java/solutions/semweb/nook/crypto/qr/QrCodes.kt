package solutions.semweb.nook.crypto.qr

import com.google.zxing.Binarizer
import com.google.zxing.BinaryBitmap
import com.google.zxing.DecodeHintType
import com.google.zxing.PlanarYUVLuminanceSource
import com.google.zxing.ReaderException
import com.google.zxing.common.GlobalHistogramBinarizer
import com.google.zxing.common.HybridBinarizer
import com.google.zxing.qrcode.QRCodeReader
import com.google.zxing.qrcode.decoder.ErrorCorrectionLevel
import com.google.zxing.qrcode.encoder.Encoder

/** Writes and reads QR codes. The only place of NooK that knows the library ZXing. */
object QrCodes {

    private const val MARGIN = 4            // white modules around: the standard wants them

    /** The points of the code, row by row: true is black. The margin is included. */
    fun write(text: String): Array<BooleanArray> {
        val matrix = Encoder.encode(text, ErrorCorrectionLevel.M).matrix
        val size = matrix.width + 2 * MARGIN
        return Array(size) { y ->
            BooleanArray(size) { x ->
                val mx = x - MARGIN
                val my = y - MARGIN
                mx in 0 until matrix.width && my in 0 until matrix.height && matrix.get(mx, my).toInt() == 1
            }
        }
    }

    /** @param light brightness of the points, as it comes from the camera. null if there is no readable code. */
    fun read(light: ByteArray, rowLength: Int, width: Int, height: Int): String? {
        val source = PlanarYUVLuminanceSource(light, rowLength, height, 0, 0, width, height, false)
        read(HybridBinarizer(source))?.let { return it }

        // In the dark the picture is full of noise: four points together have less of it
        val small = PlanarYUVLuminanceSource(half(light, rowLength, width, height), width / 2, height / 2, 0, 0, width / 2, height / 2, false)
        return read(HybridBinarizer(small)) ?: read(GlobalHistogramBinarizer(small))
    }

    private fun half(light: ByteArray, rowLength: Int, width: Int, height: Int): ByteArray {
        val result = ByteArray((width / 2) * (height / 2))
        var to = 0
        for (y in 0 until height / 2) {
            var from = 2 * y * rowLength
            for (x in 0 until width / 2) {
                val sum = (light[from].toInt() and 0xFF) + (light[from + 1].toInt() and 0xFF) +
                        (light[from + rowLength].toInt() and 0xFF) + (light[from + rowLength + 1].toInt() and 0xFF)
                result[to++] = (sum / 4).toByte()
                from += 2
            }
        }
        return result
    }

    private fun read(binarizer: Binarizer): String? = try {
        QRCodeReader().decode(BinaryBitmap(binarizer), mapOf(DecodeHintType.TRY_HARDER to true)).text
    } catch (e: ReaderException) {
        null                                // the normal case: no code in this picture
    } catch (e: IndexOutOfBoundsException) {
        null                                // damaged picture
    } catch (e: IllegalArgumentException) {
        null
    }
}
