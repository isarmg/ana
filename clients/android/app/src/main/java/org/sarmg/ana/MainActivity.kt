package org.sarmg.ana

import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        val config = try {
            SecureConfig(this)
        } catch (failure: ConfigStorageException) {
            showConfigurationUnavailable(failure.message ?: "请检查应用存储和系统密钥")
            return
        }
        val snapshot = try {
            config.settingsSnapshot()
        } catch (failure: ConfigStorageException) {
            showConfigurationUnavailable(failure.message ?: "本地配置不可用")
            return
        }
        try {
            BackupScheduler.syncAutomatic(this, snapshot)
        } catch (failure: Exception) {
            Toast.makeText(this, "后台备份调度失败，请稍后在设置中重试", Toast.LENGTH_LONG).show()
        }
        setContent { AppTheme { AppNavigation(this, config, snapshot) { recreate() } } }
    }

    private fun showConfigurationUnavailable(message: String) {
        setContent { AppTheme { ConfigurationUnavailableScreen(message) { recreate() } } }
    }
}
