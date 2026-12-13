package app.squeeze

/**
 * Compares two same-sized ARGB pictures block by block. Catches broken or black tiles, colour
 * shifts, washed-out contrast and wrong rotation. It does not judge fine sharpness.
 */
fun picturesMatch(a: IntArray, b: IntArray, width: Int, height: Int, block: Int = 24): Boolean {
    var total = 0.0
    var count = 0
    for (top in 0 until height step block) for (left in 0 until width step block) {
        val sum = IntArray(3)
        var n = 0
        for (y in top until minOf(top + block, height)) for (x in left until minOf(left + block, width)) {
            val p = a[y * width + x]
            val q = b[y * width + x]
            sum[0] += (p shr 16 and 255) - (q shr 16 and 255)
            sum[1] += (p shr 8 and 255) - (q shr 8 and 255)
            sum[2] += (p and 255) - (q and 255)
            n++
        }
        for (difference in sum) {
            val mean = kotlin.math.abs(difference.toDouble() / n)
            if (mean > 12) return false
            total += mean
            count++
        }
    }
    return count > 0 && total / count <= 3.5
}

/** BT.601 RGB to YUV, packed as 0xYYUUVV. */
fun toYuv(argb: Int, fullRange: Boolean): Int {
    val r = argb shr 16 and 255
    val g = argb shr 8 and 255
    val b = argb and 255
    var y = (77 * r + 150 * g + 29 * b + 128) shr 8
    var u = ((-43 * r - 85 * g + 128 * b + 128) shr 8) + 128
    var v = ((128 * r - 107 * g - 21 * b + 128) shr 8) + 128
    if (!fullRange) {
        y = 16 + (y * 219 + 127) / 255
        u = 128 + (u - 128) * 224 / 255
        v = 128 + (v - 128) * 224 / 255
    }
    return (y.coerceIn(0, 255) shl 16) or (u.coerceIn(0, 255) shl 8) or v.coerceIn(0, 255)
}
