package io.github.twtwilight.sponsorskipper.ipc

import android.content.Context
import android.content.SharedPreferences
import android.os.Bundle
import android.util.Log
import io.github.twtwilight.sponsorskipper.ai.ModelLocator
import io.github.twtwilight.sponsorskipper.model.ExtensionSettings
import io.github.twtwilight.sponsorskipper.model.HookHealthReport
import io.github.twtwilight.sponsorskipper.model.LocalUsageStats
import io.github.twtwilight.sponsorskipper.model.SponsorSegment
import org.json.JSONArray
import org.json.JSONObject

object SettingsRepository {

    private const val TAG = "SponsorSkipperX"
    const val PREFS_NAME = "sponsorskipper_prefs"
    private const val CACHE_PREFS_NAME = "sponsorskipper_video_cache"
    private const val HOST_CACHE_PREFS_NAME = "ssx_host_video_cache"
    private const val HOST_RUNTIME_PREFS_NAME = "ssx_host_runtime"

    const val ACTION_REQUEST_HOST_SYNC = "io.github.twtwilight.sponsorskipper.ACTION_REQUEST_HOST_SYNC"
    const val ACTION_HOST_STATE_SYNCED = "io.github.twtwilight.sponsorskipper.ACTION_HOST_STATE_SYNCED"
    const val EXTRA_HOOK_HEALTH_JSON = "extra_hook_health_json"
    const val EXTRA_HOST_STATS_JSON = "extra_host_stats_json"
    const val EXTRA_HOST_CACHE_COUNT = "extra_host_cache_count"

    private const val KEY_SETTINGS_JSON = "settings_json"
    private const val KEY_STATS_JSON = "stats_json"
    private const val KEY_HOOK_HEALTH_JSON = "hook_health_json"
    private const val KEY_HOST_CACHE_COUNT = "host_cache_count"
    private const val KEY_FORCE_SYMBOL_RESCAN_TS = "force_symbol_rescan_ts"

    private fun isModuleProcess(context: Context): Boolean =
        context.packageName == ModelLocator.MODULE_PACKAGE

    @Suppress("DEPRECATION")
    private fun openModulePrefs(context: Context, name: String): SharedPreferences {
        return try {
            context.getSharedPreferences(name, Context.MODE_WORLD_READABLE)
        } catch (_: SecurityException) {
            context.getSharedPreferences(name, Context.MODE_PRIVATE)
        }
    }

    fun loadSettings(context: Context): ExtensionSettings {
        if (isModuleProcess(context)) {
            val prefs = openModulePrefs(context, PREFS_NAME)
            return ExtensionSettings.fromJson(prefs.getString(KEY_SETTINGS_JSON, null))
        }

        // Strategy 1: LSPosed New XSharedPreferences (fast, immune to MIUI/HyperOS chain-launch blocks)
        runCatching {
            val cls = Class.forName("de.robv.android.xposed.XSharedPreferences")
            val xsp = cls.getConstructor(String::class.java, String::class.java)
                .newInstance(ModelLocator.MODULE_PACKAGE, PREFS_NAME)
            cls.getMethod("reload").invoke(xsp)
            val json = cls.getMethod("getString", String::class.java, String::class.java)
                .invoke(xsp, KEY_SETTINGS_JSON, null) as? String
            if (!json.isNullOrBlank()) {
                return ExtensionSettings.fromJson(json)
            }
        }

        // Strategy 2: ContentProvider fallback
        runCatching {
            val res = context.contentResolver.call(
                SponsorBridgeProvider.CONTENT_URI,
                SponsorBridgeProvider.METHOD_GET_SETTINGS,
                null,
                null,
            )
            val json = res?.getString(SponsorBridgeProvider.EXTRA_JSON)
            if (!json.isNullOrBlank()) {
                return ExtensionSettings.fromJson(json)
            }
        }.onFailure {
            Log.d(TAG, "Bridge get_settings unavailable: ${it.message}")
        }

        return ExtensionSettings()
    }

