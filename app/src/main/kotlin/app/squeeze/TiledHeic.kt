package app.squeeze

import android.graphics.Bitmap
import android.media.Image
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaCodecInfo.CodecCapabilities
import android.media.MediaCodecInfo.EncoderCapabilities
import android.media.MediaCodecList
import android.media.MediaFormat
import android.media.MediaMuxer
import java.io.File
import java.nio.ByteBuffer

private const val TILE = 512
private const val HEVC = MediaFormat.MIMETYPE_VIDEO_HEVC

/** MediaMuxer's marker for metadata samples; HeifWriter writes EXIF the same way. */
private const val METADATA_FLAG = 16

/**
 * Writes a very large HEIC one 512 px tile at a time, so the whole picture is never uploaded to
 * the graphics chip.
 */
fun encodeTiledHeic(
    bitmap: Bitmap, out: File, quality: Int, fullRange: Boolean, exif: ByteArray?,
    keepGoing: () -> Unit, progress: (Float) -> Unit
) {
    val columns = (bitmap.width + TILE - 1) / TILE
    val rows = (bitmap.height + TILE - 1) / TILE
    val tiles = columns * rows

    val candidates = MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos.filter { info ->
        info.isEncoder && info.isHardwareAccelerated && info.supportedTypes.any { it.equals(HEVC, true) } &&
            info.getCapabilitiesForType(HEVC).videoCapabilities!!.isSizeSupported(TILE, TILE)
    }
    fun MediaCodecInfo.constantQuality() =
        getCapabilitiesForType(HEVC).encoderCapabilities!!.isBitrateModeSupported(EncoderCapabilities.BITRATE_MODE_CQ)
    val chosen = candidates.firstOrNull { it.constantQuality() } ?: candidates.firstOrNull()
        ?: error("no hardware HEVC encoder for photo tiles")

    val format = MediaFormat.createVideoFormat(HEVC, TILE, TILE).apply {
        setInteger(MediaFormat.KEY_COLOR_FORMAT, CodecCapabilities.COLOR_FormatYUV420Flexible)
        setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 0) // Every tile stands alone.
        setInteger(MediaFormat.KEY_FRAME_RATE, 30)
        setInteger(MediaFormat.KEY_COLOR_STANDARD, MediaFormat.COLOR_STANDARD_BT601_NTSC)
        setInteger(
            MediaFormat.KEY_COLOR_RANGE,
            if (fullRange) MediaFormat.COLOR_RANGE_FULL else MediaFormat.COLOR_RANGE_LIMITED
        )
        setInteger(MediaFormat.KEY_COLOR_TRANSFER, MediaFormat.COLOR_TRANSFER_SDR_VIDEO)
        if (chosen.constantQuality()) {
            val range = chosen.getCapabilitiesForType(HEVC).encoderCapabilities!!.qualityRange
            setInteger(MediaFormat.KEY_BITRATE_MODE, EncoderCapabilities.BITRATE_MODE_CQ)
            setInteger(MediaFormat.KEY_QUALITY, range.lower + (range.upper - range.lower) * quality / 100)
        } else {
            // About 1.6 bits per pixel at quality 90.
            setInteger(MediaFormat.KEY_BIT_RATE, TILE * TILE * 30 / 100 * quality * 16 / 90)
        }
    }

    val codec = MediaCodec.createByCodecName(chosen.name)
    var muxer: MediaMuxer? = null
    try {
        codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        codec.start()
        val info = MediaCodec.BufferInfo()
        val pixels = IntArray(TILE * TILE)
        var queued = 0
        var endQueued = false
        var written = 0
        var track = -1
        var lastProgress = System.currentTimeMillis()
        while (true) {
            keepGoing()
            check(System.currentTimeMillis() - lastProgress < 15_000) { "the photo encoder stopped responding" }
            if (!endQueued) {
                val index = codec.dequeueInputBuffer(5_000)
                if (index >= 0) {
                    if (queued < tiles) {
                        readTile(bitmap, queued % columns * TILE, queued / columns * TILE, pixels)
                        fill(codec.getInputImage(index)!!, pixels, fullRange)
                        codec.queueInputBuffer(index, 0, TILE * TILE * 3 / 2, queued * 33_333L, 0)
                        queued++
                        progress(queued.toFloat() / tiles)
                    } else {
                        codec.queueInputBuffer(index, 0, 0, queued * 33_333L, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                        endQueued = true
                    }
                    lastProgress = System.currentTimeMillis()
                }
            }
            val index = codec.dequeueOutputBuffer(info, 5_000)
            if (index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                val image = codec.outputFormat.apply {
                    setString(MediaFormat.KEY_MIME, MediaFormat.MIMETYPE_IMAGE_ANDROID_HEIC)
                    setInteger(MediaFormat.KEY_WIDTH, bitmap.width)
                    setInteger(MediaFormat.KEY_HEIGHT, bitmap.height)
                    setInteger(MediaFormat.KEY_TILE_WIDTH, TILE)
                    setInteger(MediaFormat.KEY_TILE_HEIGHT, TILE)
                    setInteger(MediaFormat.KEY_GRID_COLUMNS, columns)
                    setInteger(MediaFormat.KEY_GRID_ROWS, rows)
                    setInteger(MediaFormat.KEY_IS_DEFAULT, 1)
                }
                muxer = MediaMuxer(out.path, MediaMuxer.OutputFormat.MUXER_OUTPUT_HEIF).also {
                    track = it.addTrack(image)
                    it.start()
                    if (exif != null) {
                        val note = MediaCodec.BufferInfo().apply { set(0, exif.size, 0, METADATA_FLAG) }
                        it.writeSampleData(track, ByteBuffer.wrap(exif), note)
                    }
                }
            } else if (index >= 0) {
                if (info.size > 0 && info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG == 0) {
                    muxer!!.writeSampleData(track, codec.getOutputBuffer(index)!!, info)
                    written++
                    lastProgress = System.currentTimeMillis()
                }
                codec.releaseOutputBuffer(index, false)
                if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) break
            }
        }
        check(written == tiles) { "only $written of $tiles tiles were encoded" }
        muxer!!.stop()
    } finally {
        runCatching { muxer?.release() }
        runCatching { codec.stop() }
        codec.release()
    }
}

