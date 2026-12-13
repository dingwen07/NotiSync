package net.extrawdw.apps.notisync.ui

import android.app.TimePickerDialog
import android.content.Context
import android.text.format.DateFormat
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.wrapContentSize
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalIconToggleButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.MultiChoiceSegmentedButtonRow
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.Saver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import net.extrawdw.apps.notisync.R
import net.extrawdw.apps.notisync.data.QuietDeliveryBehavior
import net.extrawdw.apps.notisync.data.QuietHoursDirection
import net.extrawdw.apps.notisync.data.QuietHoursOverride
import net.extrawdw.apps.notisync.data.QuietHoursOverrideMode
import net.extrawdw.apps.notisync.data.QuietHoursWindow
import net.extrawdw.apps.notisync.ui.icons.material.outlined.add as AddIcon
import net.extrawdw.apps.notisync.ui.icons.material.outlined.chevron_right as ChevronRightIcon
import net.extrawdw.apps.notisync.ui.icons.material.outlined.close as CloseIcon
import net.extrawdw.notisync.protocol.ProtocolCodec
import java.time.DayOfWeek
import java.time.format.TextStyle
import java.util.Date
import java.util.TimeZone

private val QuietHoursWindowsSaver = Saver<List<QuietHoursWindow>, String>(
    save = { ProtocolCodec.encodeToJson(it) },
    restore = { ProtocolCodec.decodeFromJson<List<QuietHoursWindow>>(it) },
)

private val QuietHoursEditingWindowSaver = Saver<QuietHoursWindow?, String>(
    save = { ProtocolCodec.encodeToJson(it) },
    restore = { ProtocolCodec.decodeFromJson<QuietHoursWindow?>(it) },
)

private val QuietHoursDirection.label: Int
    get() = when (this) {
        QuietHoursDirection.SENDING -> R.string.quiet_hours_sending
        QuietHoursDirection.RECEIVING -> R.string.quiet_hours_receiving
        QuietHoursDirection.BOTH -> R.string.quiet_hours_both
    }

@Composable
internal fun quietHoursSummary(windows: List<QuietHoursWindow>, global: Boolean = true): String {
    if (windows.isEmpty()) return stringResource(R.string.quiet_hours_off)
    val context = LocalContext.current
    val summaries = mutableListOf<String>()
    for (window in windows) {
        summaries += "${formatQuietHoursRange(context, window)} · ${windowDetails(window, global)}"
    }
    return summaries.joinToString(stringResource(R.string.quiet_hours_window_separator))
}

@Composable
private fun windowDetails(window: QuietHoursWindow, global: Boolean): String {
    val locale = LocalConfiguration.current.locales[0]
    val days = if (window.weekdays.size == 7) stringResource(R.string.quiet_hours_every_day)
    else window.weekdays.sorted().joinToString(stringResource(R.string.quiet_hours_day_separator)) {
        DayOfWeek.of(it).getDisplayName(TextStyle.SHORT, locale)
    }
    return if (global) "${stringResource(window.direction.label)} · $days" else days
}

@Composable
internal fun quietHoursSummary(override: QuietHoursOverride): String = when (override.mode) {
    QuietHoursOverrideMode.INHERIT_GLOBAL -> stringResource(R.string.quiet_hours_follow_global)
    QuietHoursOverrideMode.OFF -> stringResource(R.string.quiet_hours_off)
    QuietHoursOverrideMode.CUSTOM -> when {
        !override.includeGlobal -> quietHoursSummary(override.windows, global = false)
        override.windows.isEmpty() -> stringResource(R.string.quiet_hours_follow_global)
        else -> stringResource(R.string.quiet_hours_combined_summary, quietHoursSummary(override.windows, global = false))
    }
}

@Composable
internal fun QuietHoursRow(summary: String, onClick: () -> Unit) {
    ListItem(
        modifier = Modifier.clickable(onClick = onClick),
        supportingContent = { Text(summary, maxLines = 2, overflow = TextOverflow.Ellipsis) },
        trailingContent = { Icon(ChevronRightIcon, contentDescription = null) },
    ) { Text(stringResource(R.string.quiet_hours_title)) }
}

