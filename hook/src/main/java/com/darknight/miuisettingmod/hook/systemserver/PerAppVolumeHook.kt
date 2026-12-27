package com.darknight.miuisettingmod.hook.systemserver

import android.content.Context
import android.media.AudioManager
import android.media.AudioPlaybackConfiguration
import android.os.Handler
import com.darknight.miuisettingmod.hook.base.BaseHook
import com.darknight.miuisettingmod.hook.base.BaseLoad
import com.darknight.miuisettingmod.hook.base.PackageTarget
import com.darknight.miuisettingmod.hook.prefs.HookPrefs
import com.darknight.miuisettingmod.hook.status.HookStatusReporter
import com.darknight.miuisettingmod.hook.xposed.HookHelper
import com.darknight.miuisettingmod.hook.xposed.Reflect
import java.util.concurrent.atomic.AtomicBoolean

class PerAppVolumeLoad : BaseLoad() {
    override val targetPackages = listOf(TARGET_PACKAGE)

    override fun onPackageLoaded(target: PackageTarget) {
        initHook(PerAppVolumeHook(), HookPrefs.getBoolean(KEY, false))
    }

    companion object {
        const val TARGET_PACKAGE = "android"
        const val KEY = "per_app_route_volume"
    }
}

class PerAppVolumeHook : BaseHook() {
    override val key = PerAppVolumeLoad.KEY
    private val reported = AtomicBoolean()

    private inline fun guarded(block: () -> Unit): Boolean {
        try {
            block()
            return true
        } catch (error: Throwable) {
            if (reported.compareAndSet(false, true)) {
                HookHelper.log("$key: native fallback", error)
                HookStatusReporter.markFailed(key, true)
            }
            return false
        }
    }

    override fun init() {
        val service = Reflect.findClass("com.android.server.audio.AudioService", target.classLoader)
        HookHelper.hookAfter(Reflect.findMethod(service, "systemReady")) { param ->
            guarded { install(service, requireNotNull(param.thisObject)) }
        }
    }

