package ru.fsociety.vpn

import android.content.Context
import com.google.gson.Gson
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.withTimeoutOrNull

data class RegionPolicy(val version: Int, val apps: List<String>, val sites: List<String>) {
    fun settings(): SplitTunnelingSettings {
        require(version == 1 && apps.size + sites.size <= 1000)
        val pkg = Regex("""[a-zA-Z][a-zA-Z0-9_]*(\.[a-zA-Z][a-zA-Z0-9_]*)+""")
        require(apps.all { it.length <= 255 && pkg.matches(it) })
        require(sites.all {
            (it in setOf("ru", "xn--p1ai", "su") || (it.length <= 253 && it.contains('.') && SplitTunnelingManager.normalizeSite(it) == it &&
                (!it.contains('/') || it.substringAfter('/').toInt() in 1..31)))
        })
        return SplitTunnelingSettings(appsEnabled = true, appsExcluded = apps.toSet(),
            sitesEnabled = true, sitesExcluded = sites.toSet())
    }

    companion object {
        suspend fun load(context: Context): SplitTunnelingSettings {
            val prefs = context.getSharedPreferences("region_rules", 0)
            val gson = Gson()
            try {
                withTimeoutOrNull(4500) {
                    val policy = ApiClient.service.regionPolicy()
                    val settings = policy.settings()
                    prefs.edit().putString("last_valid", gson.toJson(policy)).apply()
                    settings
                }?.let { return it }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) { /* Validate the cached policy again below. */ }
            val cached = prefs.getString("last_valid", null)
                ?: error("RU-region rules unavailable")
            return gson.fromJson(cached, RegionPolicy::class.java).settings()
        }
    }
}

data class PurchaseStatus(val purchases_enabled: Boolean = false)
