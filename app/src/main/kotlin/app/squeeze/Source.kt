package app.squeeze

import android.Manifest.permission.ACCESS_MEDIA_LOCATION
import android.content.ContentUris
import android.content.Context
import android.content.pm.PackageManager.PERMISSION_GRANTED
import android.graphics.ImageDecoder
import android.media.ExifInterface
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Build
import android.provider.DocumentsContract
import android.provider.MediaStore
import android.provider.OpenableColumns
import java.io.FileInputStream
import java.security.MessageDigest
import kotlin.math.abs

data class VideoInfo(
    val width: Int, val height: Int, val durationMs: Long, val fps: Float,
    val videoBitrate: Int, val frames: Int, val hasAudio: Boolean, val location: String?,
    /** "HDR10", "HLG" or "Dolby Vision"; null for normal video. */
    val hdr: String?, val transfer: Int
) {
    /** Only HDR10 and HLG can be written back as HDR. */
    val canKeepHdr get() = transfer == MediaFormat.COLOR_TRANSFER_ST2084 || transfer == MediaFormat.COLOR_TRANSFER_HLG
}

data class Source(
    /** The verified MediaStore item when there is one, otherwise the picked link. */
    val uri: Uri,
    val name: String,
    val size: Long,
    val isVideo: Boolean,
    val dateTaken: Long?,
    val video: VideoInfo?,
    /** Set when compressing would lose a feature: the file is left untouched. */
    val skipReason: String?,
    /** Set when the original must never be deleted. */
    val keepReason: String?,
    /** Set when this file came from Squeeze, or was compressed by it before. */
    val already: String? = null
)

fun Context.collectionFor(video: Boolean): Uri =
    if (video) MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
    else MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)

/** The link that includes location data, falling back to the plain one. */
fun Context.originalUri(uri: Uri): Uri =
    if (uri.authority == MediaStore.AUTHORITY && checkSelfPermission(ACCESS_MEDIA_LOCATION) == PERMISSION_GRANTED)
        runCatching {
            val original = MediaStore.setRequireOriginal(uri)
            contentResolver.openInputStream(original)!!.close()
            original
        }.getOrDefault(uri)
    else uri

fun Context.sizeOf(uri: Uri): Long? = runCatching {
    contentResolver.query(uri, arrayOf(OpenableColumns.SIZE), null, null, null)!!.use {
        if (it.moveToFirst()) it.getLong(0) else null
    }
}.getOrNull()

private fun Context.sha256(uri: Uri): String? = runCatching {
    contentResolver.openInputStream(uri)!!.use { input ->
        val digest = MessageDigest.getInstance("SHA-256")
        val buffer = ByteArray(1 shl 16)
        while (true) {
            val n = input.read(buffer)
            if (n < 0) break
            digest.update(buffer, 0, n)
        }
        digest.digest().joinToString("") { "%02x".format(it) }
    }
}.getOrNull()

private fun Context.find(video: Boolean, selection: String, args: Array<String>): List<Long> = runCatching {
    contentResolver.query(collectionFor(video), arrayOf(MediaStore.MediaColumns._ID), selection, args, null)!!.use {
        buildList { while (it.moveToNext()) add(it.getLong(0)) }
    }
}.getOrDefault(emptyList())

/** Finds the real MediaStore item behind a picked link. Anything short of certainty returns a reason. */
private fun Context.resolve(picked: Uri, video: Boolean, name: String, size: Long): Pair<Uri?, String?> {
    val pickedHash = sha256(picked) ?: return null to "the picked file could not be read in full"
    val linkId: Long? = runCatching {
        when {
            DocumentsContract.isDocumentUri(this, picked) -> ContentUris.parseId(MediaStore.getMediaUri(this, picked)!!)
            picked.authority == MediaStore.AUTHORITY -> picked.lastPathSegment?.toLongOrNull()
            else -> null
        }
    }.getOrNull()
    val fromLink = linkId?.let { find(video, "${MediaStore.MediaColumns._ID}=?", arrayOf("$it")) }.orEmpty()
    val bySearch = find(
        video, "${MediaStore.MediaColumns.DISPLAY_NAME}=? AND ${MediaStore.MediaColumns.SIZE}=?",
        arrayOf(name, "$size")
    )
    val candidates = (fromLink + bySearch).distinct().map { id ->
        val item = ContentUris.withAppendedId(collectionFor(video), id)
        val original = originalUri(item)
        val same = pickedHash == sha256(original) || (original != item && pickedHash == sha256(item))
        Candidate(id, same, id in fromLink)
    }
    return when (val decision = decide(candidates)) {
        is Decision.Certain -> ContentUris.withAppendedId(collectionFor(video), decision.id) to null
        is Decision.Uncertain -> null to decision.why
    }
}

