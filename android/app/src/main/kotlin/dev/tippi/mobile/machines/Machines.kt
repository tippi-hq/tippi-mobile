package dev.tippi.mobile.machines

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import dev.tippi.mobile.link.DeviceID
import dev.tippi.mobile.link.Identity
import dev.tippi.mobile.link.LinkError
import dev.tippi.mobile.link.LinkException
import dev.tippi.mobile.link.PeerSecrets
import dev.tippi.mobile.link.RelayAddress
import dev.tippi.mobile.link.base64URL
import dev.tippi.mobile.link.fromBase64URL
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject

/**
 * A computer or server this phone is paired with. The name is what the machine calls itself, or null
 * until it has said so.
 */
class Machine(val id: DeviceID, val secret: ByteArray, val name: String? = null)

/**
 * Who this phone is, and which machines it is paired with. All of it is one encrypted file, so it is
 * never half saved.
 */
class Machines(private val file: LockedFile) : PeerSecrets {
    /** [leaving] are unpaired here, but the relay hasn't heard yet. */
    private data class Saved(
        val relay: RelayAddress? = null,
        val all: List<Machine> = emptyList(),
        val leaving: List<DeviceID> = emptyList(),
    )

    val identity: Identity
    private var saved by mutableStateOf(Saved())

    val all get() = saved.all

    /** The relay that all machines use, the ones leaving too. A phone uses only one. */
    val relay get() = saved.relay
    val leaving get() = saved.leaving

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
            else saved.all.map { if (it.id == peer) Machine(peer, secret, it.name) else it },
            relay = relay,
            // Nothing connects to the old relay any more, so nobody there can be told.
            leaving = if (saved.relay == relay) saved.leaving - peer else emptyList())
    }

    override fun delete(peer: DeviceID) {
        if (secret(peer) == null) return
        change { saved -> saved.copy(all = saved.all.filterNot { it.id == peer }) }
    }

    fun rename(machine: DeviceID, name: String) {
        if (saved.all.none { it.id == machine && it.name != name }) return
        change { saved ->
            saved.copy(all = saved.all.map { if (it.id == machine) Machine(it.id, it.secret, name) else it })
        }
    }

    /** Unpairs a machine here. The relay still has to hear about it. */
    fun leave(machine: DeviceID) = change { saved ->
        saved.copy(
            all = saved.all.filterNot { it.id == machine }, leaving = saved.leaving - machine + machine)
    }

    /** Notes that the relay has heard about an unpairing. */
    fun setLeft(machine: DeviceID) {
        if (machine in saved.leaving) change { it.copy(leaving = it.leaving - machine) }
    }

    private fun change(edit: (Saved) -> Saved) {
        val changed = edit(saved)
        file.write(encode(changed))
        saved = changed
    }

    private fun encode(saved: Saved): ByteArray {
        val all = saved.all.map {
            JSONObject().put("id", it.id.text).put("secret", it.secret.base64URL).putOpt("name", it.name)
        }
        return JSONObject()
            .put("seed", identity.seed.base64URL)
            .putOpt("relay", saved.relay?.connectURL)
            .put("all", JSONArray(all))
            .put("leaving", JSONArray(saved.leaving.map { it.text }))
            .toString().encodeToByteArray()
    }

    private fun decode(json: JSONObject): Saved {
        val all = json.getJSONArray("all")
        val leaving = json.getJSONArray("leaving")
        return Saved(
            relay = json.opt("relay")?.let {
                RelayAddress.parse(it.toString()) ?: throw LinkException(LinkError.StorageFailed)
            },
            all = List(all.length()) {
                val machine = all.getJSONObject(it)
                Machine(
                    device(machine.getString("id")), machine.bytes("secret"), machine.opt("name") as? String)
            },
            leaving = List(leaving.length()) { device(leaving.getString(it)) })
    }

    private fun device(text: String) =
        DeviceID.parse(text) ?: throw LinkException(LinkError.StorageFailed)

    private fun JSONObject.bytes(name: String) =
        getString(name).fromBase64URL() ?: throw LinkException(LinkError.StorageFailed)
}
