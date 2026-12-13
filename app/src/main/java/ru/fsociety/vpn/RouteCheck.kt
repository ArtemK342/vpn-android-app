package ru.fsociety.vpn

import androidx.compose.runtime.mutableStateMapOf
import kotlinx.coroutines.*
import java.net.InetSocketAddress
import java.net.Socket

sealed interface RouteCheck {
    data class Tcp(val ms: Int) : RouteCheck
    object Unknown : RouteCheck
    object NoReply : RouteCheck
    object NoTraffic : RouteCheck
    object Verified : RouteCheck
}

internal fun RouteCheck?.failed() = this == RouteCheck.NoReply || this == RouteCheck.NoTraffic

internal fun ServerResponse.routeAddress(): String? {
    if (BuildConfig.DEBUG && server_group == "main" && server_type in setOf("wireguard", "vless")) {
        return DevRoutes.endpoint(this, DevRoutes.ru) ?: if (DevRoutes.ru) null else endpoint
    }
    return endpoint
}

internal object RouteHistory {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private data class Key(val id: String, val type: String, val address: String?)
    private class Sample(val result: RouteCheck)
    private val samples = mutableStateMapOf<Key, Sample>()
    private fun key(server: ServerResponse) = Key(server.id, server.server_type, server.routeAddress())

    fun record(server: ServerResponse, result: RouteCheck) {
        val key = key(server)
        val sample = Sample(result)
        samples[key] = sample
        scope.launch {
            delay(60_000)
            if (samples[key] === sample) samples.remove(key)
        }
    }

    fun clear() = samples.clear()

    fun current(server: ServerResponse, check: RouteCheck?): RouteCheck? {
        val last = samples[key(server)]?.result ?: return check
        if (last.failed() || check == null || check == RouteCheck.Unknown) return last
        return check
    }
}

internal fun checkEndpoint(server: ServerResponse, address: String?, dial: (String, Int) -> Int): RouteCheck {
    // A TCP handshake says nothing about a UDP listener or a document-based transport.
    if (server.server_type !in setOf("vless", "trojan", "openvpn_cloak") ||
        server.vless_transport in setOf("openflux", "olcrtc")) return RouteCheck.Unknown
    if (address.isNullOrBlank()) return RouteCheck.Unknown
    val host = address.substringBeforeLast(':', "").removeSurrounding("[", "]")
    val port = address.substringAfterLast(':').toIntOrNull()
    if (host.isBlank() || port == null || port !in 1..65535) return RouteCheck.Unknown
    return try {
        RouteCheck.Tcp(dial(host, port))
    } catch (_: java.io.IOException) {
        RouteCheck.NoReply
    } catch (_: SecurityException) {
        RouteCheck.Unknown
    }
}

suspend fun measureAllPings(servers: List<ServerResponse>): Map<String, RouteCheck> = coroutineScope {
    servers.map { server ->
        val address = server.routeAddress()
        async(Dispatchers.IO) {
            server.id to checkEndpoint(server, address) { host, port ->
                val start = System.nanoTime()
                Socket().use { it.connect(InetSocketAddress(host, port), 2500) }
                ((System.nanoTime() - start) / 1_000_000L).toInt().coerceAtLeast(1)
            }
        }
    }.awaitAll().toMap()
}
