package io.github.twtwilight.sponsorskipper.xposed

import android.app.Activity
import android.app.Application
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Canvas
import android.os.Build
import android.util.Log
import android.view.View
import android.widget.ProgressBar
import android.widget.SeekBar
import de.robv.android.xposed.IXposedHookLoadPackage
import de.robv.android.xposed.IXposedHookZygoteInit
import de.robv.android.xposed.XC_MethodHook
import de.robv.android.xposed.XC_MethodReplacement
import de.robv.android.xposed.XposedBridge
import de.robv.android.xposed.XposedHelpers
import de.robv.android.xposed.callbacks.XC_LoadPackage
import io.github.twtwilight.sponsorskipper.ai.ModelLocator
import io.github.twtwilight.sponsorskipper.ai.NativeLibLoader
import io.github.twtwilight.sponsorskipper.dexkit.BiliDexFinder
import io.github.twtwilight.sponsorskipper.dexkit.DexKitCache
import io.github.twtwilight.sponsorskipper.ipc.SettingsRepository
import io.github.twtwilight.sponsorskipper.model.HookHealthReport
import io.github.twtwilight.sponsorskipper.model.HookItemStatus
import org.json.JSONArray
import org.json.JSONObject
import java.lang.ref.WeakReference
import java.lang.reflect.Method
import java.lang.reflect.Proxy
import java.util.Collections
import java.util.WeakHashMap
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

class XposedEntry : IXposedHookZygoteInit, IXposedHookLoadPackage {

    companion object {
        private const val TAG = "SponsorSkipperX"
        private const val LOG = "[SponsorSkipperX]"
        private const val SETTINGS_PREF_KEY = "ssx_sponsor_skipper_settings"

        private val SUPPORTED_TARGETS = setOf(
            "tv.danmaku.bili",
            "com.bilibili.app.in",
            "com.bilibili.app.blue",
        )
        private val initialized = AtomicBoolean(false)
        private val bgExecutor = Executors.newSingleThreadExecutor()

        @Volatile
        private var discoveredSeekBarClassNames: Set<String> = emptySet()

        private val seekBarClassCache: MutableMap<Class<*>, Boolean> =
            Collections.synchronizedMap(WeakHashMap())
        private val corePlayerStreams: MutableMap<Any, ExtractedAudioStream> =
            Collections.synchronizedMap(WeakHashMap())
        private val ijkPlayerStreams: MutableMap<Any, ExtractedAudioStream> =
            Collections.synchronizedMap(WeakHashMap())
    }

    override fun initZygote(startupParam: IXposedHookZygoteInit.StartupParam) {
        NativeLibLoader.moduleApkPath = startupParam.modulePath
    }

    override fun handleLoadPackage(lpparam: XC_LoadPackage.LoadPackageParam) {
        // 1. Self-hook to verify activation inside SettingsActivity
        if (lpparam.packageName == ModelLocator.MODULE_PACKAGE) {
            runCatching {
                XposedHelpers.findAndHookMethod(
                    ModuleStatus::class.java.name,
                    lpparam.classLoader,
                    "isModuleActive",
                    XC_MethodReplacement.returnConstant(true),
                )
                XposedHelpers.findAndHookMethod(
                    ModuleStatus::class.java.name,
                    lpparam.classLoader,
                    "getXposedBridgeVersion",
                    XC_MethodReplacement.returnConstant(XposedBridge.getXposedVersion()),
                )
            }
            return
        }

        if (lpparam.packageName !in SUPPORTED_TARGETS) return
        if (lpparam.processName != lpparam.packageName) return

        logI("Loaded for ${lpparam.packageName} (module=${NativeLibLoader.moduleApkPath})")

        runCatching {
            XposedHelpers.findAndHookMethod(
                Application::class.java,
                "attach",
                Context::class.java,
                object : XC_MethodHook() {
                    override fun afterHookedMethod(param: MethodHookParam) {
                        if (!initialized.compareAndSet(false, true)) return
                        val ctx = param.args[0] as? Context ?: return
                        val apkPath = lpparam.appInfo?.sourceDir ?: ctx.applicationInfo.sourceDir
                        val hostClassLoader = ctx.classLoader ?: lpparam.classLoader

                        PlaybackSessionController.init(ctx)
                        registerHostSyncReceiver(ctx)
                        installOnnxRuntimeLoaderHook(ctx)
                        installActivityTrackerHook()
                        val seekBarStatus = installSeekBarDrawHook()
                        val ijkStatus = installIjkPlayerHooks(hostClassLoader)

                        bgExecutor.execute {
                            runCatching {
                                val (sigs, fromCache) = BiliDexFinder.findOrLoadCached(
                                    context = ctx,
                                    packageName = lpparam.packageName,
                                    apkPath = apkPath,
                                    classLoader = hostClassLoader,
                                )
                                discoveredSeekBarClassNames = sigs.seekBarClasses.toSet()
                                seekBarClassCache.clear()
                                installDiscoveredHooks(ctx, hostClassLoader, sigs, fromCache, ijkStatus, seekBarStatus)
                            }.onFailure { err ->
                                logW("DexKit init failed: ${err.message}")
                            }
                        }
                    }
                },
            )
        }.onFailure {
            logW("Failed to hook Application.attach: ${it.message}")
        }
    }

