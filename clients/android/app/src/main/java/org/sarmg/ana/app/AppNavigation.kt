package org.sarmg.ana

import android.content.Context
import android.widget.Toast
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun AppNavigation(context: Context, config: SecureConfig, initialSnapshot: SecureConfig.SettingsSnapshot,
    onConfigRetry: () -> Unit) {
    var configFailure by remember { mutableStateOf<String?>(null) }
    val failure = configFailure
    if (failure != null) {
        ConfigurationUnavailableScreen(failure, onConfigRetry)
        return
    }
    var accountRevision by remember { mutableIntStateOf(0) }
    var snapshot by remember(config) { mutableStateOf(initialSnapshot) }
    val connection = snapshot.connection
    var tab by rememberSaveable { mutableIntStateOf(0) }
    val profile = connection.profile
    var account by remember { mutableStateOf(false) }
    var logoutPending by remember { mutableStateOf(false) }
    var logoutNotice by remember { mutableStateOf("") }
    val navigationScope = rememberCoroutineScope()
    val onConfigFailure: (String) -> Unit = { if (configFailure == null) configFailure = it }

    fun refreshConfiguration(accountChanged: Boolean = false): Boolean {
        if (configFailure != null) return false
        val loaded = try { config.settingsSnapshot() }
        catch (failure: ConfigStorageException) {
            onConfigFailure(failure.message ?: "本地配置不可用")
            return false
        }
        if (accountChanged || loaded.connection != snapshot.connection) accountRevision++
        snapshot = loaded
        return true
    }

    // Recheck durable configuration at UI entry points. Ordinary page recomposition uses the snapshot.
    fun selectTab(next: Int) {
        if (next != tab && refreshConfiguration()) tab = next
    }
    val requestLogin: () -> Unit = { if (!logoutPending && refreshConfiguration()) account = true }
    val checkOnResume by rememberUpdatedState(newValue = { refreshConfiguration() })
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    DisposableEffect(lifecycle) {
        var resumedOnce = false
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                if (resumedOnce) checkOnResume()
                resumedOnce = true
            }
        }
        lifecycle.addObserver(observer)
        onDispose { lifecycle.removeObserver(observer) }
    }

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
                refreshConfiguration(accountChanged = true)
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
                onConfigFailure(failure.message ?: "无法保存退出状态")
            } catch (failure: Exception) {
                if (committed) Toast.makeText(context, "已退出登录，后台停止调度未完成", Toast.LENGTH_LONG).show()
                else logoutNotice = failure.message ?: "退出未完成，请重新读取实际状态"
            } finally {
                logoutPending = false
            }
        }
    }

    Scaffold(containerColor = if (tab == 3) settingsBackgroundColor() else MaterialTheme.colorScheme.background, bottomBar = {
        AppTabBar(tab, ::selectTab)
    }) { padding ->
        Box(Modifier.fillMaxSize().padding(padding)) {
            key(profile, accountRevision) {
                when (tab) {
                    0 -> LocalGalleryScreen(context, config, connection, onSubmitted = { selectTab(2) },
                        onLogin = requestLogin, onConfigFailure = onConfigFailure)
                    1 -> if (connection.token.isBlank()) {
                        Column(Modifier.fillMaxSize(), verticalArrangement = Arrangement.Center,
                            horizontalAlignment = androidx.compose.ui.Alignment.CenterHorizontally) {
                            GalleryEmptyState("登录后查看云端照片", "随时浏览、收藏和下载已备份的媒体。", R.drawable.ic_cloud)
                            Button(shape = AppShapes.control, enabled = !logoutPending, onClick = requestLogin) { Text("登录账户") }
                        }
                    } else {
                        val source = remember(context, config, connection) {
                            AccountCloudGallerySource(context, config, connection)
                        }
                        CloudGalleryScreen(context, profile, source, onConfigFailure) { assets ->
                            DownloadQueue.enqueue(context, config, connection, assets)
                        }
                    }
                    2 -> TransfersScreen(context, config, connection, onConfigFailure)
                    else -> SettingsScreen(context, config, snapshot, onLogin = requestLogin, onLogout = ::logout,
                        onPreferencesSaved = { snapshot = snapshot.copy(preferences = it) },
                        onConfigFailure = onConfigFailure, logoutPending = logoutPending, logoutNotice = logoutNotice)
                }
            }
        }
    }
    if (account) AccountDialog(context, config, connection, onDismiss = { account = false },
        onConfigFailure = onConfigFailure, onLoggedIn = {
            DownloadQueue.cancelPending()
            TransferTelemetry.reset()
            refreshConfiguration(accountChanged = true)
            account = false
        })
}
