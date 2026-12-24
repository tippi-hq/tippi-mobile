package dev.tippi.mobile.machines

import androidx.test.platform.app.InstrumentationRegistry
import dev.tippi.mobile.link.FakeRelay
import dev.tippi.mobile.link.LinkError
import dev.tippi.mobile.link.LinkException
import dev.tippi.mobile.link.RelayAddress
import dev.tippi.mobile.link.base64URL
import dev.tippi.mobile.link.someone
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class MachinesTest {
    private val folder = InstrumentationRegistry.getInstrumentation().targetContext.noBackupFilesDir
    private val file = folder.resolve("test machines")
    private val machine = someone().deviceID
    private val relay = requireNotNull(RelayAddress.parse("wss://relay.example.com"))

    @After
    fun delete() {
        file.delete()
        folder.resolve("${file.name}.bak").delete()
    }

    private fun open() = Machines(LockedFile(file))

    @Test
    fun everythingIsThereAfterARestart() {
        val before = open()
        before.save(byteArrayOf(1, 2, 3), machine, relay)
        before.rename(machine, "Mac")
        before.leave(FakeRelay.stranger)
        val after = open()
        assertEquals(before.identity.deviceID, after.identity.deviceID)
        assertEquals(listOf(machine to "Mac"), after.all.map { it.id to it.name })
        assertArrayEquals(byteArrayOf(1, 2, 3), after.secret(machine))
        assertEquals(listOf(FakeRelay.stranger), after.leaving)
        assertEquals(relay, after.relay)
    }

    @Test
    fun pairingAgainKeepsTheName() {
        val machines = open()
        machines.save(byteArrayOf(1), machine, relay)
        machines.rename(machine, "Mac")
        machines.save(byteArrayOf(2), machine, relay)
        assertEquals(listOf("Mac"), machines.all.map { it.name })
        assertArrayEquals(byteArrayOf(2), machines.secret(machine))
    }

    @Test
    fun pairingAgainEndsTheLeaving() {
        val machines = open()
        machines.save(byteArrayOf(1), machine, relay)
        machines.leave(machine)
        assertTrue(machines.all.isEmpty())
        assertEquals(listOf(machine), machines.leaving)
        machines.save(byteArrayOf(2), machine, relay)
        assertTrue(machines.leaving.isEmpty())
    }

    @Test
    fun anotherRelayNeverHearsWhoLeft() {
        val machines = open()
        machines.save(byteArrayOf(1), machine, relay)
        machines.leave(machine)
        val other = requireNotNull(RelayAddress.parse("wss://other.example.com"))
        machines.save(byteArrayOf(2), FakeRelay.stranger, other)
        assertTrue(machines.leaving.isEmpty())
        assertEquals(other, machines.relay)
    }

    @Test
    fun wakeKeysAreKeptUntilTheRelayHasForgottenThem() {
        val before = open()
        before.save(byteArrayOf(1), machine, relay)
        before.setWake(Machine.Wake(byteArrayOf(7), "token", registeredAt = 5, isGiven = true), machine)
        val wake = open().all.single().wake
        assertArrayEquals(byteArrayOf(7), wake?.key)
        assertEquals(listOf("token", 5L, true), listOf(wake?.token, wake?.registeredAt, wake?.isGiven))
        before.leave(machine)
        val after = open()
        assertArrayEquals(byteArrayOf(7), after.oldWakeKeys.single())
        after.setForgotten(byteArrayOf(7))
        assertTrue(open().oldWakeKeys.isEmpty())
        val failure = assertThrows(LinkException::class.java) { after.setWake(null, machine) }
        assertEquals(LinkError.NotPaired, failure.error)
    }

    @Test
    fun whatAnOlderVersionSavedIsStillRead() {
        val seed = ByteArray(32) { 1 }.base64URL
        val all = JSONArray(listOf(JSONObject().put("id", machine.text).put("secret", "AQ")))
        val saved = JSONObject().put("seed", seed).put("all", all).put("leaving", JSONArray())
        LockedFile(file).write(saved.toString().encodeToByteArray())
        val machines = open()
        assertEquals(listOf(machine), machines.all.map { it.id })
        assertNull(machines.all.single().wake)
        assertTrue(machines.oldWakeKeys.isEmpty())
    }

    @Test
    fun strangersCauseNoWriting() {
        val machines = open()
        file.delete()
        machines.delete(machine)
        machines.setLeft(machine)
        machines.rename(machine, "Mac")
        assertFalse(file.exists())
    }

    @Test
    fun damagedDataIsNeverReplaced() {
        open()
        val damaged = file.readBytes().also { it[it.lastIndex] = (it.last() + 1).toByte() }
        for (bytes in listOf(damaged, ByteArray(3))) {
            file.writeBytes(bytes)
            val failure = assertThrows(LinkException::class.java) { open() }
            assertEquals(LinkError.StorageFailed, failure.error)
            assertArrayEquals(bytes, file.readBytes())
        }
    }

    @Test
    fun aWriteThatWasCutOffLosesNothing() {
        val before = open()
        // Older Android versions move the good file here before they write the new one.
        assertTrue(file.renameTo(folder.resolve("${file.name}.bak")))
        assertEquals(before.identity.deviceID, open().identity.deviceID)
    }

    @Test
    fun nothingIsReadableOnTheDisk() {
        val machines = open()
        machines.save(byteArrayOf(1), machine, relay)
        val saved = file.readBytes().decodeToString()
        for (word in listOf("seed", "secret", machine.text, "example")) assertFalse(word in saved)
    }
}
