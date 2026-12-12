package net.extrawdw.apps.notisync.data

import android.content.Context
import android.provider.Settings
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.flow.first
import net.extrawdw.apps.notisync.data.storage.operational.OperationalApplicationState
import net.extrawdw.notisync.peer.transport.DeliveryMode
import net.extrawdw.notisync.protocol.ProtocolCodec
import net.extrawdw.apps.notisync.navigation.MenuConfiguration
import java.net.URI

/** Global app + transport configuration in DataStore, with application runtime state in Operational Room. */
class SettingsRepository internal constructor(
    private val store: DataStore<Preferences>,
    private val scope: CoroutineScope,
    private val operationalState: OperationalApplicationState,
    private val defaultDeviceName: String = android.os.Build.MODEL.orEmpty(),
) {
    private val brokerUrlKey = stringPreferencesKey("broker_url")
    private val deviceNameKey = stringPreferencesKey("device_name")
    private val deviceNameUpdatedKey = longPreferencesKey("device_name_updated_at")
    private val selfProfileFingerprintKey = stringPreferencesKey("self_profile_fingerprint")
    private val selfProfileUpdatedKey = longPreferencesKey("self_profile_updated_at")
    private val batchLowKey = booleanPreferencesKey("batch_low_priority")
    private val advancedKey = booleanPreferencesKey("advanced_diagnostics")
    private val analyticsEnabledKey = booleanPreferencesKey("analytics_enabled")
    private val groupKey = stringPreferencesKey("group_id")
    private val epochKey = intPreferencesKey("route_epoch")
    private val fcmRouteRefKey = stringPreferencesKey("fcm_route_ref")
    private val selfEpochActivatedKey = longPreferencesKey("self_epoch_activated_at")
    private val iosBridgeKey = booleanPreferencesKey("ancs_bridge_enabled")
    private val iosLocalKey = booleanPreferencesKey("ancs_local_display")
    private val iosMeshKey = booleanPreferencesKey("ancs_mesh_mirror")
    private val iosMediaKey = booleanPreferencesKey("ancs_media_mirror")
    private val onboardingDoneKey = booleanPreferencesKey("onboarding_completed")
    private val menuConfigurationKey = stringPreferencesKey("menu_configuration")
    private val callRingerKey = booleanPreferencesKey("call_ringer_enabled")
    private val autoOpenOpenPgpRequestKey = booleanPreferencesKey("auto_open_openpgp_request")
    private val autoOpenSshRequestKey = booleanPreferencesKey("auto_open_ssh_request")
    private val shareIphoneAppChannelsKey = booleanPreferencesKey("share_iphone_app_channels")
    private val globalQuietHoursKey = stringPreferencesKey("global_quiet_hours")
    private val ancsQuietHoursKey = stringPreferencesKey("ancs_quiet_hours")
    private val quietDeliveryBehaviorKey = stringPreferencesKey("quiet_delivery_behavior")
    private val lockScreenPublicIdentityKey = booleanPreferencesKey("lock_screen_public_identity")
    private val unverifiedDeviceCleanupV1CompletedKey =
        booleanPreferencesKey("unverified_device_cleanup_v1_completed")

    private val initialBrokerUrl: String = runBlocking {
        val stored = store.data.first()[brokerUrlKey]
        val upgraded = upgradeLegacyDefaultBrokerUrl(stored ?: DEFAULT_BROKER)
        if (stored != null && upgraded != stored) {
            store.edit { it[brokerUrlKey] = upgraded }
        }
        upgraded
    }
    private val initialPreferences: Preferences = runBlocking { store.data.first() }

    private fun readMenuConfiguration(preferences: Preferences): MenuConfiguration =
        preferences[menuConfigurationKey]?.let { value ->
            runCatching { ProtocolCodec.decodeFromJson<MenuConfiguration>(value) }.getOrNull()
        }?.normalized() ?: MenuConfiguration()

    val menuConfiguration: StateFlow<MenuConfiguration> = store.data.map(::readMenuConfiguration)
        .stateInEager(scope, readMenuConfiguration(initialPreferences))

    suspend fun setMenuConfiguration(configuration: MenuConfiguration) = store.edit {
        it[menuConfigurationKey] = ProtocolCodec.encodeToJson(configuration.normalized())
    }

    val brokerUrl: StateFlow<String> =
        store.data.map { upgradeLegacyDefaultBrokerUrl(it[brokerUrlKey] ?: DEFAULT_BROKER) }
            .stateInEager(scope, initialBrokerUrl)
    val deviceName: StateFlow<String> =
        store.data.map { it[deviceNameKey] ?: defaultDeviceName }
            .stateInEager(scope, initialPreferences[deviceNameKey] ?: defaultDeviceName)

    /** Source-clock stamp of the last device-name change; 0 until the user first renames. Stamped into
     *  outgoing [ProfileUpdate]s so peers can apply last-writer-wins. */
    val deviceNameUpdatedAt: StateFlow<Long> =
        store.data.map { it[deviceNameUpdatedKey] ?: 0L }.stateInEager(scope, 0L)
    private val _selfProfileUpdatedAt = MutableStateFlow(
        runBlocking {
            store.data.first().let { it[selfProfileUpdatedKey] ?: it[deviceNameUpdatedKey] ?: 0L }
        }
    )
    /** Revision of the complete advertised profile (name, platform, and capabilities). */
    val selfProfileUpdatedAt: StateFlow<Long> = _selfProfileUpdatedAt
    val batchLowPriority: StateFlow<Boolean> =
        store.data.map { it[batchLowKey] ?: false }.stateInEager(scope, false)
    val advancedDiagnostics: StateFlow<Boolean> =
        store.data.map { it[advancedKey] ?: false }.stateInEager(scope, false)

    /** Opt-out analytics master switch covering Firebase Crashlytics + Performance collection. Default on
     *  (opt-out): both SDKs auto-collect unless disabled, so turning this off stops telemetry. Applied by
     *  the AppGraph collector wiring it into the Firebase SDKs. */
    val analyticsEnabled: StateFlow<Boolean> =
        store.data.map { it[analyticsEnabledKey] ?: true }.stateInEager(scope, true)

    /** The PERSISTED analytics switch, read directly from DataStore — use this (not [analyticsEnabled].value,
     *  which is still the `true` default during early startup) when applying the opt-out to the SDKs on
     *  process start, so an opted-out user isn't briefly re-enabled. */
    suspend fun analyticsEnabledNow(): Boolean = store.data.first()[analyticsEnabledKey] ?: true

    /** iOS bridge master switch: whether to advertise + connect to a paired iPhone. Default off (opt-in). */
    val iosBridgeEnabled: StateFlow<Boolean> =
        store.data.map { it[iosBridgeKey] ?: false }.stateInEager(scope, false)

    /** Show captured iPhone notifications on THIS phone (like a smartwatch). Default on once bridging. */
    val iosLocalDisplay: StateFlow<Boolean> =
        store.data.map { it[iosLocalKey] ?: true }.stateInEager(scope, true)

    /** Mirror captured iPhone notifications to the user's other mesh devices. Default on once bridging. */
    val iosMeshMirror: StateFlow<Boolean> =
        store.data.map { it[iosMeshKey] ?: true }.stateInEager(scope, true)

    /** Mirror the iPhone's now-playing media (AMS) as a media-controls card — here and, when
     *  [iosMeshMirror] is on, on the user's other Android devices. Default on once bridging. */
    val iosMediaMirror: StateFlow<Boolean> =
        store.data.map { it[iosMediaKey] ?: true }.stateInEager(scope, true)

    /** Master switch for the incoming-call ringer ([net.extrawdw.apps.notisync.notification.mirror.CallRinger]).
     *  Default off. When off, NO mirrored call rings on this device, regardless of the per-app
     *  [PerAppConfig.ringForCalls] toggle — calls still mirror and pop up, just silently. */
    val callRingerEnabled: StateFlow<Boolean> =
        store.data.map { it[callRingerKey] ?: false }.stateInEager(scope, false)

    suspend fun setCallRingerEnabled(on: Boolean) = store.edit { it[callRingerKey] = on }

    /** Open the OpenPGP signing request page from a newly posted request notification. Default off. */
    val autoOpenOpenPgpRequest: StateFlow<Boolean> =
        store.data.map { it[autoOpenOpenPgpRequestKey] ?: false }
            .stateInEager(scope, initialPreferences[autoOpenOpenPgpRequestKey] ?: false)

    suspend fun setAutoOpenOpenPgpRequest(on: Boolean) =
        store.edit { it[autoOpenOpenPgpRequestKey] = on }

    /** Open the SSH request page from a newly posted request notification. Default off. */
    val autoOpenSshRequest: StateFlow<Boolean> =
        store.data.map { it[autoOpenSshRequestKey] ?: false }
            .stateInEager(scope, initialPreferences[autoOpenSshRequestKey] ?: false)

    suspend fun setAutoOpenSshRequest(on: Boolean) =
        store.edit { it[autoOpenSshRequestKey] = on }

    val shareIphoneAppChannels: StateFlow<Boolean> =
        store.data.map { it[shareIphoneAppChannelsKey] ?: false }
            .stateInEager(scope, initialPreferences[shareIphoneAppChannelsKey] ?: false)

    suspend fun setShareIphoneAppChannels(on: Boolean) =
        store.edit { it[shareIphoneAppChannelsKey] = on }

    private fun readGlobalQuietHours(preferences: Preferences): List<QuietHoursWindow> =
        preferences[globalQuietHoursKey]?.let { value ->
            runCatching { ProtocolCodec.decodeFromJson<List<QuietHoursWindow>>(value) }.getOrNull()
        }.orEmpty().filter { it.isValid() }

    private fun readAncsQuietHours(preferences: Preferences): QuietHoursOverride =
        preferences[ancsQuietHoursKey]?.let { value ->
            runCatching { ProtocolCodec.decodeFromJson<QuietHoursOverride>(value) }.getOrNull()
        }?.let { it.copy(windows = it.windows.filter { window -> window.isValid() }) }
            ?: QuietHoursOverride()

    private fun readQuietDeliveryBehavior(preferences: Preferences): QuietDeliveryBehavior =
        preferences[quietDeliveryBehaviorKey]?.let { value ->
            runCatching { ProtocolCodec.decodeFromJson<QuietDeliveryBehavior>(value) }.getOrNull()
        } ?: QuietDeliveryBehavior.SILENT

    val globalQuietHours: StateFlow<List<QuietHoursWindow>> = store.data.map(::readGlobalQuietHours)
        .stateInEager(scope, readGlobalQuietHours(initialPreferences))

    suspend fun setGlobalQuietHours(windows: List<QuietHoursWindow>) = store.edit {
        it[globalQuietHoursKey] = ProtocolCodec.encodeToJson(windows)
    }

    val ancsQuietHours: StateFlow<QuietHoursOverride> = store.data.map(::readAncsQuietHours)
        .stateInEager(scope, readAncsQuietHours(initialPreferences))

    suspend fun setAncsQuietHours(override: QuietHoursOverride) = store.edit {
        it[ancsQuietHoursKey] = ProtocolCodec.encodeToJson(override)
    }

    val quietDeliveryBehavior: StateFlow<QuietDeliveryBehavior> = store.data.map(::readQuietDeliveryBehavior)
        .stateInEager(scope, readQuietDeliveryBehavior(initialPreferences))

    suspend fun setQuietDeliveryBehavior(behavior: QuietDeliveryBehavior) = store.edit {
        it[quietDeliveryBehaviorKey] = ProtocolCodec.encodeToJson(behavior)
    }

    /** Show source app identity (app name + icon) in the lock-screen public version of mirrored
     *  notifications while keeping mirrored content private. Default on; users can disable it in Settings. */
    val lockScreenPublicIdentity: StateFlow<Boolean> =
        store.data.map { it[lockScreenPublicIdentityKey] ?: true }.stateInEager(scope, true)

    suspend fun setLockScreenPublicIdentity(on: Boolean) =
        store.edit { it[lockScreenPublicIdentityKey] = on }

    /** Master opt-in for accepting screen-control requests from individually authorized own devices. */
    val screenMirroringEnabled: StateFlow<Boolean> = operationalState.screenMirroringEnabled

    /** Direct persisted read for cold FCM/foreground-service starts; avoids relying on a not-yet-loaded flow. */
    suspend fun screenMirroringEnabledNow(): Boolean = operationalState.screenMirroringEnabled.value

    suspend fun setScreenMirroringEnabled(on: Boolean) = operationalState.setScreenMirroringEnabled(on)

    /** Non-secret replay watermark, committed before an external hotspot state change. */
    internal suspend fun consumeHotspotCommand(peerId: String, issuedAt: Long): Boolean {
        val key = longPreferencesKey("hotspot_command_issued_at_$peerId")
        var accepted = false
        store.edit { preferences ->
            if (issuedAt > (preferences[key] ?: 0L)) {
                preferences[key] = issuedAt
                accepted = true
            }
        }
        return accepted
    }

    /** The PERSISTED switch, read directly from DataStore — use this (not [iosBridgeEnabled].value, which is
     *  still the default during early startup) when deciding whether to resume the bridge on a process start. */
    suspend fun iosBridgeEnabledNow(): Boolean = store.data.first()[iosBridgeKey] ?: false

    suspend fun setIosBridgeEnabled(on: Boolean) = store.edit { it[iosBridgeKey] = on }
    suspend fun setIosLocalDisplay(on: Boolean) = store.edit { it[iosLocalKey] = on }
    suspend fun setIosMeshMirror(on: Boolean) = store.edit { it[iosMeshKey] = on }
    suspend fun setIosMediaMirror(on: Boolean) = store.edit { it[iosMediaKey] = on }

    /** Whether first-launch onboarding was finished (every step completed or skipped). Seeded from the
     *  persisted snapshot loaded during graph construction so the first READY frame is authoritative. */
    val onboardingCompleted: StateFlow<Boolean> =
        store.data.map { it[onboardingDoneKey] ?: false }
            .stateInEager(scope, initialPreferences[onboardingDoneKey] ?: false)

    suspend fun setOnboardingCompleted() = store.edit { it[onboardingDoneKey] = true }

    suspend fun setBrokerUrl(url: String) = store.edit {
        it[brokerUrlKey] = upgradeLegacyDefaultBrokerUrl(url)
    }

    /** Independent, versioned upgrade marker. Broker URL changes never arm or reset this cleanup. */
    fun needsUnverifiedDeviceCleanupV1(): Boolean = runBlocking {
        store.data.first()[unverifiedDeviceCleanupV1CompletedKey] != true
    }

    /** Written only after the signed trust-store cleanup has durably completed. */
    fun markUnverifiedDeviceCleanupV1Completed() = runBlocking {
        store.edit { it[unverifiedDeviceCleanupV1CompletedKey] = true }
    }

    suspend fun setDeviceName(name: String) = store.edit {
        it[deviceNameKey] = name
        it[deviceNameUpdatedKey] = System.currentTimeMillis()
    }

    /**
     * Persist the complete self-profile fingerprint and monotonically advance its LWW revision when any
     * advertised field changes. Returns the new revision when callers must broadcast, or null when current.
     */
    suspend fun ensureSelfProfileRevision(fingerprint: String, now: Long = System.currentTimeMillis()): Long? {
        var changedAt: Long? = null
        store.edit { prefs ->
            if (prefs[selfProfileFingerprintKey] != fingerprint || prefs[selfProfileUpdatedKey] == null) {
                val previous = prefs[selfProfileUpdatedKey] ?: prefs[deviceNameUpdatedKey] ?: 0L
                val revision = maxOf(now, previous + 1L)
                prefs[selfProfileFingerprintKey] = fingerprint
                prefs[selfProfileUpdatedKey] = revision
                changedAt = revision
            }
        }
        changedAt?.let { _selfProfileUpdatedAt.value = it }
        return changedAt
    }

    suspend fun setBatchLowPriority(on: Boolean) = store.edit { it[batchLowKey] = on }
    suspend fun setAdvancedDiagnostics(on: Boolean) = store.edit { it[advancedKey] = on }
    suspend fun setAnalyticsEnabled(on: Boolean) = store.edit { it[analyticsEnabledKey] = on }

    suspend fun groupId(): String? = store.data.first()[groupKey]
    suspend fun setGroupId(id: String) = store.edit { it[groupKey] = id }
    suspend fun epochForFcmRoute(routeRef: String): Int {
        var epoch = 1
        store.edit { prefs ->
            if (prefs[fcmRouteRefKey] == routeRef) {
                epoch = prefs[epochKey] ?: 1
            } else {
                epoch = (prefs[epochKey] ?: 0) + 1
                prefs[epochKey] = epoch
                prefs[fcmRouteRefKey] = routeRef
            }
        }
        return epoch
    }

    /** Wall-clock at which the current operational epoch became active (epoch 1 = first run with rotation
     *  enabled). EpochMaintenanceWorker compares `now −` this against the rotation interval to decide when to
     *  mint the next epoch; [setSelfEpochActivatedAt] restamps it on each activation. A local hygiene timer
     *  only — deliberately NOT in the signed TrustStore, since a wrong value can at worst rotate early/late,
     *  never forge an epoch (every key-epoch is still identity-signed and floor-checked). */
    suspend fun selfEpochActivatedAt(): Long = store.data.first()[selfEpochActivatedKey] ?: 0L
    suspend fun setSelfEpochActivatedAt(at: Long) = store.edit { it[selfEpochActivatedKey] = at }

    /** Seed the epoch-age clock on first run with rotation enabled WITHOUT resetting an existing stamp, so the
     *  first scheduled rotation fires one interval from now rather than immediately. */
    suspend fun seedSelfEpochActivatedAt(at: Long) = store.edit {
        if (it[selfEpochActivatedKey] == null) it[selfEpochActivatedKey] = at
    }

    /** High-water mark of post times we've mirrored — used to gate the listener backfill after a restart. */
    suspend fun lastSeenPostTime(): Long = operationalState.lastSeenPostTime()

    fun updateLastSeenPostTime(timeMillis: Long) {
        scope.launch {
            operationalState.advanceLastSeenPostTime(timeMillis)
        }
    }

    private fun <T> kotlinx.coroutines.flow.Flow<T>.stateInEager(
        scope: CoroutineScope,
        initial: T
    ): StateFlow<T> =
        stateIn(scope, SharingStarted.Eagerly, initial)

    companion object {
        // Production broker (via Cloudflare). For a local server from the emulator, override in
        // Settings with http://10.0.2.2:8080. BrokerClient derives ws/wss for live delivery.
        const val DEFAULT_BROKER = net.extrawdw.notisync.protocol.BrokerPairing.DEFAULT_BROKER
    }
}

