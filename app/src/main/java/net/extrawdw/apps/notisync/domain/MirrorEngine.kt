package net.extrawdw.apps.notisync.domain

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import net.extrawdw.apps.notisync.analytics.PerfSpan
import net.extrawdw.notisync.peer.channel.InboundMessage
import net.extrawdw.notisync.peer.channel.Recipients
import net.extrawdw.notisync.peer.channel.SecureChannel
import net.extrawdw.apps.notisync.data.ActivityEvent
import net.extrawdw.apps.notisync.data.ActivityLog
import net.extrawdw.apps.notisync.data.ActivityText
import net.extrawdw.apps.notisync.data.NotificationFilterStore
import net.extrawdw.apps.notisync.data.NotificationScheduleStore
import net.extrawdw.apps.notisync.data.NotificationForwardingStore
import net.extrawdw.notisync.peer.foundation.SendPolicy
import net.extrawdw.notisync.peer.transport.ifKnown
import net.extrawdw.notisync.protocol.ActionEvent
import net.extrawdw.notisync.protocol.ActionKind
import net.extrawdw.notisync.protocol.MediaCommand
import net.extrawdw.notisync.protocol.AssetSync
import net.extrawdw.notisync.protocol.AssetSyncItem
import net.extrawdw.notisync.protocol.AssetSyncKind
import net.extrawdw.notisync.protocol.CallType
import net.extrawdw.notisync.protocol.Capability
import net.extrawdw.notisync.protocol.CapturedNotification
import net.extrawdw.notisync.protocol.ClientId
import net.extrawdw.notisync.protocol.MirrorCategory
import net.extrawdw.notisync.protocol.DataSync
import net.extrawdw.notisync.protocol.DataSyncKind
import net.extrawdw.notisync.protocol.DismissEvent
import net.extrawdw.notisync.protocol.MessageType
import net.extrawdw.notisync.protocol.NotificationStyle
import net.extrawdw.notisync.protocol.OriginPlatform
import net.extrawdw.notisync.protocol.PrivateAssetRef
import net.extrawdw.notisync.protocol.ProtocolCodec
import net.extrawdw.notisync.protocol.Urgency

import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneId

/** Renders / clears mirrored notifications. Implemented by the notification layer. */
/** Which render in a mirror's lifecycle this is — the segmentation axis for `mirror_render` latency: an
 *  ENRICH re-render (after an asset arrives) or ICON_UPGRADE has a very different `latency_ms` than the
 *  INITIAL post, so averaging them together would be meaningless. */
enum class RenderPhase { INITIAL, ENRICH, REPLAY, ICON_UPGRADE }

interface MirrorRenderer {
    /**
     * Post (or update) the mirror for [notif]. [silent] suppresses this one post's sound/heads-up without
     * touching the channel — set for a re-render that only refreshes graphics on an already-posted
     * notification (an asset finished downloading), which must never re-alert. The first render of a post
     * leaves it false and lets the source's own [CapturedNotification.onlyAlertOnce] decide. [phase] is
     * instrumentation only — it tags the `mirror_render` trace and does not affect behaviour.
     */
    fun render(
        notif: CapturedNotification,
        silent: Boolean = false,
        phase: RenderPhase = RenderPhase.INITIAL,
    )
    fun clear(sourceClientId: ClientId, sourceKey: String)
}

/** Cancels a local original notification (provider side) when a remote dismissal arrives. */
fun interface OriginalCanceler {
    fun cancel(sourceKey: String)
}

/**
 * Performs a peer's [ActionEvent] on the origin notification (provider side): fire the matching
 * action's PendingIntent / the content intent (Android listener), or the ANCS action (iPhone
 * bridge). Implementations ignore keys that aren't theirs, like [OriginalCanceler].
 */
fun interface OriginalActionPerformer {
    fun perform(event: ActionEvent)
}

/**
 * Maps a rendered mirror back to the relay message that delivered it, so a *local* dismissal can tell
 * the broker to drop that message — otherwise the still-queued copy is redelivered later and the
 * dismissed notification reappears. Persisted by the data layer (survives a restart); a no-op when the
 * engine runs without one (tests, provider-only devices).
 */
interface MirrorAckIndex {
    /** Remember that [messageId] delivered the mirror for ([sourceClientId], [sourceKey]). */
    fun recordMirror(sourceClientId: ClientId, sourceKey: String, messageId: String)

    /** The mirror for ([sourceClientId], [sourceKey]) was dismissed — queue its message for relay-ack. */
    fun onDismissed(sourceClientId: ClientId, sourceKey: String)
}

enum class MirrorPostDecision { FIRST, NEWER, STALE }

/** Durable last-writer-wins state shared by live delivery and relay reconciliation. */
interface MirrorLifecycleStore {
    fun acceptPost(sourceClientId: ClientId, sourceKey: String, postTime: Long): MirrorPostDecision

    /** Record a dismissal and return whether it is new enough to clear the current mirror. */
    fun recordDismissal(sourceClientId: ClientId, sourceKey: String, dismissedAt: Long): Boolean
}

/** The outcome of resolving a batch of private-asset refs on the consumer side. */
data class ResolveResult(val newlyAvailable: Boolean, val stillMissing: List<PrivateAssetRef>)

/** Why an [AssetResolver.ensureLocal] ran — separates the initial delivery fetch from a post-repair fetch
 *  (which already paid an ASSET_MISSING mesh round-trip). Instrumentation only; does not affect behaviour. */
enum class AssetTrigger { INITIAL, REPAIR }