    private fun installDiscoveredHooks(
        context: Context,
        classLoader: ClassLoader,
        sigs: DexKitCache.BiliHookSignatures,
        fromCache: Boolean,
        ijkStatus: HookItemStatus,
        seekBarStatus: HookItemStatus,
    ) {
        val statuses = mutableListOf<HookItemStatus>()
        statuses += hookPlayerCoreServices(classLoader, sigs)
        statuses += ijkStatus
        statuses += seekBarStatus.copy(
            detail = if (sigs.seekBarClasses.isNotEmpty()) {
                "ProgressBar.onDraw + ${sigs.seekBarClasses.size} 个进度条子类"
            } else {
                seekBarStatus.detail
            },
        )
        statuses += hookHelpSettingsEntry(classLoader, sigs)

        val report = HookHealthReport(
            targetPackage = sigs.packageName,
            targetVersionName = sigs.versionName,
            targetVersionCode = sigs.versionCode,
            dexKitVersion = BiliDexFinder.DEXKIT_VERSION,
            dexKitScanMs = sigs.scanElapsedMs,
            fromCache = fromCache,
            xposedVersion = runCatching { XposedBridge.getXposedVersion() }.getOrDefault(0),
            updatedAtMs = System.currentTimeMillis(),
            hooks = statuses,
        )
        SettingsRepository.saveHookHealth(context, report)
        logI(
            "Hooks ready (${report.matchedCount}/${statuses.size}, cache=$fromCache, scan=${sigs.scanElapsedMs}ms): " +
                statuses.joinToString(" | ") { "${it.name}=${it.matched}(${it.detail})" },
        )
    }

