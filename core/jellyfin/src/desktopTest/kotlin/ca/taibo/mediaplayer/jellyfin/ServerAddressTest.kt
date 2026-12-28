package ca.taibo.mediaplayer.jellyfin

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class ServerAddressTest {
    @Test
    fun aBareNameAtHomeTriesJellyfinsPortFirst() = assertEquals(
        listOf("http://homelab:8096", "https://homelab", "http://homelab"), ServerAddress.candidates(" homelab "),
    )

    @Test
    fun aPortIsKept() = assertEquals(
        listOf("http://192.168.1.10:9000", "https://192.168.1.10:9000"), ServerAddress.candidates("192.168.1.10:9000/"),
    )

    @Test
    fun aPublicNameIsOnlyTriedOverHttps() =
        assertEquals(listOf("https://media.example.com"), ServerAddress.candidates("media.example.com"))

    @Test
    fun plainHttpToAPublicNameIsRefused() {
        assertFailsWith<IllegalArgumentException> { ServerAddress.candidates("http://media.example.com") }
        assertFailsWith<IllegalArgumentException> { ServerAddress.candidates("http://8.8.8.8:8096") }
    }

    @Test
    fun aPageCopiedFromTheBrowserLeavesTheServersAddress() {
        assertEquals(listOf("http://homelab:8096", "https://homelab:8096"), ServerAddress.candidates("homelab:8096/web/#/home"))
        assertEquals(listOf("https://example.com/jellyfin"), ServerAddress.candidates("https://example.com/jellyfin/web/index.html#/home"))
    }

    @Test
    fun whatIsNoAddressIsRefused() {
        for (typed in listOf("", "  ", "ftp://homelab", "http://", "user:pw@homelab", "home lab", "homelab:port", "homelab:99999", "[]")) {
            assertFailsWith<IllegalArgumentException>(typed) { ServerAddress.candidates(typed) }
        }
    }

    @Test
    fun homeIsPrivateNetworksAndTailscale() {
        for (host in listOf(
            "10.0.0.2", "172.16.0.1", "172.31.0.1", "192.168.86.48", "100.64.0.1", "100.127.0.1", "127.0.0.1", "homelab",
            "nas.local", "box.tail1234.ts.net", "[::1]", "[fe80::1]", "[fd7a:115c::1]",
        )) assertTrue(ServerAddress.isHome(host), host)
        for (host in listOf(
            "172.32.0.1", "100.128.0.1", "11.0.0.1", "example.com", "ts.net.example.com", "2130706433", "0x7f000001", "[2001:db8::1]",
        )) assertFalse(ServerAddress.isHome(host), host)
    }
}
