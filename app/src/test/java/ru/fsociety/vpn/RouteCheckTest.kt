package ru.fsociety.vpn

import org.junit.Assert.*
import org.junit.Test
import java.net.SocketTimeoutException

class RouteCheckTest {
    private val fi = ServerResponse(id = "70703012-7549-4149-a7b1-6623b32fa24b",
        endpoint = "178.236.244.169:443", server_type = "vless", connectable = true)

    @Test fun noFallbackToNetherlandsOrSsh() {
        val calls = mutableListOf<Int>()
        val result = checkEndpoint(fi, DevRoutes.endpoint(fi, true)) { host, port ->
            assertEquals("91.188.222.230", host)
            calls.add(port)
            if (port == 9443) throw SocketTimeoutException()
            10
        }
        assertEquals(listOf(9443), calls)
        assertEquals(RouteCheck.NoReply, result)
    }

    @Test fun udpIsNeverMeasuredWithTcp() {
        for (type in listOf("wireguard", "hysteria", "bypass")) {
            assertEquals(RouteCheck.Unknown, checkEndpoint(fi.copy(server_type = type), "example.org:443") { _, _ ->
                error("Unexpected TCP request")
            })
        }
    }

    @Test fun slowTcpIsNotTimeout() {
        assertEquals(RouteCheck.Tcp(1200), checkEndpoint(fi, fi.endpoint) { _, _ -> 1200 })
    }

    @Test fun failedServersCannotWinAutoSelection() {
        val wg = fi.copy(id = "wg", server_type = "wireguard")
        val results = mapOf(fi.id to RouteCheck.NoTraffic, wg.id to RouteCheck.NoReply)
        assertNull(autoSelectServer(listOf(fi, wg), results))
        assertEquals(wg, autoSelectServer(listOf(fi, wg), results + (wg.id to RouteCheck.Verified)))
    }
}