    private fun hookPlayerCoreServices(
        classLoader: ClassLoader,
        sigs: DexKitCache.BiliHookSignatures,
    ): HookItemStatus {
        var hookedCount = 0
        val matchedNames = mutableListOf<String>()

        // Prefer real concrete core services; skip thin anonymous wrapper providers if we already have real impls
        val realCandidates = sigs.playerCoreClasses.filterNot { it.contains("$") || it.contains("Provider", true) }
        val targets = if (realCandidates.isNotEmpty()) realCandidates.take(4) else sigs.playerCoreClasses.take(4)

        for (clsName in targets) {
            runCatching {
                val cls = classLoader.loadClass(clsName)
                val seekM = findMethodSafe(cls, "seekTo", Int::class.javaPrimitiveType, Boolean::class.javaPrimitiveType)
                    ?: findMethodSafe(cls, "seekTo", Int::class.javaPrimitiveType)
                    ?: findMethodSafe(cls, "seekTo", Long::class.javaPrimitiveType)
                val posM = findMethodSafe(cls, "getCurrentPosition")
                val durM = findMethodSafe(cls, "getDuration")
                val stateM = findMethodSafe(cls, "getState")
                val speedM = findMethodSafe(cls, "getPlaySpeed", Boolean::class.javaPrimitiveType)
                    ?: findMethodSafe(cls, "getPlaySpeed")
                if (seekM == null || posM == null) return@runCatching

                fun makeHandle(obj: Any) = PlaybackSessionController.PlayerHandle(
                    instanceRef = WeakReference(obj),
                    seekMethod = seekM,
                    positionMethod = posM,
                    durationMethod = durM,
                    isPlayingMethod = null,
                    stateMethod = stateM,
                    speedMethod = speedM,
                    label = "CoreService(${cls.simpleName})",
                )

                for (m in cls.declaredMethods) {
                    when (m.name) {
                        "setMediaResource" -> {
                            XposedBridge.hookMethod(m, object : XC_MethodHook() {
                                override fun afterHookedMethod(param: MethodHookParam) {
                                    val player = param.thisObject ?: return
                                    val mediaRes = param.args?.firstOrNull { it != null && it.javaClass.name.endsWith(".MediaResource") }
                                    val mediaItem = param.args?.firstOrNull {
                                        it != null && it.javaClass.name.contains("MediaItem") && !it.javaClass.name.endsWith("Params")
                                    }
                                    val info = extractFromCoreServiceAndArgs(player, mediaItem, mediaRes) ?: return
                                    corePlayerStreams[player] = info
                                    val autoStart = param.args?.firstOrNull { it is Boolean } as? Boolean ?: false
                                    val handle = makeHandle(player)
                                    if (autoStart || handle.isPlaying()) {
                                        PlaybackSessionController.onActivePlaybackStarted(
                                            handle = handle,
                                            isPrimary = true,
                                            videoKey = info.videoKey,
                                            audioUrls = info.audioUrls,
                                            headers = info.headers,
                                            durationHintSec = info.durationSec,
                                            sourceTag = "CoreService.setMediaResource",
                                        )
                                    }
                                }
                            })
                        }
                        "play", "resume" -> {
                            XposedBridge.hookMethod(m, object : XC_MethodHook() {
                                override fun afterHookedMethod(param: MethodHookParam) {
                                    val player = param.thisObject ?: return
                                    val handle = makeHandle(player)
                                    val info = corePlayerStreams[player]
                                        ?: extractFromCoreServiceAndArgs(player, null, null)?.also { corePlayerStreams[player] = it }
                                    if (info != null) {
                                        PlaybackSessionController.onActivePlaybackStarted(
                                            handle = handle,
                                            isPrimary = true,
                                            videoKey = info.videoKey,
                                            audioUrls = info.audioUrls,
                                            headers = info.headers,
                                            durationHintSec = info.durationSec,
                                            sourceTag = "CoreService.${m.name}",
                                        )
                                    } else {
                                        PlaybackSessionController.registerPrimaryPlayer(handle)
                                    }
                                }
                            })
                        }
                        "removeCurrentSource", "release" -> {
                            XposedBridge.hookMethod(m, object : XC_MethodHook() {
                                override fun afterHookedMethod(param: MethodHookParam) {
                                    param.thisObject?.let { corePlayerStreams.remove(it) }
                                }
                            })
                        }
                        "seekTo" -> {
                            XposedBridge.hookMethod(m, object : XC_MethodHook() {
                                override fun beforeHookedMethod(param: MethodHookParam) {
                                    val player = param.thisObject ?: return
                                    PlaybackSessionController.registerPrimaryPlayer(makeHandle(player))
                                    PlaybackSessionController.onUserSeekDetected()
                                }
                            })
                        }
                    }
                }
                hookedCount++
                matchedNames += cls.simpleName
            }.onFailure {
                logW("Failed hooking CoreService $clsName: ${it.message}")
            }
        }

        return HookItemStatus(
            name = "PlayerCoreService (DexKit)",
            matched = hookedCount > 0,
            detail = if (hookedCount > 0) matchedNames.joinToString(", ") else "未匹配（使用 IjkMediaPlayer 通道）",
        )
    }

