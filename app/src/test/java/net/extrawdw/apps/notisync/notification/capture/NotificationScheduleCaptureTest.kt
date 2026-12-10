package net.extrawdw.apps.notisync.notification.capture

import android.app.Application
import android.app.Notification
import android.content.Context
import android.content.ContextWrapper
import android.media.session.MediaSession
import android.os.Process
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import net.extrawdw.apps.notisync.AppGraph
import net.extrawdw.apps.notisync.NotiSyncApp
import net.extrawdw.apps.notisync.crypto.AndroidIdentitySigner
import net.extrawdw.apps.notisync.crypto.KeyBacking
import net.extrawdw.apps.notisync.data.*
import net.extrawdw.apps.notisync.domain.*
import net.extrawdw.apps.notisync.testsupport.*
import net.extrawdw.notisync.protocol.*
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.io.File
import java.security.KeyPairGenerator
import java.time.LocalDateTime
import java.time.ZoneId

/** Exercise listener reconnect/post/removal callbacks with real normalization and encrypted sends. */
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [34])
class NotificationScheduleCaptureTest {
    @get:Rule val temporaryFolder = TemporaryFolder()
    private val scope = TestScope()
    private val dataJob = Job()
    private val trust = FakeTrustState()
    private val transport = CapturingTransport()
    private var beforeSend: suspend () -> Unit = {}
    private var rejectTransport = false
    private val sendingTransport = object : Transport by transport {
        override suspend fun send(envelope: Envelope, urgency: Urgency): SendResult {
            beforeSend()
            return if (rejectTransport) SendResult(accepted = false) else transport.send(envelope, urgency)
        }
    }
    private val state = InMemoryOperationalApplicationState()
    private lateinit var graph: AppGraph
    private lateinit var service: NotiSyncListenerService
    private lateinit var schedules: NotificationScheduleStore
    private val now = LocalDateTime.now()
    private val minute = now.hour * 60 + now.minute
    private val packageName = "com.example.chat"

    private fun setField(target: Any, name: String, value: Any) {
        target.javaClass.getDeclaredField(name).apply { isAccessible = true }.set(target, value)
    }

    private fun attach(target: ContextWrapper, context: Context) {
        ContextWrapper::class.java.getDeclaredMethod("attachBaseContext", Context::class.java)
            .apply { isAccessible = true }.invoke(target, context)
    }

    @Before fun setup() = runBlocking {
        Dispatchers.setMain(StandardTestDispatcher(scope.testScheduler))
        val context = RuntimeEnvironment.getApplication()
        val app = NotiSyncApp()
        attach(app, context)
        // Leave graph startup (Keystore, SQLCipher, network) out of this listener regression fixture.
        val unsafe = sun.misc.Unsafe::class.java.getDeclaredField("theUnsafe")
            .apply { isAccessible = true }.get(null) as sun.misc.Unsafe
        graph = unsafe.allocateInstance(AppGraph::class.java) as AppGraph
        setField(graph, "scope", scope)
        setField(app, "graph", graph)
        setField(app, "_graphReady", MutableStateFlow(true))
        val data = PreferenceDataStoreFactory.create(
            scope = CoroutineScope(dataJob + Dispatchers.Unconfined),
        ) { File(temporaryFolder.root, "capture.preferences_pb") }
        schedules = NotificationScheduleStore(data)
        setField(graph, "notificationSchedules", schedules)
        setField(graph, "appConfig", AppConfigRepository(scope, state).also { it.setMirrorOngoing(packageName, true); it.setUpdateIntervalSec(packageName, -1) })
        setField(graph, "settings", SettingsRepository(data, scope, state, "test"))
        setField(graph, "appSelection", AppSelectionRepository(scope, state).also { it.setEnabled(packageName, true) })
        val me = newSigner()
        val key = KeyPairGenerator.getInstance("EC").apply { initialize(256) }.generateKeyPair()
        val identity = AndroidIdentitySigner::class.java.declaredConstructors.single { it.parameterCount == 4 }.apply { isAccessible = true }
            .newInstance(key.public.encoded, me.clientId, KeyBacking.SOFTWARE, key.private)
        setField(graph, "identity", identity)
        trust.peers.value = listOf(peerOf(newSigner(), newHpke().publicKeyset))
        setField(graph, "mirrorEngine", MirrorEngine(
            channel = testChannel(me, newHpke().privateKeyset, trust, sendingTransport),
            renderer = object : MirrorRenderer {
                override fun render(notif: CapturedNotification, silent: Boolean, phase: RenderPhase) = Unit
                override fun clear(sourceClientId: ClientId, sourceKey: String) = Unit
            },
            activityLog = ActivityLog(), activityText = TestActivityText, scope = scope,
            notificationSchedules = schedules,
        ))
        service = NotiSyncListenerService()
        attach(service, object : ContextWrapper(context) {
            override fun getApplicationContext(): Context = app
        })
        allowNow()
        scope.advanceUntilIdle()
    }

