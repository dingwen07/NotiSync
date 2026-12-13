package net.extrawdw.apps.notisync.domain

import net.extrawdw.apps.notisync.data.QuietDeliveryBehavior
import net.extrawdw.notisync.peer.channel.InboundMessage
import net.extrawdw.notisync.protocol.CallType
import net.extrawdw.notisync.protocol.CapturedNotification
import net.extrawdw.notisync.protocol.ClientId
import net.extrawdw.notisync.protocol.DismissEvent
import net.extrawdw.notisync.protocol.MessageType
import net.extrawdw.notisync.protocol.MirrorCategory
import net.extrawdw.notisync.protocol.NotificationStyle
import net.extrawdw.notisync.protocol.OriginPlatform
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Test
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

class MirrorLifecycleTest {
    private val source = ClientId("source")
    private val item = CapturedNotification(source, "key", "package", "App", postTime = 90L)
    private val inbound = InboundMessage(source, true, MessageType.NOTIFICATION, ByteArray(0))
    private val effects = CopyOnWriteArrayList<String>()
    private val upgrades = mutableListOf<() -> Unit>()
    private val deadlines = mutableListOf<Long?>()
    private val renderer = object : MirrorRenderer {
        override fun render(notif: CapturedNotification, silent: Boolean, phase: RenderPhase, expiresAt: Long?) {
            deadlines.add(expiresAt)
            effects.add("$phase ${notif.postTime} silent=$silent")
        }

        override fun requestIconUpgrade(notif: CapturedNotification, onReady: () -> Unit) {
            upgrades.add(onReady)
        }

        override fun clear(sourceClientId: ClientId, sourceKey: String, ringingOnly: Boolean) {
            effects.add("clear ringingOnly=$ringingOnly")
        }
    }
    private val quiet = QuietHoursPolicy(behavior = { QuietDeliveryBehavior.SUPPRESS })

    @Test fun onlyLiveControlsAndOngoingChildrenHaveAnIdleDeadline() {
        val call = item.copy(category = MirrorCategory.CALL, isOngoing = true)
        assertNull(item.mirrorLifetimeMs())
        assertNull(call.mirrorLifetimeMs()) // Ringing, despite the source flag.
        assertNull(call.copy(callType = CallType.SCREENING).mirrorLifetimeMs())
        assertNull(call.copy(isOngoing = false, originPlatform = OriginPlatform.IOS_ANCS).mirrorLifetimeMs())
        assertNull(item.copy(isGroupSummary = true, isOngoing = true).mirrorLifetimeMs())
        val twoHours = TimeUnit.HOURS.toMillis(2)
        assertEquals(twoHours, call.copy(isForegroundService = true).mirrorLifetimeMs())
        assertEquals(twoHours, item.copy(callType = CallType.ONGOING).mirrorLifetimeMs())
        assertEquals(twoHours, item.copy(style = NotificationStyle.MEDIA).mirrorLifetimeMs())
        assertEquals(twoHours, item.copy(style = NotificationStyle.DECORATED_MEDIA_CUSTOM_VIEW).mirrorLifetimeMs())
        assertEquals(TimeUnit.HOURS.toMillis(24), item.copy(isOngoing = true).mirrorLifetimeMs())
    }

    @Test fun expiryUsesReceiptTimeAndRetiresOnlyTheExpiredSourceVersion() {
        var now = 10_000L
        val schedule = mutableListOf<Boolean>()
        val lifecycle = MirrorLifecycle(renderer, quiet, now = { now })
        lifecycle.startExpiryTracking(emptyList()) { schedule.add(it) }
        val call = item.copy(callType = CallType.ONGOING)
        lifecycle.receive(call, inbound)
        now += CALL_MEDIA_IDLE_MS - 1
        val duplicate = requireNotNull(lifecycle.receive(call, inbound))
        duplicate.enrich()
        upgrades.last().invoke()
        assertEquals(List(4) { 10_000L + CALL_MEDIA_IDLE_MS }, deadlines)
        lifecycle.expireStaleMirrors()
        assertEquals(4, effects.size)
        now++
        lifecycle.expireStaleMirrors()
        lifecycle.expireStaleMirrors()
        duplicate.enrich()
        upgrades.last().invoke()
        assertEquals(5, effects.size)
        assertEquals("clear ringingOnly=false", effects.last())
        assertEquals(listOf(false, true, false), schedule)
        assertNull(lifecycle.receive(call, inbound))
        // This source's clock is far behind the receiver's.
        requireNotNull(lifecycle.receive(call.copy(postTime = call.postTime + 1), inbound))
        assertEquals(now + CALL_MEDIA_IDLE_MS, deadlines.last())
    }

