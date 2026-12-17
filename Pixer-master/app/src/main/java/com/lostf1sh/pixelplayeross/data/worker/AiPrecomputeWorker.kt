package com.lostf1sh.pixelplayeross.data.worker

import android.content.Context
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.NetworkType
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.lostf1sh.pixelplayeross.data.ai.WordAlignmentManager
import com.lostf1sh.pixelplayeross.data.preferences.UserPreferencesRepository
import com.lostf1sh.pixelplayeross.data.repository.MusicRepository
import dagger.hilt.EntryPoint
import dagger.hilt.InstallIn
import dagger.hilt.android.EntryPointAccessors
import dagger.hilt.components.SingletonComponent
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import java.util.concurrent.TimeUnit

/**
 * Rechnet die KI-Wortzeiten der Favoriten im Hintergrund vor, aber nur beim Laden im WLAN
 * (unbegrenztes Netz) und bei ausreichendem Akku. Pro Lauf werden begrenzt viele Songs bearbeitet.
 */
class AiPrecomputeWorker(
    private val appContext: Context,
    params: WorkerParameters
) : CoroutineWorker(appContext, params) {

    @EntryPoint
    @InstallIn(SingletonComponent::class)
    interface PrecomputeEntryPoint {
        fun musicRepository(): MusicRepository
        fun alignmentManager(): WordAlignmentManager
        fun preferences(): UserPreferencesRepository
    }

    override suspend fun doWork(): Result {
        val ep = EntryPointAccessors.fromApplication(appContext, PrecomputeEntryPoint::class.java)
        val prefs = ep.preferences()
        val manager = ep.alignmentManager()
        if (!prefs.aiPrecomputeEnabledFlow.first()) return Result.success()
        if (!manager.modelStatus.value.installed) return Result.success()

        val sourcePreference = prefs.lyricsSourcePreferenceFlow.first()
        val songs = runCatching { ep.musicRepository().getFavoriteSongsOnce() }.getOrDefault(emptyList())
        val deadline = System.currentTimeMillis() + MAX_RUN_MS
        var handled = 0
        for (song in songs) {
            if (isStopped || System.currentTimeMillis() > deadline || handled >= MAX_SONGS_PER_RUN) break
            // Nicht mehr Auftraege aufbauen, als die Warteschlange der KI verkraftet.
            while (manager.busyCount() >= 2 && !isStopped && System.currentTimeMillis() < deadline) delay(2_000L)
            runCatching { ep.musicRepository().getLyrics(song, sourcePreference) }
            handled++
        }
        // Laufende Berechnungen noch abwarten.
        while (manager.busyCount() > 0 && !isStopped && System.currentTimeMillis() < deadline) delay(2_000L)
        return Result.success()
    }

    companion object {
        private const val WORK_NAME = "pixeezer_ai_precompute"
        private const val MAX_RUN_MS = 8 * 60 * 1000L
        private const val MAX_SONGS_PER_RUN = 40

        fun schedule(context: Context, enabled: Boolean) {
            val wm = WorkManager.getInstance(context)
            if (!enabled) {
                wm.cancelUniqueWork(WORK_NAME)
                return
            }
            val constraints = Constraints.Builder()
                .setRequiredNetworkType(NetworkType.UNMETERED)
                .setRequiresCharging(true)
                .setRequiresBatteryNotLow(true)
                .build()
            val request = PeriodicWorkRequestBuilder<AiPrecomputeWorker>(1, TimeUnit.DAYS)
                .setConstraints(constraints)
                .build()
            wm.enqueueUniquePeriodicWork(WORK_NAME, ExistingPeriodicWorkPolicy.KEEP, request)
        }
    }
}
