package dev.tippi.mobile

import android.content.Intent
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.isDisplayed
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performTextInput
import org.junit.Assert.assertNotNull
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

    @Test
    fun otherAppsCanShareAnythingWithIt() {
        for (action in listOf(Intent.ACTION_SEND, Intent.ACTION_SEND_MULTIPLE)) {
            val share = Intent(action).setType("video/mp4").setPackage(app.activity.packageName)
            assertNotNull(app.activity.packageManager.resolveActivity(share, 0))
        }
        val share = Intent(Intent.ACTION_SEND).setType("text/plain").setPackage(app.activity.packageName)
        app.runOnUiThread { app.activity.startActivity(share.putExtra(Intent.EXTRA_TEXT, "Look at this")) }
        val inbox = (app.activity.application as TippiApp).inbox
        app.waitUntil(5_000) { app.runOnUiThread { inbox.contents().text } == "Look at this" }
        app.runOnUiThread { inbox.drop(inbox.contents().shares) }
    }
}
