package app.squeeze

import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.net.Uri
import android.util.Size
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

enum class Status { CHECKING, READY, QUEUED, RUNNING, DONE, KEPT, SKIPPED, FAILED, CANCELLED }

data class Item(
    val id: Long,
    val picked: Uri,
    val source: Source? = null,
    val thumbnail: Bitmap? = null,
    val status: Status = Status.CHECKING,
    val progress: Float = 0f,
    val message: String = "",
    val output: Uri? = null,
    val outputSize: Long = 0,
    /** True only when every safety check passed for this item. */
    val safeToDelete: Boolean = false,
    val deleted: Boolean = false,
    val batch: Int = 0,
    val quality: Quality = Quality.HIGH,
    val format: PhotoFormat = PhotoFormat.HEIC,
    val deleteOriginal: Boolean = false,
    /** Set when the person chose to compress an HDR video as normal (SDR) video. */
    val toSdr: Boolean = false
) {
    val name get() = source?.name ?: "Reading..."
    val hdr get() = source?.video?.hdr
    /** True when the person can still decide whether to compress this HDR video. */
    val canChooseHdr get() = hdr != null && source?.skipReason == null && status in setOf(Status.READY, Status.SKIPPED)
    val finished get() = status in setOf(Status.DONE, Status.KEPT, Status.SKIPPED, Status.FAILED, Status.CANCELLED)
}

private const val HDR_OFF = "HDR video. Skipped unless you choose to compress it."

/** In-memory queue shared by the screen and the service. */
object Queue {
    val items = MutableStateFlow<List<Item>>(emptyList())

    /** Items waiting for Android's delete confirmation. */
    val pendingDelete = MutableStateFlow<List<Long>>(emptyList())
    val notice = MutableStateFlow("")

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val checking = Mutex()
    private var nextId = 1L
    private var batch = 0

    /** Set by the service so that the running item can be stopped. */
    var cancelRunning: ((Long) -> Unit)? = null

    fun change(id: Long, edit: (Item) -> Item) =
        items.update { list -> list.map { if (it.id == id) edit(it) else it } }

    fun add(context: Context, uris: List<Uri>) {
        val app = context.applicationContext
        val known = items.value.filter { !it.finished || it.canChooseHdr }.map { it.picked }.toSet()
        uris.filter { it !in known }.forEach { uri ->
            val item = Item(nextId++, uri)
            items.update { it + item }
            scope.launch { check(app, item.id) }
        }
    }

    private suspend fun check(context: Context, id: Long) = checking.withLock {
        val item = items.value.find { it.id == id } ?: return@withLock
        try {
            val source = withContext(Dispatchers.IO) { context.readSource(item.picked) }
            val thumbnail = withContext(Dispatchers.IO) {
                runCatching { context.contentResolver.loadThumbnail(source.uri, Size(192, 192), null) }.getOrNull()
            }
            change(id) {
                // HDR videos wait for an explicit choice.
                val waiting = source.video?.hdr != null && source.skipReason == null
                it.copy(
                    source = source, thumbnail = thumbnail,
                    status = if (source.skipReason == null && !waiting) Status.READY else Status.SKIPPED,
                    message = when {
                        source.skipReason != null -> source.skipReason
                        waiting -> HDR_OFF
                        else -> source.keepReason?.let { r -> "Original will not be deleted: $r" }.orEmpty()
                    }
                )
            }
        } catch (e: Exception) {
            change(id) { it.copy(status = Status.FAILED, message = "Cannot read this file: ${e.message}") }
        }
    }

    fun chooseHdr(id: Long, compress: Boolean) = change(id) {
        if (!it.canChooseHdr) return@change it
        val toSdr = it.source?.video?.canKeepHdr == false
        it.copy(
            status = if (compress) Status.READY else Status.SKIPPED,
            toSdr = toSdr,
            message = when {
                !compress -> HDR_OFF
                toSdr -> "This HDR type cannot be kept, so it will become SDR. The original will not be deleted."
                else -> "HDR will be kept. The original will not be deleted."
            }
        )
    }

    /** Runs a failed or cancelled item again, optionally giving up HDR. */
    fun retry(context: Context, id: Long, quality: Quality, format: PhotoFormat, deleteOriginal: Boolean, toSdr: Boolean) {
        val item = items.value.find { it.id == id } ?: return
        if (item.status != Status.FAILED && item.status != Status.CANCELLED) return
        if (item.source == null) {
            // The file could not even be read, so check it again.
            change(id) { it.copy(status = Status.CHECKING, message = "") }
            val app = context.applicationContext
            scope.launch { check(app, id) }
            return
        }
        change(id) { it.copy(status = Status.READY, progress = 0f, message = "", outputSize = 0, toSdr = toSdr) }
        start(context, quality, format, deleteOriginal, only = id)
    }

    fun start(context: Context, quality: Quality, format: PhotoFormat, deleteOriginals: Boolean, only: Long? = null) {
        fun chosen(item: Item) = item.status == Status.READY && (only == null || item.id == only)
        if (items.value.none(::chosen)) return
        // A batch lasts until the queue is empty, so items added mid-run join it.
        if (items.value.none { it.status == Status.QUEUED || it.status == Status.RUNNING }) batch++
        items.update { list ->
            list.map {
                if (!chosen(it)) it else it.copy(
                    status = Status.QUEUED, batch = batch, message = "Waiting",
                    quality = quality, format = format, deleteOriginal = deleteOriginals
                )
            }
        }
        context.startForegroundService(Intent(context, QueueService::class.java))
    }

    fun remove(id: Long) {
        val item = items.value.find { it.id == id } ?: return
        if (item.status == Status.RUNNING) cancelRunning?.invoke(id)
        else items.update { list -> list.filter { it.id != id } }
    }

    fun clearFinished() = items.update { list -> list.filter { !it.finished || it.id in pendingDelete.value } }
}