fun Context.readSource(picked: Uri): Source {
    val mime = contentResolver.getType(picked).orEmpty()
    val isVideo = mime.startsWith("video/")
    require(isVideo || mime.startsWith("image/")) { "not a photo or video" }

    var name = "file"
    var size = 0L
    contentResolver.query(picked, arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE), null, null, null)!!.use {
        if (it.moveToFirst()) {
            name = it.getString(0) ?: name
            size = it.getLong(1)
        }
    }
    require(size > 0) { "the file is empty or its size is unknown" }

    val (verified, why) = resolve(picked, isVideo, name, size)
    var keepReason = why
    if (keepReason == null && checkSelfPermission(ACCESS_MEDIA_LOCATION) != PERMISSION_GRANTED) {
        keepReason = "location access is off, so preserved location cannot be checked"
    }
    val uri = verified ?: picked
    // Capture time, falling back to the file's last change when none was recorded.
    fun column(column: String): Long? = runCatching {
        contentResolver.query(uri, arrayOf(column), null, null, null)!!.use { c ->
            if (c.moveToFirst() && !c.isNull(0)) c.getLong(0).takeIf { it > 0 } else null
        }
    }.getOrNull()
    val dateTaken = column(MediaStore.MediaColumns.DATE_TAKEN)
        ?: column(MediaStore.MediaColumns.DATE_MODIFIED)?.let { it * 1000 }
    val (video, skip) = if (isVideo) readVideo(originalUri(uri), size) else null to photoSkipReason(originalUri(uri), mime)
    if (video?.hdr != null && keepReason == null) keepReason = "HDR originals are always kept"
    // Squeeze's own output is never compressed a second time.
    val ownCopy = isSqueezeCopy(originalUri(uri), name, isVideo)
    val already = when {
        ownCopy -> "Already compressed"
        hasSqueezeCopy(name, isVideo, video?.durationMs, column(MediaStore.MediaColumns.DATE_TAKEN)) -> "Compressed before"
        else -> null
    }
    val finalSkip = if (ownCopy) "This file is already a compressed copy." else skip
    return Source(uri, name, size, isVideo, dateTaken, video, finalSkip, keepReason, already)
}

/** Checks the mark inside the file, then the name, which covers copies made by older versions. */
private fun Context.isSqueezeCopy(uri: Uri, name: String, video: Boolean): Boolean {
    val marked = runCatching {
        if (video) contentResolver.openFileDescriptor(uri, "r")!!.use { descriptor ->
            FileInputStream(descriptor.fileDescriptor).use { Mp4Time.hasMark(it.channel) }
        } else contentResolver.openInputStream(uri)!!.use {
            ExifInterface(it).getAttribute(ExifInterface.TAG_USER_COMMENT)?.contains("app.squeeze") == true
        }
    }.getOrDefault(false)
    return marked || name.contains("squeezed", ignoreCase = true)
}

/** Looks in the Squeeze album for a copy made from this original. */
private fun Context.hasSqueezeCopy(name: String, video: Boolean, durationMs: Long?, taken: Long?): Boolean = runCatching {
    val wanted = Regex(Regex.escape(name.substringBeforeLast('.') + "_squeezed") + "( \\(\\d+\\))?\\.(mp4|heic|jpg)")
    val columns = arrayOf(
        MediaStore.MediaColumns.DISPLAY_NAME, MediaStore.MediaColumns.DURATION, MediaStore.MediaColumns.DATE_TAKEN
    )
    contentResolver.query(
        collectionFor(video), columns, "${MediaStore.MediaColumns.RELATIVE_PATH}=?", arrayOf("DCIM/Squeeze/"), null
    )!!.use { c ->
        var found = false
        while (!found && c.moveToNext()) {
            // Length or capture time must agree too, so a reused file name is not mistaken for a copy.
            val sameContent = if (video) abs(c.getLong(1) - (durationMs ?: 0)) <= 1000
            else taken == null || c.isNull(2) || abs(c.getLong(2) - taken) <= 2000
            found = wanted.matches(c.getString(0)) && sameContent
        }
        found
    }
}.getOrDefault(false)

