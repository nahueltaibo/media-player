package ca.taibo.mediaplayer.jellyfin

/** Turns what the user typed into the addresses to try, and keeps plain HTTP to networks of their own. */
object ServerAddress {
    private const val JELLYFIN_PORT = 8096

    /**
     * The addresses [typed] may mean, likeliest first and with no slash at the end. Throws
     * [IllegalArgumentException], with a sentence to show, for one the app can't or won't use.
     */
    fun candidates(typed: String): List<String> {
        val text = typed.trim()
        require(text.isNotEmpty()) { "Type your server's address." }
        val scheme = text.substringBefore("://", "").lowercase()
        require(scheme in setOf("", "http", "https")) { NOT_AN_ADDRESS }
        val rest = if (scheme.isEmpty()) text else text.substring(scheme.length + 3)
        val authority = rest.takeWhile { it !in "/?#" }
        require(authority.isNotEmpty() && authority.none { it == '@' || it.isWhitespace() }) { NOT_AN_ADDRESS }
        val (host, port) = split(authority)
        // Pasted from the browser, an address ends in Jellyfin's own page, such as /web/#/home.
        val path = rest.substring(authority.length).takeWhile { it !in "?#" }.trimEnd('/')
            .removeSuffix("/index.html").removeSuffix("/web").trimEnd('/')
        val home = isHome(host)
        require(scheme != "http" || home) { "Use https:// for this address. The app uses plain HTTP only on your home network or Tailscale." }
        fun address(scheme: String, port: Int?) = "$scheme://$host${port?.let { ":$it" }.orEmpty()}$path"
        return when {
            scheme == "https" || (scheme.isEmpty() && !home) -> listOf(address("https", port))
            port != null -> listOfNotNull(address("http", port), address("https", port).takeIf { scheme.isEmpty() })
            scheme == "http" -> listOf(address("http", null), address("http", JELLYFIN_PORT))
            else -> listOf(address("http", JELLYFIN_PORT), address("https", null), address("http", null))
        }
    }

    // The host, in brackets when it is an IPv6 address, and the port.
    private fun split(authority: String): Pair<String, Int?> {
        val end = if (authority.startsWith("[")) authority.indexOf(']') + 1 else authority.substringBefore(':').length
        val host = authority.take(end).lowercase()
        val port = authority.drop(end)
        require(host.isNotEmpty() && host != "[]") { NOT_AN_ADDRESS }
        if (port.isEmpty()) return host to null
        val number = port.removePrefix(":").toIntOrNull()?.takeIf { port.startsWith(":") && it in 1..65535 }
        return host to requireNotNull(number) { NOT_AN_ADDRESS }
    }

    /** Whether [host] is on the user's own network or Tailscale, judged by its name or number alone. */
    internal fun isHome(host: String): Boolean {
        if (host.startsWith("[")) {
            val ip = host.trim('[', ']')
            val first = ip.substringBefore(':').toIntOrNull(16) ?: 0
            // Loopback, link-local and unique-local, which Tailscale's addresses are.
            return ip == "::1" || first in 0xfe80..0xfebf || first in 0xfc00..0xfdff
        }
        val parts = host.split('.').map { it.toIntOrNull() }
        if (parts.size == 4 && parts.all { it != null && it in 0..255 }) {
            val (a, b) = parts.map { it!! }
            return a == 10 || a == 127 || (a == 192 && b == 168) || (a == 172 && b in 16..31) || (a == 169 && b == 254) ||
                // Tailscale's range.
                (a == 100 && b in 64..127)
        }
        // A name without a dot only resolves at home. One number, or 0x and digits, is an address in disguise.
        if ('.' !in host) return host.first().isLetter()
        return HOME_SUFFIXES.any { host.endsWith(it) }
    }

    private val HOME_SUFFIXES = listOf(".local", ".lan", ".home", ".internal", ".localdomain", ".home.arpa", ".ts.net")
    private const val NOT_AN_ADDRESS = "That isn't an address the app can use. Try one like http://192.168.1.10:8096."
}
