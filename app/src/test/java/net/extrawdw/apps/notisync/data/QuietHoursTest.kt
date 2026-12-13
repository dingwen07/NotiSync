package net.extrawdw.apps.notisync.data

import net.extrawdw.apps.notisync.domain.QuietHoursPolicy
import net.extrawdw.notisync.protocol.CapturedNotification
import net.extrawdw.notisync.protocol.ClientId
import net.extrawdw.notisync.protocol.OriginPlatform
import org.junit.Assert.assertEquals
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

    @Test fun eitherEndpointCanQuietDeliveryAtItsOwnLocalTime() {
        var now = monday
        for (direction in QuietHoursDirection.entries) {
            val policy = QuietHoursPolicy(
                globalWindows = { listOf(QuietHoursWindow(22 * 60, 7 * 60, setOf(7), direction)) },
                localTime = { now },
            )
            now = monday
            val sent = policy.atCapture(notification)
            assertEquals(direction != QuietHoursDirection.RECEIVING, sent.quietDelivery)
            assertEquals(direction != QuietHoursDirection.SENDING, policy.atReceipt(notification).quietDelivery)
            assertTrue(policy.atReceipt(sent).quietDelivery)
            now = monday.withHour(7)
            assertEquals(sent, policy.atReceipt(sent))
            assertFalse(policy.atCapture(notification).quietDelivery)
            assertFalse(policy.atReceipt(notification).quietDelivery)
        }
    }

    @Test fun sendingOverridesCannotDisableReceivingOrChangeTheForwardedCopy() {
        val off = QuietHoursOverride(QuietHoursOverrideMode.OFF)
        val policy = QuietHoursPolicy(
            globalWindows = { listOf(QuietHoursWindow(direction = QuietHoursDirection.BOTH)) },
            appOverride = { off }, ancsOverride = { off }, localTime = { monday },
        )
        for (origin in OriginPlatform.entries) {
            val outgoing = policy.atCapture(notification.copy(originPlatform = origin))
            assertTrue(policy.atReceipt(outgoing).quietDelivery)
            assertFalse(outgoing.quietDelivery)
        }
    }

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

    @Test fun combinedScheduleMatchesEitherSendingScheduleAndTracksGlobalEdits() {
        var now = monday
        var globals = listOf(
            QuietHoursWindow(22 * 60, 7 * 60, setOf(7), QuietHoursDirection.BOTH),
            QuietHoursWindow(8 * 60, 10 * 60, direction = QuietHoursDirection.RECEIVING),
        )
        val lunch = QuietHoursWindow(12 * 60, 13 * 60)
        var combined = QuietHoursOverride(QuietHoursOverrideMode.CUSTOM, listOf(lunch), includeGlobal = true)
        val policy = QuietHoursPolicy(
            globalWindows = { globals }, appOverride = { combined }, ancsOverride = { combined }, localTime = { now },
        )
        for (origin in OriginPlatform.entries) {
            val capture = notification.copy(originPlatform = origin)
            fun quietAt(hour: Int): Boolean {
                now = monday.withHour(hour)
                return policy.atCapture(capture).quietDelivery
            }
            assertTrue(quietAt(2))
            assertFalse(quietAt(9))
            assertTrue(policy.atReceipt(capture).quietDelivery)
            assertTrue(quietAt(12))
            assertFalse(policy.atReceipt(capture).quietDelivery)
            assertFalse(quietAt(13))
        }

        globals = listOf(QuietHoursWindow(13 * 60, 14 * 60))
        combined = combined.copy(windows = emptyList())
        now = monday.withHour(13)
        assertTrue(policy.atCapture(notification).quietDelivery)
        now = monday
        assertFalse(policy.atCapture(notification).quietDelivery)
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
