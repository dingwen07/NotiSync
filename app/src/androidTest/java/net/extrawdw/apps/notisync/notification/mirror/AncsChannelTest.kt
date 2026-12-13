package net.extrawdw.apps.notisync.notification.mirror

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationChannelGroup
import android.app.NotificationManager
import android.content.Context
import androidx.core.graphics.createBitmap
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.work.NetworkType
import androidx.work.WorkManager
import java.io.File
import java.util.UUID
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import net.extrawdw.apps.notisync.NotiSyncApp
import net.extrawdw.apps.notisync.R
import net.extrawdw.apps.notisync.appicon.AppStoreIconCache
import net.extrawdw.apps.notisync.appicon.AppStoreIconProvider
import net.extrawdw.apps.notisync.appicon.IconFetchResult
import net.extrawdw.apps.notisync.appicon.IconResolver
import net.extrawdw.apps.notisync.assets.AssetCache
import net.extrawdw.apps.notisync.data.MessageStore
import net.extrawdw.apps.notisync.data.QuietDeliveryBehavior
import net.extrawdw.apps.notisync.domain.CALL_MEDIA_IDLE_MS
import net.extrawdw.apps.notisync.domain.MirrorLifecycle
import net.extrawdw.apps.notisync.domain.ONGOING_IDLE_MS
import net.extrawdw.apps.notisync.domain.QuietHoursPolicy
import net.extrawdw.apps.notisync.domain.RenderPhase
import net.extrawdw.apps.notisync.work.MirrorExpiryWorker
import net.extrawdw.notisync.peer.channel.InboundMessage
import net.extrawdw.notisync.protocol.CallType
import net.extrawdw.notisync.protocol.MessageType
import net.extrawdw.notisync.protocol.CapturedNotification
import net.extrawdw.notisync.protocol.ClientId
import net.extrawdw.notisync.protocol.MirrorImportance
import net.extrawdw.notisync.protocol.NotificationAction
import net.extrawdw.notisync.protocol.NotificationStyle
import net.extrawdw.notisync.protocol.OriginPlatform
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class AncsChannelTest {
    private val context: Context = ApplicationProvider.getApplicationContext()
    private val manager = context.getSystemService(NotificationManager::class.java)
    private val bridge = ClientId("ancs-channel-test-${UUID.randomUUID()}")
    private val otherBridge = ClientId("${bridge.value}-other")
    private val phone = CapturedNotification(
        sourceClientId = bridge, sourceKey = "notification", packageName = "example.chat", appLabel = "Chat",
        postTime = 1L, originPlatform = OriginPlatform.IOS_ANCS,
        originDeviceId = "123456abcdef", originDeviceName = "First iPhone",
    )

    @Before
    fun awaitStartupChannelSweep() {
        runBlocking { (context as NotiSyncApp).awaitGraphReady() }
    }

    @After
    fun removeTestGroups() {
        manager.notificationChannelGroups.filter {
            it.id.startsWith("group:${bridge.value}:") || it.id.startsWith("group:${otherBridge.value}:")
        }.forEach { manager.deleteNotificationChannelGroup(it.id) }
    }

    @Test
    fun appStoreIconArrivalKeepsQuietMirrorSilent() = runBlocking {
        InstrumentationRegistry.getInstrumentation().uiAutomation.grantRuntimePermission(
            context.packageName, Manifest.permission.POST_NOTIFICATIONS,
        )
        val dir = File(context.cacheDir, bridge.value)
        try {
            val icons = AppStoreIconProvider(
                AppStoreIconCache(dir),
                fetch = { _, _ -> IconFetchResult.Found(byteArrayOf(1)) },
                decode = { createBitmap(8, 8) },
            )
            val assets = AssetCache(dir)
            val poster = RemoteNotificationPoster(
                context, assets, IconResolver(context, assets, appStoreIcons = icons),
                appStoreIcons = icons, scope = this,
            )
            val capture = phone.copy(
                iosBundleId = phone.packageName, quietDelivery = true, postTime = System.currentTimeMillis(),
            )
            val tag = RemoteNotificationPoster.tagOf(capture.sourceClientId, capture.sourceKey)
            MirrorLifecycle(poster, QuietHoursPolicy()).renderLocal(capture, RenderPhase.INITIAL)

            withTimeout(5_000) {
                var upgraded: Notification?
                do {
                    upgraded = manager.activeNotifications.firstOrNull {
                        it.tag == tag && it.notification.getLargeIcon() != null
                    }?.notification
                    if (upgraded == null) delay(25)
                } while (upgraded == null)
                // AndroidX setSilent(true) lets only the summary alert when posting a grouped child.
                assertEquals(Notification.GROUP_ALERT_SUMMARY, upgraded.groupAlertBehavior)
            }
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun ringingRefreshRetainsTheCallScreenOnlyForAnAlertingCall() = runBlocking {
        InstrumentationRegistry.getInstrumentation().uiAutomation.grantRuntimePermission(
            context.packageName, Manifest.permission.POST_NOTIFICATIONS,
        )
        val dir = File(context.cacheDir, bridge.value)
        try {
            val assets = AssetCache(dir)
            val poster = RemoteNotificationPoster(context, assets, IconResolver(context, assets))
            val call = phone.copy(
                style = NotificationStyle.CALL, callType = CallType.INCOMING, importance = MirrorImportance.HIGH,
                callerName = "Caller", callAnswerIndex = 0, callDeclineIndex = 1,
                actions = listOf(NotificationAction(0, "Answer"), NotificationAction(1, "Decline")),
                postTime = System.currentTimeMillis(),
            )
            val tag = RemoteNotificationPoster.tagOf(call.sourceClientId, call.sourceKey)
            var color = android.graphics.Color.BLUE
            suspend fun post(capture: CapturedNotification, phase: RenderPhase, silent: Boolean): Notification {
                // Wait for this specific revision even when an artwork refresh has the original post time.
                val revision = ++color
                poster.render(capture.copy(accentColor = revision), silent, phase)
                return withTimeout(5_000) {
                    var row: Notification?
                    do {
                        row = manager.activeNotifications.firstOrNull {
                            it.tag == tag && it.notification.color == revision
                        }?.notification
                        if (row == null) delay(25)
                    } while (row == null)
                    row
                }
            }
            val replay = post(call, RenderPhase.REPLAY, silent = true)
            val anchor = requireNotNull(replay.fullScreenIntent)
            assertEquals(anchor, post(call, RenderPhase.ENRICH, silent = true).fullScreenIntent)
            assertEquals(anchor, post(call, RenderPhase.UPDATE, silent = true).fullScreenIntent)

            val live = requireNotNull(post(call, RenderPhase.INITIAL, silent = false).fullScreenIntent)
            assertNotEquals(anchor, live)
            val update = call.copy(silentUpdate = true, postTime = call.postTime + 1)
            for (phase in listOf(RenderPhase.ENRICH, RenderPhase.ICON_UPGRADE, RenderPhase.UPDATE)) {
                val refresh = post(if (phase == RenderPhase.UPDATE) update else call, phase, silent = true)
                assertEquals(live, refresh.fullScreenIntent)
                assertTrue(refresh.flags and Notification.FLAG_ONLY_ALERT_ONCE != 0)
                assertEquals(Notification.GROUP_ALERT_CHILDREN, refresh.groupAlertBehavior)
            }
            val quiet = call.copy(quietDelivery = true, postTime = update.postTime + 1)
            val quietPost = post(quiet, RenderPhase.INITIAL, silent = false)
            assertEquals(anchor, quietPost.fullScreenIntent)
            assertEquals(Notification.GROUP_ALERT_SUMMARY, quietPost.groupAlertBehavior)
            assertEquals(anchor, post(quiet, RenderPhase.ENRICH, silent = true).fullScreenIntent)
        } finally {
            dir.deleteRecursively()
        }
    }

    private fun answeredCall(clearable: Boolean) = phone.copy(
        style = NotificationStyle.CALL, callType = CallType.ONGOING, callerName = "Caller",
        isOngoing = true, isClearable = clearable, callHangUpIndex = 0,
        actions = listOf(NotificationAction(0, "Hang up")), postTime = System.currentTimeMillis() - 60_000L,
    )

    @Test
    fun answeredCallKeepsCallStyleAndExpiresAfterRestart() = runBlocking {
        InstrumentationRegistry.getInstrumentation().uiAutomation.grantRuntimePermission(
            context.packageName, Manifest.permission.POST_NOTIFICATIONS,
        )
        val dir = File(context.cacheDir, bridge.value)
        val assets = AssetCache(dir)
        val poster = RemoteNotificationPoster(context, assets, IconResolver(context, assets))
        val call = answeredCall(clearable = true)
        val tag = RemoteNotificationPoster.tagOf(bridge, call.sourceKey)
        fun row() = manager.activeNotifications.firstOrNull { it.tag == tag }
        var now = System.currentTimeMillis()
        val deadline = now + CALL_MEDIA_IDLE_MS
        try {
            val lifecycle = MirrorLifecycle(poster, QuietHoursPolicy(), now = { now })
            lifecycle.renderLocal(call, RenderPhase.INITIAL)
            withTimeout(5_000) { while (row() == null) delay(25) }
            val sbn = requireNotNull(row())
            val n = sbn.notification
            assertTrue(sbn.isClearable)
            assertTrue(!sbn.isOngoing)
            assertTrue(!n.isMirrorClearable()) // A group swipe must also stay local.
            assertEquals(Notification.CallStyle::class.java.name, n.extras.getString(Notification.EXTRA_TEMPLATE))
            assertEquals(Notification.CallStyle.CALL_TYPE_ONGOING, n.extras.getInt(Notification.EXTRA_CALL_TYPE))
            assertNotNull(n.actions.single().actionIntent)
            assertNotNull(n.deleteIntent)
            val restored = poster.postedExpirations().filter { it.client == bridge }
            assertEquals(deadline, restored.single().expiresAt)
            assertEquals(call.postTime, restored.single().postTime)
            now = deadline - 1
            val restarted = MirrorLifecycle(poster, QuietHoursPolicy(), now = { now })
            restarted.startExpiryTracking(restored) {}
            assertNotNull(row())
            now++
            restarted.expireStaleMirrors()
            withTimeout(5_000) { while (row() != null) delay(25) }
        } finally {
            poster.clear(bridge, call.sourceKey)
            dir.deleteRecursively()
        }
    }

    @Test
    fun startupRetiresAnOldNonDismissibleCallWithoutDeadlineMetadata() = runBlocking {
        InstrumentationRegistry.getInstrumentation().uiAutomation.grantRuntimePermission(
            context.packageName, Manifest.permission.POST_NOTIFICATIONS,
        )
        val dir = File(context.cacheDir, bridge.value)
        val assets = AssetCache(dir)
        val poster = RemoteNotificationPoster(context, assets, IconResolver(context, assets))
        val call = answeredCall(clearable = false)
        val tag = RemoteNotificationPoster.tagOf(bridge, call.sourceKey)
        fun row() = manager.activeNotifications.firstOrNull { it.tag == tag }
        try {
            // Recreate the old combination of a CallStyle template, ongoing flag and no local deadline.
            poster.render(call, silent = true)
            withTimeout(5_000) { while (row() == null) delay(25) }
            val legacy = requireNotNull(row()).notification
            // Post as a new notification. Android can shed an immediate same-tag update in a busy suite.
            manager.cancel(tag, tag.hashCode())
            withTimeout(5_000) { while (row() != null) delay(25) }
            legacy.flags = legacy.flags or Notification.FLAG_ONGOING_EVENT
            manager.notify(tag, tag.hashCode(), legacy)
            withTimeout(5_000) { while (row()?.isOngoing != true) delay(25) }
            val due = requireNotNull(row()).postTime + CALL_MEDIA_IDLE_MS
            val old = poster.postedExpirations().filter { it.client == bridge }
            assertEquals(due, old.single().expiresAt)
            val restarted = MirrorLifecycle(poster, QuietHoursPolicy(), now = { due })
            restarted.startExpiryTracking(old) { assertTrue(!it) }
            withTimeout(5_000) { while (row() != null) delay(25) }
        } finally {
            poster.clear(bridge, call.sourceKey)
            dir.deleteRecursively()
        }
    }

    @Test
    fun liveCallSchedulesOneOfflineSweepAndItsDeleteIntentStopsIt() = runBlocking {
        InstrumentationRegistry.getInstrumentation().uiAutomation.grantRuntimePermission(
            context.packageName, Manifest.permission.POST_NOTIFICATIONS,
        )
        val lifecycle = requireNotNull((context as NotiSyncApp).awaitGraphReady()?.mirrorEngine).lifecycle
        val work = WorkManager.getInstance(context)
        fun activeWork() = work.getWorkInfosByTag(MirrorExpiryWorker::class.java.name)
            .get(5, TimeUnit.SECONDS).filterNot { it.state.isFinished }
        assumeTrue(activeWork().isEmpty())
        val call = phone.copy(callType = CallType.ONGOING, postTime = System.currentTimeMillis(), isClearable = false)
        val tag = RemoteNotificationPoster.tagOf(bridge, call.sourceKey)
        fun row() = manager.activeNotifications.firstOrNull { it.tag == tag }
        try {
            lifecycle.renderLocal(call, RenderPhase.INITIAL)
            lifecycle.renderLocal(call.copy(postTime = call.postTime + 1), RenderPhase.UPDATE)
            withTimeout(5_000) { while (row() == null || activeWork().isEmpty()) delay(25) }
            val sweep = activeWork().single()
            assertEquals(TimeUnit.MINUTES.toMillis(15), sweep.periodicityInfo?.repeatIntervalMillis)
            assertEquals(NetworkType.NOT_REQUIRED, sweep.constraints.requiredNetworkType)
            requireNotNull(row()).notification.deleteIntent.send()
            withTimeout(5_000) { while (row() != null || activeWork().isNotEmpty()) delay(25) }
        } finally {
            lifecycle.clearLocal(bridge, call.sourceKey)
        }
    }

    @Test
    fun sweepReleasesMediaSessionAndPreservesOrdinaryAndLongerLivedSiblings() = runBlocking {
        InstrumentationRegistry.getInstrumentation().uiAutomation.grantRuntimePermission(
            context.packageName, Manifest.permission.POST_NOTIFICATIONS,
        )
        val dir = File(context.cacheDir, bridge.value)
        val assets = AssetCache(dir)
        val sessions = MirrorMediaSessions(context) { _, _, _, _, _, _ -> }
        val poster = RemoteNotificationPoster(context, assets, IconResolver(context, assets), mediaSessions = sessions)
        val start = System.currentTimeMillis()
        val ordinary = phone.copy(postTime = start)
        val media = ordinary.copy(sourceKey = "media", style = NotificationStyle.MEDIA, title = "Track")
        val other = ordinary.copy(sourceKey = "ongoing", isOngoing = true, isClearable = false)
        val mediaTag = RemoteNotificationPoster.tagOf(bridge, media.sourceKey)
        fun row(item: CapturedNotification) = manager.activeNotifications.firstOrNull {
            it.tag == RemoteNotificationPoster.tagOf(bridge, item.sourceKey)
        }
        var now = start
        val lifecycle = MirrorLifecycle(poster, QuietHoursPolicy(), now = { now })
        try {
            for (item in listOf(ordinary, other, media)) lifecycle.renderLocal(item, RenderPhase.INITIAL)
            withTimeout(5_000) { while (row(media) == null || row(other) == null || row(ordinary) == null) delay(25) }
            assertTrue(requireNotNull(row(other)).isOngoing)
            assertNotNull(sessions.refreshArtwork(mediaTag, media, null))
            assertEquals(2, poster.postedExpirations().count { it.client == bridge })
            now = start + CALL_MEDIA_IDLE_MS
            lifecycle.expireStaleMirrors()
            withTimeout(5_000) { while (row(media) != null) delay(25) }
            assertNull(sessions.refreshArtwork(mediaTag, media, null))
            assertNotNull(row(other))
            now = start + ONGOING_IDLE_MS
            lifecycle.expireStaleMirrors()
            withTimeout(5_000) { while (row(other) != null) delay(25) }
            assertNotNull(row(ordinary))
        } finally {
            for (item in listOf(media, other, ordinary)) poster.clear(bridge, item.sourceKey)
            dir.deleteRecursively()
        }
    }

    @Test
    fun pendingSwipeKeepsItsPermissionWhenTheKeyIsReposted() = runBlocking {
        InstrumentationRegistry.getInstrumentation().uiAutomation.grantRuntimePermission(
            context.packageName, Manifest.permission.POST_NOTIFICATIONS,
        )
        val dir = File(context.cacheDir, bridge.value)
        val assets = AssetCache(dir)
        val poster = RemoteNotificationPoster(context, assets, IconResolver(context, assets))
        val tag = RemoteNotificationPoster.tagOf(bridge, phone.sourceKey)
        val start = System.currentTimeMillis()
        suspend fun post(item: CapturedNotification): Notification {
            poster.render(item, silent = true)
            fun row() = manager.activeNotifications.firstOrNull { it.tag == tag }?.notification
            withTimeout(5_000) { while (row()?.`when` != item.postTime) delay(25) }
            // Keep the pending delete callback while the row is gone. Posting the replacement as a
            // new row also avoids Android rate-limiting rapid updates in a busy instrumentation suite.
            val posted = requireNotNull(row())
            manager.cancel(tag, tag.hashCode())
            withTimeout(5_000) { while (row() != null) delay(25) }
            return posted
        }
        try {
            val protected = post(phone.copy(postTime = start, isClearable = false))
            val ordinary = post(phone.copy(postTime = start + 1))
            val edited = post(phone.copy(postTime = start + 2, text = "New text"))
            assertTrue(!protected.isMirrorClearable() && ordinary.isMirrorClearable())
            assertNotEquals(protected.deleteIntent, ordinary.deleteIntent)
            assertEquals(ordinary.deleteIntent, edited.deleteIntent)
        } finally {
            poster.clear(bridge, phone.sourceKey)
            dir.deleteRecursively()
        }
    }

    @Test
    fun artworkAfterSystemRemovalDoesNotRestoreAnOrdinaryRow() = runBlocking {
        InstrumentationRegistry.getInstrumentation().uiAutomation.grantRuntimePermission(
            context.packageName, Manifest.permission.POST_NOTIFICATIONS,
        )
        val dir = File(context.cacheDir, bridge.value)
        val assets = AssetCache(dir)
        val poster = RemoteNotificationPoster(context, assets, IconResolver(context, assets))
        val capture = phone.copy(postTime = System.currentTimeMillis(), isClearable = false)
        val tag = RemoteNotificationPoster.tagOf(bridge, capture.sourceKey)
        fun row() = manager.activeNotifications.firstOrNull { it.tag == tag }
        try {
            poster.render(capture, silent = true)
            withTimeout(5_000) { while (row() == null) delay(25) }
            assertTrue(!requireNotNull(row()).notification.isMirrorClearable())
            manager.cancel(tag, tag.hashCode())
            withTimeout(5_000) { while (row() != null) delay(25) }
            poster.render(capture, silent = true, phase = RenderPhase.ENRICH)
            poster.render(capture, silent = true, phase = RenderPhase.ICON_UPGRADE)
            delay(250)
            assertNull(row())
        } finally {
            poster.clear(bridge, capture.sourceKey)
            dir.deleteRecursively()
        }
    }

    @Test
    fun suppressedAnswerSurvivesReopeningTheLifecycleStore() {
        val dir = File(context.cacheDir, bridge.value)
        val assets = AssetCache(dir)
        val poster = RemoteNotificationPoster(context, assets, IconResolver(context, assets))
        val policy = QuietHoursPolicy(behavior = { QuietDeliveryBehavior.SUPPRESS })
        val incoming = phone.copy(postTime = System.currentTimeMillis(), callType = CallType.INCOMING)
        val answer = incoming.copy(callType = CallType.ONGOING, postTime = incoming.postTime + 1, quietDelivery = true)
        val message = InboundMessage(bridge, true, MessageType.NOTIFICATION, ByteArray(0))
        try {
            MessageStore(context).use { store ->
                assertNull(MirrorLifecycle(poster, policy, store).receive(answer, message))
            }
            // A new lifecycle has no in-memory revisions. The persisted answer must win over
            // the original NORMAL-priority notification even after process recreation.
            MessageStore(context).use { store ->
                assertNull(MirrorLifecycle(poster, policy, store).receive(incoming, message))
            }
        } finally {
            poster.clear(bridge, phone.sourceKey)
            dir.deleteRecursively()
        }
    }

    @Test
    fun replacingMediaWithAnOrdinaryRowReleasesOnlyTheSession() = runBlocking {
        InstrumentationRegistry.getInstrumentation().uiAutomation.grantRuntimePermission(
            context.packageName, Manifest.permission.POST_NOTIFICATIONS,
        )
        val dir = File(context.cacheDir, bridge.value)
        val assets = AssetCache(dir)
        val sessions = MirrorMediaSessions(context) { _, _, _, _, _, _ -> }
        val poster = RemoteNotificationPoster(context, assets, IconResolver(context, assets), mediaSessions = sessions)
        val media = phone.copy(style = NotificationStyle.MEDIA, postTime = System.currentTimeMillis(), title = "Track")
        val replacement = phone.copy(postTime = media.postTime + 1, title = "Message")
        val tag = RemoteNotificationPoster.tagOf(bridge, media.sourceKey)
        fun row() = manager.activeNotifications.firstOrNull { it.tag == tag }?.notification
        val lifecycle = MirrorLifecycle(poster, QuietHoursPolicy())
        try {
            lifecycle.renderLocal(media, RenderPhase.INITIAL)
            withTimeout(5_000) { while (row() == null) delay(25) }
            assertNotNull(sessions.refreshArtwork(tag, media, null))
            lifecycle.renderLocal(replacement, RenderPhase.UPDATE)
            withTimeout(5_000) { while (row()?.`when` != replacement.postTime) delay(25) }
            assertNull(sessions.refreshArtwork(tag, media, null))
            assertTrue(poster.postedExpirations().none { it.client == bridge })
            assertEquals("Message", requireNotNull(row()).extras.getCharSequence(Notification.EXTRA_TITLE).toString())
        } finally {
            lifecycle.clearLocal(bridge, media.sourceKey)
            dir.deleteRecursively()
        }
    }

    @Test
    fun delayedArtworkCannotRestoreClearedMedia() = runBlocking {
        InstrumentationRegistry.getInstrumentation().uiAutomation.grantRuntimePermission(
            context.packageName, Manifest.permission.POST_NOTIFICATIONS,
        )
        val dir = File(context.cacheDir, bridge.value)
        val assets = AssetCache(dir)
        val sessions = MirrorMediaSessions(context) { _, _, _, _, _, _ -> }
        val poster = RemoteNotificationPoster(context, assets, IconResolver(context, assets), mediaSessions = sessions)
        val media = phone.copy(style = NotificationStyle.MEDIA, postTime = System.currentTimeMillis(), title = "Track")
        val tag = RemoteNotificationPoster.tagOf(bridge, media.sourceKey)
        fun posted() = manager.activeNotifications.any { it.tag == tag }
        try {
            poster.render(media)
            withTimeout(5_000) { while (!posted()) delay(25) }
            assertNotNull(sessions.refreshArtwork(tag, media, null))
            poster.clear(bridge, media.sourceKey)
            withTimeout(5_000) { while (posted()) delay(25) }
            for (phase in listOf(RenderPhase.ENRICH, RenderPhase.ICON_UPGRADE)) {
                poster.render(media, silent = true, phase = phase)
                assertNull(sessions.refreshArtwork(tag, media, null))
                assertTrue(!posted())
            }
        } finally {
            poster.clear(bridge, media.sourceKey)
            dir.deleteRecursively()
        }
    }

    @Test
    fun sharingReusesChannelsOnlyWithinTheSameBridgeAndApp() {
        val nextPhone = phone.copy(originDeviceId = "fedcba654321", originDeviceName = "Second iPhone")
        val original = MirrorChannels.ensure(context, phone, "Pixel")
        assertEquals("channel:${bridge.value}:123456abcdef:example.chat:_ios", original)
        assertNotEquals(original, MirrorChannels.ensure(context, nextPhone, "Pixel"))

        val shared = MirrorChannels.ensure(context, phone, "Pixel", shareIphoneAppChannels = true)
        assertNotEquals(original, shared)
        assertEquals(shared, MirrorChannels.ensure(context, nextPhone, "Pixel", true))
        val sharedGroup = manager.getNotificationChannel(shared).group
        assertNotEquals(manager.getNotificationChannel(original).group, sharedGroup)
        assertEquals(context.getString(R.string.mirror_shared_iphone_apps, "Pixel"),
            manager.getNotificationChannelGroup(sharedGroup).name.toString())
        val otherApp = MirrorChannels.ensure(context, phone.copy(packageName = "example.mail"), "Pixel", true)
        assertNotEquals(shared, otherApp)
        assertEquals(sharedGroup, manager.getNotificationChannel(otherApp).group)
        val otherSender = MirrorChannels.ensure(context, phone.copy(sourceClientId = otherBridge), "Pixel", true)
        assertNotEquals(shared, otherSender)
        assertNotEquals(sharedGroup, manager.getNotificationChannel(otherSender).group)
        assertEquals(original, MirrorChannels.ensure(context, phone, "Pixel"))
    }

    @Test
    fun deleteAncsRemovesSharedPerPhoneAndLegacyGroupsOnly() {
        // This diagnostic operates on the whole installation. Only exercise it with a clean mirror inventory.
        assumeTrue(manager.notificationChannelGroups.none { it.id.startsWith("group:") })
        val android = phone.copy(originPlatform = OriginPlatform.ANDROID_LOCAL, originDeviceId = null,
            originDeviceName = null, channelId = "source:with:colons:_ios")
        val androidChannel = MirrorChannels.ensure(context, android, "Pixel", true)
        assertEquals(androidChannel, MirrorChannels.ensure(context, android, "Pixel"))
        val perPhone = MirrorChannels.ensure(context, phone, "Pixel")
        val shared = MirrorChannels.ensure(context, phone.copy(sourceClientId = otherBridge), "Tablet", true)
        val legacyGroup = "group:${bridge.value}:123456abcdef:example.chat"
        val legacyChannel = "channel:${bridge.value}:123456abcdef:example.chat:_default"
        manager.createNotificationChannelGroup(NotificationChannelGroup(legacyGroup, "Old chat"))
        manager.createNotificationChannel(NotificationChannel(legacyChannel, "Chat", NotificationManager.IMPORTANCE_LOW).apply {
            group = legacyGroup
        })
        val deletedGroups = listOf(perPhone, shared, legacyChannel).map { manager.getNotificationChannel(it).group }

        assertEquals(3, MirrorChannels.deleteAncs(context))
        deletedGroups.forEach { assertNull(manager.getNotificationChannelGroup(it)) }
        listOf(perPhone, shared, legacyChannel).forEach { assertNull(manager.getNotificationChannel(it)) }
        assertNotNull(manager.getNotificationChannel(androidChannel))
        assertEquals(0, MirrorChannels.deleteAncs(context))
        assertEquals(shared, MirrorChannels.ensure(context, phone.copy(sourceClientId = otherBridge), "Tablet", true))
    }
}
