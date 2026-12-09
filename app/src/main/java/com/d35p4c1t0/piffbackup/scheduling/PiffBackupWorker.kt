package com.d35p4c1t0.piffbackup.scheduling

import android.app.NotificationManager
import android.content.Context
import android.content.pm.ServiceInfo
import androidx.work.CoroutineWorker
import androidx.work.ForegroundInfo
import androidx.work.WorkerParameters
import com.d35p4c1t0.piffbackup.PiffBackupApp
import kotlinx.coroutines.CancellationException

class PiffBackupWorker(
    appContext: Context,
    parameters: WorkerParameters,
) : CoroutineWorker(appContext, parameters) {
    private val jobId = requireNotNull(inputData.getString(BackupScheduler.JOB_ID_KEY))

    override suspend fun doWork(): Result {
        try {
            setForeground(
                ForegroundInfo(
                    BackupNotifications.NOTIFICATION_ID,
                    BackupNotifications.active(applicationContext, jobId, 0),
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC,
                ),
            )
        } catch (_: IllegalStateException) {
            // Android 13+ blocks starting a dataSync foreground service from background periodic work.
            runCatching { BackupNotifications.update(applicationContext, jobId, 0) }
        }
        val app = applicationContext as PiffBackupApp
        return try {
            app.awaitReady()
            when (
                app.executeJob(jobId) { event ->
                    if (event.status == BackupProgressStatus.RUNNING && event.fileName == null) {
                        runCatching { BackupNotifications.update(applicationContext, jobId, event.percentage) }
                    }
                }
            ) {
                BackupExecutionResult.SUCCEEDED -> Result.success()
                BackupExecutionResult.RETRY -> Result.retry()
                BackupExecutionResult.FAILED -> { app.backgroundMessages.attention(); Result.failure() }
                BackupExecutionResult.PAUSED -> Result.failure()
            }
        } catch (cancelled: CancellationException) {
            if (jobId.startsWith("operation-")) app.remoteOperations.stop(jobId)
            else app.backupExecutor.requestStop(jobId, explicitPause = false)
            throw cancelled
        } finally {
            runCatching {
                applicationContext.getSystemService(NotificationManager::class.java)
                    .cancel(BackupNotifications.NOTIFICATION_ID)
            }
        }
    }
}
