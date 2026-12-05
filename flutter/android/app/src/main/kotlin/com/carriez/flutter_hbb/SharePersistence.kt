package com.carriez.flutter_hbb

import android.app.ActivityManager
import android.app.AlarmManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.SystemClock
import android.util.Log
import androidx.core.content.ContextCompat
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequest
import androidx.work.PeriodicWorkRequest
import androidx.work.WorkManager
import androidx.work.Worker
import androidx.work.WorkerParameters
import java.util.concurrent.TimeUnit

private const val logTag = "SharePersistence"
private const val PERIODIC_WORK = "rustdesk-share-watch"
private const val ONCE_WORK = "rustdesk-share-watch-once"
private const val RESTART_REQUEST = 0x5264

/**
 * Brings [MainService] back after a kill, reboot, or swipe while a share is
 * still wanted. Does not request MediaProjection: Android will not show that
 * consent screen from a background start.
 */
object SharePersistence {
    fun watch(context: Context) {
        val app = context.applicationContext
        val periodic = PeriodicWorkRequest.Builder(
            ShareWatchWorker::class.java,
            15,
            TimeUnit.MINUTES
        ).build()
        WorkManager.getInstance(app).enqueueUniquePeriodicWork(
            PERIODIC_WORK,
            ExistingPeriodicWorkPolicy.KEEP,
            periodic
        )
    }

    fun scheduleRestart(context: Context) {
        if (!MainService.shareActive(context)) {
            return
        }
        scheduleAlarm(context.applicationContext)
        val once = OneTimeWorkRequest.Builder(ShareWatchWorker::class.java)
            .setInitialDelay(5, TimeUnit.SECONDS)
            .build()
        WorkManager.getInstance(context.applicationContext).enqueueUniqueWork(
            ONCE_WORK,
            ExistingWorkPolicy.REPLACE,
            once
        )
    }

    fun cancel(context: Context) {
        val app = context.applicationContext
        val manager = app.getSystemService(Context.ALARM_SERVICE) as AlarmManager
        restartPendingIntent(app, PendingIntent.FLAG_NO_CREATE)?.let {
            manager.cancel(it)
            it.cancel()
        }
        val work = WorkManager.getInstance(app)
        work.cancelUniqueWork(PERIODIC_WORK)
        work.cancelUniqueWork(ONCE_WORK)
    }

    fun ensureService(context: Context) {
        val app = context.applicationContext
        if (!MainService.shareActive(app) || isServiceRunning(app)) {
            return
        }
        val intent = Intent(app, MainService::class.java).apply {
            action = ACT_KEEP_SHARE_ALIVE
        }
        try {
            ContextCompat.startForegroundService(app, intent)
        } catch (e: Exception) {
            Log.w(logTag, "start share service failed", e)
        }
    }

    private fun scheduleAlarm(context: Context) {
        val manager = context.getSystemService(Context.ALARM_SERVICE) as AlarmManager
        val pending = restartPendingIntent(context, PendingIntent.FLAG_UPDATE_CURRENT) ?: return
        val triggerAt = SystemClock.elapsedRealtime() + 2_000
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && !manager.canScheduleExactAlarms()) {
                manager.setAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, triggerAt, pending)
            } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                manager.setExactAndAllowWhileIdle(
                    AlarmManager.ELAPSED_REALTIME_WAKEUP,
                    triggerAt,
                    pending
                )
            } else {
                manager.set(AlarmManager.ELAPSED_REALTIME_WAKEUP, triggerAt, pending)
            }
        } catch (e: SecurityException) {
            Log.w(logTag, "exact restart alarm denied", e)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                try {
                    manager.setAndAllowWhileIdle(
                        AlarmManager.ELAPSED_REALTIME_WAKEUP,
                        triggerAt,
                        pending
                    )
                } catch (fallback: Exception) {
                    Log.w(logTag, "restart alarm failed", fallback)
                }
            }
        }
    }

    private fun restartPendingIntent(context: Context, mutability: Int): PendingIntent? {
        var flags = mutability
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            flags = flags or PendingIntent.FLAG_IMMUTABLE
        }
        val intent = Intent(context, BootReceiver::class.java).apply {
            action = ACT_RESTART_SHARE_SERVICE
        }
        return PendingIntent.getBroadcast(context, RESTART_REQUEST, intent, flags)
    }

    private fun isServiceRunning(context: Context): Boolean {
        val manager = context.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
        @Suppress("DEPRECATION")
        return manager.getRunningServices(Int.MAX_VALUE).any {
            it.service.className == MainService::class.java.name
        }
    }
}

class ShareWatchWorker(context: Context, params: WorkerParameters) : Worker(context, params) {
    override fun doWork(): Result {
        return try {
            SharePersistence.ensureService(applicationContext)
            Result.success()
        } catch (e: Exception) {
            Log.w(logTag, "share watch failed", e)
            Result.success()
        }
    }
}
