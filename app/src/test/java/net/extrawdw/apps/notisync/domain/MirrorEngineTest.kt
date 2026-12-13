package net.extrawdw.apps.notisync.domain

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import net.extrawdw.apps.notisync.channel.InboundMessage
import net.extrawdw.apps.notisync.channel.SecureChannel
import net.extrawdw.apps.notisync.data.ActivityEvent
import net.extrawdw.apps.notisync.data.QuietHoursDirection
import net.extrawdw.apps.notisync.data.QuietHoursWindow
import net.extrawdw.apps.notisync.data.QuietDeliveryBehavior
import net.extrawdw.apps.notisync.data.ActivityLog
import net.extrawdw.apps.notisync.testsupport.testChannel
import net.extrawdw.apps.notisync.testsupport.CapturingTransport
import net.extrawdw.apps.notisync.transport.DeliveryMode
import net.extrawdw.apps.notisync.testsupport.FakeTrustState
import net.extrawdw.apps.notisync.testsupport.newHpke
import net.extrawdw.apps.notisync.testsupport.newSigner
import net.extrawdw.apps.notisync.testsupport.peerOf
import net.extrawdw.apps.notisync.testsupport.seal
import net.extrawdw.apps.notisync.testsupport.TestActivityText
import net.extrawdw.notisync.protocol.ActionEvent
import net.extrawdw.notisync.protocol.ActionKind
import net.extrawdw.notisync.protocol.AssetRole
import net.extrawdw.notisync.protocol.CapturedNotification
import net.extrawdw.notisync.protocol.Capability
import net.extrawdw.notisync.protocol.CallType
import net.extrawdw.notisync.protocol.ClientId
import net.extrawdw.notisync.protocol.ConversationMessage
import net.extrawdw.notisync.protocol.DataSync
import net.extrawdw.notisync.protocol.DataSyncKind
import net.extrawdw.notisync.protocol.DismissEvent
import net.extrawdw.notisync.protocol.GroupAlertBehavior
import net.extrawdw.notisync.protocol.MessageType
import net.extrawdw.notisync.protocol.Urgency
import net.extrawdw.notisync.protocol.MirrorCategory
import net.extrawdw.notisync.protocol.MirrorImportance
import net.extrawdw.notisync.protocol.NotificationStyle
import net.extrawdw.notisync.protocol.OriginPlatform
import net.extrawdw.notisync.protocol.PrivateAssetRef
import net.extrawdw.notisync.protocol.ProtocolCodec
import net.extrawdw.notisync.protocol.crypto.EnvelopeCrypto
import net.extrawdw.notisync.protocol.Envelope
import net.extrawdw.notisync.protocol.SendResult
import net.extrawdw.notisync.protocol.Transport
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/** The notification application over the channel: own-mesh capture + inbound render, ownDevice gated. */
class MirrorEngineTest {

    private class RecordingRenderer : MirrorRenderer {
        var renders = 0
        var silentRenders = 0
        var lastPhase: RenderPhase? = null
        val cleared = mutableListOf<Pair<ClientId, String>>()
        val clearedRingingCalls = mutableListOf<Pair<ClientId, String>>()
        override fun render(notif: CapturedNotification, silent: Boolean, phase: RenderPhase, expiresAt: Long?) {
            renders++
            lastPhase = phase
            if (silent) silentRenders++
        }

        override fun clear(sourceClientId: ClientId, sourceKey: String, ringingOnly: Boolean) {
            val calls = if (ringingOnly) clearedRingingCalls else cleared
            calls.add(sourceClientId to sourceKey)
        }
    }

    /** Reports every ref as still-missing so onNotification fires an ASSET_MISSING repair request. */
    private class MissingResolver(private val missing: List<PrivateAssetRef>) : AssetResolver {
        override suspend fun ensureLocal(refs: List<PrivateAssetRef>, trigger: AssetTrigger) =
            ResolveResult(newlyAvailable = false, stillMissing = missing)

        override suspend fun repair(assetHash: String, sourceClientId: ClientId): PrivateAssetRef? =
            null
    }

    private class RecordingMissingResolver : AssetResolver {
        var requested: List<PrivateAssetRef> = emptyList()
        override suspend fun ensureLocal(
            refs: List<PrivateAssetRef>,
            trigger: AssetTrigger,
        ): ResolveResult {
            requested = refs
            return ResolveResult(newlyAvailable = false, stillMissing = refs)
        }

        override suspend fun repair(assetHash: String, sourceClientId: ClientId): PrivateAssetRef? =
            null
    }

    /** Reports every ref as freshly available, so onNotification fires the silent enrichment re-render. */
    private class AvailableResolver : AssetResolver {
        override suspend fun ensureLocal(refs: List<PrivateAssetRef>, trigger: AssetTrigger) =
            ResolveResult(newlyAvailable = true, stillMissing = emptyList())

        override suspend fun repair(assetHash: String, sourceClientId: ClientId): PrivateAssetRef? =
            null
    }

    private fun ref(source: ClientId) = PrivateAssetRef(
        role = AssetRole.LARGE_ICON, assetHash = "h", mimeType = "image/png", sizeBytes = 1,
        sourceClientId = source, assetId = "a", assetKey = byteArrayOf(1),
    )

    private fun sampleNotif(source: ClientId) = CapturedNotification(
        sourceClientId = source, sourceKey = "0|com.x|1|t", packageName = "com.x", appLabel = "X",
        title = "t", text = "x", style = NotificationStyle.DEFAULT, category = MirrorCategory.MESSAGE,
        importance = MirrorImportance.DEFAULT, postTime = 1L,
    )

    /** A notification bridged from an iPhone over ANCS: ANCS-shaped key, IOS_ANCS origin, iPhone name. */
    private fun iosNotif(source: ClientId) = CapturedNotification(
        sourceClientId = source, sourceKey = "ancs|ip|com.x|7", packageName = "com.x",
        appLabel = "WhatsApp", title = "t", text = "x", style = NotificationStyle.DEFAULT,
        category = MirrorCategory.MESSAGE, importance = MirrorImportance.HIGH, postTime = 1L,
        originPlatform = OriginPlatform.IOS_ANCS, originDeviceName = "Dingwen's iPhone",
        originDeviceId = "ip",
    )

    private fun engine(
        me: net.extrawdw.notisync.protocol.crypto.IdentitySigner,
        myHpkePrivate: ByteArray,
        trust: FakeTrustState,
        renderer: MirrorRenderer,
        transport: Transport = CapturingTransport(),
        activityLog: ActivityLog = ActivityLog(),
        quietHours: QuietHoursPolicy = QuietHoursPolicy(),
        assetResolver: AssetResolver? = null,
        ackIndex: MirrorAckIndex? = null,
        now: () -> Long = { System.currentTimeMillis() },
    ): Pair<SecureChannel, MirrorEngine> {
        val channel = testChannel(me, myHpkePrivate, trust, transport)
        val mirror = MirrorEngine(
            channel = channel,
            renderer = renderer,
            activityLog = activityLog,
            scope = CoroutineScope(Dispatchers.Unconfined),
            activityText = TestActivityText,
            quietHours = quietHours,
            assetResolver = assetResolver,
            ackIndex = ackIndex,
            now = now,
        )
        mirror.register()
        return channel to mirror
    }

    @Test
    fun quietAnswerFanoutKeepsTheDeliveredAudienceWhenTheOtherFails() = runBlocking<Unit> {
        val me = newSigner()
        val android = newSigner()
        val ios = newSigner()
        val routedDisplay = listOf(Capability.DISPLAY, Capability.CAPABILITY_ROUTING_V1)
        val trust = FakeTrustState().apply {
            peers.value = listOf(
                peerOf(android, newHpke().publicKeyset, capabilities = routedDisplay +
                    listOf(Capability.DISPLAY_NOTIFICATION_UPDATES, Capability.PUSH_FILTERING)),
                peerOf(ios, newHpke().publicKeyset, platform = "iOS", capabilities = routedDisplay),
            )
        }
        val capturing = CapturingTransport()
        var failing = setOf(Urgency.HIGH)
        val transport = object : Transport by capturing {
            override suspend fun send(envelope: Envelope, urgency: Urgency): SendResult {
                check(urgency !in failing) { "$urgency transport offline" }
                return capturing.send(envelope, urgency)
            }
        }
        val (_, mirror) = engine(me, newHpke().privateKeyset, trust, RecordingRenderer(), transport)
        val answered = iosNotif(me.clientId).copy(
            category = MirrorCategory.CALL, callType = CallType.ONGOING, quietDelivery = true,
        )

        // The live Android audience fails; the iPhone Inbox copy is still delivered and counted.
        assertEquals(1, mirror.captureLocal(answered))
        assertEquals(listOf(ios.clientId), capturing.envelopes.single().recipientIds())
        assertEquals(Urgency.NORMAL, capturing.sent.single().second)

        // With nothing delivered, the first failure surfaces to the caller.
        failing = setOf(Urgency.HIGH, Urgency.NORMAL)
        assertThrows(IllegalStateException::class.java) { runBlocking { mirror.captureLocal(answered) } }
    }

