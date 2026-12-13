package net.extrawdw.notisync.peer.foundation

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import net.extrawdw.notisync.peer.channel.Recipients
import net.extrawdw.notisync.peer.trust.IncomingTrustResult
import net.extrawdw.notisync.peer.trust.Peer
import net.extrawdw.notisync.peer.trust.TrustState
import net.extrawdw.notisync.protocol.Capability
import net.extrawdw.notisync.protocol.ClientId
import net.extrawdw.notisync.protocol.ProfileUpdate
import net.extrawdw.notisync.protocol.SignedBlob
import net.extrawdw.notisync.protocol.TrustTable
import org.junit.Assert.assertEquals
import org.junit.Test
import java.util.Base64

class TrustPeerDirectoryTest {
    @Test
    fun exactSetIncludesOnlyListedActiveOwnPeersWithoutRequiringCapabilities() {
        val requester = peer("requester-with-stale-profile", emptySet())
        val viewer = peer("viewer", setOf(Capability.HOTSPOT_CONTROL_V1))
        val unlisted = peer("unlisted", setOf(Capability.HOTSPOT_CONTROL_V1))
        val other = peer("other", emptySet()).copy(ownDevice = false)
        val trust = FakeTrustState(listOf(requester, viewer, unlisted, other))
        val directory = TrustPeerDirectory(trust)
        val scope = Recipients.OnlySet(setOf(requester.clientId, viewer.clientId, other.clientId, clientId("unknown")))
        assertEquals(listOf(requester.clientId, viewer.clientId), directory.recipients(scope).map { it.clientId })
        (trust.activePeers as MutableStateFlow).value = listOf(requester, unlisted, other)
        assertEquals(listOf(requester.clientId), directory.recipients(scope).map { it.clientId })
        assertEquals(emptyList<ClientId>(), directory.recipients(Recipients.OnlySet(emptySet())).map { it.clientId })
    }

    @Test
    fun exactSetRepairsOnlyListedKeylessOwnPeers() {
        val requested = keylessPeer("requested", ownDevice = true)
        val unlisted = keylessPeer("unlisted", ownDevice = true)
        val other = keylessPeer("other", ownDevice = false)
        val directory = TrustPeerDirectory(FakeTrustState(emptyList(), listOf(requested, unlisted, other)))
        assertEquals(setOf(requested.clientId), directory.unsealableRecipients(
            Recipients.OnlySet(setOf(requested.clientId, other.clientId, clientId("unknown"))),
        ))
    }

    @Test
    fun capableUnicastRequiresExactOwnPeerAndEveryDeclaredCapability() {
        val required = setOf(
            Capability.CAPABILITY_ROUTING_V1,
            Capability.SCREEN_MIRROR_SOURCE_V1,
            Capability.SCREEN_MIRROR_CONTROL_V1,
            Capability.SCREEN_MIRROR_ENCODER_H264_HW,
        )
        val matching = peer("matching-screen-source", required)
        val missingControl = peer("missing-screen-control", required - Capability.SCREEN_MIRROR_CONTROL_V1)
        val directory = TrustPeerDirectory(FakeTrustState(listOf(matching, missingControl)))

        assertEquals(
            listOf(matching.clientId),
            directory.recipients(Recipients.OnlyCapable(matching.clientId, required)).map { it.clientId },
        )
        assertEquals(
            emptyList<ClientId>(),
            directory.recipients(Recipients.OnlyCapable(missingControl.clientId, required)).map { it.clientId },
        )
    }

    @Test
    fun capableSetSelectsOnlyListedOwnPeersWithEveryCapability() {
        val required = setOf(Capability.CAPABILITY_ROUTING_V1, Capability.SSH_KEY_PROVIDER_V1)
        val first = peer("first", required)
        val second = peer("second", required)
        val unlisted = peer("unlisted", required)
        val incomplete = peer("incomplete", required - Capability.SSH_KEY_PROVIDER_V1)
        val directory = TrustPeerDirectory(FakeTrustState(listOf(first, second, unlisted, incomplete)))

        assertEquals(
            listOf(first.clientId, second.clientId),
            directory.recipients(
                Recipients.OnlyCapableSet(setOf(first.clientId, second.clientId, incomplete.clientId), required),
            ).map { it.clientId },
        )
    }

