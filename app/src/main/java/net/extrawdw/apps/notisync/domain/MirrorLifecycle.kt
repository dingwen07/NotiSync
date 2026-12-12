package net.extrawdw.apps.notisync.domain

import net.extrawdw.notisync.peer.channel.InboundMessage
import net.extrawdw.notisync.protocol.CapturedNotification
import net.extrawdw.notisync.protocol.ClientId
import net.extrawdw.notisync.protocol.DismissEvent
import java.util.Collections

/** Which render in a mirror's lifecycle this is — the segmentation axis for `mirror_render` latency: an
 *  ENRICH re-render (after an asset arrives) or ICON_UPGRADE has a very different `latency_ms` than the
 *  INITIAL post, so averaging them together would be meaningless. */
enum class RenderPhase { INITIAL, UPDATE, ENRICH, REPLAY, ICON_UPGRADE }

internal const val CALL_MEDIA_IDLE_MS = 2 * 60 * 60 * 1_000L
internal const val ONGOING_IDLE_MS = 24 * 60 * 60 * 1_000L

internal fun CapturedNotification.mirrorLifetimeMs(): Long? = when {
    isGroupSummary || isRingingCall() -> null // Ringing already has a short Android timeout.
    isAnsweredCall() || isMediaPlaybackStyle() -> CALL_MEDIA_IDLE_MS
    isOngoing -> ONGOING_IDLE_MS
    else -> null
}

/** Only the receiver owns the deadline. The source post time identifies which version it covers. */
internal data class MirrorExpiry(val client: ClientId, val source: String, val postTime: Long, val expiresAt: Long)