    @Test
    fun quietHoursStampCaptureAndDataSyncWithoutChangingTheirMessageTypes() = runBlocking {
        val me = newSigner()
        val peer = newSigner()
        val peerHpke = newHpke()
        val trust = FakeTrustState().apply {
            peers.value = listOf(peerOf(peer, peerHpke.publicKeyset, ownDevice = true, platform = "android"))
        }
        val transport = CapturingTransport()
        var quiet = true
        val policy = QuietHoursPolicy(globalWindows = {
            if (quiet) listOf(QuietHoursWindow(0, 1440)) else emptyList()
        })
        val (_, mirror) = engine(me, newHpke().privateKeyset, trust, RecordingRenderer(), transport, quietHours = policy)
        for (duringQuietHours in listOf(true, false)) {
            quiet = duringQuietHours
            val notification = policy.atCapture(sampleNotif(me.clientId))
            // Neither transport may reevaluate the source schedule after a boundary or settings change.
            quiet = !duringQuietHours
            mirror.captureLocal(notification)
            val (postEnvelope, urgency) = transport.sent.last()
            assertEquals(MessageType.NOTIFICATION, postEnvelope.typ)
            assertEquals(if (duringQuietHours) Urgency.NORMAL else Urgency.HIGH, urgency)
            assertEquals(notification.copy(quietDelivery = duringQuietHours), ProtocolCodec.decodeFromCbor<CapturedNotification>(
                EnvelopeCrypto.open(postEnvelope, peer.clientId, peerHpke.privateKeyset)))

            mirror.sendNotificationViaDataSync(notification)
            val (syncEnvelope, syncUrgency) = transport.sent.last()
            assertEquals(MessageType.DATA_SYNC, syncEnvelope.typ)
            assertEquals(Urgency.NORMAL, syncUrgency)
            val sync = ProtocolCodec.decodeFromCbor<DataSync>(
                EnvelopeCrypto.open(syncEnvelope, peer.clientId, peerHpke.privateKeyset))
            assertEquals(notification.copy(quietDelivery = duringQuietHours), sync.notification)
        }
    }

    @Test
    fun quietAnswersReachLiveAndroidMirrorsAndEligibleIphoneInboxesAtDistinctPriorities() = runBlocking {
        val me = newSigner()
        val android = newSigner()
        val androidKey = newHpke()
        val ios = newSigner()
        val iosKey = newHpke()
        val routedDisplay = listOf(Capability.DISPLAY, Capability.CAPABILITY_ROUTING_V1)
        val trust = FakeTrustState().apply {
            peers.value = listOf(
                peerOf(android, androidKey.publicKeyset, capabilities = routedDisplay +
                    listOf(Capability.DISPLAY_NOTIFICATION_UPDATES, Capability.PUSH_FILTERING)),
                peerOf(ios, iosKey.publicKeyset, platform = "iOS", capabilities = routedDisplay),
            )
        }
        val transport = CapturingTransport()
        val (_, mirror) = engine(me, newHpke().privateKeyset, trust, RecordingRenderer(), transport)
        val ancs = iosNotif(me.clientId).copy(category = MirrorCategory.CALL, callType = CallType.ONGOING)
        val local = sampleNotif(me.clientId).copy(category = MirrorCategory.CALL, isForegroundService = true)
        for (call in listOf(ancs, local)) {
            for (allowIos in listOf(true, false)) {
                transport.sent.clear()
                val marked = call.copy(quietDelivery = true)
                val prompt = call.originPlatform == OriginPlatform.ANDROID_LOCAL
                val count = if (prompt) mirror.sendOngoingUpdatePrompt(marked, allowIos)
                    else mirror.captureLocal(marked, excludeIos = !allowIos)
                assertEquals(if (allowIos) 2 else 1, count)
                assertEquals(count, transport.sent.size)
                for ((recipient, key, expectedUrgency) in listOf(
                    Triple(android, androidKey, Urgency.HIGH), Triple(ios, iosKey, Urgency.NORMAL),
                )) {
                    if (recipient == ios && !allowIos) continue
                    val (envelope, urgency) = transport.sent.single { recipient.clientId in it.first.recipientIds() }
                    assertEquals(listOf(recipient.clientId), envelope.recipientIds())
                    assertEquals(expectedUrgency, urgency)
                    assertEquals(MessageType.NOTIFICATION, envelope.typ)
                    assertEquals(marked.copy(silentUpdate = prompt), ProtocolCodec.decodeFromCbor<CapturedNotification>(
                        EnvelopeCrypto.open(envelope, recipient.clientId, key.privateKeyset)))
                }
            }
        }

        for (call in listOf(local, local.copy(quietDelivery = true, isForegroundService = false))) {
            transport.sent.clear()
            mirror.sendOngoingUpdatePrompt(call, allowIos = true)
            assertEquals(listOf(android.clientId), transport.envelopes.single().recipientIds())
        }
    }

    @Test
    fun captureLocalKeepsMissedCallsAndVoicemailNormalDuringQuietHoursAndIncludesIos() = runBlocking {
        val me = newSigner()
        val android = newSigner()
        val androidHpke = newHpke()
        val ios = newSigner()
        val iosHpke = newHpke()
        val trust = FakeTrustState().apply {
            peers.value = listOf(
                peerOf(android, androidHpke.publicKeyset, ownDevice = true, platform = "android"),
                peerOf(ios, iosHpke.publicKeyset, ownDevice = true, platform = "ios"),
            )
        }
        val transport = CapturingTransport()
        val (_, mirror) = engine(
            me, newHpke().privateKeyset, trust, RecordingRenderer(), transport,
        )
        val notifications = listOf(
            iosNotif(me.clientId).copy(category = MirrorCategory.CALL, callType = null, text = "Missed call"),
            iosNotif(me.clientId).copy(category = MirrorCategory.CALL, callType = null, text = "Voicemail"),
            sampleNotif(me.clientId).copy(category = MirrorCategory.CALL, callType = null, isForegroundService = false),
        )
        for (notification in notifications) {
            transport.sent.clear()
            assertEquals(2, mirror.captureLocal(notification.copy(quietDelivery = true)))
            val (envelope, urgency) = transport.sent.single()
            assertEquals(setOf(android.clientId, ios.clientId), envelope.recipientIds().toSet())
            assertEquals(MessageType.NOTIFICATION, envelope.typ)
            assertEquals(Urgency.NORMAL, urgency)
            for ((recipient, hpke) in listOf(android.clientId to androidHpke, ios.clientId to iosHpke)) {
                assertEquals(
                    notification.copy(quietDelivery = true),
                    ProtocolCodec.decodeFromCbor<CapturedNotification>(
                        EnvelopeCrypto.open(envelope, recipient, hpke.privateKeyset),
                    ),
                )
            }
        }
    }

    @Test
    fun quietHoursKeepPromptMediaAndCallUpdatesHigh() = runBlocking {
        val me = newSigner()
        val peer = newSigner()
        val peerHpke = newHpke()
        val trust = FakeTrustState().apply {
            peers.value = listOf(peerOf(peer, peerHpke.publicKeyset, ownDevice = true, platform = "android"))
        }
        val transport = CapturingTransport()
        val (_, mirror) = engine(me, newHpke().privateKeyset, trust, RecordingRenderer(), transport)
        val base = sampleNotif(me.clientId)
        val cases = listOf(
            base.copy(style = NotificationStyle.MEDIA),
            base.copy(callType = CallType.INCOMING),
            base.copy(callType = CallType.ONGOING),
            base.copy(style = NotificationStyle.CALL),
            base.copy(category = MirrorCategory.CALL, isForegroundService = false),
            iosNotif(me.clientId).copy(category = MirrorCategory.CALL, callType = null),
            iosNotif(me.clientId).copy(category = MirrorCategory.CALL, callType = CallType.ONGOING),
            base.copy(category = MirrorCategory.CALL, isForegroundService = true),
        )
        for (notification in cases) {
            mirror.sendOngoingUpdatePrompt(notification.copy(quietDelivery = true), allowIos = false)
            val (envelope, urgency) = transport.sent.last()
            assertEquals(MessageType.NOTIFICATION, envelope.typ)
            assertEquals(Urgency.HIGH, urgency)
            assertEquals(notification.copy(silentUpdate = true, quietDelivery = true),
                ProtocolCodec.decodeFromCbor<CapturedNotification>(
                    EnvelopeCrypto.open(envelope, peer.clientId, peerHpke.privateKeyset)))
        }
    }

    @Test
    fun quietMediaKeepsIosOptInAndUpdateCapabilitiesAndUsesBackgroundApns() = runBlocking {
        val me = newSigner()
        val android = newSigner()
        val legacyIos = newSigner()
        val capableIos = newSigner()
        val displayOnlyIos = newSigner()
        val display = listOf(Capability.DISPLAY, Capability.CAPABILITY_ROUTING_V1)
        val trust = FakeTrustState().apply {
            peers.value = listOf(
                peerOf(android, newHpke().publicKeyset),
                peerOf(legacyIos, newHpke().publicKeyset, platform = "ios"),
                peerOf(capableIos, newHpke().publicKeyset, platform = "ios", capabilities = display +
                    listOf(Capability.PUSH_FILTERING, Capability.DISPLAY_NOTIFICATION_UPDATES)),
                peerOf(displayOnlyIos, newHpke().publicKeyset, platform = "ios", capabilities = display),
            )
        }
        val transport = CapturingTransport()
        val (_, mirror) = engine(me, newHpke().privateKeyset, trust, RecordingRenderer(), transport)
        val media = sampleNotif(me.clientId).copy(style = NotificationStyle.MEDIA, quietDelivery = true)
        assertEquals(3, mirror.sendOngoingUpdatePrompt(media, allowIos = true))
        assertEquals(setOf(android.clientId), transport.sent.single { it.second == Urgency.HIGH }.first.recipientIds().toSet())
        assertEquals(setOf(legacyIos.clientId, capableIos.clientId),
            transport.sent.single { it.second == Urgency.NORMAL }.first.recipientIds().toSet())

        transport.sent.clear()
        assertEquals(1, mirror.sendOngoingUpdatePrompt(media, allowIos = false))
        assertEquals(listOf(android.clientId), transport.envelopes.single().recipientIds())
    }

