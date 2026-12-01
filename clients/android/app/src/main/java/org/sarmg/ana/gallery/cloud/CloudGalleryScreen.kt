package org.sarmg.ana

import android.content.Context
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.ui.draw.clip
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.grid.*
import androidx.compose.material3.*
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.Alignment
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalLocale
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import kotlinx.coroutines.*
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.Locale

// The iOS uploader uses Date.distantPast for a missing PhotoKit capture time.
private fun cloudCaptureInstant(millis: Long): Instant? =
    if (millis == -62_135_769_600_000L) null else Instant.ofEpochMilli(millis)

// Date selection, display and server filters all use UTC calendar days.
internal fun cloudDateBoundary(pickerMillis: Long, endInclusive: Boolean = false): Long {
    val day = Instant.ofEpochMilli(pickerMillis).atZone(ZoneOffset.UTC).toLocalDate()
    return (if (endInclusive) day.plusDays(1) else day).atStartOfDay(ZoneOffset.UTC).toInstant().toEpochMilli()
}
private fun pickerDate(boundary: Long?, exclusiveEnd: Boolean = false): Long? = boundary?.let {
    val day = Instant.ofEpochMilli(it).atZone(ZoneOffset.UTC).toLocalDate()
    (if (exclusiveEnd) day.minusDays(1) else day).atStartOfDay(ZoneOffset.UTC).toInstant().toEpochMilli()
}