    private fun install(service: Class<*>, audio: Any) {
        val context = Reflect.getObjectField(audio, "mContext") as Context
        val handler = Reflect.getObjectField(audio, "mAudioHandler") as Handler
        val stub = Reflect.findClass("com.android.server.audio.PlaybackActivityMonitorStub", service.classLoader)
        val monitor = requireNotNull(Reflect.findMethod(stub, "get").invoke(null))
        val impl = monitor.javaClass
        val apc = AudioPlaybackConfiguration::class.java
        val proxy = Reflect.findClass("android.media.PlayerProxy", service.classLoader)
        val stream = Reflect.findClass("${service.name}\$VolumeStreamState", service.classLoader)
        val streamType = Reflect.findField(stream, "mStreamType")
        val observe = Reflect.findMethod(stream, "observeDevicesForStream_syncVSS", Boolean::class.javaPrimitiveType!!)
        val devices = Reflect.findMethod(service, "getDeviceSetForStreamDirect", Integer.TYPE)
        val active = Reflect.findMethod(service, "getActivePlaybackConfigurations")
        val panel = Reflect.findMethod(service, "getPlayerVolume", String::class.java)
        val original = Reflect.findMethod(impl, "getPlayerVolume", String::class.java)
        val enabled = Reflect.findMethod(impl, "isSoundAssistOpen")
        val music = Reflect.findMethod(impl, "isMusicPlayerActive", apc)
        val uid = Reflect.findMethod(apc, "getClientUid")
        val getProxy = Reflect.findMethod(apc, "getPlayerProxy")
        val conf = Reflect.findField(proxy, "mConf")
        val setVolume = Reflect.findMethod(proxy, "setVolume", java.lang.Float.TYPE)
        val setter = Reflect.findMethod(
            impl, "setPlayerVolume", apc, java.lang.Float.TYPE, String::class.java, Context::class.java,
        )
        val reset = Reflect.findMethod(impl, "resetPlayerVolume", Context::class.java)
        val routing = Reflect.findMethodIfExists(service, "onRoutingUpdatedFromAudioThread")

        val store = RouteVolumeStore()
        val volumes = RouteVolumes(read = store::get, write = store::putAll)
        fun route() = MediaRoute.from(devices.invoke(audio, AudioManager.STREAM_MUSIC) as Set<*>)
        fun isOpen() = enabled.invoke(monitor) == true
        fun packageByUid(player: Any): String? {
            val id = uid.invoke(player) as Int
            if (id < 10000) return null
            return context.packageManager.getNameForUid(id)
        }
        fun packageOf(player: Any): String? =
            if (music.invoke(monitor, player) == true) packageByUid(player) else null

        val refreshState = VolumeRefreshState(route())
        val applyLock = Any()
        val scheduleLock = Any()
        var refreshScheduled = false
        var refreshDelayed = false
        lateinit var refresh: Runnable
        fun requestRefresh(delayMs: Long) {
            synchronized(scheduleLock) {
                if (refreshScheduled) {
                    if (delayMs > 0 || !refreshDelayed) return
                    handler.removeCallbacks(refresh)
                    refreshScheduled = false
                    refreshDelayed = false
                }
                val posted = if (delayMs > 0) handler.postDelayed(refresh, delayMs) else handler.post(refresh)
                if (posted) {
                    refreshScheduled = true
                    refreshDelayed = delayMs > 0
                }
            }
        }
        fun applyRefreshAction(action: RefreshAction) {
            when (action) {
                RefreshAction.NONE -> Unit
                RefreshAction.NOW -> requestRefresh(0)
                RefreshAction.RETRY -> requestRefresh(RETRY_DELAY_MS)
            }
        }
        refresh = Runnable {
            synchronized(scheduleLock) {
                refreshScheduled = false
                refreshDelayed = false
            }
            val sampled = try {
                route()
            } catch (error: Throwable) {
                guarded { throw error }
                guarded { applyRefreshAction(refreshState.samplingFailed()) }
                return@Runnable
            }
            val ticket = refreshState.beginRefresh(sampled) ?: return@Runnable
            var complete = false
            try {
                var playersOk = true
                val outerOk = guarded {
                    if (!isOpen()) return@guarded
                    synchronized(applyLock) {
                        for (player in active.invoke(audio) as List<*>) {
                            if (player == null) continue
                            val ok = guarded playerBlock@{
                                val pkg = packageOf(player) ?: return@playerBlock
                                val value = if (ticket.route == null) {
                                    if (!volumes.hasProfile(pkg)) return@playerBlock
                                    original.invoke(monitor, pkg) as? Float ?: return@playerBlock
                                } else {
                                    volumes.get(pkg, ticket.route) ?: return@playerBlock
                                }
                                val targetProxy = getProxy.invoke(player) ?: return@playerBlock
                                setVolume.invoke(targetProxy, value)
                            }
                            if (!ok) playersOk = false
                        }
                    }
                }
                complete = outerOk && playersOk
            } finally {
                guarded { applyRefreshAction(refreshState.finishRefresh(ticket, complete)) }
            }
        }

        // 仅在 MIUI 自动恢复调用栈替换最终播放器参数，不改原生包名表，也不碰其他音量操作。
        val automatic = ThreadLocal<MediaRoute>()
        HookHelper.hookBefore(setVolume) { param ->
            val selected = automatic.get() ?: return@hookBefore
            guarded {
                val pkg = packageOf(conf.get(param.thisObject)) ?: return@guarded
                volumes.get(pkg, selected)?.let { param.setArg(0, it) }
            }
        }
        for (method in listOf(setter, reset)) {
            HookHelper.intercept(method) { chain ->
                val manual = method == setter && chain.args[2] == "AudioServiceStubImpl"
                if (manual) refreshState.beginManual()
                try {
                    val previous = automatic.get()
                    automatic.remove()
                    try {
                        guarded {
                            if (!isOpen()) return@guarded
                            val selected = route() ?: return@guarded
                            when {
                                method == reset || chain.args[2] == "playerEvent" -> automatic.set(selected)
                                manual && chain.args[3] != null -> {
                                    // 原生 setter 对同 UID 的媒体播放器也会写包名表，记录时不能过滤非媒体 APC。
                                    val pkg = packageByUid(chain.args[0] ?: return@guarded) ?: return@guarded
                                    volumes.remember(pkg, selected, chain.args[1] as Float, original.invoke(monitor, pkg) as Float)
                                }
                            }
                        }
                        synchronized(applyLock) { chain.proceed() }
                    } finally {
                        if (previous == null) automatic.remove() else automatic.set(previous)
                    }
                } finally {
                    if (manual) guarded { applyRefreshAction(refreshState.endManual()) }
                }
            }
        }
        HookHelper.hookAfter(panel) { param ->
            guarded {
                val pkg = param.args[0] as? String ?: return@guarded
                if (isOpen()) volumes.get(pkg, route())?.let { param.result = it }
            }
        }

        // observe 在 VSS 锁下执行：只分类返回值并投递，出锁后由 worker 重新采样和刷新。
        HookHelper.hookAfter(observe) { param ->
            guarded {
                if (streamType.getInt(param.thisObject) == AudioManager.STREAM_MUSIC) {
                    val action = (param.result as? Set<*>)
                        ?.let { refreshState.onRoute(MediaRoute.from(it)) }
                        ?: refreshState.onUnknown()
                    applyRefreshAction(action)
                }
            }
        }
        routing?.let {
            HookHelper.hookAfter(it) { guarded { applyRefreshAction(refreshState.onUnknown()) } }
        }
        HookHelper.log("$key: installed")
    }

    companion object {
        private const val RETRY_DELAY_MS = 250L
    }
}
