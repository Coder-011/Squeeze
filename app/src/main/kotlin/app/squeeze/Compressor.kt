package app.squeeze

import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.graphics.ColorSpace
import android.graphics.ImageDecoder
import android.media.ExifInterface
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMetadataRetriever
import android.media.MediaScannerConnection
import android.net.Uri
import android.os.StatFs
import android.provider.MediaStore
import androidx.heifwriter.HeifWriter
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.transformer.Composition
import androidx.media3.transformer.DefaultEncoderFactory
import androidx.media3.transformer.EditedMediaItem
import androidx.media3.transformer.EditedMediaItemSequence
import androidx.media3.transformer.EncoderSelector
import androidx.media3.transformer.EncoderUtil
import androidx.media3.transformer.ExportException
import androidx.media3.transformer.ExportResult
import androidx.media3.transformer.ProgressHolder
import androidx.media3.transformer.Transformer
import androidx.media3.transformer.VideoEncoderSettings
import com.google.common.collect.ImmutableList
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.RandomAccessFile
import kotlin.math.abs
import kotlin.coroutines.coroutineContext
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext

data class Outcome(
    val status: Status,
    val message: String,
    val output: Uri? = null,
    val outputSize: Long = 0,
    val safeToDelete: Boolean = false
)

/** Encodes into a private temporary file, checks it, and only then saves it to the Squeeze album. */
suspend fun Context.compress(item: Item, progress: (Float) -> Unit): Outcome {
    val source = item.source!!
    if (StatFs(cacheDir.path).availableBytes < source.size * 2 + 200_000_000) {
        return Outcome(Status.FAILED, "Not enough free storage. Original untouched.")
    }
    val extension = if (source.isVideo) "mp4" else item.format.extension
    val temp = File(cacheDir, "work-${item.id}.$extension")
    try {
        temp.delete()
        var note = ""
        var format = item.format
        var photoProblem: String? = null
        if (source.isVideo) {
            val info = source.video!!
            val bitrate = targetBitrate(info.width, info.height, info.fps, item.quality, info.videoBitrate, info.hdr != null && !item.toSdr)
            val input = originalUri(source.uri)
            suspend fun attempt(mime: String, bFrames: Boolean) {
                temp.delete()
                progress(0f)
                transcode(input, temp, mime, bitrate, bFrames, item.toSdr, info.hasAudio, progress)
            }
            try {
                try {
                    attempt(MimeTypes.VIDEO_H265, true)
                } catch (e: ExportException) {
                    attempt(MimeTypes.VIDEO_H265, false) // Some encoders refuse B-frames.
                }
            } catch (e: ExportException) {
                // H.264 cannot carry HDR, so there is no fallback for HDR videos.
                if (info.hdr != null && !item.toSdr) throw e
                attempt(MimeTypes.VIDEO_H264, false)
                note = "HEVC failed on this video, so H.264 was used. "
            }
            withContext(Dispatchers.IO) {
                keepRecordingTime(input, temp, source.dateTaken)
                RandomAccessFile(temp, "rw").use { Mp4Time.addMark(it.channel) }
            }
        } else {
            val result = withContext(Dispatchers.IO) {
                encodeVerifiedPhoto(source, item.format, item.quality.photoQuality, temp, progress)
            }
            format = result.first
            photoProblem = result.second
            if (format != item.format) note = "Saved as JPEG because HEIC could not be produced reliably. "
        }
        coroutineContext.ensureActive()

        val problem = withContext(Dispatchers.IO) {
            if (source.isVideo) checkVideo(source.video!!, temp, item.toSdr) else photoProblem
        }
        if (problem != null) return Outcome(Status.FAILED, "Quality check failed: $problem. Original kept.")
        val after = temp.length()
        if (after >= source.size) {
            return Outcome(Status.KEPT, "${note}The result was not smaller. Original kept.", outputSize = after)
        }
        if (source.video?.hdr != null) {
            note += (if (item.toSdr) "Converted to SDR. " else "HDR kept. ") + "Original not deleted. "
        }
        val saved = withContext(Dispatchers.IO) { publish(source, format, temp) }
        val lostLocation = withContext(Dispatchers.IO) { locationLost(source, temp) }
        val warning = if (lostLocation) "Location could not be preserved; original will be kept. " else ""
        source.keepReason?.takeIf { source.video?.hdr == null }?.let { note += "Original will be kept: $it. " }
        return Outcome(
            Status.DONE, note + warning, saved, after,
            safeToDelete = source.keepReason == null && !lostLocation
        )
    } finally {
        temp.delete()
    }
}

