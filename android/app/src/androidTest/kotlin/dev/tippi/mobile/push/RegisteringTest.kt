package dev.tippi.mobile.push

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import androidx.test.platform.app.InstrumentationRegistry
import dev.tippi.mobile.link.FakeMachine
import dev.tippi.mobile.link.until
import dev.tippi.mobile.machines.Message
import dev.tippi.mobile.machines.PhoneBench
import kotlin.time.Duration.Companion.milliseconds
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/** Getting this phone ready to be woken, once the user allows notifications. */
class RegisteringTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext
    private val mac = FakeMachine()

    @Before
    fun allow() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            instrumentation.uiAutomation.grantRuntimePermission(
                context.packageName, Manifest.permission.POST_NOTIFICATIONS)
        }
    }

    private suspend fun PhoneBench.pair() {
        serve(mac)
        phone.isOnScreen = true
        pair(mac.code())
    }

    /** Firebase refuses to register without the first, and does it before the user agrees without the second. */
    @Test
    fun theManifestSaysWhatFirebaseNeeds() {
        val app = context.packageManager.getApplicationInfo(context.packageName, PackageManager.GET_META_DATA)
        assertTrue(app.metaData.getBoolean("firebase_messaging_installation_id_enabled"))
        assertFalse(app.metaData.getBoolean("firebase_messaging_auto_init_enabled", true))
    }

    @Test
    fun googleHearsOfThisPhoneOnlyOnceItIsPaired() = PhoneBench.test { bench ->
        var asked = 0
        val notices = bench.notices { asked += 1 }
        notices.arrange()
        assertEquals(0, asked)
        bench.pair()
        notices.arrange()
        assertEquals(1, asked)
    }

    /** Then Android's own question never came up, but turning them off again is a no all the same. */
    @Test
    fun allowingThemInThePhonesSettingsIsAnAnswerToo() = PhoneBench.test { bench ->
        val settings = context.getSharedPreferences("settings", Context.MODE_PRIVATE)
        settings.edit().clear().commit()
        bench.notices().arrange()
        // Before Android 13 there is no such question.
        assertEquals(Build.VERSION.SDK_INT >= 33, settings.all.isNotEmpty())
        settings.edit().clear().commit()
    }

    /** Android gives the app only seconds for a token, and Google can take longer over a proof. */
    @Test
    fun aKeyIsStillGivenWhenAndroidStopsWaiting() = PhoneBench.test { bench ->
        mac.reply = {
            if (it is Message.Request) listOf(Message.Response(it.id, 204, emptyMap(), Message.Part()))
            else emptyList()
        }
        bench.pair()
        val proof = CompletableDeferred<String>()
        val notices = bench.notices(wakeKeys = WakeKeys(bench.phone, PushRelay({ proof.await() }) { _, _ -> 204 }))
        assertNull(withTimeoutOrNull(100.milliseconds) { notices.use("token") })
        proof.complete("proof")
        until { bench.machines.all.single().wake?.isGiven == true }
    }
}
