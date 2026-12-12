package net.extrawdw.apps.notisync.ui

import android.content.Context
import android.text.format.DateFormat
import android.view.View
import android.widget.TimePicker
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.core.app.ApplicationProvider
import androidx.test.espresso.Espresso.onView
import androidx.test.espresso.UiController
import androidx.test.espresso.ViewAction
import androidx.test.espresso.action.ViewActions.click
import androidx.test.espresso.matcher.ViewMatchers.isAssignableFrom
import androidx.test.espresso.matcher.ViewMatchers.withId
import net.extrawdw.apps.notisync.R
import net.extrawdw.apps.notisync.data.QuietHoursDirection
import net.extrawdw.apps.notisync.data.QuietHoursOverride
import net.extrawdw.apps.notisync.data.QuietHoursOverrideMode
import net.extrawdw.apps.notisync.data.QuietHoursWindow
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import java.time.DayOfWeek
import java.time.format.TextStyle
import java.util.Calendar

class QuietHoursWindowEditorTest {
    @get:Rule val compose = createComposeRule()

    @Test fun includingGlobalHoursKeepsCustomEditsAcrossModeChanges() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val friday = QuietHoursWindow(22 * 60, 7 * 60, setOf(5))
        val initial = QuietHoursOverride(QuietHoursOverrideMode.CUSTOM, listOf(friday, QuietHoursWindow()))
        var saved: QuietHoursOverride? = null
        compose.setContent {
            QuietHoursOverrideDialog(
                title = context.getString(R.string.quiet_hours_title),
                override = initial,
                onSave = { saved = it },
                onDismiss = {},
            )
        }
        val custom = compose.onNodeWithText(context.getString(R.string.quiet_hours_custom))
        val includeGlobal = compose.onNodeWithText(context.getString(R.string.quiet_hours_include_global))
        val everyDay = compose.onNodeWithText(context.getString(R.string.quiet_hours_every_day))
        custom.assertIsSelected()
        includeGlobal.assertIsOff().performClick().assertIsOn()
        everyDay.performClick()
        compose.onNodeWithText(context.getString(R.string.quiet_hours_delete)).performClick()
        compose.onNodeWithText(context.getString(R.string.quiet_hours_off)).performClick()
        includeGlobal.assertDoesNotExist()
        custom.performClick().assertIsSelected()
        everyDay.assertDoesNotExist()
        includeGlobal.assertIsOn()
        compose.onNodeWithText(context.getString(R.string.action_save)).performClick()
        compose.runOnIdle {
            assertEquals(initial.copy(windows = listOf(friday), includeGlobal = true), saved)
        }
    }

    @Test fun repeatedDeleteDuringExitCommitsOnlyOnce() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        var deletes = 0
        compose.setContent {
            QuietHoursWindowEditor(QuietHoursWindow(), global = true,
                onSave = { error("Unexpected save") }, onDelete = { deletes++ }, onDismiss = {})
        }
        val button = compose.onNodeWithText(context.getString(R.string.quiet_hours_delete))
        // Invoke the same action twice before Compose can recompose the enabled state.
        val click = requireNotNull(button.fetchSemanticsNode().config[SemanticsActions.OnClick].action)
        compose.runOnIdle {
            click()
            click()
            assertEquals(1, deletes)
        }
    }

    @Test fun newGlobalWindowStartsSendingOnlyAndSwitchesWhenLastDirectionIsUnchecked() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        compose.setContent { QuietHoursGlobalDialog(emptyList(), onSave = {}, onDismiss = {}) }
        compose.onNodeWithText(context.getString(R.string.quiet_hours_add)).performClick()
        val sending = compose.onNodeWithText(context.getString(R.string.quiet_hours_sending))
        val receiving = compose.onNodeWithText(context.getString(R.string.quiet_hours_receiving))
        receiving.assertIsOff()
        sending.assertIsOn().performClick().assertIsOff()
        receiving.assertIsOn().performClick().assertIsOff()
        sending.assertIsOn()
    }

    @Test fun editingExistingGlobalWindowKeepsBothDirections() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val window = QuietHoursWindow(direction = QuietHoursDirection.BOTH)
        compose.setContent { QuietHoursGlobalDialog(listOf(window), onSave = {}, onDismiss = {}) }
        compose.onNodeWithText(context.getString(R.string.quiet_hours_every_day), substring = true).performClick()
        val receiving = compose.onNodeWithText(context.getString(R.string.quiet_hours_receiving))
        receiving.assertIsOn()
        compose.onNodeWithText(context.getString(R.string.quiet_hours_sending)).assertIsOn().performClick().assertIsOff()
        receiving.assertIsOn()
    }

    @Test fun weekdaysShareOneRowAndSaveIndependently() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val locale = context.resources.configuration.locales[0]
        var saved: QuietHoursWindow? = null
        compose.setContent {
            QuietHoursWindowEditor(QuietHoursWindow(), global = true, onSave = { saved = it },
                onDelete = null, onDismiss = {})
        }
        val nodes = DayOfWeek.entries.map {
            compose.onNodeWithContentDescription(it.getDisplayName(TextStyle.FULL, locale)).assertIsOn()
        }
        assertEquals(1, nodes.map { it.fetchSemanticsNode().boundsInRoot.top }.distinct().size)
        nodes.takeLast(2).forEach { it.performClick().assertIsOff() }
        compose.onNodeWithText(context.getString(R.string.quiet_hours_receiving)).performClick()
        compose.onNodeWithText(context.getString(R.string.action_save)).performClick()
        compose.runOnIdle {
            assertEquals((1..5).toSet(), saved?.weekdays)
            assertEquals(QuietHoursDirection.BOTH, saved?.direction)
        }
    }

    @Test fun savesFridayEveningThroughSaturdayMorningAsOneWindow() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val friday = QuietHoursWindow(22 * 60, 23 * 60, setOf(5))
        var saved: QuietHoursWindow? = null
        compose.setContent { QuietHoursWindowEditor(friday, global = true, onSave = { saved = it }, onDelete = null, onDismiss = {}) }

        compose.onNodeWithText(context.getString(R.string.quiet_hours_sending)).performClick()
        val endTime = Calendar.getInstance().apply {
            set(Calendar.HOUR_OF_DAY, 23)
            set(Calendar.MINUTE, 0)
        }
        compose.onNodeWithText(DateFormat.getTimeFormat(context).format(endTime.time)).performClick()
        onView(isAssignableFrom(TimePicker::class.java)).perform(object : ViewAction {
            override fun getConstraints() = isAssignableFrom(TimePicker::class.java)
            override fun getDescription() = "Choose 07:00"
            override fun perform(controller: UiController, view: View) {
                (view as TimePicker).hour = 7
                view.minute = 0
            }
        })
        onView(withId(android.R.id.button1)).perform(click())
        compose.onNodeWithText(context.getString(R.string.action_save)).performClick()
        compose.runOnIdle { assertEquals(friday.copy(endMinute = 7 * 60, direction = QuietHoursDirection.RECEIVING), saved) }
    }
}
