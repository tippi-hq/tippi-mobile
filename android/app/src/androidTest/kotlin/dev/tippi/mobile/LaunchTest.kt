package dev.tippi.mobile

import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.isDisplayed
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performTextInput
import org.junit.Rule
import org.junit.Test

class LaunchTest {
    @get:Rule
    val app = createAndroidComposeRule<MainActivity>()

    @Test
    fun opensOnPairingAndAddsTheDash() {
        app.waitUntil(5_000) { app.onNodeWithText("Pair with your Mac or server").isDisplayed() }
        val field = app.onNodeWithContentDescription("Pairing code")
        field.performTextInput("kqomxw")
        field.assertTextEquals("KQOMX-W")
    }
}
