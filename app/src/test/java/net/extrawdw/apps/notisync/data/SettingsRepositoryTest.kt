package net.extrawdw.apps.notisync.data

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import net.extrawdw.apps.notisync.testsupport.InMemoryOperationalApplicationState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class SettingsRepositoryTest {

    @Test
    fun quietHoursDefaultsPersistAndAreSeededBeforeFlowCollection() = runBlocking {
        val scope = CoroutineScope(Dispatchers.Unconfined)
        val file = File.createTempFile("quiet-hours", ".preferences_pb").also { it.delete() }
        val ds = PreferenceDataStoreFactory.create(scope = scope) { file }
        val first = SettingsRepository(ds, scope, InMemoryOperationalApplicationState())
        assertEquals(emptyList<QuietHoursWindow>(), first.globalQuietHours.value)
        assertEquals(QuietHoursOverride(), first.ancsQuietHours.value)
        assertEquals(QuietDeliveryBehavior.SILENT, first.quietDeliveryBehavior.value)
        val windows = QuietHoursDirection.entries.map { QuietHoursWindow(22 * 60, 7 * 60, setOf(5), it) }
        val override = QuietHoursOverride(QuietHoursOverrideMode.CUSTOM, listOf(windows.first()))
        first.setGlobalQuietHours(windows)
        first.setAncsQuietHours(override)
        first.setQuietDeliveryBehavior(QuietDeliveryBehavior.SUPPRESS)
        // No dispatcher work is allowed before reading the recreated repository's initial values.
        val pausedScope = CoroutineScope(kotlinx.coroutines.test.StandardTestDispatcher())
        try {
            val reopened = SettingsRepository(ds, pausedScope, InMemoryOperationalApplicationState())
            assertEquals(windows, reopened.globalQuietHours.value)
            assertEquals(override, reopened.ancsQuietHours.value)
            assertEquals(QuietDeliveryBehavior.SUPPRESS, reopened.quietDeliveryBehavior.value)
        } finally {
            pausedScope.coroutineContext[kotlinx.coroutines.Job]?.cancel()
        }
    }

    @Test
    fun quietHoursDecodeRecoveryFiltersInvalidWindowsAndDefaultsMalformedValues() = runBlocking {
        val scope = CoroutineScope(Dispatchers.Unconfined)
        val file = File.createTempFile("quiet-hours-invalid", ".preferences_pb").also { it.delete() }
        val ds = PreferenceDataStoreFactory.create(scope = scope) { file }
        val valid = QuietHoursWindow()
        val windows = listOf(valid, QuietHoursWindow(240, 240))
        ds.edit {
            it[stringPreferencesKey("global_quiet_hours")] = net.extrawdw.notisync.protocol.ProtocolCodec.encodeToJson(windows)
            it[stringPreferencesKey("ancs_quiet_hours")] = net.extrawdw.notisync.protocol.ProtocolCodec.encodeToJson(
                QuietHoursOverride(QuietHoursOverrideMode.CUSTOM, windows))
            it[stringPreferencesKey("quiet_delivery_behavior")] = "\"UNKNOWN\""
        }
        val settings = SettingsRepository(ds, scope, InMemoryOperationalApplicationState())
        assertEquals(listOf(valid), settings.globalQuietHours.value)
        assertEquals(listOf(valid), settings.ancsQuietHours.value.windows)
        assertEquals(QuietHoursOverrideMode.CUSTOM, settings.ancsQuietHours.value.mode)
        assertEquals(QuietDeliveryBehavior.SILENT, settings.quietDeliveryBehavior.value)
        ds.edit {
            it[stringPreferencesKey("global_quiet_hours")] = "invalid-json"
            it[stringPreferencesKey("ancs_quiet_hours")] = "invalid-json"
        }
        val reopened = SettingsRepository(ds, scope, InMemoryOperationalApplicationState())
        assertEquals(emptyList<QuietHoursWindow>(), reopened.globalQuietHours.value)
        assertEquals(QuietHoursOverride(), reopened.ancsQuietHours.value)
    }

    @Test
    fun hotspotCommandWatermarksRejectReplaysAndSurviveRepositoryRecreation() = runBlocking {
        val scope = CoroutineScope(Dispatchers.Unconfined)
        val file = File.createTempFile("hotspot-replay", ".preferences_pb").also { it.delete() }
        val ds = PreferenceDataStoreFactory.create(scope = scope) { file }
        val first = SettingsRepository(ds, scope, InMemoryOperationalApplicationState())
        assertTrue(first.consumeHotspotCommand("peer", 200))
        assertFalse(first.consumeHotspotCommand("peer", 200))
        assertFalse(first.consumeHotspotCommand("peer", 199))
        val reopened = SettingsRepository(ds, scope, InMemoryOperationalApplicationState())
        assertFalse(reopened.consumeHotspotCommand("peer", 200))
        assertTrue(reopened.consumeHotspotCommand("peer", 201))
        assertTrue(reopened.consumeHotspotCommand("other-peer", 100))
    }

    private fun newRepository(
        initialBrokerUrl: String? = null,
        initialOnboardingCompleted: Boolean? = null,
        defaultDeviceName: String = "Pixel 9",
    ): SettingsRepository {
        val scope = CoroutineScope(Dispatchers.Unconfined)
        val file = File.createTempFile("settings-${System.nanoTime()}", ".preferences_pb")
            .also { it.delete() }
        val ds: DataStore<Preferences> = PreferenceDataStoreFactory.create(scope = scope) { file }
        if (initialBrokerUrl != null || initialOnboardingCompleted != null) runBlocking {
            ds.edit {
                initialBrokerUrl?.let { value -> it[stringPreferencesKey("broker_url")] = value }
                initialOnboardingCompleted?.let { value ->
                    it[booleanPreferencesKey("onboarding_completed")] = value
                }
            }
        }
        return SettingsRepository(ds, scope, InMemoryOperationalApplicationState(), defaultDeviceName)
    }

    @Test
    fun legacyProductionBroker_isAutomaticallyUpgradedToV2() = runBlocking {
        val settings = newRepository("wss://notisync-api.extrawdw.net")

        assertEquals(SettingsRepository.DEFAULT_BROKER, settings.brokerUrl.value)
        settings.setBrokerUrl("https://notisync-api.extrawdw.net/")
        assertEquals(SettingsRepository.DEFAULT_BROKER, settings.brokerUrl.value)
    }

    @Test
    fun customBroker_isNotChangedByDefaultMigration() = runBlocking {
        val settings = newRepository("https://broker.example.test")

        assertEquals("https://broker.example.test", settings.brokerUrl.value)
        settings.setBrokerUrl("https://notisync-api.extrawdw.net.evil.example")
        assertEquals("https://notisync-api.extrawdw.net.evil.example", settings.brokerUrl.value)
    }

    @Test
    fun unverifiedDeviceCleanup_usesAnIndependentOneTimeMarker() = runBlocking {
        val settings = newRepository("https://broker.example.test")

        assertTrue(settings.needsUnverifiedDeviceCleanupV1())
        settings.markUnverifiedDeviceCleanupV1Completed()
        assertFalse(settings.needsUnverifiedDeviceCleanupV1())

        settings.setBrokerUrl("https://notisync-api.extrawdw.net")
        assertFalse(settings.needsUnverifiedDeviceCleanupV1())
    }

    @Test
    fun callRingerEnabled_defaultsOff() = runBlocking {
        val settings = newRepository()

        assertEquals(false, settings.callRingerEnabled.value)
    }

    @Test
    fun onboardingCompletedIsSeededFromDiskAndUpdatesAfterWrite() = runBlocking {
        val completed = newRepository(initialOnboardingCompleted = true)
        val fresh = newRepository()

        assertTrue(completed.onboardingCompleted.value)
        assertFalse(fresh.onboardingCompleted.value)
        fresh.setOnboardingCompleted()
        assertTrue(fresh.onboardingCompleted.value)
    }

    @Test
    fun approvalPageAutoOpenSettings_defaultOffAndPersist() = runBlocking {
        val settings = newRepository()

        assertFalse(settings.autoOpenOpenPgpRequest.value)
        assertFalse(settings.autoOpenSshRequest.value)

        settings.setAutoOpenOpenPgpRequest(true)
        settings.setAutoOpenSshRequest(true)

        assertTrue(settings.autoOpenOpenPgpRequest.value)
        assertTrue(settings.autoOpenSshRequest.value)
    }

    @Test
    fun screenMirroring_isExplicitOptInAndHasPersistedColdRead() = runBlocking {
        val settings = newRepository()

        assertFalse(settings.screenMirroringEnabled.value)
        assertFalse(settings.screenMirroringEnabledNow())
        settings.setScreenMirroringEnabled(true)
        assertTrue(settings.screenMirroringEnabledNow())
    }

    @Test
    fun epochForFcmRoute_reusesEpochForSameRouteAndBumpsForNewRoute() = runBlocking {
        val settings = newRepository()

        assertEquals(1, settings.epochForFcmRoute("fid-a"))
        assertEquals(1, settings.epochForFcmRoute("fid-a"))
        assertEquals(2, settings.epochForFcmRoute("fid-b"))
        assertEquals(2, settings.epochForFcmRoute("fid-b"))
    }

    @Test
    fun selfProfileRevision_advancesOnlyWhenCompleteDeclarationChanges() = runBlocking {
        val settings = newRepository()

        assertEquals(100L, settings.ensureSelfProfileRevision("name|android|caps-v1", now = 100L))
        assertNull(settings.ensureSelfProfileRevision("name|android|caps-v1", now = 200L))
        assertEquals(200L, settings.ensureSelfProfileRevision("name|android|caps-v2", now = 200L))
        assertEquals(200L, settings.selfProfileUpdatedAt.value)
    }

    @Test
    fun resolveDefaultDeviceName_prefersNonBlankGlobalNameAndFallsBackToBuildModel() {
        assertEquals("Dingwen’s Pixel", resolveDefaultDeviceName("  Dingwen’s Pixel  ", buildModel = "Pixel 9"))
        assertEquals("Pixel 9", resolveDefaultDeviceName(null, buildModel = " Pixel 9 "))
        assertEquals("Pixel 9", resolveDefaultDeviceName("   ", buildModel = "Pixel 9"))
    }

    @Test
    fun deviceName_usesDefaultUntilExplicitlySavedAndPersistsAcrossReopen() = runBlocking {
        val scope = CoroutineScope(Dispatchers.Unconfined)
        val file = File.createTempFile("device-name-${System.nanoTime()}", ".preferences_pb")
            .also { it.delete() }
        val ds = PreferenceDataStoreFactory.create(scope = scope) { file }
        val first = SettingsRepository(
            ds,
            scope,
            InMemoryOperationalApplicationState(),
            defaultDeviceName = "Default Name",
        )
        assertEquals("Default Name", first.deviceName.value)

        first.setDeviceName("Custom Phone")
        assertEquals("Custom Phone", first.deviceName.value)

        val reopened = SettingsRepository(
            ds,
            scope,
            InMemoryOperationalApplicationState(),
            defaultDeviceName = "Changed System Name",
        )
        assertEquals("Custom Phone", reopened.deviceName.value)
    }
}
