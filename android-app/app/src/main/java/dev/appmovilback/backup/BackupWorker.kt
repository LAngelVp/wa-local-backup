package dev.appmovilback.backup

import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.content.pm.ServiceInfo
import android.net.Uri
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.ForegroundInfo
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import androidx.work.await
import java.io.File
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

internal object BackupSchedule {
    private const val PERIODIC = "wa-periodic"
    const val TRANSFER = "wa-transfer"
    private const val DELIVERY = "wa-health"
    private val connected = Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build()

    fun periodic(context: Context) = WorkManager.getInstance(context).enqueueUniquePeriodicWork(PERIODIC, ExistingPeriodicWorkPolicy.KEEP,
        PeriodicWorkRequestBuilder<BackupTick>(6, TimeUnit.HOURS).setConstraints(connected)
            .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 30, TimeUnit.SECONDS).build())

    fun now(context: Context) = WorkManager.getInstance(context).enqueueUniqueWork(TRANSFER, ExistingWorkPolicy.KEEP,
        OneTimeWorkRequestBuilder<BackupWorker>().setConstraints(connected)
            .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 30, TimeUnit.SECONDS).build())

    fun delivery(context: Context) = WorkManager.getInstance(context).enqueueUniqueWork(DELIVERY, ExistingWorkPolicy.KEEP,
        OneTimeWorkRequestBuilder<TelemetryWorker>().setConstraints(connected)
            .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 30, TimeUnit.SECONDS).build())

    fun cancel(context: Context) {
        val manager = WorkManager.getInstance(context)
        listOf(PERIODIC, TRANSFER, DELIVERY).forEach { manager.cancelUniqueWork(it) }
    }
}

class BackupTick(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result = try {
        BackupSchedule.now(applicationContext).await()
        Result.success()
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        Result.retry()
    }
}

class BackupWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    private val store = BackupStore(applicationContext)
    private var foreground = false
    private class BudgetEnded : CancellationException("Foreground budget reached")

    override suspend fun doWork(): Result = withContext(Dispatchers.IO) {
        try { backupLock.withLock { runBackup() } }
        catch (_: IOException) { if (runAttemptCount < 4) Result.retry() else Result.failure() }
    }

    private suspend fun runBackup(): Result {
        val profile = store.profile() ?: return Result.success()
        val tree = profile.tree ?: return Result.success()
        val dest = profile.destination
        if (profile.blocked) return Result.success()
        if (store.notBefore(dest) > System.currentTimeMillis()) return Result.retry()
        if (store.nextEvent(dest) != null) BackupSchedule.delivery(applicationContext)

        val uri = Uri.parse(tree)
        val api = ApiClient()
        var retry = false
        val reason: Reason = try {
            withTimeoutOrNull(TimeUnit.MINUTES.toMillis(270)) {
                val attempt = this
                var renewal: Job? = null
                try {
                    withSafSource(applicationContext, uri) { source ->
                        BackupScanner(File(applicationContext.cacheDir, "wa-snapshots")).scan(source, store.known(dest), store.journal(dest),
                            enterForeground = {
                                promote()
                                if (Build.VERSION.SDK_INT >= 35 && renewal == null) renewal = launch {
                                    while (true) {
                                        delay(TimeUnit.MINUTES.toMillis(19))
                                        if (!store.reserveForeground(System.currentTimeMillis())) {
                                            attempt.cancel(BudgetEnded())
                                            return@launch
                                        }
                                    }
                                }
                            }, upload = { file, name, hash ->
                                if (store.profile()?.blocked == true) throw BackupProblem(Reason.AUTH)
                                val until = store.notBefore(dest)
                                if (until > System.currentTimeMillis()) throw BackupProblem(Reason.SERVER, true, until)
                                api.upload(profile, file, name, hash)
                            })
                    }
                } finally { renewal?.cancel() }
            } ?: throw BackupProblem(if (foreground) Reason.FGS_RESTRICTED else Reason.LOCAL_IO, true)
        } catch (_: BudgetEnded) {
            Reason.FGS_RESTRICTED
        } catch (cancelled: CancellationException) {
            try {
                withContext(NonCancellable) {
                    val stopped = if (Build.VERSION.SDK_INT >= 35 && stopReason == WorkInfo.STOP_REASON_FOREGROUND_SERVICE_TIMEOUT) Reason.FGS_RESTRICTED else Reason.LOCAL_IO
                    store.record(dest, stopped)
                    BackupSchedule.delivery(applicationContext)
                }
            } catch (reportFailure: Throwable) {
                if (reportFailure !== cancelled) cancelled.addSuppressed(reportFailure)
            }
            throw cancelled
        } catch (problem: BackupProblem) {
            store.restrict(dest, problem, profile)
            retry = problem.retryable
            problem.reason
        } catch (_: IOException) {
            retry = true
            Reason.LOCAL_IO
        } catch (_: SecurityException) {
            Reason.LOCAL_IO
        }
        val finalReason: Reason = if (reason.state == "UPLOAD_ERROR") {
            try {
                withTimeoutOrNull(5_000) { withSafSource(applicationContext, uri) { it.checkAccess() } }
                reason
            } catch (problem: BackupProblem) {
                problem.reason
            } catch (_: IOException) {
                reason
            }
        } else reason
        store.record(dest, finalReason)
        BackupSchedule.delivery(applicationContext)
        return if (retry && finalReason != Reason.TREE_ACCESS_LOST && runAttemptCount < 4) Result.retry() else Result.success()
    }

    private suspend fun promote() {
        if (foreground) return
        if (Build.VERSION.SDK_INT >= 35 && !store.reserveForeground(System.currentTimeMillis())) throw BackupProblem(Reason.FGS_RESTRICTED)
        try {
            setForeground(getForegroundInfo())
            foreground = true
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: IllegalStateException) {
            throw BackupProblem(Reason.FGS_RESTRICTED, true)
        } catch (_: SecurityException) {
            throw BackupProblem(Reason.FGS_RESTRICTED)
        }
    }

    override suspend fun getForegroundInfo(): ForegroundInfo {
        val context = applicationContext
        val channel = "wa_data_sync"
        val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        manager.createNotificationChannel(
            NotificationChannel(channel, context.getString(R.string.backup_channel), NotificationManager.IMPORTANCE_LOW))
        val notification = NotificationCompat.Builder(context, channel).setSmallIcon(R.drawable.ic_archive)
            .setContentTitle(context.getString(R.string.backup_in_progress)).setOnlyAlertOnce(true).setOngoing(true)
            .setProgress(0, 0, true).addAction(0, context.getString(android.R.string.cancel),
                WorkManager.getInstance(context).createCancelPendingIntent(id)).build()
        return if (Build.VERSION.SDK_INT >= 29) ForegroundInfo(4102, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        else ForegroundInfo(4102, notification)
    }
}

class TelemetryWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result = withContext(Dispatchers.IO) {
        val store = BackupStore(applicationContext)
        val api = ApiClient()
        try {
            repeat(64) {
                val profile = store.profile() ?: return@withContext Result.success()
                val dest = profile.destination
                if (profile.tree == null || profile.blocked) return@withContext Result.success()
                val event = store.nextEvent(dest) ?: return@withContext Result.success()
                if (store.notBefore(dest) > System.currentTimeMillis()) return@withContext Result.retry()
                try {
                    api.telemetry(profile, event)
                    store.removeEvent(dest, event.getString("event_id"))
                } catch (problem: BackupProblem) {
                    store.restrict(dest, problem, profile)
                    if (problem.reason == Reason.REJECTED) store.removeEvent(dest, event.getString("event_id"), discarded = true)
                    else return@withContext if (problem.retryable && runAttemptCount < 4) Result.retry() else Result.success()
                }
            }
            Result.success()
        } catch (_: IOException) { if (runAttemptCount < 4) Result.retry() else Result.failure() }
    }
}