    @Test
    fun quietDeliveryRendersFreshPostsSilentlyAndNeverPromotesRingingUpdates() {
        val me = newSigner()
        val peer = newSigner()
        val peerHpke = newHpke()
        val myHpke = newHpke()
        val trust = FakeTrustState().apply {
            peers.value = listOf(peerOf(peer, peerHpke.publicKeyset, ownDevice = true))
        }
        val renderer = RecordingRenderer()
        val log = ActivityLog()
        val (channel, mirror) = engine(me, myHpke.privateKeyset, trust, renderer, activityLog = log,
            now = { 100L })
        val call = sampleNotif(peer.clientId).copy(callType = CallType.INCOMING,
            quietDelivery = true, postTime = 100L)
        channel.deliver(seal(peer, MessageType.NOTIFICATION, ProtocolCodec.encodeToCbor(call),
            me.clientId, myHpke.publicKeyset, "quiet-post"))
        assertEquals(RenderPhase.INITIAL, renderer.lastPhase)
        assertEquals(1, renderer.renders)
        assertEquals(1, renderer.silentRenders)
        assertEquals(ActivityEvent.Kind.RECEIVED, log.events.value.single().kind)

        mirror.onNotificationSync(
            InboundMessage(peer.clientId, true, MessageType.DATA_SYNC, ByteArray(0)),
            DataSync(DataSyncKind.NOTIFICATION, notification = call.copy(sourceKey = "first-update", silentUpdate = true)),
        )
        assertEquals(2, renderer.renders)
        assertEquals(2, renderer.silentRenders)
        assertEquals(1, log.events.value.size)
    }

    @Test
    fun receivingWindowQuietsFreshCallsAndSuppressesMediaWithoutASenderStamp() {
        val me = newSigner()
        val peer = newSigner()
        val renderer = RecordingRenderer()
        var behavior = QuietDeliveryBehavior.SILENT
        val policy = QuietHoursPolicy(
            globalWindows = { listOf(QuietHoursWindow(0, 1440, direction = QuietHoursDirection.RECEIVING)) },
            behavior = { behavior },
        )
        val (_, mirror) = engine(me, newHpke().privateKeyset, FakeTrustState(), renderer,
            now = { 100L }, quietHours = policy)
        fun deliver(notif: CapturedNotification) = mirror.onNotificationSync(
            InboundMessage(peer.clientId, true, MessageType.DATA_SYNC, ByteArray(0)),
            DataSync(DataSyncKind.NOTIFICATION, notification = notif),
        )
        val call = sampleNotif(peer.clientId).copy(callType = CallType.INCOMING, postTime = 100L, silentUpdate = true)
        deliver(call)
        assertEquals(RenderPhase.UPDATE, renderer.lastPhase)
        assertEquals(1, renderer.silentRenders)
        behavior = QuietDeliveryBehavior.SUPPRESS
        deliver(call.copy(callType = CallType.ONGOING, postTime = 101L))
        assertEquals(listOf(peer.clientId to call.sourceKey), renderer.clearedRingingCalls)
        deliver(sampleNotif(peer.clientId).copy(sourceKey = "media", style = NotificationStyle.MEDIA))
        assertEquals(listOf(peer.clientId to "media"), renderer.cleared)
        assertEquals(1, renderer.renders)
    }

    @Test
    fun suppressedQuietDeliveryAdvancesWatermarkWithoutRenderingFetchingLoggingOrRecordingMirror() {
        val me = newSigner()
        val peer = newSigner()
        val renderer = RecordingRenderer()
        val resolver = RecordingMissingResolver()
        val log = ActivityLog()
        var recordedMirrors = 0
        val ackIndex = object : MirrorAckIndex {
            override fun recordMirror(sourceClientId: ClientId, sourceKey: String, messageId: String) { recordedMirrors++ }
            override fun onDismissed(sourceClientId: ClientId, sourceKey: String) = Unit
        }
        val (_, mirror) = engine(me, newHpke().privateKeyset, FakeTrustState(), renderer,
            activityLog = log, assetResolver = resolver, ackIndex = ackIndex,
            quietHours = QuietHoursPolicy(behavior = { QuietDeliveryBehavior.SUPPRESS }))
        val notification = sampleNotif(peer.clientId).copy(postTime = 20L, quietDelivery = true,
            largeIcon = ref(peer.clientId))
        fun deliver(notif: CapturedNotification) = mirror.onNotificationSync(
            InboundMessage(peer.clientId, true, MessageType.DATA_SYNC, ByteArray(0)),
            DataSync(DataSyncKind.NOTIFICATION, notification = notif),
        )
        deliver(notification)
        // An older ordinary post cannot resurface after the suppressed delivery.
        deliver(notification.copy(postTime = 10L, quietDelivery = false))
        assertEquals(0, renderer.renders)
        assertTrue(resolver.requested.isEmpty())
        assertTrue(log.events.value.isEmpty())
        assertEquals(0, recordedMirrors)

        deliver(notification.copy(postTime = 21L, quietDelivery = false, callType = CallType.INCOMING))
        assertEquals(1, renderer.renders)
        assertEquals(listOf(notification.largeIcon), resolver.requested)
        assertEquals(1, log.events.value.size)
        assertEquals(1, recordedMirrors)
        // A stale answer cannot clear the newer ringing mirror; an ordinary quiet post leaves it alone.
        deliver(notification.copy(postTime = 19L, callType = CallType.ONGOING))
        deliver(notification.copy(postTime = 22L))
        assertTrue(renderer.clearedRingingCalls.isEmpty())
        // The accepted answer stops only the ringing presentation for this source and key.
        deliver(notification.copy(postTime = 23L, silentUpdate = true, callType = CallType.ONGOING))
        assertEquals(1, renderer.renders)
        assertEquals(1, recordedMirrors)
        assertEquals(listOf(notification.sourceClientId to notification.sourceKey), renderer.clearedRingingCalls)
        assertTrue(renderer.cleared.isEmpty())
    }

    @Test
    fun swipeSyncUsesBothPermissionsAndSurvivesContentChanges() = runBlocking {
        val me = newSigner()
        val peer = newSigner()
        val keys = newHpke()
        val trust = FakeTrustState().apply { peers.value = listOf(peerOf(peer, keys.publicKeyset, ownDevice = true)) }
        val renderer = RecordingRenderer()
        val transport = CapturingTransport()
        val (_, mirror) = engine(me, newHpke().privateKeyset, trust, renderer, transport,
            quietHours = QuietHoursPolicy(behavior = { QuietDeliveryBehavior.SUPPRESS }), now = { 150L })
        fun deliver(notif: CapturedNotification) = mirror.onNotificationSync(
            InboundMessage(peer.clientId, true, MessageType.DATA_SYNC, ByteArray(0)),
            DataSync(DataSyncKind.NOTIFICATION, notification = notif),
        )
        suspend fun swipe(key: String, visible: Boolean, latest: Boolean, hidden: Boolean) {
            val first = sampleNotif(peer.clientId).copy(sourceKey = key, isClearable = visible, postTime = 100L)
            deliver(first)
            deliver(first.copy(postTime = 200L, text = "Updated", isClearable = latest, quietDelivery = hidden))
            mirror.dismissLocal(peer.clientId, key, syncToMesh = visible)
        }

        swipe("now-protected", visible = true, latest = false, hidden = true)
        swipe("was-protected", visible = false, latest = true, hidden = false)
        assertTrue(transport.sent.isEmpty())
        swipe("new-text", visible = true, latest = true, hidden = false)
        swipe("quiet-text", visible = true, latest = true, hidden = true)
        assertEquals(4, renderer.cleared.size)
        assertEquals(6, renderer.renders)
        assertEquals(listOf("new-text", "quiet-text").map { DismissEvent(peer.clientId, it, 200L) },
            transport.sent.map { (envelope, _) ->
                ProtocolCodec.decodeFromCbor<DismissEvent>(EnvelopeCrypto.open(envelope, peer.clientId, keys.privateKeyset))
            })
    }

    @Test
    fun sourceRemovalCoversTheLastBridgedPostEvenWhenThePhoneClockIsAhead() = runBlocking {
        val me = newSigner()
        val peer = newSigner()
        val keys = newHpke()
        val trust = FakeTrustState().apply { peers.value = listOf(peerOf(peer, keys.publicKeyset, ownDevice = true)) }
        val transport = CapturingTransport()
        val (_, mirror) = engine(me, newHpke().privateKeyset, trust, RecordingRenderer(), transport, now = { 1_000L })
        val key = iosNotif(me.clientId).sourceKey
        mirror.sourceRemoved(key, 2_001L)
        mirror.sourceRemoved(key, 500L)
        assertEquals(listOf(2_001L, 1_000L), transport.sent.map { (envelope, _) ->
            ProtocolCodec.decodeFromCbor<DismissEvent>(
                EnvelopeCrypto.open(envelope, peer.clientId, keys.privateKeyset),
            ).dismissedAt
        })
    }

    @Test
    fun suppressedMediaClearsLiveControlsAndAllowsLaterPlayback() {
        val me = newSigner()
        val peer = newSigner()
        val renderer = RecordingRenderer()
        val policy = QuietHoursPolicy(behavior = { QuietDeliveryBehavior.SUPPRESS })
        val (_, mirror) = engine(me, newHpke().privateKeyset, FakeTrustState(), renderer, quietHours = policy)
        fun deliver(notif: CapturedNotification) = mirror.onNotificationSync(
            InboundMessage(peer.clientId, true, MessageType.DATA_SYNC, ByteArray(0)),
            DataSync(DataSyncKind.NOTIFICATION, notification = notif),
        )
        val media = sampleNotif(peer.clientId).copy(style = NotificationStyle.DECORATED_MEDIA_CUSTOM_VIEW,
            postTime = 10L, mediaIsPlaying = true)
        deliver(media)
        val pause = media.copy(silentUpdate = true, quietDelivery = true, mediaIsPlaying = false, postTime = 20L)
        deliver(pause)
        assertEquals(1, renderer.renders)
        assertEquals(listOf(peer.clientId to media.sourceKey), renderer.cleared)
        deliver(media.copy(postTime = 30L))
        deliver(pause)
        assertEquals(2, renderer.renders)
        assertEquals(1, renderer.cleared.size)

        // A local AMS capture uses the same policy without a mesh envelope or silentUpdate flag.
        val ams = iosNotif(me.clientId).copy(style = NotificationStyle.MEDIA, quietDelivery = true)
        mirror.lifecycle.renderLocal(ams, RenderPhase.INITIAL)
        assertEquals(2, renderer.renders)
        assertEquals(me.clientId to ams.sourceKey, renderer.cleared.last())
        assertTrue(renderer.clearedRingingCalls.isEmpty())
    }

