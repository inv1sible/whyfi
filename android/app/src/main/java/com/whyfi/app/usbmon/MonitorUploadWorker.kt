package com.whyfi.app.usbmon

import android.content.Context
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import com.whyfi.app.data.SettingsRepository
import java.io.File
import java.util.concurrent.TimeUnit

/**
 * Automatic USB mission upload (user, 2026-11-11: "upload everything").
 * After every Stop the log goes up on any network; the PCAP follows on an
 * unmetered one. WorkManager retries with backoff, so a dead spot just delays it.
 */
class MonitorUploadWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        val settings = SettingsRepository(applicationContext)
        if (!settings.isConfigured) return Result.failure()
        val id = inputData.getString(KEY_ID) ?: return Result.failure()
        val includePcap = inputData.getBoolean(KEY_PCAP, false)
        val directory = File(applicationContext.getExternalFilesDir(null), "monitor-missions/$id")
        val mission = MonitorMission.listIn(directory.parentFile ?: return Result.failure())
            .firstOrNull { it.directory.name == id } ?: return Result.success() // deleted meanwhile
        if (!includePcap && MonitorMission.isUploaded(directory)) return Result.success()
        set("uploading… 0%")
        // The manual path rides here too (user 2027-01-02): the report is
        // ensured before the files leave — the screen never needs to stay open.
        runCatching { MonitorMission.ensureReport(applicationContext, mission) }
            .onFailure { set("report failed: ${it.message}") }
        val message = MonitorMissionUploader.upload(applicationContext, mission, settings.backendUrl.orEmpty(), settings.sensorToken.orEmpty(), includePcap) { sent, total ->
            if (total > 0) set("uploading… ${100 * sent / total}%")
        }
        return when {
            message.startsWith("Uploaded") -> { clear(id); Result.success() }
            message.contains("HTTP 4") && !message.contains("HTTP 408") && !message.contains("HTTP 429") -> { set(message); Result.failure() }
            else -> { set("retrying: $message"); Result.retry() }
        }
    }

    private fun set(status: String) {
        val id = inputData.getString(KEY_ID) ?: return
        progress.value = progress.value + (id to status)
    }

    companion object {
        private const val KEY_ID = "mission_id"
        private const val KEY_PCAP = "include_pcap"

        /** Per-mission upload status (user 2027-01-02: the progress sign) —
         *  the Missions screen observes this; the map entry clears on
         *  success, leaving the "Uploaded" marker to carry the state. */
        val progress = kotlinx.coroutines.flow.MutableStateFlow<Map<String, String>>(emptyMap())

        private fun clear(id: String) { progress.value = progress.value - id }

        /**
         * Queues the log now (any network) and, if there is a PCAP, log + PCAP on
         * Wi‑Fi *afterwards*: one chain per mission, so the two never run at the
         * same time (on Wi‑Fi both were ready at once and the server imported the
         * same mission twice in parallel, 2026-11-11).
         */
        fun enqueue(context: Context, missionId: String, hasPcap: Boolean) {
            val work = WorkManager.getInstance(context)
            fun request(pcap: Boolean, network: NetworkType) = OneTimeWorkRequestBuilder<MonitorUploadWorker>()
                .setInputData(workDataOf(KEY_ID to missionId, KEY_PCAP to pcap))
                .setConstraints(Constraints.Builder().setRequiredNetworkType(network).build())
                .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 1, TimeUnit.MINUTES)
                .build()
            work.cancelUniqueWork("monitor-upload-pcap-$missionId") // queued by builds before v120
            val chain = work.beginUniqueWork("monitor-upload-$missionId", ExistingWorkPolicy.REPLACE, request(false, NetworkType.CONNECTED))
            (if (hasPcap) chain.then(request(true, NetworkType.UNMETERED)) else chain).enqueue()
        }
    }
}