/** Upgrade only NotiSync's former production default; test, local, and user-provided brokers are untouched. */
internal fun upgradeLegacyDefaultBrokerUrl(value: String): String {
    val uri = runCatching { URI(value.trim()) }.getOrNull() ?: return value
    val isFormerDefault = uri.scheme?.lowercase() in setOf("http", "https", "ws", "wss") &&
        uri.host.equals("notisync-api.extrawdw.net", ignoreCase = true) &&
        uri.port == -1 && uri.userInfo == null && uri.query == null && uri.fragment == null &&
        (uri.path.isNullOrEmpty() || uri.path == "/")
    return if (isFormerDefault) SettingsRepository.DEFAULT_BROKER else value
}

/**
 * Per-app mirroring is opt-in: an allowlist of enabled packages (nothing is mirrored by default).
 * Also tracks which apps have posted notifications (in-memory) so the picker can surface and sort
 * by recently-active apps.
 */
class AppSelectionRepository internal constructor(
    private val scope: CoroutineScope,
    private val operationalState: OperationalApplicationState,
) {
    private val enabledWriteMutex = Mutex()
    private val _enabled = MutableStateFlow(load())
    val enabled: StateFlow<Set<String>> = _enabled

    private val _lastSeen = MutableStateFlow<Map<String, Long>>(emptyMap())
    val lastSeen: StateFlow<Map<String, Long>> = _lastSeen

    private fun load(): Set<String> = runBlocking {
        operationalState.androidApps().asSequence().filter { it.enabled }.map { it.packageName }.toSet()
    }

    fun isEnabled(packageName: String): Boolean = packageName in _enabled.value

    fun setEnabled(packageName: String, enabled: Boolean) {
        _enabled.update { if (enabled) it + packageName else it - packageName }
        persistEnabled(setOf(packageName))
    }

    /** Bulk-set mirroring for [packageNames] in one transaction (backs "turn on/off all"). */
    fun setEnabled(packageNames: Collection<String>, enabled: Boolean) {
        if (packageNames.isEmpty()) return
        _enabled.update { if (enabled) it + packageNames else it - packageNames }
        persistEnabled(packageNames.toSet())
    }

    /** Record that [packageName] just posted a notification (drives recency sorting in the picker). */
    fun recordSeen(packageName: String, timeMillis: Long) {
        if (timeMillis > (_lastSeen.value[packageName] ?: 0L)) {
            _lastSeen.value = _lastSeen.value + (packageName to timeMillis)
        }
    }

    private fun persistEnabled(packageNames: Set<String>) {
        scope.launch {
            enabledWriteMutex.withLock {
                // Read the latest selection inside the write lock so queued toggles cannot persist stale values.
                val selection = _enabled.value
                if (packageNames.size == 1) {
                    val packageName = packageNames.single()
                    operationalState.setAndroidAppEnabled(packageName, packageName in selection)
                } else {
                    operationalState.setAndroidAppsEnabled(packageNames.associateWith { it in selection })
                }
            }
        }
    }
}