    @After fun close() = runBlocking {
        service.onDestroy()
        graph.scope.coroutineContext[Job]?.cancel()
        dataJob.cancelAndJoin()
        Dispatchers.resetMain()
    }

    private suspend fun allowNow() = schedules.save(NotificationScheduleRule(
        "window", (minute + 1430) % 1440, (minute + 30) % 1440,
    ))

    private suspend fun blockNow() = schedules.save(NotificationScheduleRule(
        "window", (minute + 60) % 1440, (minute + 120) % 1440,
    ))

    @Suppress("DEPRECATION") // Android exposes only this StatusBarNotification constructor to apps.
    private fun notification(
        id: Int, at: LocalDateTime = now, text: String = "Text", ongoing: Boolean = false, media: Boolean = false,
    ) = StatusBarNotification(
        packageName, packageName, id, null, 10000, 0, 0,
        Notification.Builder(RuntimeEnvironment.getApplication(), "chat")
            .setSmallIcon(android.R.drawable.ic_dialog_info).setContentTitle("Title $id").setContentText(text)
            .setOngoing(ongoing).apply { if (media) setStyle(Notification.MediaStyle()) }.build(),
        Process.myUserHandle(), at.atZone(ZoneId.systemDefault()).toInstant().toEpochMilli(),
    )

    private fun backfill(vararg notifications: StatusBarNotification) {
        notifications.forEach { shadowOf(service).addActiveNotification(it) }
        service.onListenerConnected()
        scope.advanceUntilIdle()
    }

    @Test fun reconnectInsideWindowDoesNotReplayPostsFromOutsideWindowAfterRestart() = runBlocking {
        val blocked = notification(1, now.minusHours(12))
        backfill(blocked)
        scope.advanceUntilIdle()
        assertTrue(transport.sent.isEmpty())
        assertEquals(0L, graph.settings.lastSeenPostTime())
        // A fresh listener has no remembered blocked keys and must still reject the source timestamp.
        val context = service.baseContext
        service.onDestroy()
        service = NotiSyncListenerService().also { attach(it, context) }
        backfill(blocked)
        backfill(notification(2))
        scope.advanceUntilIdle()
        assertEquals(listOf(MessageType.NOTIFICATION), transport.envelopes.map { it.typ })
    }

    @Test fun blockedLivePostDoesNotAdvanceWatermarkOrSuppressEarlierAllowedBackfill() = runBlocking {
        val blocked = notification(1)
        blockNow()
        service.onNotificationPosted(blocked)
        scope.advanceUntilIdle()
        assertEquals(0L, graph.settings.lastSeenPostTime())
        allowNow()
        backfill(notification(2, now.minusMinutes(1)))
        scope.advanceUntilIdle()
        assertEquals(listOf(MessageType.NOTIFICATION), transport.envelopes.map { it.typ })
    }

    @Test fun outsideWindowBackfillRestoresDismissalTrackingWithoutResending() = runBlocking {
        val mirrored = notification(1, now.minusMinutes(1))
        service.onNotificationPosted(mirrored)
        scope.advanceUntilIdle()
        transport.sent.clear()
        blockNow()
        backfill(mirrored)
        scope.advanceUntilIdle()
        assertTrue(transport.sent.isEmpty())
        service.onNotificationRemoved(mirrored, null, NotificationListenerService.REASON_CANCEL)
        scope.advanceUntilIdle()
        assertEquals(listOf(MessageType.DISMISSAL), transport.envelopes.map { it.typ })
    }

