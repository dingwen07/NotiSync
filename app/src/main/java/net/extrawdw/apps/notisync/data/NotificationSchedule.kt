package net.extrawdw.apps.notisync.data

import kotlinx.serialization.Serializable
import java.time.LocalDateTime

/** Local recurring window. Weekdays use ISO values (Monday = 1); null packages means all apps. */
@Serializable
data class NotificationScheduleRule(
    val id: String,
    val startMinute: Int = 9 * 60,
    val endMinute: Int = 17 * 60,
    val weekdays: Set<Int> = (1..7).toSet(),
    val packages: Set<String>? = null,
) {
    fun isValid(): Boolean = id.isNotBlank() && startMinute in 0..1439 && endMinute in 0..1439 &&
        weekdays.isNotEmpty() && weekdays.all { it in 1..7 } &&
        (packages == null || (packages.isNotEmpty() && packages.all { it.isNotBlank() }))

    fun isActive(at: LocalDateTime): Boolean {
        val minute = at.hour * 60 + at.minute
        val day = at.dayOfWeek.value
        return if (startMinute < endMinute) {
            day in weekdays && minute >= startMinute && minute < endMinute
        } else {
            // Overnight (including a full 24 hours when times match) belongs to its start weekday.
            (minute >= startMinute && day in weekdays) ||
                (minute < endMinute && at.minusDays(1).dayOfWeek.value in weekdays)
        }
    }
}

fun notificationScheduleAllows(
    rules: List<NotificationScheduleRule>,
    packageName: String,
    at: LocalDateTime,
): Boolean {
    val applicable = rules.filter { it.packages == null || packageName in it.packages }
    return applicable.isEmpty() || applicable.any { it.isActive(at) }
}