/**
 * Per-app mirroring configuration beyond the on/off allowlist ([AppSelectionRepository]): whether to mirror an
 * app's ongoing (media/transport/foreground-service) notifications, how frequently their updates may be
 * re-sent, and which of the app's notification channels / channel groups the user disabled. Operational Room
 * stores the two known-good JSON aggregates per package after cutover.
 *
 * All source-side and locally owned — distinct from [NotificationFilterStore], which holds INBOUND suppression
 * requests received from peers. Operational Room keeps one row per package after cutover. Reads are
 * capture-hot-path safe ([configFor]/[isChannelSuppressed], and
 * [recordSeenChannel] on every post); writes are fire-and-forget like [AppSelectionRepository].
 */
class AppConfigRepository internal constructor(
    private val scope: CoroutineScope,
    private val operationalState: OperationalApplicationState,
) {
    // Read each snapshot inside the lock so a delayed coroutine cannot overwrite a newer edit.
    private val writeMutex = Mutex()
    private val _configs = MutableStateFlow(loadConfigs())
    /** pkg -> the user's per-app config; an absent pkg means all-defaults ([PerAppConfig]). */
    val configs: StateFlow<Map<String, PerAppConfig>> = _configs

    private val _seenChannels = MutableStateFlow(loadSeen())
    /** pkg -> channels observed from its captures (for the config sheet's channel list). */
    val seenChannels: StateFlow<Map<String, List<SeenChannel>>> = _seenChannels

    private fun loadConfigs(): Map<String, PerAppConfig> = runBlocking {
        operationalState.androidApps().mapNotNull { row ->
            row.configJson?.let { json ->
                runCatching { ProtocolCodec.decodeFromJson<PerAppConfig>(json) }.getOrNull()?.let { config ->
                    row.packageName to config.copy(
                        quietHours = config.quietHours.copy(
                            windows = config.quietHours.windows.filter { it.isValid() },
                        ),
                    )
                }
            }
        }.toMap()
    }

    private fun loadSeen(): Map<String, List<SeenChannel>> = runBlocking {
        operationalState.androidApps().mapNotNull { row ->
            row.seenChannelsJson?.let { json ->
                runCatching {
                    row.packageName to ProtocolCodec.decodeFromJson<List<SeenChannel>>(json)
                }.getOrNull()
            }
        }.toMap()
    }

    /** The stored config for [packageName], or all-defaults when none is set. */
    fun configFor(packageName: String): PerAppConfig = _configs.value[packageName] ?: PerAppConfig()

    /** Channels observed from [packageName]'s captures, for the config sheet. */
    fun seenChannelsFor(packageName: String): List<SeenChannel> = _seenChannels.value[packageName].orEmpty()

    fun setMirrorOngoing(packageName: String, enabled: Boolean) =
        mutate(packageName) { it.copy(mirrorOngoing = enabled) }

    fun setUpdateIntervalSec(packageName: String, seconds: Int) =
        mutate(packageName) { it.copy(updateIntervalSec = seconds) }

    /** Whether this app's non-media ongoing notifications are also mirrored to iOS devices (default off). */
    fun setMirrorOngoingToIos(packageName: String, enabled: Boolean) =
        mutate(packageName) { it.copy(mirrorOngoingToIos = enabled) }

    /** Whether this app's media playback notifications are also mirrored to iOS devices (default off). */
    fun setMirrorMediaPlaybackToIos(packageName: String, enabled: Boolean) =
        mutate(packageName) { it.copy(mirrorMediaPlaybackToIos = enabled) }

    /** Receiver-side: whether this app's mirrored incoming calls ring + vibrate on this device. */
    fun setRingForCalls(packageName: String, enabled: Boolean) =
        mutate(packageName) { it.copy(ringForCalls = enabled) }

    fun setQuietHours(packageName: String, override: QuietHoursOverride) =
        mutate(packageName) { it.copy(quietHours = override) }

    fun setChannelEnabled(packageName: String, channelId: String, enabled: Boolean) =
        mutate(packageName) {
            it.copy(
                disabledChannelIds =
                    if (enabled) it.disabledChannelIds - channelId else it.disabledChannelIds + channelId,
            )
        }

    fun setGroupEnabled(packageName: String, groupId: String, enabled: Boolean) =
        mutate(packageName) {
            it.copy(
                disabledGroupIds =
                    if (enabled) it.disabledGroupIds - groupId else it.disabledGroupIds + groupId,
            )
        }

    private fun mutate(packageName: String, transform: (PerAppConfig) -> PerAppConfig) {
        _configs.update { it + (packageName to transform(it[packageName] ?: PerAppConfig())) }
        persistConfig(packageName)
    }

    /**
     * True when [channelId] or its [groupId] is disabled for [packageName] — the source-side capture gate.
     * Default all-ON: an app with no config (or an unknown channel) is never suppressed.
     */
    fun isChannelSuppressed(packageName: String, channelId: String?, groupId: String?): Boolean {
        val cfg = _configs.value[packageName] ?: return false
        if (groupId != null && groupId in cfg.disabledGroupIds) return true
        if (channelId != null && channelId in cfg.disabledChannelIds) return true
        return false
    }

    /**
     * Record a channel observed from [packageName]'s captures so the config sheet can list it. No-op without a
     * [channelId] (iOS/ANCS captures, or an unavailable Ranking). Persists only when the channel is new or its
     * name/group changed, so the capture hot path pays a write once per channel, not per post.
     */
    fun recordSeenChannel(
        packageName: String,
        channelId: String?,
        channelName: String?,
        groupId: String?,
        groupName: String?,
    ) {
        val id = channelId?.takeIf { it.isNotBlank() } ?: return
        val entry = SeenChannel(id, channelName, groupId, groupName)
        if (_seenChannels.value[packageName]?.firstOrNull { it.channelId == id } == entry) return
        _seenChannels.update { map ->
            val current = map[packageName].orEmpty()
            if (current.firstOrNull { it.channelId == id } == entry) map
            else map + (packageName to (current.filterNot { it.channelId == id } + entry))
        }
        persistSeenChannels(packageName)
    }

    /** Forget a seen channel from the config sheet's list ONLY — it reappears on the next capture in it. */
    fun removeSeenChannel(packageName: String, channelId: String) {
        if (_seenChannels.value[packageName]?.any { it.channelId == channelId } != true) return
        _seenChannels.update { map ->
            val current = map[packageName] ?: return@update map
            map + (packageName to current.filterNot { it.channelId == channelId })
        }
        persistSeenChannels(packageName)
    }

    private fun persistConfig(packageName: String) {
        scope.launch {
            writeMutex.withLock {
                val config = checkNotNull(_configs.value[packageName])
                operationalState.setAndroidAppConfig(packageName, ProtocolCodec.encodeToJson(config))
            }
        }
    }

    private fun persistSeenChannels(packageName: String) {
        scope.launch {
            writeMutex.withLock {
                val channels = _seenChannels.value[packageName].orEmpty()
                operationalState.setAndroidSeenChannels(packageName, ProtocolCodec.encodeToJson(channels))
            }
        }
    }
}

/** Recent, privacy-safe activity for the Activity screen (in-memory, bounded). */
class ActivityLog {
    private val _events = MutableStateFlow<List<ActivityEvent>>(emptyList())
    val events: StateFlow<List<ActivityEvent>> = _events

    fun add(
        kind: ActivityEvent.Kind,
        title: String,
        detail: String,
        now: Long,
        deliveryMode: DeliveryMode? = null,
    ) {
        _events.update { events ->
            (listOf(
                ActivityEvent(
                    kind,
                    title,
                    detail,
                    now,
                    deliveryMode
                )
            ) + events).take(MAX)
        }
    }

    companion object {
        private const val MAX = 100
    }
}

internal fun defaultDeviceName(context: Context): String = resolveDefaultDeviceName(
    globalDeviceName = runCatching {
        Settings.Global.getString(context.contentResolver, Settings.Global.DEVICE_NAME)
    }.getOrNull(),
)

internal fun resolveDefaultDeviceName(
    globalDeviceName: String?,
    buildModel: String = android.os.Build.MODEL.orEmpty(),
): String = globalDeviceName?.trim()?.takeIf { it.isNotEmpty() } ?: buildModel.trim()
