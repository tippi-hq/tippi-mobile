package dev.tippi.mobile

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import org.junit.Rule
import org.junit.Test

class LaunchTest {
    @get:Rule
    val app = createAndroidComposeRule<MainActivity>()

    @Test
    fun opensOnPairing() {
        app.onNodeWithText("Pair with your Mac or server").assertIsDisplayed()
    }
}
