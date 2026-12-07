package io.github.twtwilight.sponsorskipper.ipc

import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.net.Uri
import android.os.Bundle
import android.os.ParcelFileDescriptor
import io.github.twtwilight.sponsorskipper.ai.ModelLocator
import io.github.twtwilight.sponsorskipper.model.HookHealthReport
import java.io.FileNotFoundException

class SponsorBridgeProvider : ContentProvider() {

    companion object {
        const val AUTHORITY = "io.github.twtwilight.sponsorskipper.bridge"
        val CONTENT_URI: Uri = Uri.parse("content://$AUTHORITY")

        const val METHOD_GET_SETTINGS = "get_settings"
        const val METHOD_GET_RESCAN_TS = "get_rescan_ts"
        const val METHOD_REPORT_HOOK_HEALTH = "report_hook_health"
        const val METHOD_RECORD_STATS = "record_stats"
        const val METHOD_ADD_SKIPPED = "add_skipped"
        const val METHOD_GET_VIDEO_CACHE = "get_video_cache"
        const val METHOD_PUT_VIDEO_CACHE = "put_video_cache"
        const val METHOD_SYNC_HOST_SNAPSHOT = "sync_host_snapshot"

        const val EXTRA_JSON = "json"
    }

    override fun onCreate(): Boolean = true

    override fun call(method: String, arg: String?, extras: Bundle?): Bundle? {
        val ctx = context ?: return null
        return when (method) {
            METHOD_GET_SETTINGS -> Bundle().apply {
                putString(EXTRA_JSON, SettingsRepository.loadSettings(ctx).toJson().toString())
            }
            METHOD_GET_RESCAN_TS -> Bundle().apply {
                putLong("ts", SettingsRepository.readForceSymbolRescanTs(ctx))
            }
            METHOD_REPORT_HOOK_HEALTH -> {
                val json = extras?.getString(EXTRA_JSON)
                HookHealthReport.fromJson(json)?.let { SettingsRepository.saveHookHealth(ctx, it) }
                Bundle().apply { putBoolean("ok", true) }
            }
            METHOD_RECORD_STATS -> {
                if (extras != null) {
                    SettingsRepository.recordScanStats(
                        context = ctx,
                        audioSec = extras.getDouble("audioSec", 0.0),
                        elapsedMs = extras.getLong("elapsedMs", 0L),
                        segmentsFound = extras.getInt("segmentsFound", 0),
                        timeSavedSec = extras.getDouble("timeSavedSec", 0.0),
                    )
                }
                Bundle().apply { putBoolean("ok", true) }
            }
            METHOD_ADD_SKIPPED -> {
                val sec = extras?.getDouble("skippedSec", 0.0) ?: 0.0
                SettingsRepository.recordSkippedDuration(ctx, sec)
                Bundle().apply { putBoolean("ok", true) }
            }
            METHOD_GET_VIDEO_CACHE -> {
                val key = arg ?: return null
                val raw = ctx.getSharedPreferences("sponsorskipper_video_cache", Context.MODE_PRIVATE)
                    .getString(key, null)
                Bundle().apply { putString(EXTRA_JSON, raw) }
            }
            METHOD_PUT_VIDEO_CACHE -> {
                val key = arg ?: return null
                val raw = extras?.getString(EXTRA_JSON) ?: return null
                ctx.getSharedPreferences("sponsorskipper_video_cache", Context.MODE_PRIVATE)
                    .edit()
                    .putString(key, raw)
                    .apply()
                Bundle().apply { putBoolean("ok", true) }
            }
            METHOD_SYNC_HOST_SNAPSHOT -> {
                SettingsRepository.applyHostSnapshotBundle(ctx, extras)
                runCatching {
                    ctx.sendBroadcast(
                        android.content.Intent(SettingsRepository.ACTION_HOST_STATE_SYNCED)
                            .setPackage(ctx.packageName),
                    )
                }
                Bundle().apply { putBoolean("ok", true) }
            }
            else -> null
        }
    }

    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor {
        val ctx = context ?: throw FileNotFoundException("Context unavailable")
        if (mode != "r") throw SecurityException("Read-only provider")
        val segments = uri.pathSegments
        if (segments.size == 2 && segments[0] == "model") {
            val fileName = segments[1]
            if (fileName !in ModelLocator.ALL_FILES) {
                throw SecurityException("Disallowed model request: $fileName")
            }
            val resolved = ModelLocator.resolveLocalFile(ctx, fileName)
                ?: throw FileNotFoundException("Model file not found: $fileName")
            return ParcelFileDescriptor.open(resolved.first, ParcelFileDescriptor.MODE_READ_ONLY)
        }
        throw FileNotFoundException("Unsupported URI: $uri")
    }

    override fun query(
        uri: Uri,
        projection: Array<out String>?,
        selection: String?,
        selectionArgs: Array<out String>?,
        sortOrder: String?,
    ): Cursor? = null

    override fun getType(uri: Uri): String? = null
    override fun insert(uri: Uri, values: ContentValues?): Uri? = null
    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int = 0
    override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?): Int = 0
}