private suspend fun Context.transcode(
    input: Uri, output: File, mime: String, bitrate: Int, bFrames: Boolean, toSdr: Boolean, hasAudio: Boolean, progress: (Float) -> Unit
) =
    coroutineScope {
        val hardwareOnly = EncoderSelector { type ->
            ImmutableList.copyOf(EncoderUtil.getSupportedEncoders(type).filter { it.isHardwareAccelerated })
        }
        val encoders = DefaultEncoderFactory.Builder(this@transcode)
            .setVideoEncoderSelector(hardwareOnly)
            .setRequestedVideoEncoderSettings(
                VideoEncoderSettings.Builder()
                    .setBitrate(bitrate)
                    // Fewer full frames and, where supported, B-frames: better picture for the same size.
                    .setiFrameIntervalSeconds(2f)
                    .apply { if (bFrames) setMaxBFrames(1) }
                    .build()
            )
            .setEnableFallback(false) // Never lets resolution be lowered behind our back.
            .build()
        lateinit var transformer: Transformer
        val poll = launch {
            val holder = ProgressHolder()
            while (isActive) {
                delay(400)
                if (transformer.getProgress(holder) == Transformer.PROGRESS_STATE_AVAILABLE) {
                    progress(holder.progress / 100f)
                }
            }
        }
        try {
            suspendCancellableCoroutine { continuation ->
                transformer = Transformer.Builder(this@transcode)
                    .setVideoMimeType(mime)
                    .setEncoderFactory(encoders)
                    .addListener(object : Transformer.Listener {
                        override fun onCompleted(composition: Composition, exportResult: ExportResult) {
                            continuation.resume(Unit)
                        }

                        override fun onError(
                            composition: Composition, exportResult: ExportResult, exportException: ExportException
                        ) {
                            continuation.resumeWithException(exportException)
                        }
                    })
                    .build()
                continuation.invokeOnCancellation { transformer.cancel() }
                val media = EditedMediaItem.Builder(MediaItem.fromUri(input)).build()
                if (toSdr) {
                    val sequence = if (hasAudio) EditedMediaItemSequence.withAudioAndVideoFrom(listOf(media))
                    else EditedMediaItemSequence.withVideoFrom(listOf(media))
                    val composition = Composition.Builder(sequence)
                        .setHdrMode(Composition.HDR_MODE_TONE_MAP_HDR_TO_SDR_USING_OPEN_GL)
                        .build()
                    transformer.start(composition, output.path)
                } else {
                    transformer.start(media, output.path)
                }
            }
        } finally {
            poll.cancel()
        }
    }

private val copiedTags = listOf(
    "DateTime", "DateTimeOriginal", "DateTimeDigitized", "OffsetTime", "OffsetTimeOriginal",
    "OffsetTimeDigitized", "SubSecTime", "SubSecTimeOriginal", "SubSecTimeDigitized",
    "GPSLatitude", "GPSLatitudeRef", "GPSLongitude", "GPSLongitudeRef", "GPSAltitude", "GPSAltitudeRef",
    "GPSTimeStamp", "GPSDateStamp", "GPSProcessingMethod", "GPSImgDirection", "GPSImgDirectionRef",
    "Make", "Model", "Software", "Artist", "Copyright", "ImageDescription",
    "ExposureTime", "FNumber", "PhotographicSensitivity", "ISOSpeedRatings", "ApertureValue",
    "ShutterSpeedValue", "ExposureBiasValue", "FocalLength", "FocalLengthIn35mmFilm", "Flash",
    "WhiteBalance", "MeteringMode", "ExposureProgram", "LensMake", "LensModel"
)

