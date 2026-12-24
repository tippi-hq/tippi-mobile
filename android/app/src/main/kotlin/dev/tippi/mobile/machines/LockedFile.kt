package dev.tippi.mobile.machines

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.AtomicFile
import dev.tippi.mobile.link.LinkError
import dev.tippi.mobile.link.LinkException
import dev.tippi.mobile.link.after
import java.io.File
import java.io.IOException
import java.security.GeneralSecurityException
import java.security.KeyStore
import java.security.ProviderException
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * A file encrypted with a key that never leaves this phone's Android Keystore. Both go when the app is
 * deleted.
 */
class LockedFile(private val file: File) {
    private val atomic = AtomicFile(file)

    /** Where older Android versions keep the last good version while they write a new one. */
    private val backup = File(file.path + ".bak")
    private val keys by lazy { KeyStore.getInstance("AndroidKeyStore").apply { load(null) } }

    /** Returns null if nothing was saved. Throws if there is something that can't be read. */
    fun read(): ByteArray? = orStorageFailed {
        if (!file.exists() && !backup.exists()) return null
        val saved = atomic.readFully()
        val key = keys.getKey(file.name, null) ?: throw LinkException(LinkError.StorageFailed)
        Cipher.getInstance(CIPHER).run {
            init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(TAG_BITS, saved, 0, NONCE_LENGTH))
            doFinal(saved.after(NONCE_LENGTH))
        }
    }

    fun write(data: ByteArray) = orStorageFailed {
        val cipher = Cipher.getInstance(CIPHER).apply { init(Cipher.ENCRYPT_MODE, existingKey() ?: newKey()) }
        val sealed = cipher.iv + cipher.doFinal(data)
        val stream = atomic.startWrite()
        try {
            stream.write(sealed)
            atomic.finishWrite(stream)
        } catch (failure: IOException) {
            atomic.failWrite(stream)
            throw failure
        }
    }

    private fun existingKey() = keys.getKey(file.name, null) as? SecretKey

    private fun newKey(): SecretKey {
        val purposes = KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
        val spec = KeyGenParameterSpec.Builder(file.name, purposes)
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setKeySize(256)
            .build()
        return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
            .apply { init(spec) }.generateKey()
    }

    private inline fun <T> orStorageFailed(work: () -> T): T = try {
        work()
    } catch (_: GeneralSecurityException) {
        throw LinkException(LinkError.StorageFailed)
    } catch (_: ProviderException) {
        // What the Keystore throws when the phone's secure hardware fails.
        throw LinkException(LinkError.StorageFailed)
    } catch (_: IOException) {
        throw LinkException(LinkError.StorageFailed)
    } catch (_: IllegalArgumentException) {
        // Too short to hold even the nonce.
        throw LinkException(LinkError.StorageFailed)
    }

    private companion object {
        const val CIPHER = "AES/GCM/NoPadding"
        const val TAG_BITS = 128
        const val NONCE_LENGTH = 12
    }
}
