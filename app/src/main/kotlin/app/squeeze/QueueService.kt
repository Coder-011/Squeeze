package app.squeeze

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

private const val CHANNEL = "queue"
private const val PROGRESS_ID = 1
private const val DONE_ID = 2

/** Works through the queue one item at a time, also with the screen off. */
class QueueService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var loop: Job? = null
    private var wakeLock: PowerManager.WakeLock? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val manager = getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(NotificationChannel(CHANNEL, "Compression", NotificationManager.IMPORTANCE_LOW))
        val type = if (Build.VERSION.SDK_INT >= 35) ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROCESSING
        else ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
        startForeground(PROGRESS_ID, notification("Starting", 0), type)
        manager.cancel(DONE_ID)
        if (loop?.isActive != true) loop = scope.launch { work() }
        return START_NOT_STICKY
    }

    private suspend fun work() {
        wakeLock = getSystemService(PowerManager::class.java)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "squeeze:queue")
            .apply { acquire(6 * 60 * 60 * 1000L) }
        var batch = 0
        while (true) {
            val item = Queue.items.value.firstOrNull { it.status == Status.QUEUED } ?: break
            batch = item.batch
            run(item)
        }
        finishBatch(batch)
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private suspend fun run(item: Item) {
        Queue.change(item.id) { it.copy(status = Status.RUNNING, message = "Compressing", progress = 0f) }
        var shown = -1
        val job = scope.launch {
            try {
                val outcome = compress(item) { fraction ->
                    Queue.change(item.id) { it.copy(progress = fraction) }
                    val percent = (overall(item.batch) * 100).toInt()
                    if (percent != shown) {
                        shown = percent
                        getSystemService(NotificationManager::class.java)
                            .notify(PROGRESS_ID, notification(item.name, percent))
                    }
                }
                Queue.change(item.id) {
                    it.copy(
                        status = outcome.status, message = outcome.message, output = outcome.output,
                        outputSize = outcome.outputSize, safeToDelete = outcome.safeToDelete, progress = 1f
                    )
                }
            } catch (e: CancellationException) {
                Queue.change(item.id) { it.copy(status = Status.CANCELLED, message = "Cancelled. Original untouched.") }
                throw e
            } catch (e: Throwable) {
                Queue.change(item.id) {
                    it.copy(status = Status.FAILED, message = "Failed: ${e.message ?: e.javaClass.simpleName}. Original untouched.")
                }
            }
        }
        Queue.cancelRunning = { id -> if (id == item.id) job.cancel() }
        job.join()
        Queue.cancelRunning = null
    }

    private fun finishBatch(batch: Int) {
        val done = Queue.items.value.filter { it.batch == batch }
        val deletable = done.filter { Queue.deleteOriginals.value && it.safeToDelete && !it.deleted }.map { it.id }
        if (deletable.isNotEmpty()) Queue.pendingDelete.update { (it + deletable).distinct() }
        val saved = done.filter { it.status == Status.DONE }.sumOf { it.source!!.size - it.outputSize }
        val text = if (deletable.isNotEmpty()) "Tap to confirm deleting ${deletable.size} original(s)"
        else "Saved ${formatSize(saved)}"
        getSystemService(NotificationManager::class.java).notify(
            DONE_ID, builder().setContentTitle("Squeeze finished").setContentText(text).setAutoCancel(true).build()
        )
    }

    private fun overall(batch: Int): Float {
        val items = Queue.items.value.filter { it.batch == batch }
        if (items.isEmpty()) return 0f
        return items.sumOf { (if (it.finished) 1f else it.progress).toDouble() }.toFloat() / items.size
    }

    private fun builder() = Notification.Builder(this, CHANNEL)
        .setSmallIcon(R.drawable.ic_notification)
        .setContentIntent(
            PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        )

    private fun notification(text: String, percent: Int) = builder()
        .setContentTitle("Compressing $percent%")
        .setContentText(text)
        .setProgress(100, percent, false)
        .setOngoing(true)
        .setOnlyAlertOnce(true)
        .build()

    /** Android 15 limits how long media processing may run in a day. */
    override fun onTimeout(startId: Int, fgsType: Int) {
        Queue.items.update { list ->
            list.map { if (it.status == Status.QUEUED) it.copy(status = Status.READY, message = "") else it }
        }
        Queue.items.value.firstOrNull { it.status == Status.RUNNING }?.let { Queue.cancelRunning?.invoke(it.id) }
        Queue.notice.value = "Android's daily time limit for background work was reached. Press Start to continue later."
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onDestroy() {
        wakeLock?.let { if (it.isHeld) it.release() }
        scope.cancel()
        super.onDestroy()
    }
}
