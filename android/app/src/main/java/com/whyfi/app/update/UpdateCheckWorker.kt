package com.whyfi.app.update

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.NetworkType
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.whyfi.app.BuildConfig
import com.whyfi.app.R
import com.whyfi.app.data.SettingsRepository
import com.whyfi.app.ui.MainActivity
import java.util.concurrent.TimeUnit

/**
 * Hourly look for a newer build while whyfi is in the background, so an
 * update does not wait until someone happens to open the app (the scan/USB
 * service keeps the process alive, and the in-app check only runs when the
 * app comes to the foreground). Finding one posts a notification once per
 * build; tapping it opens whyfi, whose foreground check then offers it.
 * Never downloads or installs anything by itself.
 */
class UpdateCheckWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        val app = applicationContext
        val settings = SettingsRepository(app)
        if (AppUpdater.sources(app, settings).isEmpty()) return Result.success()
        val release = AppUpdate.best(
            AppUpdater.latestAll(app, settings).mapNotNull { (it.check as? AppUpdater.Check.Found)?.release },
        ) ?: return Result.success()
        if (!AppUpdate.shouldOffer(BuildConfig.VERSION_CODE, release, settings.updateSkippedCode, manual = false) ||
            release.versionCode <= settings.updateNotifiedCode
        ) return Result.success()
        if (notify(app, release)) settings.updateNotifiedCode = release.versionCode
        return Result.success()
    }

    private fun notify(context: Context, release: AppRelease): Boolean {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) return false
        val manager = context.getSystemService(NotificationManager::class.java) ?: return false
        manager.createNotificationChannel(NotificationChannel(CHANNEL_ID, "App updates", NotificationManager.IMPORTANCE_DEFAULT))
        val open = PendingIntent.getActivity(
            context, 0,
            Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val notification = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle("whyfi ${release.versionName} is available")
            .setContentText("You have ${BuildConfig.VERSION_NAME}. Tap to update.")
            .setContentIntent(open)
            .setAutoCancel(true)
            .build()
        manager.notify(NOTIFICATION_ID, notification)
        return true
    }

    companion object {
        private const val CHANNEL_ID = "app_updates"
        private const val NOTIFICATION_ID = 7301
        private const val WORK_NAME = "update-check"

        /** Idempotent: keeps an already scheduled check. */
        fun schedule(context: Context) {
            val request = PeriodicWorkRequestBuilder<UpdateCheckWorker>(1, TimeUnit.HOURS)
                .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
                .build()
            WorkManager.getInstance(context).enqueueUniquePeriodicWork(WORK_NAME, ExistingPeriodicWorkPolicy.KEEP, request)
        }
    }
}
