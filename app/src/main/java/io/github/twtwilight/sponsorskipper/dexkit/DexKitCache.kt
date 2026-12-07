package io.github.twtwilight.sponsorskipper.dexkit

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

object DexKitCache {

    private const val PREFS_NAME = "ssx_dexkit_symbol_cache"
    private const val SCHEMA_VERSION = 3

    data class BiliHookSignatures(
        val packageName: String,
        val versionName: String,
        val versionCode: Long,
        val lastUpdateTime: Long,
        val scanElapsedMs: Long,
        val scannedAtMs: Long = System.currentTimeMillis(),
        val playerCoreClasses: List<String> = emptyList(),
        val seekBarClasses: List<String> = emptyList(),
        val helpFragmentClasses: List<String> = emptyList(),
    ) {
        fun hasAnyMatch(): Boolean =
            playerCoreClasses.isNotEmpty() || seekBarClasses.isNotEmpty() || helpFragmentClasses.isNotEmpty()

        fun toJson(): JSONObject = JSONObject().apply {
            put("schema", SCHEMA_VERSION)
            put("packageName", packageName)
            put("versionName", versionName)
            put("versionCode", versionCode)
            put("lastUpdateTime", lastUpdateTime)
            put("scanElapsedMs", scanElapsedMs)
            put("scannedAtMs", scannedAtMs)
            put("playerCoreClasses", JSONArray(playerCoreClasses))
            put("seekBarClasses", JSONArray(seekBarClasses))
            put("helpFragmentClasses", JSONArray(helpFragmentClasses))
        }

        companion object {
            fun fromJson(raw: String?): BiliHookSignatures? {
                if (raw.isNullOrBlank()) return null
                return runCatching {
                    val obj = JSONObject(raw)
                    if (obj.optInt("schema", -1) != SCHEMA_VERSION) return null
                    fun readList(key: String): List<String> {
                        val arr = obj.optJSONArray(key) ?: return emptyList()
                        return List(arr.length()) { arr.optString(it) }.filter { it.isNotBlank() }
                    }
                    BiliHookSignatures(
                        packageName = obj.optString("packageName", ""),
                        versionName = obj.optString("versionName", ""),
                        versionCode = obj.optLong("versionCode", 0L),
                        lastUpdateTime = obj.optLong("lastUpdateTime", 0L),
                        scanElapsedMs = obj.optLong("scanElapsedMs", 0L),
                        scannedAtMs = obj.optLong("scannedAtMs", 0L),
                        playerCoreClasses = readList("playerCoreClasses"),
                        seekBarClasses = readList("seekBarClasses"),
                        helpFragmentClasses = readList("helpFragmentClasses"),
                    )
                }.getOrNull()
            }
        }
    }

    fun load(
        context: Context,
        packageName: String,
        versionCode: Long,
        lastUpdateTime: Long,
        forceRescanTs: Long,
    ): BiliHookSignatures? {
        val raw = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getString(packageName, null)
        val parsed = BiliHookSignatures.fromJson(raw) ?: return null
        if (parsed.versionCode != versionCode || parsed.lastUpdateTime != lastUpdateTime) return null
        if (forceRescanTs > 0L && parsed.scannedAtMs < forceRescanTs) return null
        return parsed
    }

    fun save(context: Context, sigs: BiliHookSignatures) {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(sigs.packageName, sigs.toJson().toString())
            .apply()
    }
}
