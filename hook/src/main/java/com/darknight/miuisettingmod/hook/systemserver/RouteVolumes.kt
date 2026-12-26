package com.darknight.miuisettingmod.hook.systemserver

internal enum class MediaRoute {
    SPEAKER, BLUETOOTH;

    companion object {
        // AudioSystem 内部设备值，不是 AudioDeviceInfo.TYPE_*。混合输出保留原生行为。
        fun from(devices: Set<*>): MediaRoute? = when (devices.singleOrNull()) {
            2, 4194304 -> SPEAKER
            128, 256, 536870912 -> BLUETOOTH
            else -> null
        }
    }
}

internal class RouteVolumes(
    private val read: (String) -> Float?,
    private val write: (Map<String, Float>) -> Unit,
) {
    private fun key(pkg: String, route: MediaRoute) =
        if (route == MediaRoute.SPEAKER) "speaker:$pkg" else "bt:$pkg"

    fun get(pkg: String, route: MediaRoute?): Float? =
        route?.let { read(key(pkg, it))?.takeIf { value -> value in 0f..1f } }

    fun hasProfile(pkg: String): Boolean =
        MediaRoute.entries.any { get(pkg, it) != null }

    @Synchronized
    fun remember(pkg: String, route: MediaRoute?, volume: Float, original: Float) {
        if (route == null || pkg.isBlank() || volume !in 0f..1f) return
        val changes = mutableMapOf(key(pkg, route) to volume)
        // 首次调节前冻结另一档，避免 MIUI 随后的全局包名表写入串档。
        val other = if (route == MediaRoute.SPEAKER) MediaRoute.BLUETOOTH else MediaRoute.SPEAKER
        if (get(pkg, other) == null && original in 0f..1f) changes[key(pkg, other)] = original
        write(changes)
    }
}