@Composable
internal fun QuietDeliveryBehaviorControl(behavior: QuietDeliveryBehavior, onChange: (QuietDeliveryBehavior) -> Unit) {
    Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp), Arrangement.spacedBy(8.dp)) {
        Text(stringResource(R.string.quiet_hours_notifications), style = MaterialTheme.typography.bodyLarge)
        Text(
            stringResource(R.string.quiet_hours_explanation),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth()) {
            QuietDeliveryBehavior.entries.forEachIndexed { index, choice ->
                SegmentedButton(
                    selected = behavior == choice,
                    onClick = { onChange(choice) },
                    shape = SegmentedButtonDefaults.itemShape(index, QuietDeliveryBehavior.entries.size),
                ) {
                    Text(stringResource(if (choice == QuietDeliveryBehavior.SILENT)
                        R.string.quiet_hours_deliver_silently else R.string.quiet_hours_dont_show))
                }
            }
        }
    }
}

@Composable
internal fun QuietHoursGlobalDialog(
    windows: List<QuietHoursWindow>,
    onSave: (List<QuietHoursWindow>) -> Unit,
    onDismiss: () -> Unit,
) = QuietHoursScheduleDialog(
    title = stringResource(R.string.quiet_hours_title),
    initialWindows = windows,
    global = true,
    onSave = onSave,
    onDismiss = onDismiss,
)

