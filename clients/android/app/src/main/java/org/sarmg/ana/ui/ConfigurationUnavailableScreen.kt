package org.sarmg.ana

import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp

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
