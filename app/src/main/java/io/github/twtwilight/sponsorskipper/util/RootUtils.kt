package io.github.twtwilight.sponsorskipper.util

import android.app.Activity
import android.app.AlertDialog
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.widget.Toast
import io.github.twtwilight.sponsorskipper.R
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

object HostUtils {

    val SUPPORTED_PACKAGES = listOf(
        "tv.danmaku.bili",
        "com.bilibili.app.blue",
        "com.bilibili.app.in",
    )

    private val executor = Executors.newSingleThreadExecutor()
    private val mainHandler = Handler(Looper.getMainLooper())

    data class InstalledHost(
        val packageName: String,
        val versionName: String,
        val versionCode: Long,
    )

    fun findInstalledBilibili(context: Context, preferredPkg: String? = null): InstalledHost? {
        val candidates = buildList {
            if (!preferredPkg.isNullOrBlank()) add(preferredPkg)
            SUPPORTED_PACKAGES.forEach { if (it !in this) add(it) }
        }
        val pm = context.packageManager
        for (pkg in candidates) {
            val info = getPackageInfoSafe(pm, pkg) ?: continue
            val vc = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) info.longVersionCode
            else @Suppress("DEPRECATION") info.versionCode.toLong()
            return InstalledHost(pkg, info.versionName.orEmpty().ifBlank { vc.toString() }, vc)
        }
        return null
    }

    private fun getPackageInfoSafe(pm: PackageManager, pkg: String): PackageInfo? = runCatching {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            pm.getPackageInfo(pkg, PackageManager.PackageInfoFlags.of(0))
        } else {
            @Suppress("DEPRECATION")
            pm.getPackageInfo(pkg, 0)
        }
    }.getOrNull()

    fun launchBilibili(context: Context, preferredPkg: String? = null): Boolean {
        val host = findInstalledBilibili(context, preferredPkg) ?: return false
        val intent = context.packageManager.getLaunchIntentForPackage(host.packageName) ?: return false
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
        return runCatching {
            context.startActivity(intent)
            true
        }.getOrDefault(false)
    }

    fun showRestartBilibiliDialog(activity: Activity, preferredPkg: String? = null) {
        val host = findInstalledBilibili(activity, preferredPkg)
        if (host == null) {
            Toast.makeText(activity, R.string.restart_failed_pkg_not_found, Toast.LENGTH_SHORT).show()
            return
        }
        AlertDialog.Builder(activity)
            .setTitle(R.string.restart_dialog_title)
            .setMessage(activity.getString(R.string.restart_dialog_message, host.versionName))
            .setPositiveButton(R.string.restart_dialog_confirm) { _, _ ->
                Toast.makeText(activity.applicationContext, R.string.restart_in_progress, Toast.LENGTH_SHORT).show()
                restartBilibiliViaRoot(activity, host.packageName) { ok, err ->
                    if (ok) {
                        Toast.makeText(activity.applicationContext, R.string.restart_success, Toast.LENGTH_SHORT).show()
                    } else {
                        val launched = launchBilibili(activity.applicationContext, host.packageName)
                        val msg = if (launched) {
                            activity.getString(R.string.restart_fallback_launched)
                        } else {
                            err ?: activity.getString(R.string.restart_failed_root_required)
                        }
                        Toast.makeText(activity.applicationContext, msg, Toast.LENGTH_LONG).show()
                    }
                }
            }
            .setNegativeButton(R.string.dialog_cancel, null)
            .show()
    }

    private fun restartBilibiliViaRoot(
        context: Context,
        targetPkg: String,
        callback: (Boolean, String?) -> Unit,
    ) {
        val appCtx = context.applicationContext ?: context
        val launchIntent = appCtx.packageManager.getLaunchIntentForPackage(targetPkg)
        val component = launchIntent?.component?.flattenToShortString()
        val cmd = if (component != null) {
            "am start -S -W -a android.intent.action.MAIN -c android.intent.category.LAUNCHER -n $component"
        } else {
            "am force-stop $targetPkg"
        }
        executor.execute {
            val res = runCatching {
                val proc = ProcessBuilder("su", "-c", cmd).redirectErrorStream(true).start()
                val out = proc.inputStream.bufferedReader().use { it.readText() }
                check(proc.waitFor(20, TimeUnit.SECONDS)) { "su timeout" }
                check(proc.exitValue() == 0 && !out.contains("Error:")) {
                    out.trim().takeLast(300).ifBlank { "su exit=${proc.exitValue()}" }
                }
            }
            mainHandler.post {
                if (res.isSuccess) {
                    if (component == null) launchBilibili(appCtx, targetPkg)
                    callback(true, null)
                } else {
                    callback(false, res.exceptionOrNull()?.message)
                }
            }
        }
    }

    fun setDesktopIconHidden(context: Context, hidden: Boolean) {
        val pm = context.packageManager
        val alias = ComponentName(context.packageName, "${context.packageName}.LauncherAlias")
        val state = if (hidden) {
            PackageManager.COMPONENT_ENABLED_STATE_DISABLED
        } else {
            PackageManager.COMPONENT_ENABLED_STATE_ENABLED
        }
        runCatching {
            pm.setComponentEnabledSetting(alias, state, PackageManager.DONT_KILL_APP)
        }
    }
}