    private fun installIjkPlayerHooks(classLoader: ClassLoader): HookItemStatus {
        var hooked = false
        runCatching {
            val ijkCls = classLoader.loadClass("tv.danmaku.ijk.media.player.IjkMediaPlayer")
            val seekM = findMethodSafe(ijkCls, "seekTo", Long::class.javaPrimitiveType)
                ?: findMethodSafe(ijkCls, "seekTo", Long::class.javaPrimitiveType, Boolean::class.javaPrimitiveType)
            val posM = findMethodSafe(ijkCls, "getCurrentPosition")
            val durM = findMethodSafe(ijkCls, "getDuration")
            val playingM = findMethodSafe(ijkCls, "isPlaying")

            fun makeHandle(obj: Any) = PlaybackSessionController.PlayerHandle(
                instanceRef = WeakReference(obj),
                seekMethod = seekM,
                positionMethod = posM,
                durationMethod = durM,
                isPlayingMethod = playingM,
                stateMethod = null,
                speedMethod = null,
                label = "IjkMediaPlayer",
            )

            for (m in ijkCls.declaredMethods) {
                when (m.name) {
                    "setIjkMediaPlayerItem" -> {
                        XposedBridge.hookMethod(m, object : XC_MethodHook() {
                            override fun afterHookedMethod(param: MethodHookParam) {
                                val player = param.thisObject ?: return
                                val item = param.args?.firstOrNull() ?: return
                                val info = extractFromIjkPlayerItem(item) ?: return
                                ijkPlayerStreams[player] = info
                                val handle = makeHandle(player)
                                if (handle.isPlaying()) {
                                    PlaybackSessionController.onActivePlaybackStarted(
                                        handle = handle,
                                        isPrimary = false,
                                        videoKey = info.videoKey,
                                        audioUrls = info.audioUrls,
                                        headers = info.headers,
                                        durationHintSec = info.durationSec,
                                        sourceTag = "Ijk.setItem",
                                    )
                                }
                            }
                        })
                    }
                    "start" -> {
                        XposedBridge.hookMethod(m, object : XC_MethodHook() {
                            override fun afterHookedMethod(param: MethodHookParam) {
                                val player = param.thisObject ?: return
                                val handle = makeHandle(player)
                                val info = ijkPlayerStreams[player]
                                if (info != null) {
                                    PlaybackSessionController.onActivePlaybackStarted(
                                        handle = handle,
                                        isPrimary = false,
                                        videoKey = info.videoKey,
                                        audioUrls = info.audioUrls,
                                        headers = info.headers,
                                        durationHintSec = info.durationSec,
                                        sourceTag = "Ijk.start",
                                    )
                                } else {
                                    PlaybackSessionController.registerFallbackPlayer(handle)
                                }
                            }
                        })
                    }
                    "seekTo" -> {
                        XposedBridge.hookMethod(m, object : XC_MethodHook() {
                            override fun beforeHookedMethod(param: MethodHookParam) {
                                val player = param.thisObject ?: return
                                PlaybackSessionController.registerFallbackPlayer(makeHandle(player))
                                PlaybackSessionController.onUserSeekDetected()
                            }
                        })
                    }
                    "reset", "release", "stop" -> {
                        XposedBridge.hookMethod(m, object : XC_MethodHook() {
                            override fun afterHookedMethod(param: MethodHookParam) {
                                param.thisObject?.let { ijkPlayerStreams.remove(it) }
                            }
                        })
                    }
                }
            }
            hooked = true
        }.onFailure {
            logW("IjkMediaPlayer hook skipped: ${it.message}")
        }
        return HookItemStatus(
            name = "IjkMediaPlayer 备用通道",
            matched = hooked,
            detail = if (hooked) "IjkMediaPlayer + DASH Audio" else "未加载",
        )
    }

    private fun installSeekBarDrawHook(): HookItemStatus = runCatching {
        XposedHelpers.findAndHookMethod(
            ProgressBar::class.java,
            "onDraw",
            Canvas::class.java,
            object : XC_MethodHook() {
                override fun afterHookedMethod(param: MethodHookParam) {
                    val pb = param.thisObject as? ProgressBar ?: return
                    if (pb.isIndeterminate || pb.width <= 120) return
                    if (!isBilibiliPlayerProgressBar(pb)) return
                    val canvas = param.args[0] as? Canvas ?: return
                    PlaybackSessionController.onProgressBarDraw(pb, canvas)
                }
            },
        )
        HookItemStatus("进度条片段渲染", true, "ProgressBar.onDraw")
    }.getOrElse {
        HookItemStatus("进度条片段渲染", false, "挂钩失败: ${it.message}")
    }

    private fun isBilibiliPlayerProgressBar(pb: ProgressBar): Boolean {
        val cls = pb.javaClass
        seekBarClassCache[cls]?.let { return it }

        val name = cls.name
        val low = name.lowercase()
        val byClass = when {
            low.contains("volume") || low.contains("brightness") || low.contains("editor") ||
                low.contains("studio") || low.contains("download") || low.contains("loading") -> false
            name in discoveredSeekBarClassNames -> true
            low.contains("playerseek") || low.contains("storyseek") || low.contains("bangumiseek") ||
                low.contains("sectionedseek") || low.contains("seekwidget") ||
                low.contains("playerprogressbar") || low.contains("playerprogress") ||
                low.contains("inlineprogress") || low.contains("bottomprogress") -> true
            else -> false
        }
        if (byClass) {
            seekBarClassCache[cls] = true
            return true
        }
        val id = pb.id
        if (id != View.NO_ID && id > 0) {
            val entryName = runCatching { pb.resources.getResourceEntryName(id).lowercase() }.getOrNull()
            if (entryName != null &&
                !entryName.contains("volume") &&
                !entryName.contains("bright") &&
                !entryName.contains("download") &&
                !entryName.contains("loading") &&
                (entryName.contains("seekbar") || entryName.contains("seek_bar") ||
                    entryName.contains("player_progress") || entryName.contains("bottom_progress") ||
                    (pb is SeekBar && entryName.contains("progress")))
            ) {
                return true
            }
        }
        if (low.startsWith("android.") || low.startsWith("androidx.")) return false
        seekBarClassCache[cls] = false
        return false
    }

