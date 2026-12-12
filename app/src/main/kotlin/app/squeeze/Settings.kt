package app.squeeze

import kotlin.math.pow
import kotlin.math.roundToInt

enum class Quality(val label: String, val description: String, val videoScale: Double, val photoQuality: Int) {
    HIGH("High", "Looks like the original. Recommended.", 1.0, 90),
    BALANCED("Balanced", "Smaller files, slight loss in fine detail.", 0.7, 80),
    SMALL("Small", "Smallest files. Softness can be visible.", 0.45, 65)
}

enum class PhotoFormat(val label: String, val extension: String, val mime: String) {
    HEIC("HEIC", "heic", "image/heic"),
    JPEG("JPEG", "jpg", "image/jpeg")
}

/**
 * High is 3.5 Mbps at 1080p30 and 12 Mbps at 4K30. The exponent for size is fitted to those two
 * points; frame rate scales sub-linearly. The result never exceeds the source bitrate.
 */
fun targetBitrate(width: Int, height: Int, fps: Float, quality: Quality, sourceBitrate: Int, hdr: Boolean = false): Int {
    val sizeExponent = kotlin.math.ln(12.0 / 3.5) / kotlin.math.ln(4.0)
    val size = (width.toDouble() * height / (1920.0 * 1080.0)).pow(sizeExponent)
    val rate = (fps.coerceIn(10f, 120f) / 30.0).pow(0.75)
    val target = (3_500_000 * size * rate * quality.videoScale * if (hdr) 1.2 else 1.0).roundToInt()
    return if (sourceBitrate > 0) minOf(target, sourceBitrate) else target
}

fun formatSize(bytes: Long): String = when {
    bytes >= 1_000_000_000 -> "%.2f GB".format(bytes / 1e9)
    bytes >= 1_000_000 -> "%.1f MB".format(bytes / 1e6)
    else -> "%.0f KB".format(bytes / 1e3)
}

fun percentSaved(before: Long, after: Long): Int =
    if (before <= 0) 0 else ((before - after) * 100.0 / before).roundToInt()