/** Reads one tile, repeating the edge pixels where the picture ends part way through. */
private fun readTile(bitmap: Bitmap, left: Int, top: Int, into: IntArray) {
    val width = minOf(TILE, bitmap.width - left)
    val height = minOf(TILE, bitmap.height - top)
    bitmap.getPixels(into, 0, TILE, left, top, width, height)
    for (y in 0 until height) for (x in width until TILE) into[y * TILE + x] = into[y * TILE + width - 1]
    for (y in height until TILE) into.copyInto(into, y * TILE, (height - 1) * TILE, height * TILE)
}

private fun fill(image: Image, pixels: IntArray, fullRange: Boolean) {
    val (luma, blue, red) = image.planes
    for (y in 0 until TILE step 2) for (x in 0 until TILE step 2) {
        var u = 0
        var v = 0
        for (dy in 0..1) for (dx in 0..1) {
            val yuv = toYuv(pixels[(y + dy) * TILE + x + dx], fullRange)
            luma.buffer.put((y + dy) * luma.rowStride + (x + dx) * luma.pixelStride, (yuv shr 16).toByte())
            u += yuv shr 8 and 255
            v += yuv and 255
        }
        blue.buffer.put(y / 2 * blue.rowStride + x / 2 * blue.pixelStride, ((u + 2) / 4).toByte())
        red.buffer.put(y / 2 * red.rowStride + x / 2 * red.pixelStride, ((v + 2) / 4).toByte())
    }
}
