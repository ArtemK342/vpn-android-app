package ru.fsociety.vpn

import android.content.Context
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.google.gson.JsonParser

internal object DevRoutes {
    private const val MSK = "91.188.222.230"
    private const val NL = "91.124.19.60"
    // Старый ключ использовался до перехода на обновлённый RU-region.
    // Новый ключ начинает с RU-region и после первого выбора хранит режим пользователя.
    private const val PREF = "connection_ru_region"
    var ru by mutableStateOf(true)
        private set

    private val directWhitelistIds = setOf(
        "f518316f-2d38-4174-b19b-1d115f474076",
        "57b6116d-31f6-46e3-b606-31f2301c1cf4"
    )

    fun isDirectWhitelist(server: ServerResponse): Boolean =
        server.is_whitelist && server.id in directWhitelistIds

    fun init(context: Context) {
        ru = context.getSharedPreferences("fsociety", 0).getBoolean(PREF, true)
    }

    fun select(context: Context, useMoscow: Boolean) {
        context.getSharedPreferences("fsociety", 0).edit().putBoolean(PREF, useMoscow).apply()
        ru = useMoscow
    }

    // Only the transport endpoint changes. The API still owns credentials, SNI and access.
    fun endpoint(server: ServerResponse, useMoscow: Boolean): String? {
        if (server.server_group != "main") return null
        val address = server.endpoint ?: return null
        val port = when (server.id) {
            "ab30a0d0-ac89-4179-805f-ff4b65e30693" -> 51821
            "7553fcdd-359d-4483-bf40-776385d8bc23" -> 51822
            "12f5b360-be34-4a13-b8ab-7ee4c629d705" -> 51823
            "fe9e3e1c-a438-4d82-be55-01817568d54c" -> 51820
            "70703012-7549-4149-a7b1-6623b32fa24b" -> 19443
            "184b4b93-cb08-4912-89cc-c8543ae3bdd7" -> 9444
            "a71f7b53-8d3d-4f5b-bf57-c7fdecbd2e70" -> 443
            else -> return null
        }
        if (useMoscow) return "$MSK:$port"
        return if (port in setOf(51820, 443) && address == "$MSK:$port") "$NL:$port" else address
    }

    fun pingTarget(server: ServerResponse, useMoscow: Boolean): String? {
        if (server.server_type == "bypass") return null
        if (isDirectWhitelist(server)) return server.endpoint
        if (!useMoscow) return endpoint(server, false) ?: server.endpoint
        val relay = endpoint(server, true) ?: return null
        if (server.server_type == "vless") return relay
        if (server.server_type != "wireguard") return null

        // Measure the path to the same host through its existing TCP forward.
        return when (relay.substringAfterLast(':')) {
            "51820" -> "$MSK:443"
            "51821" -> "$MSK:19443"
            "51822" -> "$MSK:9444"
            "51823" -> "$MSK:9445"
            else -> null
        }
    }

    fun directProbeCanUseAlternatePorts(server: ServerResponse): Boolean =
        server.server_type != "vless"

    fun available(server: ServerResponse) = !ru || isDirectWhitelist(server) || server.server_type == "bypass" ||
        (server.server_type in setOf("wireguard", "vless") && endpoint(server, true) != null)

    fun route(server: ServerResponse, config: String, useMoscow: Boolean = ru): String {
        if (isDirectWhitelist(server)) return config
        require(!useMoscow || endpoint(server, true) != null) { "No Moscow route" }
        if (server.server_group != "main" ||
            server.server_type !in setOf("wireguard", "vless")) return config
        val target = endpoint(server, useMoscow) ?: if (useMoscow) error("No Moscow route") else return config
        if (server.server_type == "wireguard") {
            require(matchesEndpoint(config, server.endpoint))
            val line = Regex("""(?im)^[ \t]*Endpoint[ \t]*=[^\r\n]*""")
            require(line.findAll(config).count() == 1)
            return line.replace(config, "Endpoint = $target")
        }
        val root = JsonParser().parse(config).asJsonObject
        val proxy = root.getAsJsonArray("outbounds").map { it.asJsonObject }
            .single { it.get("tag")?.asString == "proxy" && it.get("type")?.asString == "vless" }
        proxy.addProperty("server", target.substringBefore(':'))
        proxy.addProperty("server_port", target.substringAfter(':').toInt())
        return root.toString()
    }
}

internal data class PingProbe(val address: String, val alternatePorts: Boolean)

internal fun ServerResponse.pingProbe(useMoscow: Boolean): PingProbe? =
    DevRoutes.pingTarget(this, useMoscow)?.let {
        PingProbe(it, !useMoscow && DevRoutes.directProbeCanUseAlternatePorts(this))
    }

internal class RoutePings(private val results: Map<PingProbe, Int> = emptyMap()) {
    fun forRegion(servers: List<ServerResponse>, useMoscow: Boolean): Map<String, Int> =
        servers.mapNotNull { server ->
            val probe = server.pingProbe(useMoscow)
            server.id to if (probe == null) 999 else (results[probe] ?: return@mapNotNull null)
        }.toMap()
}
