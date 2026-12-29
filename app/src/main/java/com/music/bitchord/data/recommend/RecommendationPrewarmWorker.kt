package com.music.bitchord.data.recommend

import android.content.Context
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.NetworkType
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import kotlinx.coroutines.CancellationException
import java.util.concurrent.TimeUnit

/**
 * T2 background periodic pre-generation (Spec §4.3.2): every 4 hours over
 * unmetered (Wi-Fi) network with battery not low, refreshes missing or nearly
 * stale (fresh life <30min) P0/P1 slots and the current/next Top 3 moods.
 */
class RecommendationPrewarmWorker(
    context: Context,
    params: WorkerParameters,
) : CoroutineWorker(context, params) {

    override suspend fun doWork(): Result {
        val prefetcher = RecommendationPrefetcher.current()
            ?: return Result.success()
        return try {
            prefetcher.prewarmPeriodic()
            Result.success()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            Result.success()
        }
    }

    companion object {
        const val UNIQUE_WORK_NAME: String = "recommendation_prewarm_v2"
        private const val INTERVAL_HOURS: Long = 4L

        fun schedule(context: Context) {
            runCatching {
                val constraints = Constraints.Builder()
                    .setRequiredNetworkType(NetworkType.UNMETERED)
                    .setRequiresBatteryNotLow(true)
                    .build()
                val request = PeriodicWorkRequestBuilder<RecommendationPrewarmWorker>(
                    INTERVAL_HOURS,
                    TimeUnit.HOURS,
                ).setConstraints(constraints).build()
                WorkManager.getInstance(context.applicationContext).enqueueUniquePeriodicWork(
                    UNIQUE_WORK_NAME,
                    ExistingPeriodicWorkPolicy.KEEP,
                    request,
                )
            }
        }
    }
}
