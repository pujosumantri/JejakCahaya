package com.pujosumantri.jejakcahaya

import android.graphics.Bitmap
import android.graphics.Matrix
import androidx.camera.core.ImageProxy
import java.nio.ByteBuffer

/**
 * Menumpuk banyak frame kamera menjadi satu foto.
 * - TRAIL   : ambil piksel paling terang (lighten) -> lampu bergerak jadi garis.
 * - AVERAGE : rata-rata semua frame -> air/awan jadi halus, noise berkurang.
 * Hanya dipakai dari satu thread (executor analisis).
 */
class Stacker {

    enum class Mode { TRAIL, AVERAGE }

    var mode = Mode.TRAIL
        private set
    var frames = 0
        private set
    private var width = 0
    private var height = 0
    private var rotation = 0

    private var maxBuf: ByteArray? = null   // RGBA
    private var sumBuf: IntArray? = null    // RGB
    private var rowBuf = ByteArray(0)

    fun reset(newMode: Mode) {
        mode = newMode
        frames = 0
        width = 0
        height = 0
        maxBuf = null
        sumBuf = null
    }

    fun add(image: ImageProxy) {
        val plane = image.planes[0]
        val buf = plane.buffer
        val rowStride = plane.rowStride
        val w = image.width
        val h = image.height

        if (frames == 0) {
            width = w
            height = h
            rotation = image.imageInfo.rotationDegrees
            if (mode == Mode.TRAIL) {
                val b = ByteArray(w * h * 4)
                var i = 3
                while (i < b.size) { b[i] = -1; i += 4 }
                maxBuf = b
            } else {
                sumBuf = IntArray(w * h * 3)
            }
        } else if (w != width || h != height) {
            return
        }

        val rowBytes = w * 4
        if (rowBuf.size < rowBytes) rowBuf = ByteArray(rowBytes)
        val row = rowBuf

        if (mode == Mode.TRAIL) {
            val acc = maxBuf!!
            for (y in 0 until h) {
                buf.position(y * rowStride)
                buf.get(row, 0, rowBytes)
                var o = y * rowBytes
                var i = 0
                while (i < rowBytes) {
                    val r = row[i]; val g = row[i + 1]; val bl = row[i + 2]
                    if ((r.toInt() and 0xFF) > (acc[o].toInt() and 0xFF)) acc[o] = r
                    if ((g.toInt() and 0xFF) > (acc[o + 1].toInt() and 0xFF)) acc[o + 1] = g
                    if ((bl.toInt() and 0xFF) > (acc[o + 2].toInt() and 0xFF)) acc[o + 2] = bl
                    i += 4; o += 4
                }
            }
        } else {
            val s = sumBuf!!
            for (y in 0 until h) {
                buf.position(y * rowStride)
                buf.get(row, 0, rowBytes)
                var p = y * w * 3
                var i = 0
                while (i < rowBytes) {
                    s[p] += row[i].toInt() and 0xFF
                    s[p + 1] += row[i + 1].toInt() and 0xFF
                    s[p + 2] += row[i + 2].toInt() and 0xFF
                    i += 4; p += 3
                }
            }
        }
        frames++
    }

    /** Hasil saat ini sebagai Bitmap; scaleDiv > 1 untuk pratinjau kecil. */
    fun toBitmap(scaleDiv: Int = 1): Bitmap? {
        if (frames == 0) return null
        val bytes: ByteArray = if (mode == Mode.TRAIL) {
            maxBuf!!
        } else {
            val s = sumBuf!!
            val out = ByteArray(width * height * 4)
            val n = frames
            var p = 0
            var o = 0
            while (o < out.size) {
                out[o] = (s[p] / n).toByte()
                out[o + 1] = (s[p + 1] / n).toByte()
                out[o + 2] = (s[p + 2] / n).toByte()
                out[o + 3] = -1
                o += 4; p += 3
            }
            out
        }
        var bmp = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        bmp.copyPixelsFromBuffer(ByteBuffer.wrap(bytes))
        if (scaleDiv > 1) {
            val small = Bitmap.createScaledBitmap(bmp, width / scaleDiv, height / scaleDiv, true)
            if (small !== bmp) bmp.recycle()
            bmp = small
        }
        if (rotation != 0) {
            val m = Matrix().apply { postRotate(rotation.toFloat()) }
            val rotated = Bitmap.createBitmap(bmp, 0, 0, bmp.width, bmp.height, m, true)
            if (rotated !== bmp) bmp.recycle()
            bmp = rotated
        }
        return bmp
    }
}