private fun Context.readExif(uri: Uri): ExifInterface =
    contentResolver.openInputStream(uri)!!.use { ExifInterface(it) }

private fun copyExif(from: ExifInterface, file: File) {
    val to = ExifInterface(file.path)
    copiedTags.forEach { tag -> from.getAttribute(tag)?.let { to.setAttribute(tag, it) } }
    // Pixels are already upright after decoding, so the stored orientation is "normal".
    to.setAttribute(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL.toString())
    to.setAttribute(ExifInterface.TAG_USER_COMMENT, "app.squeeze.compressed")
    to.saveAttributes()
}

/** HEIC takes a raw EXIF block, so build one inside a throwaway JPEG and cut it out. */
private fun Context.exifBlock(from: ExifInterface): ByteArray? {
    val scratch = File(cacheDir, "exif.jpg")
    try {
        scratch.outputStream().use { Bitmap.createBitmap(1, 1, Bitmap.Config.ARGB_8888).compress(Bitmap.CompressFormat.JPEG, 90, it) }
        copyExif(from, scratch)
        val bytes = scratch.readBytes()
        var at = 2
        while (at + 10 < bytes.size && bytes[at] == 0xFF.toByte()) {
            val length = ((bytes[at + 2].toInt() and 0xFF) shl 8) or (bytes[at + 3].toInt() and 0xFF)
            if (bytes[at + 1] == 0xE1.toByte() && String(bytes, at + 4, 4) == "Exif") {
                return bytes.copyOfRange(at + 4, at + 2 + length)
            }
            at += 2 + length
        }
        return null
    } finally {
        scratch.delete()
    }
}

private const val LARGE_PHOTO = 40_000_000L

private fun Context.decode(source: ImageDecoder.Source, srgb: Boolean): Bitmap =
    ImageDecoder.decodeBitmap(source) { decoder, _, _ ->
        decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
        if (srgb) decoder.setTargetColorSpace(ColorSpace.get(ColorSpace.Named.SRGB))
    }

/** A reduced copy for comparison, with the true upright size of the full picture. */
private fun preview(source: ImageDecoder.Source): Pair<Bitmap, Pair<Int, Int>> {
    var full = 0 to 0
    val bitmap = ImageDecoder.decodeBitmap(source) { decoder, info, _ ->
        full = info.size.width to info.size.height
        val scale = minOf(1f, 960f / maxOf(info.size.width, info.size.height))
        decoder.setTargetSize(
            maxOf(1, (info.size.width * scale).toInt()), maxOf(1, (info.size.height * scale).toInt())
        )
        decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
        decoder.setTargetColorSpace(ColorSpace.get(ColorSpace.Named.SRGB))
    }
    return bitmap to full
}

private fun Context.checkPhoto(source: Source, out: File): String? = try {
    val (before, size) = preview(ImageDecoder.createSource(contentResolver, originalUri(source.uri)))
    val (after, outputSize) = preview(ImageDecoder.createSource(out))
    fun Bitmap.pixels() = IntArray(width * height).also { getPixels(it, 0, width, 0, 0, width, height) }
    when {
        size != outputSize -> "resolution differs"
        !picturesMatch(before.pixels(), after.pixels(), before.width, before.height) ->
            "the picture does not match the original"
        else -> null
    }
} catch (e: Exception) {
    "the new file does not open"
} catch (e: OutOfMemoryError) {
    "not enough memory to open the new file"
}

/**
 * Tries HEIC first and accepts a result only after it has been compared with the original.
 * If no HEIC passes, the photo is written as JPEG, which handles any size.
 */
