package app.squeeze

import android.Manifest.permission.ACCESS_MEDIA_LOCATION
import android.Manifest.permission.POST_NOTIFICATIONS
import android.Manifest.permission.READ_MEDIA_IMAGES
import android.Manifest.permission.READ_MEDIA_VIDEO
import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager.PERMISSION_GRANTED
import android.net.Uri
import android.os.Bundle
import android.provider.MediaStore
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.IntentSenderRequest
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.flow.update

class MainActivity : ComponentActivity() {
    private var resumed by mutableStateOf(false)
    private var fullAccess by mutableStateOf(false)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent {
            val dark = isSystemInDarkTheme()
            val colors = if (dark) dynamicDarkColorScheme(this) else dynamicLightColorScheme(this)
            MaterialTheme(colors) { Screen(resumed, fullAccess) }
        }
    }

    override fun onResume() {
        super.onResume()
        resumed = true
        fullAccess = listOf(READ_MEDIA_IMAGES, READ_MEDIA_VIDEO, ACCESS_MEDIA_LOCATION)
            .all { checkSelfPermission(it) == PERMISSION_GRANTED }
    }

    override fun onPause() {
        resumed = false
        super.onPause()
    }
}

/** Re-checks every file just before asking Android to delete the originals. */
private fun Context.stillSafe(item: Item) =
    item.safeToDelete && item.source != null && item.output != null &&
        sizeOf(item.source.uri) == item.source.size && sizeOf(item.output) == item.outputSize

