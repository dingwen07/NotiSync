package net.extrawdw.apps.notisync.ui

import android.app.TimePickerDialog
import android.text.format.DateFormat
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Checkbox
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import net.extrawdw.apps.notisync.R
import net.extrawdw.apps.notisync.data.NotificationScheduleRule
import java.time.DayOfWeek
import java.time.LocalTime
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle
import java.time.format.TextStyle
import java.util.Locale
import java.util.UUID
import net.extrawdw.apps.notisync.ui.icons.material.outlined.add as AddIcon
import net.extrawdw.apps.notisync.ui.icons.material.outlined.close as CloseIcon

@Composable
internal fun NotificationSchedulesScreen(onDismiss: () -> Unit) {
    val store = rememberGraph().notificationSchedules
    val rules by store.rules.collectAsStateWithLifecycle()
    val appsModel: AppsViewModel = viewModel()
    val apps by appsModel.apps.collectAsStateWithLifecycle()
    val scope = rememberCoroutineScope()
    var editingId by rememberSaveable { mutableStateOf<String?>(null) }
    var creating by rememberSaveable { mutableStateOf(false) }
    var saving by remember { mutableStateOf(false) }
    var failed by remember { mutableStateOf(false) }
    val editing = creating || editingId != null
    val draft = if (creating) null else rules.find { it.id == editingId }

    fun closeEditor() {
        editingId = null
        creating = false
        failed = false
    }
    fun persist(action: suspend () -> Unit) {
        saving = true
        failed = false
        scope.launch {
            try {
                action()
                closeEditor()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                failed = true
            } finally {
                saving = false
            }
        }
    }

    PredictiveBackDialog(onDismiss = onDismiss, dismissEnabled = !editing) { requestClose ->
        Scaffold(topBar = {
            TopAppBar(
                title = { Text(stringResource(R.string.schedules_title)) },
                navigationIcon = {
                    IconButton(onClick = requestClose) {
                        Icon(CloseIcon, stringResource(R.string.ssh_key_provider_close))
                    }
                },
                actions = {
                    IconButton(onClick = { creating = true }) {
                        Icon(AddIcon, stringResource(R.string.schedules_add))
                    }
                },
            )
        }) { padding ->
            LazyColumn(
                Modifier.fillMaxSize().padding(padding),
                contentPadding = PaddingValues(bottom = 24.dp),
            ) {
                item {
                    Text(stringResource(R.string.schedules_explanation), Modifier.padding(16.dp))
                }
                if (rules.isEmpty()) item {
                    Text(stringResource(R.string.schedules_empty), Modifier.padding(16.dp))
                }
                items(rules, key = { it.id }) { rule ->
                    ListItem(
                        modifier = Modifier.clickable { editingId = rule.id },
                        supportingContent = {
                            Column {
                                Text(scheduleDays(rule.weekdays))
                                Text(if (rule.packages == null) stringResource(R.string.schedules_all_apps) else
                                    rule.packages.joinToString { pkg -> apps?.find { it.packageName == pkg }?.label ?: pkg })
                            }
                        },
                        trailingContent = { Text(stringResource(R.string.action_edit)) },
                    ) { Text("${scheduleTime(rule.startMinute)} – ${scheduleTime(rule.endMinute)}") }
                }
                item {
                    OutlinedButton(onClick = { creating = true }, modifier = Modifier.padding(16.dp)) {
                        Text(stringResource(R.string.schedules_add))
                    }
                }
            }
        }
        if (editing) {
            NotificationScheduleEditor(
                initial = draft,
                apps = apps.orEmpty(),
                saving = saving,
                failed = failed,
                onDismiss = { if (!saving) closeEditor() },
                onSave = { rule -> persist { store.save(rule) } },
                onDelete = draft?.let { rule -> { persist { store.remove(rule.id) } } },
            )
        }
    }
}