    @Test fun blockedBackfillIsDroppedAcrossAllowedReconnectAndRestart() = runBlocking {
        val missed = notification(1, now.minusMinutes(1))
        blockNow()
        backfill(missed)
        assertTrue(transport.sent.isEmpty())
        assertEquals(0L, graph.settings.lastSeenPostTime())
        allowNow()
        service.onListenerConnected()
        scope.advanceUntilIdle()
        assertTrue(transport.sent.isEmpty())
        restartListener()
        backfill(missed)
        scope.advanceUntilIdle()
        assertTrue(transport.sent.isEmpty())
    }

    private fun restartListener() {
        val context = service.baseContext
        service.onDestroy()
        service = NotiSyncListenerService().also { attach(it, context) }
    }

    @Test fun laterSentPostDoesNotTurnBlockedPostIntoMirroredBackfill() = runBlocking {
        val blocked = notification(1)
        blockNow()
        service.onNotificationPosted(blocked)
        scope.advanceUntilIdle()
        allowNow()
        service.onNotificationPosted(notification(2, now.plusSeconds(1)))
        scope.advanceUntilIdle()
        state.advanceLastSeenPostTime(blocked.postTime + 10000) // legacy global state must confer no eligibility
        restartListener()
        backfill(blocked)
        service.onNotificationRemoved(blocked, null, NotificationListenerService.REASON_CANCEL)
        scope.advanceUntilIdle()
        assertEquals(listOf(MessageType.NOTIFICATION), transport.envelopes.map { it.typ })
    }

    @Test fun scheduleClosingBeforeAsyncSendConsumesPostWithoutTrackingOrReplay() = runBlocking {
        val post = notification(1)
        service.onNotificationPosted(post)
        blockNow() // launch has not executed on the test dispatcher yet
        scope.advanceUntilIdle()
        assertTrue(transport.sent.isEmpty())
        allowNow()
        restartListener()
        backfill(post)
        service.onNotificationRemoved(post, null, NotificationListenerService.REASON_CANCEL)
        scope.advanceUntilIdle()
        assertTrue(transport.sent.isEmpty())
    }

    @Test fun removalWhileInitialSendIsPendingWaitsAndDismissesOnlySentPost() = runBlocking {
        val post = notification(1)
        service.onNotificationPosted(post)
        service.onNotificationRemoved(post, null, NotificationListenerService.REASON_CANCEL)
        scope.advanceUntilIdle()
        assertEquals(listOf(MessageType.NOTIFICATION, MessageType.DISMISSAL), transport.envelopes.map { it.typ })
    }

    @Test fun removalWhileRejectedSendIsPendingDoesNotDismiss() = runBlocking {
        val post = notification(1)
        service.onNotificationPosted(post)
        service.onNotificationRemoved(post, null, NotificationListenerService.REASON_CANCEL)
        blockNow()
        scope.advanceUntilIdle()
        assertTrue(transport.sent.isEmpty())
    }

    private suspend fun checkUpdateRejectedAtWindowBoundary(media: Boolean) {
        val initial = notification(1, ongoing = true, media = media)
        service.onNotificationPosted(initial)
        scope.advanceUntilIdle()
        assertEquals(listOf(MessageType.NOTIFICATION), transport.envelopes.map { it.typ })
        val updated = notification(1, now.plusSeconds(1), text = "Changed", ongoing = true, media = media)
        service.onNotificationPosted(updated)
        blockNow()
        scope.advanceUntilIdle()
        assertEquals(1, transport.sent.size)
        allowNow()
        restartListener()
        backfill(updated)
        assertEquals(1, transport.sent.size)
        service.onNotificationRemoved(updated, null, NotificationListenerService.REASON_CANCEL)
        scope.advanceUntilIdle()
        assertEquals(listOf(MessageType.NOTIFICATION, MessageType.DISMISSAL), transport.envelopes.map { it.typ })
    }

