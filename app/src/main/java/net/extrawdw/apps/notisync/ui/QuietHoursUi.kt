package net.extrawdw.apps.notisync.ui

import android.app.TimePickerDialog
import android.content.Context
import android.text.format.DateFormat
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.sizeIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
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
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import net.extrawdw.apps.notisync.R
import net.extrawdw.apps.notisync.data.QuietDeliveryBehavior
import net.extrawdw.apps.notisync.data.QuietHoursOverride
import net.extrawdw.apps.notisync.data.QuietHoursOverrideMode
import net.extrawdw.apps.notisync.data.QuietHoursWindow
import net.extrawdw.apps.notisync.ui.icons.material.outlined.add as AddIcon
import net.extrawdw.apps.notisync.ui.icons.material.outlined.chevron_right as ChevronRightIcon
import net.extrawdw.apps.notisync.ui.icons.material.outlined.close as CloseIcon
import net.extrawdw.notisync.protocol.ProtocolCodec
import java.time.DayOfWeek
import java.time.format.TextStyle
import java.util.Calendar

private val QuietHoursWindowsSaver = Saver<List<QuietHoursWindow>, String>(
    save = { ProtocolCodec.encodeToJson(it) },
    restore = { ProtocolCodec.decodeFromJson<List<QuietHoursWindow>>(it) },
)

private val QuietHoursEditingWindowSaver = Saver<QuietHoursWindow?, String>(
    save = { ProtocolCodec.encodeToJson(it) },
    restore = { ProtocolCodec.decodeFromJson<QuietHoursWindow?>(it) },
)

@Composable
internal fun quietHoursSummary(windows: List<QuietHoursWindow>): String {
    val context = LocalContext.current
    val everyDay = stringResource(R.string.quiet_hours_every_day)
    val separator = stringResource(R.string.quiet_hours_window_separator)
    val days = quietHoursDaysFormatter()
    return if (windows.isEmpty()) stringResource(R.string.quiet_hours_off)
    else windows.joinToString(separator) { window ->
        val dayText = if (window.weekdays.size == 7) everyDay else days(window)
        "${formatQuietHoursRange(context, window)} · $dayText"
    }
}

/** Localized short weekday names (ISO order) joined with the locale's list separator. */
@Composable
private fun quietHoursDaysFormatter(): (QuietHoursWindow) -> String {
    val locale = LocalConfiguration.current.locales[0]
    val separator = stringResource(R.string.quiet_hours_day_separator)
    return { window ->
        window.weekdays.sorted().joinToString(separator) { DayOfWeek.of(it).getDisplayName(TextStyle.SHORT, locale) }
    }
}

@Composable
internal fun quietHoursSummary(override: QuietHoursOverride): String = when (override.mode) {
    QuietHoursOverrideMode.INHERIT_GLOBAL -> stringResource(R.string.quiet_hours_follow_global)
    QuietHoursOverrideMode.OFF -> stringResource(R.string.quiet_hours_off)
    QuietHoursOverrideMode.CUSTOM -> quietHoursSummary(override.windows)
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
    initialMode = null,
    onSave = { _, edited -> onSave(edited) },
    onDismiss = onDismiss,
)

