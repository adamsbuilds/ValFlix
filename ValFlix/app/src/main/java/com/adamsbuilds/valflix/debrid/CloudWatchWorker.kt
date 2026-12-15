package com.adamsbuilds.valflix.debrid

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.NetworkType
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.adamsbuilds.valflix.AppVisibility
import com.adamsbuilds.valflix.graph
import java.util.concurrent.TimeUnit

/**
 * Android's background check for [CloudWatch], every 15 minutes (Android's shortest) while anything is
 * waiting: runs whether ValFlix is open or not, but asks nothing while something is playing, and only
 * posts a notification when ValFlix isn't on screen (on screen, ValFlix's own window tells you).
 */
class CloudWatchWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        val graph = applicationContext.graph
        val prefs = graph.prefs
        if (CloudWatch.waiting(prefs).isEmpty()) { cancel(applicationContext); return Result.success() }
        if (AppVisibility.playing) return Result.success()
        val finished = runCatching { CloudWatch.check(prefs, graph.debrids, graph.sources.cloud) }.getOrDefault(emptyList())
        if (finished.isNotEmpty() && !AppVisibility.onScreen) notify(applicationContext, finished)
        if (CloudWatch.waiting(prefs).isEmpty()) cancel(applicationContext)
        return Result.success()
    }

    companion object {
        private const val NAME = "cloud-watch"
        private const val CHANNEL = "cloud_downloads"

        fun schedule(context: Context) {
            val request = PeriodicWorkRequestBuilder<CloudWatchWorker>(15, TimeUnit.MINUTES)
                .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
                .build()
            runCatching { WorkManager.getInstance(context).enqueueUniquePeriodicWork(NAME, ExistingPeriodicWorkPolicy.KEEP, request) }
        }

        fun cancel(context: Context) {
            runCatching { WorkManager.getInstance(context).cancelUniqueWork(NAME) }
        }

        /** "Ready to play: Clayface is in your TorBox cloud" (or one line for several). Tapping opens ValFlix. */
        private fun notify(context: Context, finished: List<CloudWatch.Entry>) {
            if (Build.VERSION.SDK_INT >= 33 &&
                ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) return
            if (Build.VERSION.SDK_INT >= 26) {
                val nm = context.getSystemService(NotificationManager::class.java)
                if (nm.getNotificationChannel(CHANNEL) == null) {
                    nm.createNotificationChannel(NotificationChannel(CHANNEL, "Cloud downloads", NotificationManager.IMPORTANCE_DEFAULT).apply {
                        description = "When something you sent to a debrid cloud has finished downloading"
                    })
                }
            }
            val ready = finished.filter { !it.failed }
            val title = when {
                ready.size == 1 -> "Ready to play: ${ready[0].label}"
                ready.size > 1 -> "${ready.size} cloud downloads are ready"
                else -> "A cloud download didn't finish"
            }
            val text = if (ready.size == 1) "It's in your ${ready[0].debridName} cloud." else finished.joinToString(" · ") { it.label }
            val open = context.packageManager.getLaunchIntentForPackage(context.packageName)?.apply { addFlags(Intent.FLAG_ACTIVITY_NEW_TASK) }
            val pending = open?.let { PendingIntent.getActivity(context, 7, it, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE) }
            val n = NotificationCompat.Builder(context, CHANNEL)
                .setSmallIcon(android.R.drawable.stat_sys_download_done)
                .setContentTitle(title).setContentText(text)
                .setStyle(NotificationCompat.BigTextStyle().bigText(text))
                .setAutoCancel(true)
                .apply { if (pending != null) setContentIntent(pending) }
                .build()
            runCatching { NotificationManagerCompat.from(context).notify(7001, n) }
        }
    }
}