    @Test
    fun suppressedAncsAnswerClearsOnlyTheMatchingRingingMirror() {
        val renderer = RecordingRenderer()
        val policy = QuietHoursPolicy(behavior = { QuietDeliveryBehavior.SUPPRESS })
        val lifecycle = MirrorLifecycle(renderer, policy)
        val call = iosNotif(ClientId("bridge")).copy(category = MirrorCategory.CALL, quietDelivery = true)
        // ANCS also uses the call category for missed calls and voicemail.
        fun deliver(type: CallType?) {
            val notif = call.copy(callType = type)
            lifecycle.renderLocal(notif, RenderPhase.INITIAL)
        }
        deliver(null)
        deliver(CallType.INCOMING)
        assertTrue(renderer.clearedRingingCalls.isEmpty())

        deliver(CallType.ONGOING)
        assertEquals(listOf(call.sourceClientId to call.sourceKey), renderer.clearedRingingCalls)
        assertTrue(renderer.cleared.isEmpty())
        assertEquals(0, renderer.renders)
    }

    @Test
    fun notificationFromNotOwnDevice_isDropped() {
        val me = newSigner();
        val myHpke = newHpke()
        val other = newSigner();
        val otherHpke = newHpke()
        val trust = FakeTrustState().apply {
            peers.value = listOf(peerOf(other, otherHpke.publicKeyset, ownDevice = false))
        }
        val renderer = RecordingRenderer()
        val (channel, _) = engine(me, myHpke.privateKeyset, trust, renderer)

        channel.deliver(
            seal(
                other,
                MessageType.NOTIFICATION,
                ProtocolCodec.encodeToCbor(sampleNotif(other.clientId)),
                me.clientId,
                myHpke.publicKeyset,
                "n1"
            )
        )

        assertEquals("a notification from a not-own device must be dropped", 0, renderer.renders)
    }

    @Test
    fun notificationFromOwnDevice_isRendered() {
        val me = newSigner();
        val myHpke = newHpke()
        val own = newSigner();
        val ownHpke = newHpke()
        val trust = FakeTrustState().apply {
            peers.value = listOf(peerOf(own, ownHpke.publicKeyset, ownDevice = true))
        }
        val renderer = RecordingRenderer()
        val (channel, _) = engine(me, myHpke.privateKeyset, trust, renderer)

        channel.deliver(
            seal(
                own,
                MessageType.NOTIFICATION,
                ProtocolCodec.encodeToCbor(sampleNotif(own.clientId)),
                me.clientId,
                myHpke.publicKeyset,
                "n1"
            )
        )

        assertEquals(1, renderer.renders)
        assertEquals(0, renderer.silentRenders)
    }

    @Test
    fun notificationActivity_includesDeliveryMode() {
        val me = newSigner();
        val myHpke = newHpke()
        val own = newSigner();
        val ownHpke = newHpke()
        val trust = FakeTrustState().apply {
            peers.value = listOf(peerOf(own, ownHpke.publicKeyset, ownDevice = true, name = "Desk"))
        }
        val renderer = RecordingRenderer()
        val activityLog = ActivityLog()
        val channel = testChannel(me, myHpke.privateKeyset, trust)
        val mirror = MirrorEngine(
            channel = channel,
            renderer = renderer,
            activityLog = activityLog,
            scope = CoroutineScope(Dispatchers.Unconfined),
            activityText = TestActivityText,
            peerNameResolver = { trust.displayName(it) ?: it.shortForm() },
        )
        mirror.register()

        channel.deliver(
            seal(
                own,
                MessageType.NOTIFICATION,
                ProtocolCodec.encodeToCbor(sampleNotif(own.clientId)),
                me.clientId,
                myHpke.publicKeyset,
                "n1"
            ),
            DeliveryMode.FCM_RELAY_FETCH,
        )

        assertEquals(1, renderer.renders)
        val row = activityLog.events.value.single()
        assertEquals("from Desk", row.detail)
        assertEquals(DeliveryMode.FCM_RELAY_FETCH, row.deliveryMode)
    }

    @Test
    fun receivedGroupSummary_rendersButDoesNotLogActivityRow() {
        val me = newSigner();
        val myHpke = newHpke()
        val own = newSigner();
        val ownHpke = newHpke()
        val trust = FakeTrustState().apply {
            peers.value = listOf(peerOf(own, ownHpke.publicKeyset, ownDevice = true))
        }
        val renderer = RecordingRenderer()
        val activityLog = ActivityLog()
        val (channel, _) = engine(me, myHpke.privateKeyset, trust, renderer, activityLog = activityLog)

        channel.deliver(
            seal(
                own,
                MessageType.NOTIFICATION,
                ProtocolCodec.encodeToCbor(
                    sampleNotif(own.clientId).copy(
                        sourceKey = "0|com.x|1|null|10316",
                        isGroupSummary = true,
                        groupKey = "messages",
                        groupAlertBehavior = GroupAlertBehavior.SUMMARY,
                    )
                ),
                me.clientId,
                myHpke.publicKeyset,
                "n1"
            )
        )

        assertEquals(1, renderer.renders)
        assertTrue(activityLog.events.value.isEmpty())
    }

    @Test
    fun dismissalFromOwnDevice_clearsAndCancelsOriginal() {
        val me = newSigner();
        val myHpke = newHpke()
        val own = newSigner();
        val ownHpke = newHpke()
        val trust = FakeTrustState().apply {
            peers.value = listOf(peerOf(own, ownHpke.publicKeyset, ownDevice = true))
        }
        val renderer = RecordingRenderer()
        val activityLog = ActivityLog()
        val (channel, mirror) = engine(
            me,
            myHpke.privateKeyset,
            trust,
            renderer,
            activityLog = activityLog
        )
        val canceled = mutableListOf<String>()
        mirror.originalCanceler = OriginalCanceler { canceled.add(it) }

        val event = DismissEvent(me.clientId, "0|com.x|1|t", 1L)
        channel.deliver(
            seal(
                own,
                MessageType.DISMISSAL,
                ProtocolCodec.encodeToCbor(event),
                me.clientId,
                myHpke.publicKeyset,
                "d1"
            ),
            DeliveryMode.WEBSOCKET,
        )

        assertEquals(listOf(me.clientId to "0|com.x|1|t"), renderer.cleared)
        assertEquals(listOf("0|com.x|1|t"), canceled)
        assertEquals(DeliveryMode.WEBSOCKET, activityLog.events.value.single().deliveryMode)
    }

    @Test
    fun observerClearsOnlyTheMirrorEvenIfALocalKeyMatches() = runBlocking {
        val me = newSigner()
        val keys = newHpke()
        val peer = newSigner()
        val trust = FakeTrustState().apply { peers.value = listOf(peerOf(peer, newHpke().publicKeyset)) }
        val renderer = RecordingRenderer()
        val (channel, mirror) = engine(me, keys.privateKeyset, trust, renderer)
        val canceled = mutableListOf<String>()
        mirror.originalCanceler = OriginalCanceler { canceled.add(it) }
        mirror.iosOriginCanceler = OriginalCanceler { canceled.add(it) }
        val source = ClientId("third-device")
        val event = DismissEvent(source, "0|com.x|1|t", 10L)
        channel.deliver(seal(peer, MessageType.DISMISSAL, ProtocolCodec.encodeToCbor(event),
            me.clientId, keys.publicKeyset, "observer"))
        assertEquals(listOf(source to event.sourceKey), renderer.cleared)
        mirror.dismissLocal(source, "ancs|ip|com.x|7")
        assertTrue(canceled.isEmpty())
    }

    @Test
    fun localDismissal_propagatesToIosOrigin() = runBlocking {
        val me = newSigner();
        val myHpke = newHpke()
        val own = newSigner();
        val ownHpke = newHpke()
        val trust = FakeTrustState().apply {
            peers.value = listOf(peerOf(own, ownHpke.publicKeyset, ownDevice = true))
        }
        val (_, mirror) = engine(me, myHpke.privateKeyset, trust, RecordingRenderer())
        val iosCleared = mutableListOf<String>()
        mirror.iosOriginCanceler = OriginalCanceler { iosCleared.add(it) }

        // Swiping an iOS mirror locally doesn't remove it from the iPhone, so the dismissal must be propagated.
        mirror.dismissLocal(me.clientId, "ancs|ip|com.x|7")
        mirror.sourceRemoved("ancs|ip|com.x|8")
        mirror.dismissLocal(me.clientId, "ancs|ip|com.x|9", syncToMesh = false)

        assertEquals(listOf("ancs|ip|com.x|7"), iosCleared)
    }

    @Test
    fun remoteDismissal_propagatesToIosOrigin() {
        val me = newSigner();
        val myHpke = newHpke()
        val own = newSigner();
        val ownHpke = newHpke()
        val trust = FakeTrustState().apply {
            peers.value = listOf(peerOf(own, ownHpke.publicKeyset, ownDevice = true))
        }
        val (channel, mirror) = engine(me, myHpke.privateKeyset, trust, RecordingRenderer())
        val iosCleared = mutableListOf<String>()
        mirror.iosOriginCanceler = OriginalCanceler { iosCleared.add(it) }

        // A peer's dismissal must clear the bridged iPhone notification too (like cancelling an Android original).
        val event = DismissEvent(me.clientId, "ancs|ip|com.x|7", 1L)
        channel.deliver(
            seal(
                own,
                MessageType.DISMISSAL,
                ProtocolCodec.encodeToCbor(event),
                me.clientId,
                myHpke.publicKeyset,
                "d1"
            )
        )

        assertEquals(listOf("ancs|ip|com.x|7"), iosCleared)
    }

