package net.extrawdw.apps.notisync.ui

import android.Manifest
import android.app.NotificationManager
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.provider.Settings
import android.util.Log
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.core.net.toUri
import androidx.core.content.ContextCompat
import androidx.annotation.StringRes
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import net.extrawdw.apps.notisync.R
import net.extrawdw.apps.notisync.screen.ScreenMirrorProbeBits
import net.extrawdw.apps.notisync.screen.ShizukuScreenStatus
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import net.extrawdw.apps.notisync.ui.icons.material.outlined.chevron_right as ChevronRightIcon

@Composable
fun SettingsScreen(onOpenAbout: () -> Unit) {
    val graph = rememberGraph()
    var showDesktopApplications by rememberSaveable { mutableStateOf(false) }
    if (showDesktopApplications) {
        DesktopApplicationRegistryScreen(onDismiss = { showDesktopApplications = false })
    }
    val scope = rememberCoroutineScope()
    val globalQuietHours by graph.settings.globalQuietHours.collectAsStateWithLifecycle()
    val quietDeliveryBehavior by graph.settings.quietDeliveryBehavior.collectAsStateWithLifecycle()
    var showQuietHours by rememberSaveable { mutableStateOf(false) }
    if (showQuietHours) QuietHoursGlobalDialog(
        windows = globalQuietHours,
        onSave = { scope.launch { graph.settings.setGlobalQuietHours(it) } },
        onDismiss = { showQuietHours = false },
    )
    val brokerUrl by graph.settings.brokerUrl.collectAsStateWithLifecycle()
    val deviceName by graph.settings.deviceName.collectAsStateWithLifecycle()
    val batchLow by graph.settings.batchLowPriority.collectAsStateWithLifecycle()
    val advanced by graph.settings.advancedDiagnostics.collectAsStateWithLifecycle()
    val analytics by graph.settings.analyticsEnabled.collectAsStateWithLifecycle()
    val callRinger by graph.settings.callRingerEnabled.collectAsStateWithLifecycle()
    val autoOpenOpenPgpRequest by graph.settings.autoOpenOpenPgpRequest.collectAsStateWithLifecycle()
    val autoOpenSshRequest by graph.settings.autoOpenSshRequest.collectAsStateWithLifecycle()
    val shareIphoneAppChannels by graph.settings.shareIphoneAppChannels.collectAsStateWithLifecycle()
    val lockScreenPublicIdentity by graph.settings.lockScreenPublicIdentity.collectAsStateWithLifecycle()
    val screenMirroringEnabled by graph.settings.screenMirroringEnabled.collectAsStateWithLifecycle()
    val shizukuStatus by graph.screenMirrorShizuku.status.collectAsStateWithLifecycle()
    val screenCodecBits by graph.screenMirrorShizuku.availableCodecBits.collectAsStateWithLifecycle()
    val screenProbeBits by graph.screenMirrorShizuku.probeBits.collectAsStateWithLifecycle()

    // The full-screen-intent special access gates the mirrored incoming-call screen; the user (or Play) can
    // revoke it silently. Re-read on every resume so returning from the system settings screen refreshes it.
    val context = LocalContext.current
    var screenEnableRequested by rememberSaveable { mutableStateOf(false) }
    val screenPermissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions(),
    ) {
        // LAN and Wi-Fi Aware are independent best-effort transports. Denying either network
        // permission must not turn the sticky source capability back off; failure is reported when
        // a session actually has no usable path. Notifications remain required for visible control.
        val notificationsGranted = ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.POST_NOTIFICATIONS,
        ) == PackageManager.PERMISSION_GRANTED
        if (notificationsGranted) {
            screenEnableRequested = true
            graph.screenMirrorShizuku.requestPermission()
        } else {
            screenEnableRequested = false
        }
    }
    LaunchedEffect(screenEnableRequested, shizukuStatus, screenCodecBits, screenProbeBits) {
        if (screenEnableRequested && shizukuStatus == ShizukuScreenStatus.READY) {
            if (screenSetupReady(shizukuStatus, screenCodecBits, screenProbeBits)) {
                graph.settings.setScreenMirroringEnabled(true)
            }
            screenEnableRequested = false
        }
    }
    var fullScreenAllowed by remember { mutableStateOf(true) }
    LifecycleResumeEffect(Unit) {
        fullScreenAllowed = runCatching {
            context.getSystemService(NotificationManager::class.java)?.canUseFullScreenIntent() == true
        }.getOrDefault(true)
        graph.screenMirrorShizuku.refresh()
        onPauseOrDispose { }
    }

    // Diagnostics probe, hoisted to screen scope so it loads once when the Settings tab is opened (and
    // on manual refresh) — not on every list-scroll recomposition of the card item, and never on a timer.
    var probe by remember { mutableStateOf<ServerProbe>(ServerProbe.Idle) }
    var probeKey by remember { mutableIntStateOf(0) }
    var benchmark by remember { mutableStateOf<BenchmarkState>(BenchmarkState.Idle) }
    var oversizedTest by remember { mutableStateOf<OversizedTestState>(OversizedTestState.Idle) }
    var rotateNow by remember { mutableStateOf<RotateNowState>(RotateNowState.Idle) }
    var sshKeyStoreReset by remember { mutableStateOf<SshKeyStoreResetState>(SshKeyStoreResetState.Idle) }
    var confirmSshKeyStoreReset by remember { mutableStateOf(false) }
    LaunchedEffect(advanced, probeKey) {
        if (!advanced) {
            probe = ServerProbe.Idle
            return@LaunchedEffect
        }
        probe = ServerProbe.Loading
        probe = probeServer(graph)
    }

    NotiScaffold(stringResource(R.string.tab_settings)) { padding ->
        LazyColumn(
            modifier = Modifier.fillMaxSize().consumeWindowInsets(padding),
            // Keep horizontal spacing inside each row so its ripple covers the side gutters.
            contentPadding = padding.withContentSpacing(top = 16.dp, bottom = 96.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            item { SettingsSectionHeader(R.string.settings_section_connection, topPadding = 0.dp) }
            item {
                SettingsTextField(
                    value = deviceName,
                    onCommit = { graph.scope.launch { graph.settings.setDeviceName(it) } },
                    label = { Text(stringResource(R.string.settings_device_name)) },
                    keyboardOptions = KeyboardOptions(
                        autoCorrectEnabled = false,
                        imeAction = ImeAction.Next,
                    ),
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp),
                )
            }
            item {
                SettingsTextField(
                    value = brokerUrl,
                    onCommit = { graph.scope.launch { graph.settings.setBrokerUrl(it) } },
                    label = { Text(stringResource(R.string.settings_broker_url)) },
                    keyboardOptions = KeyboardOptions(
                        autoCorrectEnabled = false,
                        keyboardType = KeyboardType.Uri,
                        imeAction = ImeAction.Done,
                    ),
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp),
                )
            }
            item { SettingsSectionHeader(R.string.settings_section_notifications) }
            item { QuietHoursRow(quietHoursSummary(globalQuietHours)) { showQuietHours = true } }
            item {
                QuietDeliveryBehaviorControl(quietDeliveryBehavior) { behavior ->
                    scope.launch { graph.settings.setQuietDeliveryBehavior(behavior) }
                }
            }
            item {
                ToggleRow(
                    stringResource(R.string.settings_call_ringer),
                    callRinger,
                ) { scope.launch { graph.settings.setCallRingerEnabled(it) } }
            }
            if (callRinger && !fullScreenAllowed) {
                item { FullScreenIntentBlockedRow() }
            }
            item {
                ToggleRow(
                    stringResource(R.string.settings_lock_screen_public_identity),
                    lockScreenPublicIdentity,
                ) { scope.launch { graph.settings.setLockScreenPublicIdentity(it) } }
            }
            item {
                ToggleRow(
                    stringResource(R.string.settings_share_iphone_app_channels),
                    shareIphoneAppChannels,
                    description = stringResource(R.string.settings_share_iphone_app_channels_hint),
                ) { scope.launch { graph.settings.setShareIphoneAppChannels(it) } }
            }
            item {
                ToggleRow(
                    stringResource(R.string.settings_batch_low_priority),
                    batchLow
                ) { scope.launch { graph.settings.setBatchLowPriority(it) } }
            }
            item { SettingsSectionHeader(R.string.settings_section_screen_sharing) }
            item {
                ScreenMirrorSettingsRow(
                    enabled = screenMirroringEnabled,
                    status = shizukuStatus,
                    codecBits = screenCodecBits,
                    probeBits = screenProbeBits,
                    onChange = { enabled ->
                        if (!enabled) {
                            screenEnableRequested = false
                            scope.launch { graph.settings.setScreenMirroringEnabled(false) }
                        } else {
                            val permissions = buildList {
                                if (ContextCompat.checkSelfPermission(
                                        context,
                                        Manifest.permission.POST_NOTIFICATIONS,
                                    ) != PackageManager.PERMISSION_GRANTED
                                ) add(Manifest.permission.POST_NOTIFICATIONS)
                                if (Build.VERSION.SDK_INT >= 37 && ContextCompat.checkSelfPermission(
                                        context,
                                        Manifest.permission.ACCESS_LOCAL_NETWORK,
                                    ) != PackageManager.PERMISSION_GRANTED
                                ) add(Manifest.permission.ACCESS_LOCAL_NETWORK)
                                if (context.packageManager.hasSystemFeature(
                                        PackageManager.FEATURE_WIFI_AWARE,
                                    ) && ContextCompat.checkSelfPermission(
                                        context,
                                        Manifest.permission.NEARBY_WIFI_DEVICES,
                                    ) != PackageManager.PERMISSION_GRANTED
                                ) add(Manifest.permission.NEARBY_WIFI_DEVICES)
                            }
                            screenEnableRequested = true
                            if (permissions.isEmpty()) graph.screenMirrorShizuku.requestPermission()
                            else screenPermissionLauncher.launch(permissions.toTypedArray())
                        }
                    },
                    onOpenShizuku = { graph.screenMirrorShizuku.openManager() },
                )
            }
            item { SettingsSectionHeader(R.string.settings_section_seal_ssh) }
            item {
                ToggleRow(
                    stringResource(R.string.settings_auto_open_openpgp_request),
                    autoOpenOpenPgpRequest,
                ) { scope.launch { graph.settings.setAutoOpenOpenPgpRequest(it) } }
            }
            item {
                ToggleRow(
                    stringResource(R.string.settings_auto_open_ssh_request),
                    autoOpenSshRequest,
                ) { scope.launch { graph.settings.setAutoOpenSshRequest(it) } }
            }
            item {
                ListItem(
                    contentPadding = PaddingValues(horizontal = 16.dp, vertical = 8.dp),
                    colors = ListItemDefaults.colors(containerColor = Color.Transparent),
                    verticalAlignment = Alignment.CenterVertically,
                    supportingContent = { Text(stringResource(R.string.desktop_applications_summary)) },
                    trailingContent = {
                        OutlinedButton(onClick = { showDesktopApplications = true }) {
                            Text(stringResource(R.string.desktop_applications_manage))
                        }
                    },
                ) { Text(stringResource(R.string.desktop_applications_title)) }
            }
            item { SettingsSectionHeader(R.string.settings_section_others) }
            item {
                ListItem(
                    modifier = Modifier.clickable(onClick = onOpenAbout),
                    contentPadding = PaddingValues(horizontal = 16.dp, vertical = 8.dp),
                    colors = ListItemDefaults.colors(containerColor = Color.Transparent),
                    trailingContent = { Icon(ChevronRightIcon, contentDescription = null) },
                ) { Text(stringResource(R.string.about_title)) }
            }
            item {
                ToggleRow(
                    stringResource(R.string.settings_analytics),
                    analytics,
                ) { scope.launch { graph.settings.setAnalyticsEnabled(it) } }
            }
            item {
                ToggleRow(
                    stringResource(R.string.settings_advanced_diagnostics),
                    advanced,
                ) { scope.launch { graph.settings.setAdvancedDiagnostics(it) } }
            }
            if (advanced) {
                item {
                    DiagnosticsCard(
                        graph = graph,
                        probe = probe,
                        benchmark = benchmark,
                        oversizedTest = oversizedTest,
                        rotateNow = rotateNow,
                        sshKeyStoreReset = sshKeyStoreReset,
                        onRefresh = {
                            graph.transport.resetVerificationBackoff()
                            probeKey++
                        },
                        onClearToken = {
                            graph.transport.clearCachedAuth()
                            probeKey++
                        },
                        onBenchmark = {
                            if (benchmark !is BenchmarkState.Running) {
                                scope.launch { runPowBenchmark { benchmark = it } }
                            }
                        },
                        onSendOversizedTest = {
                            if (oversizedTest !is OversizedTestState.Sending) {
                                oversizedTest = OversizedTestState.Sending
                                scope.launch {
                                    oversizedTest = try {
                                        OversizedTestState.Sent(graph.sendOversizedDiagnostic())
                                    } catch (cancelled: CancellationException) {
                                        throw cancelled
                                    } catch (failure: Exception) {
                                        Log.e(
                                            "NotiSyncDiagnostics",
                                            "Oversized diagnostic send failed",
                                            failure,
                                        )
                                        OversizedTestState.Failed
                                    }
                                }
                            }
                        },
                        onRotateNow = {
                            if (rotateNow !is RotateNowState.Running) {
                                rotateNow = RotateNowState.Running
                                scope.launch {
                                    rotateNow = runCatching {
                                        graph.rotateNowDiagnostic()?.let { RotateNowState.Done(it) }
                                            ?: RotateNowState.AlreadyPending
                                    }.getOrElse { RotateNowState.Failed }
                                }
                            }
                        },
                        onResetChannels = graph::resetNotificationChannels,
                        onDeleteAncsChannels = graph::deleteAncsChannels,
                        onResetSshKeyStore = { confirmSshKeyStoreReset = true },
                        onTamperSignature = {
                            graph.launchDurableTrustAction(context) {
                                graph.trust.simulateSignatureTamper()
                            }
                        },
                        modifier = Modifier.padding(horizontal = 16.dp),
                    )
                }
            }
        }
    }

    if (confirmSshKeyStoreReset) {
        AlertDialog(
            onDismissRequest = { confirmSshKeyStoreReset = false },
            title = { Text(stringResource(R.string.diagnostics_ssh_key_storage_reset_title)) },
            text = { Text(stringResource(R.string.diagnostics_ssh_key_storage_reset_body)) },
            confirmButton = {
                TextButton(
                    onClick = {
                        confirmSshKeyStoreReset = false
                        sshKeyStoreReset = SshKeyStoreResetState.Running
                        scope.launch {
                            val requestIds = runCatching {
                                withContext(Dispatchers.IO) {
                                    graph.sshKeyProviderStore.activeRequests().map { it.requestId }
                                }
                            }.getOrDefault(emptyList())
                            val outcome = runCatching {
                                withContext(Dispatchers.IO) {
                                    graph.sshKeyProviderStore.resetAllSshStorage()
                                }
                            }
                            val removedRequestIds = outcome.getOrNull()?.removedRequestIds ?: requestIds
                            removedRequestIds.forEach(graph.sshKeyProviderNotifications::dismiss)
                            graph.sshKeyProviderEngine?.publishInventory()
                            sshKeyStoreReset = outcome.fold(
                                onSuccess = { SshKeyStoreResetState.Done(it.removedKeyCount) },
                                onFailure = { SshKeyStoreResetState.Failed(it.message ?: it.javaClass.simpleName) },
                            )
                        }
                    },
                ) { Text(stringResource(R.string.diagnostics_ssh_key_storage_reset_confirm)) }
            },
            dismissButton = {
                TextButton(onClick = { confirmSshKeyStoreReset = false }) {
                    Text(stringResource(R.string.action_cancel))
                }
            },
        )
    }
}

