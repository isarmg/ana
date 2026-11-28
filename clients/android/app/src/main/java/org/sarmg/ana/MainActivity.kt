package org.sarmg.ana

import android.content.Intent
import android.net.Uri
import android.widget.Toast
import android.provider.Settings
import androidx.compose.foundation.clickable
import androidx.compose.foundation.background
import androidx.compose.ui.Alignment
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import android.content.Context
import android.os.Bundle
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.selection.toggleable
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.draw.rotate
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        val config = try {
            SecureConfig(this)
        } catch (failure: ConfigStorageException) {
            setContent { AppTheme {
                ConfigurationUnavailableScreen(failure.message ?: "请检查应用存储和系统密钥") { recreate() }
            } }
            return
        }
        try {
            BackupScheduler.syncAutomatic(this, config)
        } catch (failure: ConfigStorageException) {
            setContent { AppTheme {
                ConfigurationUnavailableScreen(failure.message ?: "本地配置不可用") { recreate() }
            } }
            return
        } catch (failure: Exception) {
            Toast.makeText(this, "后台备份调度失败，请稍后在设置中重试", Toast.LENGTH_LONG).show()
        }
        setContent { AppTheme { AppNavigation(this, config) { recreate() } } }
    }
}

@Composable
internal fun ConfigurationUnavailableScreen(message: String, onRetry: () -> Unit) {
    Surface(Modifier.fillMaxSize()) {
        Column(Modifier.fillMaxSize().padding(24.dp), verticalArrangement = Arrangement.Center,
            horizontalAlignment = Alignment.CenterHorizontally) {
            Text("本地配置不可用", Modifier.testTag("config.unavailable"), style = MaterialTheme.typography.titleLarge)
            Spacer(Modifier.height(16.dp))
            Text(message)
            Spacer(Modifier.height(16.dp))
            Text("原凭据和备份任务已保留。请先检查存储和系统密钥并保留现场；当前开发格式不受支持时，需要明确新安装并重新登录。")
            Spacer(Modifier.height(24.dp))
            Button(onClick = onRetry, modifier = Modifier.testTag("config.retry")) { Text("重新读取") }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun AppNavigation(context: Context, config: SecureConfig, onConfigRetry: () -> Unit) {
    var configFailure by remember { mutableStateOf<String?>(null) }
    val failure = configFailure
    if (failure != null) {
        ConfigurationUnavailableScreen(failure, onConfigRetry)
        return
    }
    var accountRevision by remember { mutableIntStateOf(0) }
    val connectionRead = remember(accountRevision) { readConfiguration { config.connection() } }
    val connection = connectionRead.getOrNull()
    if (connection == null) {
        ConfigurationUnavailableScreen(connectionRead.exceptionOrNull()?.message ?: "本地配置不可用", onConfigRetry)
        return
    }
    var tab by rememberSaveable { mutableIntStateOf(0) }
    val profile = connection.profile
    var account by remember { mutableStateOf(false) }
    var logoutPending by remember { mutableStateOf(false) }
    var logoutNotice by remember { mutableStateOf("") }
    val navigationScope = rememberCoroutineScope()
    val requestLogin: () -> Unit = { if (!logoutPending) account = true }

    fun logout() {
        if (logoutPending) return
        logoutPending = true
        logoutNotice = ""
        navigationScope.launch {
            var committed = false
            try {
                withContext(Dispatchers.IO) { config.logout(connection) }
                committed = true
                DownloadQueue.cancelPending()
                TransferTelemetry.reset()
                accountRevision++
                withContext(Dispatchers.IO) {
                    try {
                        androidx.work.WorkManager.getInstance(context).cancelAllWorkByTag(BackupScheduler.TAG).result.get()
                    } finally {
                        try { BackupApi(connection.server, connection.token).revokeSession() }
                        catch (_: java.io.IOException) { /* Local sign-out works offline. */ }
                    }
                }
            } catch (failure: CancellationException) {
                throw failure
            } catch (failure: ConfigStorageException) {
                configFailure = failure.message ?: "无法保存退出状态"
            } catch (failure: Exception) {
                if (committed) Toast.makeText(context, "已退出登录，后台停止调度未完成", Toast.LENGTH_LONG).show()
                else logoutNotice = failure.message ?: "退出未完成，请重新读取实际状态"
            } finally {
                logoutPending = false
            }
        }
    }

    Scaffold(containerColor = if (tab == 3) settingsBackgroundColor() else MaterialTheme.colorScheme.background, bottomBar = {
        AppTabBar(tab) { tab = it }
    }) { padding ->
        Box(Modifier.fillMaxSize().padding(padding)) {
            key(profile, accountRevision) {
                when (tab) {
                    0 -> LocalGalleryScreen(context, config, profile, onSubmitted = { tab = 2 }, onLogin = requestLogin)
                    1 -> if (connection.token.isBlank()) {
                        Column(Modifier.fillMaxSize(), verticalArrangement = Arrangement.Center,
                            horizontalAlignment = androidx.compose.ui.Alignment.CenterHorizontally) {
                            GalleryEmptyState("登录后查看云端照片", "随时浏览、收藏和下载已备份的媒体。", R.drawable.ic_cloud)
                            Button(shape = AppShapes.control, enabled = !logoutPending, onClick = requestLogin) { Text("登录账户") }
                        }
                    } else CloudGalleryScreen(context, config, profile)
                    2 -> TransfersScreen(context, config, profile)
                    else -> SettingsScreen(context, config, onLogin = requestLogin, onLogout = ::logout,
                        logoutPending = logoutPending, logoutNotice = logoutNotice,
                        onConfigFailure = { configFailure = it }, onConfigRetry = onConfigRetry)
                }
            }
        }
    }
    if (account) AccountDialog(context, config, onDismiss = { account = false },
        onConfigFailure = { configFailure = it }, onLoggedIn = {
        DownloadQueue.cancelPending()
        TransferTelemetry.reset()
        accountRevision++; account = false
    })

}

@Composable
internal fun SettingsScreen(context: Context, config: SecureConfig, onLogin: () -> Unit, onLogout: () -> Unit,
    onConfigFailure: (String) -> Unit, onConfigRetry: () -> Unit, logoutPending: Boolean = false,
    logoutNotice: String = "") {
    val loaded = remember(config) { readConfiguration { config.settingsSnapshot() } }
    val snapshot = loaded.getOrNull()
    if (snapshot == null) {
        val message = loaded.exceptionOrNull()?.message ?: "本地配置不可用，原数据已保留"
        LaunchedEffect(message) { onConfigFailure(message) }
        ConfigurationUnavailableScreen(message, onConfigRetry)
        return
    }
    var preferences by remember(snapshot) { mutableStateOf(snapshot.preferences) }
    val scope = rememberCoroutineScope()
    var albums by remember { mutableStateOf<List<DeviceAlbum>>(emptyList()) }
    var notice by remember { mutableStateOf("") }
    var albumsExpanded by remember { mutableStateOf(false) }
    var cacheLimit by remember { mutableIntStateOf(RemoteImageCache.limit(context)) }
    fun loadAlbums() { scope.launch { albums = withContext(Dispatchers.IO) { if (LocalCatalog.hasAccess(context)) runCatching { DeviceAlbums.list(context) }.getOrDefault(emptyList()) else emptyList() } } }
    fun applyPreferences(updated: SecureConfig.BackupPreferences) {
        try {
            val constraintsChanged = updated.wifi != preferences.wifi || updated.charging != preferences.charging
            config.saveBackupPreferences(snapshot.connection, updated)
            preferences = updated
            BackupScheduler.syncAutomatic(context, snapshot.copy(preferences = updated), restart = constraintsChanged)
            notice = when {
                updated.auto && !updated.photos && !updated.videos -> "自动备份已开启，请至少选择一种媒体类型"
                updated.auto && !updated.camera && updated.albums.isEmpty() -> "自动备份已开启，请选择自动备份相册"
                else -> "备份偏好已生效"
            }
        } catch (failure: ConfigStorageException) {
            onConfigFailure(failure.message ?: "备份偏好保存结果无法确认，请重新读取实际状态")
        } catch (failure: Exception) {
            notice = failure.message ?: "备份偏好保存或应用失败，请重新读取实际状态"
        }
    }
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    DisposableEffect(lifecycle) {
        val observer = LifecycleEventObserver { _, event -> if (event == Lifecycle.Event.ON_RESUME) loadAlbums() }
        lifecycle.addObserver(observer)
        onDispose { lifecycle.removeObserver(observer) }
    }
    LazyColumn(Modifier.fillMaxSize().background(settingsBackgroundColor()).testTag("settings.list"),
        contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 20.dp, bottom = 16.dp),
        verticalArrangement = Arrangement.spacedBy(24.dp)) {
        item {
            SettingsGroup("账户") {
                Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp).heightIn(min = 60.dp), verticalAlignment = Alignment.CenterVertically) {
                    Row(Modifier.weight(1f).clickable(enabled = !logoutPending, onClick = onLogin).padding(vertical = 12.dp),
                        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        Icon(painterResource(R.drawable.ic_account), null, Modifier.size(24.dp), tint = MaterialTheme.colorScheme.primary)
                        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            Text(if (snapshot.connection.token.isBlank()) "尚未登录" else snapshot.connection.username.ifBlank { "账户已登录" }, style = MaterialTheme.typography.titleMedium, color = MaterialTheme.colorScheme.primary)
                            if (snapshot.connection.server.isNotEmpty()) Text(snapshot.connection.server, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            if (snapshot.connection.token.isNotBlank()) Text("切换账户", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.primary)
                        }
                    }
                    if (snapshot.connection.token.isNotBlank()) {
                        TextButton(shape = AppShapes.control, enabled = !logoutPending, onClick = onLogout) {
                            Text("退出", color = MaterialTheme.colorScheme.error)
                        }
                    }
                }
                if (logoutNotice.isNotEmpty()) Text(logoutNotice, Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
                    style = MaterialTheme.typography.bodySmall)
            }
        }
        item {
            SettingsGroup("照片访问") {
                SettingsAction("照片权限设置") {
                    context.startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:${context.packageName}")))
                }
            }
        }
        item {
            SettingsGroup("备份偏好") {
                SettingToggle("自动备份", preferences.auto) { applyPreferences(preferences.copy(auto = it)) }; SettingsDivider()
                SettingToggle("仅 Wi-Fi 上传", preferences.wifi) { applyPreferences(preferences.copy(wifi = it)) }; SettingsDivider()
                SettingToggle("后台仅充电时运行", preferences.charging) { applyPreferences(preferences.copy(charging = it)) }; SettingsDivider()
                SettingToggle("自动备份照片", preferences.photos) { applyPreferences(preferences.copy(photos = it)) }; SettingsDivider()
                SettingToggle("自动备份视频", preferences.videos) { applyPreferences(preferences.copy(videos = it)) }
            }
        }
        item {
            SettingsGroup {
                Row(Modifier.fillMaxWidth().clickable { albumsExpanded = !albumsExpanded }.padding(horizontal = 16.dp).heightIn(min = 52.dp),
                    verticalAlignment = Alignment.CenterVertically) {
                    Text("自动备份相册", Modifier.weight(1f), color = MaterialTheme.colorScheme.primary, style = MaterialTheme.typography.bodyLarge)
                    Icon(painterResource(R.drawable.ic_expand_more), null, Modifier.size(20.dp).rotate(if (albumsExpanded) 180f else 0f), tint = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                if (albumsExpanded) {
                    SettingsDivider()
                    SettingsAction("选择可访问的相册") { loadAlbums() }; SettingsDivider()
                    SettingToggle("仅相机目录", preferences.camera) { applyPreferences(preferences.copy(camera = it)) }
                    if (!preferences.camera) albums.forEach { album ->
                        SettingsDivider()
                        SettingToggle("${album.name}（${album.count} 项）", album.id in preferences.albums) { enabled ->
                            val selected = if (enabled) preferences.albums + album.id else preferences.albums - album.id
                            applyPreferences(preferences.copy(albums = selected))
                        }
                    }
                }
            }
        }
        if (notice.isNotEmpty() && notice != "备份偏好已生效") item { Text(notice, Modifier.padding(horizontal = 16.dp), style = MaterialTheme.typography.bodySmall) }
        item {
            SettingsGroup("浏览缓存") {
                Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp).heightIn(min = 52.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text("磁盘缓存：$cacheLimit MiB", Modifier.weight(1f), style = MaterialTheme.typography.bodyLarge)
                    Surface(shape = AppShapes.compact, color = MaterialTheme.colorScheme.secondaryContainer) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            IconButton(enabled = cacheLimit > 64, onClick = {
                                cacheLimit -= 64
                                scope.launch { RemoteImageCache.setLimit(context, cacheLimit) }
                            }, modifier = Modifier.size(40.dp).testTag("settings.cache.decrease")) { Text("−", style = MaterialTheme.typography.titleLarge) }
                            Box(Modifier.width(1.dp).height(18.dp).background(MaterialTheme.colorScheme.outlineVariant))
                            IconButton(enabled = cacheLimit < 1024, onClick = {
                                cacheLimit += 64
                                scope.launch { RemoteImageCache.setLimit(context, cacheLimit) }
                            }, modifier = Modifier.size(40.dp).testTag("settings.cache.increase")) { Text("+", style = MaterialTheme.typography.titleLarge) }
                        }
                    }
                }
                SettingsDivider()
                SettingsAction("清空浏览缓存") { scope.launch { withContext(Dispatchers.IO) { RemoteImageCache.clear(context) }; notice = "浏览图片缓存已清空" } }
            }
        }
    }
}

