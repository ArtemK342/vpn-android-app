package ru.fsociety.vpn

import org.junit.Assert.*
import org.junit.Test
import com.google.gson.JsonParser

class DevRoutesTest {
    @Test fun whitelistPairKeepsItsOwnTransportInBothModes() {
        for (id in listOf("f518316f-2d38-4174-b19b-1d115f474076", "57b6116d-31f6-46e3-b606-31f2301c1cf4")) {
            val server = ServerResponse(id = id, is_whitelist = true, server_group = "reserve",
                server_type = "vless", endpoint = "example.org:443")
            assertTrue(DevRoutes.isDirectWhitelist(server))
            assertEquals("config", DevRoutes.route(server, "config", true))
            assertEquals("config", DevRoutes.route(server, "config", false))
            assertEquals(server.endpoint, DevRoutes.pingTarget(server, true))
            assertEquals(server.endpoint, DevRoutes.pingTarget(server, false))
            assertFalse(DevRoutes.isDirectWhitelist(server.copy(id = "another-whitelist")))
        }
    }

    @Test fun nlLatencyDoesNotLeakAcrossModesOrProtocols() {
        val awg = ServerResponse(id = "fe9e3e1c-a438-4d82-be55-01817568d54c",
            name = "Meppel", endpoint = "91.188.222.230:51820")
        val vless = awg.copy(id = "a71f7b53-8d3d-4f5b-bf57-c7fdecbd2e70",
            server_type = "vless", endpoint = "91.188.222.230:443")
        val fi = ServerResponse(id = "70703012-7549-4149-a7b1-6623b32fa24b",
            server_type = "vless", endpoint = "178.236.244.169:443")
        val servers = listOf(awg, vless, fi)
        val pings = RoutePings(mapOf(
            PingProbe("91.124.19.60:51820", true) to 999,
            PingProbe("91.124.19.60:443", false) to 999,
            PingProbe("91.188.222.230:443", false) to 31,
            PingProbe("178.236.244.169:443", false) to 80,
            PingProbe("91.188.222.230:19443", false) to 92
        ))
        assertEquals(mapOf(awg.id to 999, vless.id to 999, fi.id to 80), pings.forRegion(servers, false))
        assertEquals(mapOf(awg.id to 31, vless.id to 31, fi.id to 92), pings.forRegion(servers, true))
        assertEquals("91.188.222.230:443", DevRoutes.pingTarget(awg, true))
        assertEquals("91.188.222.230:19443", DevRoutes.pingTarget(fi, true))
    }

    @Test fun amneziaTargetsAndCache() {
        val ports = mapOf(
            "ab30a0d0-ac89-4179-805f-ff4b65e30693" to 51821,
            "7553fcdd-359d-4483-bf40-776385d8bc23" to 51822,
            "12f5b360-be34-4a13-b8ab-7ee4c629d705" to 51823,
            "fe9e3e1c-a438-4d82-be55-01817568d54c" to 51820)
        for ((id,port) in ports) {
            val nl = port == 51820
            val server = ServerResponse(id=id, endpoint=if (nl) "91.188.222.230:51820" else "example.org:51820")
            val cfg = "[Peer]\r\nEndpoint = ${server.endpoint}\r\n"
            assertTrue(matchesEndpoint(DevRoutes.route(server,cfg,true), "91.188.222.230:$port"))
            assertTrue(matchesEndpoint(DevRoutes.route(server,cfg,false), if (nl) "91.124.19.60:51820" else server.endpoint))
            assertFalse(matchesEndpoint(cfg, "example.org:443"))
            val reserve = server.copy(server_group="reserve")
            assertEquals(cfg, DevRoutes.route(reserve, cfg, false))
            assertTrue(runCatching { DevRoutes.route(reserve, cfg, true) }.isFailure)
        }
    }

    @Test fun vlessKeepsTlsAndCredentials() {
        val ports = mapOf("70703012-7549-4149-a7b1-6623b32fa24b" to 19443,
            "184b4b93-cb08-4912-89cc-c8543ae3bdd7" to 9444,
            "a71f7b53-8d3d-4f5b-bf57-c7fdecbd2e70" to 443)
        for ((id,port) in ports) {
            val server = ServerResponse(id=id, server_type="vless",endpoint=if (port==443) "91.188.222.230:443" else "example.org:9443")
            val config = """{"outbounds":[{"type":"direct"},{"type":"vless","tag":"proxy","uuid":"test","tls":{"server_name":"example.net"}}]}"""
            fun proxy(ru:Boolean) = JsonParser().parse(DevRoutes.route(server,config,ru)).asJsonObject.getAsJsonArray("outbounds")[1].asJsonObject
            assertEquals("91.188.222.230",proxy(true).get("server").asString)
            assertEquals(port,proxy(true).get("server_port").asInt)
            assertEquals("test",proxy(true).get("uuid").asString)
            assertEquals("example.net",proxy(true).getAsJsonObject("tls").get("server_name").asString)
            assertEquals(if(port==443) "91.124.19.60" else "example.org",proxy(false).get("server").asString)
        }
    }
}
