package ru.fsociety.vpn

import org.junit.Assert.*
import org.junit.Test

class RegionPolicyTest {
    @Test fun exclusionsOnly() {
        val policy = RegionPolicy(1, listOf("ru.rostel"), listOf("vk.ru", "10.0.0.0/24", "192.0.2.1"))
        val s = policy.settings()
        assertTrue(s.appsActive && s.sitesActive)
        assertEquals(SplitMode.EXCLUDE, s.appsMode)
        assertEquals(SplitMode.EXCLUDE, s.sitesMode)
        assertEquals(policy.apps.toSet(), s.apps)
        assertEquals(policy.sites.toSet(), s.sites)
        assertFalse(RegionPolicy(1, emptyList(), emptyList()).settings().anyActive)
    }

    @Test fun acceptsRussianZones() {
        val zones = listOf("ru", "xn--p1ai", "su")
        assertEquals(zones.toSet(), RegionPolicy(1, emptyList(), zones).settings().sites)
    }

    @Test fun rejectMalformedPolicy() {
        val empty = RegionPolicy(1, emptyList(), emptyList())
        for (invalid in listOf("0.0.0.0/0", "vk.com/path", "example.org:443", "999.1.1.1", "com", "app:org.test")) {
            assertTrue(invalid, runCatching { empty.copy(sites = listOf(invalid)).settings() }.isFailure)
        }
        assertTrue(runCatching { empty.copy(version = 2).settings() }.isFailure)
        assertTrue(runCatching { empty.copy(apps = listOf("*")).settings() }.isFailure)
    }
}