@Composable
internal fun QuietHoursOverrideDialog(
    title: String,
    override: QuietHoursOverride,
    hint: String = stringResource(R.string.quiet_hours_override_hint),
    onSave: (QuietHoursOverride) -> Unit,
    onDismiss: () -> Unit,
) {
    var mode by rememberSaveable { mutableStateOf(override.mode) }
    var includeGlobal by rememberSaveable { mutableStateOf(override.includeGlobal) }
    val custom = mode == QuietHoursOverrideMode.CUSTOM
    QuietHoursScheduleDialog(
        title = title,
        initialWindows = override.windows,
        global = false,
        showWindows = custom,
        onSave = { windows -> onSave(QuietHoursOverride(mode, windows, includeGlobal)) },
        onDismiss = onDismiss,
    ) {
        item {
            SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth().padding(16.dp)) {
                QuietHoursOverrideMode.entries.forEachIndexed { index, choice ->
                    SegmentedButton(
                        selected = mode == choice,
                        onClick = { mode = choice },
                        shape = SegmentedButtonDefaults.itemShape(index, QuietHoursOverrideMode.entries.size),
                    ) {
                        Text(stringResource(when (choice) {
                            QuietHoursOverrideMode.INHERIT_GLOBAL -> R.string.quiet_hours_follow_global
                            QuietHoursOverrideMode.OFF -> R.string.quiet_hours_off
                            QuietHoursOverrideMode.CUSTOM -> R.string.quiet_hours_custom
                        }))
                    }
                }
            }
        }
        item {
            Text(
                hint,
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        if (custom) item {
            ListItem(
                modifier = Modifier.toggleable(value = includeGlobal, role = Role.Switch) { includeGlobal = it },
                trailingContent = { Switch(checked = includeGlobal, onCheckedChange = null) },
            ) { Text(stringResource(R.string.quiet_hours_include_global)) }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun QuietHoursScheduleDialog(
    title: String,
    initialWindows: List<QuietHoursWindow>,
    global: Boolean,
    showWindows: Boolean = true,
    onSave: (List<QuietHoursWindow>) -> Unit,
    onDismiss: () -> Unit,
    header: LazyListScope.() -> Unit = {},
) {
    var windows by rememberSaveable(stateSaver = QuietHoursWindowsSaver) { mutableStateOf(initialWindows) }
    var editing by rememberSaveable(stateSaver = QuietHoursEditingWindowSaver) {
        mutableStateOf<QuietHoursWindow?>(null)
    }
    var editingIndex by rememberSaveable { mutableIntStateOf(-1) }
    PredictiveBackDialog(onDismiss, dismissEnabled = editing == null) { requestClose ->
        Scaffold(topBar = {
            TopAppBar(
                title = { Text(title) },
                navigationIcon = { IconButton(onClick = requestClose) { Icon(CloseIcon, stringResource(R.string.action_cancel)) } },
                actions = {
                    TextButton(onClick = { onSave(windows); requestClose() }) { Text(stringResource(R.string.action_save)) }
                },
            )
        }) { padding ->
            LazyColumn(Modifier.fillMaxSize().padding(padding)) {
                header()
                if (showWindows) {
                    if (windows.isEmpty()) item {
                        val message = if (global) R.string.quiet_hours_empty else R.string.quiet_hours_custom_empty
                        Text(stringResource(message), Modifier.padding(16.dp))
                    }
                    itemsIndexed(windows) { index, window ->
                        val context = LocalContext.current
                        ListItem(
                            modifier = Modifier.clickable { editingIndex = index; editing = window },
                            supportingContent = { Text(windowDetails(window, global)) },
                            trailingContent = { Icon(ChevronRightIcon, contentDescription = null) },
                        ) { Text(formatQuietHoursRange(context, window)) }
                    }
                    item {
                        TextButton(
                            onClick = {
                                editingIndex = -1
                                editing = QuietHoursWindow()
                            },
                            modifier = Modifier.padding(horizontal = 16.dp).heightIn(min = 48.dp),
                        ) {
                            Icon(AddIcon, contentDescription = null)
                            Text(stringResource(R.string.quiet_hours_add))
                        }
                    }
                }
            }
        }
        editing?.let { window ->
            QuietHoursWindowEditor(
                initial = window,
                global = global,
                onSave = { saved ->
                    windows = if (editingIndex < 0) windows + saved
                    else windows.toMutableList().apply { this[editingIndex] = saved }
                },
                onDelete = if (editingIndex < 0) null else ({
                    windows = windows.filterIndexed { index, _ -> index != editingIndex }
                }),
                onDismiss = { editing = null },
            )
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun QuietHoursWindowEditor(
    initial: QuietHoursWindow,
    global: Boolean,
    onSave: (QuietHoursWindow) -> Unit,
    onDelete: (() -> Unit)?,
    onDismiss: () -> Unit,
) {
    var direction by rememberSaveable { mutableStateOf(initial.direction) }
    var startMinute by rememberSaveable { mutableIntStateOf(initial.startMinute) }
    var endMinute by rememberSaveable { mutableIntStateOf(initial.endMinute) }
    var weekdaysMask by rememberSaveable {
        mutableIntStateOf(initial.weekdays.fold(0) { mask, day -> mask or (1 shl (day - 1)) })
    }
    val weekdays = (1..7).filterTo(mutableSetOf()) { day -> weekdaysMask and (1 shl (day - 1)) != 0 }
    val window = initial.copy(startMinute = startMinute, endMinute = endMinute, weekdays = weekdays, direction = direction)
    val context = LocalContext.current
    val locale = LocalConfiguration.current.locales[0]
    // The dialog stays composed during its exit animation. Save and delete share one commit,
    // including when the activity is recreated after the parent list has already changed.
    var submitted by rememberSaveable { mutableStateOf(false) }
    LaunchedEffect(Unit) { if (submitted) onDismiss() }
    PredictiveBackDialog(onDismiss) { requestClose ->
        fun commit(change: () -> Unit) {
            if (submitted) return
            submitted = true
            change()
            requestClose()
        }
        Scaffold(topBar = {
            TopAppBar(
                title = { Text(stringResource(R.string.quiet_hours_window)) },
                navigationIcon = { IconButton(onClick = requestClose) { Icon(CloseIcon, stringResource(R.string.action_cancel)) } },
                actions = {
                    TextButton(enabled = !submitted && window.isValid(), onClick = { commit { onSave(window) } }) {
                        Text(stringResource(R.string.action_save))
                    }
                },
            )
        }) { padding ->
            Column(
                Modifier.fillMaxSize().padding(padding).verticalScroll(rememberScrollState()).padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(16.dp),
            ) {
                if (global) {
                    Text(stringResource(R.string.quiet_hours_applies_to))
                    MultiChoiceSegmentedButtonRow(Modifier.fillMaxWidth()) {
                        SegmentedButton(
                            checked = direction != QuietHoursDirection.RECEIVING,
                            onCheckedChange = {
                                direction = if (it) QuietHoursDirection.BOTH else QuietHoursDirection.RECEIVING
                            },
                            shape = SegmentedButtonDefaults.itemShape(0, 2),
                        ) { Text(stringResource(R.string.quiet_hours_sending)) }
                        SegmentedButton(
                            checked = direction != QuietHoursDirection.SENDING,
                            onCheckedChange = {
                                direction = if (it) QuietHoursDirection.BOTH else QuietHoursDirection.SENDING
                            },
                            shape = SegmentedButtonDefaults.itemShape(1, 2),
                        ) { Text(stringResource(R.string.quiet_hours_receiving)) }
                    }
                }
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                    listOf(false, true).forEach { end ->
                        val minute = if (end) endMinute else startMinute
                        Column(Modifier.weight(1f)) {
                            Text(stringResource(if (end) R.string.quiet_hours_end else R.string.quiet_hours_start))
                            OutlinedButton(onClick = {
                                TimePickerDialog(context, { _, hour, pickedMinute ->
                                    val picked = hour * 60 + pickedMinute
                                    if (end) endMinute = if (picked == 0) 1440 else picked
                                    else startMinute = picked
                                }, minute / 60 % 24, minute % 60, DateFormat.is24HourFormat(context)).show()
                            }, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) {
                                Text(formatQuietHoursTime(context, minute))
                            }
                        }
                    }
                }
                if (endMinute == startMinute) {
                    Text(stringResource(R.string.quiet_hours_invalid_range), color = MaterialTheme.colorScheme.error)
                }
                Text(stringResource(R.string.quiet_hours_start_days))
                Row(Modifier.fillMaxWidth()) {
                    DayOfWeek.entries.forEach { day ->
                        val fullName = day.getDisplayName(TextStyle.FULL, locale)
                        val label = if (locale.language == "en") fullName.take(2)
                            else day.getDisplayName(TextStyle.NARROW, locale)
                        FilledTonalIconToggleButton(
                            checked = day.value in weekdays,
                            onCheckedChange = { weekdaysMask = weekdaysMask xor (1 shl (day.value - 1)) },
                            modifier = Modifier.weight(1f).wrapContentSize().semantics { contentDescription = fullName },
                        ) {
                            Text(label, style = MaterialTheme.typography.labelLarge, maxLines = 1)
                        }
                    }
                }
                if (window.crossesMidnight) {
                    Text(
                        stringResource(R.string.quiet_hours_next_day_hint),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                if (weekdays.isEmpty()) {
                    Text(stringResource(R.string.quiet_hours_select_day), color = MaterialTheme.colorScheme.error)
                }
                if (onDelete != null) TextButton(enabled = !submitted, onClick = { commit(onDelete) }) {
                    Text(stringResource(R.string.quiet_hours_delete), color = MaterialTheme.colorScheme.error)
                }
            }
        }
    }
}

private fun formatQuietHoursRange(context: Context, window: QuietHoursWindow): String {
    val start = formatQuietHoursTime(context, window.startMinute)
    val end = formatQuietHoursTime(context, window.endMinute)
    return if (window.crossesMidnight) context.getString(R.string.quiet_hours_overnight_range, start, end)
    else "$start–$end"
}

private fun formatQuietHoursTime(context: Context, minute: Int): String {
    if (minute == 1440 && DateFormat.is24HourFormat(context)) return "24:00"
    // A saved wall time has no date. Formatting in UTC avoids normalizing 02:30 into 03:30
    // on a spring-forward day while retaining Android's locale and 12/24-hour preference.
    val format = DateFormat.getTimeFormat(context).apply { timeZone = TimeZone.getTimeZone("UTC") }
    return format.format(Date(minute * 60_000L))
}