    @Test
    fun strictCapabilityRoutingRejectsLegacyPeers() {
        val legacy = peer(
            "legacy",
            setOf(
                Capability.DISPLAY,
                Capability.PUSH_FILTERING,
                Capability.DISPLAY_NOTIFICATION_UPDATES,
            ),
        )
        val routed = peer(
            "routed",
            setOf(
                Capability.DISPLAY,
                Capability.CAPABILITY_ROUTING_V1,
                Capability.PUSH_FILTERING,
                Capability.DISPLAY_NOTIFICATION_UPDATES,
            ),
        )
        val directory = TrustPeerDirectory(FakeTrustState(listOf(legacy, routed)))
        val required = setOf(
            Capability.DISPLAY,
            Capability.CAPABILITY_ROUTING_V1,
            Capability.PUSH_FILTERING,
            Capability.DISPLAY_NOTIFICATION_UPDATES,
        )

        val recipients = directory.recipients(
            Recipients.OwnMeshFiltered(
                requiredCapabilities = required,
                requireCapabilityRoutingV1 = true,
            )
        )

        assertEquals(listOf(routed.clientId), recipients.map { it.clientId })
    }

    @Test
    fun forbiddenCapabilityExcludesOtherwiseMatchingPeer() {
        val compatibility = peer(
            "compatibility",
            setOf(
                Capability.DISPLAY,
                Capability.BACKGROUND_WAKE,
                Capability.CAPABILITY_ROUTING_V1,
            ),
        )
        val filtering = peer(
            "filtering",
            setOf(
                Capability.DISPLAY,
                Capability.BACKGROUND_WAKE,
                Capability.CAPABILITY_ROUTING_V1,
                Capability.PUSH_FILTERING,
            ),
        )
        val directory = TrustPeerDirectory(FakeTrustState(listOf(compatibility, filtering)))

        val recipients = directory.recipients(
            Recipients.OwnMeshFiltered(
                requiredCapabilities = setOf(Capability.DISPLAY, Capability.BACKGROUND_WAKE),
                forbiddenCapabilities = setOf(Capability.PUSH_FILTERING),
                requireCapabilityRoutingV1 = true,
            )
        )

        assertEquals(listOf(compatibility.clientId), recipients.map { it.clientId })
    }

    @Test
    fun platformAllowListTargetsTheSameAudienceForDeliveryAndKeyRepair() {
        val display = setOf(Capability.DISPLAY)
        val peers = listOf(
            peer("legacy", display).copy(platform = "iOS"),
            peer("current", display + Capability.CAPABILITY_ROUTING_V1).copy(platform = "IOS"),
            peer("android", display).copy(platform = "android"),
            peer("unidentified", display).copy(platform = ""),
            peer("excluded", display).copy(platform = "ios"),
        )
        val scope = Recipients.OwnMeshFiltered(
            includedPlatforms = setOf("ios"),
            excluded = setOf(peers.last().clientId),
            requiredCapabilities = display,
        )
        val keyless = peers.map { KeylessPeerMetadata(it.clientId, it.ownDevice, it.platform, it.capabilities) }
        val expected = peers.take(2).map { it.clientId }.toSet()
        assertEquals(expected, TrustPeerDirectory(FakeTrustState(peers)).recipients(scope).map { it.clientId }.toSet())
        assertEquals(expected, TrustPeerDirectory(FakeTrustState(emptyList(), keyless)).unsealableRecipients(scope))
    }

    @Test
    fun ownMeshRepairsOnlyKeylessOwnDevices() {
        val own = keylessPeer("own", ownDevice = true)
        val other = keylessPeer("other", ownDevice = false)
        val directory = TrustPeerDirectory(FakeTrustState(emptyList(), listOf(own, other)))

        assertEquals(
            setOf(own.clientId),
            directory.unsealableRecipients(Recipients.OwnMesh),
        )
    }

    @Test
    fun filteredOwnMeshRepairsOnlyKeylessOwnDevicesMatchingItsCapabilityScope() {
        val required = setOf(
            Capability.DISPLAY,
            Capability.BACKGROUND_WAKE,
            Capability.CAPABILITY_ROUTING_V1,
        )
        val matchingOwn = keylessPeer("matching-own", ownDevice = true, capabilities = required)
        val mismatchedOwn = keylessPeer(
            "mismatched-own",
            ownDevice = true,
            capabilities = setOf(Capability.DISPLAY, Capability.CAPABILITY_ROUTING_V1),
        )
        val matchingOther = keylessPeer("matching-other", ownDevice = false, capabilities = required)
        val directory = TrustPeerDirectory(
            FakeTrustState(emptyList(), listOf(matchingOwn, mismatchedOwn, matchingOther)),
        )

        assertEquals(
            setOf(matchingOwn.clientId),
            directory.unsealableRecipients(
                Recipients.OwnMeshFiltered(
                    requiredCapabilities = required,
                    requireCapabilityRoutingV1 = true,
                ),
            ),
        )
    }