    @Test fun quietUpdateRejectedAtBoundaryKeepsOnlyExistingDismissalEligibility() = runBlocking {
        checkUpdateRejectedAtWindowBoundary(media = false)
    }

    @Test fun promptMediaUpdateRejectedAtBoundaryKeepsOnlyExistingDismissalEligibility() = runBlocking {
        checkUpdateRejectedAtWindowBoundary(media = true)
    }

    @Test fun noSchedulesRetriesZeroRecipientCaptureAfterRestart() = runBlocking {
        schedules.remove("window")
        val peers = trust.peers.value
        trust.peers.value = emptyList()
        val post = notification(1)
        service.onNotificationPosted(post)
        scope.advanceUntilIdle()
        assertFalse(graph.settings.notificationCaptureHistory.get(post.key)?.sent == true)
        trust.peers.value = peers
        service.onNotificationPosted(post)
        scope.advanceUntilIdle()
        assertTrue(transport.sent.isEmpty())
        restartListener()
        service.onNotificationPosted(post)
        service.onNotificationRemoved(post, null, NotificationListenerService.REASON_CANCEL)
        scope.advanceUntilIdle()
        assertEquals(listOf(MessageType.NOTIFICATION, MessageType.DISMISSAL), transport.envelopes.map { it.typ })
    }

    @Test fun removalWaitsForTransportAcceptanceEvenIfWindowClosesDuringTransport() = runBlocking {
        val accepted = CompletableDeferred<Unit>()
        beforeSend = { accepted.await() }
        val post = notification(1)
        service.onNotificationPosted(post)
        scope.runCurrent() // engine's schedule gate passed; transport is now suspended
        assertFalse(graph.settings.notificationCaptureHistory.get(post.key)!!.sent)
        service.onNotificationRemoved(post, null, NotificationListenerService.REASON_CANCEL)
        blockNow()
        scope.advanceTimeBy(1000)
        scope.runCurrent()
        assertTrue(transport.sent.isEmpty()) // removal cannot send a phantom dismissal while acceptance is unknown
        accepted.complete(Unit)
        scope.advanceUntilIdle()
        assertEquals(listOf(MessageType.NOTIFICATION, MessageType.DISMISSAL), transport.envelopes.map { it.typ })
    }

    @Test fun noSchedulesRetriesFailedCaptureAfterRestart() = runBlocking {
        schedules.remove("window")
        beforeSend = { error("transport unavailable") }
        val post = notification(1)
        service.onNotificationPosted(post)
        scope.advanceUntilIdle()
        assertFalse(graph.settings.notificationCaptureHistory.get(post.key)?.sent == true)
        beforeSend = {}
        service.onNotificationPosted(post)
        scope.advanceUntilIdle()
        assertTrue(transport.sent.isEmpty())
        restartListener()
        service.onNotificationPosted(post)
        service.onNotificationRemoved(post, null, NotificationListenerService.REASON_CANCEL)
        scope.advanceUntilIdle()
        assertEquals(listOf(MessageType.NOTIFICATION, MessageType.DISMISSAL), transport.envelopes.map { it.typ })
    }

    @Test fun noSchedulesKeepsBaselineFailedBackfillAndSubsequentLiveDedup() = runBlocking {
        schedules.remove("window")
        beforeSend = { error("transport unavailable") }
        val post = notification(1)
        service.onNotificationPosted(post)
        scope.advanceUntilIdle()
        beforeSend = {}
        restartListener()
        backfill(post)
        service.onNotificationPosted(post)
        scope.advanceUntilIdle()
        assertTrue(transport.sent.isEmpty())
    }

    @Test fun noSchedulesRetriesTransportRejectionAfterRestart() = runBlocking {
        schedules.remove("window")
        rejectTransport = true
        val post = notification(1)
        service.onNotificationPosted(post)
        scope.advanceUntilIdle()
        assertFalse(graph.settings.notificationCaptureHistory.get(post.key)!!.sent)
        rejectTransport = false
        restartListener()
        service.onNotificationPosted(post)
        scope.advanceUntilIdle()
        service.onNotificationRemoved(post, null, NotificationListenerService.REASON_CANCEL)
        scope.advanceUntilIdle()
        assertEquals(listOf(MessageType.NOTIFICATION, MessageType.DISMISSAL), transport.envelopes.map { it.typ })
    }

