package net.extrawdw.apps.notisync.ios

import net.extrawdw.apps.notisync.domain.MirrorLifecycle
import net.extrawdw.apps.notisync.domain.MirrorRenderer
import net.extrawdw.apps.notisync.domain.QuietHoursPolicy
import net.extrawdw.apps.notisync.domain.RenderPhase
import net.extrawdw.notisync.peer.channel.InboundMessage
import net.extrawdw.notisync.peer.channel.Recipients
import net.extrawdw.notisync.protocol.CallType
import net.extrawdw.notisync.protocol.CapturedNotification
import net.extrawdw.notisync.protocol.ClientId
import net.extrawdw.notisync.protocol.MessageType
import net.extrawdw.notisync.protocol.Urgency
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AncsSessionTest {
    private val session = AncsSession()
    private val phone = ClientId("bridge")
    private val packet = Ancs.SourcePacket(Ancs.EVENT_ADDED, 0, Ancs.CAT_INCOMING_CALL, 1, 42)
    private val record = AncsRecord(packet, "phone", "Phone", "Caller", null, "Calling",
        "20261212T020000", "Answer", "Decline")
    private fun map(value: AncsRecord) =
        AncsNotificationMapper.map(phone, value, "origin", "iPhone", null, 1L).copy(quietDelivery = true)

    @Test fun removalBeforeAttributeOrIconCompletionInvalidatesBothSinks() {
        val pending = session.begin(42)
        val removal = session.begin(42)
        removal.remove { error("There was no published mirror") }
        removal.finish()
        assertNull(pending.publish(map(record)) { error("Stale local post") })
        assertNull(session[42])
    }

    @Test fun aSupersededLookupCannotClearANewerEventOrAnotherUid() {
        val oldest = session.begin(42)
        val latest = session.begin(42)
        val other = session.begin(43)
        oldest.finish()
        assertTrue(latest.isCurrent())
        latest.publish(map(record)) {}
        latest.finish()
        val removal = session.begin(42)
        var removed: AncsSession.Active? = null
        removal.remove { removed = it }
        assertEquals(false, removed?.canSyncDismissal)
        assertNull(session[42])
        assertTrue(other.isCurrent())
    }

    @Test fun sameDateAnswerWinsEvenWhenTheQuietInitialPostArrivesLast() {
        val modified = record.copy(source = packet.copy(eventId = Ancs.EVENT_MODIFIED),
            positiveActionLabel = null, negativeActionLabel = "Hang up")
        val first = requireNotNull(session.begin(42).publish(map(record)) {})
        val answer = requireNotNull(session.begin(42).publish(map(modified)) {})
        assertEquals(first.postTime + 1, answer.postTime)
        val policy = QuietHoursPolicy()
        val audience = Recipients.OwnMeshFiltered(excludedPlatforms = setOf("ios"))
        assertEquals(Urgency.NORMAL, policy.deliveries(first, audience).single().urgency)
        assertEquals(Urgency.HIGH, policy.deliveries(answer, audience).single().urgency)
        val shown = mutableListOf<CallType?>()
        val lifecycle = MirrorLifecycle(object : MirrorRenderer {
            override fun render(notif: CapturedNotification, silent: Boolean, phase: RenderPhase, expiresAt: Long?) {
                assertTrue(silent)
                shown.add(notif.callType)
            }
            override fun clear(sourceClientId: ClientId, sourceKey: String, ringingOnly: Boolean) = Unit
        }, policy)
        val message = InboundMessage(phone, true, MessageType.NOTIFICATION, ByteArray(0))
        lifecycle.receive(answer, message)
        assertNull(lifecycle.receive(first, message))
        assertEquals(listOf(CallType.ONGOING), shown)
    }
}
