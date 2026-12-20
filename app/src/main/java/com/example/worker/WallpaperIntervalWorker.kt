package com.example.worker

import android.content.Context
import android.util.Log
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.example.WallEApplication
import kotlinx.coroutines.flow.first
import java.util.concurrent.TimeUnit

class WallpaperIntervalWorker(
    context: Context,
    workerParams: WorkerParameters
) : CoroutineWorker(context, workerParams) {

    override suspend fun doWork(): Result {
        val app = applicationContext as WallEApplication
        val repository = app.repository
        val preferences = app.preferences

        val isScheduleEnabled = preferences.isScheduleEnabledFlow.first()
        val isPaused = preferences.isSlideshowPausedFlow.first()
        if (!isScheduleEnabled || isPaused) {
            return Result.success()
        }

        try {
            val result = repository.applyNextScheduledFavoriteWallpaper()
            if (result.isFailure) {
                // No favorite in the active mode: fetch a fresh wallpaper instead.
                repository.fetchAndApplyNextWallpaper()
            }
        } catch (e: Exception) {
            Log.w(TAG, "Scheduled wallpaper change failed", e)
        }

        // Reschedule next cycle only if schedule is still enabled and not paused
        if (preferences.isScheduleEnabledFlow.first() && !preferences.isSlideshowPausedFlow.first()) {
            val intervalMinutes = preferences.intervalMinutesFlow.first().coerceAtLeast(1)
            scheduleNext(applicationContext, intervalMinutes)
        }

        return Result.success()
    }

    companion object {
        private const val TAG = "WallpaperIntervalWorker"
        private const val WORK_NAME = "walle_interval_wallpaper_work"

        /**
         * Schedules the next run only when no run is already pending, so an
         * app restart does not reset the interval countdown.
         */
        fun ensureScheduled(context: Context, intervalMinutes: Int) {
            val hasPending = try {
                WorkManager.getInstance(context)
                    .getWorkInfosForUniqueWork(WORK_NAME)
                    .get()
                    .any { !it.state.isFinished }
            } catch (e: Exception) {
                Log.w(TAG, "Could not read existing schedule state", e)
                false
            }
            if (!hasPending) {
                scheduleNext(context, intervalMinutes)
            }
        }

        fun scheduleNext(context: Context, intervalMinutes: Int) {
            val workRequest = OneTimeWorkRequestBuilder<WallpaperIntervalWorker>()
                .setInitialDelay(intervalMinutes.toLong(), TimeUnit.MINUTES)
                .build()

            WorkManager.getInstance(context).enqueueUniqueWork(
                WORK_NAME,
                ExistingWorkPolicy.REPLACE,
                workRequest
            )
        }

        fun cancel(context: Context) {
            WorkManager.getInstance(context).cancelUniqueWork(WORK_NAME)
        }
    }
}
