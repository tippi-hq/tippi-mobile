package dev.tippi.mobile.pairing

import android.content.Intent
import android.net.Uri
import android.os.SystemClock
import android.view.InputDevice
import android.view.MotionEvent
import android.view.MotionEvent.PointerCoords
import android.view.MotionEvent.PointerProperties
import android.view.inspector.WindowInspector
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import dev.tippi.mobile.MainActivity
import dev.tippi.mobile.TippiApp
import dev.tippi.mobile.link.FakeMachine
import dev.tippi.mobile.machines.Phone
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

/** Links as another app would open them. */
class PairingLinkTest {
    @get:Rule
    val screen = createEmptyComposeRule()
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val question = "Pair with this machine?"
    private val pairing get() = (context.applicationContext as TippiApp).phone?.pairing

    private fun open(flags: Int = 0): ActivityScenario<MainActivity> = ActivityScenario.launch(
        Intent(Intent.ACTION_VIEW, Uri.parse(FakeMachine().link()), context, MainActivity::class.java)
            .addFlags(flags))

    @After
    fun answerNo() = InstrumentationRegistry.getInstrumentation().runOnMainSync {
        (context.applicationContext as TippiApp).phone?.answer(false)
    }

    @Test
    fun aLinkOnlyAsks() {
        open().use {
            screen.onNodeWithText(question).assertIsDisplayed()
            assertTrue(pairing is Phone.Pairing.Asking)
            screen.onNodeWithText("Cancel").performClick()
            screen.waitForIdle()
            assertEquals(Phone.Pairing.Idle, pairing)
            // As after a rotation.
            it.recreate()
            screen.waitForIdle()
            assertEquals(Phone.Pairing.Idle, pairing)
        }
    }

    @Test
    fun anOldLinkFromRecentAppsIsNotOpenedAgain() {
        open(Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY).use {
            screen.waitForIdle()
            assertEquals(Phone.Pairing.Idle, pairing)
        }
    }

    @Test
    fun aTapThroughAnotherAppDoesNotAnswer() {
        open().use {
            val button = screen.onNodeWithText("Cancel").assertIsDisplayed().fetchSemanticsNode()
            val place = button.boundsInWindow.center
            tap(place.x, place.y, MotionEvent.FLAG_WINDOW_IS_OBSCURED)
            screen.waitForIdle()
            assertTrue(pairing is Phone.Pairing.Asking)
            // The same tap without anything on top.
            tap(place.x, place.y, 0)
            screen.waitForIdle()
            assertEquals(Phone.Pairing.Idle, pairing)
        }
    }

    private fun tap(x: Float, y: Float, flags: Int) =
        InstrumentationRegistry.getInstrumentation().runOnMainSync {
            val window = WindowInspector.getGlobalWindowViews().last()
            val start = SystemClock.uptimeMillis()
            for ((action, time) in listOf(MotionEvent.ACTION_DOWN to start, MotionEvent.ACTION_UP to start + 50)) {
                val finger = PointerProperties().apply { toolType = MotionEvent.TOOL_TYPE_FINGER }
                val point = PointerCoords().apply { this.x = x; this.y = y; pressure = 1f; size = 1f }
                val touch = MotionEvent.obtain(
                    start, time, action, 1, arrayOf(finger), arrayOf(point), 0, 0, 1f, 1f, 0, 0,
                    InputDevice.SOURCE_TOUCHSCREEN, flags)
                window.dispatchTouchEvent(touch)
                touch.recycle()
            }
        }
}
