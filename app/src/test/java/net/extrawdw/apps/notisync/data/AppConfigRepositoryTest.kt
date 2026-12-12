package net.extrawdw.apps.notisync.data

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import net.extrawdw.apps.notisync.data.storage.operational.AndroidAppEntity
import net.extrawdw.apps.notisync.data.storage.operational.OperationalApplicationState
import net.extrawdw.apps.notisync.testsupport.InMemoryOperationalApplicationState
import org.junit.Assert.assertEquals
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class AppConfigRepositoryTest {
    @Test fun delayedConfigWriteCannotUndoALaterQuietHoursChange() = runTest {
        val state = InMemoryOperationalApplicationState()
        val started = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val delayed = object : OperationalApplicationState by state {
            override suspend fun setAndroidAppConfig(packageName: String, json: String) {
                if (started.complete(Unit)) release.await()
                state.setAndroidAppConfig(packageName, json)
            }
        }
        val repository = AppConfigRepository(backgroundScope, delayed)
        repository.setRingForCalls("app", false)
        started.await()
        repository.setQuietHours("app", QuietHoursOverride(QuietHoursOverrideMode.OFF))
        runCurrent()
        release.complete(Unit)
        runCurrent()

        val restored = AppConfigRepository(backgroundScope, state).configFor("app")
        assertEquals(QuietHoursOverrideMode.OFF, restored.quietHours.mode)
        assertEquals(false, restored.ringForCalls)
    }

    @Test fun invalidStoredWindowsAreIgnoredWithoutLosingValidAppOptions() = runTest {
        val valid = QuietHoursWindow()
        val config = PerAppConfig(mirrorOngoing = true, quietHours = QuietHoursOverride(
            QuietHoursOverrideMode.CUSTOM, listOf(valid, QuietHoursWindow(weekdays = setOf(8))),
        ))
        val state = InMemoryOperationalApplicationState(initialAndroidApps = listOf(
            AndroidAppEntity("app", true, net.extrawdw.notisync.protocol.ProtocolCodec.encodeToJson(config), null),
        ))
        val repository = AppConfigRepository(backgroundScope, state)
        assertEquals(config.copy(quietHours = config.quietHours.copy(windows = listOf(valid))),
            repository.configFor("app"))
    }

    @Test fun oldConfigsInheritGlobalAndQuietHoursPersistWithoutChangingOtherOptions() = runTest {
        val state = InMemoryOperationalApplicationState(initialAndroidApps = listOf(
            AndroidAppEntity("app", true, """{"mirrorOngoing":true,"ringForCalls":false}""", null),
            AndroidAppEntity("custom", true, """{"quietHours":{"mode":"CUSTOM","windows":[{}]}}""", null),
        ))
        val repository = AppConfigRepository(backgroundScope, state)
        val original = repository.configFor("app")
        assertEquals(QuietHoursOverride(), original.quietHours)
        val override = QuietHoursOverride(QuietHoursOverrideMode.CUSTOM,
            listOf(QuietHoursWindow(22 * 60, 7 * 60, setOf(5))), includeGlobal = true)
        repository.setQuietHours("app", override)
        runCurrent()
        val reopened = AppConfigRepository(backgroundScope, state)
        assertEquals(original.copy(quietHours = override), reopened.configFor("app"))
        assertEquals(QuietHoursOverride(QuietHoursOverrideMode.CUSTOM, listOf(QuietHoursWindow()), includeGlobal = false),
            reopened.configFor("custom").quietHours)
        assertEquals(QuietHoursOverride(), reopened.configFor("other-app").quietHours)
    }
}
