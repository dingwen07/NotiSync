package net.extrawdw.apps.notisync.data

import kotlinx.serialization.Serializable
import java.time.LocalDateTime

@Serializable
data class QuietHoursWindow(
    val startMinute: Int = 0,
    /** Midnight at the end of the selected day is minute 1440. */
    val endMinute: Int = 7 * 60,
    /** ISO weekdays on which this window starts. */
    val weekdays: Set<Int> = (1..7).toSet(),
) {
    val crossesMidnight: Boolean get() = endMinute < startMinute

    /** Persisted windows are validated when read; the editor validates input before saving. */
    fun isValid(): Boolean = startMinute in 0..1439 &&
        endMinute in 1..1440 && startMinute != endMinute &&
        weekdays.isNotEmpty() && weekdays.all { it in 1..7 }

    fun isActive(at: LocalDateTime): Boolean {
        val minute = at.hour * 60 + at.minute
        val day = at.dayOfWeek
        if (crossesMidnight) {
            return (day.value in weekdays && minute >= startMinute) ||
                (day.minus(1).value in weekdays && minute < endMinute)
        }
        return day.value in weekdays && minute in startMinute until endMinute
    }
}

@Serializable
enum class QuietHoursOverrideMode { INHERIT_GLOBAL, OFF, CUSTOM }

@Serializable
data class QuietHoursOverride(
    val mode: QuietHoursOverrideMode = QuietHoursOverrideMode.INHERIT_GLOBAL,
    val windows: List<QuietHoursWindow> = emptyList(),
)

@Serializable
enum class QuietDeliveryBehavior { SILENT, SUPPRESS }