private fun Context.readVideo(uri: Uri, size: Long): Pair<VideoInfo?, String?> {
    val extractor = MediaExtractor()
    val retriever = MediaMetadataRetriever()
    try {
        extractor.setDataSource(this, uri, null)
        retriever.setDataSource(this, uri)
        val formats = (0 until extractor.trackCount).map { extractor.getTrackFormat(it) }
        val videos = formats.filter { it.getString(MediaFormat.KEY_MIME)!!.startsWith("video/") }
        val audios = formats.filter { it.getString(MediaFormat.KEY_MIME)!!.startsWith("audio/") }
        val format = videos.firstOrNull() ?: return null to "No video track found."

        fun meta(key: Int) = retriever.extractMetadata(key)
        fun MediaFormat.int(key: String) = if (containsKey(key)) getInteger(key) else 0

        val durationMs = meta(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0
        if (durationMs <= 0) return null to "The length of this video cannot be read."
        val rotation = meta(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION)?.toIntOrNull() ?: 0
        val rawWidth = format.int(MediaFormat.KEY_WIDTH)
        val rawHeight = format.int(MediaFormat.KEY_HEIGHT)
        val frames = meta(MediaMetadataRetriever.METADATA_KEY_VIDEO_FRAME_COUNT)?.toIntOrNull() ?: 0
        val fps = if (frames > 0) frames * 1000f / durationMs else 30f
        val captureFps = meta(MediaMetadataRetriever.METADATA_KEY_CAPTURE_FRAMERATE)?.toFloatOrNull() ?: 0f
        val audioBitrate = audios.sumOf { it.int(MediaFormat.KEY_BIT_RATE).takeIf { b -> b > 0 } ?: 192_000 }
        val videoBitrate = (size * 8000 / durationMs - audioBitrate).coerceAtLeast(100_000).toInt()

        val transfer = format.int(MediaFormat.KEY_COLOR_TRANSFER).takeIf { it > 0 }
            ?: meta(MediaMetadataRetriever.METADATA_KEY_COLOR_TRANSFER)?.toIntOrNull() ?: 0
        val videoMime = format.getString(MediaFormat.KEY_MIME)!!
        val tenBit = videoMime == MediaFormat.MIMETYPE_VIDEO_HEVC && format.int(MediaFormat.KEY_PROFILE) >= 2
        val hdr = when {
            videoMime.contains("dolby") -> "Dolby Vision"
            transfer == MediaFormat.COLOR_TRANSFER_ST2084 -> "HDR10"
            transfer == MediaFormat.COLOR_TRANSFER_HLG -> "HLG"
            else -> null
        }
        val skip = when {
            captureFps > fps * 1.2f || fps > 100f -> "Slow-motion video is not supported."
            videos.size > 1 || audios.size > 1 -> "Videos with extra tracks are not supported."
            hdr == null && tenBit -> "10-bit video is not supported."
            else -> null
        }
        val turned = rotation == 90 || rotation == 270
        return VideoInfo(
            if (turned) rawHeight else rawWidth, if (turned) rawWidth else rawHeight,
            durationMs, fps, videoBitrate, frames, audios.isNotEmpty(),
            meta(MediaMetadataRetriever.METADATA_KEY_LOCATION),
            hdr, transfer
        ) to skip
    } finally {
        extractor.release()
        retriever.release()
    }
}

/** Looks for markers of embedded video (motion photo) and HDR gain maps anywhere in the file. */
private fun Context.photoSkipReason(uri: Uri, mime: String): String? {
    if (mime == "image/gif") return "Animated images are not supported."
    if (mime.contains("dng") || mime.contains("raw")) return "RAW photos are not supported."

    var tail = ""
    var offset = 0L
    var motion = false
    var hdr = false
    contentResolver.openInputStream(uri)!!.use { input ->
        val buffer = ByteArray(1 shl 16)
        while (true) {
            val n = input.read(buffer)
            if (n < 0) break
            val text = tail + String(buffer, 0, n, Charsets.ISO_8859_1)
            val start = offset - tail.length
            motion = motion || "MotionPhoto=\"1\"" in text || "MicroVideo=\"1\"" in text ||
                Regex("ftyp(mp4|isom)").findAll(text).any { start + it.range.first > 16 }
            hdr = hdr || "hdrgm:Version" in text
            offset += n
            tail = text.takeLast(32)
        }
    }
    if (motion) return "Motion photos are not supported."
    if (Build.VERSION.SDK_INT >= 34) {
        // A tiny decode is enough to see whether Android finds an HDR gain map.
        val small = ImageDecoder.decodeBitmap(ImageDecoder.createSource(contentResolver, uri)) { decoder, info, _ ->
            if (info.isAnimated) return@decodeBitmap
            decoder.setTargetSampleSize(8)
        }
        hdr = hdr || small.hasGainmap()
    }
    return if (hdr) "HDR photos are not supported." else null
}