@OptIn(ExperimentalMaterial3Api::class, ExperimentalFoundationApi::class)
@Composable
internal fun CloudGalleryScreen(context: Context, profile: String, source: CloudGallerySource,
    onConfigFailure: (String) -> Unit, onDownload: (List<RemoteAsset>) -> Int) {
    val scope = rememberCoroutineScope()
    val api = source.api
    val assets = remember(profile) { mutableStateListOf<RemoteAsset>() }
    val assetIds = remember(profile) { HashSet<String>() }
    var cursor by remember(profile) { mutableStateOf<String?>(null) }
    var started by remember(profile) { mutableStateOf(false) }
    var loading by remember(profile) { mutableStateOf(false) }
    var notice by remember(profile) { mutableStateOf("") }
    var loadError by remember(profile) { mutableStateOf<String?>(null) }
    var trash by remember(profile) { mutableStateOf(false) }
    var discovery by rememberSaveable(profile) { mutableStateOf(PhotoDiscovery.TIMELINE) }
    var today by remember(profile) { mutableStateOf(LocalDate.now(ZoneOffset.UTC)) }
    val mode = if (trash) PhotoDiscovery.TIMELINE else discovery
    var locationAccess by remember { mutableStateOf(hasMediaLocationAccess(context)) }
    val locationPermission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {
        locationAccess = it
    }
    var favorites by remember(profile) { mutableStateOf(false) }
    var albums by remember(profile) { mutableStateOf<List<Pair<String, String>>>(emptyList()) }
    var albumId by remember(profile) { mutableStateOf<String?>(null) }
    var filterMenu by remember { mutableStateOf<String?>(null) }
    var optionsMenu by remember { mutableStateOf(false) }
    val preferences = remember { context.getSharedPreferences("gallery_ui", Context.MODE_PRIVATE) }
    var gridColumns by rememberSaveable(profile) { mutableIntStateOf(preferences.getInt("columns", 3).coerceIn(1, 8)) }
    var timelineByDay by rememberSaveable { mutableStateOf(preferences.getBoolean("timeline_by_day", false)) }
    var filters by remember(profile) { mutableStateOf(CloudFilters()) }
    var tags by remember(profile) { mutableStateOf<List<Pair<String, String>>>(emptyList()) }
    var downloadConfirmation by remember(profile) { mutableStateOf<List<RemoteAsset>?>(null) }
    var devices by remember(profile) { mutableStateOf<List<Pair<String, String>>>(emptyList()) }
    var dateRange by remember { mutableStateOf(false) }
    var generation by remember(profile) { mutableIntStateOf(0) }
    var selectionGeneration by remember(profile) { mutableIntStateOf(0) }
    var selecting by remember(profile) { mutableStateOf(false) }
    var selectingAll by remember(profile) { mutableStateOf(false) }
    var selection by remember(profile) { mutableStateOf<Set<String>>(emptySet()) }
    var selectAllJob by remember(profile) { mutableStateOf<Job?>(null) }
    var selected by remember(profile) { mutableStateOf<Int?>(null) }
    var previewGeneration by remember(profile) { mutableIntStateOf(0) }
    var previewError by remember(profile) { mutableStateOf<String?>(null) }
    var refreshPending by remember(profile) { mutableStateOf(false) }
    var duplicateGroups by remember(profile) { mutableStateOf<org.json.JSONArray?>(null) }
    var downloadNotice by remember(profile) { mutableStateOf("") }
    val hasFilters = favorites || albumId != null || filters != CloudFilters()
    val locale = LocalLocale.current.platformLocale
    val monthFormat = remember(locale) { DateTimeFormatter.ofPattern("uuuu-MM 'UTC'", locale).withZone(ZoneOffset.UTC) }
    val dayFormat = remember(locale) { DateTimeFormatter.ofPattern("uuuu-MM-dd 'UTC'", locale).withZone(ZoneOffset.UTC) }
    fun groupLabel(asset: RemoteAsset): String {
        if (mode == PhotoDiscovery.PLACES) return asset.captureLocation?.label().orEmpty()
        val captured = cloudCaptureInstant(asset.createdAtMs) ?: return "拍摄时间未知"
        val label = (if (mode == PhotoDiscovery.TIMELINE && timelineByDay) dayFormat else monthFormat).format(captured)
        return if (mode == PhotoDiscovery.MEMORIES) "$label · 往年本月" else label
    }
    val groups by remember(assets, mode, timelineByDay, monthFormat, dayFormat) {
        derivedStateOf {
            assets.withIndex().groupBy { groupLabel(it.value) }.entries
                .filter { it.key.isNotEmpty() }
                .sortedByDescending { group -> group.value.maxOf { it.value.createdAtMs } }
        }
    }
    fun resetSelection(end: Boolean = false) {
        selectionGeneration++; selectAllJob?.cancel(); selectingAll = false; selection = emptySet()
        if (end) selecting = false
    }
    fun toggle(asset: RemoteAsset) { if (selectingAll) return; selection = if (asset.id in selection) selection - asset.id else selection + asset.id }
    val seen = remember(profile) { mutableSetOf<String>() }
    suspend fun loadPage(reset: Boolean) {
        if (!reset && (loading || (started && cursor == null))) return
        if (reset) {
            generation++; seen.clear(); assetIds.clear(); assets.clear(); cursor = null; started = false; loadError = null
            today = LocalDate.now(ZoneOffset.UTC)
        }
        val requestGeneration = generation
        val requestCursor = cursor
        val requestTrash = trash; val requestFavorites = favorites; val requestAlbum = albumId
        val requestFilters = (if (requestTrash) PhotoDiscovery.TIMELINE else discovery).filters(filters, today)
        loading = true
        try {
            val page = source.page(requestCursor, requestTrash, requestFavorites, requestAlbum, requestFilters)
            if (requestGeneration != generation) return
            check(page.nextCursor == null || (page.nextCursor != requestCursor && page.nextCursor !in seen)) { "分页游标重复，请重试" }
            page.nextCursor?.let { seen.add(it) }
            assets.addAll(page.items.filter { assetIds.add(it.id) })
            cursor = page.nextCursor; started = true; loadError = null
            notice = if (page.cached) "正在显示离线缓存" else ""
            if (reset) scope.launch {
                // Optional filter metadata must not delay paging or turn a good page into an error.
                suspend fun refreshOptions(read: suspend () -> List<Pair<String, String>>,
                    apply: (List<Pair<String, String>>) -> Unit) {
                    if (requestGeneration != generation) return
                    try {
                        val latest = read()
                        if (requestGeneration == generation) apply(latest)
                    } catch (error: CancellationException) {
                        throw error
                    } catch (_: Exception) {
                        // Keep the last known options while offline.
                    }
                }
                refreshOptions(source::albums) { albums = it }
                refreshOptions(source::devices) { devices = it }
                refreshOptions(source::tags) { tags = it }
            }
        } catch (error: CancellationException) { throw error }
        catch (error: ConfigStorageException) { onConfigFailure(error.message ?: "本地配置不可用") }
        catch (error: Exception) {
            if (requestGeneration == generation) { loadError = error.message ?: "加载失败"; notice = loadError.orEmpty() }
        } finally { if (requestGeneration == generation) loading = false }
    }
    fun load(reset: Boolean) {
        scope.launch { loadPage(reset) }
    }
    fun applyFilter() { filterMenu = null; resetSelection(); load(true) }
    fun selectAll(group: String? = null) {
        if (selectingAll) return
        val stamp = selectionGeneration
        selecting = true; selectingAll = true
        selectAllJob = scope.launch {
            try {
                while (loading) delay(100)
                if (stamp != selectionGeneration) return@launch
                if (!started) {
                    loadPage(true)
                    check(loadError == null) { loadError.orEmpty() }
                }
                while (cursor != null) {
                    if (stamp != selectionGeneration) return@launch
                    val previous = cursor
                    loadPage(false)
                    check(loadError == null && cursor != previous) { loadError ?: "分页游标未前进" }
                }
                if (stamp == selectionGeneration) selection = selection + assets.filter { group == null || groupLabel(it) == group }.map { it.id }
            } catch (error: CancellationException) { throw error }
            catch (error: Exception) { if (stamp == selectionGeneration) notice = error.message ?: "全选失败" }
            finally { if (stamp == selectionGeneration) selectingAll = false }
        }
    }
    fun enqueue(values: List<RemoteAsset>) {
        try {
            val added = onDownload(values)
            if (added > 0) downloadNotice = "已加入下载：$added 项"
        } catch (failure: ConfigStorageException) { onConfigFailure(failure.message ?: "本地配置不可用") }
        catch (failure: CancellationException) { throw failure }
        catch (failure: Exception) { downloadNotice = failure.message ?: "下载入队失败" }
    }
    fun download(values: List<RemoteAsset>) {
        if (values.isEmpty()) return
        downloadConfirmation = values
    }
    fun setPreview(index: Int?) {
        previewGeneration++
        selected = index
        previewError = null
    }
    fun updatePreview(write: () -> Unit) {
        val requestPreview = previewGeneration
        scope.launch {
            try {
                withContext(Dispatchers.IO) { write() }
                if (requestPreview == previewGeneration) setPreview(null)
                refreshPending = true
            } catch (error: CancellationException) { throw error }
            catch (error: Exception) {
                val message = error.message ?: "更新失败"
                if (requestPreview == previewGeneration) previewError = message else notice = message
            }
        }
    }
    LaunchedEffect(source, profile) {
        loadPage(true)
    }
    var foreground by remember { mutableStateOf(true) }
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    DisposableEffect(lifecycle, source) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                foreground = true
                locationAccess = hasMediaLocationAccess(context)
                if (started && !loading && selected == null && !selecting) load(true)
            } else if (event == Lifecycle.Event.ON_PAUSE) foreground = false
        }
        lifecycle.addObserver(observer)
        onDispose { lifecycle.removeObserver(observer) }
    }
    // Synchronization can finish after a preview/selection opens. Preserve the
    // change until the gallery is idle instead of clearing an active pager.
    LaunchedEffect(refreshPending, foreground, loading, selected, selecting) {
        if (refreshPending && foreground && !loading && selected == null && !selecting) {
            refreshPending = false
            load(true)
        }
    }
    LaunchedEffect(source, profile) {
        while (true) {
            delay(30_000)
            if (foreground && !loading && selected == null && !selecting) {
                try {
                    source.synchronize { withContext(Dispatchers.Main.immediate) { refreshPending = true } }
                }
                catch (error: CancellationException) { throw error }
                catch (error: ConfigStorageException) { onConfigFailure(error.message ?: "本地配置不可用") }
                catch (error: Exception) { notice = "图库缓存待同步：${error.message}" }
            }
        }
    }
    Box(Modifier.fillMaxSize()) {
        PullToRefreshBox(isRefreshing = loading && assets.isEmpty(), onRefresh = { if (!selecting) load(true) }) {
            LazyVerticalGrid(columns = GridCells.Fixed(gridColumns), modifier = Modifier.fillMaxSize().testTag("cloud.grid")
                .galleryGridPinch(gridColumns) { gridColumns = it; preferences.edit().putInt("columns", it).apply() },
                contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 64.dp, bottom = if (selecting) 56.dp else 12.dp),
                horizontalArrangement = Arrangement.spacedBy(3.dp), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                if (!trash) item(span = { GridItemSpan(maxLineSpan) }) {
                    SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth().padding(bottom = 8.dp)) {
                        PhotoDiscovery.entries.forEachIndexed { index, page ->
                            SegmentedButton(selected = page == mode, enabled = !selectingAll,
                                onClick = {
                                    if (page != discovery) {
                                        discovery = page; resetSelection(end = true); load(true)
                                    }
                                }, shape = SegmentedButtonDefaults.itemShape(index, PhotoDiscovery.entries.size),
                                modifier = Modifier.testTag("cloud.mode.${page.name.lowercase(Locale.ROOT)}")) {
                                Text(page.title)
                            }
                        }
                    }
                }
                if (mode == PhotoDiscovery.PLACES && !locationAccess) item(span = { GridItemSpan(maxLineSpan) }) {
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        Text("授权后，新备份可记录拍摄地点。", Modifier.weight(1f), style = MaterialTheme.typography.bodySmall)
                        TextButton(onClick = { locationPermission.launch(android.Manifest.permission.ACCESS_MEDIA_LOCATION) }) {
                            Text("授权")
                        }
                    }
                }
                item(span = { GridItemSpan(maxLineSpan) }) {
                    Row(Modifier.fillMaxWidth().padding(bottom = 16.dp), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                        Text("已载入 ${assets.size} 项", Modifier.weight(1f), style = MaterialTheme.typography.titleSmall)
                        if (downloadNotice.isNotBlank()) Text(downloadNotice, Modifier.testTag("cloud.download-notice"), style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant)
                        if (hasFilters) TextButton(shape = AppShapes.control, onClick = { favorites = false; albumId = null; filters = CloudFilters(); resetSelection(); load(true) }) { Text("清除筛选") }
                    }
                }
                if (trash || notice.isNotEmpty()) item(span = { GridItemSpan(maxLineSpan) }) {
                    Text(if (notice.isNotEmpty()) notice else "回收站", style = MaterialTheme.typography.bodySmall)
                }
                if (assets.isEmpty() && !loading) item(span = { GridItemSpan(maxLineSpan) }) {
                    Column(Modifier.fillMaxWidth().padding(vertical = 36.dp), horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(12.dp)) {
                        val empty = when {
                            loadError != null -> "云端图库加载失败"
                            trash -> "回收站为空"
                            hasFilters -> "没有符合条件的照片"
                            mode == PhotoDiscovery.MEMORIES -> "往年这个月没有备份的照片或视频"
                            mode == PhotoDiscovery.PLACES -> "云端媒体还没有拍摄地点"
                            else -> "云端还没有照片"
                        }
                        Text(empty, style = MaterialTheme.typography.titleMedium)
                        if (loadError != null || trash || hasFilters) Button(shape = AppShapes.control, onClick = {
                            if (loadError == null) { trash = false; favorites = false; albumId = null; filters = CloudFilters(); resetSelection() }
                            load(true)
                        }) { Text(if (loadError != null) "重试" else "返回全部照片") }
                    }
                }
                groups.forEach { (month, group) ->
                    item(key = "month-$month", span = { GridItemSpan(maxLineSpan) }) {
                        Row(Modifier.fillMaxWidth().testTag("cloud.month.$month"), verticalAlignment = Alignment.CenterVertically) {
                            Text(month, Modifier.weight(1f).padding(vertical = 10.dp), style = MaterialTheme.typography.titleSmall)
                            if (!selecting && mode == PhotoDiscovery.PLACES) group.first().value.captureLocation?.let { place ->
                                GalleryInlineButton("地图", onClick = { openCaptureLocation(context, place) })
                            }
                            if (selecting) GalleryInlineButton("全选", onClick = { selectAll(month) }, enabled = !selectingAll,
                                modifier = Modifier.testTag("cloud.month-all.$month"))
                        }
                    }
                    items(group, key = { it.value.id }) { indexed ->
                        val asset = indexed.value; val checked = asset.id in selection
                        Box(Modifier.fillMaxWidth().aspectRatio(1f)
                            .testTag("cloud.photo.${asset.id}")
                            .combinedClickable(onClick = { if (selecting) toggle(asset) else setPreview(indexed.index) },
                                onLongClick = { selecting = true; if (!checked) toggle(asset) })
                            .semantics { contentDescription = "${if (asset.mediaKind == "video") "视频" else "照片"}，${asset.resources.firstOrNull { it.role == "primary" }?.filename ?: "未命名媒体"}" }) {
                            // Clipping and selection outline share the image layer, below its badges.
                            RemoteImage(context, api, profile, asset, false, Modifier.fillMaxSize().clip(AppShapes.photo)
                                .then(if (checked) Modifier.border(2.dp, MaterialTheme.colorScheme.primary, AppShapes.photo) else Modifier))
                            if (mode == PhotoDiscovery.MEMORIES &&
                                cloudCaptureInstant(asset.createdAtMs)?.atZone(ZoneOffset.UTC)?.dayOfMonth == today.dayOfMonth) {
                                Text("往年今日", Modifier.align(Alignment.TopStart).padding(5.dp)
                                    .background(Color.Black.copy(alpha = 0.6f), AppShapes.control).padding(horizontal = 7.dp, vertical = 3.dp),
                                    color = Color.White, style = MaterialTheme.typography.labelSmall)
                            }
                            if (asset.mediaKind == "video") Text("▶", Modifier.align(Alignment.BottomStart).padding(5.dp)
                                .background(Color.Black.copy(alpha = 0.6f), CircleShape).padding(horizontal = 7.dp, vertical = 3.dp),
                                color = Color.White, style = MaterialTheme.typography.labelSmall)
                            if (selecting) GallerySelectionButton(checked, { toggle(asset) }, enabled = !selectingAll,
                                modifier = Modifier.align(Alignment.TopEnd), size = if (gridColumns >= 6) 24.dp else 44.dp)
                        }
                    }
                }
                if (cursor != null) item(span = { GridItemSpan(maxLineSpan) }) {
                    LaunchedEffect(cursor, selectingAll) { if (!selectingAll && !loading) load(false) }
                    TextButton(shape = AppShapes.control, onClick = { load(false) }, enabled = !loading && !selectingAll) { Text("加载更多") }
                }
            }
        }
        Row(Modifier.fillMaxWidth().align(Alignment.TopCenter).padding(horizontal = 16.dp, vertical = 8.dp), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
            Box {
                GalleryToolbarButton("筛选", onClick = { filterMenu = "root" }, enabled = !selectingAll, modifier = Modifier.testTag("cloud.filter"))
                DropdownMenu(filterMenu != null, { filterMenu = null }, shape = AppShapes.group) {
                    if (filterMenu != "root") DropdownMenuItem(text = { Text("‹ 返回") }, onClick = { filterMenu = "root" })
                    when (filterMenu) {
                        "root" -> {
                            listOf("albums" to "相册", "types" to "类型", "devices" to "设备", "tags" to "标签", "archived" to "归档", "date" to "日期").forEach { (key, label) ->
                                DropdownMenuItem(text = { Text(label) }, trailingIcon = { Text("›") }, onClick = { filterMenu = key })
                            }
                            DropdownMenuItem(text = { Text("仅收藏") }, trailingIcon = { if (favorites) Text("✓") }, onClick = { favorites = !favorites; applyFilter() })
                            if (hasFilters) DropdownMenuItem(text = { Text("清除筛选") }, onClick = { favorites = false; albumId = null; filters = CloudFilters(); applyFilter() })
                        }
                        "albums" -> (listOf(null to "全部相册") + albums).forEach { (id, name) ->
                            DropdownMenuItem(text = { Text(name) }, trailingIcon = { if (albumId == id) Text("✓") }, onClick = { albumId = id; applyFilter() })
                        }
                        "types" -> listOf(null to "照片和视频", "photo" to "照片", "video" to "视频").forEach { (kind, label) ->
                            DropdownMenuItem(text = { Text(label) }, trailingIcon = { if (filters.kind == kind) Text("✓") }, onClick = { filters = filters.copy(kind = kind); applyFilter() })
                        }
                        "devices" -> (listOf(null to "全部设备") + devices).forEach { (id, name) ->
                            DropdownMenuItem(text = { Text(name) }, trailingIcon = { if (filters.device == id) Text("✓") }, onClick = { filters = filters.copy(device = id); applyFilter() })
                        }
                        "tags" -> (listOf(null to "全部标签") + tags).forEach { (id, name) ->
                            DropdownMenuItem(text = { Text(name) }, trailingIcon = { if (filters.tag == id) Text("✓") }, onClick = { filters = filters.copy(tag = id); applyFilter() })
                        }
                        "archived" -> listOf(null to "全部归档状态", false to "未归档", true to "已归档").forEach { (value, label) ->
                            DropdownMenuItem(text = { Text(label) }, trailingIcon = { if (filters.archived == value) Text("✓") }, onClick = { filters = filters.copy(archived = value); applyFilter() })
                        }
                        "date" -> {
                            DropdownMenuItem(text = { Text("全部日期") }, onClick = { filters = filters.copy(from = null, to = null); applyFilter() })
                            DropdownMenuItem(text = { Text("自定日期范围…") }, onClick = { filterMenu = null; dateRange = true })
                        }
                    }
                }
            }
            Spacer(Modifier.weight(1f))
            GalleryToolbarButton("下载", onClick = {
                if (!selecting) selecting = true
                else if (selection.isNotEmpty()) { download(assets.filter { it.id in selection }) }
            }, enabled = assets.isNotEmpty() && !selectingAll && (!selecting || selection.isNotEmpty()), modifier = Modifier.testTag("cloud.download"))
            if (selecting) {
                GalleryToolbarButton("全选", onClick = { selectAll() }, enabled = !selectingAll, modifier = Modifier.testTag("cloud.select-all"))
                GalleryToolbarButton("取消", onClick = { resetSelection(end = true) }, modifier = Modifier.testTag("cloud.cancel"))
            } else {
                Box {
                    GalleryToolbarButton("更多", onClick = { optionsMenu = true })
                    DropdownMenu(optionsMenu, { optionsMenu = false }, shape = AppShapes.group) {
                        if (mode == PhotoDiscovery.TIMELINE && !trash) {
                            DropdownMenuItem(text = { Text(if (timelineByDay) "时间线按月" else "时间线按天") }, onClick = {
                                optionsMenu = false
                                timelineByDay = !timelineByDay
                                preferences.edit().putBoolean("timeline_by_day", timelineByDay).apply()
                            })
                        }
                        DropdownMenuItem(text = { Text(if (trash) "返回云端" else "打开回收站") }, onClick = { optionsMenu = false; trash = !trash; resetSelection(end = true); load(true) })
                        DropdownMenuItem(text = { Text("查看重复项") }, onClick = {
                            optionsMenu = false
                            if (api != null) scope.launch {
                                try { duplicateGroups = withContext(Dispatchers.IO) { api.duplicateGroups() } }
                                catch (error: CancellationException) { throw error }
                                catch (error: Exception) { notice = error.message ?: "重复项加载失败" }
                            }
                        })
                    }
                }
                GalleryToolbarButton("选择", onClick = { selecting = true }, enabled = assets.isNotEmpty(), modifier = Modifier.testTag("cloud.select"))
            }
        }
        if (loading || selectingAll) LinearProgressIndicator(Modifier.fillMaxWidth().align(Alignment.TopCenter).padding(start = 16.dp, end = 16.dp, top = 56.dp))
        if (selecting) Row(Modifier.fillMaxWidth().align(Alignment.BottomCenter).padding(horizontal = 16.dp, vertical = 12.dp), horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically) {
            Text("已选 ${selection.size} 项", modifier = Modifier.testTag("cloud.selection-count"), style = MaterialTheme.typography.titleSmall)
            if (selection.isNotEmpty()) GalleryInlineButton("清空选择", onClick = { resetSelection() })
        }
    }
    downloadConfirmation?.let { values ->
        AlertDialog(onDismissRequest = { downloadConfirmation = null }, shape = AppShapes.dialog,
            title = { Text("保存 ${values.size} 项主资源到手机？") },
            text = { Text("每项只保存主要照片或视频。Live Photo 的伴随视频、RAW 配对及其他附属原件不会恢复为完整资产。") },
            confirmButton = { TextButton(shape = AppShapes.control, onClick = {
                downloadConfirmation = null; enqueue(values); resetSelection(end = true)
            }) { Text("保存主资源") } },
            dismissButton = { TextButton(shape = AppShapes.control, onClick = { downloadConfirmation = null }) { Text("取消") } })
    }
    if (dateRange) {
        val state = rememberDateRangePickerState(initialSelectedStartDateMillis = pickerDate(filters.from),
            initialSelectedEndDateMillis = pickerDate(filters.to, exclusiveEnd = true))
        DatePickerDialog(onDismissRequest = { dateRange = false }, shape = AppShapes.dialog, confirmButton = {
            TextButton(shape = AppShapes.control, enabled = state.selectedStartDateMillis != null && state.selectedEndDateMillis != null, onClick = {
                filters = filters.copy(from = cloudDateBoundary(state.selectedStartDateMillis!!),
                    to = cloudDateBoundary(state.selectedEndDateMillis!!, endInclusive = true))
                dateRange = false; resetSelection(); load(true)
            }) { Text("应用") }
        }, dismissButton = { TextButton(shape = AppShapes.control, onClick = { dateRange = false }) { Text("取消") } }) {
            DateRangePicker(state, modifier = Modifier.heightIn(max = 520.dp), title = { Text("日期范围", Modifier.padding(24.dp)) }, showModeToggle = false)
        }
    }
    selected?.let { index ->
        api?.let { connection ->
            PhotoViewerScreen(context, connection, profile, assets.toList(), index, onClose = { setPreview(null) },
                errorMessage = previewError, onErrorDismiss = { previewError = null },
                onSave = { asset -> download(listOf(asset)) },
                onFavorite = { asset -> updatePreview { connection.updateAsset(asset.id, favorite = !asset.favorite) } },
                onAction = { asset, operation, tag -> updatePreview {
                    when (operation) {
                        "archive" -> connection.updateAsset(asset.id, archived = !asset.archived)
                        "trash" -> if (asset.trashed) connection.restoreAsset(asset.id) else connection.trashAsset(asset.id)
                        "tag" -> connection.addTag(asset, tag)
                        "remove-tag" -> {
                            val tags = connection.listTags()
                            val existing = (0 until tags.length()).map(tags::getJSONObject)
                                .firstOrNull { it.getString("name") == tag }
                                ?: error("标签不存在")
                            connection.removeTagAsset(existing.getString("tag_id"), asset.id)
                        }
                        "delete" -> connection.deleteAssetPermanently(asset.id)
                    }
                } })
        }
    }
    duplicateGroups?.let { groups ->
        ModalBottomSheet(onDismissRequest = { duplicateGroups = null }, shape = AppShapes.sheet) {
            Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(20.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text("重复项", style = MaterialTheme.typography.titleLarge)
                if (groups.length() == 0) Text("没有检测到内容相同的媒体。")
                for (index in 0 until groups.length()) {
                    val group = groups.getJSONObject(index)
                    val members = group.getJSONArray("assets")
                    ElevatedCard(Modifier.fillMaxWidth(), shape = AppShapes.group) {
                        Column(Modifier.padding(12.dp)) {
                            Text("第 ${index + 1} 组 · ${members.length()} 项", style = MaterialTheme.typography.titleMedium)
                            Text("${group.getLong("content_size")} 字节", style = MaterialTheme.typography.bodySmall)
                            for (member in 0 until members.length()) {
                                val asset = members.getJSONObject(member)
                                Text(asset.optString("source_asset_id", asset.getString("asset_id")), style = MaterialTheme.typography.bodySmall)
                            }
                        }
                    }
                }
                Button(shape = AppShapes.control, onClick = { duplicateGroups = null }, modifier = Modifier.fillMaxWidth()) { Text("完成") }
            }
        }
    }
}