    fun saveSettings(context: Context, settings: ExtensionSettings) {
        openModulePrefs(context, PREFS_NAME)
            .edit()
            .putString(KEY_SETTINGS_JSON, settings.toJson().toString())
            .apply()
    }

    fun requestSymbolRescan(context: Context) {
        openModulePrefs(context, PREFS_NAME)
            .edit()
            .putLong(KEY_FORCE_SYMBOL_RESCAN_TS, System.currentTimeMillis())
            .apply()
    }

    fun readForceSymbolRescanTs(context: Context): Long {
        if (isModuleProcess(context)) {
            return openModulePrefs(context, PREFS_NAME).getLong(KEY_FORCE_SYMBOL_RESCAN_TS, 0L)
        }
        runCatching {
            val cls = Class.forName("de.robv.android.xposed.XSharedPreferences")
            val xsp = cls.getConstructor(String::class.java, String::class.java)
                .newInstance(ModelLocator.MODULE_PACKAGE, PREFS_NAME)
            cls.getMethod("reload").invoke(xsp)
            val v = cls.getMethod("getLong", String::class.java, Long::class.javaPrimitiveType)
                .invoke(xsp, KEY_FORCE_SYMBOL_RESCAN_TS, 0L) as? Long
            if (v != null && v > 0L) return v
        }
        return runCatching {
            context.contentResolver.call(
                SponsorBridgeProvider.CONTENT_URI,
                SponsorBridgeProvider.METHOD_GET_RESCAN_TS,
                null,
                null,
            )?.getLong("ts", 0L) ?: 0L
        }.getOrDefault(0L)
    }

    fun loadStats(context: Context): LocalUsageStats {
        val prefs = openModulePrefs(context, PREFS_NAME)
        return LocalUsageStats.fromJson(prefs.getString(KEY_STATS_JSON, null))
    }

    fun recordScanStats(
        context: Context,
        audioSec: Double,
        elapsedMs: Long,
        segmentsFound: Int,
        timeSavedSec: Double = 0.0,
    ) {
        if (isModuleProcess(context)) {
            val cur = loadStats(context)
            val updated = cur.copy(
                totalVideosScanned = cur.totalVideosScanned + 1,
                totalAudioSecScanned = cur.totalAudioSecScanned + audioSec,
                totalElapsedMs = cur.totalElapsedMs + elapsedMs,
                totalSegmentsFound = cur.totalSegmentsFound + segmentsFound,
                totalTimeSavedSec = cur.totalTimeSavedSec + timeSavedSec,
            )
            openModulePrefs(context, PREFS_NAME)
                .edit()
                .putString(KEY_STATS_JSON, updated.toJson().toString())
                .apply()
        } else {
            // Always persist inside host process (immune to MIUI WakePathChecker background blocks)
            runCatching {
                val hostPrefs = context.getSharedPreferences(HOST_RUNTIME_PREFS_NAME, Context.MODE_PRIVATE)
                val cur = LocalUsageStats.fromJson(hostPrefs.getString(KEY_STATS_JSON, null))
                val updated = cur.copy(
                    totalVideosScanned = cur.totalVideosScanned + 1,
                    totalAudioSecScanned = cur.totalAudioSecScanned + audioSec,
                    totalElapsedMs = cur.totalElapsedMs + elapsedMs,
                    totalSegmentsFound = cur.totalSegmentsFound + segmentsFound,
                    totalTimeSavedSec = cur.totalTimeSavedSec + timeSavedSec,
                )
                hostPrefs.edit().putString(KEY_STATS_JSON, updated.toJson().toString()).apply()
            }
            pushHostSnapshotToModule(context)
        }
    }

    fun recordSkippedDuration(context: Context, skippedSec: Double) {
        if (skippedSec <= 0.0) return
        if (isModuleProcess(context)) {
            val cur = loadStats(context)
            val updated = cur.copy(totalTimeSavedSec = cur.totalTimeSavedSec + skippedSec)
            openModulePrefs(context, PREFS_NAME)
                .edit()
                .putString(KEY_STATS_JSON, updated.toJson().toString())
                .apply()
        } else {
            runCatching {
                val hostPrefs = context.getSharedPreferences(HOST_RUNTIME_PREFS_NAME, Context.MODE_PRIVATE)
                val cur = LocalUsageStats.fromJson(hostPrefs.getString(KEY_STATS_JSON, null))
                val updated = cur.copy(totalTimeSavedSec = cur.totalTimeSavedSec + skippedSec)
                hostPrefs.edit().putString(KEY_STATS_JSON, updated.toJson().toString()).apply()
            }
            pushHostSnapshotToModule(context)
        }
    }

