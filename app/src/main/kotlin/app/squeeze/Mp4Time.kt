package app.squeeze

import java.nio.ByteBuffer
import java.nio.channels.FileChannel

/** Reads and writes the recording time stored in an MP4. Values are seconds since 1904, UTC. */
object Mp4Time {
    private const val EPOCH_OFFSET = 2_082_844_800L

    fun fromUnixMillis(millis: Long) = millis / 1000 + EPOCH_OFFSET

    private val mark = "app.squeeze.compressed".toByteArray()

    /** Appends an empty-space box that players ignore, so the file can be recognised later. */
    fun addMark(file: FileChannel) {
        val box = ByteBuffer.allocate(8 + mark.size)
        box.putInt(8 + mark.size).put("free".toByteArray()).put(mark).flip()
        val end = file.size()
        while (box.hasRemaining()) file.write(box, end + box.position())
    }

    fun hasMark(file: FileChannel): Boolean {
        var found = false
        walk(file, 0, file.size()) { type, body ->
            if (type == "free" && body + mark.size <= file.size() &&
                bytes(file, body, mark.size) == ByteBuffer.wrap(mark)
            ) found = true
        }
        return found
    }

    fun read(file: FileChannel): Long? {
        var found: Long? = null
        walk(file, 0, file.size()) { type, body ->
            if (type == "mvhd") {
                val version = bytes(file, body, 1).get().toInt()
                val time = if (version == 1) bytes(file, body + 4, 8).long
                else bytes(file, body + 4, 4).int.toLong() and 0xFFFFFFFFL
                if (time > EPOCH_OFFSET) found = time
            }
        }
        return found
    }

    /** Overwrites creation and modification time in the movie, track and media headers, in place. */
    fun write(file: FileChannel, time: Long) {
        walk(file, 0, file.size()) { type, body ->
            if (type == "mvhd" || type == "tkhd" || type == "mdhd") {
                val version = bytes(file, body, 1).get().toInt()
                val value = ByteBuffer.allocate(if (version == 1) 16 else 8)
                if (version == 1) value.putLong(time).putLong(time) else value.putInt(time.toInt()).putInt(time.toInt())
                value.flip()
                while (value.hasRemaining()) file.write(value, body + 4 + value.position())
            }
        }
    }

    private fun bytes(file: FileChannel, at: Long, count: Int): ByteBuffer {
        val buffer = ByteBuffer.allocate(count)
        while (buffer.hasRemaining()) check(file.read(buffer, at + buffer.position()) >= 0) { "truncated MP4" }
        buffer.flip()
        return buffer
    }

    private fun walk(file: FileChannel, start: Long, end: Long, visit: (String, Long) -> Unit) {
        var at = start
        while (at + 8 <= end) {
            val head = bytes(file, at, 8)
            var size = head.int.toLong() and 0xFFFFFFFFL
            val type = String(ByteArray(4).also { head.get(it) }, Charsets.ISO_8859_1)
            var header = 8L
            if (size == 1L) {
                size = bytes(file, at + 8, 8).long
                header = 16
            } else if (size == 0L) size = end - at
            if (size < header || size > end - at) return
            if (type == "moov" || type == "trak" || type == "mdia") walk(file, at + header, at + size, visit)
            else visit(type, at + header)
            at += size
        }
    }
}