    @Test
    fun receivedIosNotification_titleCarriesOriginDeviceName() {
        val me = newSigner();
        val myHpke = newHpke()
        val own = newSigner();
        val ownHpke = newHpke()
        val trust = FakeTrustState().apply {
            peers.value = listOf(peerOf(own, ownHpke.publicKeyset, ownDevice = true))
        }
        val activityLog = ActivityLog()
        val (channel, _) = engine(
            me, myHpke.privateKeyset, trust, RecordingRenderer(), activityLog = activityLog
        )

        channel.deliver(
            seal(
                own,
                MessageType.NOTIFICATION,
                ProtocolCodec.encodeToCbor(iosNotif(own.clientId)),
                me.clientId,
                myHpke.publicKeyset,
                "n1"
            )
        )

        // A bridged iPhone notification's posted row reads "App (iPhone)", not just the app label.
        val row = activityLog.events.value.single()
        assertEquals(ActivityEvent.Kind.RECEIVED, row.kind)
        assertEquals("WhatsApp (Dingwen's iPhone)", row.title)
    }

    @Test
    fun remoteDismissalOfIosNotification_titleMatchesPostedRow() {
        val me = newSigner();
        val myHpke = newHpke()
        val own = newSigner();
        val ownHpke = newHpke()
        val trust = FakeTrustState().apply {
            peers.value = listOf(peerOf(own, ownHpke.publicKeyset, ownDevice = true))
        }
        val activityLog = ActivityLog()
        val (channel, _) = engine(
            me, myHpke.privateKeyset, trust, RecordingRenderer(), activityLog = activityLog
        )

        // Receive the iPhone notification (remembers its title) …
        channel.deliver(
            seal(
                own,
                MessageType.NOTIFICATION,
                ProtocolCodec.encodeToCbor(iosNotif(own.clientId)),
                me.clientId,
                myHpke.publicKeyset,
                "n1"
            )
        )
        // … then a peer dismisses it. The DismissEvent carries only the opaque ANCS key (whose 2nd
        // segment is the iPhone id, not the app), yet the row must still read "App (iPhone)".
        channel.deliver(
            seal(
                own,
                MessageType.DISMISSAL,
                ProtocolCodec.encodeToCbor(DismissEvent(own.clientId, "ancs|ip|com.x|7", 2L)),
                me.clientId,
                myHpke.publicKeyset,
                "d1"
            )
        )

        val dismissed = activityLog.events.value.first()
        assertEquals(ActivityEvent.Kind.DISMISSED, dismissed.kind)
        assertEquals("WhatsApp (Dingwen's iPhone)", dismissed.title)
    }

    @Test
    fun dismissalOfIosNotification_coldCache_namesAppNotIphoneId() {
        val me = newSigner();
        val myHpke = newHpke()
        val own = newSigner();
        val ownHpke = newHpke()
        val trust = FakeTrustState().apply {
            peers.value = listOf(peerOf(own, ownHpke.publicKeyset, ownDevice = true))
        }
        val activityLog = ActivityLog()
        val (channel, _) = engine(
            me, myHpke.privateKeyset, trust, RecordingRenderer(), activityLog = activityLog
        )

        // No prior posted row (e.g. the process restarted while the mirror sat in the tray): the ANCS key's
        // app field is the bundle id, never the iPhone id — so the row names the app, not the opaque hash.
        channel.deliver(
            seal(
                own,
                MessageType.DISMISSAL,
                ProtocolCodec.encodeToCbor(
                    DismissEvent(own.clientId, "ancs|a3f9deadbeef|net.whatsapp.WhatsApp|7", 1L)
                ),
                me.clientId,
                myHpke.publicKeyset,
                "d1"
            )
        )

        val row = activityLog.events.value.single()
        assertEquals(ActivityEvent.Kind.DISMISSED, row.kind)
        assertEquals("net.whatsapp.WhatsApp", row.title)
    }

    @Test
    fun capturedIosNotification_titleCarriesDeviceName_andSurvivesLocalDismissal() = runBlocking {
        val me = newSigner();
        val myHpke = newHpke()
        val own = newSigner();
        val ownHpke = newHpke()
        val trust = FakeTrustState().apply {
            peers.value = listOf(peerOf(own, ownHpke.publicKeyset, ownDevice = true))
        }
        val activityLog = ActivityLog()
        val (_, mirror) = engine(
            me, myHpke.privateKeyset, trust, RecordingRenderer(), activityLog = activityLog
        )

        // Bridge side: capture from the iPhone (Sent row) then locally swipe the mirror (Dismissed row).
        mirror.captureLocal(iosNotif(me.clientId))
        mirror.dismissLocal(me.clientId, "ancs|ip|com.x|7")

        val rows = activityLog.events.value // newest first
        assertEquals(ActivityEvent.Kind.DISMISSED, rows[0].kind)
        assertEquals("WhatsApp (Dingwen's iPhone)", rows[0].title)
        assertEquals(ActivityEvent.Kind.SENT, rows[1].kind)
        assertEquals("WhatsApp (Dingwen's iPhone)", rows[1].title)
    }

    @Test
    fun actionFromOwnDevice_forOurCapture_reachesBothPerformers() {
        val me = newSigner();
        val myHpke = newHpke()
        val own = newSigner();
        val ownHpke = newHpke()
        val trust = FakeTrustState().apply {
            peers.value = listOf(peerOf(own, ownHpke.publicKeyset, ownDevice = true))
        }
        val (channel, mirror) = engine(me, myHpke.privateKeyset, trust, RecordingRenderer())
        val performed = mutableListOf<ActionEvent>()
        val iosPerformed = mutableListOf<ActionEvent>()
        mirror.originalActionPerformer = OriginalActionPerformer { performed.add(it) }
        mirror.iosOriginActionPerformer = OriginalActionPerformer { iosPerformed.add(it) }

        val event = ActionEvent(
            sourceClientId = me.clientId, sourceKey = "0|com.x|1|t", kind = ActionKind.PERFORM,
            actionIndex = 2, actionTitle = "Reply", remoteInputText = "on my way", actedAt = 5L,
        )
        channel.deliver(
            seal(
                own,
                MessageType.ACTION,
                ProtocolCodec.encodeToCbor(event),
                me.clientId,
                myHpke.publicKeyset,
                "a1"
            )
        )

        // Both performer hooks see the event (each ignores keys that aren't theirs), fully decoded.
        assertEquals(1, performed.size)
        assertEquals(ActionKind.PERFORM, performed[0].kind)
        assertEquals(2, performed[0].actionIndex)
        assertEquals("Reply", performed[0].actionTitle)
        assertEquals("on my way", performed[0].remoteInputText)
        assertEquals(1, iosPerformed.size)
    }

    @Test
    fun actionAddressedToAnotherOrigin_isDropped() {
        val me = newSigner();
        val myHpke = newHpke()
        val own = newSigner();
        val ownHpke = newHpke()
        val trust = FakeTrustState().apply {
            peers.value = listOf(peerOf(own, ownHpke.publicKeyset, ownDevice = true))
        }
        val (channel, mirror) = engine(me, myHpke.privateKeyset, trust, RecordingRenderer())
        val performed = mutableListOf<ActionEvent>()
        mirror.originalActionPerformer = OriginalActionPerformer { performed.add(it) }

        // The body names ANOTHER client's capture — only the origin may perform, so this is a
        // misrouted (or forged-body) event and must be ignored.
        val event = ActionEvent(own.clientId, "0|com.x|1|t", ActionKind.TAP, actedAt = 5L)
        channel.deliver(
            seal(
                own,
                MessageType.ACTION,
                ProtocolCodec.encodeToCbor(event),
                me.clientId,
                myHpke.publicKeyset,
                "a1"
            )
        )

        assertTrue(performed.isEmpty())
    }

    @Test
    fun actionFromNotOwnDevice_isDropped() {
        val me = newSigner();
        val myHpke = newHpke()
        val other = newSigner();
        val otherHpke = newHpke()
        val trust = FakeTrustState().apply {
            peers.value = listOf(peerOf(other, otherHpke.publicKeyset, ownDevice = false))
        }
        val (channel, mirror) = engine(me, myHpke.privateKeyset, trust, RecordingRenderer())
        val performed = mutableListOf<ActionEvent>()
        mirror.originalActionPerformer = OriginalActionPerformer { performed.add(it) }

        val event =
            ActionEvent(me.clientId, "0|com.x|1|t", ActionKind.PERFORM, 0, "Open", null, actedAt = 5L)
        channel.deliver(
            seal(
                other,
                MessageType.ACTION,
                ProtocolCodec.encodeToCbor(event),
                me.clientId,
                myHpke.publicKeyset,
                "a1"
            )
        )

        assertTrue("an action from a not-own device must be dropped", performed.isEmpty())
    }

