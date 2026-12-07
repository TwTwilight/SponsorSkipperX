package io.github.twtwilight.sponsorskipper.dexkit

import android.content.Context
import android.content.pm.PackageInfo
import android.os.Build
import android.os.SystemClock
import android.util.Log
import io.github.twtwilight.sponsorskipper.ai.NativeLibLoader
import io.github.twtwilight.sponsorskipper.dexkit.DexKitCache.BiliHookSignatures
import io.github.twtwilight.sponsorskipper.ipc.SettingsRepository
import org.luckypray.dexkit.DexKitBridge
import java.lang.reflect.Modifier

/**
 * Cross-version Bilibili Android (7.x / 8.x / 9.x) DEX symbol scanner powered by LuckyPray DexKit 2.3.1.
 */
object BiliDexFinder {

    private const val TAG = "SponsorSkipperX"
    const val DEXKIT_VERSION = "2.3.1"

    data class SelfDiagnosticResult(
        val nativeLibraryOk: Boolean,
        val scanMs: Long,
        val matchedClasses: List<String>,
        val error: String? = null,
    )

    fun ensureNativeLoaded(context: Context? = null): Boolean =
        NativeLibLoader.ensureLoaded(context, "dexkit")

    private fun getVersionCode(pkgInfo: PackageInfo): Long =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) pkgInfo.longVersionCode
        else @Suppress("DEPRECATION") pkgInfo.versionCode.toLong()

    fun findOrLoadCached(
        context: Context,
        packageName: String,
        apkPath: String,
        classLoader: ClassLoader? = null,
    ): Pair<BiliHookSignatures, Boolean> {
        val pkgInfo = runCatching { context.packageManager.getPackageInfo(packageName, 0) }.getOrNull()
        val versionCode = pkgInfo?.let { getVersionCode(it) } ?: 0L
        val versionName = pkgInfo?.versionName.orEmpty()
        val lastUpdateTime = pkgInfo?.lastUpdateTime ?: 0L
        val forceRescanTs = SettingsRepository.readForceSymbolRescanTs(context)

        DexKitCache.load(context, packageName, versionCode, lastUpdateTime, forceRescanTs)?.let { cached ->
            return cached to true
        }

        val scanned = scanBilibiliApk(context, packageName, versionName, apkPath, classLoader, versionCode, lastUpdateTime)
        if (scanned.hasAnyMatch()) {
            DexKitCache.save(context, scanned)
        }
        return scanned to false
    }

    private fun scanBilibiliApk(
        context: Context?,
        packageName: String,
        versionName: String,
        apkPath: String,
        classLoader: ClassLoader?,
        versionCode: Long,
        lastUpdateTime: Long,
    ): BiliHookSignatures {
        val t0 = SystemClock.elapsedRealtime()
        if (!ensureNativeLoaded(context)) {
            return BiliHookSignatures(
                packageName = packageName,
                versionName = versionName,
                versionCode = versionCode,
                lastUpdateTime = lastUpdateTime,
                scanElapsedMs = SystemClock.elapsedRealtime() - t0,
            )
        }

        val playerCoreClasses = LinkedHashSet<String>()
        val seekBarClasses = LinkedHashSet<String>()
        val helpFragmentClasses = LinkedHashSet<String>()

        val hasSplits = runCatching {
            val splits = context?.applicationInfo?.splitSourceDirs
            splits != null && splits.isNotEmpty()
        }.getOrDefault(false)

        runCatching {
            val bridge = if (hasSplits && classLoader != null) {
                DexKitBridge.create(classLoader, true)
            } else {
                DexKitBridge.create(apkPath)
            }
            bridge.use { b ->
                // 1. Concrete IPlayerCoreService implementations (prioritize real impl over anonymous delegates)
                runCatching {
                    val impls = b.findClass {
                        matcher {
                            interfaces { add("tv.danmaku.biliplayerv2.service.IPlayerCoreService") }
                        }
                    }
                    val concrete = impls.filter {
                        !Modifier.isInterface(it.modifiers) && !Modifier.isAbstract(it.modifiers)
                    }
                    // Put non-anonymous / non-provider classes first (e.g. R8 root-package `hl12` or `PlayerCoreServiceImpl`)
                    val sorted = concrete.sortedBy { cls ->
                        when {
                            cls.name.contains("$") -> 2
                            cls.name.contains("Provider", true) -> 2
                            else -> 0
                        }
                    }
                    sorted.forEach { playerCoreClasses += it.name }
                }

                // 1b. Signature-based fallback if interface name ever changes
                if (playerCoreClasses.isEmpty()) {
                    runCatching {
                        val sigMatches = b.findClass {
                            matcher {
                                addMethod { name = "setMediaResource" }
                                addMethod { name = "getCurrentPosition" }
                                addMethod { name = "getDuration" }
                                addMethod { name = "seekTo" }
                            }
                        }
                        sigMatches
                            .filter { !Modifier.isInterface(it.modifiers) && !Modifier.isAbstract(it.modifiers) }
                            .forEach { playerCoreClasses += it.name }
                    }
                }

                // 2. Player SeekBar subclasses (2-hop inheritance for R8-obfuscated AppCompatSeekBar bases)
                runCatching {
                    val directSeekBars = b.findClass {
                        matcher { superClass = "androidx.appcompat.widget.AppCompatSeekBar" }
                    }
                    val baseNames = LinkedHashSet<String>()
                    for (cls in directSeekBars) {
                        val n = cls.name
                        if (isRelevantSeekBarCandidate(n)) seekBarClasses += n
                        if (!n.contains('.') || n.startsWith("com.bilibili.") || n.startsWith("tv.danmaku.")) {
                            baseNames += n
                        }
                    }
                    for (base in baseNames.take(12)) {
                        val subs = b.findClass {
                            matcher { superClass = base }
                        }
                        for (sub in subs) {
                            if (isRelevantSeekBarCandidate(sub.name)) seekBarClasses += sub.name
                        }
                    }
                }

                // 3. About / HelpFragment settings anchor (coexists cleanly with BBZQ)
                runCatching {
                    val matches = b.findClass {
                        searchPackages("com.bilibili.app.preferences")
                        matcher { usingStrings("pref_key_joinus") }
                    }
                    matches.forEach { helpFragmentClasses += it.name }
                }
            }
        }.onFailure {
            Log.e(TAG, "DexKit scan error on $packageName: ${it.message}", it)
        }

        // Always include known unobfuscated HelpFragment names as fallback
        helpFragmentClasses += "com.bilibili.app.preferences.fragment.HelpFragment"
        helpFragmentClasses += "com.bilibili.app.preferences.fragment.WideHelpFragment"

        return BiliHookSignatures(
            packageName = packageName,
            versionName = versionName,
            versionCode = versionCode,
            lastUpdateTime = lastUpdateTime,
            scanElapsedMs = SystemClock.elapsedRealtime() - t0,
            playerCoreClasses = playerCoreClasses.toList(),
            seekBarClasses = seekBarClasses.toList(),
            helpFragmentClasses = helpFragmentClasses.toList(),
        )
    }

    private fun isRelevantSeekBarCandidate(className: String): Boolean {
        val low = className.lowercase()
        if (low.contains("volume") || low.contains("brightness") || low.contains("studio") ||
            low.contains("editor") || low.contains("preference")
        ) {
            return false
        }
        return low.contains("player") || low.contains("seek") || low.contains("story") || low.contains("bangumi")
    }

    fun runSelfDiagnostic(context: Context): SelfDiagnosticResult {
        val t0 = SystemClock.elapsedRealtime()
        if (!ensureNativeLoaded(context)) {
            return SelfDiagnosticResult(false, SystemClock.elapsedRealtime() - t0, emptyList(), "无法加载 libdexkit.so")
        }
        return runCatching {
            val matched = mutableListOf<String>()
            DexKitBridge.create(context.applicationInfo.sourceDir).use { bridge ->
                bridge.findClass {
                    searchPackages("io.github.twtwilight.sponsorskipper")
                    matcher { usingStrings("Invalid CMVN JSON") }
                }.forEach { matched += it.name }
            }
            SelfDiagnosticResult(true, SystemClock.elapsedRealtime() - t0, matched.distinct())
        }.getOrElse { err ->
            SelfDiagnosticResult(false, SystemClock.elapsedRealtime() - t0, emptyList(), err.message)
        }
    }
}
