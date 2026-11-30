package ca.taibo.mediaplayer.desktop

import ca.taibo.mediaplayer.streaming.SecretStore
import com.sun.jna.Library
import com.sun.jna.Memory
import com.sun.jna.Native
import com.sun.jna.Pointer
import com.sun.jna.Structure
import java.io.File

/**
 * Secrets encrypted with Windows DPAPI for the signed-in user, one file each in [dir]. Elsewhere
 * no key store is wired up yet, so [available] is false and nothing is stored.
 */
class DpapiSecrets(private val dir: File) : SecretStore {
    override val available = System.getProperty("os.name").startsWith("Windows")

    override fun read(name: String): String? {
        val file = file(name).takeIf { it.isFile } ?: return null
        return transform(file.readBytes(), protect = false).decodeToString()
    }

    override fun write(name: String, value: String?) {
        val file = file(name)
        if (value == null) {
            file.delete()
            return
        }
        dir.mkdirs()
        val temp = File(dir, "$name.tmp")
        temp.writeBytes(transform(value.encodeToByteArray(), protect = true))
        if (!temp.renameTo(file) && !(file.delete() && temp.renameTo(file))) error("couldn't save the secret")
    }

    private fun file(name: String) = File(dir, name.replace(Regex("[^A-Za-z0-9_]"), "_"))

    private fun transform(data: ByteArray, protect: Boolean): ByteArray {
        check(available) { "no key store on this system" }
        val memory = Memory(maxOf(1, data.size).toLong()).apply { write(0, data, 0, data.size) }
        val input = Blob().apply {
            cbData = data.size
            pbData = memory
        }
        val output = Blob()
        val ok = if (protect) {
            Crypt32.INSTANCE.CryptProtectData(input, null, null, null, null, UI_FORBIDDEN, output)
        } else {
            Crypt32.INSTANCE.CryptUnprotectData(input, null, null, null, null, UI_FORBIDDEN, output)
        }
        check(ok) { "Windows couldn't ${if (protect) "encrypt" else "decrypt"} the secret" }
        val out = output.pbData ?: error("no data")
        return try {
            out.getByteArray(0, output.cbData)
        } finally {
            Kernel32.INSTANCE.LocalFree(out)
        }
    }

    @Structure.FieldOrder("cbData", "pbData")
    class Blob : Structure() {
        @JvmField var cbData: Int = 0

        @JvmField var pbData: Pointer? = null
    }

    @Suppress("FunctionName")
    private interface Crypt32 : Library {
        fun CryptProtectData(dataIn: Blob, description: Pointer?, entropy: Blob?, reserved: Pointer?, prompt: Pointer?, flags: Int, dataOut: Blob): Boolean

        fun CryptUnprotectData(dataIn: Blob, description: Pointer?, entropy: Blob?, reserved: Pointer?, prompt: Pointer?, flags: Int, dataOut: Blob): Boolean

        companion object {
            val INSTANCE: Crypt32 by lazy { Native.load("Crypt32", Crypt32::class.java) }
        }
    }

    @Suppress("FunctionName")
    private interface Kernel32 : Library {
        fun LocalFree(memory: Pointer): Pointer?

        companion object {
            val INSTANCE: Kernel32 by lazy { Native.load("Kernel32", Kernel32::class.java) }
        }
    }

    private companion object {
        const val UI_FORBIDDEN = 0x1
    }
}
