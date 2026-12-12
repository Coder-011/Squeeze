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
    val deleteOriginal: Boolean = false
) {
    val name get() = source?.name ?: "Reading..."
    val finished get() = status in setOf(Status.DONE, Status.KEPT, Status.SKIPPED, Status.FAILED, Status.CANCELLED)
}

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
        val known = items.value.filter { !it.finished }.map { it.picked }.toSet()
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
                it.copy(
                    source = source, thumbnail = thumbnail,
                    status = if (source.skipReason == null) Status.READY else Status.SKIPPED,
                    message = source.skipReason ?: source.keepReason?.let { r -> "Original will not be deleted: $r" }.orEmpty()
                )
            }
        } catch (e: Exception) {
            change(id) { it.copy(status = Status.FAILED, message = "Cannot read this file: ${e.message}") }
        }
    }

    fun start(context: Context, quality: Quality, format: PhotoFormat, deleteOriginals: Boolean) {
        if (items.value.none { it.status == Status.READY }) return
        // A batch lasts until the queue is empty, so items added mid-run join it.
        if (items.value.none { it.status == Status.QUEUED || it.status == Status.RUNNING }) batch++
        items.update { list ->
            list.map {
                if (it.status != Status.READY) it else it.copy(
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
