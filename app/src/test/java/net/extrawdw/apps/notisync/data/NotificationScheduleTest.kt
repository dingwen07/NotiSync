package net.extrawdw.apps.notisync.data

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDateTime

class NotificationScheduleTest {
    private fun rule(start: Int = 9 * 60, end: Int = 17 * 60, days: Set<Int> = setOf(1), apps: Set<String>? = null) =
        NotificationScheduleRule("rule", start, end, days, apps)

    private fun allows(rules: List<NotificationScheduleRule>, time: String, app: String = "chat") =
        notificationScheduleAllows(rules, app, LocalDateTime.parse(time))

    @Test fun noApplicableRulesAllowsAlways() {
        assertTrue(allows(emptyList(), "2026-12-07T01:00"))
        assertTrue(allows(listOf(rule(apps = setOf("mail"))), "2026-12-07T01:00"))
    }

    @Test fun startIsInclusiveAndEndIsExclusive() {
        val rules = listOf(rule())
        assertFalse(allows(rules, "2026-12-07T08:59:59.999999999"))
        assertTrue(allows(rules, "2026-12-07T09:00"))
        assertTrue(allows(rules, "2026-12-07T16:59:59.999999999"))
        assertFalse(allows(rules, "2026-12-07T17:00"))
        assertFalse(allows(rules, "2026-12-08T12:00"))
    }

    @Test fun overlappingAndSeparateWindowsFormAUnion() {
        val rules = listOf(rule(end = 12 * 60), rule(start = 11 * 60, end = 14 * 60), rule(start = 18 * 60, end = 20 * 60))
        assertTrue(allows(rules, "2026-12-07T11:30"))
        assertTrue(allows(rules, "2026-12-07T13:00"))
        assertFalse(allows(rules, "2026-12-07T14:00"))
        assertTrue(allows(rules, "2026-12-07T18:00"))
        assertFalse(allows(rules, "2026-12-07T20:00"))
    }

    @Test fun globalAndSpecificRulesBothContributeWithoutRestrictingOtherApps() {
        val specific = rule(start = 18 * 60, end = 20 * 60, apps = setOf("chat", "mail"))
        assertTrue(allows(listOf(specific), "2026-12-07T01:00", "other"))
        val rules = listOf(rule(), specific)
        assertTrue(allows(rules, "2026-12-07T10:00"))
        assertTrue(allows(rules, "2026-12-07T19:00"))
        assertTrue(allows(rules, "2026-12-07T19:00", "mail"))
        assertFalse(allows(rules, "2026-12-07T19:00", "other"))
        assertFalse(allows(rules, "2026-12-07T21:00"))
    }

    @Test fun overnightUsesStartWeekdayIncludingSundayToMonday() {
        val rules = listOf(rule(start = 22 * 60, end = 2 * 60, days = setOf(7)))
        assertFalse(allows(rules, "2026-12-06T01:00"))
        assertFalse(allows(rules, "2026-12-06T21:59"))
        assertTrue(allows(rules, "2026-12-06T22:00"))
        assertTrue(allows(rules, "2026-12-07T00:00"))
        assertTrue(allows(rules, "2026-12-07T01:59:59"))
        assertFalse(allows(rules, "2026-12-07T02:00"))
        assertFalse(allows(rules, "2026-12-07T22:00"))
    }

    @Test fun equalTimesMean24HoursFromSelectedStartDay() {
        val rules = listOf(rule(start = 9 * 60, end = 9 * 60))
        assertFalse(allows(rules, "2026-12-07T08:59"))
        assertTrue(allows(rules, "2026-12-07T09:00"))
        assertTrue(allows(rules, "2026-12-08T08:59"))
        assertFalse(allows(rules, "2026-12-08T09:00"))
    }

    @Test fun midnightEndDoesNotIncludeFollowingDay() {
        val rules = listOf(rule(start = 22 * 60, end = 0))
        assertTrue(allows(rules, "2026-12-07T23:59"))
        assertFalse(allows(rules, "2026-12-08T00:00"))
    }

    @Test fun invalidEditorValuesAreRejected() {
        for (invalid in listOf(rule(start = -1), rule(end = 1440), rule(days = emptySet()), rule(days = setOf(0)), rule(apps = emptySet()), rule(apps = setOf("")))) {
            assertFalse(invalid.isValid())
        }
        assertTrue(rule().isValid())
    }
}
