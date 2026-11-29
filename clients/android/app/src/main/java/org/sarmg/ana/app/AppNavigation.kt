package org.sarmg.ana

import android.content.Context
import android.widget.Toast
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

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
