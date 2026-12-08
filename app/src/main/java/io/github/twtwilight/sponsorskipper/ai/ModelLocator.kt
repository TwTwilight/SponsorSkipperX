package io.github.twtwilight.sponsorskipper.ai

import android.content.Context
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.util.Log
import io.github.twtwilight.sponsorskipper.ipc.SponsorBridgeProvider
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.util.zip.ZipFile

/**
 * Resolves the bundled or SAF-imported ONNX model bundle across module and host processes.
 */
object ModelLocator {

    private const val TAG = "SponsorSkipperX"
    const val MODULE_PACKAGE = "io.github.twtwilight.sponsorskipper"

    const val FILE_ENCODER = "sensevoice_encoder.onnx"
    const val FILE_HEAD = "sponsor_head.onnx"
    const val FILE_CMVN = "sensevoice_cmvn.json"
    const val FILE_META = "sponsor_head_meta.json"

    val REQUIRED_FILES = listOf(FILE_ENCODER, FILE_HEAD, FILE_CMVN)
    val ALL_FILES = listOf(FILE_ENCODER, FILE_HEAD, FILE_CMVN, FILE_META)

    enum class ModelSource(val labelZh: String) {
        INTERNAL_IMPORT("已导入自定义模型"),
        EXTERNAL_STORAGE("外部目录模型"),
        BUNDLED_ASSETS("APK 内置模型"),
        IPC_BRIDGE("模块跨进程同步"),
        MISSING("未找到模型"),
    }

    data class ModelBundle(
        val encoderFile: File,
        val headFile: File,
        val cmvnFile: File,
        val metaFile: File?,
        val source: ModelSource,
        val metaSummary: MetaSummary?,
    ) {
        val totalBytes: Long
            get() = encoderFile.length() + headFile.length() + cmvnFile.length() + (metaFile?.length() ?: 0L)
    }

    data class MetaSummary(
        val modelVersion: String,
        val arch: String,
        val hz: Double,
        val stepSec: Double,
        val recommendedThreshold: Double,
        val sponsorPrAuc: Double?,
        val encoderQuantization: String?,
    )

    data class ProbeStatus(
        val ready: Boolean,
        val source: ModelSource,
        val encoderBytes: Long,
        val headBytes: Long,
        val cmvnBytes: Long,
        val metaSummary: MetaSummary?,
        val searchedPaths: List<String>,
        val bundle: ModelBundle?,
    ) {
        val totalBytes: Long get() = encoderBytes + headBytes + cmvnBytes
    }

    fun getInternalModelsDir(context: Context): File =
        File(context.filesDir, "models").apply { mkdirs() }

    fun getExternalModelsDir(context: Context): File? =
        context.getExternalFilesDir(null)?.let { File(it, "models").apply { mkdirs() } }

    fun getCacheModelsDir(context: Context): File =
        File(context.cacheDir, "ssx_models").apply { mkdirs() }

    fun clearImportedModels(context: Context) {
        getInternalModelsDir(context).listFiles()?.forEach { it.delete() }
    }

    fun resolveLocalFile(context: Context, fileName: String): Pair<File, ModelSource>? {
        val internal = File(getInternalModelsDir(context), fileName)
        if (internal.isFile && internal.length() > 0L) {
            return internal to ModelSource.INTERNAL_IMPORT
        }
        val external = getExternalModelsDir(context)?.let { File(it, fileName) }
        if (external != null && external.isFile && external.length() > 0L) {
            return external to ModelSource.EXTERNAL_STORAGE
        }
        val extracted = extractAssetIfPresent(context, "models/$fileName", File(getCacheModelsDir(context), fileName))
        if (extracted != null) {
            return extracted to ModelSource.BUNDLED_ASSETS
        }
        return null
    }

