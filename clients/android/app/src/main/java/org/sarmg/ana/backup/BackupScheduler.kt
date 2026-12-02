package org.sarmg.ana

import android.content.Context
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.workDataOf
import java.util.UUID
import java.util.concurrent.TimeUnit

object BackupScheduler {
    const val TAG = MobileContractV1.WORK_TAG
    const val SOURCE_KEY = "backup_source"
    const val SOURCE_MANUAL = "manual"
    const val SOURCE_AUTOMATIC = "automatic"

    private const val NOW_WORK = MobileContractV1.NOW_WORK
    private const val PERIODIC_WORK = MobileContractV1.PERIODIC_WORK
    private const val PERIOD_HOURS = 6L
    private const val BACKOFF_SECONDS = 30L

    internal fun restartForAccount(context: Context, config: SecureConfig) {
        WorkManager.getInstance(context).cancelAllWorkByTag(TAG).result.get()
        syncAutomatic(context, config.settingsSnapshot(), restart = true)
    }

    internal fun syncAutomatic(context: Context, settings: SecureConfig.SettingsSnapshot, restart: Boolean = false) {
        val manager = WorkManager.getInstance(context)
        if (restart && settings.connection.token.isNotBlank()) {
            // One worker can drain every durable selection. Replace the old chain so
            // pending selections still run with the new constraints when auto backup is off.
            manager.enqueueUniqueWork(nowWorkName(settings), ExistingWorkPolicy.REPLACE, nowRequest(settings, false))
        }
        if (!allowsAutomatic(settings)) {
            manager.cancelUniqueWork(PERIODIC_WORK)
            return
        }
        manager.enqueueUniquePeriodicWork(
            PERIODIC_WORK,
            if (restart) ExistingPeriodicWorkPolicy.CANCEL_AND_REENQUEUE else ExistingPeriodicWorkPolicy.UPDATE,
            periodicRequest(settings),
        )
    }

    fun enqueueNow(context: Context, config: SecureConfig, expected: SecureConfig.Connection,
        automaticIfEnabled: Boolean = false): UUID {
        val settings = config.settingsSnapshot()
        check(settings.connection == expected) { "账户已改变，请重新操作" }
        val request = nowRequest(settings, automaticIfEnabled && settings.preferences.auto)
        WorkManager.getInstance(context)
            .enqueueUniqueWork(nowWorkName(settings), ExistingWorkPolicy.APPEND_OR_REPLACE, request)
        return request.id
    }

    private fun nowWorkName(settings: SecureConfig.SettingsSnapshot) = "$NOW_WORK-${settings.connection.profile}"

    private fun nowRequest(settings: SecureConfig.SettingsSnapshot, automatic: Boolean) =
        OneTimeWorkRequestBuilder<BackupWorker>()
            .setConstraints(constraints(settings.preferences))
            .setInputData(workInput(settings, automatic))
            .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, BACKOFF_SECONDS, TimeUnit.SECONDS)
            .addTag(TAG)
            .build()

    private fun allowsAutomatic(settings: SecureConfig.SettingsSnapshot): Boolean = with(settings.preferences) {
        auto && settings.connection.token.isNotBlank() && (photos || videos) && (camera || albums.isNotEmpty())
    }

    private fun periodicRequest(settings: SecureConfig.SettingsSnapshot) =
        PeriodicWorkRequestBuilder<BackupWorker>(PERIOD_HOURS, TimeUnit.HOURS)
            .setConstraints(constraints(settings.preferences))
            .setInputData(workInput(settings, automatic = true))
            .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, BACKOFF_SECONDS, TimeUnit.SECONDS)
            .addTag(TAG)
            .build()

    private fun workInput(settings: SecureConfig.SettingsSnapshot, automatic: Boolean) = workDataOf(
        SOURCE_KEY to (if (automatic) SOURCE_AUTOMATIC else SOURCE_MANUAL),
        "profile" to settings.connection.profile,
    )

    private fun constraints(preferences: SecureConfig.BackupPreferences): Constraints = Constraints.Builder()
        .setRequiredNetworkType(if (preferences.wifi) NetworkType.UNMETERED else NetworkType.CONNECTED)
        .setRequiresCharging(preferences.charging)
        .setRequiresBatteryNotLow(true)
        .setRequiresStorageNotLow(true)
        .build()
}
