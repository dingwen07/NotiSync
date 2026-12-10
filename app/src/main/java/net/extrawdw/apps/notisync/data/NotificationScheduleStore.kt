package net.extrawdw.apps.notisync.data

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import net.extrawdw.notisync.protocol.ProtocolCodec
import java.time.LocalDateTime

/** Device-local schedules. Load synchronously so cold-start captures honor saved windows too. */
class NotificationScheduleStore(private val store: DataStore<Preferences>) {
    private val key = stringPreferencesKey("notification_sending_schedules")
    private val mutex = Mutex()
    private val _rules = MutableStateFlow(read(runBlocking { store.data.first() }))
    val rules = _rules.asStateFlow()

    fun isAllowed(packageName: String, at: LocalDateTime = LocalDateTime.now()): Boolean =
        notificationScheduleAllows(_rules.value, packageName, at)

    suspend fun save(rule: NotificationScheduleRule) = mutex.withLock {
        require(rule.isValid()) { "Invalid notification schedule" }
        val persisted = store.edit {
            val current = read(it)
            val updated = if (current.any { existing -> existing.id == rule.id }) {
                current.map { existing -> if (existing.id == rule.id) rule else existing }
            } else current + rule
            it[key] = ProtocolCodec.encodeToJson(updated)
        }
        _rules.value = read(persisted)
    }

    suspend fun remove(id: String) = mutex.withLock {
        val persisted = store.edit {
            it[key] = ProtocolCodec.encodeToJson(read(it).filterNot { rule -> rule.id == id })
        }
        _rules.value = read(persisted)
    }

    private fun read(preferences: Preferences): List<NotificationScheduleRule> {
        val valid = preferences[key]?.let { encoded ->
            runCatching { ProtocolCodec.decodeFromJson<List<NotificationScheduleRule>>(encoded) }.getOrNull()
        }.orEmpty().filter { it.isValid() }
        val reserved = valid.map { it.id }.toMutableSet()
        val seen = HashSet<String>()
        return valid.map { rule ->
            if (seen.add(rule.id)) rule else {
                var suffix = 1
                while (!reserved.add("${rule.id}-recovered-$suffix")) suffix++
                rule.copy(id = "${rule.id}-recovered-$suffix")
            }
        }
    }
}
