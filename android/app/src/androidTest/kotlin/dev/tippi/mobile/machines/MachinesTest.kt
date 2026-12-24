package dev.tippi.mobile.machines

import androidx.test.platform.app.InstrumentationRegistry
import dev.tippi.mobile.link.FakeRelay
import dev.tippi.mobile.link.LinkError
import dev.tippi.mobile.link.LinkException
import dev.tippi.mobile.link.RelayAddress
import dev.tippi.mobile.link.someone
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

class MessageTest {
    private fun name(json: String) = Message.parse(json.encodeToByteArray())

    @Test
    fun namesArrive() {
        val name = Message.Name("Naveen's Mac")
        assertEquals(name, Message.parse(name.encoded()))
    }

    @Test
    fun namesCannotUpsetTheScreen() {
        assertEquals(Message.Name("ab"), name("""{"type":"name","name":" a\n\u202eb\u0000\ud800 "}"""))
        // A tag character, which takes two chars in Kotlin.
        assertEquals(Message.Name("ab"), name("""{"type":"name","name":"a\udb40\udc41b"}"""))
        assertEquals(Message.Name("😀".repeat(64)), name("""{"type":"name","name":"${"😀".repeat(5000)}"}"""))
    }

    @Test
    fun anythingElseIsNoMessage() {
        val others = listOf(
            "", "[]", """{"type":"name"}""", """{"type":"name","name":" "}""",
            """{"type":"name","name":"\uZZZZ"}""", """{"type":"error","id":-1,"cod":"x"}/}""",
            """{"type":"name","name":{}}""", """{"type":"new","name":"x"}""", "[".repeat(100_000))
        for (json in others) assertNull(json.take(50), name(json))
    }
}
