package com.venice.aimassist

import android.graphics.Bitmap

object Detector {

    data class Target(val cx: Int, val cy: Int, val w: Int, val h: Int)

    const val WORK_WIDTH = 360f
    private const val MIN_RUN = 7
    private const val MAX_RUN = 44
    private const val MAX_BAR_H = 7

    fun detect(src: Bitmap): Target? {
        val sw = WORK_WIDTH.toInt()
        val sh = (src.height * sw / src.width.toFloat()).toInt().coerceAtLeast(1)
        val small = Bitmap.createScaledBitmap(src, sw, sh, true)
        val px = IntArray(sw * sh)
        small.getPixels(px, 0, sw, 0, 0, sw, sh)
        small.recycle()

        val y0 = (sh * 0.08f).toInt()
        val y1 = (sh * 0.82f).toInt()
        val cxScreen = sw / 2f
        val cyScreen = sh / 2f

        var best: Target? = null
        var bestScore = Float.MAX_VALUE

        var y = y0
        while (y < y1) {
            var x = 0
            while (x < sw) {
                if (!isHp(px[y * sw + x])) { x++; continue }
                var x2 = x
                while (x2 < sw && isHp(px[y * sw + x2])) x2++
                val run = x2 - x
                if (run in MIN_RUN..MAX_RUN) {
                    val midX = (x + x2) / 2
                    var hgt = 0
                    var yy = y
                    while (yy < y1 && isHp(px[yy * sw + midX])) { hgt++; yy++ }
                    if (hgt in 2..MAX_BAR_H) {
                        val cx = (x + x2) / 2f
                        val headY = (yy + hgt * 2).toFloat()
                        val dx = (cx - cxScreen) / cxScreen
                        val dy = (headY - cyScreen) / cyScreen
                        val score = dx * dx + dy * dy * 1.8f
                        if (score < bestScore) {
                            bestScore = score
                            best = Target(cx.toInt(), headY.toInt(), run, hgt)
                        }
                    }
                }
                x = x2 + 1
            }
            y++
        }
        return best
    }

    private fun isHp(c: Int): Boolean {
        val r = (c shr 16) and 0xFF
        val g = (c shr 8) and 0xFF
        val b = c and 0xFF
        return r > 135 && g < 95 && b < 95 && (r - g) > 55 && (r - b) > 55
    }
}
