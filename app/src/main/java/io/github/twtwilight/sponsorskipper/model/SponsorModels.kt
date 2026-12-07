package io.github.twtwilight.sponsorskipper.model

import org.json.JSONArray
import org.json.JSONObject

/**
 * Exact 5 categories trained in SponsorNet V2 (`sensevoice_encoder.onnx` + `sponsor_head.onnx`).
 */
enum class SegmentCategory(
    val id: String,
    val nameZh: String,
    val shortNameZh: String,
    val nameEn: String,
    val descriptionZh: String,
    val colorInt: Int,
    val previewColorInt: Int,
    val opacity: Float,
    val defaultAction: SkipAction,
    val defaultMinDurationSec: Double,
) {
    SPONSOR(
        id = "sponsor",
        nameZh = "恰饭 / 赞助广告",
        shortNameZh = "恰饭广告",
        nameEn = "Sponsor",
        descriptionZh = "付费推广、商单软广、带货口播、赞助商介绍及优惠券口令",
        colorInt = 0xFF00D400.toInt(),
        previewColorInt = 0xFF007800.toInt(),
        opacity = 0.78f,
        defaultAction = SkipAction.AUTO,
        defaultMinDurationSec = 6.0,
    ),
    SELFPROMO(
        id = "selfpromo",
        nameZh = "自我推广 / 卖课引流",
        shortNameZh = "自我推广",
        nameEn = "Self Promotion",
        descriptionZh = "UP主自有店铺、周边、付费课程、充电专属/社群引流",
        colorInt = 0xFFFFFF00.toInt(),
        previewColorInt = 0xFFBFBF35.toInt(),
        opacity = 0.75f,
        defaultAction = SkipAction.MANUAL,
        defaultMinDurationSec = 5.0,
    ),
    INTERACTION(
        id = "interaction",
        nameZh = "一键三连 / 互动提醒",
        shortNameZh = "一键三连",
        nameEn = "Interaction",
        descriptionZh = "求点赞、投币、收藏、关注、转发或抽奖互动引导",
        colorInt = 0xFFCC00FF.toInt(),
        previewColorInt = 0xFF6C0087.toInt(),
        opacity = 0.75f,
        defaultAction = SkipAction.MANUAL,
        defaultMinDurationSec = 3.0,
    ),
    INTRO(
        id = "intro",
        nameZh = "片头 / 过场寒暄",
        shortNameZh = "片头寒暄",
        nameEn = "Intro",
        descriptionZh = "无关正片的冗长开场白或固定片头",
        colorInt = 0xFF00FFFF.toInt(),
        previewColorInt = 0xFF008080.toInt(),
        opacity = 0.75f,
        defaultAction = SkipAction.MANUAL,
        defaultMinDurationSec = 3.0,
    ),
    OUTRO(
        id = "outro",
        nameZh = "片尾 / 结束鸣谢",
        shortNameZh = "片尾鸣谢",
        nameEn = "Outro",
        descriptionZh = "片尾致谢、下期预告、结尾推广与无内容结尾",
        colorInt = 0xFF3B82F6.toInt(),
        previewColorInt = 0xFF1D4ED8.toInt(),
        opacity = 0.75f,
        defaultAction = SkipAction.MANUAL,
        defaultMinDurationSec = 3.0,
    );

    companion object {
        val MODEL_ORDER: List<SegmentCategory> = listOf(
            SPONSOR, SELFPROMO, INTERACTION, INTRO, OUTRO,
        )

        fun fromId(id: String): SegmentCategory? = entries.firstOrNull { it.id == id }
    }
}

enum class SkipAction(val id: String, val labelZh: String, val summaryZh: String) {
    AUTO("auto", "自动跳过", "播放进入片段时立即自动跳过"),
    MANUAL("manual", "手动提示", "在播放器右下角显示跳过按钮"),
    DISABLED("disabled", "忽略", "不提示也不在进度条高亮");

    companion object {
        fun fromId(id: String?): SkipAction = when (id) {
            "auto" -> AUTO
            "manual", "overlay" -> MANUAL
            "disabled" -> DISABLED
            else -> MANUAL
        }
    }
}

data class TimeRange(
    val start: Double,
    val end: Double,
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("start", start)
        put("end", end)
    }

    companion object {
        fun fromJson(obj: JSONObject): TimeRange =
            TimeRange(obj.optDouble("start", 0.0), obj.optDouble("end", 0.0))
    }
}

