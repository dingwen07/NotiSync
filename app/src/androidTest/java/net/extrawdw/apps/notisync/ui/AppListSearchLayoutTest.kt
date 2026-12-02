package net.extrawdw.apps.notisync.ui

import android.graphics.Insets as PlatformInsets
import android.graphics.Rect
import android.view.DisplayCutout
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.WindowInsets as LayoutInsets
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.text.input.rememberTextFieldState
import androidx.compose.material3.Text
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.DeviceConfigurationOverride
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.WindowInsets
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.click
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.unit.dp
import androidx.core.graphics.Insets
import androidx.core.view.DisplayCutoutCompat
import androidx.core.view.WindowInsetsCompat
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import net.extrawdw.apps.notisync.AppStartupStage
import net.extrawdw.apps.notisync.NotiSyncApp
import net.extrawdw.apps.notisync.R
import net.extrawdw.apps.notisync.ui.theme.NotiSyncTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class AppListSearchLayoutTest {
    @get:Rule val compose = createComposeRule()

    @Test
    fun landscapeCornerCameraUsesVerticalClearanceAndSideObstructionsKeepTheirWidth() {
        val bars = PlatformInsets.of(0, 140, 0, 55)
        fun checkCutout(left: Rect?, right: Rect?, expected: LayoutInsets) {
            val safe = PlatformInsets.of(left?.width() ?: 0, 0, right?.width() ?: 0, 0)
            val cutout = DisplayCutout(safe, left, null, right, null, PlatformInsets.NONE)
            assertEquals(expected, paneWindowInsets(1672, bars, cutout))
        }
        checkCutout(null, Rect(2224, 0, 2364, 164), LayoutInsets(top = 164, bottom = 55))
        checkCutout(Rect(0, 1508, 140, 1672), null, LayoutInsets(top = 140, bottom = 164))
        checkCutout(Rect(0, 700, 140, 860), null, LayoutInsets(left = 140, top = 140, bottom = 55))
    }

    @Test
    fun openingKeyboardKeepsSearchSortAndSwitchAlignedInTheFullAppList() {
        val app = ApplicationProvider.getApplicationContext<NotiSyncApp>()
        compose.waitUntil(15_000) { app.startupState.value.stage == AppStartupStage.READY }
        var keyboardVisible by mutableStateOf(false)
        compose.setContent {
            val density = LocalDensity.current
            // The unfolded device has a 140 px corner cutout at 440 dpi. The window bounds
            // stay the same when IME dispatch introduces its horizontal inset.
            val side = with(density) { 51.dp.roundToPx() }
            val bottom = if (keyboardVisible) with(density) { 230.dp.roundToPx() } else 0
            val keyboard = WindowInsetsCompat.Type.ime()
            val insets = WindowInsetsCompat.Builder()
                .setDisplayCutout(if (keyboardVisible) DisplayCutoutCompat(Rect(0, 0, side, 0), emptyList()) else null)
                .setInsets(keyboard, Insets.of(0, 0, 0, bottom))
                .setVisible(keyboard, keyboardVisible)
                .build()
            DeviceConfigurationOverride(DeviceConfigurationOverride.WindowInsets(insets)) {
                NotiSyncTheme {
                    Box(Modifier.padding(start = 96.dp)) {
                        AppsScreen(PermissionState(listenerEnabled = true), onOpenListenerSettings = {})
                    }
                }
            }
        }
        val switches = compose.onAllNodes(SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Switch))
        compose.waitUntil(10_000) { switches.fetchSemanticsNodes().isNotEmpty() }
        val field = compose.onNode(hasSetTextAction())
        val sort = compose.onNodeWithContentDescription(app.getString(R.string.apps_sort_menu))
        fun rightEdges() = listOf(field, sort, switches[0]).map { it.getUnclippedBoundsInRoot().right }
        val before = rightEdges()
        field.performTouchInput { click() }
        compose.runOnIdle { keyboardVisible = true }
        assertEquals(before, rightEdges())
        field.assertIsFocused()
        compose.runOnIdle { keyboardVisible = false }
        assertEquals(before, rightEdges())
    }

    @Test
    fun inlineSearchFollowsPaneAndStaysEditableAcrossKeyboardInsets() {
        var selected by mutableStateOf<String?>(null)
        var keyboardVisible by mutableStateOf(false)
        var compactWindow by mutableStateOf(false)
        compose.setContent {
            val density = LocalDensity.current
            val sideBar = Insets.of(0, 0, with(density) { 48.dp.roundToPx() }, 0)
            val ime = Insets.of(0, 0, 0, with(density) { 240.dp.roundToPx() })
            val bars = WindowInsetsCompat.Type.navigationBars()
            val keyboard = WindowInsetsCompat.Type.ime()
            val insets = WindowInsetsCompat.Builder()
                .setInsetsIgnoringVisibility(bars, sideBar)
                .setInsets(bars, if (keyboardVisible) sideBar else Insets.NONE)
                .setVisible(bars, keyboardVisible)
                .setInsets(keyboard, if (keyboardVisible) ime else Insets.NONE)
                .setVisible(keyboard, keyboardVisible)
                .build()
            DeviceConfigurationOverride(DeviceConfigurationOverride.WindowInsets(insets)) {
                NotiSyncTheme {
                    val query = rememberTextFieldState()
                    AdaptiveDetailLayout(
                        selectedKey = selected,
                        detailState = Unit,
                        modifier = Modifier.padding(start = 96.dp)
                            .then(if (compactWindow) Modifier.width(400.dp) else Modifier.fillMaxWidth()),
                        onDismiss = { selected = null },
                        detail = { AdaptiveDetailSheet(onDismissRequest = {}) { Text("Details") } },
                    ) { supportsTwoPanes ->
                        AppListScaffold(
                            title = "Apps",
                            supportsTwoPanes = supportsTwoPanes,
                            searchBar = { modifier, compact ->
                                AppListSearchBar(
                                    state = query,
                                    placeholder = "Search",
                                    mode = AppListMode.NAME,
                                    onModeChange = {},
                                    allEnabled = false,
                                    canToggleAll = false,
                                    onToggleAll = {},
                                    modifier = modifier,
                                    compact = compact,
                                )
                            },
                        ) { padding, search ->
                            Column(Modifier.padding(padding)) { search() }
                        }
                    }
                }
            }
        }
        val field = compose.onNode(hasSetTextAction())
        val full = field.getUnclippedBoundsInRoot()
        field.performTouchInput { click() }
        compose.runOnIdle { keyboardVisible = true }
        assertEquals(full, field.getUnclippedBoundsInRoot())
        field.performTextInput("ca")
        compose.runOnIdle { keyboardVisible = false }

        compose.mainClock.autoAdvance = false
        compose.runOnIdle { selected = "app" }
        compose.mainClock.advanceTimeBy(100)
        val moving = field.getUnclippedBoundsInRoot()
        compose.mainClock.autoAdvance = true
        compose.waitForIdle()
        val split = field.getUnclippedBoundsInRoot()
        assertTrue("Search bounds: $full -> $moving -> $split", split.right < moving.right && moving.right < full.right)
        assertEquals(full.top, moving.top)
        assertEquals(full.top, split.top)

        field.performTouchInput { click() }
        compose.runOnIdle { keyboardVisible = true }
        compose.onNodeWithTag("detail-pane-divider").assertIsDisplayed()
        assertEquals(split, field.getUnclippedBoundsInRoot())
        field.assertIsFocused().performTextInput("l")
        field.assertTextContains("cal")
        compose.runOnIdle { keyboardVisible = false }
        compose.onNodeWithTag("detail-pane-divider").assertIsDisplayed()
        compose.runOnIdle { selected = null }
        assertEquals(full, field.getUnclippedBoundsInRoot())
        compose.runOnIdle { compactWindow = true }
        assertTrue("Compact search has its own row", field.getUnclippedBoundsInRoot().top > full.bottom)
        field.assertTextContains("cal")
    }
}