    @Test fun identicalLiveRepostAfterBlockedCaptureIsNotReplayedEvenAfterRestart() = runBlocking {
        val post = notification(1)
        blockNow()
        service.onNotificationPosted(post)
        scope.advanceUntilIdle()
        allowNow()
        service.onNotificationPosted(post)
        scope.advanceUntilIdle()
        restartListener()
        service.onNotificationPosted(post)
        scope.advanceUntilIdle()
        service.onNotificationRemoved(post, null, NotificationListenerService.REASON_CANCEL)
        scope.advanceUntilIdle()
        assertTrue(transport.sent.isEmpty())
    }

    @Test fun identicalNewerLiveRepostAfterRestartKeepsBlockedDecision() = runBlocking {
        val post = notification(1)
        blockNow()
        service.onNotificationPosted(post)
        scope.advanceUntilIdle()
        allowNow()
        restartListener()
        service.onNotificationPosted(notification(1, now.plusSeconds(1)))
        scope.advanceUntilIdle()
        assertTrue(transport.sent.isEmpty())
        assertTrue(graph.settings.notificationCaptureHistory.get(post.key)!!.consumed)
        assertFalse(graph.settings.notificationCaptureHistory.get(post.key)!!.sent)
    }

    @Test fun identicalNewerBackfillAfterRestartKeepsBlockedDecision() = runBlocking {
        blockNow()
        service.onNotificationPosted(notification(1))
        scope.advanceUntilIdle()
        allowNow()
        restartListener()
        backfill(notification(1, now.plusSeconds(1)))
        assertTrue(transport.sent.isEmpty())
    }

    @Test fun reconnectPrunePreservesRemovalQueuedBeforeDebounce() = runBlocking {
        val post = notification(1)
        service.onNotificationPosted(post)
        scope.advanceUntilIdle()
        restartListener()
        service.onNotificationRemoved(post, null, NotificationListenerService.REASON_CANCEL)
        service.onListenerConnected() // empty active snapshot, dismissal has not reached its deadline
        scope.runCurrent()
        assertTrue(graph.settings.notificationCaptureHistory.get(post.key)?.sent == true)
        scope.advanceUntilIdle()
        assertEquals(listOf(MessageType.NOTIFICATION, MessageType.DISMISSAL), transport.envelopes.map { it.typ })
        assertNull(graph.settings.notificationCaptureHistory.get(post.key))
    }

    @Test fun noSchedulesPendingMediaRepostStillRegistersAndRemovalUnregisters() = runBlocking {
        schedules.remove("window")
        val session = MediaSession(RuntimeEnvironment.getApplication(), "pending-repost")
        try {
            val accepted = CompletableDeferred<Unit>()
            beforeSend = { accepted.await() }
            val post = notification(1, media = true).also {
                it.notification.extras.putParcelable(Notification.EXTRA_MEDIA_SESSION, session.sessionToken)
            }
            service.onNotificationPosted(post)
            scope.runCurrent()
            service.onNotificationPosted(post)
            accepted.complete(Unit)
            scope.advanceUntilIdle()
            val trackers = service.javaClass.getDeclaredField("mediaSessionTrackers")
                .apply { isAccessible = true }.get(service) as Map<*, *>
            assertEquals(setOf(post.key), trackers.keys)
            service.onNotificationRemoved(post, null, NotificationListenerService.REASON_CANCEL)
            scope.advanceUntilIdle()
            assertTrue(trackers.isEmpty())
            assertEquals(listOf(MessageType.NOTIFICATION, MessageType.DISMISSAL), transport.envelopes.map { it.typ })
        } finally {
            session.release()
        }
    }