private suspend fun Context.encodeVerifiedPhoto(
    source: Source, wanted: PhotoFormat, quality: Int, out: File, progress: (Float) -> Unit
): Pair<PhotoFormat, String?> {
    val context = coroutineContext
    val input = originalUri(source.uri)
    val exif = readExif(input)
    var problem: String? = null
    if (wanted == PhotoFormat.HEIC) {
        val bitmap = decode(ImageDecoder.createSource(contentResolver, input), srgb = true)
        try {
            if (bitmap.hasAlpha() && hasTransparency(bitmap)) return wanted to "transparency would be lost"
            val block = exifBlock(exif)
            val large = bitmap.width.toLong() * bitmap.height > LARGE_PHOTO
            val attempts = buildList<() -> Unit> {
                if (!large) add { encodeHeifWriter(bitmap, out, quality, block) }
                for (fullRange in listOf(true, false)) add {
                    encodeTiledHeic(bitmap, out, quality, fullRange, block, { context.ensureActive() }, progress)
                }
            }
            for (attempt in attempts) {
                context.ensureActive()
                out.delete()
                progress(0f)
                problem = try {
                    attempt()
                    checkPhoto(source, out)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    e.message ?: "HEIC encoding failed"
                } catch (e: OutOfMemoryError) {
                    "not enough memory"
                }
                if (problem == null) return PhotoFormat.HEIC to null
            }
        } finally {
            bitmap.recycle()
        }
    }
    context.ensureActive()
    out.delete()
    progress(0f)
    // JPEG keeps the original colour profile.
    val bitmap = decode(ImageDecoder.createSource(contentResolver, input), srgb = false)
    try {
        if (bitmap.hasAlpha() && hasTransparency(bitmap)) return PhotoFormat.JPEG to "transparency would be lost"
        out.outputStream().use { check(bitmap.compress(Bitmap.CompressFormat.JPEG, quality, it)) }
    } finally {
        bitmap.recycle()
    }
    copyExif(exif, out)
    return PhotoFormat.JPEG to checkPhoto(source, out)
}

private fun encodeHeifWriter(bitmap: Bitmap, out: File, quality: Int, exif: ByteArray?) {
    HeifWriter.Builder(out.path, bitmap.width, bitmap.height, HeifWriter.INPUT_MODE_BITMAP)
        .setQuality(quality).setMaxImages(1).build().use { writer ->
            writer.start()
            writer.addBitmap(bitmap)
            if (exif != null) writer.addExifData(0, exif, 0, exif.size)
            writer.stop(45_000)
        }
}

private fun hasTransparency(bitmap: Bitmap): Boolean {
    val row = IntArray(bitmap.width)
    for (y in 0 until bitmap.height) {
        bitmap.getPixels(row, 0, bitmap.width, 0, y, bitmap.width, 1)
        if (row.any { it ushr 24 != 0xFF }) return true
    }
    return false
}

private fun transferOf(extractor: MediaExtractor, retriever: MediaMetadataRetriever): Int =
    (0 until extractor.trackCount).map { extractor.getTrackFormat(it) }
        .firstOrNull { it.containsKey(MediaFormat.KEY_COLOR_TRANSFER) }?.getInteger(MediaFormat.KEY_COLOR_TRANSFER)
        ?: retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_COLOR_TRANSFER)?.toIntOrNull() ?: 0

private fun checkVideo(before: VideoInfo, out: File, toSdr: Boolean): String? {
    val retriever = MediaMetadataRetriever()
    val extractor = MediaExtractor()
    return try {
        retriever.setDataSource(out.path)
        extractor.setDataSource(out.path)
        fun meta(key: Int) = retriever.extractMetadata(key)?.toLongOrNull() ?: 0
        val duration = meta(MediaMetadataRetriever.METADATA_KEY_DURATION)
        val rotation = meta(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION)
        var width = meta(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH).toInt()
        var height = meta(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT).toInt()
        if (rotation == 90L || rotation == 270L) width = height.also { height = width }
        val frames = meta(MediaMetadataRetriever.METADATA_KEY_VIDEO_FRAME_COUNT)
        val hasAudio = (0 until extractor.trackCount).any {
            extractor.getTrackFormat(it).getString(MediaFormat.KEY_MIME)!!.startsWith("audio/")
        }
        val last = (duration - 300).coerceAtLeast(0) * 1000
        when {
            before.hdr != null && !toSdr && transferOf(extractor, retriever) != before.transfer ->
                "HDR could not be kept on this phone"
            toSdr && transferOf(extractor, retriever).let {
                it == MediaFormat.COLOR_TRANSFER_ST2084 || it == MediaFormat.COLOR_TRANSFER_HLG
            } -> "conversion to SDR did not happen"
            abs(duration - before.durationMs) > 500 -> "length differs"
            width != before.width || height != before.height -> "resolution differs"
            before.frames > 0 && abs(frames - before.frames) > maxOf(2, before.frames / 50) -> "frame count differs"
            before.hasAudio && !hasAudio -> "sound is missing"
            retriever.getFrameAtTime(0) == null -> "first frame does not decode"
            retriever.getFrameAtTime(last, MediaMetadataRetriever.OPTION_CLOSEST) == null -> "last frame does not decode"
            else -> null
        }
    } catch (e: Exception) {
        "it does not open"
    } finally {
        retriever.release()
        extractor.release()
    }
}

