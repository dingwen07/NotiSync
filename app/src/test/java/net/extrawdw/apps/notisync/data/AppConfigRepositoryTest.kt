package net.extrawdw.apps.notisync.data

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import net.extrawdw.apps.notisync.data.storage.operational.AndroidAppEntity
import net.extrawdw.apps.notisync.testsupport.InMemoryOperationalApplicationState
import org.junit.Assert.assertEquals
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class AppConfigRepositoryTest {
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
        ))
        val repository = AppConfigRepository(backgroundScope, state)
        val original = repository.configFor("app")
        assertEquals(QuietHoursOverride(), original.quietHours)
        val override = QuietHoursOverride(QuietHoursOverrideMode.CUSTOM,
            listOf(QuietHoursWindow(22 * 60, 7 * 60, setOf(5))))
        repository.setQuietHours("app", override)
        runCurrent()
        val reopened = AppConfigRepository(backgroundScope, state)
        assertEquals(original.copy(quietHours = override), reopened.configFor("app"))
        assertEquals(QuietHoursOverride(), reopened.configFor("other-app").quietHours)
    }
}
