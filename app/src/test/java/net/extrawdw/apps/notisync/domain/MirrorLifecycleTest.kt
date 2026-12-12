package net.extrawdw.apps.notisync.domain

import net.extrawdw.apps.notisync.data.QuietDeliveryBehavior
import net.extrawdw.notisync.peer.channel.InboundMessage
import net.extrawdw.notisync.protocol.CallType
import net.extrawdw.notisync.protocol.CapturedNotification
import net.extrawdw.notisync.protocol.ClientId
import net.extrawdw.notisync.protocol.DismissEvent
import net.extrawdw.notisync.protocol.MessageType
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
    private val renderer = object : MirrorRenderer {
        override fun render(notif: CapturedNotification, silent: Boolean, phase: RenderPhase) {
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
