package net.extrawdw.apps.notisync.ios

import net.extrawdw.notisync.protocol.CallType
import net.extrawdw.notisync.protocol.CapturedNotification
import java.util.concurrent.ConcurrentHashMap

/** One GATT connection. Register packets on receipt, before scheduling attribute or icon lookup.
 * Only publication and removal are serialized. Neither GATT nor network I/O holds the publication lock.
 */
internal class AncsSession {
    class Active(val key: String, val postTime: Long, val liveCall: Boolean)

    private val pending = ConcurrentHashMap<Int, Event>()
    private val active = ConcurrentHashMap<Int, Active>()
    val selfCleared = ConcurrentHashMap.newKeySet<Int>()

    fun begin(uid: Int) = Event(uid).also { pending[uid] = it }
    operator fun get(uid: Int): Active? = active[uid]

    inner class Event(val uid: Int) {
        fun isCurrent() = pending[uid] === this

        fun finish() {
            pending.remove(uid, this)
        }

        fun publish(capture: CapturedNotification, display: (CapturedNotification) -> Unit): CapturedNotification? =
            synchronized(this@AncsSession) {
                if (!isCurrent()) return null
                // ANCS Date has second precision and normally stays unchanged on a modification.
                // Keep the original display time, advancing ties just enough for live and relay ordering.
                val prior = active[uid]?.postTime
                val ordered = if (prior != null && capture.postTime <= prior) {
                    capture.copy(postTime = prior + 1)
                } else capture
                val live = ordered.callType == CallType.INCOMING || ordered.callType == CallType.ONGOING
                active[uid] = Active(ordered.sourceKey, ordered.postTime, live)
                display(ordered)
                ordered
            }

        fun remove(clear: (Active) -> Unit) = synchronized(this@AncsSession) {
            if (isCurrent()) active.remove(uid)?.let(clear)
        }
    }
}