    private suspend fun checkMediaRegistrationAfterCleanup(destroy: Boolean) {
        val session = MediaSession(RuntimeEnvironment.getApplication(), "race")
        try {
            val accepted = CompletableDeferred<Unit>()
            beforeSend = { accepted.await() }
            val post = notification(1, media = true).also {
                it.notification.extras.putParcelable(Notification.EXTRA_MEDIA_SESSION, session.sessionToken)
            }
            service.onNotificationPosted(post)
            scope.runCurrent() // registration is still waiting for send acceptance
            if (destroy) service.onDestroy()
            else service.onNotificationRemoved(post, null, NotificationListenerService.REASON_CANCEL)
            accepted.complete(Unit)
            scope.advanceUntilIdle()
            val trackers = service.javaClass.getDeclaredField("mediaSessionTrackers")
                .apply { isAccessible = true }.get(service) as Map<*, *>
            assertTrue("cleanup must prevent late callback registration", trackers.isEmpty())
        } finally {
            session.release()
        }
    }

    private suspend fun checkQueuedMediaRegistration(destroy: Boolean) {
        val session = MediaSession(RuntimeEnvironment.getApplication(), "queued-race")
        val registrations = ArrayDeque<Runnable>()
        Dispatchers.setMain(object : CoroutineDispatcher() {
            override fun dispatch(context: CoroutineContext, block: Runnable) {
                registrations.addLast(block)
            }
        })
        try {
            val post = notification(1, media = true).also {
                it.notification.extras.putParcelable(Notification.EXTRA_MEDIA_SESSION, session.sessionToken)
            }
            service.onNotificationPosted(post)
            scope.runCurrent() // send finishes, but listener-thread registration cannot run yet
            val trackers = service.javaClass.getDeclaredField("mediaSessionTrackers")
                .apply { isAccessible = true }.get(service) as Map<*, *>
            assertTrue("registration must run on the listener thread", trackers.isEmpty())
            assertEquals(1, registrations.size)
            if (destroy) service.onDestroy()
            else service.onNotificationRemoved(post, null, NotificationListenerService.REASON_CANCEL)
            while (registrations.isNotEmpty()) registrations.removeFirst().run()
            scope.advanceUntilIdle()
            assertTrue("queued registration must recheck cleanup", trackers.isEmpty())
        } finally {
            session.release()
            Dispatchers.setMain(StandardTestDispatcher(scope.testScheduler))
        }
    }

    @Test fun queuedMediaRegistrationCannotOvertakeRemoval() = runBlocking {
        checkQueuedMediaRegistration(destroy = false)
    }

    @Test fun queuedMediaRegistrationCannotOvertakeDestroy() = runBlocking {
        checkQueuedMediaRegistration(destroy = true)
    }

    @Test fun initialMediaSendCannotRegisterAfterDestroy() = runBlocking {
        checkMediaRegistrationAfterCleanup(destroy = true)
    }

    @Test fun initialMediaSendCannotRegisterAfterRemoval() = runBlocking {
        checkMediaRegistrationAfterCleanup(destroy = false)
    }

    @Test fun removalAfterRestartBeforeBackfillUsesPersistedSentHistory() = runBlocking {
        val post = notification(1)
        service.onNotificationPosted(post)
        scope.advanceUntilIdle()
        restartListener()
        service.onNotificationRemoved(post, null, NotificationListenerService.REASON_CANCEL)
        scope.advanceUntilIdle()
        assertEquals(listOf(MessageType.NOTIFICATION, MessageType.DISMISSAL), transport.envelopes.map { it.typ })
    }

    @Test fun reusedKeyBlockedAfterRestartDoesNotInheritOldDismissalEligibility() = runBlocking {
        service.onNotificationPosted(notification(1))
        scope.advanceUntilIdle()
        restartListener() // old removal was missed while disconnected
        blockNow()
        val replacement = notification(1, now.plusSeconds(1), text = "Replacement")
        service.onNotificationPosted(replacement)
        service.onNotificationRemoved(replacement, null, NotificationListenerService.REASON_CANCEL)
        scope.advanceUntilIdle()
        assertEquals(listOf(MessageType.NOTIFICATION), transport.envelopes.map { it.typ })
    }