private fun Context.locationLost(source: Source, out: File): Boolean = runCatching {
    if (source.isVideo) {
        if (source.video!!.location == null) return false
        val retriever = MediaMetadataRetriever()
        try {
            retriever.setDataSource(out.path)
            retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_LOCATION) == null
        } finally {
            retriever.release()
        }
    } else {
        val before = FloatArray(2)
        if (!readExif(originalUri(source.uri)).getLatLong(before)) return false
        val after = FloatArray(2)
        !ExifInterface(out.path).getLatLong(after) ||
            abs(before[0] - after[0]) > 0.001f || abs(before[1] - after[1]) > 0.001f
    }
}.getOrDefault(true)

/** Copies the recording time into the new MP4, which is where galleries read it from. */
private fun Context.keepRecordingTime(input: Uri, output: File, fallbackMs: Long?) {
    val original = runCatching {
        contentResolver.openFileDescriptor(input, "r")!!.use { descriptor ->
            FileInputStream(descriptor.fileDescriptor).use { Mp4Time.read(it.channel) }
        }
    }.getOrNull()
    val time = original ?: fallbackMs?.let { Mp4Time.fromUnixMillis(it) } ?: return
    RandomAccessFile(output, "rw").use { Mp4Time.write(it.channel, time) }
}

/** Best effort: galleries that sort by file time then show the copy next to the original. */
private fun Context.keepFileTime(uri: Uri, millis: Long) {
    runCatching {
        val path = contentResolver.query(uri, arrayOf(MediaStore.MediaColumns.DATA), null, null, null)!!.use {
            it.moveToFirst()
            it.getString(0)
        }
        if (File(path).setLastModified(millis)) MediaScannerConnection.scanFile(this, arrayOf(path), null, null)
    }
}

/** Adds a new file to DCIM/Squeeze. Android renames on a clash, so nothing is overwritten. */
private suspend fun Context.publish(source: Source, format: PhotoFormat, file: File): Uri {
    val extension = if (source.isVideo) "mp4" else format.extension
    val values = ContentValues().apply {
        put(MediaStore.MediaColumns.DISPLAY_NAME, "${source.name.substringBeforeLast('.')}_squeezed.$extension")
        put(MediaStore.MediaColumns.MIME_TYPE, if (source.isVideo) "video/mp4" else format.mime)
        put(MediaStore.MediaColumns.RELATIVE_PATH, "DCIM/Squeeze")
        source.dateTaken?.let { put(MediaStore.MediaColumns.DATE_TAKEN, it) }
        put(MediaStore.MediaColumns.IS_PENDING, 1)
    }
    val uri = contentResolver.insert(collectionFor(source.isVideo), values) ?: error("could not create the output file")
    var complete = false
    try {
        contentResolver.openOutputStream(uri)!!.use { out ->
            file.inputStream().use { input ->
                val buffer = ByteArray(1 shl 16)
                while (true) {
                    coroutineContext.ensureActive()
                    val n = input.read(buffer)
                    if (n < 0) break
                    out.write(buffer, 0, n)
                }
            }
        }
        contentResolver.update(uri, ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }, null, null)
        val written = contentResolver.openFileDescriptor(uri, "r")!!.use { it.statSize }
        check(written == file.length()) { "the saved file is incomplete" }
        complete = true
        source.dateTaken?.let { keepFileTime(uri, it) }
        return uri
    } finally {
        if (!complete) contentResolver.delete(uri, null, null)
    }
}