interface MirrorRenderer {
    /**
     * Post or update the mirror for [notif]. [silent] and [CapturedNotification.quietDelivery]
     * suppress new alerts. A silent live update or artwork refresh can preserve an active call screen.
     * [phase] distinguishes these refreshes from a replay and labels the render for instrumentation.
     */
    fun render(
        notif: CapturedNotification,
        silent: Boolean = false,
        phase: RenderPhase = RenderPhase.INITIAL,
        expiresAt: Long? = null,
    )
    /** Resolve optional public artwork off the render path. The lifecycle checks the revision on completion. */
    fun requestIconUpgrade(notif: CapturedNotification, onReady: () -> Unit) {}
    fun clear(sourceClientId: ClientId, sourceKey: String, ringingOnly: Boolean = false)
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

/**
 * Orders acceptance and presentation together for each source. Live delivery, relay reconciliation,
 * bridge display and asynchronous artwork must all go through this owner. No network I/O under a lock.
 */
internal class MirrorLifecycle(
    private val renderer: MirrorRenderer,
    private val quietHours: QuietHoursPolicy,
    private val store: MirrorLifecycleStore? = null,
    private val acks: MirrorAckIndex? = null,
    private val now: () -> Long = System::currentTimeMillis,
) {
    private data class Key(val client: ClientId, val source: String)

    // A new object for every accepted change, even when timestamps tie. Keep no notification content
    // here. The store owns ordering across restarts. After eviction or restart a swipe falls back
    // to the permission carried by the displayed notification.
    private class Revision(
        val postTime: Long?,
        val dismissedAt: Long? = null,
        val canSyncDismissal: Boolean = true,
    )
    private val revisions = Collections.synchronizedMap(
        object : LinkedHashMap<Key, Revision>(64, 0.75f, true) {
            override fun removeEldestEntry(eldest: Map.Entry<Key, Revision>) = size > 256
        }
    )
    // Synchronous channel callbacks run on delivery workers. Fixed stripes avoid retaining a lock per
    // notification forever. A database transaction alone would leave a gap before render/clear.
    private val locks = Array(64) { Any() }
    private fun lock(key: Key) = locks[key.hashCode().mod(locks.size)]

    // Separate from the artwork LRU: a quiet call can outlive many unrelated messages. The posted
    // notifications carry the same metadata across process death. Do not retain their content here.
    private val expirations = mutableMapOf<Key, MirrorExpiry>()
    private var scheduleSweep: (Boolean) -> Unit = {}

    /** Called at startup, before live delivery and bridge callbacks can render anything. */
    fun startExpiryTracking(posted: List<MirrorExpiry>, schedule: (Boolean) -> Unit) {
        for (row in posted) {
            val key = Key(row.client, row.source)
            expirations[key] = row
            revisions[key] = Revision(row.postTime)
        }
        expireStaleMirrors()
        scheduleSweep = schedule
        schedule(expirations.isNotEmpty())
    }

    private fun track(key: Key, expiry: MirrorExpiry?) = synchronized(expirations) {
        val wasEmpty = expirations.isEmpty()
        if (expiry == null) expirations.remove(key) else expirations[key] = expiry
        if (wasEmpty != expirations.isEmpty()) scheduleSweep(expirations.isNotEmpty())
    }

    fun expireStaleMirrors() {
        val cutoff = now()
        val due = synchronized(expirations) { expirations.values.filter { it.expiresAt <= cutoff } }
        for (row in due) {
            val key = Key(row.client, row.source)
            synchronized(lock(key)) {
                // Delivery can replace a row between taking the snapshot and acquiring its lock.
                if (synchronized(expirations) { expirations[key] } !== row) return@synchronized
                // Retire only this source version. A newer (even delayed) post can still appear.
                // A newer suppressed post may own the watermark while the old row is still visible.
                if (recordDismissal(key, row.postTime)) acks?.onDismissed(key.client, key.source)
                renderer.clear(key.client, key.source)
                track(key, null)
            }
        }
    }

    class Post(
        val notification: CapturedNotification,
        val isInitial: Boolean,
        val enrich: () -> Unit,
    )

    fun receive(capture: CapturedNotification, message: InboundMessage): Post? {
        val key = Key(capture.sourceClientId, capture.sourceKey)
        return synchronized(lock(key)) {
            val accepted = store?.acceptPost(key.client, key.source, capture.postTime)
                ?: acceptInMemory(revisions[key], capture.postTime)
            if (accepted == MirrorPostDecision.STALE) return null
            val local = begin(key, capture) ?: return null
            acks?.recordMirror(key.client, key.source, message.messageId)
            val silent = local.quietDelivery || message.forceSilent
            val isInitial = !local.silentUpdate ||
                (!silent && promoteQuietRenderToAlert(accepted == MirrorPostDecision.FIRST, local, now()))
            val phase = when {
                message.forceSilent -> RenderPhase.REPLAY
                isInitial -> RenderPhase.INITIAL
                else -> RenderPhase.UPDATE
            }
            show(key, local, silent || !isInitial, phase, isInitial)
        }
    }

    /** ANCS/AMS already arrive in source order and have no inbound relay message to acknowledge. */
    fun renderLocal(capture: CapturedNotification, phase: RenderPhase) {
        val key = Key(capture.sourceClientId, capture.sourceKey)
        synchronized(lock(key)) {
            val local = begin(key, capture) ?: return
            show(key, local, local.quietDelivery || phase != RenderPhase.INITIAL, phase, phase == RenderPhase.INITIAL)
        }
    }

    private fun begin(key: Key, capture: CapturedNotification): CapturedNotification? {
        revisions[key] = Revision(capture.postTime, canSyncDismissal = capture.canSyncDismissal)
        val local = quietHours.atReceipt(capture)
        if (!quietHours.suppresses(local)) return local
        // A suppressed transition can retire controls without revealing its content or syncing a dismissal.
        when {
            local.isAnsweredCall() -> renderer.clear(key.client, key.source, ringingOnly = true)
            local.isMediaPlaybackStyle() -> {
                track(key, null)
                renderer.clear(key.client, key.source)
            }
        }
        return null
    }

    private fun show(key: Key, local: CapturedNotification, silent: Boolean, phase: RenderPhase, isInitial: Boolean): Post {
        val revision = revisions[key]
        val expiry = local.mirrorLifetimeMs()?.let { lifetime ->
            val previous = synchronized(expirations) { expirations[key] }
            previous?.takeIf { it.postTime == local.postTime }
                ?: MirrorExpiry(key.client, key.source, local.postTime, now() + lifetime)
        }
        renderer.render(local, silent, phase, expiry?.expiresAt)
        track(key, expiry)
        fun refresh(artwork: RenderPhase) {
            synchronized(lock(key)) {
                if (revision != null && revisions[key] === revision) {
                    renderer.render(local, silent = true, phase = artwork, expiresAt = expiry?.expiresAt)
                }
            }
        }
        renderer.requestIconUpgrade(local) { refresh(RenderPhase.ICON_UPGRADE) }
        return Post(local, isInitial) { refresh(RenderPhase.ENRICH) }
    }

    fun clearLocal(client: ClientId, source: String) {
        val key = Key(client, source)
        synchronized(lock(key)) {
            revisions.remove(key)
            track(key, null)
            renderer.clear(client, source)
        }
    }

    /** A local swipe also wins over a concurrent repost of the row being dismissed. Clear all of its
     * surfaces together, including a ringer or media session which can outlive the notification itself. */
    fun dismissLocal(client: ClientId, source: String, syncToMesh: Boolean = true): DismissEvent? {
        val key = Key(client, source)
        synchronized(lock(key)) {
            // A quiet update can leave the old row visible. Either row can veto propagation.
            // Content-only updates under the same key keep the swipe eligible.
            val latest = revisions[key]
            val at = maxOf(now(), latest?.postTime ?: Long.MIN_VALUE)
            acks?.onDismissed(client, source)
            recordDismissal(key, at)
            track(key, null)
            renderer.clear(client, source)
            if (!syncToMesh || latest?.canSyncDismissal == false) return null
            return DismissEvent(client, source, at)
        }
    }

    fun dismissRemote(event: DismissEvent): Boolean {
        val key = Key(event.sourceClientId, event.sourceKey)
        synchronized(lock(key)) {
            if (!recordDismissal(key, event.dismissedAt)) return false
            track(key, null)
            renderer.clear(key.client, key.source)
            return true
        }
    }

    private fun recordDismissal(key: Key, at: Long): Boolean {
        val previous = revisions[key]
        // Bridge-local captures are never sent through the relay store.
        if (previous?.postTime != null && previous.postTime > at) return false
        if (store?.recordDismissal(key.client, key.source, at) == false) return false
        revisions[key] = Revision(
            previous?.postTime, maxOf(previous?.dismissedAt ?: Long.MIN_VALUE, at),
            canSyncDismissal = previous?.canSyncDismissal ?: true,
        )
        return true
    }

    /** Lightweight constructions without the durable store use the same ordering rules. */
    private fun acceptInMemory(previous: Revision?, time: Long): MirrorPostDecision = when {
        previous?.dismissedAt != null && previous.dismissedAt >= time -> MirrorPostDecision.STALE
        previous?.postTime == null -> MirrorPostDecision.FIRST
        previous.postTime > time -> MirrorPostDecision.STALE
        else -> MirrorPostDecision.NEWER
    }
}