    @Test
    fun unicastRepairsAKeylessTargetOnlyWhenItIsAnOwnDevice() {
        val own = keylessPeer("own", ownDevice = true)
        val other = keylessPeer("other", ownDevice = false)
        val directory = TrustPeerDirectory(FakeTrustState(emptyList(), listOf(own, other)))

        assertEquals(
            setOf(own.clientId),
            directory.unsealableRecipients(Recipients.Only(own.clientId)),
        )
        assertEquals(
            emptySet<ClientId>(),
            directory.unsealableRecipients(Recipients.Only(other.clientId)),
        )
    }

    @Test
    fun capableUnicastRepairsOnlyAKeylessOwnTargetWithEveryCapability() {
        val required = setOf(
            Capability.CAPABILITY_ROUTING_V1,
            Capability.SCREEN_MIRROR_SOURCE_V1,
            Capability.SCREEN_MIRROR_ENCODER_H264_HW,
        )
        val matching = keylessPeer("matching", ownDevice = true, capabilities = required)
        val missing = keylessPeer(
            "missing",
            ownDevice = true,
            capabilities = required - Capability.SCREEN_MIRROR_ENCODER_H264_HW,
        )
        val other = keylessPeer("other", ownDevice = false, capabilities = required)
        val directory = TrustPeerDirectory(FakeTrustState(emptyList(), listOf(matching, missing, other)))

        assertEquals(
            setOf(matching.clientId),
            directory.unsealableRecipients(Recipients.OnlyCapable(matching.clientId, required)),
        )
        assertEquals(
            emptySet<ClientId>(),
            directory.unsealableRecipients(Recipients.OnlyCapable(missing.clientId, required)),
        )
        assertEquals(
            emptySet<ClientId>(),
            directory.unsealableRecipients(Recipients.OnlyCapable(other.clientId, required)),
        )
    }

    @Test
    fun allTrustedStillRepairsKeylessOwnAndOtherDevicesRegardlessOfCapabilities() {
        val own = keylessPeer(
            "own",
            ownDevice = true,
            capabilities = setOf(Capability.DISPLAY),
        )
        val other = keylessPeer("other", ownDevice = false)
        val directory = TrustPeerDirectory(FakeTrustState(emptyList(), listOf(own, other)))

        assertEquals(
            setOf(own.clientId, other.clientId),
            directory.unsealableRecipients(Recipients.AllTrusted),
        )
    }

    private fun peer(id: String, capabilities: Set<Capability>) = Peer(
        clientId = clientId(id),
        displayName = id,
        platform = "linux",
        identityPublicKeyB64 = Base64.getEncoder().encodeToString(byteArrayOf(1)),
        hpkePublicKeyB64 = Base64.getEncoder().encodeToString(ByteArray(32) { 2 }),
        addedAt = 1L,
        capabilities = capabilities.toList(),
        currentEpoch = 1,
    )

    private fun keylessPeer(
        id: String,
        ownDevice: Boolean,
        capabilities: Set<Capability> = emptySet(),
        platform: String = "linux",
    ) = KeylessPeerMetadata(clientId(id), ownDevice, platform, capabilities.toList())

    private fun clientId(id: String) = ClientId(id.padEnd(52, 'a'))

    private data class KeylessPeerMetadata(
        val clientId: ClientId,
        val ownDevice: Boolean,
        val platform: String,
        val capabilities: List<Capability>,
    )

    private class FakeTrustState(
        peers: List<Peer>,
        keylessPeers: List<KeylessPeerMetadata> = emptyList(),
    ) : TrustState {
        private val keylessPeers = keylessPeers.associateBy(KeylessPeerMetadata::clientId)

        override val activePeers: StateFlow<List<Peer>> = MutableStateFlow(peers)
        override fun displayName(clientId: ClientId): String? = null
        override fun peerPlatform(clientId: ClientId): String? = keylessPeers[clientId]?.platform
        override fun peerCapabilities(clientId: ClientId): List<Capability> =
            keylessPeers[clientId]?.capabilities.orEmpty()
        override fun peerOwnDevice(clientId: ClientId): Boolean? = keylessPeers[clientId]?.ownDevice
        override fun peersNeedingKeyEpoch(now: Long): List<ClientId> = keylessPeers.keys.toList()
        override fun buildTrustTable() = TrustTable(emptyList())
        override fun applyProfile(update: ProfileUpdate) = false
        override fun applyIncomingTable(
            sender: ClientId,
            table: TrustTable,
            decisionTime: Long,
            shouldAutoApply: (ClientId, net.extrawdw.notisync.peer.trust.TrustPrompt) -> Boolean,
        ) =
            IncomingTrustResult(emptyList(), emptyList())
        override fun applyCard(clientId: ClientId, cardBlob: SignedBlob) = false
    }
}