@Composable
internal fun NotificationScheduleEditor(
    initial: NotificationScheduleRule?,
    apps: List<InstalledApp>,
    saving: Boolean = false,
    failed: Boolean = false,
    onDismiss: () -> Unit,
    onSave: (NotificationScheduleRule) -> Unit,
    onDelete: (() -> Unit)? = null,
) {
    val context = LocalContext.current
    val id = rememberSaveable(initial?.id) { initial?.id ?: UUID.randomUUID().toString() }
    var start by rememberSaveable(id) { mutableStateOf(initial?.startMinute ?: 540) }
    var end by rememberSaveable(id) { mutableStateOf(initial?.endMinute ?: 1020) }
    var days by rememberSaveable(id) { mutableStateOf(initial?.weekdays?.fold(0) { mask, day -> mask or (1 shl day) } ?: 254) }
    var allApps by rememberSaveable(id) { mutableStateOf(initial?.packages == null) }
    var packages by rememberSaveable(id) { mutableStateOf(initial?.packages?.toList().orEmpty()) }
    var pickingApps by rememberSaveable(id) { mutableStateOf(false) }
    val rule = NotificationScheduleRule(id, start, end, (1..7).filter { days and (1 shl it) != 0 }.toSet(),
        if (allApps) null else packages.toSet())

    fun pickTime(minute: Int, onPicked: (Int) -> Unit) {
        TimePickerDialog(context, { _, hour, selectedMinute -> onPicked(hour * 60 + selectedMinute) },
            minute / 60, minute % 60, DateFormat.is24HourFormat(context)).show()
    }

    AlertDialog(
        onDismissRequest = { if (!saving) onDismiss() },
        title = { Text(stringResource(if (initial == null) R.string.schedules_add else R.string.schedules_edit)) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Row(
                    Modifier.fillMaxWidth().height(IntrinsicSize.Min),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    OutlinedButton(
                        onClick = { pickTime(start) { start = it } }, enabled = !saving,
                        modifier = Modifier.weight(1f).fillMaxHeight().heightIn(min = 48.dp),
                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 8.dp),
                    ) {
                        Text(stringResource(R.string.schedules_start, scheduleTime(start)), textAlign = TextAlign.Center)
                    }
                    OutlinedButton(
                        onClick = { pickTime(end) { end = it } }, enabled = !saving,
                        modifier = Modifier.weight(1f).fillMaxHeight().heightIn(min = 48.dp),
                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 8.dp),
                    ) {
                        Text(stringResource(R.string.schedules_end, scheduleTime(end)), textAlign = TextAlign.Center)
                    }
                }
                Text(stringResource(R.string.schedules_days))
                val locale = Locale.getDefault()
                val labels = DayOfWeek.values().map { it.getDisplayName(TextStyle.SHORT, locale) }
                val measurer = rememberTextMeasurer()
                val labelStyle = MaterialTheme.typography.labelLarge
                val labelWidth = with(LocalDensity.current) {
                    labels.maxOf { measurer.measure(it, labelStyle).size.width }.toDp()
                }
                BoxWithConstraints(Modifier.fillMaxWidth()) {
                    val spacing = 4.dp
                    val minWidth = (labelWidth + 24.dp).coerceAtLeast(48.dp)
                    val columns = ((maxWidth + spacing) / (minWidth + spacing)).toInt().coerceIn(1, 7)
                    // Use the same cell width even when the last row is incomplete.
                    val chipWidth = (maxWidth - spacing * (columns - 1)) / columns
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(spacing),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                        maxItemsInEachRow = columns,
                    ) {
                        DayOfWeek.values().forEachIndexed { index, day ->
                            FilterChip(
                                selected = day.value in rule.weekdays,
                                onClick = { days = days xor (1 shl day.value) },
                                enabled = !saving,
                                colors = FilterChipDefaults.filterChipColors(
                                    selectedContainerColor = MaterialTheme.colorScheme.primaryContainer,
                                    selectedLabelColor = MaterialTheme.colorScheme.onPrimaryContainer,
                                ),
                                border = FilterChipDefaults.filterChipBorder(
                                    enabled = !saving,
                                    selected = day.value in rule.weekdays,
                                    selectedBorderColor = MaterialTheme.colorScheme.primary.copy(alpha = 0.5f),
                                    selectedBorderWidth = 1.dp,
                                ),
                                label = { Text(labels[index], Modifier.fillMaxWidth(), textAlign = TextAlign.Center) },
                                modifier = Modifier.width(chipWidth).heightIn(min = 48.dp).semantics {
                                    contentDescription = day.getDisplayName(TextStyle.FULL, locale)
                                },
                            )
                        }
                    }
                }
                if (days == 0) Text(stringResource(R.string.schedules_choose_day), color = MaterialTheme.colorScheme.error)
                if (start == end) Text(stringResource(R.string.schedules_full_day))
                else if (start > end) Text(stringResource(R.string.schedules_overnight))
                Text(if (allApps) stringResource(R.string.schedules_all_apps) else
                    stringResource(R.string.schedules_selected_apps, packages.size))
                TextButton(onClick = { pickingApps = true }, enabled = !saving) {
                    Text(stringResource(R.string.schedules_advanced_apps))
                }
                if (!allApps && packages.isEmpty()) {
                    Text(stringResource(R.string.schedules_choose_app), color = MaterialTheme.colorScheme.error)
                }
                if (onDelete != null) TextButton(onClick = onDelete, enabled = !saving) {
                    Text(stringResource(R.string.schedules_delete), color = MaterialTheme.colorScheme.error)
                }
                if (failed) Text(stringResource(R.string.schedules_save_error), color = MaterialTheme.colorScheme.error)
            }
        },
        confirmButton = {
            TextButton(onClick = { onSave(rule) }, enabled = rule.isValid() && !saving) {
                Text(stringResource(R.string.action_save))
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss, enabled = !saving) { Text(stringResource(R.string.action_cancel)) }
        },
    )
    if (pickingApps) {
        ScheduleAppPicker(apps, packages, allApps,
            onAllApps = { allApps = it },
            onPackages = { packages = it },
            onDismiss = { pickingApps = false },
        )
    }
}