    @Test
    fun performRemote_unicastsToOriginAtHighUrgency() = runBlocking {
        val me = newSigner();
        val myHpke = newHpke()
        val origin = newSigner();
        val originHpke = newHpke()
        val bystander = newSigner();
        val bystanderHpke = newHpke()
        val trust = FakeTrustState().apply {
            peers.value = listOf(
                peerOf(origin, originHpke.publicKeyset, ownDevice = true),
                peerOf(bystander, bystanderHpke.publicKeyset, ownDevice = true),
            )
        }
        val transport = CapturingTransport()
        val (_, mirror) = engine(me, myHpke.privateKeyset, trust, RecordingRenderer(), transport)

        val sent = mirror.performRemote(origin.clientId, "0|com.x|1|t", 1, "Mark as read")

        // Sealed ONLY to the origin (never fanned out to the rest of the mesh), at HIGH urgency —
        // the user is standing at this device waiting for the origin to act.
        assertTrue(sent)
        val (envelope, urgency) = transport.sent.single()
        assertEquals(MessageType.ACTION, envelope.typ)
        assertEquals(setOf(origin.clientId), envelope.recipientIds().toSet())
        assertEquals(Urgency.HIGH, urgency)
    }

    @Test
    fun performRemote_forOurOwnCapture_performsLocally_withoutBrokerSend() = runBlocking {
        val me = newSigner();
        val myHpke = newHpke()
        val own = newSigner();
        val ownHpke = newHpke()
        val trust = FakeTrustState().apply {
            peers.value = listOf(peerOf(own, ownHpke.publicKeyset, ownDevice = true))
        }
        val transport = CapturingTransport()
        val (_, mirror) = engine(me, myHpke.privateKeyset, trust, RecordingRenderer(), transport)
        val performed = mutableListOf<ActionEvent>()
        val iosPerformed = mutableListOf<ActionEvent>()
        mirror.originalActionPerformer = OriginalActionPerformer { performed.add(it) }
        mirror.iosOriginActionPerformer = OriginalActionPerformer { iosPerformed.add(it) }

        // Pressing an action on a bridged iPhone notification rendered locally HERE (sourceClientId is our
        // own id): a self-addressed broker unicast reaches no one, so it must be performed on this device.
        val sent = mirror.performRemote(me.clientId, "ancs|ip|com.x|7", 0, "Answer")

        assertTrue(sent)
        assertTrue("must not unicast an action to ourselves", transport.sent.isEmpty())
        // Both performer hooks fire, exactly as onAction does on a remote origin (each ignores foreign keys).
        assertEquals(1, iosPerformed.size)
        assertEquals(ActionKind.PERFORM, iosPerformed[0].kind)
        assertEquals(0, iosPerformed[0].actionIndex)
        assertEquals("Answer", iosPerformed[0].actionTitle)
        assertEquals(1, performed.size)
    }

    @Test
    fun tapRemote_unicastsToOrigin_andLogsActivity() = runBlocking {
        val me = newSigner();
        val myHpke = newHpke()
        val origin = newSigner();
        val originHpke = newHpke()
        val trust = FakeTrustState().apply {
            peers.value = listOf(peerOf(origin, originHpke.publicKeyset, ownDevice = true, name = "Pixel 9"))
        }
        val transport = CapturingTransport()
        val activityLog = ActivityLog()
        val channel = testChannel(me, myHpke.privateKeyset, trust, transport)
        val mirror = MirrorEngine(
            channel = channel,
            renderer = RecordingRenderer(),
            activityLog = activityLog,
            scope = CoroutineScope(Dispatchers.Unconfined),
            activityText = TestActivityText,
            peerNameResolver = { trust.displayName(it) ?: it.shortForm() },
        )
        mirror.register()

        assertTrue(mirror.tapRemote(origin.clientId, "0|com.x|1|t"))

        val (envelope, urgency) = transport.sent.single()
        assertEquals(MessageType.ACTION, envelope.typ)
        assertEquals(setOf(origin.clientId), envelope.recipientIds().toSet())
        assertEquals(Urgency.HIGH, urgency)
        assertEquals("opening on Pixel 9", activityLog.events.value.single().detail)
    }

    @Test
    fun captureLocal_sealsNotificationToOwnMesh() = runBlocking {
        val me = newSigner();
        val myHpke = newHpke()
        val own = newSigner();
        val ownHpke = newHpke()
        val other = newSigner();
        val otherHpke = newHpke()
        val trust = FakeTrustState().apply {
            peers.value = listOf(
                peerOf(own, ownHpke.publicKeyset, ownDevice = true),
                peerOf(other, otherHpke.publicKeyset, ownDevice = false)
            )
        }
        val transport = CapturingTransport()
        val (_, mirror) = engine(me, myHpke.privateKeyset, trust, RecordingRenderer(), transport)

        mirror.captureLocal(sampleNotif(me.clientId))

        // Sealed to own devices only (never to an "other" contact device).
        assertEquals(setOf(own.clientId), transport.envelopes.single().recipientIds().toSet())
        assertEquals(MessageType.NOTIFICATION, transport.envelopes.single().typ)
    }

    @Test
    fun captureLocal_groupSummarySkipsIosOwnPeers() = runBlocking {
        val me = newSigner();
        val myHpke = newHpke()
        val android = newSigner();
        val androidHpke = newHpke()
        val ios = newSigner();
        val iosHpke = newHpke()
        val trust = FakeTrustState().apply {
            peers.value = listOf(
                peerOf(android, androidHpke.publicKeyset, ownDevice = true, platform = "android"),
                peerOf(ios, iosHpke.publicKeyset, ownDevice = true, platform = " iOS "),
            )
        }
        val transport = CapturingTransport()
        val activityLog = ActivityLog()
        val (_, mirror) = engine(me, myHpke.privateKeyset, trust, RecordingRenderer(), transport, activityLog)

        mirror.captureLocal(
            sampleNotif(me.clientId).copy(
                isGroupSummary = true,
                groupKey = "messages",
                groupAlertBehavior = GroupAlertBehavior.SUMMARY,
            )
        )

        assertEquals(setOf(android.clientId), transport.envelopes.single().recipientIds().toSet())
        assertTrue(activityLog.events.value.isEmpty())
    }

    @Test
    fun captureLocal_childNotificationStillGoesToIosOwnPeers() = runBlocking {
        val me = newSigner();
        val myHpke = newHpke()
        val android = newSigner();
        val androidHpke = newHpke()
        val ios = newSigner();
        val iosHpke = newHpke()
        val trust = FakeTrustState().apply {
            peers.value = listOf(
                peerOf(android, androidHpke.publicKeyset, ownDevice = true, platform = "android"),
                peerOf(ios, iosHpke.publicKeyset, ownDevice = true, platform = "ios"),
            )
        }
        val transport = CapturingTransport()
        val (_, mirror) = engine(me, myHpke.privateKeyset, trust, RecordingRenderer(), transport)

        mirror.captureLocal(sampleNotif(me.clientId).copy(groupKey = "messages"))

        assertEquals(setOf(android.clientId, ios.clientId), transport.envelopes.single().recipientIds().toSet())
    }

    @Test
    fun sendNotificationViaDataSync_preservesPresentationAndExcludesLegacyIos() = runBlocking {
        val me = newSigner();
        val myHpke = newHpke()
        val android = newSigner();
        val androidHpke = newHpke()
        val ios = newSigner();
        val iosHpke = newHpke()
        val trust = FakeTrustState().apply {
            peers.value = listOf(
                peerOf(android, androidHpke.publicKeyset, ownDevice = true, platform = "android"),
                peerOf(ios, iosHpke.publicKeyset, ownDevice = true, platform = "ios"),
            )
        }
        val transport = CapturingTransport()
        val (_, mirror) = engine(me, myHpke.privateKeyset, trust, RecordingRenderer(), transport)

        val post = sampleNotif(me.clientId).copy(onlyAlertOnce = true)
        for (notif in listOf(post, post.copy(silentUpdate = true))) {
            mirror.sendNotificationViaDataSync(notif)
            val (envelope, urgency) = transport.sent.last()
            assertEquals(setOf(android.clientId), envelope.recipientIds().toSet())
            assertEquals(MessageType.DATA_SYNC, envelope.typ)
            assertEquals(Urgency.NORMAL, urgency)
            val body = EnvelopeCrypto.open(envelope, android.clientId, androidHpke.privateKeyset)
            assertEquals(DataSync(DataSyncKind.NOTIFICATION, notification = notif), ProtocolCodec.decodeFromCbor<DataSync>(body))
        }
    }

    @Test
    fun captureLocal_requiresDisplayEvenWithoutRoutingMarker() = runBlocking {
        val me = newSigner(); val myHpke = newHpke()
        val display = newSigner(); val displayHpke = newHpke()
        val noDisplay = newSigner(); val noDisplayHpke = newHpke()
        val trust = FakeTrustState().apply {
            peers.value = listOf(
                peerOf(display, displayHpke.publicKeyset, capabilities = listOf(Capability.DISPLAY)),
                peerOf(noDisplay, noDisplayHpke.publicKeyset, capabilities = emptyList()),
            )
        }
        val transport = CapturingTransport()
        val (_, mirror) = engine(me, myHpke.privateKeyset, trust, RecordingRenderer(), transport)

        mirror.captureLocal(sampleNotif(me.clientId))

        assertEquals(setOf(display.clientId), transport.envelopes.single().recipientIds().toSet())
    }