data class SponsorSegment(
    val id: String,
    val category: SegmentCategory,
    val start: Double,
    val end: Double,
    val confidence: Double,
    val reason: String,
    val source: String = "local-onnx",
) {
    val duration: Double get() = (end - start).coerceAtLeast(0.0)

    fun toJson(): JSONObject = JSONObject().apply {
        put("id", id)
        put("category", category.id)
        put("start", start)
        put("end", end)
        put("confidence", confidence)
        put("reason", reason)
        put("source", source)
    }

    companion object {
        fun fromJson(obj: JSONObject): SponsorSegment? {
            val cat = SegmentCategory.fromId(obj.optString("category")) ?: return null
            return SponsorSegment(
                id = obj.optString("id"),
                category = cat,
                start = obj.optDouble("start", 0.0),
                end = obj.optDouble("end", 0.0),
                confidence = obj.optDouble("confidence", 0.0),
                reason = obj.optString("reason", ""),
                source = obj.optString("source", "local-onnx"),
            )
        }
    }
}

data class ExtensionSettings(
    val enabled: Boolean = true,
    val autoAnalyzeOnOpen: Boolean = true,
    val sponsorThreshold: Double = 0.85,
    val otherThreshold: Double = 0.65,
    val skipOnSeekToSegment: Boolean = false,
    val skipNoticeDurationSec: Int = 4,
    val cacheTtlHours: Int = 168,
    val useNnapi: Boolean = false,
    val categories: Map<SegmentCategory, SkipAction> = defaultCategoryActions(),
    val showSeekBarOverlay: Boolean = true,
    val showScannedTrack: Boolean = true,
    val showToastNotice: Boolean = true,
    val hideDesktopIcon: Boolean = false,
) {
    fun actionFor(category: SegmentCategory): SkipAction {
        if (!enabled) return SkipAction.DISABLED
        return categories[category] ?: SkipAction.DISABLED
    }

    fun activeRuleCount(): Int {
        if (!enabled) return 0
        return SegmentCategory.MODEL_ORDER.count { (categories[it] ?: it.defaultAction) != SkipAction.DISABLED }
    }

    fun toJson(): JSONObject = JSONObject().apply {
        put("enabled", enabled)
        put("autoAnalyzeOnOpen", autoAnalyzeOnOpen)
        put("sponsorThreshold", sponsorThreshold)
        put("otherThreshold", otherThreshold)
        put("skipOnSeekToSegment", skipOnSeekToSegment)
        put("skipNoticeDurationSec", skipNoticeDurationSec)
        put("cacheTtlHours", cacheTtlHours)
        put("useNnapi", useNnapi)
        put("showSeekBarOverlay", showSeekBarOverlay)
        put("showScannedTrack", showScannedTrack)
        put("showToastNotice", showToastNotice)
        put("hideDesktopIcon", hideDesktopIcon)
        val catsObj = JSONObject()
        for (cat in SegmentCategory.MODEL_ORDER) {
            catsObj.put(cat.id, (categories[cat] ?: cat.defaultAction).id)
        }
        put("categories", catsObj)
    }

    companion object {
        fun defaultCategoryActions(): Map<SegmentCategory, SkipAction> =
            SegmentCategory.MODEL_ORDER.associateWith { it.defaultAction }

        fun fromJson(raw: String?): ExtensionSettings {
            if (raw.isNullOrBlank()) return ExtensionSettings()
            return runCatching {
                val obj = JSONObject(raw)
                val catsObj = obj.optJSONObject("categories")
                val cats = SegmentCategory.MODEL_ORDER.associateWith { cat ->
                    val actionStr = catsObj?.optString(cat.id, cat.defaultAction.id)
                    SkipAction.fromId(actionStr)
                }
                ExtensionSettings(
                    enabled = obj.optBoolean("enabled", true),
                    autoAnalyzeOnOpen = obj.optBoolean("autoAnalyzeOnOpen", true),
                    sponsorThreshold = obj.optDouble("sponsorThreshold", 0.85).coerceIn(0.50, 0.96),
                    otherThreshold = obj.optDouble("otherThreshold", 0.65).coerceIn(0.40, 0.95),
                    skipOnSeekToSegment = obj.optBoolean("skipOnSeekToSegment", false),
                    skipNoticeDurationSec = obj.optInt("skipNoticeDurationSec", 4).coerceIn(1, 15),
                    cacheTtlHours = obj.optInt("cacheTtlHours", 168).coerceIn(0, 720),
                    useNnapi = obj.optBoolean("useNnapi", false),
                    categories = cats,
                    showSeekBarOverlay = obj.optBoolean("showSeekBarOverlay", true),
                    showScannedTrack = obj.optBoolean("showScannedTrack", true),
                    showToastNotice = obj.optBoolean("showToastNotice", true),
                    hideDesktopIcon = obj.optBoolean("hideDesktopIcon", false),
                )
            }.getOrDefault(ExtensionSettings())
        }
    }
}

