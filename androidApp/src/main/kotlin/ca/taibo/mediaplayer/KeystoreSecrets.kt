package ca.taibo.mediaplayer

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import ca.taibo.mediaplayer.streaming.SecretStore
import java.io.File
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * Secrets encrypted with an AES key that never leaves the Android Keystore, one file each in
 * [dir]. The key is lost with the app's data, and the files are kept out of backups.
 */
class KeystoreSecrets(private val dir: File) : SecretStore {
    override val available = true

    override fun read(name: String): String? {
        val file = file(name).takeIf { it.isFile } ?: return null
        val bytes = file.readBytes()
        val iv = bytes.copyOfRange(0, IV_BYTES)
        val cipher = Cipher.getInstance(TRANSFORMATION).apply { init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, iv)) }
        return cipher.doFinal(bytes, IV_BYTES, bytes.size - IV_BYTES).decodeToString()
    }

    override fun write(name: String, value: String?) {
        val file = file(name)
        if (value == null) {
            file.delete()
            return
        }
        val cipher = Cipher.getInstance(TRANSFORMATION).apply { init(Cipher.ENCRYPT_MODE, key()) }
        dir.mkdirs()
        val temp = File(dir, "$name.tmp")
        temp.writeBytes(cipher.iv + cipher.doFinal(value.encodeToByteArray()))
        if (!temp.renameTo(file)) error("couldn't save the secret")
    }

    private fun file(name: String) = File(dir, name.replace(Regex("[^A-Za-z0-9_]"), "_"))

    private fun key(): SecretKey {
        val store = KeyStore.getInstance(KEYSTORE).apply { load(null) }
        (store.getKey(ALIAS, null) as? SecretKey)?.let { return it }
        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, KEYSTORE)
        generator.init(
            KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build(),
        )
        return generator.generateKey()
    }

    private companion object {
        const val KEYSTORE = "AndroidKeyStore"
        const val ALIAS = "mediaplayer.secrets"
        const val TRANSFORMATION = "AES/GCM/NoPadding"
        const val IV_BYTES = 12
    }
}