    @Test
    fun sendNotificationViaDataSync_requiresUpdateCapabilityFromCapabilityRoutingPeers() = runBlocking {
        val me = newSigner(); val myHpke = newHpke()
        val legacy = newSigner(); val legacyHpke = newHpke()
        val update = newSigner(); val updateHpke = newHpke()
        val pushOnly = newSigner(); val pushOnlyHpke = newHpke()
        val updateWithoutDisplay = newSigner(); val updateWithoutDisplayHpke = newHpke()
        val trust = FakeTrustState().apply {
            peers.value = listOf(
                peerOf(legacy, legacyHpke.publicKeyset, platform = "android"),
                peerOf(
                    update, updateHpke.publicKeyset,
                    platform = "ios",
                    capabilities = listOf(
                        Capability.CAPABILITY_ROUTING_V1,
                        Capability.DISPLAY,
                        Capability.DISPLAY_NOTIFICATION_UPDATES,
                    ),
                ),
                peerOf(
                    pushOnly, pushOnlyHpke.publicKeyset,
                    capabilities = listOf(Capability.CAPABILITY_ROUTING_V1, Capability.PUSH_FILTERING),
                ),
                peerOf(
                    updateWithoutDisplay, updateWithoutDisplayHpke.publicKeyset,
                    capabilities = listOf(
                        Capability.CAPABILITY_ROUTING_V1,
                        Capability.DISPLAY_NOTIFICATION_UPDATES,
                    ),
                ),
            )
        }
        val transport = CapturingTransport()
        val (_, mirror) = engine(me, myHpke.privateKeyset, trust, RecordingRenderer(), transport)

        mirror.sendNotificationViaDataSync(sampleNotif(me.clientId))

        assertEquals(
            setOf(legacy.clientId, update.clientId),
            transport.envelopes.single().recipientIds().toSet(),
        )
    }

    @Test
    fun onNotificationSync_honorsSilentUpdateReplayAndPostTime() {
        val me = newSigner();
        val myHpke = newHpke()
        val peer = newSigner();
        val peerHpke = newHpke()
        val trust = FakeTrustState().apply {
            peers.value =
                listOf(peerOf(peer, peerHpke.publicKeyset, ownDevice = true, platform = "android"))
        }
        val renderer = RecordingRenderer()
        val activityLog = ActivityLog()
        val (_, mirror) = engine(me, myHpke.privateKeyset, trust, renderer, activityLog = activityLog)
        val base = sampleNotif(peer.clientId)
        fun deliver(notif: CapturedNotification, forceSilent: Boolean = false) = mirror.onNotificationSync(
            InboundMessage(peer.clientId, true, MessageType.DATA_SYNC, ByteArray(0), forceSilent = forceSilent),
            DataSync(DataSyncKind.NOTIFICATION, notification = notif),
        )

        deliver(base.copy(postTime = 5L))
        assertEquals(1, renderer.renders)
        assertEquals(0, renderer.silentRenders)
        assertEquals(1, activityLog.events.value.size)

        deliver(base.copy(postTime = 7L, silentUpdate = true))
        assertEquals(2, renderer.renders)
        assertEquals(1, renderer.silentRenders)
        assertEquals(1, activityLog.events.value.size)

        deliver(base.copy(postTime = 6L))
        assertEquals(2, renderer.renders)

        deliver(base.copy(postTime = 8L), forceSilent = true)
        assertEquals(3, renderer.renders)
        assertEquals(2, renderer.silentRenders)
        assertEquals(2, activityLog.events.value.size)
    }

    @Test
    fun firstRingingUpdateCanAlertUnlessReplayForcesSilence() {
        val me = newSigner()
        val peer = newSigner()
        val renderer = RecordingRenderer()
        val log = ActivityLog()
        val (_, mirror) = engine(me, newHpke().privateKeyset, FakeTrustState(), renderer, activityLog = log)
        val call = sampleNotif(peer.clientId).copy(
            callType = CallType.INCOMING, postTime = System.currentTimeMillis(), silentUpdate = true,
        )
        fun deliver(sourceKey: String, forceSilent: Boolean) = mirror.onNotificationSync(
            InboundMessage(peer.clientId, true, MessageType.DATA_SYNC, ByteArray(0), forceSilent = forceSilent),
            DataSync(DataSyncKind.NOTIFICATION, notification = call.copy(sourceKey = sourceKey)),
        )

        deliver("live", forceSilent = false)
        assertEquals(0, renderer.silentRenders)
        assertEquals(RenderPhase.INITIAL, renderer.lastPhase)
        deliver("live", forceSilent = false)
        assertEquals(1, renderer.silentRenders)
        assertEquals(RenderPhase.UPDATE, renderer.lastPhase)
        deliver("replayed", forceSilent = true)
        assertEquals(RenderPhase.REPLAY, renderer.lastPhase)
        assertEquals(3, renderer.renders)
        assertEquals(2, renderer.silentRenders)
        assertEquals(1, log.events.value.size)
    }

    @Test
    fun sendOngoingUpdatePrompt_excludesIosByDefault_overNotificationHigh() = runBlocking {
        val me = newSigner(); val myHpke = newHpke()
        val android = newSigner(); val androidHpke = newHpke()
        val ios = newSigner(); val iosHpke = newHpke()
        val trust = FakeTrustState().apply {
            peers.value = listOf(
                peerOf(android, androidHpke.publicKeyset, ownDevice = true, platform = "android"),
                peerOf(ios, iosHpke.publicKeyset, ownDevice = true, platform = "ios"),
            )
        }
        val transport = CapturingTransport()
        val (_, mirror) = engine(me, myHpke.privateKeyset, trust, RecordingRenderer(), transport)

        val media = sampleNotif(me.clientId).copy(style = NotificationStyle.MEDIA, isOngoing = true)
        // A dramatic media update is delivered promptly over NOTIFICATION / HIGH, but Android-only unless opted in:
        // an iPhone lacking the notification-filtering entitlement would re-alert on it.
        mirror.sendOngoingUpdatePrompt(media, allowIos = false)

        val (envelope, urgency) = transport.sent.single()
        assertEquals(setOf(android.clientId), envelope.recipientIds().toSet())
        assertEquals(MessageType.NOTIFICATION, envelope.typ)
        assertEquals(Urgency.HIGH, urgency)
        val body = EnvelopeCrypto.open(envelope, android.clientId, androidHpke.privateKeyset)
        assertEquals(media.copy(silentUpdate = true), ProtocolCodec.decodeFromCbor<CapturedNotification>(body))
    }

    @Test
    fun sendOngoingUpdatePrompt_reachesIosWhenOptedIn() = runBlocking {
        val me = newSigner(); val myHpke = newHpke()
        val android = newSigner(); val androidHpke = newHpke()
        val ios = newSigner(); val iosHpke = newHpke()
        val trust = FakeTrustState().apply {
            peers.value = listOf(
                peerOf(android, androidHpke.publicKeyset, ownDevice = true, platform = "android"),
                peerOf(ios, iosHpke.publicKeyset, ownDevice = true, platform = "ios"),
            )
        }
        val transport = CapturingTransport()
        val (_, mirror) = engine(me, myHpke.privateKeyset, trust, RecordingRenderer(), transport)

        mirror.sendOngoingUpdatePrompt(
            sampleNotif(me.clientId).copy(style = NotificationStyle.MEDIA, isOngoing = true),
            allowIos = true,
        )

        assertEquals(
            setOf(android.clientId, ios.clientId),
            transport.envelopes.single().recipientIds().toSet(),
        )
    }

    @Test
    fun sendOngoingUpdatePrompt_requiresPushAndUpdateCapabilitiesTogether() = runBlocking {
        val me = newSigner(); val myHpke = newHpke()
        val both = newSigner(); val bothHpke = newHpke()
        val updateOnly = newSigner(); val updateOnlyHpke = newHpke()
        val pushOnly = newSigner(); val pushOnlyHpke = newHpke()
        val trust = FakeTrustState().apply {
            peers.value = listOf(
                peerOf(
                    both, bothHpke.publicKeyset,
                    platform = "ios",
                    capabilities = listOf(
                        Capability.CAPABILITY_ROUTING_V1,
                        Capability.DISPLAY,
                        Capability.PUSH_FILTERING,
                        Capability.DISPLAY_NOTIFICATION_UPDATES,
                    ),
                ),
                peerOf(
                    updateOnly, updateOnlyHpke.publicKeyset,
                    capabilities = listOf(
                        Capability.CAPABILITY_ROUTING_V1,
                        Capability.DISPLAY,
                        Capability.DISPLAY_NOTIFICATION_UPDATES,
                    ),
                ),
                peerOf(
                    pushOnly, pushOnlyHpke.publicKeyset,
                    capabilities = listOf(
                        Capability.CAPABILITY_ROUTING_V1,
                        Capability.DISPLAY,
                        Capability.PUSH_FILTERING,
                    ),
                ),
            )
        }
        val transport = CapturingTransport()
        val (_, mirror) = engine(me, myHpke.privateKeyset, trust, RecordingRenderer(), transport)

        mirror.sendOngoingUpdatePrompt(
            sampleNotif(me.clientId).copy(style = NotificationStyle.MEDIA, isOngoing = true),
            allowIos = true,
        )

        assertEquals(setOf(both.clientId), transport.envelopes.single().recipientIds().toSet())

        // The per-app opt-in is still authoritative: capabilities describe support, not user consent.
        mirror.sendOngoingUpdatePrompt(
            sampleNotif(me.clientId).copy(style = NotificationStyle.MEDIA, isOngoing = true),
            allowIos = false,
        )
        assertEquals(1, transport.envelopes.size)
    }

    @Test
    fun captureLocal_requiresDisplayAndGroupSummaryCapabilitiesFromRoutingPeers() = runBlocking {
        val me = newSigner(); val myHpke = newHpke()
        val full = newSigner(); val fullHpke = newHpke()
        val displayOnly = newSigner(); val displayOnlyHpke = newHpke()
        val noDisplay = newSigner(); val noDisplayHpke = newHpke()
        val trust = FakeTrustState().apply {
            peers.value = listOf(
                peerOf(
                    full, fullHpke.publicKeyset,
                    platform = "ios",
                    capabilities = listOf(
                        Capability.CAPABILITY_ROUTING_V1,
                        Capability.DISPLAY,
                        Capability.DISPLAY_ANDROID_GROUP_SUMMARIES,
                    ),
                ),
                peerOf(
                    displayOnly, displayOnlyHpke.publicKeyset,
                    capabilities = listOf(Capability.CAPABILITY_ROUTING_V1, Capability.DISPLAY),
                ),
                peerOf(
                    noDisplay, noDisplayHpke.publicKeyset,
                    capabilities = listOf(
                        Capability.CAPABILITY_ROUTING_V1,
                        Capability.DISPLAY_ANDROID_GROUP_SUMMARIES,
                    ),
                ),
            )
        }
        val transport = CapturingTransport()
        val (_, mirror) = engine(me, myHpke.privateKeyset, trust, RecordingRenderer(), transport)

        mirror.captureLocal(sampleNotif(me.clientId).copy(isGroupSummary = true))

        assertEquals(setOf(full.clientId), transport.envelopes.single().recipientIds().toSet())
    }

