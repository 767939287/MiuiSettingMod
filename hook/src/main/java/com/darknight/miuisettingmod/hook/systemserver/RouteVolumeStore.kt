package com.darknight.miuisettingmod.hook.systemserver

import android.os.Environment
import android.util.AtomicFile
import java.io.File
import java.util.Properties
import java.util.concurrent.ConcurrentHashMap

/** Persist route profiles in system_server data; package-scoped prefs are unavailable for the android context. */
internal class RouteVolumeStore(
    private val file: File = File(File(Environment.getDataDirectory(), "system"), "miuisettingmod_route_volumes.properties"),
) {
    private val values = ConcurrentHashMap<String, Float>()

    init {
        if (file.exists()) {
            val props = Properties()
            AtomicFile(file).openRead().use(props::load)
            for ((name, value) in props) {
                (value as? String)?.toFloatOrNull()?.takeIf { it in 0f..1f }?.let { values[name.toString()] = it }
            }
        }
    }

    fun get(name: String): Float? = values[name]

    @Synchronized
    fun putAll(changes: Map<String, Float>) {
        // Keep memory current even if persistence fails, so an old profile cannot roll back a manual set.
        values.putAll(changes)
        val props = Properties()
        values.forEach { (name, value) -> props.setProperty(name, value.toString()) }
        val atomic = AtomicFile(file)
        var output = atomic.startWrite()
        try {
            props.store(output, null)
            atomic.finishWrite(output)
        } catch (error: Throwable) {
            atomic.failWrite(output)
            throw error
        }
    }
}