    @Test fun freshUpdateAndOrdinaryReplacementSupersedeOldDeadlines() {
        var now = 1_000L
        val lifecycle = MirrorLifecycle(renderer, quiet, now = { now })
        val media = item.copy(style = NotificationStyle.MEDIA)
        lifecycle.renderLocal(media, RenderPhase.INITIAL)
        now += CALL_MEDIA_IDLE_MS - 10
        lifecycle.renderLocal(media.copy(postTime = 91L), RenderPhase.UPDATE)
        now += 10
        lifecycle.expireStaleMirrors()
        assertEquals(2, effects.size)
        lifecycle.renderLocal(item.copy(postTime = 92L), RenderPhase.UPDATE)
        now += ONGOING_IDLE_MS
        lifecycle.expireStaleMirrors()
        assertEquals(3, effects.size)
        assertNull(deadlines.last())
    }

    @Test fun startupSweepsOverdueMirrorsAndDismissalStopsTheLastScheduledCheck() {
        val schedule = mutableListOf<Boolean>()
        val lifecycle = MirrorLifecycle(renderer, quiet, now = { 500L })
        val old = MirrorExpiry(source, "old", 25L, 500L)
        val live = MirrorExpiry(source, "live", 35L, 501L)
        lifecycle.startExpiryTracking(listOf(old, live)) { schedule.add(it) }
        assertEquals(listOf("clear ringingOnly=false"), effects)
        lifecycle.dismissRemote(DismissEvent(source, "live", 34L))
        assertEquals(listOf(true), schedule)
        lifecycle.dismissLocal(source, "live")
        assertEquals(listOf(true, false), schedule)
    }

    @Test fun suppressedAnswerCannotRunBetweenAcceptanceAndTheRingingPost() {
        val accepted = CountDownLatch(1)
        val release = CountDownLatch(1)
        val answering = CountDownLatch(1)
        val lifecycle = MirrorLifecycle(renderer, quiet, acks = object : MirrorAckIndex {
            override fun onDismissed(sourceClientId: ClientId, sourceKey: String) = Unit
            override fun recordMirror(sourceClientId: ClientId, sourceKey: String, messageId: String) {
                accepted.countDown()
                check(release.await(5, TimeUnit.SECONDS))
            }
        })
        val pool = Executors.newFixedThreadPool(2)
        try {
            val ringing = pool.submit { lifecycle.receive(item.copy(callType = CallType.INCOMING), inbound) }
            check(accepted.await(5, TimeUnit.SECONDS))
            val answered = pool.submit {
                answering.countDown()
                lifecycle.receive(item.copy(callType = CallType.ONGOING, postTime = 95L, quietDelivery = true), inbound)
            }
            check(answering.await(5, TimeUnit.SECONDS))
            assertThrows(TimeoutException::class.java) { answered.get(100, TimeUnit.MILLISECONDS) }
            release.countDown()
            ringing.get(5, TimeUnit.SECONDS)
            answered.get(5, TimeUnit.SECONDS)
            upgrades.single().invoke()
            assertEquals(listOf("INITIAL 90 silent=false", "clear ringingOnly=true"), effects)
        } finally {
            release.countDown()
            pool.shutdownNow()
        }
    }

    @Test fun staleArtworkCannotReplaceANewerRowOrRestoreADismissedOne() {
        val lifecycle = MirrorLifecycle(renderer, quiet)
        val first = requireNotNull(lifecycle.receive(item, inbound))
        val second = requireNotNull(lifecycle.receive(item.copy(title = "revision"), inbound))
        first.enrich()
        upgrades.first().invoke()
        second.enrich()
        lifecycle.dismissRemote(DismissEvent(source, item.sourceKey, 91L))
        second.enrich()
        upgrades.last().invoke()
        assertNull(lifecycle.receive(item, inbound))
        assertEquals(listOf("INITIAL 90 silent=false", "INITIAL 90 silent=false",
            "ENRICH 90 silent=true", "clear ringingOnly=false"), effects)
    }

    @Test fun localSwipeSuppressionAndBridgeRemovalEachInvalidateArtwork() {
        val lifecycle = MirrorLifecycle(renderer, quiet, now = { 91L })
        val first = requireNotNull(lifecycle.receive(item, inbound))
        lifecycle.dismissLocal(source, item.sourceKey)
        first.enrich()
        val second = requireNotNull(lifecycle.receive(item.copy(postTime = 92L), inbound))
        assertNull(lifecycle.receive(item.copy(postTime = 93L, quietDelivery = true), inbound))
        second.enrich()
        lifecycle.renderLocal(item, RenderPhase.REPLAY)
        upgrades.last().invoke()
        lifecycle.clearLocal(source, item.sourceKey)
        upgrades.forEach { it() }
        assertEquals(listOf("INITIAL 90 silent=false", "clear ringingOnly=false", "INITIAL 92 silent=false",
            "REPLAY 90 silent=true", "ICON_UPGRADE 90 silent=true", "clear ringingOnly=false"), effects)
    }
}
