package com.darknight.miuisettingmod.hook.systemserver

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class RouteVolumesTest {
    private val data = mutableMapOf<String, Float>()
    private fun load() = RouteVolumes(data::get, data::putAll)
    private val speaker = MediaRoute.SPEAKER
    private val bt = MediaRoute.BLUETOOTH

    @Test fun deviceClassification() {
        for (device in listOf(2, 4194304)) assertEquals(speaker, MediaRoute.from(setOf(device)))
        for (device in listOf(128, 256, 536870912)) assertEquals(bt, MediaRoute.from(setOf(device)))
        for (device in listOf(4, 512, 536870913, 536870914, 536870916)) {
            assertNull(MediaRoute.from(setOf(device)))
        }
        assertNull(MediaRoute.from(emptySet<Int>()))
        assertNull(MediaRoute.from(setOf(2, 128)))
    }

    @Test fun independentAcrossRoutesAppsAndReloads() {
        val volumes = load()
        assertNull(volumes.get("a", speaker))
        volumes.remember("a", speaker, 0f, .4f)
        assertEquals(.4f, volumes.get("a", bt))
        volumes.remember("a", bt, 1f, 0f)
        volumes.remember("b", bt, .2f, .7f)
        assertEquals(0f, load().get("a", speaker))
        assertEquals(1f, load().get("a", bt))
        assertEquals(.7f, load().get("b", speaker))
        assertEquals(.2f, load().get("b", bt))
        assertNull(load().get("a", null))
    }

    @Test fun ignoresInvalidOrUnmanagedWrites() {
        load().remember("a", null, .1f, 1f)
        for (invalid in listOf(Float.NaN, -1f, 2f)) load().remember("a", bt, invalid, 1f)
        assertEquals(0, data.size)
    }

    @Test fun reportsOnlyAppsWithStoredProfiles() {
        val volumes = load()
        volumes.remember("a", speaker, .3f, .7f)
        assertEquals(true, volumes.hasProfile("a"))
        assertEquals(false, volumes.hasProfile("b"))
        assertEquals(false, volumes.hasProfile(""))
    }
}
