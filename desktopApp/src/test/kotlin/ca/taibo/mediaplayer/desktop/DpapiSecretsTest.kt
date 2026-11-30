package ca.taibo.mediaplayer.desktop

import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull

class DpapiSecretsTest {
    @Test
    fun storesSecretsEncryptedAndReadsThemBack() {
        val dir = Files.createTempDirectory("secrets").toFile()
        val secrets = DpapiSecrets(dir)
        if (!secrets.available) return
        val config = "[Interface]\nPrivateKey = abc=\n"

        secrets.write("wireguard_config", config)

        assertEquals(config, secrets.read("wireguard_config"))
        assertFalse(dir.resolve("wireguard_config").readText(Charsets.ISO_8859_1).contains("PrivateKey"))
        secrets.write("wireguard_config", null)
        assertNull(secrets.read("wireguard_config"))
    }
}
