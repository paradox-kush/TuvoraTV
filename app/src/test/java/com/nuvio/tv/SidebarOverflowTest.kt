package com.nuvio.tv

import android.app.Application
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Home
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.unit.dp
import com.nuvio.tv.ui.theme.NuvioTheme
import dev.chrisbanes.haze.HazeState
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.ConscryptMode

/**
 * B328: TV 1.29.0 added Ask to the side menu. With Discover, Downloads and Ask on, the rail holds 11 items,
 * taller than a 540dp (1080p at xhdpi) screen, and the list did not scroll, so Settings (always last) was
 * clipped off the bottom and could not be reached. The item that holds focus must always be on screen.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class, qualifiers = "w960dp-h540dp-xhdpi")
@ConscryptMode(ConscryptMode.Mode.OFF)
class SidebarOverflowTest {

    @get:Rule
    val compose = createComposeRule()

    private val labels = listOf(
        "Home", "Discover", "Search", "Ask", "Library", "Downloads", "Calendar", "IPTV", "Sports", "Party", "Settings",
    )
    private val items = labels.map { DrawerItem(route = it.lowercase(), label = it, icon = Icons.Default.Home) }
    private val requesters = items.associate { it.route to FocusRequester() }

    private fun focusLastAndAssertShown(content: @Composable () -> Unit) {
        compose.setContent {
            NuvioTheme {
                Box(Modifier.size(width = 320.dp, height = 540.dp)) { content() }
            }
        }
        compose.runOnIdle { requesters.getValue("settings").requestFocus() }
        compose.waitForIdle()
        compose.onNodeWithText("Settings").assertIsDisplayed()
    }

    @Test
    fun `B328 the modern rail brings a focused last item on screen`() = focusLastAndAssertShown {
        ModernSidebarBlurPanel(
            drawerItems = items,
            selectedDrawerRoute = "home",
            keepSidebarFocusDuringCollapse = true,
            sidebarLabelAlpha = 1f,
            sidebarIconScale = 1f,
            sidebarExpandProgress = 1f,
            blurEnabled = false,
            sidebarHazeState = HazeState(),
            panelShape = RoundedCornerShape(16.dp),
            drawerItemFocusRequesters = requesters,
            onDrawerItemFocused = {},
            onDrawerItemClick = {},
            activeProfileName = "Profile",
            activeProfileColorHex = "#FFAA00",
            activeProfileAvatarImageUrl = null,
            showProfileSelector = true,
            onSwitchProfile = {},
        )
    }

    @Test
    fun `B328 the legacy rail brings a focused last item on screen`() = focusLastAndAssertShown {
        LegacySidebarItemList(
            drawerItems = items,
            selectedDrawerRoute = "home",
            expanded = true,
            itemWidth = 260.dp,
            topInset = 30.dp + 52.dp + 14.dp,
            drawerItemFocusRequesters = requesters,
            onItemClick = {},
        )
    }
}
