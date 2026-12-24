package dev.tippi.mobile.machines

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import dev.tippi.mobile.link.DeviceID
import dev.tippi.mobile.link.Identity
import dev.tippi.mobile.link.LinkError
import dev.tippi.mobile.link.LinkException
import dev.tippi.mobile.link.PeerSecrets
import dev.tippi.mobile.link.Primitives
import dev.tippi.mobile.link.RelayAddress
import dev.tippi.mobile.link.base64URL
import dev.tippi.mobile.link.fromBase64URL
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject

/**
 * A computer or server this phone is paired with. The name is what the machine calls itself, or null
 * until it has said so. [wake] is what it can wake this phone with, or null until the user allows
 * notifications.
 */
class Machine(val id: DeviceID, val secret: ByteArray, val name: String? = null, val wake: Wake? = null) {
    /** A random key, which tippi's own relay knows this phone by. */
    class Wake(
        val key: ByteArray = Primitives.random(32),
        /** The push token that the relay has for this key, and since when. Null until it has one. */
        val token: String? = null,
        val registeredAt: Long? = null,
        /** Whether the machine has the key. */
        val isGiven: Boolean = false,
    ) {
        fun notGiven() = Wake(key, token, registeredAt)
    }
}

/**
 * Who this phone is, and which machines it is paired with. All of it is one encrypted file, so it is
 * never half saved.
 */
class Machines(private val file: LockedFile) : PeerSecrets {
    /**
     * [leaving] are unpaired here, but the relay hasn't heard yet. [oldWakeKeys] are those that tippi's relay
     * has yet to forget.
     */
    private data class Saved(
        val relay: RelayAddress? = null,
        val all: List<Machine> = emptyList(),
        val leaving: List<DeviceID> = emptyList(),
        val oldWakeKeys: List<ByteArray> = emptyList(),
    ) {
        fun drop(machine: DeviceID) =
            retire(machine).copy(all = all.filterNot { it.id == machine })

        fun retire(machine: DeviceID) =
            copy(oldWakeKeys = oldWakeKeys + listOfNotNull(all.find { it.id == machine }?.wake?.key))
    }

    val identity: Identity
    private var saved by mutableStateOf(Saved())

    val all get() = saved.all

    /** The relay that all machines use, the ones leaving too. A phone uses only one. */
    val relay get() = saved.relay
    val leaving get() = saved.leaving
    val oldWakeKeys get() = saved.oldWakeKeys

    init {
        val data = file.read()
        if (data == null) {
            identity = Identity.of() ?: throw LinkException(LinkError.StorageFailed)
            file.write(encode(saved))
        } else {
            // Damaged data throws instead of starting over, because that would unpair everything.
            try {
                val json = JSONObject(data.decodeToString())
                identity = Identity.of(json.bytes("seed")) ?: throw LinkException(LinkError.StorageFailed)
                saved = decode(json)
            } catch (_: JSONException) {
                throw LinkException(LinkError.StorageFailed)
            }
        }
    }

    override fun secret(peer: DeviceID) = saved.all.find { it.id == peer }?.secret

    override fun save(secret: ByteArray, peer: DeviceID, relay: RelayAddress) = change { saved ->
        val isNew = saved.all.none { it.id == peer }
        saved.copy(
            all = if (isNew) saved.all + Machine(peer, secret)
            // The machine may have thrown the wake key away with the old pairing.
            else saved.all.map { if (it.id == peer) Machine(peer, secret, it.name, it.wake?.notGiven()) else it },
            relay = relay,
            // Nothing connects to the old relay any more, so nobody there can be told.
            leaving = if (saved.relay == relay) saved.leaving - peer else emptyList())
    }

    override fun delete(peer: DeviceID) {
        if (secret(peer) == null) return
        change { it.drop(peer) }
    }

    fun rename(machine: DeviceID, name: String) {
        if (saved.all.none { it.id == machine && it.name != name }) return
        change { saved ->
            saved.copy(all = saved.all.map { if (it.id == machine) Machine(it.id, it.secret, name, it.wake) else it })
        }
    }

    /** Unpairs a machine here. The relay still has to hear about it. */
    fun leave(machine: DeviceID) = change { saved ->
        saved.drop(machine).copy(leaving = saved.leaving - machine + machine)
    }

    /** Notes that the relay has heard about an unpairing. */
    fun setLeft(machine: DeviceID) {
        if (machine in saved.leaving) change { it.copy(leaving = it.leaving - machine) }
    }

    /** Without one, the machine can't wake this phone any more, once tippi's relay has heard. */
    fun setWake(wake: Machine.Wake?, machine: DeviceID) {
        if (saved.all.none { it.id == machine }) throw LinkException(LinkError.NotPaired)
        change { saved ->
            val kept = if (wake == null) saved.retire(machine) else saved
            kept.copy(
                all = saved.all.map { if (it.id == machine) Machine(it.id, it.secret, it.name, wake) else it })
        }
    }

    /** Notes that tippi's relay has forgotten a key. */
    fun setForgotten(wakeKey: ByteArray) = change { saved ->
        saved.copy(oldWakeKeys = saved.oldWakeKeys.filterNot { it.contentEquals(wakeKey) })
    }

    private fun change(edit: (Saved) -> Saved) {
        val changed = edit(saved)
        file.write(encode(changed))
        saved = changed
    }

    private fun encode(saved: Saved): ByteArray {
        val all = saved.all.map {
            JSONObject().put("id", it.id.text).put("secret", it.secret.base64URL).putOpt("name", it.name)
                .putOpt("wake", it.wake?.let(::encode))
        }
        return JSONObject()
            .put("seed", identity.seed.base64URL)
            .putOpt("relay", saved.relay?.connectURL)
            .put("all", JSONArray(all))
            .put("leaving", JSONArray(saved.leaving.map { it.text }))
            .put("oldWakeKeys", JSONArray(saved.oldWakeKeys.map { it.base64URL }))
            .toString().encodeToByteArray()
    }

    private fun encode(wake: Machine.Wake) = JSONObject()
        .put("key", wake.key.base64URL).putOpt("token", wake.token).putOpt("registeredAt", wake.registeredAt)
        .put("isGiven", wake.isGiven)

    private fun decode(json: JSONObject): Saved {
        val all = json.getJSONArray("all")
        val leaving = json.getJSONArray("leaving")
        // Older versions didn't save these.
        val oldWakeKeys = json.optJSONArray("oldWakeKeys") ?: JSONArray()
        return Saved(
            relay = json.opt("relay")?.let {
                RelayAddress.parse(it.toString()) ?: throw LinkException(LinkError.StorageFailed)
            },
            all = List(all.length()) {
                val machine = all.getJSONObject(it)
                Machine(
                    device(machine.getString("id")), machine.bytes("secret"), machine.opt("name") as? String,
                    machine.optJSONObject("wake")?.let(::decodeWake))
            },
            leaving = List(leaving.length()) { device(leaving.getString(it)) },
            oldWakeKeys = List(oldWakeKeys.length()) { decodeBytes(oldWakeKeys.getString(it)) })
    }

    private fun decodeWake(wake: JSONObject) = Machine.Wake(
        wake.bytes("key"), wake.opt("token") as? String,
        if (wake.has("registeredAt")) wake.getLong("registeredAt") else null, wake.getBoolean("isGiven"))

    private fun device(text: String) =
        DeviceID.parse(text) ?: throw LinkException(LinkError.StorageFailed)

    private fun JSONObject.bytes(name: String) = decodeBytes(getString(name))

    private fun decodeBytes(text: String) =
        text.fromBase64URL() ?: throw LinkException(LinkError.StorageFailed)
}