@Composable
internal fun QuietHoursOverrideDialog(
    title: String,
    override: QuietHoursOverride,
    onSave: (QuietHoursOverride) -> Unit,
    onDismiss: () -> Unit,
) = QuietHoursScheduleDialog(
    title = title,
    initialWindows = override.windows,
    initialMode = override.mode,
    onSave = { mode, windows -> onSave(QuietHoursOverride(mode!!, windows)) },
    onDismiss = onDismiss,
)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun QuietHoursScheduleDialog(
    title: String,
    initialWindows: List<QuietHoursWindow>,
    initialMode: QuietHoursOverrideMode?,
    onSave: (QuietHoursOverrideMode?, List<QuietHoursWindow>) -> Unit,
    onDismiss: () -> Unit,
) {
    var windows by rememberSaveable(stateSaver = QuietHoursWindowsSaver) { mutableStateOf(initialWindows) }
    var mode by rememberSaveable { mutableStateOf(initialMode) }
    var editing by rememberSaveable(stateSaver = QuietHoursEditingWindowSaver) {
        mutableStateOf<QuietHoursWindow?>(null)
    }
    var editingIndex by rememberSaveable { mutableIntStateOf(-1) }
    val showWindows = mode == null || mode == QuietHoursOverrideMode.CUSTOM
    PredictiveBackDialog(onDismiss, dismissEnabled = editing == null) { requestClose ->
        Scaffold(topBar = {
            TopAppBar(
                title = { Text(title) },
                navigationIcon = { IconButton(onClick = requestClose) { Icon(CloseIcon, stringResource(R.string.action_cancel)) } },
                actions = {
                    TextButton(onClick = { onSave(mode, windows); requestClose() }) { Text(stringResource(R.string.action_save)) }
                },
            )
        }) { padding ->
            LazyColumn(Modifier.fillMaxSize().padding(padding)) {
                if (mode != null) item {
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
                if (showWindows) {
                    if (windows.isEmpty()) item {
                        Text(stringResource(R.string.quiet_hours_empty), Modifier.padding(16.dp))
                    }
                    itemsIndexed(windows) { index, window ->
                        val days = quietHoursDaysFormatter()
                        val context = LocalContext.current
                        ListItem(
                            modifier = Modifier.clickable { editingIndex = index; editing = window },
                            supportingContent = { Text(days(window)) },
                            trailingContent = { Icon(ChevronRightIcon, contentDescription = null) },
                        ) { Text(formatQuietHoursRange(context, window)) }
                    }
                    item {
                        TextButton(
                            onClick = { editingIndex = -1; editing = QuietHoursWindow() },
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
    onSave: (QuietHoursWindow) -> Unit,
    onDelete: (() -> Unit)?,
    onDismiss: () -> Unit,
) {
    var startMinute by rememberSaveable { mutableIntStateOf(initial.startMinute) }
    var endMinute by rememberSaveable { mutableIntStateOf(initial.endMinute) }
    var weekdaysMask by rememberSaveable {
        mutableIntStateOf(initial.weekdays.fold(0) { mask, day -> mask or (1 shl (day - 1)) })
    }
    val weekdays = (1..7).filterTo(mutableSetOf()) { day -> weekdaysMask and (1 shl (day - 1)) != 0 }
    val window = initial.copy(startMinute = startMinute, endMinute = endMinute, weekdays = weekdays)
    val context = LocalContext.current
    val locale = LocalConfiguration.current.locales[0]
    PredictiveBackDialog(onDismiss) { requestClose ->
        Scaffold(topBar = {
            TopAppBar(
                title = { Text(stringResource(R.string.quiet_hours_window)) },
                navigationIcon = { IconButton(onClick = requestClose) { Icon(CloseIcon, stringResource(R.string.action_cancel)) } },
                actions = {
                    TextButton(enabled = window.isValid(), onClick = { onSave(window); requestClose() }) {
                        Text(stringResource(R.string.action_save))
                    }
                },
            )
        }) { padding ->
            Column(
                Modifier.fillMaxSize().padding(padding).verticalScroll(rememberScrollState()).padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(16.dp),
            ) {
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
                Text(stringResource(R.string.quiet_hours_start_days), style = MaterialTheme.typography.bodyMedium)
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    (1..7).forEach { day ->
                        FilterChip(
                            selected = day in weekdays,
                            onClick = { weekdaysMask = weekdaysMask xor (1 shl (day - 1)) },
                            label = { Text(DayOfWeek.of(day).getDisplayName(TextStyle.SHORT, locale)) },
                            modifier = Modifier.sizeIn(minWidth = 48.dp, minHeight = 48.dp),
                        )
                    }
                }
                if (weekdays.isEmpty()) {
                    Text(stringResource(R.string.quiet_hours_select_day), color = MaterialTheme.colorScheme.error)
                }
                if (onDelete != null) TextButton(onClick = { onDelete(); requestClose() }) {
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
    val time = Calendar.getInstance().apply {
        set(Calendar.HOUR_OF_DAY, minute / 60 % 24)
        set(Calendar.MINUTE, minute % 60)
        set(Calendar.SECOND, 0)
        set(Calendar.MILLISECOND, 0)
    }
    return DateFormat.getTimeFormat(context).format(time.time)
}
