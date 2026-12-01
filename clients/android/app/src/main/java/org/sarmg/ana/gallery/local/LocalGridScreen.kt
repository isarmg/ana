package org.sarmg.ana

import android.database.ContentObserver
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore
import android.view.WindowManager
import android.content.Context
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.grid.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.Modifier
import androidx.compose.ui.Alignment
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import kotlinx.coroutines.Job
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.isActive
import kotlinx.coroutines.delay
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import kotlin.math.roundToInt
import kotlinx.coroutines.withContext
import org.json.JSONObject

private data class LocalGalleryQuery(val profile: String, val album: String?, val kind: String?, val unbacked: Boolean)

internal fun observeGalleryResumes(lifecycle: Lifecycle, onResume: () -> Unit): LifecycleEventObserver {
    var catchingUp = true
    val observer = LifecycleEventObserver { _, event ->
        if (!catchingUp && event == Lifecycle.Event.ON_RESUME) onResume()
    }
    // The initial composition handles loading; registration may replay the current RESUMED state.
    lifecycle.addObserver(observer)
    catchingUp = false
    return observer
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun LocalGalleryScreen(context: Context, config: SecureConfig, connection: SecureConfig.Connection,
    onSubmitted: () -> Unit, onLogin: () -> Unit, onConfigFailure: (String) -> Unit) {
    val profile = connection.profile
    val scope = rememberCoroutineScope()
    var directory by remember(profile) { mutableStateOf(LocalGalleryDirectory()) }
    val details = remember(profile) { LocalGalleryDetails() }
    val gridState = rememberLazyGridState()
    val selectionState = remember(profile) { LocalGallerySelection<JSONObject> { it.getString("source_id") } }
    var entryGeneration by remember(profile) { mutableIntStateOf(0) }
    var previewGeneration by remember(profile) { mutableIntStateOf(0) }
    val galleryPreferences = remember { context.getSharedPreferences("gallery_ui", Context.MODE_PRIVATE) }
    var gridColumns by rememberSaveable(profile) { mutableIntStateOf(galleryPreferences.getInt("columns", 3).coerceIn(1, 8)) }
    var albums by remember(profile) { mutableStateOf(LocalCatalog.cachedAlbums(context, profile)) }
    var album by remember(profile) { mutableStateOf<String?>(null) }
    var kind by remember(profile) { mutableStateOf<String?>(null) }
    var unbacked by remember(profile) { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    var notice by remember { mutableStateOf("") }
    var preview by remember { mutableStateOf<JSONObject?>(null) }
    var menu by remember { mutableStateOf(false) }
    var loadedQuery by remember(profile) { mutableStateOf<LocalGalleryQuery?>(null) }
    var displayedAccess by remember(profile) { mutableStateOf<MediaAccess?>(null) }
    var queuedRefresh by remember { mutableStateOf(false) }
    var queuedScan by remember { mutableStateOf(false) }
    val hasFilters = album != null || kind != null || unbacked
    val needsLogin = connection.token.isBlank()
    val density = LocalDensity.current.density
    val thumbnailSize = (((LocalConfiguration.current.screenWidthDp - 32) * density / gridColumns / 64).roundToInt() * 64).coerceIn(64, 512)
    fun resetSelection() {
        selectionState.reset(); entryGeneration++; previewGeneration++
    }
    fun setPreview(row: JSONObject?) {
        if (row == null) previewGeneration++
        preview = row
    }
    fun toggle(row: JSONObject) {
        selectionState.toggle(row)
    }
    fun clearDisplayedDirectory() {
        directory = LocalGalleryDirectory()
        details.clear()
        loadedQuery = null
        displayedAccess = null
    }
    fun clearAuthorizedMedia() {
        clearDisplayedDirectory()
        LocalThumbnailCache.invalidate()
        albums = emptyMap()
        resetSelection()
        setPreview(null)
    }
    fun finishOperation(active: Boolean, refresh: (Boolean) -> Unit) {
        busy = false
        if (active && queuedRefresh) {
            val pendingScan = queuedScan
            queuedRefresh = false
            queuedScan = false
            refresh(pendingScan)
        }
    }
    fun load(scan: Boolean = false) {
        val query = LocalGalleryQuery(profile, album, kind, unbacked)
        val changingFilter = query != loadedQuery
        if (changingFilter && loadedQuery != null) {
            clearDisplayedDirectory()
            setPreview(null)
        }
        if (busy) {
            if (scan) displayedAccess?.let { displayed ->
                // A partial selection may change before its permission flags do.
                val current = MediaAccess.read(context)
                if (current != displayed || !current.photos || !current.videos) clearAuthorizedMedia()
            }
            queuedRefresh = true; queuedScan = queuedScan || scan
            return
        }
        if (changingFilter) entryGeneration++
        busy = true
        scope.launch {
            try {
                val access = MediaAccess.read(context)
                if (!access.any) {
                    clearAuthorizedMedia()
                    notice = ""
                    return@launch
                }
                val fullAccess = access.photos && access.videos
                fun stillAuthorized(): Boolean {
                    if (MediaAccess.read(context) == access && (fullAccess || !queuedScan)) return true
                    clearAuthorizedMedia()
                    queuedRefresh = true
                    queuedScan = true
                    return false
                }
                val h = withContext(Dispatchers.IO) { TransferStore.open(context, profile).handle }
                suspend fun readDirectory(authorizedSources: Set<String>? = null): Boolean {
                    repeat(2) { attempt ->
                        val next = withContext(Dispatchers.IO) { LocalCatalog.directory(h, query.album, query.kind, query.unbacked) }
                        if (!stillAuthorized()) return false
                        if (query != LocalGalleryQuery(profile, album, kind, unbacked)) { queuedRefresh = true; return false }
                        if (next != null) {
                            if (authorizedSources != null && next.entries.any { it.id !in authorizedSources }) {
                                notice = "图库访问范围已改变，请重新进入图库"
                                return false
                            }
                            directory = next; details.clear(); loadedQuery = query; displayedAccess = access; notice = ""
                            return true
                        }
                        if (attempt == 0) delay(150)
                    }
                    notice = "图库正在更新，请稍后刷新"
                    return true
                }
                // Keep the current directory during a scan when this authorized query is already visible.
                val deferDirectory = scan && fullAccess && loadedQuery == query && displayedAccess == access
                if (fullAccess) {
                    if (!deferDirectory && !readDirectory()) return@launch
                } else {
                    directory = LocalGalleryDirectory(); details.clear(); LocalThumbnailCache.invalidate()
                    entryGeneration++
                }
                if (changingFilter) gridState.requestScrollToItem(0)
                if (scan || !fullAccess) {
                    val catalog = try {
                        withContext(Dispatchers.IO) { LocalCatalog.refresh(context, h, profile) }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        if (!stillAuthorized()) return@launch
                        throw e
                    }
                    if (!stillAuthorized()) return@launch
                    if (catalog != null) {
                        albums = catalog.albums
                        selectionState.values = selectionState.values.filterKeys { it in catalog.sources }
                        val previewId = preview?.getString("source_id")
                        if (previewId != null && previewId !in catalog.sources) setPreview(null)
                        LocalThumbnailCache.invalidate(catalog.changes)
                    }
                    // A native receipt can change the unbacked filter even when MediaStore did not change.
                    if (deferDirectory || catalog != null) {
                        readDirectory(if (fullAccess) null else checkNotNull(catalog).sources)
                    }
                }
            } catch (e: CancellationException) { throw e
            } catch (e: Exception) { notice = e.message ?: "图库读取失败" } finally {
                finishOperation(isActive) { load(scan = it) }
            }
        }
    }
    fun selectScope(day: String? = null) {
        val query = LocalGalleryQuery(profile, album, kind, unbacked)
        if (!selectionState.active || busy || loadedQuery != query || !LocalCatalog.hasAccess(context)) return
        busy = true
        val generation = selectionState.generation
        val entries = if (day == null) directory.entries else directory.days[day].orEmpty()
        scope.launch {
            try {
                if (generation != selectionState.generation) return@launch
                selectionState.selectScope(isCurrentQuery = {
                    query == LocalGalleryQuery(profile, album, kind, unbacked) && LocalCatalog.hasAccess(context)
                }) {
                    withContext(Dispatchers.IO) {
                        val h = TransferStore.open(context, profile).handle
                        entries.chunked(1000).flatMap { LocalCatalog.items(h, it.map { entry -> entry.id }) }
                    }
                }
            } catch (e: CancellationException) { throw e
            } catch (e: Exception) {
                if (selectionState.active && generation == selectionState.generation && query == LocalGalleryQuery(profile, album, kind, unbacked)) notice = e.message ?: "选择失败"
            } finally {
                finishOperation(isActive) { load(scan = it) }
            }
        }
    }
    fun openEntry(entry: LocalGalleryEntry, select: Boolean = selectionState.active) {
        val query = LocalGalleryQuery(profile, album, kind, unbacked)
        if (loadedQuery != query) return
        // Preview taps supersede one another; independent selection taps do not.
        if (!select) previewGeneration++
        // A selection intent owns the UI even while its details are still loading.
        if (select) {
            selectionState.active = true
            selectionState.invalidate()
        }
        val previewRequest = previewGeneration
        val generation = entryGeneration
        scope.launch {
            try {
                val row = details.resolve(context, profile, entry)
                if (generation != entryGeneration || query != LocalGalleryQuery(profile, album, kind, unbacked) ||
                    !LocalCatalog.hasAccess(context)) return@launch
                if (select) toggle(row)
                else if (previewRequest == previewGeneration && !selectionState.active) setPreview(row)
            } catch (e: CancellationException) { throw e
            } catch (e: Exception) {
                if (generation == entryGeneration && query == LocalGalleryQuery(profile, album, kind, unbacked) &&
                    (select || (previewRequest == previewGeneration && !selectionState.active))) notice = e.message ?: "读取失败"
            }
        }
    }
    fun submitBackup() {
        if (needsLogin) { onLogin(); return }
        if (selectionState.values.isEmpty()) { selectionState.active = true; return }
        val selectedRows = selectionState.values.values.toList()
        val generation = selectionState.generation
        busy = true
        scope.launch {
            try {
                withContext(Dispatchers.IO) {
                    LocalCatalog.persist(TransferStore.open(context, profile).handle, selectedRows)
                    BackupScheduler.enqueueNow(context, config, connection)
                }
                // The saved batch still runs, but Cancel/new choices own the current UI.
                if (generation == selectionState.generation) { resetSelection(); onSubmitted() }
            } catch (e: CancellationException) {
                throw e
            } catch (e: ConfigStorageException) {
                onConfigFailure(e.message ?: "本地配置不可用")
            } catch (e: Exception) {
                if (generation == selectionState.generation) notice = e.message ?: "提交失败"
            } finally {
                finishOperation(isActive) { load(scan = it) }
            }
        }
    }
    val permission = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { load(scan = true) }
    val refresh by rememberUpdatedState(newValue = { load(scan = true) })
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    DisposableEffect(lifecycle, profile) {
        val observer = observeGalleryResumes(lifecycle) { refresh() }
        var refreshJob: Job? = null
        val mediaObserver = object : ContentObserver(Handler(Looper.getMainLooper())) {
            override fun onChange(selfChange: Boolean) {
                refreshJob?.cancel()
                refreshJob = scope.launch { delay(300); refresh() }
            }
        }
        context.contentResolver.registerContentObserver(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, true, mediaObserver)
        context.contentResolver.registerContentObserver(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, true, mediaObserver)
        onDispose {
            lifecycle.removeObserver(observer)
            context.contentResolver.unregisterContentObserver(mediaObserver)
            refreshJob?.cancel()
        }
    }
    LaunchedEffect(profile) {
        val permissionsState = context.getSharedPreferences("photo_access_ui", Context.MODE_PRIVATE)
        if (!LocalCatalog.hasAccess(context) && !permissionsState.getBoolean("requested", false)) {
            permissionsState.edit().putBoolean("requested", true).apply()
            permission.launch(MediaAccess.permissions())
        } else load(scan = true)
    }
    LaunchedEffect(directory, gridState, thumbnailSize) {
        val effectDirectory = directory
        snapshotFlow { gridState.layoutInfo.visibleItemsInfo.mapNotNull { effectDirectory.positions[it.key] } }
            .distinctUntilChanged().collectLatest { visible ->
                if (effectDirectory.entries.isEmpty()) return@collectLatest
                val first = visible.minOrNull() ?: 0
                val last = visible.maxOrNull() ?: minOf(23, effectDirectory.entries.lastIndex)
                try {
                    details.warm(context, profile, effectDirectory, first, last)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    notice = e.message ?: "图库详情读取失败"
                }
                val nearby = effectDirectory.entries.subList((first - 12).coerceAtLeast(0), (last + 37).coerceAtMost(effectDirectory.entries.size))
                LocalThumbnailCache.prefetch(context, nearby, thumbnailSize)
            }
    }
    Box(Modifier.fillMaxSize()) {
        LazyVerticalGrid(GridCells.Fixed(gridColumns), Modifier.fillMaxSize().testTag("gallery.grid").galleryGridPinch(gridColumns) { columns ->
                if (columns != gridColumns) { gridColumns = columns; galleryPreferences.edit().putInt("columns", columns).apply() }
            },
            state = gridState,
            contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 64.dp, bottom = 12.dp),
            horizontalArrangement = Arrangement.spacedBy(3.dp), verticalArrangement = Arrangement.spacedBy(3.dp)) {
            item(span = { GridItemSpan(maxLineSpan) }) {
                Row(Modifier.fillMaxWidth().padding(bottom = 16.dp), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text("共 ${directory.entries.size} 项", Modifier.testTag("gallery.loaded-count"), style = MaterialTheme.typography.titleSmall)
                    if (selectionState.active) Text("已选 ${selectionState.values.size} 项", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    Spacer(Modifier.weight(1f))
                    if (hasFilters) GalleryInlineButton("清除筛选", onClick = { album = null; kind = null; unbacked = false; load() })
                }
            }
            if (notice.isNotEmpty()) item(span = { GridItemSpan(maxLineSpan) }) {
                Text(notice, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
            }
            if (directory.entries.isEmpty() && !busy) item(span = { GridItemSpan(maxLineSpan) }) {
                Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally) {
                    GalleryEmptyState(if (hasFilters) "没有符合条件的照片" else "这里还没有照片",
                        if (hasFilters) "清除筛选后查看全部可访问的媒体。" else "授权访问照片或视频后，可在这里浏览和备份。", R.drawable.ic_photo_library)
                    if (!hasFilters) Text("请在“设置 → 照片权限设置”中授权访问照片。", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    if (hasFilters) TextButton(shape = AppShapes.control, onClick = { album = null; kind = null; unbacked = false; load() }) { Text("清除筛选") }
                }
            }
            items(directory.grid, key = { it.key }, span = { if (it is LocalGalleryGridItem.Day) GridItemSpan(maxLineSpan) else GridItemSpan(1) },
                contentType = { if (it is LocalGalleryGridItem.Day) "day" else "media" }) { item ->
                when (item) {
                    is LocalGalleryGridItem.Day -> Row(Modifier.fillMaxWidth().padding(vertical = 10.dp), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                        Text("${item.day} UTC", Modifier.testTag("gallery.date.${item.day}"), style = MaterialTheme.typography.titleSmall)
                        if (selectionState.active) GalleryInlineButton("全选", enabled = !busy, onClick = { selectScope(item.day) })
                    }
                    is LocalGalleryGridItem.Media -> {
                        val entry = item.entry
                        val row = details.rows[entry.id]
                        val checked = entry.id in selectionState.values
                        val status = row?.optString("backup_state") ?: "unknown"
                        val badge = when (status) { "complete" -> "✓"; "queued", "uploading" -> "↑"; "failed", "original_complete" -> "!"; else -> null }
                        Box(Modifier.fillMaxWidth().testTag("gallery.photo.${entry.id}").aspectRatio(1f)
                            .combinedClickable(onClick = { openEntry(entry) }, onLongClick = { if (!checked) openEntry(entry, select = true) else selectionState.active = true })
                            .semantics { contentDescription = "${if (entry.kind == "video") "视频" else "照片"}，${entry.name}" }) {
                            // Only the image is clipped; corner badges keep their full visible area.
                            LocalMediaImage(context, entry.id, entry.name, entry.kind, entry.modified, false,
                                Modifier.fillMaxSize().clip(AppShapes.photo)
                                    .border(if (checked) 2.dp else 0.dp, if (checked) MaterialTheme.colorScheme.primary else Color.Transparent, AppShapes.photo),
                                thumbnailSize)
                            if (entry.kind == "video") Text("▶", Modifier.align(Alignment.BottomStart).padding(5.dp)
                                .background(Color.Black.copy(alpha = 0.6f), CircleShape).padding(horizontal = 7.dp, vertical = 3.dp),
                                color = Color.White, style = MaterialTheme.typography.labelSmall)
                            if (badge != null) Text(badge, Modifier.align(Alignment.BottomEnd).padding(5.dp)
                                .background(Color.Black.copy(alpha = 0.6f), CircleShape).padding(horizontal = 7.dp, vertical = 3.dp)
                                .semantics { contentDescription = LocalCatalog.status(status) }, color = Color.White, style = MaterialTheme.typography.labelSmall)
                            if (row?.optBoolean("excluded") == true) Text("⊘", Modifier.align(Alignment.TopStart).padding(5.dp)
                                .background(Color.Black.copy(alpha = 0.6f), CircleShape).padding(horizontal = 7.dp, vertical = 3.dp)
                                .semantics { contentDescription = "自动备份已排除" }, color = Color.White, style = MaterialTheme.typography.labelSmall)
                            if (selectionState.active) GallerySelectionButton(checked, { openEntry(entry, select = true) }, Modifier.align(Alignment.TopEnd)
                                .semantics { contentDescription = "选择 ${entry.name}" }, size = if (gridColumns >= 6) 24.dp else 44.dp)
                        }
                    }
                }
            }
        }
        Row(Modifier.fillMaxWidth().align(Alignment.TopCenter).padding(horizontal = 16.dp, vertical = 8.dp), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
            Box {
                GalleryToolbarButton("筛选", enabled = !busy, onClick = { menu = true }, modifier = Modifier.testTag("gallery.filter"))
                DropdownMenu(menu, { menu = false }, shape = AppShapes.group) {
                    DropdownMenuItem(text = { Text("全部相册") }, onClick = { album = null; menu = false; load() })
                    albums.forEach { (id, name) -> DropdownMenuItem(text = { Text(name) }, onClick = { album = id; menu = false; load() }) }
                    HorizontalDivider()
                    listOf(null to "照片和视频", "photo" to "仅照片", "video" to "仅视频").forEach { (value, title) ->
                        DropdownMenuItem(text = { Text(title) }, trailingIcon = { if (kind == value) Text("✓") },
                            onClick = { kind = value; menu = false; load() })
                    }
                    HorizontalDivider()
                    DropdownMenuItem(text = { Text("仅未备份 / 待确认") }, trailingIcon = { if (unbacked) Text("✓") },
                        onClick = { unbacked = !unbacked; menu = false; load() })
                }
            }
            Spacer(Modifier.weight(1f))
            GalleryToolbarButton("备份", onClick = ::submitBackup, enabled = !busy, modifier = Modifier.testTag("gallery.backup"))
            if (selectionState.active) {
                GalleryToolbarButton("全选", onClick = { selectScope() }, enabled = !busy, modifier = Modifier.testTag("gallery.select-all"))
                GalleryToolbarButton("取消", onClick = { resetSelection() }, modifier = Modifier.testTag("gallery.cancel"))
            } else GalleryToolbarButton("选择", onClick = { selectionState.active = true }, modifier = Modifier.testTag("gallery.select"))
        }
        if (busy) LinearProgressIndicator(Modifier.fillMaxWidth().align(Alignment.TopCenter)
            .padding(start = 16.dp, end = 16.dp, top = 56.dp).testTag("gallery.loading"))
    }

    preview?.let { row ->
        if (row.getString("media_kind") == "video") FullScreenPhotoDialog(onClose = { setPreview(null) }) {
            LocalVideo(Uri.parse(row.getString("source_id")), Modifier.fillMaxSize(),
                onClose = { setPreview(null) }, backupSelected = row.getString("source_id") in selectionState.values,
                onBackup = { selectionState.active = true; toggle(row) })
        } else {
            val sourceId = row.getString("source_id")
            val previewName = directory.positions[sourceId]?.let { directory.entries[it].name }
                ?: row.getString("name")
            var previewMenu by remember(sourceId) { mutableStateOf(false) }
            val windows = context.getSystemService(WindowManager::class.java)
            fun windowSize() = windows?.currentWindowMetrics?.bounds?.let { IntSize(it.width(), it.height()) }
            val openedSize = remember(sourceId) { windowSize() }
            fun closePhoto() {
                val currentSize = windowSize()
                if (openedSize != null && currentSize != null && currentSize != openedSize) {
                    val index = directory.grid.indexOfFirst { it.key == sourceId }
                    // A summary and an optional notice precede the media grid.
                    val headers = if (notice.isEmpty()) 1 else 2
                    if (index >= 0) gridState.requestScrollToItem(index + headers)
                }
                setPreview(null)
            }
            FullScreenPhotoDialog(onClose = ::closePhoto) {
                Box(Modifier.fillMaxSize()) {
                    ZoomablePhotoFrame(onTap = ::closePhoto, onLongPress = { previewMenu = true }) { imageModifier ->
                        LocalImage(context, row, true, imageModifier, name = previewName)
                    }
                    DropdownMenu(expanded = previewMenu, onDismissRequest = { previewMenu = false }, shape = AppShapes.group) {
                        DropdownMenuItem(text = { Text(if (row.getString("source_id") in selectionState.values) "取消选择" else "选择备份") }, onClick = {
                            previewMenu = false; selectionState.active = true; toggle(row); closePhoto()
                        })
                        DropdownMenuItem(text = { Text(if (row.getBoolean("excluded")) "恢复自动备份" else "不再自动备份此项目") }, onClick = {
                            previewMenu = false
                            scope.launch {
                                try {
                                    withContext(Dispatchers.IO) { TransferStore.gallery(TransferStore.open(context, profile).handle, "exclude", JSONObject()
                                        .put("source_id", row.getString("source_id")).put("excluded", !row.getBoolean("excluded"))) }
                                    setPreview(null); load()
                                } catch (e: CancellationException) { throw e
                                } catch (e: Exception) { notice = e.message ?: "操作失败" }
                            }
                        })
                    }
                }
            }
        }
    }
}