    fun resetStats(context: Context) {
        openModulePrefs(context, PREFS_NAME)
            .edit()
            .remove(KEY_STATS_JSON)
            .apply()
    }

    fun loadHookHealth(context: Context): HookHealthReport? {
        val prefs = openModulePrefs(context, PREFS_NAME)
        return HookHealthReport.fromJson(prefs.getString(KEY_HOOK_HEALTH_JSON, null))
    }

    fun saveHookHealth(context: Context, report: HookHealthReport) {
        val json = report.toJson().toString()
        if (isModuleProcess(context)) {
            openModulePrefs(context, PREFS_NAME)
                .edit()
                .putString(KEY_HOOK_HEALTH_JSON, json)
                .apply()
        } else {
            runCatching {
                context.getSharedPreferences(HOST_RUNTIME_PREFS_NAME, Context.MODE_PRIVATE)
                    .edit()
                    .putString(KEY_HOOK_HEALTH_JSON, json)
                    .apply()
            }
            pushHostSnapshotToModule(context)
        }
    }

    fun buildHostSnapshotBundle(context: Context): Bundle {
        val hostPrefs = context.getSharedPreferences(HOST_RUNTIME_PREFS_NAME, Context.MODE_PRIVATE)
        val cacheCount = context.getSharedPreferences(HOST_CACHE_PREFS_NAME, Context.MODE_PRIVATE).all.size
        return Bundle().apply {
            hostPrefs.getString(KEY_HOOK_HEALTH_JSON, null)?.let { putString(EXTRA_HOOK_HEALTH_JSON, it) }
            hostPrefs.getString(KEY_STATS_JSON, null)?.let { putString(EXTRA_HOST_STATS_JSON, it) }
            putInt(EXTRA_HOST_CACHE_COUNT, cacheCount)
        }
    }

    fun applyHostSnapshotBundle(context: Context, bundle: Bundle?) {
        if (bundle == null || !isModuleProcess(context)) return
        val editor = openModulePrefs(context, PREFS_NAME).edit()
        bundle.getString(EXTRA_HOOK_HEALTH_JSON)?.takeIf { it.isNotBlank() }?.let {
            editor.putString(KEY_HOOK_HEALTH_JSON, it)
        }
        bundle.getString(EXTRA_HOST_STATS_JSON)?.takeIf { it.isNotBlank() }?.let { raw ->
            val hostStats = LocalUsageStats.fromJson(raw)
            val localStats = loadStats(context)
            val merged = LocalUsageStats(
                totalVideosScanned = maxOf(localStats.totalVideosScanned, hostStats.totalVideosScanned),
                totalAudioSecScanned = maxOf(localStats.totalAudioSecScanned, hostStats.totalAudioSecScanned),
                totalElapsedMs = maxOf(localStats.totalElapsedMs, hostStats.totalElapsedMs),
                totalSegmentsFound = maxOf(localStats.totalSegmentsFound, hostStats.totalSegmentsFound),
                totalTimeSavedSec = maxOf(localStats.totalTimeSavedSec, hostStats.totalTimeSavedSec),
            )
            editor.putString(KEY_STATS_JSON, merged.toJson().toString())
        }
        if (bundle.containsKey(EXTRA_HOST_CACHE_COUNT)) {
            editor.putInt(KEY_HOST_CACHE_COUNT, bundle.getInt(EXTRA_HOST_CACHE_COUNT, 0))
        }
        editor.apply()
    }