@Composable
private fun Screen(resumed: Boolean, fullAccess: Boolean) {
    val context = LocalContext.current
    val items by Queue.items.collectAsState()
    val pendingDelete by Queue.pendingDelete.collectAsState()
    val notice by Queue.notice.collectAsState()

    var quality by rememberSaveable { mutableStateOf(Quality.HIGH) }
    var format by rememberSaveable { mutableStateOf(PhotoFormat.HEIC) }
    val deleteOriginals by Queue.deleteOriginals.collectAsState()
    var asking by rememberSaveable { mutableStateOf(longArrayOf()) }

    val delete = rememberLauncherForActivityResult(ActivityResultContracts.StartIntentSenderForResult()) { result ->
        val ids = asking.toSet()
        if (result.resultCode == Activity.RESULT_OK) {
            Queue.items.update { list ->
                list.map { if (it.id in ids) it.copy(deleted = true, safeToDelete = false, message = "Original deleted.") else it }
            }
            Queue.notice.value = "Originals deleted: ${ids.size}"
        } else {
            Queue.notice.value = "Deletion cancelled. Originals were kept."
        }
        asking = longArrayOf()
    }

    // Once per batch: the list is cleared before the dialog opens, so declining does not ask again.
    LaunchedEffect(pendingDelete, resumed) {
        if (!resumed || pendingDelete.isEmpty() || asking.isNotEmpty()) return@LaunchedEffect
        val safe = items.filter { it.id in pendingDelete && context.stillSafe(it) }
        Queue.pendingDelete.value = emptyList()
        if (safe.isEmpty()) {
            Queue.notice.value = "Files changed since compression. Originals were kept."
            return@LaunchedEffect
        }
        asking = safe.map { it.id }.toLongArray()
        val request = MediaStore.createDeleteRequest(context.contentResolver, safe.map { it.source!!.uri }.distinct())
        delete.launch(IntentSenderRequest.Builder(request.intentSender).build())
    }

    val permissions = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { }
    val allPermissions = arrayOf(READ_MEDIA_IMAGES, READ_MEDIA_VIDEO, ACCESS_MEDIA_LOCATION, POST_NOTIFICATIONS)

    val systemPicker = rememberLauncherForActivityResult(ActivityResultContracts.PickMultipleVisualMedia()) {
        Queue.add(context, it)
    }
    // The Files picker can sort by size, which gallery pickers usually cannot.
    val files = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) {
        Queue.add(context, it)
    }
    val gallery = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        val clip = result.data?.clipData
        val uris: List<Uri> = if (clip != null) List(clip.itemCount) { clip.getItemAt(it).uri }
        else listOfNotNull(result.data?.data)
        Queue.add(context, uris)
    }
    val openSystemPicker = {
        systemPicker.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageAndVideo))
    }
    val openGallery = {
        val intent = Intent(Intent.ACTION_PICK).setType("*/*")
            .putExtra(Intent.EXTRA_MIME_TYPES, arrayOf("image/*", "video/*"))
            .putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true)
        try {
            gallery.launch(intent)
        } catch (e: ActivityNotFoundException) {
            openSystemPicker()
        }
    }

    // Ask on first launch, so that items can be matched to their originals.
    LaunchedEffect(Unit) { if (!fullAccess) permissions.launch(allPermissions) }

    val ready = items.count { it.status == Status.READY }
    val active = items.filter { it.status == Status.QUEUED || it.status == Status.RUNNING }
    val checking = items.count { it.status == Status.CHECKING }

    Scaffold(
        bottomBar = {
            Surface(tonalElevation = 3.dp) {
                Column(Modifier.navigationBarsPadding().padding(horizontal = 20.dp, vertical = 12.dp)) {
                    if (active.isNotEmpty()) {
                        val batch = items.filter { it.batch == active.first().batch }
                        val overall = batch.sumOf { (if (it.finished) 1f else it.progress).toDouble() }.toFloat() / batch.size
                        Text("${batch.count { it.finished }} of ${batch.size} done, ${(overall * 100).toInt()}%")
                        Spacer(Modifier.height(8.dp))
                        LinearProgressIndicator({ overall }, Modifier.fillMaxWidth())
                        if (ready > 0) Spacer(Modifier.height(12.dp))
                    }
                    if (active.isEmpty() || ready > 0) {
                        Button(
                            onClick = { Queue.start(context, quality, format) },
                            enabled = ready > 0 && checking == 0,
                            modifier = Modifier.fillMaxWidth().height(60.dp)
                        ) {
                            Text(
                                when {
                                    checking > 0 -> "Checking files"
                                    ready == 0 -> "Start"
                                    else -> "Start ($ready)"
                                },
                                style = MaterialTheme.typography.titleMedium
                            )
                        }
                    }
                }
            }
        }
    ) { padding ->
        LazyColumn(
            Modifier.fillMaxSize(),
            contentPadding = PaddingValues(
                start = 20.dp, end = 20.dp,
                top = padding.calculateTopPadding() + 16.dp, bottom = padding.calculateBottomPadding() + 16.dp
            ),
            verticalArrangement = Arrangement.spacedBy(14.dp)
        ) {
            item {
                Text("Squeeze", style = MaterialTheme.typography.headlineLarge, fontWeight = FontWeight.SemiBold)
                Text(
                    "Video and photo compressor",
                    style = MaterialTheme.typography.bodyLarge, color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            if (!fullAccess) item {
                Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.errorContainer)) {
                    Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text("Full photo, video and location access is required to delete originals and preserve location.")
                        Row {
                            TextButton({ permissions.launch(allPermissions) }) { Text("Allow") }
                            TextButton({
                                context.startActivity(
                                    Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:${context.packageName}"))
                                )
                            }) { Text("Open settings") }
                        }
                    }
                }
            }
            item {
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    FilledTonalButton(openGallery, Modifier.fillMaxWidth().height(72.dp), shape = RoundedCornerShape(20.dp)) {
                        Text("Add photos and videos", style = MaterialTheme.typography.titleMedium)
                    }
                    Row {
                        TextButton({ files.launch(arrayOf("image/*", "video/*")) }) { Text("Browse by size") }
                        TextButton(openSystemPicker) { Text("Use system picker") }
                    }
                }
            }
            item { SectionTitle("Quality") }
            items(Quality.entries) { option ->
                val selected = quality == option
                Card(
                    border = if (selected) BorderStroke(2.dp, MaterialTheme.colorScheme.primary) else null,
                    colors = CardDefaults.cardColors(
                        containerColor = if (selected) MaterialTheme.colorScheme.primaryContainer
                        else MaterialTheme.colorScheme.surfaceContainerLow
                    )
                ) {
                    Row(
                        Modifier.fillMaxWidth().selectable(selected, role = Role.RadioButton) { quality = option }.padding(16.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        RadioButton(selected, null)
                        Column(Modifier.padding(start = 14.dp)) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Text(option.label, style = MaterialTheme.typography.titleMedium)
                                if (option == Quality.HIGH) Surface(
                                    Modifier.padding(start = 10.dp), shape = RoundedCornerShape(6.dp),
                                    color = MaterialTheme.colorScheme.primary
                                ) {
                                    Text("Recommended", Modifier.padding(horizontal = 8.dp, vertical = 2.dp), style = MaterialTheme.typography.labelMedium)
                                }
                            }
                            Text(option.description, style = MaterialTheme.typography.bodyMedium)
                        }
                    }
                }
            }
            item {
                SectionTitle("Photo format")
                SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth()) {
                    PhotoFormat.entries.forEachIndexed { index, option ->
                        SegmentedButton(
                            selected = format == option,
                            onClick = { format = option },
                            shape = SegmentedButtonDefaults.itemShape(index, PhotoFormat.entries.size)
                        ) { Text(if (option == PhotoFormat.HEIC) "HEIC (smaller)" else "JPEG (compatible)") }
                    }
                }
            }
            item {
                Card {
                    Row(
                        Modifier.fillMaxWidth()
                            .toggleable(deleteOriginals, role = Role.Switch) { Queue.deleteOriginals.value = it }.padding(16.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(Modifier.weight(1f).padding(end = 12.dp)) {
                            Text("Delete originals", style = MaterialTheme.typography.titleMedium)
                            Text(
                                "Removes originals only after verification. Android asks for confirmation.",
                                style = MaterialTheme.typography.bodyMedium
                            )
                        }
                        Switch(deleteOriginals, null)
                    }
                }
            }
            val deletable = items.filter { it.status == Status.DONE && it.safeToDelete && !it.deleted }
            if (deleteOriginals && active.isEmpty() && items.any { it.status == Status.DONE && !it.deleted }) item {
                if (deletable.isNotEmpty()) Button(
                    { Queue.pendingDelete.value = deletable.map { it.id } },
                    Modifier.fillMaxWidth().height(56.dp),
                    colors = ButtonDefaults.buttonColors(
                        containerColor = MaterialTheme.colorScheme.error, contentColor = MaterialTheme.colorScheme.onError
                    )
                ) { Text(if (deletable.size == 1) "Delete 1 original" else "Delete ${deletable.size} originals") }
                else Text(
                    "No originals can be deleted. See the note on each file.",
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            if (notice.isNotEmpty()) item {
                Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.secondaryContainer)) {
                    Text(notice, Modifier.fillMaxWidth().padding(16.dp))
                }
            }
            item {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Box(Modifier.weight(1f)) { SectionTitle("Queue (${items.size})") }
                    if (items.any { it.finished }) TextButton({ Queue.clearFinished() }) { Text("Clear finished") }
                }
                if (items.isEmpty()) Text(
                    "No files added",
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            val done = items.filter { it.status == Status.DONE }
            if (done.isNotEmpty()) item {
                val before = done.sumOf { it.source!!.size }
                val after = done.sumOf { it.outputSize }
                Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.tertiaryContainer)) {
                    Column(Modifier.fillMaxWidth().padding(20.dp)) {
                        Text("${percentSaved(before, after)}% space saved", style = MaterialTheme.typography.headlineMedium)
                        Text("${formatSize(before)} → ${formatSize(after)} · Files: ${done.size}")
                    }
                }
            }
            items(items, key = { it.id }) { item ->
                ItemCard(item) { toSdr -> Queue.retry(context, item.id, quality, format, toSdr) }
            }
        }
    }
}

