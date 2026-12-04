package ca.taibo.mediaplayer.streaming

import ca.taibo.mediaplayer.db.SettingsStore
import ca.taibo.mediaplayer.engine.PrivacyMode

/** The system's key store, for secrets that never go into plain preferences. */
interface SecretStore {
    /** False where the app has no key store it trusts; protected modes then can't be saved. */
    val available: Boolean

    /** Null when nothing is saved under [name]. Throws when it can't be decrypted. */
    fun read(name: String): String?

    /** Saves [value] under [name]; null deletes it. */
    fun write(name: String, value: String?)
}

enum class PrivacyKind { Direct, Socks5, WireGuard }

/** What Settings shows of the saved mode: never its secrets. */
data class SavedPrivacy(
    val kind: PrivacyKind,
    val host: String = "",
    val port: Int? = null,
    val username: String = "",
    val hasPassword: Boolean = false,
    val hasWireGuard: Boolean = false,
)

/**
 * The privacy mode the engine starts with. Host, port and username are preferences; the proxy
 * password and the WireGuard configuration, which holds a private key, live in [secrets].
 */
class PrivacySettings(private val library: SettingsStore, private val secrets: SecretStore) {
    val secretsAvailable get() = secrets.available

    fun saved(): SavedPrivacy {
        val kind = kind()
        return SavedPrivacy(
            kind = kind,
            host = library.setting(HOST).orEmpty(),
            port = library.setting(PORT)?.toIntOrNull(),
            username = library.setting(USER).orEmpty(),
            hasPassword = library.setting(HAS_PASSWORD) == "true",
            hasWireGuard = library.setting(HAS_WIREGUARD) == "true",
        )
    }

    /** The saved mode. Holds all traffic when its secrets can't be read, rather than go direct. */
    fun mode(): PrivacyMode {
        val saved = saved()
        return when (saved.kind) {
            PrivacyKind.Direct -> PrivacyMode.Direct
            PrivacyKind.Socks5 -> {
                val password = if (saved.hasPassword) secret(PASSWORD) ?: return hold("proxy password") else null
                PrivacyMode.Socks5(saved.host, saved.port ?: 0, saved.username.ifEmpty { null }, password)
            }
            PrivacyKind.WireGuard -> PrivacyMode.WireGuard(secret(WIREGUARD) ?: return hold("WireGuard configuration"))
        }
    }

    /**
     * Saves [mode]. A SOCKS5 password of null keeps the saved one, and an empty one removes
     * it. Throws when a secret can't be stored, leaving the saved mode as it was.
     */
    fun save(mode: PrivacyMode) {
        when (mode) {
            PrivacyMode.Direct, is PrivacyMode.Hold -> library.saveSetting(KIND, PrivacyKind.Direct.name)
            is PrivacyMode.Socks5 -> {
                check(secrets.available) { NO_STORE }
                val password = mode.password
                if (password != null) {
                    secrets.write(PASSWORD, password.ifEmpty { null })
                    library.saveSetting(HAS_PASSWORD, password.isNotEmpty().toString())
                }
                library.saveSetting(HOST, mode.host.trim())
                library.saveSetting(PORT, mode.port.toString())
                library.saveSetting(USER, mode.username?.trim()?.ifEmpty { null })
                library.saveSetting(KIND, PrivacyKind.Socks5.name)
            }
            is PrivacyMode.WireGuard -> {
                check(secrets.available) { NO_STORE }
                secrets.write(WIREGUARD, mode.config)
                library.saveSetting(HAS_WIREGUARD, "true")
                library.saveSetting(KIND, PrivacyKind.WireGuard.name)
            }
        }
    }

    private fun kind() = library.setting(KIND)?.let { v -> PrivacyKind.entries.firstOrNull { it.name == v } } ?: PrivacyKind.Direct

    private fun secret(name: String): String? = if (secrets.available) runCatching { secrets.read(name) }.getOrNull() else null

    private fun hold(what: String) = PrivacyMode.Hold("The saved $what couldn't be read. Enter it again in Settings.")

    private companion object {
        const val KIND = "privacy.mode"
        const val HOST = "privacy.socks_host"
        const val PORT = "privacy.socks_port"
        const val USER = "privacy.socks_username"
        const val HAS_PASSWORD = "privacy.socks_has_password"
        const val HAS_WIREGUARD = "privacy.has_wireguard"
        const val PASSWORD = "socks_password"
        const val WIREGUARD = "wireguard_config"
        const val NO_STORE = "This system has no secure key store for the app, so VPN and proxy settings can't be saved."
    }
}
