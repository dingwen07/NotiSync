package net.extrawdw.apps.notisync.ui

import android.widget.TimePicker
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.test.espresso.Espresso.onView
import androidx.test.espresso.Espresso.pressBack
import androidx.test.espresso.assertion.ViewAssertions.matches
import androidx.test.espresso.matcher.RootMatchers.isDialog
import androidx.test.espresso.matcher.ViewMatchers.isAssignableFrom
import androidx.test.espresso.matcher.ViewMatchers.isDisplayed
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.time.DayOfWeek
import java.time.format.TextStyle
import java.util.Locale
import net.extrawdw.apps.notisync.R
import net.extrawdw.apps.notisync.data.NotificationScheduleRule
import net.extrawdw.apps.notisync.ui.theme.NotiSyncTheme
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class NotificationScheduleEditorTest {
    @get:Rule val compose = createComposeRule()
    private val originalLocale = Locale.getDefault()
    @After fun restoreLocale() { Locale.setDefault(originalLocale) }

    private fun text(id: Int) = InstrumentationRegistry.getInstrumentation().targetContext.getString(id)

    @Test fun chipsFitNormalScreen() = checkChipLayout(360, 1f, Locale.US)

    @Test fun chipsFitDarkTheme() = checkChipLayout(360, 1f, Locale.US, darkTheme = true)

    @Test fun chipsFitSmallScreenWithLongLocalizedLabels() = checkChipLayout(320, 1.3f, Locale.FRANCE)

    @Test fun chipsFitSmallScreenWithLargeArabicLabels() = checkChipLayout(320, 2f, Locale.forLanguageTag("ar"))

    private fun checkChipLayout(screenWidthDp: Int, fontScale: Float, locale: Locale, darkTheme: Boolean = false) {
        Locale.setDefault(locale)
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        compose.setContent {
            // Dialogs use a separate window; change its density to exercise narrow dp widths too.
            val screenWidthPx = context.resources.displayMetrics.widthPixels
            CompositionLocalProvider(
                LocalDensity provides Density(screenWidthPx / screenWidthDp.toFloat(), fontScale),
                LocalLayoutDirection provides if (locale.language == "ar") LayoutDirection.Rtl else LayoutDirection.Ltr,
            ) {
                NotiSyncTheme(darkTheme = darkTheme) {
                    NotificationScheduleEditor(null, emptyList(), onDismiss = {}, onSave = {})
                }
            }
        }
        val start = compose.onNode(hasText("Start:", substring = true))
        val end = compose.onNode(hasText("End:", substring = true))
        start.assertIsDisplayed().assertIsEnabled()
        end.assertIsDisplayed().assertIsEnabled()
        val startBounds = start.getUnclippedBoundsInRoot()
        val endBounds = end.getUnclippedBoundsInRoot()
        assertEquals((startBounds.right - startBounds.left).value, (endBounds.right - endBounds.left).value, 1f)
        assertEquals(startBounds.top.value, endBounds.top.value, 1f)
        assertEquals(startBounds.bottom.value, endBounds.bottom.value, 1f)
        assertTrue(startBounds.right <= endBounds.left || endBounds.right <= startBounds.left)
        assertTrue((startBounds.bottom - startBounds.top) >= 48.dp)

        val bounds = DayOfWeek.values().map { day ->
            val chip = compose.onNodeWithContentDescription(day.getDisplayName(TextStyle.FULL, locale))
            chip.performScrollTo().assertIsDisplayed().assertIsSelected().assertIsEnabled()
            val rect = chip.getUnclippedBoundsInRoot()
            assertTrue((rect.right - rect.left) >= 48.dp)
            assertTrue((rect.bottom - rect.top) >= 48.dp)
            val layouts = mutableListOf<TextLayoutResult>()
            compose.onNodeWithText(day.getDisplayName(TextStyle.SHORT, locale), useUnmergedTree = true)
                .performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(layouts) }
            assertTrue("Weekday label must fit: $day ($locale)", layouts.isNotEmpty() && layouts.none { it.hasVisualOverflow })
            rect
        }
        bounds.forEach { assertEquals((bounds.first().right - bounds.first().left).value, (it.right - it.left).value, 1f) }
        // Read all rows at the same scroll offset, including any offscreen chips.
        val rows = DayOfWeek.values().map { day ->
            compose.onNodeWithContentDescription(day.getDisplayName(TextStyle.FULL, locale))
                .getUnclippedBoundsInRoot()
        }.groupBy { it.top }.toSortedMap(compareBy { it.value }).values.toList()
        assertTrue("Exercise multiple weekday rows", rows.size > 1)
        rows.zipWithNext().forEach { (upper, lower) ->
            assertTrue("Weekday rows need a visible gap", lower.minOf { it.top } - upper.maxOf { it.bottom } >= 7.5.dp)
        }
        if (fontScale < 2f) {
            assertTrue("Exercise an incomplete final row", bounds.last().left < bounds.maxOf { it.left })
        }
        bounds.forEach {
            assertTrue(it.left >= minOf(startBounds.left, endBounds.left) &&
                it.right <= maxOf(startBounds.right, endBounds.right) + 1.dp)
        }
    }

    @Test fun bothTimeButtonsOpenTimePickerAndSavingDisablesChips() {
        var saving by androidx.compose.runtime.mutableStateOf(false)
        compose.setContent {
            NotiSyncTheme {
                NotificationScheduleEditor(null, emptyList(), saving = saving, onDismiss = {}, onSave = {})
            }
        }
        listOf("Start:", "End:").forEach { label ->
            compose.onNode(hasText(label, substring = true)).performClick()
            onView(isAssignableFrom(TimePicker::class.java)).inRoot(isDialog()).check(matches(isDisplayed()))
            pressBack()
        }
        compose.runOnIdle { saving = true }
        listOf("Start:", "End:").forEach { label ->
            compose.onNode(hasText(label, substring = true)).assertIsNotEnabled()
        }
        DayOfWeek.values().forEach { day ->
            compose.onNodeWithContentDescription(day.getDisplayName(TextStyle.FULL, Locale.getDefault()))
                .performScrollTo().assertIsNotEnabled().assertIsSelected()
        }
    }

    @Test fun newScheduleDefaultsToAllAppsEveryDayAndRequiresAWeekday() {
        var saved: NotificationScheduleRule? = null
        compose.setContent {
            NotiSyncTheme {
                NotificationScheduleEditor(null, emptyList(), onDismiss = {}, onSave = { saved = it })
            }
        }
        compose.onNodeWithText(text(R.string.action_save)).assertIsEnabled()
        compose.onNodeWithText("The start is included; sending stops at the end time.").assertDoesNotExist()
        compose.onNodeWithText(text(R.string.schedules_full_day)).assertDoesNotExist()
        compose.onNodeWithText(text(R.string.schedules_overnight)).assertDoesNotExist()
        DayOfWeek.values().forEach {
            compose.onNodeWithContentDescription(it.getDisplayName(TextStyle.FULL, Locale.getDefault()))
                .performScrollTo().performClick()
        }
        compose.onNodeWithText(text(R.string.action_save)).assertIsNotEnabled()
        compose.onNodeWithContentDescription(DayOfWeek.MONDAY.getDisplayName(TextStyle.FULL, Locale.getDefault()))
            .performScrollTo().performClick()
        compose.onNodeWithText(text(R.string.action_save)).performClick()
        compose.runOnIdle {
            val actual = requireNotNull(saved)
            assertEquals(setOf(1), actual.weekdays)
            assertEquals(540, actual.startMinute)
            assertEquals(1020, actual.endMinute)
            assertNull(actual.packages)
        }
    }

    @Test fun advancedPickerSavesSpecificAppsWithoutChangingOtherRuleFields() {
        val initial = NotificationScheduleRule("existing", 1320, 120, setOf(5), setOf("mail"))
        var saved: NotificationScheduleRule? = null
        compose.setContent {
            NotiSyncTheme {
                NotificationScheduleEditor(initial,
                    listOf(InstalledApp("mail", "Mail", null), InstalledApp("chat", "Chat", null)),
                    onDismiss = {}, onSave = { saved = it })
            }
        }
        compose.onNodeWithText(text(R.string.schedules_overnight)).performScrollTo().assertIsDisplayed()
        compose.onNodeWithText(text(R.string.schedules_advanced_apps)).performScrollTo().performClick()
        compose.onNodeWithText("Mail").performClick()
        compose.onNodeWithText("Chat").performClick()
        compose.onNodeWithText(text(R.string.ssh_key_provider_close)).performClick()
        compose.onNodeWithText(text(R.string.action_save)).performClick()
        compose.runOnIdle { assertEquals(initial.copy(packages = setOf("chat")), saved) }
    }

    @Test fun equalTimesKeepFullDayHint() {
        compose.setContent {
            NotiSyncTheme {
                NotificationScheduleEditor(NotificationScheduleRule("full-day", 540, 540, setOf(1), null),
                    emptyList(), onDismiss = {}, onSave = {})
            }
        }
        compose.onNodeWithText(text(R.string.schedules_full_day)).performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("The start is included; sending stops at the end time.").assertDoesNotExist()
    }
}