    @Test
    fun captureLocal_ongoingExcludesIosByFlag_butReachesItWhenNot() = runBlocking {
        val me = newSigner(); val myHpke = newHpke()
        val android = newSigner(); val androidHpke = newHpke()
        val ios = newSigner(); val iosHpke = newHpke()
        val trust = FakeTrustState().apply {
            peers.value = listOf(
                peerOf(android, androidHpke.publicKeyset, ownDevice = true, platform = "android"),
                peerOf(ios, iosHpke.publicKeyset, ownDevice = true, platform = "ios"),
            )
        }
        val transport = CapturingTransport()
        val (_, mirror) = engine(me, myHpke.privateKeyset, trust, RecordingRenderer(), transport)
        val media = sampleNotif(me.clientId).copy(style = NotificationStyle.MEDIA, isOngoing = true)

        // Not opted in (listener passes excludeIos = true): the first ongoing post skips iOS peers.
        mirror.captureLocal(media, excludeIos = true)
        assertEquals(setOf(android.clientId), transport.envelopes.last().recipientIds().toSet())

        // Opted in (excludeIos = false): it reaches iOS too.
        mirror.captureLocal(media, excludeIos = false)
        assertEquals(setOf(android.clientId, ios.clientId), transport.envelopes.last().recipientIds().toSet())
    }

    @Test
    fun onNotification_silentUpdate_rendersSilently_andSharesLwwWithDataSync() {
        val me = newSigner(); val myHpke = newHpke()
        val peer = newSigner(); val peerHpke = newHpke()
        val trust = FakeTrustState().apply {
            peers.value =
                listOf(peerOf(peer, peerHpke.publicKeyset, ownDevice = true, platform = "android"))
        }
        val renderer = RecordingRenderer()
        val (channel, mirror) = engine(me, myHpke.privateKeyset, trust, renderer)

        val base = sampleNotif(peer.clientId).copy(style = NotificationStyle.MEDIA, isOngoing = true)
        var seq = 0
        fun deliverPrompt(postTime: Long) = channel.deliver(
            seal(
                peer,
                MessageType.NOTIFICATION,
                ProtocolCodec.encodeToCbor(base.copy(postTime = postTime, silentUpdate = true)),
                me.clientId,
                myHpke.publicKeyset,
                "n${seq++}",
            )
        )

        // The prompt update still renders silently.
        deliverPrompt(5L)
        assertEquals(1, renderer.renders)
        assertEquals(1, renderer.silentRenders)

        // ...and it applies the SAME last-writer-wins ordering: an older postTime for the key is dropped.
        deliverPrompt(3L)
        assertEquals(1, renderer.renders)

        deliverPrompt(7L)
        assertEquals(2, renderer.renders)

        // An unflagged DATA_SYNC post behind the prompt update is stale too.
        mirror.onNotificationSync(
            InboundMessage(peer.clientId, senderOwnDevice = true, MessageType.DATA_SYNC, ByteArray(0)),
            DataSync(DataSyncKind.NOTIFICATION, notification = base.copy(postTime = 6L)),
        )
        assertEquals(2, renderer.renders)
    }

    @Test
    fun assetRepairRequest_isSuppressedWhenSourceIsNonOwn() {
        val me = newSigner();
        val myHpke = newHpke()
        val sender = newSigner();
        val senderHpke = newHpke()  // own device that delivered the notification
        val other = newSigner();
        val otherHpke = newHpke()    // a TRUSTED non-own contact device
        val trust = FakeTrustState().apply {
            peers.value = listOf(
                peerOf(sender, senderHpke.publicKeyset, ownDevice = true),
                peerOf(other, otherHpke.publicKeyset, ownDevice = false),
            )
        }
        val transport = CapturingTransport()
        val channel = testChannel(me, myHpke.privateKeyset, trust, transport)
        val mirror = MirrorEngine(
            channel = channel,
            renderer = RecordingRenderer(),
            activityLog = ActivityLog(),
            scope = CoroutineScope(Dispatchers.Unconfined),
            activityText = TestActivityText,
            assetResolver = MissingResolver(listOf(ref(other.clientId))),
        )
        mirror.register()

        // NOTIFICATION from an OWN device, but its body's sourceClientId names a NON-own peer (body-controlled).
        val notif = sampleNotif(other.clientId).copy(largeIcon = ref(other.clientId))
        channel.deliver(
            seal(
                sender,
                MessageType.NOTIFICATION,
                ProtocolCodec.encodeToCbor(notif),
                me.clientId,
                myHpke.publicKeyset,
                "n1"
            )
        )

        assertTrue(
            "an asset-repair request must never be sealed to a non-own device",
            transport.sent.isEmpty()
        )
    }

    @Test
    fun assetRepairRequest_isSentWhenSourceIsOwn() {
        val me = newSigner();
        val myHpke = newHpke()
        val sender = newSigner();
        val senderHpke = newHpke()
        val trust = FakeTrustState().apply {
            peers.value = listOf(peerOf(sender, senderHpke.publicKeyset, ownDevice = true))
        }
        val transport = CapturingTransport()
        val channel = testChannel(me, myHpke.privateKeyset, trust, transport)
        val mirror = MirrorEngine(
            channel = channel,
            renderer = RecordingRenderer(),
            activityLog = ActivityLog(),
            scope = CoroutineScope(Dispatchers.Unconfined),
            activityText = TestActivityText,
            assetResolver = MissingResolver(listOf(ref(sender.clientId))),
        )
        mirror.register()

        val notif = sampleNotif(sender.clientId).copy(largeIcon = ref(sender.clientId))
        channel.deliver(
            seal(
                sender,
                MessageType.NOTIFICATION,
                ProtocolCodec.encodeToCbor(notif),
                me.clientId,
                myHpke.publicKeyset,
                "n1"
            )
        )

        // sourceClientId is an own device → the ASSET_MISSING repair is delivered to it.
        assertEquals(1, transport.sent.size)
        assertEquals(MessageType.DATA_SYNC, transport.envelopes.single().typ)
        assertEquals(setOf(sender.clientId), transport.envelopes.single().recipientIds().toSet())
    }

    @Test
    fun assetEnrichmentReRender_isSilent_soItDoesNotReAlert() {
        val me = newSigner();
        val myHpke = newHpke()
        val own = newSigner();
        val ownHpke = newHpke()
        val trust = FakeTrustState().apply {
            peers.value = listOf(peerOf(own, ownHpke.publicKeyset, ownDevice = true))
        }
        val renderer = RecordingRenderer()
        val channel = testChannel(me, myHpke.privateKeyset, trust)
        val mirror = MirrorEngine(
            channel = channel,
            renderer = renderer,
            activityLog = ActivityLog(),
            scope = CoroutineScope(Dispatchers.Unconfined),
            activityText = TestActivityText,
            assetResolver = AvailableResolver(),
        )
        mirror.register()

        // A notification carrying a private graphic is posted immediately (text), then re-rendered once the
        // asset resolves. The first render alerts per the source's own onlyAlertOnce flag; the asset-arrival
        // re-render must be silent so it refreshes the image in place without a second alert.
        val notif = sampleNotif(own.clientId).copy(largeIcon = ref(own.clientId))
        channel.deliver(
            seal(
                own,
                MessageType.NOTIFICATION,
                ProtocolCodec.encodeToCbor(notif),
                me.clientId,
                myHpke.publicKeyset,
                "n1"
            )
        )

        assertEquals(2, renderer.renders)        // immediate + asset-arrival re-render
        assertEquals(1, renderer.silentRenders)  // only the re-render is silent
    }

    @Test
    fun messageDataAsset_isResolvedAndRepairable() {
        val me = newSigner();
        val myHpke = newHpke()
        val sender = newSigner();
        val senderHpke = newHpke()
        val trust = FakeTrustState().apply {
            peers.value = listOf(peerOf(sender, senderHpke.publicKeyset, ownDevice = true))
        }
        val resolver = RecordingMissingResolver()
        val transport = CapturingTransport()
        val channel = testChannel(me, myHpke.privateKeyset, trust, transport)
        val mirror = MirrorEngine(
            channel = channel,
            renderer = RecordingRenderer(),
            activityLog = ActivityLog(),
            scope = CoroutineScope(Dispatchers.Unconfined),
            activityText = TestActivityText,
            assetResolver = resolver,
        )
        mirror.register()

        val inline = ref(sender.clientId).copy(
            role = AssetRole.INLINE_IMAGE,
            assetHash = "inline",
            mimeType = "image/png",
            assetId = "inline-asset",
        )
        val notif = sampleNotif(sender.clientId).copy(
            style = NotificationStyle.MESSAGING,
            messages = listOf(
                ConversationMessage(
                    sender = "Alice",
                    text = "photo",
                    timestamp = 2L,
                    dataMimeType = "image/png",
                    data = inline,
                )
            )
        )

        channel.deliver(
            seal(
                sender,
                MessageType.NOTIFICATION,
                ProtocolCodec.encodeToCbor(notif),
                me.clientId,
                myHpke.publicKeyset,
                "n1"
            )
        )

        assertEquals(listOf(inline.assetHash), resolver.requested.map { it.assetHash })
        assertEquals(1, transport.sent.size)
    }
}
