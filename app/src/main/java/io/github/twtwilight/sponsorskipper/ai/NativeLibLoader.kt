package io.github.twtwilight.sponsorskipper.ai

import android.content.Context
import android.os.Build
import android.os.Process
import android.util.Log
import java.io.File
import java.io.FileOutputStream
import java.util.concurrent.ConcurrentHashMap
import java.util.zip.ZipFile

/**
 * Multi-strategy native `.so` loader (combining BBZQ's LspModuleClassLoader direct APK loading
 * with codeCache extraction fallback) for both the companion app and LSPosed/LSPatch host processes.
 */
object NativeLibLoader {

    private const val TAG = "SponsorSkipperX"
    private val loaded = ConcurrentHashMap<String, Boolean>()

    @Volatile
    var moduleApkPath: String? = null

    fun discoverModuleApkPaths(context: Context?): List<String> {
        val paths = LinkedHashSet<String>()
        moduleApkPath?.takeIf { it.isNotBlank() }?.let { paths += it }

        context?.let { ctx ->
            runCatching {
                val info = ctx.packageManager.getApplicationInfo(ModelLocator.MODULE_PACKAGE, 0)
                info.sourceDir?.takeIf { it.isNotBlank() }?.let { paths += it }
                info.splitSourceDirs?.forEach { if (!it.isNullOrBlank()) paths += it }
            }
            if (ctx.packageName == ModelLocator.MODULE_PACKAGE) {
                ctx.applicationInfo?.sourceDir?.takeIf { it.isNotBlank() }?.let { paths += it }
            }
        }

        val cl = NativeLibLoader::class.java.classLoader
        if (cl != null) {
            runCatching {
                val apkField = cl.javaClass.declaredFields.firstOrNull { it.name == "apk" }
                apkField?.isAccessible = true
                (apkField?.get(cl) as? String)?.takeIf { it.isNotBlank() }?.let { paths += it }
            }
            runCatching {
                Regex("module=([^,\\]]+)").find(cl.toString())?.groupValues?.getOrNull(1)?.trim()
                    ?.takeIf { it.isNotBlank() }?.let { paths += it }
            }
        }

        return paths.filter { File(it).isFile }
    }

    @Synchronized
    fun ensureLoaded(context: Context?, libName: String): Boolean {
        if (loaded[libName] == true) return true

        // 1. Standard ClassLoader native path
        val stdErr = runCatching {
            System.loadLibrary(libName)
            loaded[libName] = true
            return true
        }.exceptionOrNull()

        val libFileName = "lib$libName.so"
        val apkPaths = discoverModuleApkPaths(context)

        // 2. Extracted nativeLibraryDir / sibling lib dir
        val nativeDirs = LinkedHashSet<String>()
        context?.let { ctx ->
            runCatching {
                ctx.packageManager.getApplicationInfo(ModelLocator.MODULE_PACKAGE, 0)
                    .nativeLibraryDir?.takeIf { it.isNotBlank() }?.let { nativeDirs += it }
            }
        }
        for (apkPath in apkPaths) {
            val parent = File(apkPath).parentFile ?: continue
            for (abi in listOf("arm64", "arm64-v8a", "x86_64", "arm", "armeabi-v7a")) {
                nativeDirs += File(File(parent, "lib"), abi).absolutePath
            }
        }
        for (dir in nativeDirs) {
            val candidate = File(dir, libFileName)
            if (candidate.isFile && candidate.canRead()) {
                if (runCatching { System.load(candidate.absolutePath); true }.getOrDefault(false)) {
                    Log.i(TAG, "Loaded $libFileName from dir: ${candidate.absolutePath}")
                    loaded[libName] = true
                    return true
                }
            }
        }

        val preferredAbis = if (Process.is64Bit()) {
            listOf("arm64-v8a", "x86_64")
        } else {
            listOf("armeabi-v7a", "armeabi", "x86")
        }
        val candidateAbis = (preferredAbis + Build.SUPPORTED_ABIS.orEmpty().toList()).distinct()

        // 3. Direct APK load (requires STORED entries, zero disk copy)
        for (apkPath in apkPaths) {
            for (abi in candidateAbis) {
                val apkSoPath = "$apkPath!/lib/$abi/$libFileName"
                if (runCatching { System.load(apkSoPath); true }.getOrDefault(false)) {
                    Log.i(TAG, "Loaded $libFileName directly from $apkSoPath")
                    loaded[libName] = true
                    return true
                }
            }
        }

        // 4. Extract from APK zip into host codeCacheDir
        if (context != null) {
            for (apkPath in apkPaths) {
                val extracted = extractFromApk(context, File(apkPath), candidateAbis, libFileName)
                if (extracted != null) {
                    val ok = runCatching { System.load(extracted.absolutePath); true }
                        .onFailure { Log.e(TAG, "System.load(${extracted.absolutePath}) failed: ${it.message}") }
                        .getOrDefault(false)
                    if (ok) {
                        Log.i(TAG, "Loaded $libFileName via extraction: ${extracted.absolutePath}")
                        loaded[libName] = true
                        return true
                    }
                }
            }
        }

        Log.e(TAG, "Failed to load native library $libName (stdErr=${stdErr?.message}, apks=$apkPaths)")
        return false
    }

    private fun extractFromApk(
        context: Context,
        apkFile: File,
        abis: List<String>,
        libFileName: String,
    ): File? = runCatching {
        val outDir = File(context.codeCacheDir, "ssx_native_libs").apply { mkdirs() }
        ZipFile(apkFile).use { zip ->
            for (abi in abis) {
                val entry = zip.getEntry("lib/$abi/$libFileName") ?: continue
                val outFile = File(outDir, "${abi}_${entry.crc}_$libFileName")
                if (outFile.isFile && outFile.length() == entry.size && entry.size > 0L) {
                    return outFile
                }
                val tmp = File(outDir, "${outFile.name}.tmp")
                zip.getInputStream(entry).use { input ->
                    FileOutputStream(tmp).use { output ->
                        input.copyTo(output, 64 * 1024)
                    }
                }
                tmp.setReadable(true, false)
                tmp.setExecutable(true, false)
                if (outFile.exists()) outFile.delete()
                tmp.renameTo(outFile)
                return outFile
            }
        }
        null
    }.onFailure {
        Log.e(TAG, "Extract failed for $libFileName: ${it.message}")
    }.getOrNull()
}