    fun probeBundle(context: Context): ProbeStatus {
        val searched = mutableListOf<String>()
        val isModuleProcess = context.packageName == MODULE_PACKAGE

        if (isModuleProcess) {
            searched += getInternalModelsDir(context).absolutePath
            getExternalModelsDir(context)?.let { searched += it.absolutePath }
            searched += "assets/models/"

            val enc = resolveLocalFile(context, FILE_ENCODER)
            val head = resolveLocalFile(context, FILE_HEAD)
            val cmvn = resolveLocalFile(context, FILE_CMVN)
            val meta = resolveLocalFile(context, FILE_META)

            if (enc != null && head != null && cmvn != null) {
                val metaSummary = meta?.first?.let { parseMetaFile(it) }
                val primarySource = enc.second
                val bundle = ModelBundle(enc.first, head.first, cmvn.first, meta?.first, primarySource, metaSummary)
                return ProbeStatus(true, primarySource, enc.first.length(), head.first.length(), cmvn.first.length(), metaSummary, searched, bundle)
            }
            return ProbeStatus(
                ready = false,
                source = ModelSource.MISSING,
                encoderBytes = enc?.first?.length() ?: 0L,
                headBytes = head?.first?.length() ?: 0L,
                cmvnBytes = cmvn?.first?.length() ?: 0L,
                metaSummary = meta?.first?.let { parseMetaFile(it) },
                searchedPaths = searched,
                bundle = null,
            )
        }

        // Host process (Bilibili)
        val hostCacheDir = getCacheModelsDir(context)
        val apkPaths = NativeLibLoader.discoverModuleApkPaths(context)
        searched += "content://${SponsorBridgeProvider.AUTHORITY}/model/*"
        apkPaths.forEach { searched += "apk:$it!/assets/models/" }

        val resolved = HashMap<String, File>()
        var sourceUsed = ModelSource.MISSING

        // Strategy A: Pull via ContentProvider (respects SAF-imported custom models)
        for (fileName in ALL_FILES) {
            val pulled = syncModelViaContentProvider(context, fileName, File(hostCacheDir, fileName))
            if (pulled != null) {
                resolved[fileName] = pulled
                sourceUsed = ModelSource.IPC_BRIDGE
            }
        }

        // Strategy B: Direct ZipFile extraction from module APK (100% immune to MIUI/HyperOS chain-launch blocks)
        if (REQUIRED_FILES.any { it !in resolved }) {
            for (apkPath in apkPaths) {
                val apkFile = File(apkPath)
                if (!apkFile.isFile || !apkFile.canRead()) continue
                runCatching {
                    ZipFile(apkFile).use { zip ->
                        for (fileName in ALL_FILES) {
                            if (fileName !in resolved) {
                                val extracted = extractZipEntryIfPresent(zip, "assets/models/$fileName", File(hostCacheDir, fileName))
                                if (extracted != null) {
                                    resolved[fileName] = extracted
                                    if (sourceUsed == ModelSource.MISSING) sourceUsed = ModelSource.BUNDLED_ASSETS
                                }
                            }
                        }
                    }
                }.onFailure {
                    Log.w(TAG, "Zip extraction failed ($apkPath): ${it.message}")
                }
                if (REQUIRED_FILES.all { it in resolved }) break
            }
        }

        val encFile = resolved[FILE_ENCODER]
        val headFile = resolved[FILE_HEAD]
        val cmvnFile = resolved[FILE_CMVN]
        val metaFile = resolved[FILE_META]
        val metaSummary = metaFile?.let { parseMetaFile(it) }

        return if (encFile != null && headFile != null && cmvnFile != null) {
            val bundle = ModelBundle(encFile, headFile, cmvnFile, metaFile, sourceUsed, metaSummary)
            ProbeStatus(true, sourceUsed, encFile.length(), headFile.length(), cmvnFile.length(), metaSummary, searched, bundle)
        } else {
            ProbeStatus(
                ready = false,
                source = ModelSource.MISSING,
                encoderBytes = encFile?.length() ?: 0L,
                headBytes = headFile?.length() ?: 0L,
                cmvnBytes = cmvnFile?.length() ?: 0L,
                metaSummary = metaSummary,
                searchedPaths = searched,
                bundle = null,
            )
        }
    }

    private fun extractZipEntryIfPresent(zip: ZipFile, entryPath: String, destFile: File): File? = runCatching {
        val entry = zip.getEntry(entryPath) ?: return null
        if (entry.size <= 0L) return null
        if (destFile.isFile && destFile.length() == entry.size) return destFile
        destFile.parentFile?.mkdirs()
        val tmp = File(destFile.parentFile, "${destFile.name}.tmp")
        zip.getInputStream(entry).use { input ->
            FileOutputStream(tmp).use { output -> input.copyTo(output, 64 * 1024) }
        }
        if (destFile.exists()) destFile.delete()
        tmp.renameTo(destFile)
        destFile
    }.getOrNull()

