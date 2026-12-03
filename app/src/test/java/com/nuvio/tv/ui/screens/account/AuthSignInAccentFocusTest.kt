package com.nuvio.tv.ui.screens.account

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

/**
 * The sign-in screen's buttons follow the theme accent when focused, as every other TV button does
 * (focusedContainerColor = Secondary, focusedContentColor = OnSecondary). They used hardcoded white pills
 * (and a lavender email Sign In), so a Marigold install showed a white cursor on its first screen.
 */
class AuthSignInAccentFocusTest {
    private val screen = squash(source("app/src/main/java/com/nuvio/tv/ui/screens/account/AuthQrSignInScreen.kt"))

    @Test
    fun noButtonHardcodesItsFocusColour() {
        assertFalse("a focused fill is hardcoded white", screen.contains("focusedContainerColor=Color.White"))
        assertFalse("a focused label is hardcoded black", screen.contains("focusedContentColor=Color.Black"))
        assertFalse("the email Sign In keeps its lavender focus", screen.contains("0xFFE9DFFF"))
    }

    @Test
    fun everyButtonFocusesWithTheAccent() {
        val focusedFills = Regex("focusedContainerColor=([A-Za-z.]+)").findAll(screen).map { it.groupValues[1] }.toList()
        assertEquals("all four sign-in buttons", 4, focusedFills.size)
        focusedFills.forEach { assertEquals("focused fill", "NuvioTheme.colors.Secondary", it) }
    }

    private fun source(relativePath: String): String {
        val userDirectory = requireNotNull(System.getProperty("user.dir"))
        val projectRoot = generateSequence(File(userDirectory).canonicalFile) { it.parentFile }
            .firstOrNull { File(it, "app/src/main").isDirectory }
            ?: error("Cannot locate NuvioTV project root")
        return File(projectRoot, relativePath).readText()
    }

    private fun squash(text: String): String = text.filterNot(Char::isWhitespace)
}