/**
 * A settings text field that commits its value only when editing is *done* — when the field loses
 * focus, or the user presses the IME action (Done commits + dismisses; Next advances focus, which
 * also triggers the focus-loss commit). Keystrokes only update local state, so a single edit never
 * fans out a string of partial values (important for [setDeviceName], which propagates to peers).
 */
@Composable
private fun SettingsTextField(
    value: String,
    onCommit: (String) -> Unit,
    label: @Composable () -> Unit,
    modifier: Modifier = Modifier,
    supportingText: (@Composable () -> Unit)? = null,
    keyboardOptions: KeyboardOptions = KeyboardOptions.Default,
) {
    val focusManager = LocalFocusManager.current
    var textValue by rememberSaveable(stateSaver = TextFieldValue.Saver) {
        mutableStateOf(TextFieldValue(text = value, selection = TextRange(value.length)))
    }
    var isFocused by remember { mutableStateOf(false) }
    // The value we just committed, awaiting its round-trip through the StateFlow, so the sync below
    // doesn't briefly clobber the field back to the pre-commit value (and so we never double-commit).
    var pendingSavedText by rememberSaveable { mutableStateOf<String?>(null) }

    LaunchedEffect(value, isFocused) {
        if (value == pendingSavedText) {
            pendingSavedText = null
        }
        if (!isFocused && pendingSavedText == null && value != textValue.text) {
            textValue = TextFieldValue(text = value, selection = TextRange(value.length))
        }
    }

    fun commit() {
        val edited = textValue.text.trim()
        // Ignore no-ops and blank input (the sync above reverts a blank field to the stored value).
        if (edited.isNotEmpty() && edited != value && edited != pendingSavedText) {
            pendingSavedText = edited
            onCommit(edited)
        }
    }

    val commitOnDispose by rememberUpdatedState(::commit)
    DisposableEffect(Unit) {
        onDispose { commitOnDispose() }
    }

    OutlinedTextField(
        value = textValue,
        onValueChange = {
            textValue = it
        }, // local edit only — commit happens on focus loss / IME action
        label = label,
        supportingText = supportingText,
        singleLine = true,
        keyboardOptions = keyboardOptions,
        keyboardActions = KeyboardActions(onDone = { commit(); focusManager.clearFocus() }),
        modifier = modifier.onFocusChanged { state ->
            if (isFocused && !state.isFocused) commit() // committing on blur covers tap-away and Next-advance
            isFocused = state.isFocused
        },
    )
}

