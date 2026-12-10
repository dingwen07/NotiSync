package net.extrawdw.apps.notisync.data

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class NotificationCaptureHistoryTest {
    @get:Rule val temporaryFolder = TemporaryFolder()

    @Test fun consumedAndSentKeysSurviveColdStartIndependently() = runBlocking {
        val file = File(temporaryFolder.root, "history.preferences_pb")
        val firstJob = Job()
        val first = NotificationCaptureHistory(PreferenceDataStoreFactory.create(
            scope = CoroutineScope(firstJob + Dispatchers.Unconfined),
        ) { file }, CoroutineScope(firstJob + Dispatchers.Unconfined))
        first.observe("blocked", 10, signature = 42)
        first.observe("sent", 20)
        first.sent("sent")
        first.observe("sent", 30, signature = 123) // a blocked update must retain the earlier sent eligibility
        first.observe("sent", 5, signature = 9) // stale work must not move the per-key timestamp backwards
        first.flush()
        firstJob.cancelAndJoin()
        val secondJob = Job()
        try {
            val data = PreferenceDataStoreFactory.create(
                scope = CoroutineScope(secondJob + Dispatchers.Unconfined),
            ) { file }
            val second = NotificationCaptureHistory(data, CoroutineScope(secondJob + Dispatchers.Unconfined))
            assertEquals(NotificationCaptureHistory.Entry(10, false, 42), second.get("blocked"))
            assertEquals(NotificationCaptureHistory.Entry(30, true, 123), second.get("sent"))
            assertNull(second.get("unknown"))
            second.remove("sent")
            second.flush()
            assertNull(NotificationCaptureHistory(data, CoroutineScope(secondJob + Dispatchers.Unconfined)).get("sent"))
            assertNull(second.get("sent"))
        } finally {
            secondJob.cancelAndJoin()
        }
    }

    @Test(timeout = 10_000) fun slowPersistenceDoesNotBlockDecisionsAndLatestSnapshotWins() = runBlocking {
        val job = Job()
        val scope = CoroutineScope(job + Dispatchers.IO)
        val data = PreferenceDataStoreFactory.create(scope = scope) {
            File(temporaryFolder.root, "slow.preferences_pb")
        }
        val started = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val slow = object : DataStore<Preferences> by data {
            override suspend fun updateData(transform: suspend (Preferences) -> Preferences): Preferences {
                started.complete(Unit)
                release.await()
                return data.updateData(transform)
            }
        }
        try {
            val history = NotificationCaptureHistory(slow, scope)
            history.observe("removed", 1)
            withTimeout(5_000) { started.await() }
            // These mutations must complete while the disk write is still suspended.
            history.sent("removed")
            history.remove("removed")
            history.observe("latest", 2, consumed = false)
            assertNull(history.get("removed"))
            release.complete(Unit)
            withTimeout(5_000) { history.flush() }
            val restored = NotificationCaptureHistory(data, scope)
            assertNull(restored.get("removed"))
            assertEquals(NotificationCaptureHistory.Entry(2, consumed = false), restored.get("latest"))
        } finally {
            release.complete(Unit)
            job.cancelAndJoin()
        }
    }
}
