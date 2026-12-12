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
import java.io.File
import java.util.UUID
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
import net.extrawdw.apps.notisync.domain.MirrorLifecycle
import net.extrawdw.apps.notisync.domain.QuietHoursPolicy
import net.extrawdw.apps.notisync.domain.RenderPhase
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