/** Shown under the call-ringer switch while USE_FULL_SCREEN_INTENT is revoked: without it the platform strips
 *  the incoming-call screen at post time. Tapping opens the system's per-app full-screen-notification page. */
@Composable
private fun FullScreenIntentBlockedRow() {
    val context = LocalContext.current
    Column(
        Modifier
            .fillMaxWidth()
            .clickable {
                runCatching {
                    context.startActivity(
                        Intent(
                            Settings.ACTION_MANAGE_APP_USE_FULL_SCREEN_INTENT,
                            "package:${context.packageName}".toUri(),
                        )
                    )
                }
            }
            .padding(horizontal = 16.dp),
    ) {
        Text(
            stringResource(R.string.settings_call_ringer_fsi_blocked),
            style = MaterialTheme.typography.bodyLarge,
            color = MaterialTheme.colorScheme.error,
        )
        Text(
            stringResource(R.string.settings_call_ringer_fsi_blocked_hint),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

@Composable
private fun SettingsSectionHeader(@StringRes title: Int, topPadding: Dp = 8.dp) {
    Text(
        stringResource(title),
        modifier = Modifier
            .fillMaxWidth()
            .padding(start = 16.dp, top = topPadding, end = 16.dp),
        style = MaterialTheme.typography.titleMedium,
        color = MaterialTheme.colorScheme.primary,
    )
}

@Composable
private fun ToggleRow(label: String, checked: Boolean, description: String? = null, onChange: (Boolean) -> Unit) {
    Row(
        Modifier
            .fillMaxWidth()
            .toggleable(value = checked, role = Role.Switch, onValueChange = onChange)
            .padding(horizontal = 16.dp, vertical = 8.dp)
            .heightIn(min = 48.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f).padding(end = 16.dp)) {
            Text(label, style = MaterialTheme.typography.bodyLarge)
            if (description != null) {
                Text(description, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
        Switch(
            checked = checked,
            onCheckedChange = onChange,
            modifier = Modifier.padding(start = 4.dp),
        )
    }
}

@Composable
private fun ScreenMirrorSettingsRow(
    enabled: Boolean,
    status: ShizukuScreenStatus,
    codecBits: Int,
    probeBits: Int,
    onChange: (Boolean) -> Unit,
    onOpenShizuku: () -> Unit,
) {
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        ToggleRow(
            label = stringResource(R.string.screen_mirror_settings_title),
            checked = enabled,
            onChange = onChange,
        )
        Text(
            stringResource(R.string.screen_mirror_settings_body),
            modifier = Modifier.padding(horizontal = 16.dp),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Text(
            stringResource(screenStatusText(status, codecBits, probeBits)),
            modifier = Modifier.padding(horizontal = 16.dp),
            style = MaterialTheme.typography.bodySmall,
            color = if (screenSetupReady(status, codecBits, probeBits)) {
                MaterialTheme.colorScheme.primary
            } else {
                MaterialTheme.colorScheme.onSurfaceVariant
            },
        )
        if (status == ShizukuScreenStatus.NOT_RUNNING ||
            status == ShizukuScreenStatus.PERMISSION_REQUIRED ||
            status == ShizukuScreenStatus.ERROR
        ) {
            Text(
                stringResource(R.string.screen_mirror_open_shizuku),
                modifier = Modifier.padding(horizontal = 16.dp).clickable(onClick = onOpenShizuku),
                style = MaterialTheme.typography.labelLarge,
                color = MaterialTheme.colorScheme.primary,
            )
        }
    }
}

@StringRes
private fun screenStatusText(status: ShizukuScreenStatus, codecBits: Int, probeBits: Int): Int = when {
    status == ShizukuScreenStatus.READY && codecBits == 0 ->
        R.string.screen_mirror_settings_no_hardware_encoder
    status == ShizukuScreenStatus.READY &&
        probeBits and ScreenMirrorProbeBits.DISPLAY_CAPTURE == 0 ->
        R.string.screen_mirror_settings_display_unavailable
    status == ShizukuScreenStatus.READY &&
        probeBits and ScreenMirrorProbeBits.INPUT_INJECTION == 0 ->
        R.string.screen_mirror_settings_input_unavailable
    else -> screenStatusText(status)
}

@StringRes
private fun screenStatusText(status: ShizukuScreenStatus): Int = when (status) {
    ShizukuScreenStatus.NOT_RUNNING -> R.string.screen_mirror_settings_not_running
    ShizukuScreenStatus.PERMISSION_REQUIRED -> R.string.screen_mirror_settings_permission
    ShizukuScreenStatus.ROOT_UNSUPPORTED -> R.string.screen_mirror_settings_root_unsupported
    ShizukuScreenStatus.BINDING -> R.string.screen_mirror_settings_binding
    ShizukuScreenStatus.BACKEND_UNAVAILABLE -> R.string.screen_mirror_settings_backend_unavailable
    ShizukuScreenStatus.READY -> R.string.screen_mirror_settings_ready
    ShizukuScreenStatus.ERROR -> R.string.screen_mirror_settings_error
}

private fun screenSetupReady(status: ShizukuScreenStatus, codecBits: Int, probeBits: Int): Boolean =
    status == ShizukuScreenStatus.READY && codecBits != 0 &&
        probeBits and ScreenMirrorProbeBits.REQUIRED == ScreenMirrorProbeBits.REQUIRED
