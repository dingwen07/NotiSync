package net.extrawdw.apps.notisync.work

import android.content.Context
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import net.extrawdw.apps.notisync.NotiSyncApp
import java.util.concurrent.TimeUnit

/** Local only. A disconnected receiver must still release abandoned call and media controls. */
class MirrorExpiryWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        val graph = (applicationContext as NotiSyncApp).awaitGraphReady() ?: return Result.retry()
        graph.mirrorEngine?.lifecycle?.expireStaleMirrors()
        return Result.success()
    }

    companion object {
        private const val NAME = "mirror-expiry"
        private const val INTERVAL_MINUTES = 15L

        fun setScheduled(context: Context, needed: Boolean) {
            val work = WorkManager.getInstance(context)
            if (!needed) {
                work.cancelUniqueWork(NAME)
                return
            }
            val request = PeriodicWorkRequestBuilder<MirrorExpiryWorker>(INTERVAL_MINUTES, TimeUnit.MINUTES)
                .setInitialDelay(INTERVAL_MINUTES, TimeUnit.MINUTES)
                .build()
            work.enqueueUniquePeriodicWork(NAME, ExistingPeriodicWorkPolicy.KEEP, request)
        }
    }
}
