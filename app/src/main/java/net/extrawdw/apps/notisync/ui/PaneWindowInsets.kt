package net.extrawdw.apps.notisync.ui

import android.graphics.Insets
import android.graphics.Rect
import android.view.DisplayCutout
import android.view.WindowInsets.Type
import android.view.WindowManager
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalWindowInfo

internal val LocalPaneWindowInsets = staticCompositionLocalOf<WindowInsets?> { null }

@Composable
internal fun rememberPaneWindowInsets(): WindowInsets {
    LocalPaneWindowInsets.current?.let { return it }
    val context = LocalContext.current
    // View insets can report a different cutout during an IME animation. Window metrics
    // describe the space allocated to the activity and update on rotation or resize.
    return remember(context, LocalConfiguration.current, LocalWindowInfo.current.containerSize, context.display.rotation) {
        val metrics = context.getSystemService(WindowManager::class.java).currentWindowMetrics
        val insets = metrics.windowInsets
        paneWindowInsets(
            metrics.bounds.height(),
            insets.getInsetsIgnoringVisibility(Type.systemBars()),
            insets.displayCutout,
        )
    }
}

internal fun paneWindowInsets(height: Int, bars: Insets, cutout: DisplayCutout?): WindowInsets {
    if (cutout == null) return WindowInsets(bars.left, bars.top, bars.right, bars.bottom)
    var top = maxOf(bars.top, cutout.safeInsetTop)
    var bottom = maxOf(bars.bottom, cutout.safeInsetBottom)
    // Android can assign a corner camera to a side. Clear its short vertical extent
    // with the header or bottom inset instead of reserving a blank column the full height.
    fun sideInset(bounds: Rect, safeInset: Int): Int = when {
        bounds.isEmpty -> safeInset
        bounds.top == 0 && bounds.bottom < height -> {
            top = maxOf(top, bounds.bottom)
            0
        }
        bounds.bottom == height && bounds.top > 0 -> {
            bottom = maxOf(bottom, height - bounds.top)
            0
        }
        else -> safeInset
    }
    val left = maxOf(bars.left, cutout.waterfallInsets.left, sideInset(cutout.boundingRectLeft, cutout.safeInsetLeft))
    val right = maxOf(bars.right, cutout.waterfallInsets.right, sideInset(cutout.boundingRectRight, cutout.safeInsetRight))
    return WindowInsets(left, top, right, bottom)
}

@Composable
internal fun Modifier.horizontalPanePadding(): Modifier =
    windowInsetsPadding(rememberPaneWindowInsets().only(WindowInsetsSides.Horizontal))
        // The region owns horizontal safety. Descendant app bars and lists should not
        // add the platform's full-height corner inset again.
        .consumeWindowInsets(WindowInsets.safeDrawing.only(WindowInsetsSides.Horizontal))