    /**
     * Injects a standalone Preference entry into Bilibili's "我的 -> 设置 -> 关于哔哩哔哩" (HelpFragment)
     * without overwriting `JoinUs` so it coexists peacefully with BBZQ.
     */
    private fun hookHelpSettingsEntry(
        classLoader: ClassLoader,
        sigs: DexKitCache.BiliHookSignatures,
    ): HookItemStatus {
        var count = 0
        for (clsName in sigs.helpFragmentClasses.distinct()) {
            val cls = runCatching { classLoader.loadClass(clsName) }.getOrNull() ?: continue
            val onActivityCreated = cls.methods.firstOrNull { it.name == "onActivityCreated" && it.parameterCount == 1 }
                ?: cls.declaredMethods.firstOrNull { it.name == "onActivityCreated" && it.parameterCount == 1 }
                ?: continue
            runCatching {
                XposedBridge.hookMethod(onActivityCreated, object : XC_MethodHook() {
                    override fun afterHookedMethod(param: MethodHookParam) {
                        param.thisObject?.let { injectPreferenceIntoHelpFragment(it) }
                    }
                })
                count++
            }
        }
        return HookItemStatus(
            name = "哔哩哔哩关于页入口",
            matched = count > 0,
            detail = if (count > 0) "关于哔哩哔哩 → SponsorSkipperX ($count)" else "未匹配 HelpFragment",
        )
    }

    private fun injectPreferenceIntoHelpFragment(fragment: Any) {
        runCatching {
            val activity = XposedHelpers.callMethod(fragment, "getActivity") as? Activity ?: return
            val existing = runCatching { XposedHelpers.callMethod(fragment, "findPreference", SETTINGS_PREF_KEY) }.getOrNull()
            if (existing != null) return

            val screen = XposedHelpers.callMethod(fragment, "getPreferenceScreen") ?: return
            val prefClass = resolvePreferenceClass(fragment, screen) ?: return
            val prefCtor = prefClass.constructors.firstOrNull {
                it.parameterCount == 1 && Context::class.java.isAssignableFrom(it.parameterTypes[0])
            } ?: return

            val pref = prefCtor.newInstance(activity)
            runCatching { XposedHelpers.callMethod(pref, "setKey", SETTINGS_PREF_KEY) }
            runCatching { XposedHelpers.callMethod(pref, "setTitle", "SponsorSkipperX") }
            runCatching { XposedHelpers.callMethod(pref, "setSummary", "本地纯音频 AI 自动跳过广告设置") }
            runCatching { XposedHelpers.callMethod(pref, "setPersistent", false) }
            runCatching { XposedHelpers.callMethod(pref, "setOrder", -10) }

            val setter = pref.javaClass.methods.firstOrNull {
                it.name == "setOnPreferenceClickListener" && it.parameterCount == 1 && it.parameterTypes[0].isInterface
            }
            if (setter != null) {
                val iface = setter.parameterTypes[0]
                val listener = Proxy.newProxyInstance(iface.classLoader, arrayOf(iface)) { proxy, method, args ->
                    when (method.name) {
                        "onPreferenceClick" -> {
                            openModuleSettings(activity)
                            true
                        }
                        "equals" -> proxy === args?.getOrNull(0)
                        "hashCode" -> System.identityHashCode(proxy)
                        "toString" -> "SponsorSkipperXPrefClick"
                        else -> if (method.returnType == Boolean::class.javaPrimitiveType) false else null
                    }
                }
                setter.invoke(pref, listener)
            }
            XposedHelpers.callMethod(screen, "addPreference", pref)
            logI("Injected SponsorSkipperX entry into ${fragment.javaClass.simpleName}")
        }.onFailure {
            logW("HelpFragment entry inject failed: ${it.message}")
        }
    }

    private fun resolvePreferenceClass(fragment: Any, screen: Any): Class<*>? {
        val cl = screen.javaClass.classLoader ?: fragment.javaClass.classLoader
        for (name in listOf("androidx.preference.Preference", "android.preference.Preference")) {
            val c = runCatching { Class.forName(name, false, cl) }.getOrNull()
            if (c != null && c.isAssignableFrom(screen.javaClass)) return c
        }
        return null
    }

    private fun openModuleSettings(activity: Activity) {
        runCatching {
            val intent = Intent().apply {
                setClassName(ModelLocator.MODULE_PACKAGE, "io.github.twtwilight.sponsorskipper.ui.SettingsActivity")
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                putExtras(SettingsRepository.buildHostSnapshotBundle(activity))
            }
            activity.startActivity(intent)
        }.onFailure {
            logW("Failed launching SettingsActivity: ${it.message}")
        }
    }