/** Fetches/repairs private graphics for the mirror engine (consumer + provider sides). */
interface AssetResolver {
    /** Fetch + decrypt + verify any [refs] not already cached (consumer side). */
    suspend fun ensureLocal(
        refs: List<PrivateAssetRef>,
        trigger: AssetTrigger = AssetTrigger.INITIAL,
    ): ResolveResult

    /**
     * Re-seal + re-upload a previously-sent asset under its existing id (provider repair). Returns a
     * fresh ref to hand back to the requester, or null if this device no longer holds the plaintext
     * or ticket needed to repair it.
     */
    suspend fun repair(assetHash: String, sourceClientId: ClientId): PrivateAssetRef?
}

/**
 * The notification-mirroring application over [SecureChannel] — one feature client among future
 * several. It seals captures/dismissals to the own mesh, renders inbound `NOTIFICATION` / `DISMISSAL`
 * (verified + decrypted by the channel before it ever reaches here), and runs the private-asset
 * (`ASSET`) repair dance. It holds no crypto, no fan-out, and no trust state — the channel and the
 * trust foundation own those.
 */
class MirrorEngine(
    private val channel: SecureChannel,
    private val renderer: MirrorRenderer,
    private val activityLog: ActivityLog,
    private val activityText: ActivityText,
    private val scope: CoroutineScope,
    private val assetResolver: AssetResolver? = null,
    private val now: () -> Long = { System.currentTimeMillis() },
    /** Resolves a package name to a user-facing app label; defaults to the package itself. */
    private val appLabelResolver: (String) -> String = { it },
    /** Resolves an authenticated sender id to a display name for activity rows; defaults to its short id. */
    private val peerNameResolver: (ClientId) -> String = { it.shortForm() },
    /** Records mirror→message mappings and queues a relay-ack on local dismissal; null disables both. */
    private val ackIndex: MirrorAckIndex? = null,
    /** Restart-surviving post watermark + dismissal tombstone store. */
    private val lifecycleStore: MirrorLifecycleStore? = null,
    /** Peer notification-suppression filters: consulted when forwarding a capture (drop a peer that asked not
     *  to receive it) and updated by an inbound `FILTER` ([onFilterSync]). Null skips remote filters. */
    private val notificationFilters: NotificationFilterStore? = null,
    /** Local per-destination forwarding controls; never applied to filter sync or other features. */
    private val notificationForwarding: NotificationForwardingStore? = null,
    private val notificationSchedules: NotificationScheduleStore? = null,
) {
    @Volatile
    var originalCanceler: OriginalCanceler? = null

    /**
     * Clears the *origin* notification on a bridged iOS device when its mirror is dismissed — the iPhone-side
     * analogue of [originalCanceler] (which cancels a local Android original). Unlike the Android case, a *local*
     * swipe of an iOS mirror does NOT remove the notification from the iPhone, so this fires from BOTH
     * [dismissLocal] (local swipe) and [onDismissal] (a peer's dismissal relayed over the mesh). Its
     * implementation ignores non-ANCS keys; null on devices that run no iOS bridge.
     */
    @Volatile
    var iosOriginCanceler: OriginalCanceler? = null

    /** Executes an inbound [ActionEvent] on a local Android original (the notification listener). */
    @Volatile
    var originalActionPerformer: OriginalActionPerformer? = null

    /** Executes an inbound [ActionEvent] on a bridged iPhone original over ANCS (PERFORM only —
     *  ANCS has no "open" command, and [CapturedNotification.hasContentIntent] stays false for
     *  bridged captures so peers never send a TAP here). Null on devices that run no iOS bridge. */
    @Volatile
    var iosOriginActionPerformer: OriginalActionPerformer? = null

    /** Notifications awaiting a repaired asset, keyed by the missing assetHash (bounded LRU). */
    private val pendingAssetRenders: MutableMap<String, CapturedNotification> =
        java.util.Collections.synchronizedMap(
            object : java.util.LinkedHashMap<String, CapturedNotification>(64, 0.75f, true) {
                override fun removeEldestEntry(eldest: Map.Entry<String, CapturedNotification>): Boolean =
                    size > 128
            }
        )

    /**
     * Activity titles of notifications we've shown, keyed by ([ClientId], sourceKey), so a later dismissal row
     * reads the same as its posted row — e.g. "WhatsApp (Dingwen's iPhone)". A [DismissEvent] carries only the
     * opaque source key, which for a bridged iPhone notification names the iPhone id (not the app), so resolving
     * the title from the key alone would surface that raw id. Bounded LRU; lost on a restart, after which a
     * dismissal row falls back to [dismissedAppName].
     */
    private val originTitles: MutableMap<String, String> =
        java.util.Collections.synchronizedMap(
            object : java.util.LinkedHashMap<String, String>(64, 0.75f, true) {
                override fun removeEldestEntry(eldest: Map.Entry<String, String>): Boolean = size > 256
            }
        )

    /**
     * Highest postTime applied per ([ClientId], sourceKey) — the single last-writer-wins watermark shared by
     * EVERY inbound render path: the alerting NOTIFICATION ([onNotification]), the prompt silentUpdate variant,
     * and the quiet DATA_SYNC update ([onQuietNotification]). Those paths ride different transport priorities
     * (HIGH vs NORMAL) and can reorder in flight, and the broker also relays a stale store-and-forward backlog
     * without coalescing — an older post must never overwrite (or re-alert for) a newer state already shown.
     * The Android graph supplies [lifecycleStore], so production state survives restart. This bounded map is
     * only the fallback for lightweight/test constructions that omit the durable store.
     */
    private val lastAppliedPostTime: MutableMap<String, Long> =
        java.util.Collections.synchronizedMap(
            object : java.util.LinkedHashMap<String, Long>(64, 0.75f, true) {
                override fun removeEldestEntry(eldest: Map.Entry<String, Long>): Boolean = size > 256
            }
        )

    /** Outcome of the watermark check-and-advance in [acceptPostTime]. */
    private enum class PostTimeAccept { FIRST, NEWER, STALE }

    /** Atomically compare [postTime] against the lifecycle watermark for this notification key and advance it when
     *  newer. FIRST = nothing was ever applied for this key (this process); STALE = strictly BEHIND the
     *  watermark. An EQUAL postTime is accepted (as NEWER): the ANCS bridge re-sends a modified iPhone
     *  notification with its unchanged Date, and an old-version source can emit an update that ties its
     *  original post to the millisecond — both must still apply (idempotent at worst), while true reorderings
     *  are strictly older thanks to the capture side's strictly-increasing update postTimes. */
    private fun acceptPostTime(
        sourceClientId: ClientId,
        sourceKey: String,
        postTime: Long,
    ): PostTimeAccept {
        lifecycleStore?.let { store ->
            return when (store.acceptPost(sourceClientId, sourceKey, postTime)) {
                MirrorPostDecision.FIRST -> PostTimeAccept.FIRST
                MirrorPostDecision.NEWER -> PostTimeAccept.NEWER
                MirrorPostDecision.STALE -> PostTimeAccept.STALE
            }
        }
        val key = titleKey(sourceClientId, sourceKey)
        return synchronized(lastAppliedPostTime) {
            val last = lastAppliedPostTime[key]
            when {
                last != null && postTime < last -> PostTimeAccept.STALE
                else -> {
                    if (last == null || postTime > last) lastAppliedPostTime[key] = postTime
                    if (last == null) PostTimeAccept.FIRST else PostTimeAccept.NEWER
                }
            }
        }
    }

    /** Register inbound handlers. Call during graph construction, before the channel starts delivering. */
    fun register() {
        channel.onMessage(MessageType.NOTIFICATION, ::onNotification)
        channel.onMessage(MessageType.DISMISSAL, ::onDismissal)
        channel.onMessage(MessageType.ACTION, ::onAction)
    }

    /** Seal [notif] to the own mesh; returns the number of peer devices it was sealed to. A peer that asked
     *  (over a DATA_SYNC FILTER) not to receive a matching notification is dropped from the recipient set.
     *  [excludeIos] additionally drops iOS peers — the listener sets it for media playback and non-media ongoing
     *  notifications whose apps have not opted into those iOS surfaces (see [notificationRecipients]). */
    suspend fun captureLocal(
        notif: CapturedNotification,
        excludeIos: Boolean = false,
        span: PerfSpan? = null,
        onScheduleBlocked: () -> Unit = {},
    ): Int {
        if (!scheduleAllows(notif)) {
            onScheduleBlocked()
            return 0
        }
        val excluded = excludedNotificationRecipients(notif)
        val scope = notificationRecipients(notif, excluded, excludeIos)
        val payload = ProtocolCodec.encodeToCbor(notif)
        span?.metric("payload_bytes", payload.size.toLong())
        span?.metric("asset_count", notif.privateRefs().size.toLong())
        val sendStartNanos = System.nanoTime()
        val n = channel.send(MessageType.NOTIFICATION, payload, scope, Urgency.HIGH)
        span?.metric("send_ms", (System.nanoTime() - sendStartNanos) / 1_000_000)
        span?.metric("recipient_count", n.toLong())
        if (n > 0) rememberTitle(notif)
        if (n > 0 && !notif.isGroupSummary) activityLog.add(
            ActivityEvent.Kind.SENT,
            originTitle(notif),
            activityText.mirroredToDevices(n),
            now()
        )
        return n
    }

    private fun scheduleAllows(notif: CapturedNotification): Boolean =
        notif.originPlatform != OriginPlatform.ANDROID_LOCAL || notificationSchedules?.isAllowed(
            notif.packageName,
            LocalDateTime.ofInstant(Instant.ofEpochMilli(now()), ZoneId.systemDefault()),
        ) != false

    /** A remote filter update can never override a local forwarding opt-out. */
    private fun excludedNotificationRecipients(notif: CapturedNotification): Set<ClientId> =
        notificationForwarding?.recipientsToExclude(notif.originPlatform).orEmpty() +
            notificationFilters?.recipientsToExclude(notif).orEmpty()

    private fun notificationRecipients(
        notif: CapturedNotification,
        excluded: Set<ClientId>,
        excludeIos: Boolean,
    ): Recipients {
        val requiredCapabilities = buildSet {
            add(Capability.DISPLAY)
            when {
                notif.isGroupSummary -> add(Capability.DISPLAY_ANDROID_GROUP_SUMMARIES)
                isIosBridgedMedia(notif) || excludeIos -> add(Capability.DISPLAY_NOTIFICATION_UPDATES)
            }
        }
        return when {
            // This is the caller's user/app opt-in gate, so it remains authoritative even after the peer moves
            // to capability routing. The capability is an additional requirement, not a replacement for consent.
            excludeIos -> Recipients.OwnMeshFiltered(
                excluded = excluded,
                excludedPlatforms = IOS_PLATFORMS,
                requiredCapabilities = requiredCapabilities,
            )

            // These payloads historically skipped iOS: Android group-summary render control and an iPhone's own
            // now-playing card bridged over AMS. Preserve that fallback for legacy peers; a routed peer can opt in
            // only by declaring the precise capability.
            notif.isGroupSummary || isIosBridgedMedia(notif) ->
                Recipients.OwnMeshFiltered(
                    excluded = excluded,
                    legacyExcludedPlatforms = IOS_PLATFORMS,
                    requiredCapabilities = requiredCapabilities,
                )

            else -> Recipients.OwnMeshFiltered(
                excluded = excluded,
                requiredCapabilities = requiredCapabilities,
            )
        }
    }

    private fun isIosBridgedMedia(notif: CapturedNotification): Boolean =
        notif.originPlatform == OriginPlatform.IOS_ANCS && notif.style == NotificationStyle.MEDIA

    /**
     * Seal [notif] to the own mesh over the QUIET channel — DATA_SYNC ([DataSyncKind.NOTIFICATION]) at
     * [Urgency.NORMAL] (FCM NORMAL / APNs background) — so it updates peers without waking them like an alert
     * push. GENERIC: any notification may ride this (the first user is throttled ongoing-notification updates,
     * but the API is not ongoing-specific). Returns the recipient count. Legacy iOS peers are excluded; a routed
     * peer must explicitly announce DISPLAY_NOTIFICATION_UPDATES. A peer that asked (over a FILTER) not to receive
     * a matching notification is still dropped, exactly as in [captureLocal].
     */
    suspend fun sendNotificationQuiet(notif: CapturedNotification): Int {
        if (!scheduleAllows(notif)) return 0
        val excluded = excludedNotificationRecipients(notif)
        val payload = ProtocolCodec.encodeToCbor(DataSync(DataSyncKind.NOTIFICATION, notification = notif))
        val n = channel.send(
            MessageType.DATA_SYNC,
            payload,
            Recipients.OwnMeshFiltered(
                excluded = excluded,
                legacyExcludedPlatforms = IOS_PLATFORMS,
                requiredCapabilities = setOf(
                    Capability.DISPLAY,
                    Capability.DISPLAY_NOTIFICATION_UPDATES,
                ),
            ),
            Urgency.NORMAL,
        )
        if (n > 0) rememberTitle(notif)
        return n
    }

    /**
     * Seal a PROMPT in-place update of an already-shown ongoing mirror — a media notification's DRAMATIC
     * playback change (track change / play↔pause) — over the ALERTING transport ([MessageType.NOTIFICATION] at
     * [Urgency.HIGH], so FCM HIGH / APNs immediate) rather than the NORMAL-priority quiet channel, so a peer's
     * media-controls card flips at once instead of coasting. The payload is flagged [CapturedNotification.silentUpdate]
     * so the consumer renders it silently in place with last-writer-wins, exactly like [sendNotificationQuiet]
     * (see [onNotification] → [renderQuietUpdate]) — the HIGH priority buys latency, not a second alert.
     *
     * iOS peers are dropped unless [allowIos] (the caller's relevant per-app iOS opt-in), even when capability
     * routing says the peer can consume the update. Without com.apple.developer.usernotifications.filtering an
     * iPhone can't render this silently and would re-alert on every change. A peer that asked (over a FILTER) not
     * to receive a matching notification is still dropped.
     * Returns the recipient count.
     */
    suspend fun sendOngoingUpdatePrompt(notif: CapturedNotification, allowIos: Boolean): Int {
        if (!scheduleAllows(notif)) return 0
        val excluded = excludedNotificationRecipients(notif)
        val marked = notif.copy(silentUpdate = true)
        val recipients = Recipients.OwnMeshFiltered(
            excluded = excluded,
            excludedPlatforms = if (allowIos) emptySet() else IOS_PLATFORMS,
            requiredCapabilities = setOf(
                Capability.DISPLAY,
                Capability.PUSH_FILTERING,
                Capability.DISPLAY_NOTIFICATION_UPDATES,
            ),
        )
        val payload = ProtocolCodec.encodeToCbor(marked)
        val n = channel.send(MessageType.NOTIFICATION, payload, recipients, Urgency.HIGH)
        if (n > 0) rememberTitle(marked)
        return n
    }

    suspend fun dismissLocal(sourceClientId: ClientId, sourceKey: String, syncToMesh: Boolean = true) {
        // Drop the still-queued relay copy of the notification we're dismissing (no-op for our own
        // captures, which were never received). Done first so the ack is queued even if the DISMISSAL
        // broadcast below fails — the queue is local and drained by the relay worker. Runs even when we do
        // NOT sync to the mesh, so a swiped mirror doesn't immediately re-post from a still-queued copy.
        ackIndex?.onDismissed(sourceClientId, sourceKey)
        val dismissedAt = now()
        lifecycleStore?.recordDismissal(sourceClientId, sourceKey, dismissedAt)
        // A non-clearable source (an ongoing notification) can't be cleared on its origin, and its mirrors on
        // OTHER peers should stay put — so a local swipe of such a mirror is local-only: no mesh DISMISSAL and
        // no origin cancel. The relay-ack above already made the local swipe stick.
        if (!syncToMesh) return
        // No local-suppression set here: echoes from our own cancelNotification() (issued on a remote
        // dismissal) carry REASON_LISTENER_CANCEL and are filtered out by the listener's reason
        // allowlist. A permanent suppression set would wrongly block re-dismissals of reused keys.
        val event = DismissEvent(sourceClientId, sourceKey, dismissedAt)
        // Best-effort broadcast: on a broker failure (socket timeout, attestation cooldown) peers simply
        // keep their mirror — a swipe must never throw. The local-first work around the send still runs
        // either way: the relay ack above is already queued, and the ANCS origin-clear below is local BLE,
        // independent of broker reachability.
        val n = runCatching {
            channel.send(
                MessageType.DISMISSAL,
                ProtocolCodec.encodeToCbor(event),
                Recipients.OwnMesh,
                Urgency.NORMAL
            )
        }.getOrDefault(0)
        if (n > 0) activityLog.add(
            ActivityEvent.Kind.DISMISSED,
            dismissedTitle(sourceClientId, sourceKey),
            activityText.syncedToDevices(n),
            now()
        )
        // A bridged iOS notification isn't removed from the iPhone when its mirror is swiped here — propagate
        // the dismissal back over ANCS so it clears on the source device too (no-op for non-ANCS keys).
        iosOriginCanceler?.cancel(sourceKey)
    }

    /**
     * The user pressed a mirrored action button — unicast a PERFORM [ActionEvent] to the origin
     * client (the only peer that can fire the real PendingIntent), at HIGH urgency because the user
     * is standing at this device waiting for the origin to act. When the origin IS this device — a
     * bridged iPhone notification the iOS bridge rendered locally — the action is performed here
     * directly instead (see [sendAction]), since a self-addressed broker unicast reaches no one.
     * Best-effort like [dismissLocal]: a button press must never throw. Returns true when it reached
     * the broker for the origin (or was performed locally).
     */
    suspend fun performRemote(
        sourceClientId: ClientId,
        sourceKey: String,
        actionIndex: Int,
        actionTitle: String,
        remoteInputText: String? = null,
        actionGeneration: Long? = null,
        actionToken: String? = null,
    ): Boolean = sendAction(
        ActionEvent(
            sourceClientId = sourceClientId,
            sourceKey = sourceKey,
            kind = ActionKind.PERFORM,
            actionIndex = actionIndex,
            actionTitle = actionTitle,
            remoteInputText = remoteInputText,
            actedAt = now(),
            actionGeneration = actionGeneration,
            actionToken = actionToken,
        )
    )

    /** The user tapped a mirrored notification — ask the origin to open it (fire its content intent). */
    suspend fun tapRemote(sourceClientId: ClientId, sourceKey: String): Boolean = sendAction(
        ActionEvent(sourceClientId = sourceClientId, sourceKey = sourceKey, kind = ActionKind.TAP, actedAt = now())
    )

    /** The user pressed a transport control on a mirrored MEDIA session — ask the origin to replay it on the
     *  real source MediaSession (play/pause/skip/seek/volume). Best-effort, HIGH urgency (user is waiting). */
    suspend fun mediaCommandRemote(
        sourceClientId: ClientId,
        sourceKey: String,
        command: MediaCommand,
        seekMs: Long? = null,
        customAction: String? = null,
        volume: Int? = null,
    ): Boolean = sendAction(
        ActionEvent(
            sourceClientId = sourceClientId,
            sourceKey = sourceKey,
            kind = ActionKind.MEDIA,
            mediaCommand = command,
            mediaSeekMs = seekMs,
            mediaCustomAction = customAction,
            mediaVolume = volume,
            actedAt = now(),
        )
    )

    private suspend fun sendAction(event: ActionEvent): Boolean {
        // Our own capture rendered locally here (a bridged iPhone notification): Recipients.Only(self) is an
        // empty audience — the peer directory never lists this device — so unicasting would reach no one and
        // onAction would never fire. Perform on the same performers onAction uses, as dismissLocal does for a
        // local swipe.
        if (event.sourceClientId == channel.clientId) {
            originalActionPerformer?.perform(event)
            iosOriginActionPerformer?.perform(event)
            return true
        }
        val n = runCatching {
            channel.send(
                MessageType.ACTION,
                ProtocolCodec.encodeToCbor(event),
                Recipients.Only(event.sourceClientId),
                Urgency.HIGH,
            )
        }.getOrDefault(0)
        if (n > 0) activityLog.add(
            ActivityEvent.Kind.SENT,
            dismissedTitle(event.sourceClientId, event.sourceKey),
            activityText.actionToDevice(event.actionTitle, peerNameResolver(event.sourceClientId)),
            now(),
        )
        return n > 0
    }

    private fun onAction(msg: InboundMessage) {
        if (!SendPolicy.mayAccept(msg.typ, null, msg.senderOwnDevice)) return
        val event = ProtocolCodec.decodeFromCbor<ActionEvent>(msg.body)
        // Only the origin performs: an event addressed to another client's capture is a routing bug
        // (ACTION is unicast to sourceClientId), and firing PendingIntents by key must never be
        // steerable by anything but our own captures.
        if (event.sourceClientId != channel.clientId) return
        originalActionPerformer?.perform(event)
        iosOriginActionPerformer?.perform(event)
        activityLog.add(
            ActivityEvent.Kind.RECEIVED,
            dismissedTitle(event.sourceClientId, event.sourceKey),
            activityText.actionByDevice(event.actionTitle, peerNameResolver(msg.senderId)),
            now(),
            deliveryMode = msg.deliveryMode.ifKnown(),
        )
    }

    private fun onNotification(msg: InboundMessage) {
        if (!SendPolicy.mayAccept(msg.typ, null, msg.senderOwnDevice)) return
        val notif = ProtocolCodec.decodeFromCbor<CapturedNotification>(msg.body)
        // A prompt in-place update of an already-shown ongoing mirror (a media track / play↔pause change) rides
        // the alerting NOTIFICATION transport for latency but must be applied like a quiet DATA_SYNC update —
        // silent, in place, last-writer-wins — never as a fresh alert or a second RECEIVED activity row.
        if (notif.silentUpdate) {
            renderQuietUpdate(notif, msg)
            return
        }
        // Shared last-writer-wins watermark with the in-place update paths: the alerting post rides HIGH
        // transport while quiet updates ride NORMAL, so it can arrive AFTER a newer state for the same key —
        // rendering it would regress the mirror and re-alert (re-ring a call the source already answered).
        // Only a STRICTLY older post drops (an equal-postTime re-send — an ANCS modification — still renders).
        // The relay copy of a dropped envelope was still handled, so it is acked and not redelivered.
        if (acceptPostTime(notif.sourceClientId, notif.sourceKey, notif.postTime) ==
            PostTimeAccept.STALE
        ) return
        // Remember which relay message delivered this mirror, so a later local dismissal can ack it
        // (drop the still-queued copy) instead of letting it be redelivered and reappear.
        ackIndex?.recordMirror(notif.sourceClientId, notif.sourceKey, msg.messageId)
        renderer.render(
            notif,
            silent = msg.forceSilent,
            phase = if (msg.forceSilent) RenderPhase.REPLAY else RenderPhase.INITIAL,
        ) // text + any already-cached graphics, posted immediately
        rememberTitle(notif)
        if (!notif.isGroupSummary) {
            activityLog.add(
                ActivityEvent.Kind.RECEIVED,
                originTitle(notif),
                activityText.fromDevice(peerNameResolver(msg.senderId)),
                now(),
                deliveryMode = msg.deliveryMode.ifKnown(),
            )
        }
        fetchGraphicsThenReRender(notif)
    }

    /**
     * Fetch any missing private graphics for [notif] off the hot path, then re-post (same tag/id, silent) with
     * them attached — the notification is never blocked on asset transfer. Anything still missing is remembered
     * and repaired over an encrypted DATA_SYNC request to the sender. Shared by the alerting [onNotification]
     * path and the quiet [onQuietNotification] update path.
     */
    private fun fetchGraphicsThenReRender(notif: CapturedNotification) {
        val refs = notif.privateRefs()
        val resolver = assetResolver
        if (resolver == null || refs.isEmpty()) return
        scope.launch {
            // Guarded: this whole tail is best-effort broker I/O (asset fetch + ASSET_MISSING send) and the
            // notification was already posted — a failure only costs the enrichment/repair round, and must not
            // escape the launch (the graphics stay repairable via a later delivery).
            runCatching {
                // The asset fetch + enriched re-render is timed by the `asset_resolve` trace inside ensureLocal;
                // it runs OFF the inline deliver path, so it is not part of `envelope_delivery`. The ENRICH
                // re-render's own latency is captured by `mirror_render{phase=enrich}`.
                val result = resolver.ensureLocal(refs)
                // Silent: the notification was already posted; this only attaches the now-downloaded graphics,
                // so it must refresh in place without a second alert.
                if (result.newlyAvailable) renderer.render(notif, silent = true, phase = RenderPhase.ENRICH)
                if (result.stillMissing.isNotEmpty()) {
                    result.stillMissing.forEach { pendingAssetRenders[it.assetHash] = notif }
                    sendAssetSync(
                        notif.sourceClientId,
                        AssetSync(
                            AssetSyncKind.ASSET_MISSING,
                            result.stillMissing.map { AssetSyncItem(it.assetHash, it.assetId) }),
                    )
                }
            }
        }
    }

    /**
     * A peer's quiet notification over DATA_SYNC ([DataSyncKind.NOTIFICATION]) — e.g. a throttled update to an
     * ongoing notification — forwarded from the foundation's sole DATA_SYNC handler. Rendered SILENTLY and in
     * place (same tag/id as the initial NOTIFICATION mirror). Last-writer-wins on [CapturedNotification.postTime]
     * per ([CapturedNotification.sourceClientId], [CapturedNotification.sourceKey]): the broker relays these
     * store-and-forward without coalescing and may deliver a stale backlog after this device was offline, so an
     * older post must never overwrite a newer one already shown. Own-mesh only (the same gate as NOTIFICATION).
     */
    fun onQuietNotification(msg: InboundMessage, sync: DataSync) {
        if (!SendPolicy.mayAccept(msg.typ, DataSyncKind.NOTIFICATION, msg.senderOwnDevice)) return
        val notif = sync.notification ?: return
        renderQuietUpdate(notif, msg)
    }

    /**
     * Apply a SILENT, in-place update to an already-shown mirror, last-writer-wins on [CapturedNotification.postTime]
     * per ([CapturedNotification.sourceClientId], [CapturedNotification.sourceKey]) so a stale store-and-forward
     * backlog never overwrites a newer post. Shared by the quiet DATA_SYNC path ([onQuietNotification]) and the
     * prompt NOTIFICATION path ([onNotification] when [CapturedNotification.silentUpdate] is set) — both consult the
     * SAME [lastAppliedPostTime] high-water map (as does the alerting path), so a prompt update and a quiet
     * update for one key can never invert. The caller owns the own-mesh accept gate; this only renders.
     *
     * One promotion: an update can only refresh a mirror this process has already applied. When NOTHING has
     * been applied for this key, the alerting post lost the transport race (or a restart dropped the watermark)
     * — and a fresh RINGING call must not degrade into a silently pre-created row, which would never ring, and
     * would demote the alerting post (when it lands) to an update, which the platform never launches a
     * full-screen intent for. Such an update takes the full alerting render; the late alerting post then drops
     * as stale above. Non-call states (media / progress) still apply silently — showing them is enough.
     */
    private fun renderQuietUpdate(notif: CapturedNotification, msg: InboundMessage) {
        val accepted = acceptPostTime(notif.sourceClientId, notif.sourceKey, notif.postTime)
        if (accepted == PostTimeAccept.STALE) return   // stale / out-of-order backlog — drop
        // Remember which relay message delivered this update, so a later local dismissal can ack (drop) it.
        ackIndex?.recordMirror(notif.sourceClientId, notif.sourceKey, msg.messageId)
        if (!msg.forceSilent && promoteQuietRenderToAlert(accepted == PostTimeAccept.FIRST, notif, now())) {
            renderer.render(notif) // full alerting render: ring + full-screen call surface
            rememberTitle(notif)
            if (!notif.isGroupSummary) {
                activityLog.add(
                    ActivityEvent.Kind.RECEIVED,
                    originTitle(notif),
                    activityText.fromDevice(peerNameResolver(msg.senderId)),
                    now(),
                    deliveryMode = msg.deliveryMode.ifKnown(),
                )
            }
            fetchGraphicsThenReRender(notif)
            return
        }
        // Silent + in place: an update to an already-shown notification must refresh without a second alert.
        renderer.render(notif, silent = true, phase = RenderPhase.REPLAY)
        rememberTitle(notif)
        fetchGraphicsThenReRender(notif)
    }

    private fun onDismissal(msg: InboundMessage) {
        if (!SendPolicy.mayAccept(msg.typ, null, msg.senderOwnDevice)) return
        val event = ProtocolCodec.decodeFromCbor<DismissEvent>(msg.body)
        if (lifecycleStore?.recordDismissal(event.sourceClientId, event.sourceKey, event.dismissedAt) == false) {
            return
        }
        renderer.clear(event.sourceClientId, event.sourceKey)
        originalCanceler?.cancel(event.sourceKey)
        // A peer dismissed this notification: cancel the local Android original (above) and, if it was bridged
        // from an iPhone, clear it on that iPhone too — mirroring how an Android original is cancelled on a
        // remote dismissal (no-op for non-ANCS keys).
        iosOriginCanceler?.cancel(event.sourceKey)
        activityLog.add(
            ActivityEvent.Kind.DISMISSED,
            dismissedTitle(event.sourceClientId, event.sourceKey),
            activityText.byDevice(peerNameResolver(msg.senderId)),
            now(),
            deliveryMode = msg.deliveryMode.ifKnown(),
        )
    }

    /**
     * Private-asset repair, forwarded from the foundation's sole DATA_SYNC handler (the notification
     * app owns the `ASSET` sub-kind). Applies its own own-mesh gate, since only own devices repair.
     */
    fun onAssetSync(msg: InboundMessage, sync: DataSync) {
        if (!SendPolicy.mayAccept(msg.typ, DataSyncKind.ASSET, msg.senderOwnDevice)) return
        val asset = sync.asset ?: return
        val resolver = assetResolver ?: return
        // Both branches are best-effort broker I/O (re-upload + ASSET_READY reply / fetch + re-render):
        // guarded so a network failure drops just this repair round instead of escaping the launch — the
        // requester's pending render survives, and a later exchange retries.
        when (asset.kind) {
            AssetSyncKind.ASSET_MISSING -> scope.launch {
                runCatching {
                    repairAndReply(
                        msg.senderId,
                        asset.items,
                        resolver
                    )
                }
            }

            AssetSyncKind.ASSET_READY -> scope.launch { runCatching { applyRepaired(asset.items, resolver) } }
        }
    }

    /**
     * A peer's notification-suppression request, forwarded from the foundation's sole DATA_SYNC handler. The
     * peer (chiefly the iOS client) asks this device — a notification source — to stop delivering matching
     * captures to it; we save the snapshot keyed by the requester and honor it on the next [captureLocal].
     * Own-mesh only (the same gate as ASSET, since notifications only flow within the own mesh), and a no-op
     * without a filter store.
     */
    fun onFilterSync(msg: InboundMessage, sync: DataSync) {
        if (!SendPolicy.mayAccept(msg.typ, DataSyncKind.FILTER, msg.senderOwnDevice)) return
        val filter = sync.filter ?: return
        val store = notificationFilters ?: return
        // Log a RECEIVED row (with how it was delivered) only on a real change — the source re-announces the
        // same filter periodically, and those idempotent repeats must not spam the activity feed.
        if (!store.apply(msg.senderId, filter)) return
        activityLog.add(
            ActivityEvent.Kind.RECEIVED,
            peerNameResolver(msg.senderId),
            if (filter.rules.isEmpty()) activityText.filtersCleared()
            else activityText.filtersUpdated(filter.rules.size),
            now(),
            deliveryMode = msg.deliveryMode.ifKnown(),
        )
    }

    /** Provider side: re-upload each requested asset under its existing id and reply ASSET_READY. */
    private suspend fun repairAndReply(
        requester: ClientId,
        items: List<AssetSyncItem>,
        resolver: AssetResolver
    ) {
        val ready = ArrayList<PrivateAssetRef>(items.size)
        for (item in items) resolver.repair(item.assetHash, channel.clientId)?.let { ready.add(it) }
        if (ready.isEmpty()) return
        sendAssetSync(
            requester,
            AssetSync(
                AssetSyncKind.ASSET_READY,
                ready.map { AssetSyncItem(it.assetHash, it.assetId, it) })
        )
        activityLog.add(
            ActivityEvent.Kind.SENT,
            activityText.assetRepairTitle(),
            activityText.assetRepairDetail(ready.size, requester.shortForm()),
            now(),
        )
    }

    /** Consumer side: fetch each repaired asset and re-post the notification that was waiting on it. */
    private suspend fun applyRepaired(items: List<AssetSyncItem>, resolver: AssetResolver) {
        for (item in items) {
            val ref = item.ref ?: continue
            if (resolver.ensureLocal(listOf(ref), AssetTrigger.REPAIR).newlyAvailable) {
                // Silent: a repaired asset arriving for a notification that was already posted (render now,
                // re-render when the graphic lands) — refresh it in place, don't re-alert.
                pendingAssetRenders.remove(ref.assetHash)?.let {
                    renderer.render(it, silent = true, phase = RenderPhase.ENRICH)
                }
            }
        }
    }

    /** Seal an [AssetSync] to a single own-mesh peer over DATA_SYNC (FCM NORMAL priority). */
    private suspend fun sendAssetSync(recipientId: ClientId, sync: AssetSync) {
        channel.send(
            MessageType.DATA_SYNC,
            ProtocolCodec.encodeToCbor(DataSync(DataSyncKind.ASSET, asset = sync)),
            Recipients.Only(recipientId),
            Urgency.NORMAL,
        )
    }

    /**
     * Best-effort app name for a dismissal Activity row when no posted title was remembered (cold cache).
     * A [DismissEvent] carries only the opaque source key. An Android key is `userId|package|id|tag|uid`,
     * so the app is the package (index 1). A bridged iPhone key is `ancs|iphoneId|bundleId|uid`, so the app
     * is the bundle id (index 2) — index 1 there is the *iPhone id*, which must never surface as the "app".
     * We resolve a friendly label when that app is installed here, else fall back to the field, then the key.
     */
    private fun dismissedAppName(sourceKey: String): String {
        val parts = sourceKey.split('|')
        val appField = if (parts.firstOrNull() == "ancs") parts.getOrNull(2) else parts.getOrNull(1)
        val pkg = appField?.takeIf { it.isNotBlank() } ?: return sourceKey
        return appLabelResolver(pkg)
    }

    /**
     * An Activity row's app title: the app label, suffixed with the originating device's name for a bridged
     * capture (an iPhone notification relayed over ANCS) — "WhatsApp (Dingwen's iPhone)" — to match the
     * mirror's notification group label. Just the app label for a local Android capture ([originDeviceName] null).
     */
    private fun originTitle(notif: CapturedNotification): String =
        notif.originDeviceName?.takeIf { it.isNotBlank() }
            ?.let { "${notif.appLabel} ($it)" } ?: notif.appLabel

    /** Remember [notif]'s Activity title so its eventual dismissal row matches its posted row. */
    private fun rememberTitle(notif: CapturedNotification) {
        originTitles[titleKey(notif.sourceClientId, notif.sourceKey)] = originTitle(notif)
    }

    /** The dismissal row's title: the remembered posted title, else a best-effort app name from the key. */
    private fun dismissedTitle(sourceClientId: ClientId, sourceKey: String): String =
        originTitles[titleKey(sourceClientId, sourceKey)] ?: dismissedAppName(sourceKey)

    private fun titleKey(sourceClientId: ClientId, sourceKey: String): String =
        "${sourceClientId.value}|$sourceKey"

    private companion object {
        /** Peer platforms that cannot consume Android group-summary render-control payloads. Lowercase, to
         *  match [Recipients.OwnMeshFiltered]'s case-insensitive platform compare. */
        val IOS_PLATFORMS = setOf("ios")
    }
}