@Composable
private fun SettingToggle(label: String, value: Boolean, changed: (Boolean) -> Unit) {
    Row(Modifier.fillMaxWidth().toggleable(value = value, role = Role.Switch, onValueChange = changed).padding(horizontal = 16.dp).heightIn(min = 52.dp),
        horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
        Text(label, Modifier.weight(1f), style = MaterialTheme.typography.bodyLarge)
        Switch(value, onCheckedChange = null, thumbContent = { Spacer(Modifier.size(24.dp)) }, colors = SwitchDefaults.colors(checkedTrackColor = Color(0xFF34C759), checkedThumbColor = Color.White,
            uncheckedTrackColor = MaterialTheme.colorScheme.surfaceVariant, uncheckedBorderColor = Color.Transparent, uncheckedThumbColor = Color.White))
    }
}

@Composable
private fun SettingsGroup(title: String? = null, content: @Composable ColumnScope.() -> Unit) {
    Column {
        if (title != null) Text(title, Modifier.padding(start = 16.dp, bottom = 8.dp), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Surface(shape = AppShapes.group, color = MaterialTheme.colorScheme.surfaceContainerLow, modifier = Modifier.fillMaxWidth()) {
            Column(content = content)
        }
    }
}

@Composable
private fun SettingsDivider() { HorizontalDivider(Modifier.padding(start = 16.dp), thickness = 0.5.dp, color = MaterialTheme.colorScheme.outlineVariant) }

@Composable
private fun SettingsAction(label: String, onClick: () -> Unit) {
    Box(Modifier.fillMaxWidth().clickable(onClick = onClick).padding(horizontal = 16.dp, vertical = 14.dp)) {
        Text(label, color = MaterialTheme.colorScheme.primary, style = MaterialTheme.typography.bodyLarge)
    }
}
