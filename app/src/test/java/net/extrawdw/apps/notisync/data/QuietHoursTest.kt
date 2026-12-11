package net.extrawdw.apps.notisync.data

import net.extrawdw.apps.notisync.domain.QuietHoursPolicy
import net.extrawdw.notisync.protocol.CapturedNotification
import net.extrawdw.notisync.protocol.ClientId
import net.extrawdw.notisync.protocol.OriginPlatform
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDateTime

class QuietHoursTest {
    private val monday = LocalDateTime.of(2026, 12, 7, 2, 0)
    private val global = listOf(QuietHoursWindow())

    @Test fun validatesRangesAndStartDays() {
        val valid = listOf(
            QuietHoursWindow(0, 1440),
            QuietHoursWindow(20 * 60, 1440),
            QuietHoursWindow(0, 1),
            QuietHoursWindow(1439, 1440),
            QuietHoursWindow(20 * 60, 4 * 60),
        )
        valid.forEach { assertTrue(it.toString(), it.isValid()) }
        val invalid = listOf(
            QuietHoursWindow(-1, 60),
            QuietHoursWindow(1440, 1440), QuietHoursWindow(0, 0),
            QuietHoursWindow(0, 1441), QuietHoursWindow(60, 60),
            QuietHoursWindow(weekdays = emptySet()),
            QuietHoursWindow(weekdays = setOf(0, 1)),
            QuietHoursWindow(weekdays = setOf(7, 8)),
        )
        invalid.forEach { assertFalse(it.toString(), it.isValid()) }
    }

    @Test fun overnightWindowUsesTheSelectedStartDayAcrossMidnightAndWeekBoundaries() {
        val friday = monday.plusDays(4).withHour(22)
        val window = QuietHoursWindow(22 * 60, 7 * 60, setOf(5, 7))
        for (start in listOf(friday, friday.plusDays(2))) {
            assertFalse(window.isActive(start.withHour(6)))
            assertFalse(window.isActive(start.minusMinutes(1)))
            assertTrue(window.isActive(start))
            assertTrue(window.isActive(start.plusHours(2)))
            assertTrue(window.isActive(start.plusHours(9).minusNanos(1)))
            assertFalse(window.isActive(start.plusHours(9)))
            assertFalse(window.isActive(start.plusDays(1)))
        }
    }

    @Test fun includesStartExcludesEndAndUsesSelectedCalendarDay() {
        val window = QuietHoursWindow(120, 180, setOf(1))
        assertFalse(window.isActive(monday.minusMinutes(1)))
        assertTrue(window.isActive(monday))
        assertTrue(window.isActive(monday.plusMinutes(59).plusSeconds(59)))
        assertFalse(window.isActive(monday.plusHours(1)))
        assertFalse(window.isActive(monday.plusDays(1)))
        val fullDay = QuietHoursWindow(0, 1440, setOf(1))
        assertTrue(fullDay.isActive(monday.toLocalDate().atStartOfDay()))
        assertTrue(fullDay.isActive(monday.withHour(23).withMinute(59)))
        assertFalse(fullDay.isActive(monday.plusDays(1).toLocalDate().atStartOfDay()))
    }

    private val notification = CapturedNotification(sourceClientId = ClientId("source"), sourceKey = "key",
        packageName = "com.example", appLabel = "Example", postTime = 0)

    @Test fun androidPerAppOverridesGlobalWithoutUsingAncsOverride() {
        val off = QuietHoursOverride(QuietHoursOverrideMode.OFF)
        fun active(app: QuietHoursOverride?, windows: List<QuietHoursWindow> = global) = QuietHoursPolicy(
            globalWindows = { windows }, ancsOverride = { error("ANCS lookup for Android capture") },
            appOverride = { pkg -> check(pkg == notification.packageName); app }, localTime = { monday },
        ).atCapture(notification).quietDelivery
        assertTrue(active(null))
        assertTrue(active(QuietHoursOverride()))
        assertFalse(active(off))
        assertFalse(active(QuietHoursOverride(QuietHoursOverrideMode.CUSTOM,
            listOf(QuietHoursWindow(720, 780)))))
        assertFalse(active(QuietHoursOverride(QuietHoursOverrideMode.CUSTOM)))
        assertTrue(active(QuietHoursOverride(QuietHoursOverrideMode.CUSTOM, global), emptyList()))
    }

    @Test fun ancsOverridesGlobalWithoutLookingUpTheAndroidApp() {
        val ancsNotification = notification.copy(originPlatform = OriginPlatform.IOS_ANCS)
        fun active(ancs: QuietHoursOverride, windows: List<QuietHoursWindow> = global) = QuietHoursPolicy(
            globalWindows = { windows }, ancsOverride = { ancs },
            appOverride = { error("Android app lookup for ANCS capture") }, localTime = { monday },
        ).atCapture(ancsNotification).quietDelivery
        assertTrue(active(QuietHoursOverride()))
        assertFalse(active(QuietHoursOverride(QuietHoursOverrideMode.OFF)))
        assertFalse(active(QuietHoursOverride(QuietHoursOverrideMode.CUSTOM,
            listOf(QuietHoursWindow(720, 780)))))
        assertTrue(active(QuietHoursOverride(QuietHoursOverrideMode.CUSTOM, global), emptyList()))
    }
}