/**
 * A RINGING (as opposed to answered/ongoing) incoming call. CallStyle gives the call type directly; a
 * non-CallStyle call (e.g. WhatsApp, `category=call`) is "ringing" when it is NOT a foreground service (the
 * answered call is an FGS). That FGS proxy is Android-only: an ANCS capture is never a foreground service and
 * its CALL category also covers missed calls / voicemail, so the proxy would ring those — an ANCS incoming
 * call is marked [CallType.INCOMING] instead (see AncsNotificationMapper), and the proxy is skipped for its
 * origin. Shared by the render policy (RemoteNotificationPoster: ring + full-screen surface) and [MirrorEngine]
 * (whether a first-applied quiet update must be promoted to an alerting render).
 */
internal fun CapturedNotification.isRingingCall(): Boolean =
    callType == CallType.INCOMING || callType == CallType.SCREENING ||
        (callType == null && category == MirrorCategory.CALL &&
            originPlatform != OriginPlatform.IOS_ANCS && !isForegroundService)

/**
 * Whether a ringing call is still FRESH enough to alert (ring / launch the call screen). A call notification
 * can reach this device long after it was posted — queued behind a BLE/mesh reconnect, a delayed relay, or an
 * ANCS replay whose Date is old — and must not ring the phone (or pop the lock-screen call surface) minutes
 * after it actually rang. The mirror still posts; only the alerting surfaces are gated. A future /
 * slightly-negative age (source clock ahead of ours) counts as fresh.
 */
internal fun CapturedNotification.isFreshCall(nowMs: Long): Boolean = nowMs - postTime <= STALE_CALL_RING_MS

/** Max age (now − postTime) of a ringing-call mirror that may still ring or launch the call screen. */
internal const val STALE_CALL_RING_MS = 60_000L

/** Whether a quiet/prompt in-place update must take the full ALERTING render instead: nothing was ever
 *  applied for its key here (the alerting post lost the race or never arrived), and it is a ringing call
 *  fresh enough to still alert. See [MirrorEngine.renderQuietUpdate]. */
internal fun promoteQuietRenderToAlert(
    firstApplied: Boolean,
    notif: CapturedNotification,
    nowMs: Long,
): Boolean = firstApplied && notif.isRingingCall() && notif.isFreshCall(nowMs)

/** Every private asset referenced by a notification body (icons, pictures, avatars, inline media). */
private fun CapturedNotification.privateRefs(): List<PrivateAssetRef> =
    listOfNotNull(largeIcon, bigPicture, appIcon) +
        messages.flatMap { listOfNotNull(it.avatar, it.data) }
