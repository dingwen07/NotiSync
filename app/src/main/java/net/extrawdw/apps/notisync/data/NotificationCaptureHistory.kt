package net.extrawdw.apps.notisync.data

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.Serializable
import net.extrawdw.notisync.protocol.ProtocolCodec
import java.io.IOException

/** Schedule drops and successful sends survive restarts; unsuccessful attempts remain retryable. */
class NotificationCaptureHistory(private val store: DataStore<Preferences>, scope: CoroutineScope) {
    @Serializable
    data class Entry(
        val postTime: Long,
        val sent: Boolean = false,
        val signature: Int? = null,
        val consumed: Boolean = true,
    )

    private val key = stringPreferencesKey("notification_capture_history")
    private var entries = runBlocking {
        store.data.first()[key]?.let {
            runCatching { ProtocolCodec.decodeFromJson<Map<String, Entry>>(it) }.getOrNull()
        }.orEmpty()
    }
    private var version = 0L
    private val persistedVersion = MutableStateFlow(0L)
    private val writes = Channel<Pair<Long, Map<String, Entry>>>(Channel.CONFLATED)

    init {
        scope.launch(Dispatchers.IO) {
            for ((revision, snapshot) in writes) {
                while (isActive) {
                    try {
                        store.edit { it[key] = ProtocolCodec.encodeToJson(snapshot) }
                        persistedVersion.value = revision
                        break
                    } catch (_: IOException) {
                        delay(1_000)
                    }
                }
            }
        }
    }

    @Synchronized fun get(sourceKey: String): Entry? = entries[sourceKey]

    @Synchronized fun observe(
        sourceKey: String, postTime: Long, signature: Int? = null, consumed: Boolean = true,
    ) {
        val previous = entries[sourceKey]
        if (previous != null && postTime < previous.postTime) return
        update(entries + (sourceKey to Entry(
            postTime, previous?.sent == true, signature ?: previous?.signature, consumed,
        )))
    }

    @Synchronized fun consume(sourceKey: String) {
        val previous = entries[sourceKey] ?: return
        update(entries + (sourceKey to previous.copy(consumed = true)))
    }

    @Synchronized fun sent(sourceKey: String) {
        val previous = entries[sourceKey] ?: return
        update(entries + (sourceKey to previous.copy(sent = true, consumed = true)))
    }

    @Synchronized fun remove(sourceKey: String) = update(entries - sourceKey)

    /** Prune missed removals before accepting the reconnect snapshot. */
    @Synchronized fun retain(activeKeys: Set<String>) = update(entries.filterKeys { it in activeKeys })

    internal suspend fun flush() {
        val revision = synchronized(this) { version }
        persistedVersion.first { it >= revision }
    }

    private fun update(updated: Map<String, Entry>) {
        if (updated == entries) return
        entries = updated
        writes.trySend(++version to updated)
    }
}
