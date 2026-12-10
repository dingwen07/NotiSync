package net.extrawdw.apps.notisync.data

import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.time.LocalDateTime

class NotificationScheduleStoreTest {
    @get:Rule val temporaryFolder = TemporaryFolder()

    @Test fun editsAndDeletionPersistAndColdStartUsesSavedRules() = runBlocking {
        val file = File(temporaryFolder.root, "schedules.preferences_pb")
        val firstJob = Job()
        val first = NotificationScheduleStore(PreferenceDataStoreFactory.create(
            scope = CoroutineScope(firstJob + Dispatchers.Unconfined),
        ) { file })
        assertTrue(first.rules.value.isEmpty())
        val global = NotificationScheduleRule("global", 540, 1020, setOf(1, 2, 3, 4, 5))
        val specific = NotificationScheduleRule("specific", 1080, 1200, setOf(7), setOf("chat"))
        first.save(global)
        first.save(specific)
        val edited = global.copy(endMinute = 960)
        first.save(edited)
        assertEquals(listOf(edited, specific), first.rules.value)
        firstJob.cancelAndJoin()

        val secondJob = Job()
        try {
            val second = NotificationScheduleStore(PreferenceDataStoreFactory.create(
                scope = CoroutineScope(secondJob + Dispatchers.Unconfined),
            ) { file })
            assertEquals(listOf(edited, specific), second.rules.value)
            assertFalse(second.isAllowed("chat", LocalDateTime.parse("2026-12-07T16:00")))
            second.remove("global")
            assertTrue(second.isAllowed("other", LocalDateTime.parse("2026-12-07T01:00")))
            second.remove("specific")
            assertTrue(second.rules.value.isEmpty())
        } finally {
            secondJob.cancelAndJoin()
        }
    }

    @Test fun invalidPersistedRulesDoNotCrashStartupAndCanBeReplaced() = runBlocking {
        val valid = NotificationScheduleRule("valid", 540, 1020)
        val invalid = valid.copy(id = "invalid", startMinute = -1)
        val values = listOf(
            "not json",
            "{}",
            "[{\"id\":null}]",
            net.extrawdw.notisync.protocol.ProtocolCodec.encodeToJson(listOf(valid, invalid)),
        )
        for ((index, value) in values.withIndex()) {
            val job = Job()
            try {
                val data = PreferenceDataStoreFactory.create(
                    scope = CoroutineScope(job + Dispatchers.Unconfined),
                ) { File(temporaryFolder.root, "corrupt-$index.preferences_pb") }
                data.edit { it[stringPreferencesKey("notification_sending_schedules")] = value }
                val store = NotificationScheduleStore(data)
                assertEquals(if (index == 3) listOf(valid) else emptyList<NotificationScheduleRule>(), store.rules.value)
                store.save(valid)
                assertEquals(listOf(valid), store.rules.value)
                store.remove(valid.id)
                assertTrue(store.rules.value.isEmpty())
            } finally {
                job.cancelAndJoin()
            }
        }
    }

    @Test fun duplicateIdsAreRepairedStablyAndEachRuleEditsAndDeletesIndependently() = runBlocking {
        val job = Job()
        try {
            val data = PreferenceDataStoreFactory.create(
                scope = CoroutineScope(job + Dispatchers.Unconfined),
            ) { File(temporaryFolder.root, "duplicates.preferences_pb") }
            val original = NotificationScheduleRule("same", 540, 600)
            val duplicate = original.copy(startMinute = 1000, endMinute = 1200)
            val collision = original.copy(id = "same-recovered-1")
            data.edit { it[stringPreferencesKey("notification_sending_schedules")] =
                net.extrawdw.notisync.protocol.ProtocolCodec.encodeToJson(listOf(original, duplicate, collision)) }
            val store = NotificationScheduleStore(data)
            val recovered = duplicate.copy(id = "same-recovered-2")
            assertEquals(listOf(original, recovered, collision), store.rules.value)
            assertEquals(store.rules.value, NotificationScheduleStore(data).rules.value)
            assertTrue(store.isAllowed("chat", LocalDateTime.parse("2026-12-07T18:00")))
            val edited = recovered.copy(endMinute = 1300)
            store.save(edited)
            assertEquals(listOf(original, edited, collision), store.rules.value)
            store.remove(original.id)
            assertEquals(listOf(edited, collision), NotificationScheduleStore(data).rules.value)
        } finally {
            job.cancelAndJoin()
        }
    }

    @Test(expected = IllegalArgumentException::class)
    fun invalidRuleCannotBeSaved() = runBlocking {
        val job = Job()
        try {
            val store = NotificationScheduleStore(PreferenceDataStoreFactory.create(
                scope = CoroutineScope(job + Dispatchers.Unconfined),
            ) { File(temporaryFolder.root, "invalid.preferences_pb") })
            store.save(NotificationScheduleRule("invalid", -1, 100, setOf(1)))
        } finally {
            job.cancelAndJoin()
        }
    }
}