    private fun extractAssetIfPresent(context: Context, assetPath: String, destFile: File): File? = runCatching {
        val assetDir = assetPath.substringBeforeLast("/", "")
        val baseName = assetPath.substringAfterLast("/")
        val list = context.assets.list(assetDir) ?: return null
        if (baseName !in list) return null

        // Resolve exact uncompressed length (works for both STORED and DEFLATE-compressed APK assets)
        var expectedLen = runCatching { context.assets.openFd(assetPath).use { it.length } }.getOrDefault(-1L)
        var expectedStamp = ""
        if (expectedLen <= 0L) {
            val apkPath = context.applicationInfo?.sourceDir
            if (!apkPath.isNullOrBlank()) {
                runCatching {
                    ZipFile(apkPath).use { zip ->
                        val entry = zip.getEntry("assets/$assetPath")
                        if (entry != null && entry.size > 0L) {
                            expectedLen = entry.size
                            expectedStamp = "${entry.size}:${entry.crc}"
                        }
                    }
                }
            }
        }

        val stampFile = File(destFile.parentFile, ".${destFile.name}.stamp")
        val stampMatches = expectedStamp.isEmpty() ||
            (stampFile.isFile && runCatching { stampFile.readText().trim() == expectedStamp }.getOrDefault(false))
        if (destFile.isFile && destFile.length() > 0L && (expectedLen <= 0L || destFile.length() == expectedLen) && stampMatches) {
            return destFile
        }
        destFile.parentFile?.mkdirs()
        val tmp = File(destFile.parentFile, "${destFile.name}.tmp")
        context.assets.open(assetPath).use { input ->
            FileOutputStream(tmp).use { output -> input.copyTo(output, 64 * 1024) }
        }
        if (destFile.exists()) destFile.delete()
        tmp.renameTo(destFile)
        if (expectedStamp.isNotEmpty()) {
            runCatching { stampFile.writeText(expectedStamp) }
        }
        destFile
    }.getOrNull()

    private fun syncModelViaContentProvider(context: Context, fileName: String, destFile: File): File? = runCatching {
        val uri = Uri.parse("content://${SponsorBridgeProvider.AUTHORITY}/model/$fileName")
        context.contentResolver.openFileDescriptor(uri, "r")?.use { pfd ->
            val remoteSize = pfd.statSize
            if (destFile.isFile && destFile.length() > 0L && remoteSize > 0L && destFile.length() == remoteSize) {
                return destFile
            }
            destFile.parentFile?.mkdirs()
            val tmp = File(destFile.parentFile, "${destFile.name}.tmp")
            ParcelFileDescriptor.AutoCloseInputStream(pfd).use { input ->
                FileOutputStream(tmp).use { output -> input.copyTo(output, 64 * 1024) }
            }
            if (tmp.length() <= 0L) {
                tmp.delete()
                return null
            }
            if (destFile.exists()) destFile.delete()
            tmp.renameTo(destFile)
            destFile
        }
    }.getOrNull()

    fun parseMetaFile(file: File): MetaSummary? = runCatching {
        val obj = JSONObject(file.readText(Charsets.UTF_8))
        val bestReport = obj.optJSONObject("best_report") ?: obj.optJSONObject("val_metrics")
        val prAuc = if (bestReport != null && bestReport.has("sponsor_pr_auc")) {
            bestReport.optDouble("sponsor_pr_auc")
        } else null
        MetaSummary(
            modelVersion = obj.optString("model_version", "v1.2"),
            arch = obj.optString("arch", "v2"),
            hz = obj.optDouble("hz", 4.0),
            stepSec = obj.optDouble("step_sec", 0.25),
            recommendedThreshold = obj.optDouble("recommended_threshold", 0.85),
            sponsorPrAuc = prAuc?.takeIf { it.isFinite() },
            encoderQuantization = obj.optString("encoder_quantization", "").takeIf { it.isNotEmpty() },
        )
    }.getOrNull()

    fun importModelFile(context: Context, sourceUri: Uri, targetFileName: String): File {
        val dest = File(getInternalModelsDir(context), targetFileName)
        val tmp = File(dest.parentFile, "$targetFileName.tmp")
        context.contentResolver.openInputStream(sourceUri)?.use { input ->
            FileOutputStream(tmp).use { output -> input.copyTo(output, 64 * 1024) }
        } ?: throw IllegalStateException("无法读取所选文件")
        if (tmp.length() <= 0L) {
            tmp.delete()
            throw IllegalStateException("所选文件为空")
        }
        if (dest.exists()) dest.delete()
        tmp.renameTo(dest)
        return dest
    }
}