    private fun registerHostSyncReceiver(context: Context) {
        val appCtx = context.applicationContext ?: context
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(ctx: Context?, intent: Intent?) {
                val targetCtx = ctx ?: appCtx
                bgExecutor.execute {
                    val ok = SettingsRepository.pushHostSnapshotToModule(targetCtx)
                    logI("Host snapshot sync requested -> ok=$ok")
                }
            }
        }
        val filter = IntentFilter(SettingsRepository.ACTION_REQUEST_HOST_SYNC)
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                appCtx.registerReceiver(receiver, filter, Context.RECEIVER_EXPORTED)
            } else {
                appCtx.registerReceiver(receiver, filter)
            }
        }.onFailure {
            logW("registerHostSyncReceiver failed: ${it.message}")
        }
    }

    private fun installOnnxRuntimeLoaderHook(context: Context) {
        val appCtx = context.applicationContext ?: context
        runCatching {
            val ortCls = Class.forName("ai.onnxruntime.OnnxRuntime", false, XposedEntry::class.java.classLoader)
            val loadMethod = ortCls.getDeclaredMethod("load", String::class.java).apply { isAccessible = true }
            XposedBridge.hookMethod(
                loadMethod,
                object : XC_MethodReplacement() {
                    override fun replaceHookedMethod(param: MethodHookParam): Any? {
                        val libName = param.args?.firstOrNull() as? String ?: return null
                        if (libName == "onnxruntime4j_jni") {
                            NativeLibLoader.ensureLoaded(appCtx, "onnxruntime")
                        }
                        if (!NativeLibLoader.ensureLoaded(appCtx, libName)) {
                            throw UnsatisfiedLinkError("NativeLibLoader failed for $libName")
                        }
                        return null
                    }
                },
            )
            logI("Hooked ai.onnxruntime.OnnxRuntime.load(String)")
        }.onFailure {
            logW("Failed hooking OnnxRuntime.load: ${it.message}")
        }
    }

    private fun installActivityTrackerHook() {
        runCatching {
            XposedHelpers.findAndHookMethod(
                Activity::class.java,
                "onResume",
                object : XC_MethodHook() {
                    override fun afterHookedMethod(param: MethodHookParam) {
                        val activity = param.thisObject as? Activity ?: return
                        PlaybackSessionController.onActivityResumed(activity)
                    }
                },
            )
        }
    }

    // ── Stream Extractors ────────────────────────────────────────────────────

    private data class ExtractedAudioStream(
        val videoKey: String,
        val audioUrls: List<String>,
        val durationSec: Double,
        val headers: Map<String, String> = emptyMap(),
    )

    private data class AudioTrackCandidate(
        val id: Int,
        val bandwidth: Int,
        val urls: List<String>,
    )

    private fun extractFromCoreServiceAndArgs(
        player: Any,
        mediaItemArg: Any?,
        mediaResArg: Any?,
    ): ExtractedAudioStream? {
        val mediaItem = mediaItemArg ?: runCatching {
            findMethodSafe(player.javaClass, "getCurrentMediaItem")?.invoke(player)
        }.getOrNull()

        val realIjkItem = mediaItem?.let { mi ->
            runCatching { findMethodSafe(mi.javaClass, "realMediaItem")?.invoke(mi) }.getOrNull() ?: mi
        }

        val fromIjk = realIjkItem?.let { extractFromIjkPlayerItem(it) }
        if (fromIjk != null) {
            if (fromIjk.durationSec > 0.0) return fromIjk
            val mediaRes = mediaResArg ?: runCatching {
                findMethodSafe(player.javaClass, "getMediaResource")?.invoke(player)
            }.getOrNull()
            val resDur = mediaRes?.let { extractDurationFromMediaResource(it) } ?: 0.0
            return if (resDur > 0.0) fromIjk.copy(durationSec = resDur) else fromIjk
        }

        val mediaRes = mediaResArg ?: runCatching {
            findMethodSafe(player.javaClass, "getMediaResource")?.invoke(player)
        }.getOrNull() ?: return null

        val fromRes = extractFromMediaResource(mediaRes) ?: return null
        val exactCid = realIjkItem?.let { item ->
            runCatching {
                (findMethodSafe(item.javaClass, "getCid")?.invoke(item) as? Number)?.toLong()
                    ?: (XposedHelpers.getObjectField(item, "mCid") as? Number)?.toLong()
                    ?: 0L
            }.getOrDefault(0L)
        } ?: 0L
        return if (exactCid > 0L) fromRes.copy(videoKey = "cid:$exactCid") else fromRes
    }

    private fun extractDurationFromMediaResource(mediaResource: Any): Double = runCatching {
        val json = findMethodSafe(mediaResource.javaClass, "toJsonObject")?.invoke(mediaResource) as? JSONObject
            ?: return 0.0
        val ms = json.optLong("timelength", 0L)
        if (ms > 1000L) ms / 1000.0 else 0.0
    }.getOrDefault(0.0)

    private fun extractFromMediaResource(mediaResource: Any): ExtractedAudioStream? = runCatching {
        val json = findMethodSafe(mediaResource.javaClass, "toJsonObject")?.invoke(mediaResource) as? JSONObject
            ?: return null
        val timeLenMs = json.optLong("timelength", 0L)
        val durSec = if (timeLenMs > 1000L) timeLenMs / 1000.0 else 0.0

        val candidates = mutableListOf<AudioTrackCandidate>()
        val audioArr = json.optJSONObject("dash")?.optJSONArray("audio")
        if (audioArr != null) {
            for (i in 0 until audioArr.length()) {
                val item = audioArr.optJSONObject(i) ?: continue
                if (item.optInt("dash_drm_type", 0) > 0) continue
                val urls = collectUrlsFromJsonItem(item)
                if (urls.isNotEmpty()) {
                    candidates += AudioTrackCandidate(item.optInt("id", 0), item.optInt("bandwidth", Int.MAX_VALUE), urls)
                }
            }
        }
        val best = pickBestAudioCandidate(candidates)
        if (best != null) {
            return ExtractedAudioStream(deriveVideoKeyFromUrl(best.urls.first()), best.urls, durSec)
        }

        val vodList = json.optJSONObject("vod_index")?.optJSONArray("vod_list")
        if (vodList != null) {
            for (i in 0 until vodList.length()) {
                val seg0 = vodList.optJSONObject(i)?.optJSONArray("segment_list")?.optJSONObject(0) ?: continue
                val urls = collectUrlsFromJsonItem(seg0)
                if (urls.isNotEmpty()) {
                    return ExtractedAudioStream(deriveVideoKeyFromUrl(urls.first()), urls, durSec)
                }
            }
        }
        null
    }.getOrNull()

    private fun collectUrlsFromJsonItem(item: JSONObject): List<String> {
        val urls = mutableListOf<String>()
        for (field in listOf("base_url", "baseUrl", "url")) {
            val u = item.optString(field, "")
            if (u.startsWith("http")) urls += u
        }
        for (arrField in listOf("backup_url", "backupUrl", "backup_urls")) {
            val arr: JSONArray? = item.optJSONArray(arrField)
            if (arr != null) {
                for (j in 0 until arr.length()) {
                    val u = arr.optString(j, "")
                    if (u.startsWith("http")) urls += u
                }
            }
        }
        return urls.distinct()
    }

    private fun extractFromIjkPlayerItem(item: Any): ExtractedAudioStream? = runCatching {
        val cid = runCatching {
            (findMethodSafe(item.javaClass, "getCid")?.invoke(item) as? Number)?.toLong()
                ?: (XposedHelpers.getObjectField(item, "mCid") as? Number)?.toLong()
                ?: 0L
        }.getOrDefault(0L)

        val asset = runCatching { XposedHelpers.getObjectField(item, "mMediaAsset") }.getOrNull() ?: return null
        val streamList = runCatching {
            findMethodSafe(asset.javaClass, "getStreamList")?.invoke(asset) as? List<*>
                ?: XposedHelpers.getObjectField(asset, "streamList") as? List<*>
        }.getOrNull() ?: return null

        val candidates = mutableListOf<AudioTrackCandidate>()
        var durMs = 0L

        for (stream in streamList) {
            if (stream == null) continue
            val streamType = runCatching {
                findMethodSafe(stream.javaClass, "getStreamType")?.invoke(stream)?.toString()
            }.getOrNull() ?: continue
            if (streamType != "DASH_AUDIO" && streamType != "NORMAL") continue
            val drmType = runCatching {
                (findMethodSafe(stream.javaClass, "getDrmType")?.invoke(stream) as? Number)?.toInt() ?: 0
            }.getOrDefault(0)
            if (drmType > 0) continue

            val id = runCatching { (findMethodSafe(stream.javaClass, "getId")?.invoke(stream) as? Number)?.toInt() ?: 0 }.getOrDefault(0)
            val bw = runCatching { (findMethodSafe(stream.javaClass, "getBandwidth")?.invoke(stream) as? Number)?.toInt() ?: Int.MAX_VALUE }.getOrDefault(Int.MAX_VALUE)

            val segList = runCatching {
                findMethodSafe(stream.javaClass, "getSegmentList")?.invoke(stream) as? List<*>
                    ?: XposedHelpers.getObjectField(stream, "segmentList") as? List<*>
            }.getOrNull() ?: continue

            val urls = mutableListOf<String>()
            for (seg in segList) {
                if (seg == null) continue
                val segDur = runCatching {
                    (findMethodSafe(seg.javaClass, "getDuration")?.invoke(seg) as? Number)?.toLong() ?: 0L
                }.getOrDefault(0L)
                if (segDur > durMs) durMs = segDur

                val u = runCatching { findMethodSafe(seg.javaClass, "getUrl")?.invoke(seg) as? String }.getOrNull()
                if (!u.isNullOrBlank() && u.startsWith("http")) urls += u
                val backups = runCatching { findMethodSafe(seg.javaClass, "getBackupUrls")?.invoke(seg) as? List<*> }.getOrNull()
                backups?.forEach { b ->
                    if (b is String && b.startsWith("http")) urls += b
                }
            }
            if (urls.isNotEmpty()) {
                candidates += AudioTrackCandidate(id, bw, urls.distinct())
            }
        }

        val best = pickBestAudioCandidate(candidates) ?: return null
        val key = if (cid > 0L) "cid:$cid" else deriveVideoKeyFromUrl(best.urls.first())
        val durSec = if (durMs > 1000L) durMs / 1000.0 else 0.0
        val headers = extractHeadersFromItem(item)
        ExtractedAudioStream(key, best.urls, durSec, headers)
    }.getOrNull()

    private fun extractHeadersFromItem(item: Any): Map<String, String> {
        val out = LinkedHashMap<String, String>()
        runCatching {
            val cfg = runCatching { XposedHelpers.getObjectField(item, "mConfigParams") }.getOrNull()
                ?: runCatching { findMethodSafe(item.javaClass, "getConfigParams")?.invoke(item) }.getOrNull()
                ?: return out
            for (fieldName in listOf("mUserAgent", "userAgent")) {
                val ua = runCatching { XposedHelpers.getObjectField(cfg, fieldName) as? String }.getOrNull()
                if (!ua.isNullOrBlank()) out["User-Agent"] = ua
            }
            for (fieldName in listOf("mHeaders", "headers")) {
                val raw = runCatching { XposedHelpers.getObjectField(cfg, fieldName) }.getOrNull()
                if (raw is Map<*, *>) {
                    raw.forEach { (k, v) ->
                        if (k is String && v is String && k.isNotBlank() && v.isNotBlank()) out[k] = v
                    }
                } else if (raw is String && raw.contains(":")) {
                    raw.lines().forEach { line ->
                        val idx = line.indexOf(':')
                        if (idx > 0) {
                            val k = line.substring(0, idx).trim()
                            val v = line.substring(idx + 1).trim()
                            if (k.isNotBlank() && v.isNotBlank()) out[k] = v
                        }
                    }
                }
            }
        }
        return out
    }

    private fun pickBestAudioCandidate(candidates: List<AudioTrackCandidate>): AudioTrackCandidate? {
        if (candidates.isEmpty()) return null
        val standardAac = candidates.filter { it.id in setOf(30216, 30232, 30280) }
        val pool = if (standardAac.isNotEmpty()) standardAac else candidates
        return pool.minWithOrNull(compareBy<AudioTrackCandidate> { it.bandwidth }.thenBy { it.id })
    }

    private fun deriveVideoKeyFromUrl(url: String): String {
        val m = Regex("/([0-9]{6,15})(?:-[0-9]+-[0-9]+)?\\.(?:m4s|mp4|flv)").find(url)
        if (m != null) return "cid:${m.groupValues[1]}"
        return "url:${url.substringBefore('?').hashCode()}"
    }

    private fun findMethodSafe(cls: Class<*>, name: String, vararg paramTypes: Class<*>?): Method? {
        val exact = paramTypes.filterNotNull().toTypedArray()
        var cur: Class<*>? = cls
        while (cur != null && cur != Any::class.java) {
            runCatching {
                return cur!!.getDeclaredMethod(name, *exact).apply { isAccessible = true }
            }
            cur = cur.superclass
        }
        return null
    }

    private fun logI(msg: String) {
        Log.i(TAG, msg)
        runCatching { XposedBridge.log("$LOG $msg") }
    }

    private fun logW(msg: String) {
        Log.w(TAG, msg)
        runCatching { XposedBridge.log("$LOG [WARN] $msg") }
    }
}
