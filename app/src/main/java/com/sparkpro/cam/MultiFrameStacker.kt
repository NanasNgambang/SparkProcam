package com.sparkpro.cam

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.Matrix
import java.io.ByteArrayOutputStream

/**
 * Lightweight pure-Kotlin multi-frame burst averager (4x frames)
 * to suppress chroma/luma noise and preserve crisp detail without root.
 */
object MultiFrameStacker {

    fun stackJpegFrames(frames: List<ByteArray>, rotationDegrees: Int): ByteArray? {
        if (frames.isEmpty()) return null
        if (frames.size == 1) return frames[0]

        val baseOpts = BitmapFactory.Options().apply {
            inPreferredConfig = Bitmap.Config.ARGB_8888
        }
        val firstBmp = BitmapFactory.decodeByteArray(frames[0], 0, frames[0].size, baseOpts)
            ?: return frames[0]

        val w = firstBmp.width
        val h = firstBmp.height
        val totalPixels = w * h

        val sumR = IntArray(totalPixels)
        val sumG = IntArray(totalPixels)
        val sumB = IntArray(totalPixels)
        val rowBuf = IntArray(w)

        var usedCount = 0

        fun accumulate(bmp: Bitmap) {
            for (y in 0 until h) {
                bmp.getPixels(rowBuf, 0, w, 0, y, w, 1)
                val rowOff = y * w
                for (x in 0 until w) {
                    val p = rowBuf[x]
                    sumR[rowOff + x] += (p shr 16) and 0xFF
                    sumG[rowOff + x] += (p shr 8) and 0xFF
                    sumB[rowOff + x] += p and 0xFF
                }
            }
            usedCount++
        }

        accumulate(firstBmp)
        firstBmp.recycle()

        for (i in 1 until frames.size) {
            val bmp = BitmapFactory.decodeByteArray(frames[i], 0, frames[i].size, baseOpts) ?: continue
            if (bmp.width == w && bmp.height == h) {
                accumulate(bmp)
            }
            bmp.recycle()
        }

        if (usedCount == 0) return frames[0]

        val outBmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        for (y in 0 until h) {
            val rowOff = y * w
            for (x in 0 until w) {
                val idx = rowOff + x
                val r = (sumR[idx] / usedCount).coerceIn(0, 255)
                val g = (sumG[idx] / usedCount).coerceIn(0, 255)
                val b = (sumB[idx] / usedCount).coerceIn(0, 255)
                rowBuf[x] = Color.rgb(r, g, b)
            }
            outBmp.setPixels(rowBuf, 0, w, 0, y, w, 1)
        }

        val finalBmp = if (rotationDegrees != 0) {
            val m = Matrix().apply { postRotate(rotationDegrees.toFloat()) }
            val rotated = Bitmap.createBitmap(outBmp, 0, 0, w, h, m, true)
            if (rotated != outBmp) outBmp.recycle()
            rotated
        } else {
            outBmp
        }

        val baos = ByteArrayOutputStream()
        finalBmp.compress(Bitmap.CompressFormat.JPEG, 98, baos)
        finalBmp.recycle()
        return baos.toByteArray()
    }
}