@Composable
private fun ScheduleAppPicker(
    apps: List<InstalledApp>,
    selected: List<String>,
    allApps: Boolean,
    onAllApps: (Boolean) -> Unit,
    onPackages: (List<String>) -> Unit,
    onDismiss: () -> Unit,
) {
    var query by rememberSaveable { mutableStateOf("") }
    val available = (apps + selected.filter { pkg -> apps.none { it.packageName == pkg } }
        .map { InstalledApp(it, it, null) }).sortedBy { it.label.lowercase(Locale.getDefault()) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.schedules_advanced_apps)) },
        text = {
            Column {
                Row(Modifier.fillMaxWidth().toggleable(allApps, role = Role.Checkbox, onValueChange = onAllApps)
                    .padding(vertical = 8.dp)) {
                    Checkbox(allApps, onCheckedChange = null)
                    Text(stringResource(R.string.schedules_all_apps), Modifier.padding(start = 8.dp))
                }
                if (!allApps) {
                    OutlinedTextField(query, { query = it }, label = { Text(stringResource(R.string.apps_search_hint)) }, singleLine = true)
                    LazyColumn(Modifier.heightIn(max = 320.dp)) {
                        val filtered = available.filter { it.label.contains(query, true) || it.packageName.contains(query, true) }
                        if (filtered.isEmpty()) item { Text(stringResource(R.string.apps_no_match, query), Modifier.padding(16.dp)) }
                        items(filtered, key = { it.packageName }) { app ->
                            Row(Modifier.fillMaxWidth().toggleable(app.packageName in selected, role = Role.Checkbox,
                                onValueChange = { checked -> onPackages(if (checked) selected + app.packageName else selected - app.packageName) })
                                .padding(vertical = 8.dp)) {
                                Checkbox(app.packageName in selected, onCheckedChange = null)
                                Column(Modifier.padding(start = 8.dp)) {
                                    Text(app.label)
                                    Text(app.packageName, style = MaterialTheme.typography.bodySmall)
                                }
                            }
                        }
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.ssh_key_provider_close)) } },
    )
}

private fun scheduleDays(days: Set<Int>): String = days.sorted().joinToString {
    DayOfWeek.of(it).getDisplayName(TextStyle.SHORT, Locale.getDefault())
}

@Composable
private fun scheduleTime(minute: Int): String {
    val context = LocalContext.current
    val formatter = if (DateFormat.is24HourFormat(context)) DateTimeFormatter.ofPattern("HH:mm") else
        DateTimeFormatter.ofLocalizedTime(FormatStyle.SHORT)
    return LocalTime.of(minute / 60, minute % 60).format(formatter)
}
