package dev.tippi.mobile

import androidx.compose.ui.test.isDisplayed
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import org.junit.Rule
import org.junit.Test

class LaunchTest {
    @get:Rule
    val app = createAndroidComposeRule<MainActivity>()

    @Test
    fun opensOnPairing() {
        app.waitUntil(5_000) { app.onNodeWithText("Pair with your Mac or server").isDisplayed() }
    }
}