@Composable
private fun SectionTitle(text: String) {
    Text(text, Modifier.padding(vertical = 4.dp), style = MaterialTheme.typography.titleLarge)
}

@Composable
private fun ItemCard(item: Item, retry: (toSdr: Boolean) -> Unit) {
    Card {
        Column(Modifier.padding(14.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                val shape = Modifier.size(64.dp).clip(RoundedCornerShape(12.dp))
                val thumbnail = item.thumbnail
                if (thumbnail != null) Image(thumbnail.asImageBitmap(), null, shape, contentScale = ContentScale.Crop)
                else Box(shape.background(MaterialTheme.colorScheme.surfaceVariant))
                Column(Modifier.weight(1f).padding(horizontal = 12.dp)) {
                    Text(item.name, maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.titleSmall)
                    val source = item.source
                    if (source != null) Text(
                        (if (source.isVideo) "Video, " else "Photo, ") + formatSize(source.size) + when (item.status) {
                            Status.DONE -> " → ${formatSize(item.outputSize)}, ${percentSaved(source.size, item.outputSize)}% saved"
                            else -> ""
                        },
                        style = MaterialTheme.typography.bodyMedium
                    )
                    Text(
                        when (item.status) {
                            Status.CHECKING -> "Checking"
                            Status.READY -> "Ready"
                            Status.QUEUED -> "Waiting"
                            Status.RUNNING -> if (item.source?.isVideo == true) "Compressing ${(item.progress * 100).toInt()}%" else if (item.progress > 0f) "Compressing ${(item.progress * 100).toInt()}%" else "Compressing"
                            Status.DONE -> "Saved"
                            Status.KEPT -> "Kept original"
                            Status.SKIPPED -> "Skipped"
                            Status.FAILED -> "Failed"
                            Status.CANCELLED -> "Cancelled"
                        },
                        style = MaterialTheme.typography.labelLarge,
                        color = if (item.status == Status.FAILED || item.status == Status.SKIPPED) MaterialTheme.colorScheme.error
                        else MaterialTheme.colorScheme.primary
                    )
                }
                TextButton({ Queue.remove(item.id) }, Modifier.heightIn(min = 48.dp)) {
                    Text(if (item.status == Status.RUNNING) "Cancel" else "Remove")
                }
            }
            val badges = listOfNotNull(item.hdr?.let { "HDR · $it" }, item.already)
            if (badges.isNotEmpty()) {
                Row(
                    Modifier.fillMaxWidth().padding(top = 10.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    badges.forEach {
                        Surface(color = MaterialTheme.colorScheme.tertiary, shape = RoundedCornerShape(8.dp)) {
                            Text(it, Modifier.padding(horizontal = 10.dp, vertical = 4.dp), style = MaterialTheme.typography.labelLarge)
                        }
                    }
                }
            }
            if (item.canChoose) {
                Row(Modifier.fillMaxWidth().padding(top = 6.dp), horizontalArrangement = Arrangement.End) {
                    if (item.status == Status.SKIPPED) {
                        FilledTonalButton({ Queue.choose(item.id, true) }, Modifier.heightIn(min = 48.dp)) {
                            Text("Compress anyway")
                        }
                    } else {
                        TextButton({ Queue.choose(item.id, false) }, Modifier.heightIn(min = 48.dp)) { Text("Skip instead") }
                    }
                }
            }
            if (item.status == Status.RUNNING) {
                Spacer(Modifier.height(10.dp))
                if (item.source?.isVideo == true || item.progress > 0f) LinearProgressIndicator({ item.progress }, Modifier.fillMaxWidth())
                else LinearProgressIndicator(Modifier.fillMaxWidth())
            }
            if (item.message.isNotEmpty() && item.status != Status.RUNNING && item.status != Status.QUEUED) {
                Text(item.message, Modifier.padding(top = 8.dp), style = MaterialTheme.typography.bodySmall)
            }
            if (item.status == Status.FAILED || item.status == Status.CANCELLED) {
                Row(Modifier.padding(top = 10.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    FilledTonalButton({ retry(item.toSdr) }, Modifier.heightIn(min = 48.dp)) { Text("Try again") }
                    if (item.status == Status.FAILED && item.hdr != null && !item.toSdr) {
                        OutlinedButton({ retry(true) }, Modifier.heightIn(min = 48.dp)) { Text("Convert to SDR") }
                    }
                }
            }
        }
    }
}
