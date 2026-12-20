package ru.fsociety.vpn

import org.junit.Assert.*
import org.junit.Test
import com.google.gson.JsonParser

class DevRoutesTest {
    @Test fun nlLatencyDoesNotLeakAcrossModesOrProtocols() {
        val awg = ServerResponse(id = "fe9e3e1c-a438-4d82-be55-01817568d54c",
            name = "Meppel", endpoint = "91.188.222.230:51820")
        val vless = awg.copy(id = "a71f7b53-8d3d-4f5b-bf57-c7fdecbd2e70",
            server_type = "vless", endpoint = "91.188.222.230:443")
        val fi = ServerResponse(id = "70703012-7549-4149-a7b1-6623b32fa24b",
            server_type = "vless", endpoint = "178.236.244.169:443")
        val servers = listOf(awg, vless, fi)
        val pings = RoutePings(mapOf("91.124.19.60:51820" to 999, "91.124.19.60:443" to 999,
            "91.188.222.230:51820" to 37, "91.188.222.230:443" to 31, "178.236.244.169:443" to 80))
        assertEquals(mapOf(awg.id to 999, vless.id to 999, fi.id to 80), pings.forRegion(servers, false))
        assertEquals(mapOf(awg.id to 37, vless.id to 31, fi.id to 80), pings.forRegion(servers, true))
        for (server in listOf(awg, vless)) for (ru in listOf(false, true)) {
            assertEquals(DevRoutes.endpoint(server, ru), DevRoutes.pingTarget(server, ru))
        }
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
        val ports = mapOf("70703012-7549-4149-a7b1-6623b32fa24b" to 9443,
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
