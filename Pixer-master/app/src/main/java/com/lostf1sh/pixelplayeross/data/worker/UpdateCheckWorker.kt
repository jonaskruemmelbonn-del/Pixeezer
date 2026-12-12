package com.lostf1sh.pixelplayeross.data.worker

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.NetworkType
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.lostf1sh.pixelplayeross.R
import com.lostf1sh.pixelplayeross.data.repository.UpdateCheckerRepository
import dagger.hilt.EntryPoint
import dagger.hilt.InstallIn
import dagger.hilt.android.EntryPointAccessors
import dagger.hilt.components.SingletonComponent
import java.util.concurrent.TimeUnit

/** Prueft alle ca. 12 Stunden im Hintergrund auf eine neue Version und meldet sie per Benachrichtigung. */
class UpdateCheckWorker(
    private val appContext: Context,
    params: WorkerParameters
) : CoroutineWorker(appContext, params) {

    @EntryPoint
    @InstallIn(SingletonComponent::class)
    interface UpdateEntryPoint {
        fun updateChecker(): UpdateCheckerRepository
    }

    override suspend fun doWork(): Result {
        val repo = EntryPointAccessors.fromApplication(appContext, UpdateEntryPoint::class.java).updateChecker()
        val release = repo.getLatestReleaseIfNewer() ?: return Result.success()

        val prefs = appContext.getSharedPreferences("update_prefs", Context.MODE_PRIVATE)
        if (prefs.getString("last_notified", null) == release.tagName) return Result.success()
        if (!NotificationManagerCompat.from(appContext).areNotificationsEnabled()) return Result.success()

        val manager = appContext.getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(
            NotificationChannel(CHANNEL_ID, appContext.getString(R.string.update_channel_name), NotificationManager.IMPORTANCE_DEFAULT)
        )
        val launch = appContext.packageManager.getLaunchIntentForPackage(appContext.packageName)
        val pending = launch?.let {
            PendingIntent.getActivity(appContext, 0, it, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        }
        val notification = NotificationCompat.Builder(appContext, CHANNEL_ID)
            .setSmallIcon(R.drawable.monochrome_player)
            .setContentTitle(appContext.getString(R.string.update_dialog_title))
            .setContentText(appContext.getString(R.string.update_notification_body_format, release.tagName))
            .setContentIntent(pending)
            .setAutoCancel(true)
            .build()
        manager.notify(NOTIFICATION_ID, notification)
        prefs.edit().putString("last_notified", release.tagName).apply()
        return Result.success()
    }

    companion object {
        private const val CHANNEL_ID = "pixeezer_updates"
        private const val NOTIFICATION_ID = 4711
        private const val WORK_NAME = "pixeezer_update_check"

        fun schedule(context: Context, enabled: Boolean) {
            val wm = WorkManager.getInstance(context)
            if (!enabled) {
                wm.cancelUniqueWork(WORK_NAME)
                return
            }
            val request = PeriodicWorkRequestBuilder<UpdateCheckWorker>(12, TimeUnit.HOURS)
                .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
                .build()
            wm.enqueueUniquePeriodicWork(WORK_NAME, ExistingPeriodicWorkPolicy.KEEP, request)
        }
    }
}