data class LocalUsageStats(
    val totalVideosScanned: Int = 0,
    val totalAudioSecScanned: Double = 0.0,
    val totalElapsedMs: Long = 0L,
    val totalSegmentsFound: Int = 0,
    val totalTimeSavedSec: Double = 0.0,
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("totalVideosScanned", totalVideosScanned)
        put("totalAudioSecScanned", totalAudioSecScanned)
        put("totalElapsedMs", totalElapsedMs)
        put("totalSegmentsFound", totalSegmentsFound)
        put("totalTimeSavedSec", totalTimeSavedSec)
    }

    companion object {
        fun fromJson(raw: String?): LocalUsageStats {
            if (raw.isNullOrBlank()) return LocalUsageStats()
            return runCatching {
                val obj = JSONObject(raw)
                LocalUsageStats(
                    totalVideosScanned = obj.optInt("totalVideosScanned", 0),
                    totalAudioSecScanned = obj.optDouble("totalAudioSecScanned", 0.0),
                    totalElapsedMs = obj.optLong("totalElapsedMs", 0L),
                    totalSegmentsFound = obj.optInt("totalSegmentsFound", 0),
                    totalTimeSavedSec = obj.optDouble("totalTimeSavedSec", 0.0),
                )
            }.getOrDefault(LocalUsageStats())
        }
    }
}

data class HookItemStatus(
    val name: String,
    val matched: Boolean,
    val detail: String,
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("name", name)
        put("matched", matched)
        put("detail", detail)
    }

    companion object {
        fun fromJson(obj: JSONObject): HookItemStatus = HookItemStatus(
            name = obj.optString("name", ""),
            matched = obj.optBoolean("matched", false),
            detail = obj.optString("detail", ""),
        )
    }
}

data class HookHealthReport(
    val targetPackage: String = "",
    val targetVersionName: String = "",
    val targetVersionCode: Long = 0L,
    val dexKitVersion: String = "2.3.1",
    val dexKitScanMs: Long = 0L,
    val fromCache: Boolean = false,
    val xposedVersion: Int = 0,
    val updatedAtMs: Long = 0L,
    val hooks: List<HookItemStatus> = emptyList(),
) {
    val matchedCount: Int get() = hooks.count { it.matched }

    fun toJson(): JSONObject = JSONObject().apply {
        put("targetPackage", targetPackage)
        put("targetVersionName", targetVersionName)
        put("targetVersionCode", targetVersionCode)
        put("dexKitVersion", dexKitVersion)
        put("dexKitScanMs", dexKitScanMs)
        put("fromCache", fromCache)
        put("xposedVersion", xposedVersion)
        put("updatedAtMs", updatedAtMs)
        val arr = JSONArray()
        for (h in hooks) arr.put(h.toJson())
        put("hooks", arr)
    }

    companion object {
        fun fromJson(raw: String?): HookHealthReport? {
            if (raw.isNullOrBlank()) return null
            return runCatching {
                val obj = JSONObject(raw)
                val arr = obj.optJSONArray("hooks") ?: JSONArray()
                val list = buildList {
                    for (i in 0 until arr.length()) {
                        add(HookItemStatus.fromJson(arr.getJSONObject(i)))
                    }
                }
                HookHealthReport(
                    targetPackage = obj.optString("targetPackage", ""),
                    targetVersionName = obj.optString("targetVersionName", ""),
                    targetVersionCode = obj.optLong("targetVersionCode", 0L),
                    dexKitVersion = obj.optString("dexKitVersion", "2.3.1"),
                    dexKitScanMs = obj.optLong("dexKitScanMs", 0L),
                    fromCache = obj.optBoolean("fromCache", false),
                    xposedVersion = obj.optInt("xposedVersion", 0),
                    updatedAtMs = obj.optLong("updatedAtMs", 0L),
                    hooks = list,
                )
            }.getOrNull()
        }
    }
}