    @Test fun reusedKeyBlockedInReconnectSnapshotDoesNotInheritOldDismissalEligibility() = runBlocking {
        service.onNotificationPosted(notification(1))
        scope.advanceUntilIdle()
        restartListener()
        blockNow()
        val replacement = notification(1, now.plusSeconds(1), text = "Replacement")
        backfill(replacement)
        service.onNotificationRemoved(replacement, null, NotificationListenerService.REASON_CANCEL)
        scope.advanceUntilIdle()
        assertEquals(listOf(MessageType.NOTIFICATION), transport.envelopes.map { it.typ })
    }

    @Test fun ongoingUpdateWaitsForPendingInitialSendAndDoesNotAlertAgain() = runBlocking {
        val accepted = CompletableDeferred<Unit>()
        beforeSend = { accepted.await() }
        service.onNotificationPosted(notification(1, ongoing = true))
        scope.runCurrent()
        service.onNotificationPosted(notification(1, now.plusSeconds(1), text = "Updated", ongoing = true))
        scope.runCurrent()
        accepted.complete(Unit)
        scope.advanceUntilIdle()
        assertEquals(listOf(MessageType.NOTIFICATION, MessageType.DATA_SYNC), transport.envelopes.map { it.typ })
    }

    @Test fun scheduleClosingWhileFirstOngoingSendAndUpdatePendingDropsBoth() = runBlocking {
        val initial = notification(1, ongoing = true)
        val updated = notification(1, now.plusSeconds(1), text = "Updated", ongoing = true)
        service.onNotificationPosted(initial)
        service.onNotificationPosted(updated)
        blockNow()
        scope.advanceUntilIdle()
        assertTrue(transport.sent.isEmpty())
        allowNow()
        restartListener()
        backfill(updated)
        service.onNotificationRemoved(updated, null, NotificationListenerService.REASON_CANCEL)
        scope.advanceUntilIdle()
        assertTrue(transport.sent.isEmpty())
    }

    @Test fun livePostBeforeQueuedBackfillSendsOnce() = runBlocking {
        val post = notification(1)
        shadowOf(service).addActiveNotification(post)
        service.onListenerConnected()
        service.onNotificationPosted(post)
        scope.advanceUntilIdle()
        assertEquals(listOf(MessageType.NOTIFICATION), transport.envelopes.map { it.typ })
    }

    @Test fun backfillBeforeLivePostWhileTransportPendingSendsOnce() = runBlocking {
        val accepted = CompletableDeferred<Unit>()
        beforeSend = { accepted.await() }
        val post = notification(1)
        shadowOf(service).addActiveNotification(post)
        service.onListenerConnected()
        scope.runCurrent()
        service.onNotificationPosted(post)
        accepted.complete(Unit)
        scope.advanceUntilIdle()
        assertEquals(listOf(MessageType.NOTIFICATION), transport.envelopes.map { it.typ })
    }

    @Test fun legacyWatermarkDoesNotGrantDismissalsToBlankOrDisabledOngoingCaptures() = runBlocking {
        graph.appConfig!!.setMirrorOngoing(packageName, false)
        val blank = notification(1, text = "").also {
            it.notification.extras.putCharSequence(Notification.EXTRA_TITLE, "")
        }
        val ongoing = notification(2, ongoing = true)
        state.advanceLastSeenPostTime(ongoing.postTime)
        backfill(blank, ongoing)
        service.onNotificationRemoved(blank, null, NotificationListenerService.REASON_CANCEL)
        service.onNotificationRemoved(ongoing, null, NotificationListenerService.REASON_CANCEL)
        scope.advanceUntilIdle()
        assertTrue(transport.sent.isEmpty())
    }

    @Test fun upgradeRetainsLegacyBackfillSuppression() = runBlocking {
        val old = notification(1)
        state.advanceLastSeenPostTime(old.postTime)
        backfill(old, notification(2, now.plusSeconds(1)))
        assertEquals(listOf(MessageType.NOTIFICATION), transport.envelopes.map { it.typ })
    }

    @Test fun newBlockedBackfillDoesNotRegisterPhantomDismissal() = runBlocking {
        blockNow()
        val blocked = notification(1)
        backfill(blocked)
        service.onNotificationRemoved(blocked, null, NotificationListenerService.REASON_CANCEL)
        scope.advanceUntilIdle()
        assertTrue(transport.sent.isEmpty())
    }
}