    fun pushHostSnapshotToModule(context: Context): Boolean {
        if (isModuleProcess(context)) return true
        return runCatching {
            val bundle = buildHostSnapshotBundle(context)
            val res = context.contentResolver.call(
                SponsorBridgeProvider.CONTENT_URI,
                SponsorBridgeProvider.METHOD_SYNC_HOST_SNAPSHOT,
                null,
                bundle,
            )
            res?.getBoolean("ok", false) == true
        }.getOrDefault(false)
    }

    fun getCachedVideoSegments(
        context: Context,
        videoKey: String,
        ttlHours: Int,
    ): List<SponsorSegment>? {
        if (ttlHours <= 0) return null
        val raw = if (isModuleProcess(context)) {
            context.getSharedPreferences(CACHE_PREFS_NAME, Context.MODE_PRIVATE).getString(videoKey, null)
        } else {
            context.getSharedPreferences(HOST_CACHE_PREFS_NAME, Context.MODE_PRIVATE)
                .getString(videoKey, null)
                ?: runCatching {
                    context.contentResolver.call(
                        SponsorBridgeProvider.CONTENT_URI,
                        SponsorBridgeProvider.METHOD_GET_VIDEO_CACHE,
                        videoKey,
                        null,
                    )?.getString(SponsorBridgeProvider.EXTRA_JSON)
                }.getOrNull()
        } ?: return null

        return runCatching {
            val obj = JSONObject(raw)
            val createdAt = obj.optLong("createdAt", 0L)
            if (System.currentTimeMillis() - createdAt > ttlHours * 3600_000L) return null
            val arr = obj.optJSONArray("segments") ?: return null
            buildList {
                for (i in 0 until arr.length()) {
                    SponsorSegment.fromJson(arr.getJSONObject(i))?.let { add(it) }
                }
            }
        }.getOrNull()
    }

    fun putCachedVideoSegments(
        context: Context,
        videoKey: String,
        segments: List<SponsorSegment>,
    ) {
        val payload = JSONObject().apply {
            put("createdAt", System.currentTimeMillis())
            val arr = JSONArray()
            for (s in segments) arr.put(s.toJson())
            put("segments", arr)
        }.toString()

        if (isModuleProcess(context)) {
            context.getSharedPreferences(CACHE_PREFS_NAME, Context.MODE_PRIVATE)
                .edit()
                .putString(videoKey, payload)
                .apply()
        } else {
            runCatching {
                val hostPrefs = context.getSharedPreferences(HOST_CACHE_PREFS_NAME, Context.MODE_PRIVATE)
                if (hostPrefs.all.size > 200) hostPrefs.edit().clear().apply()
                hostPrefs.edit().putString(videoKey, payload).apply()
            }
            runCatching {
                val extras = Bundle().apply { putString(SponsorBridgeProvider.EXTRA_JSON, payload) }
                context.contentResolver.call(
                    SponsorBridgeProvider.CONTENT_URI,
                    SponsorBridgeProvider.METHOD_PUT_VIDEO_CACHE,
                    videoKey,
                    extras,
                )
            }
        }
    }

    fun clearVideoCache(context: Context): Int {
        val prefs = context.getSharedPreferences(CACHE_PREFS_NAME, Context.MODE_PRIVATE)
        val count = prefs.all.size
        prefs.edit().clear().apply()
        return count
    }

    fun getVideoCacheCount(context: Context): Int {
        val local = context.getSharedPreferences(CACHE_PREFS_NAME, Context.MODE_PRIVATE).all.size
        val host = openModulePrefs(context, PREFS_NAME).getInt(KEY_HOST_CACHE_COUNT, 0)
        return maxOf(local, host)
    }

    fun exportConfigJson(context: Context): String {
        return JSONObject().apply {
            put("schema", 1)
            put("exportedAt", System.currentTimeMillis())
            put("settings", loadSettings(context).toJson())
        }.toString(2)
    }

    fun importConfigJson(context: Context, raw: String): Result<ExtensionSettings> = runCatching {
        val obj = JSONObject(raw)
        val settingsObj = obj.optJSONObject("settings") ?: obj
        val parsed = ExtensionSettings.fromJson(settingsObj.toString())
        saveSettings(context, parsed)
        parsed
    }
}
