package net.extrawdw.apps.notisync.ui

import android.content.Context
import android.text.format.DateFormat
import android.view.View
import android.widget.TimePicker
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
import net.extrawdw.apps.notisync.data.QuietHoursWindow
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import java.util.Calendar

class QuietHoursWindowEditorTest {
    @get:Rule val compose = createComposeRule()

    @Test fun savesFridayEveningThroughSaturdayMorningAsOneWindow() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val friday = QuietHoursWindow(22 * 60, 23 * 60, setOf(5))
        var saved: QuietHoursWindow? = null
        compose.setContent { QuietHoursWindowEditor(friday, onSave = { saved = it }, onDelete = null, onDismiss = {}) }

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
        compose.runOnIdle { assertEquals(friday.copy(endMinute = 7 * 60), saved) }
    }
}
