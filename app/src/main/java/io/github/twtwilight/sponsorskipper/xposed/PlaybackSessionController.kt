package io.github.twtwilight.sponsorskipper.xposed

import android.app.Activity
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.ProgressBar
import de.robv.android.xposed.XposedBridge
import io.github.twtwilight.sponsorskipper.ai.AudioDecoder
import io.github.twtwilight.sponsorskipper.ai.OnnxSponsorEngine
import io.github.twtwilight.sponsorskipper.core.SkipEngine
import io.github.twtwilight.sponsorskipper.ipc.SettingsRepository
import io.github.twtwilight.sponsorskipper.model.ExtensionSettings
import io.github.twtwilight.sponsorskipper.model.SponsorSegment
import io.github.twtwilight.sponsorskipper.model.TimeRange
import io.github.twtwilight.sponsorskipper.ui.SponsorOverlayToast
import io.github.twtwilight.sponsorskipper.ui.SponsorTimelineOverlayView
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import java.io.File
import java.lang.ref.WeakReference
import java.lang.reflect.Method
import java.util.Collections
import java.util.WeakHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/**
 * Runtime playback & AI inference controller living inside the hooked Bilibili process.
 */
object PlaybackSessionController {

    private const val TAG = "SponsorSkipperX"
    private const val LOG_PREFIX = "[SponsorSkipperX]"
    private const val TOAST_TAG = "ssx_overlay_toast"
    private const val MAX_MEMORY_CACHE = 64

    private data class CachedAnalysis(
        val segments: List<SponsorSegment>,
        val durationSec: Double,
    )

    private data class PendingInternalSeek(
        val fromSec: Double,
        val targetSec: Double,
        val startedAtElapsedMs: Long,
        val isUndo: Boolean,
    )

    data class PlayerHandle(
        val instanceRef: WeakReference<Any>,
        val seekMethod: Method?,
        val positionMethod: Method?,
        val durationMethod: Method?,
        val isPlayingMethod: Method?,
        val stateMethod: Method?,
        val speedMethod: Method?,
        val label: String,
    ) {
        fun getInstance(): Any? = instanceRef.get()

        fun getPositionMs(): Long? {
            val inst = getInstance() ?: return null
            val m = positionMethod ?: return null
            return runCatching { (m.invoke(inst) as? Number)?.toLong() }.getOrNull()
        }

        fun getDurationMs(): Long? {
            val inst = getInstance() ?: return null
            val m = durationMethod ?: return null
            return runCatching { (m.invoke(inst) as? Number)?.toLong() }.getOrNull()
        }

        fun isPlaying(): Boolean {
            val inst = getInstance() ?: return false
            val playM = isPlayingMethod
            if (playM != null) {
                return runCatching { (playM.invoke(inst) as? Boolean) == true }.getOrDefault(false)
            }
            val stM = stateMethod
            if (stM != null) {
                val st = runCatching { (stM.invoke(inst) as? Number)?.toInt() }.getOrNull()
                if (st != null) return st == 4 || st == 100
            }
            return false
        }

        fun getPlaybackRate(): Double {
            val inst = getInstance() ?: return 1.0
            val m = speedMethod ?: return 1.0
            return runCatching {
                val res = when (m.parameterTypes.size) {
                    0 -> m.invoke(inst)
                    1 -> m.invoke(inst, false)
                    else -> null
                }
                (res as? Number)?.toDouble()?.takeIf { it > 0.1 && it <= 5.0 } ?: 1.0
            }.getOrDefault(1.0)
        }

        fun seekToMs(targetMs: Long): Boolean {
            val inst = getInstance() ?: return false
            val m = seekMethod ?: return false
            val safeMs = targetMs.coerceAtLeast(0L)
            return runCatching {
                val pTypes = m.parameterTypes
                val arg0: Any = if (pTypes[0] == Int::class.javaPrimitiveType || pTypes[0] == Int::class.java) {
                    safeMs.toInt()
                } else {
                    safeMs
                }
                when (pTypes.size) {
                    1 -> m.invoke(inst, arg0)
                    2 -> m.invoke(inst, arg0, false)
                    3 -> m.invoke(inst, arg0, false, false)
                    else -> return false
                }
                true
            }.onFailure {
                logW("seekTo failed on $label: ${it.message}")
            }.getOrDefault(false)
        }
    }

    private val mainHandler = Handler(Looper.getMainLooper())
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val sessionLock = Any()
    private val skipStateLock = Any()

    private var appContextRef: WeakReference<Context>? = null
    private var currentActivityRef: WeakReference<Activity>? = null

    @Volatile private var primaryPlayer: PlayerHandle? = null
    @Volatile private var fallbackPlayer: PlayerHandle? = null
    @Volatile private var lastPrimaryStartElapsedMs: Long = 0L

    private val trackedSeekBars: MutableSet<ProgressBar> =
        Collections.synchronizedSet(Collections.newSetFromMap(WeakHashMap()))

    private val memoryCache = object : LinkedHashMap<String, CachedAnalysis>(MAX_MEMORY_CACHE, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, CachedAnalysis>?): Boolean =
            size > MAX_MEMORY_CACHE
    }

    private val activeGeneration = AtomicLong(0L)
    @Volatile private var activeCancelFlag = AtomicBoolean(false)
    @Volatile private var currentVideoKey: String = ""
    @Volatile private var inFlightVideoKey: String = ""
    @Volatile private var completedVideoKey: String = ""
    @Volatile private var currentDurationSec: Double = 0.0
    @Volatile private var currentSegments: List<SponsorSegment> = emptyList()
    @Volatile private var scannedRanges: List<TimeRange> = emptyList()
    @Volatile private var cachedSettings: ExtensionSettings = ExtensionSettings()
    @Volatile private var skipState: SkipEngine.SkipEngineState = SkipEngine.createInitialState()
    @Volatile private var lastPromptSegmentId: String? = null
    @Volatile private var activeUndoneSegments: List<SponsorSegment> = emptyList()
    @Volatile private var lastManualSeekAtMs: Long = 0L

    private val internalSeekInProgress = AtomicBoolean(false)
    @Volatile private var lastInternalSeekAtMs: Long = 0L
    @Volatile private var pendingInternalSeek: PendingInternalSeek? = null

    private var activeAnalysisJob: Job? = null
    private val pollScheduled = AtomicBoolean(false)

    private val pollRunnable = object : Runnable {
        override fun run() {
            pollScheduled.set(false)
            runCatching { tickPlayback() }.onFailure { logW("tickPlayback error: ${it.message}") }
            scheduleNextPoll()
        }
    }

    fun init(context: Context) {
        appContextRef = WeakReference(context.applicationContext ?: context)
        cachedSettings = SettingsRepository.loadSettings(context)
        logI("Initialized (enabled=${cachedSettings.enabled}, autoAnalyze=${cachedSettings.autoAnalyzeOnOpen})")
    }

    fun registerPrimaryPlayer(handle: PlayerHandle) {
        primaryPlayer = handle
        scheduleNextPoll()
    }

    fun registerFallbackPlayer(handle: PlayerHandle) {
        fallbackPlayer = handle
        scheduleNextPoll()
    }

    fun onUserSeekDetected() {
        if (internalSeekInProgress.get()) return
        if (SystemClock.elapsedRealtime() - lastInternalSeekAtMs < 600L) return
        pendingInternalSeek = null
        lastManualSeekAtMs = System.currentTimeMillis()
    }

    fun onActivityResumed(activity: Activity) {
        currentActivityRef = WeakReference(activity)
    }

    fun onProgressBarBeforeDraw(progressBar: ProgressBar) {
        trackedSeekBars.add(progressBar)
        SponsorTimelineOverlayView.ensureAttached(progressBar) { pb ->
            getTimelineDrawState(pb)
        }
    }

    fun getTimelineDrawState(progressBar: ProgressBar): SponsorTimelineOverlayView.TimelineDrawState? {
        val segs = currentSegments
        var scanned = scannedRanges
        var dur = currentDurationSec
        val pbMax = progressBar.max

        if (dur <= 0.0 && pbMax > 15_000 && (segs.isNotEmpty() || completedVideoKey.isNotEmpty())) {
            dur = pbMax / 1000.0
            currentDurationSec = dur
            if (scanned.isEmpty() && completedVideoKey == currentVideoKey) {
                scanned = listOf(TimeRange(0.0, dur))
                scannedRanges = scanned
            }
        }
        if (dur <= 0.0 || (segs.isEmpty() && scanned.isEmpty())) return null

        // Only cross-check max-as-ms when pbMax > 15_000 (so fixed 1000/10000 progress scales aren't rejected)
        if (pbMax > 15_000) {
            val pbDurSec = pbMax / 1000.0
            val tolerance = max(6.0, dur * 0.08)
            if (abs(pbDurSec - dur) > tolerance) return null
        }

        return SponsorTimelineOverlayView.TimelineDrawState(
            durationSec = dur,
            segments = segs,
            scannedRanges = scanned,
            settings = cachedSettings,
        )
    }

    private fun invalidateSeekBars() {
        mainHandler.post {
            synchronized(trackedSeekBars) {
                for (sb in trackedSeekBars) {
                    runCatching {
                        sb.progressDrawable?.invalidateSelf()
                        sb.invalidate()
                    }
                }
            }
        }
    }

    private fun hideActiveToast() {
        mainHandler.post {
            val activity = currentActivityRef?.get() ?: return@post
            val decor = activity.window?.decorView as? ViewGroup ?: return@post
            decor.findViewWithTag<SponsorOverlayToast>(TOAST_TAG)?.hide()
        }
    }

    private fun resolveActivePlayer(): PlayerHandle? {
        val p = primaryPlayer
        if (p != null && p.getInstance() != null) {
            val dur = p.getDurationMs() ?: 0L
            val pos = p.getPositionMs() ?: -1L
            if (dur > 0L || pos >= 0L) return p
        }
        val f = fallbackPlayer
        if (f != null && f.getInstance() != null) return f
        return p
    }

    fun onActivePlaybackStarted(
        handle: PlayerHandle,
        isPrimary: Boolean,
        videoKey: String,
        audioUrls: List<String>,
        headers: Map<String, String> = emptyMap(),
        durationHintSec: Double = 0.0,
        sourceTag: String = "unknown",
    ) {
        if (isPrimary) {
            registerPrimaryPlayer(handle)
        } else {
            registerFallbackPlayer(handle)
        }

        val cleanUrls = audioUrls.map { it.trim() }.filter { it.startsWith("http") }.distinct()
        if (cleanUrls.isEmpty() || videoKey.isBlank()) return

        val ctx = appContextRef?.get() ?: return
        val settings = SettingsRepository.loadSettings(ctx)
        cachedSettings = settings
        if (!settings.enabled || !settings.autoAnalyzeOnOpen) return

        val nowElapsed = SystemClock.elapsedRealtime()
        // Prevent stale fallback IjkMediaPlayer.start() from hijacking a freshly started CoreService session
        if (!isPrimary && videoKey != currentVideoKey && (nowElapsed - lastPrimaryStartElapsedMs) < 2_500L) {
            return
        }
        if (isPrimary) {
            lastPrimaryStartElapsedMs = nowElapsed
        }

        val effectiveDurHint = when {
            durationHintSec > 0.0 -> durationHintSec
            else -> (handle.getDurationMs() ?: 0L).let { if (it > 1000L) it / 1000.0 else 0.0 }
        }

        val generation: Long
        val cancelFlag: AtomicBoolean

        synchronized(sessionLock) {
            if (videoKey == currentVideoKey && (inFlightVideoKey == videoKey || completedVideoKey == videoKey)) {
                if (effectiveDurHint > 0.0 && currentDurationSec <= 0.0) {
                    currentDurationSec = effectiveDurHint
                    invalidateSeekBars()
                }
                return
            }

            activeCancelFlag.set(true)
            activeAnalysisJob?.cancel()

            generation = activeGeneration.incrementAndGet()
            cancelFlag = AtomicBoolean(false)
            activeCancelFlag = cancelFlag

            currentVideoKey = videoKey
            inFlightVideoKey = ""
            completedVideoKey = ""
            currentDurationSec = effectiveDurHint
            currentSegments = emptyList()
            scannedRanges = emptyList()
            synchronized(skipStateLock) {
                skipState = SkipEngine.createInitialState()
            }
            lastPromptSegmentId = null
            activeUndoneSegments = emptyList()
            pendingInternalSeek = null
            invalidateSeekBars()
            hideActiveToast()

            val memHit = memoryCache[videoKey]
            if (memHit != null) {
                logI("Memory cache hit [$sourceTag] $videoKey (${memHit.segments.size} segs)")
                completedVideoKey = videoKey
                val dur = if (memHit.durationSec > 0.0) memHit.durationSec else effectiveDurHint
                applyFinalSegmentsLocked(generation, videoKey, memHit.segments, dur)
                return
            }

            inFlightVideoKey = videoKey
            logI("Starting scan [$sourceTag] gen=$generation key=$videoKey urls=${cleanUrls.size} durHint=${String.format("%.1f", effectiveDurHint)}s")

            activeAnalysisJob = scope.launch {
                try {
                    val diskCached = SettingsRepository.getCachedVideoSegments(ctx, videoKey, settings.cacheTtlHours)
                    if (diskCached != null) {
                        synchronized(sessionLock) {
                            if (generation != activeGeneration.get() || cancelFlag.get()) return@launch
                            memoryCache[videoKey] = CachedAnalysis(diskCached, effectiveDurHint)
                            inFlightVideoKey = ""
                            completedVideoKey = videoKey
                            applyFinalSegmentsLocked(generation, videoKey, diskCached, effectiveDurHint)
                        }
                        logI("Disk cache hit [$sourceTag] $videoKey (${diskCached.size} segs)")
                        return@launch
                    }

                    val tmpFile = File(ctx.cacheDir, "ssx_${videoKey.hashCode()}_${generation}.m4s")
                    try {
                        AudioDecoder.downloadAudioWithFallback(
                            urls = cleanUrls,
                            destFile = tmpFile,
                            headers = headers,
                            cancelFlag = cancelFlag,
                        )
                        if (cancelFlag.get() || generation != activeGeneration.get()) return@launch

                        val report = OnnxSponsorEngine.getInstance().analyzeAudioFile(
                            context = ctx,
                            audioFile = tmpFile,
                            settings = settings,
                            durationHintSec = effectiveDurHint,
                            cancelFlag = cancelFlag,
                            onBatchUpdate = { batchScanned, batchSegments, batchDur ->
                                synchronized(sessionLock) {
                                    if (generation != activeGeneration.get() || cancelFlag.get() || videoKey != currentVideoKey) {
                                        return@synchronized
                                    }
                                    if (batchDur > 0.0) currentDurationSec = batchDur
                                    scannedRanges = batchScanned
                                    replaceSegmentsLocked(batchSegments)
                                    invalidateSeekBars()
                                }
                                if (batchSegments.isNotEmpty()) {
                                    mainHandler.post {
                                        if (generation == activeGeneration.get()) {
                                            runCatching { tickPlayback() }
                                            scheduleNextPoll()
                                        }
                                    }
                                }
                            },
                        )

                        if (cancelFlag.get() || generation != activeGeneration.get()) return@launch

                        SettingsRepository.putCachedVideoSegments(ctx, videoKey, report.segments)
                        SettingsRepository.recordScanStats(
                            context = ctx,
                            audioSec = report.durationSec,
                            elapsedMs = report.totalMs,
                            segmentsFound = report.segments.size,
                        )
                        logI(
                            "Analyzed $videoKey (${String.format("%.1f", report.durationSec)}s) in ${report.totalMs}ms " +
                                "[dec=${report.decodeMs}ms enc=${report.encoderMs}ms head=${report.headMs}ms] -> " +
                                "${report.segments.size} segs: " +
                                report.segments.joinToString { "${it.category.id}[${String.format("%.1f", it.start)}-${String.format("%.1f", it.end)}@${String.format("%.2f", it.confidence)}]" },
                        )

                        synchronized(sessionLock) {
                            memoryCache[videoKey] = CachedAnalysis(report.segments, report.durationSec)
                            if (generation != activeGeneration.get() || cancelFlag.get() || videoKey != currentVideoKey) {
                                return@launch
                            }
                            inFlightVideoKey = ""
                            completedVideoKey = videoKey
                            applyFinalSegmentsLocked(generation, videoKey, report.segments, report.durationSec)
                        }
                    } finally {
                        tmpFile.delete()
                    }
                } catch (_: CancellationException) {
                    synchronized(sessionLock) {
                        if (generation == activeGeneration.get() && inFlightVideoKey == videoKey) {
                            inFlightVideoKey = ""
                        }
                    }
                    logI("Cancelled stale scan gen=$generation key=$videoKey")
                } catch (err: Throwable) {
                    synchronized(sessionLock) {
                        if (generation == activeGeneration.get() && inFlightVideoKey == videoKey) {
                            inFlightVideoKey = ""
                        }
                    }
                    logW("Analysis failed for $videoKey: ${err.javaClass.simpleName}: ${err.message}")
                }
            }
        }
    }

    private fun replaceSegmentsLocked(newSegments: List<SponsorSegment>) {
        val prevSegments = currentSegments
        currentSegments = newSegments
        if (prevSegments.isNotEmpty() && newSegments.isNotEmpty()) {
            synchronized(skipStateLock) {
                skipState = SkipEngine.migrateVisitsForUpdatedSegments(skipState, prevSegments, newSegments)
            }
            val prevUndone = activeUndoneSegments
            if (prevUndone.isNotEmpty()) {
                activeUndoneSegments = prevUndone.mapNotNull { oldSeg ->
                    newSegments.firstOrNull { it.id == oldSeg.id }
                        ?: newSegments.firstOrNull { nextSeg ->
                            nextSeg.category == oldSeg.category &&
                                (min(oldSeg.end, nextSeg.end) - max(oldSeg.start, nextSeg.start)) >= 1.0
                        }
                }
            }
        }
    }

    private fun applyFinalSegmentsLocked(
        generation: Long,
        videoKey: String,
        segments: List<SponsorSegment>,
        durationSec: Double,
    ) {
        if (generation != activeGeneration.get() || videoKey != currentVideoKey) return
        replaceSegmentsLocked(segments)
        if (durationSec > 0.0) currentDurationSec = durationSec
        scannedRanges = if (currentDurationSec > 0.0) listOf(TimeRange(0.0, currentDurationSec)) else emptyList()
        invalidateSeekBars()
        mainHandler.post {
            if (generation == activeGeneration.get()) {
                runCatching { tickPlayback() }
                scheduleNextPoll()
            }
        }
    }

    private fun obtainOverlayToast(): SponsorOverlayToast? {
        if (!cachedSettings.showToastNotice) return null
        val activity = currentActivityRef?.get() ?: return null
        if (activity.isFinishing || activity.isDestroyed) return null
        val decor = activity.window?.decorView as? ViewGroup ?: return null

        val targetContainer = findPreferredToastHost(decor) ?: decor
        val existing = targetContainer.findViewWithTag<SponsorOverlayToast>(TOAST_TAG)
        if (existing != null) {
            existing.bringToFront()
            return existing
        }
        decor.findViewWithTag<View>(TOAST_TAG)?.let { stale ->
            (stale.parent as? ViewGroup)?.removeView(stale)
        }

        val toast = SponsorOverlayToast(activity).apply { tag = TOAST_TAG }
        val d = activity.resources.displayMetrics.density
        val isPlayerOverlay = targetContainer !== decor
        val lp = FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT,
            ViewGroup.LayoutParams.WRAP_CONTENT,
            Gravity.BOTTOM or Gravity.END,
        ).apply {
            marginEnd = (10 * d).toInt()
            bottomMargin = if (isPlayerOverlay) (42 * d).toInt() else (68 * d).toInt()
        }
        return runCatching {
            targetContainer.addView(toast, lp)
            toast.bringToFront()
            toast
        }.getOrNull()
    }

    private fun findPreferredToastHost(root: ViewGroup): FrameLayout? {
        val preferredNames = listOf("video_area_float_layer_container", "player_float_layer_container")
        val res = root.resources
        val pkg = root.context.packageName
        for (name in preferredNames) {
            val id = res.getIdentifier(name, "id", pkg)
            if (id != 0) {
                val found = root.findViewById<View>(id)
                if (found is FrameLayout && found.visibility == View.VISIBLE && found.width > 200 && found.height > 150) {
                    return found
                }
            }
        }
        return null
    }

    private fun invokeSeekTo(targetSec: Double, isUndo: Boolean = false): Boolean {
        val player = resolveActivePlayer() ?: return false
        val fromSec = player.getPositionMs()?.let { it / 1000.0 }
        val targetMs = (targetSec * 1000.0).toLong().coerceAtLeast(0L)
        internalSeekInProgress.set(true)
        lastInternalSeekAtMs = SystemClock.elapsedRealtime()
        return try {
            val ok = player.seekToMs(targetMs)
            if (ok) {
                val nowElapsed = SystemClock.elapsedRealtime()
                pendingInternalSeek = if (fromSec != null) {
                    PendingInternalSeek(
                        fromSec = fromSec,
                        targetSec = targetSec,
                        startedAtElapsedMs = nowElapsed,
                        isUndo = isUndo,
                    )
                } else {
                    null
                }
                logI("Seeked [${player.label}] -> ${String.format("%.2f", targetSec)}s${if (isUndo) " (undo)" else ""}")
            }
            ok
        } finally {
            lastInternalSeekAtMs = SystemClock.elapsedRealtime()
            internalSeekInProgress.set(false)
        }
    }

    private fun tickPlayback() {
        val player = resolveActivePlayer() ?: return
        val segments = currentSegments
        if (segments.isEmpty() || !cachedSettings.enabled) return

        val posMs = player.getPositionMs() ?: return
        val playerDurMs = player.getDurationMs() ?: 0L
        val isPlaying = player.isPlaying()

        val timeSec = posMs / 1000.0
        val playerDurSec = if (playerDurMs > 0L) playerDurMs / 1000.0 else 0.0

        if (currentDurationSec <= 0.0 && playerDurSec > 1.0) {
            currentDurationSec = playerDurSec
            if (scannedRanges.isEmpty() && completedVideoKey == currentVideoKey) {
                scannedRanges = listOf(TimeRange(0.0, playerDurSec))
            }
            invalidateSeekBars()
        }

        val effectiveAnalyzedDur = currentDurationSec
        if (playerDurSec > 5.0 && effectiveAnalyzedDur > 5.0) {
            val tol = max(6.0, effectiveAnalyzedDur * 0.08)
            if (abs(playerDurSec - effectiveAnalyzedDur) > tol) return
        }
        val durSec = if (effectiveAnalyzedDur > 0.0) effectiveAnalyzedDur else playerDurSec
        if (durSec <= 0.0) return

        val isUserSeek = (System.currentTimeMillis() - lastManualSeekAtMs) < 900L
        val pendingSeek = pendingInternalSeek
        if (pendingSeek != null) {
            val elapsedMs = SystemClock.elapsedRealtime() - pendingSeek.startedAtElapsedMs
            val jumpDist = abs(pendingSeek.targetSec - pendingSeek.fromSec)
            val stillNearOrigin = jumpDist > 1.0 && abs(timeSec - pendingSeek.fromSec) < 1.5
            if (isUserSeek || elapsedMs >= 1500L || !stillNearOrigin) {
                pendingInternalSeek = null
            } else {
                // Async player seek has not moved position yet; wait for the next tick.
                return
            }
        }

        val res = synchronized(skipStateLock) {
            val evaluated = SkipEngine.evaluateSkipStep(
                SkipEngine.EvaluateInput(
                    time = timeSec,
                    duration = durSec,
                    paused = !isPlaying,
                    waiting = false,
                    isUserSeek = isUserSeek,
                    segments = segments,
                    settings = cachedSettings,
                    state = skipState,
                ),
            )
            skipState = evaluated.nextState
            evaluated
        }

        val generation = activeGeneration.get()
        when (val directive = res.directive) {
            is SkipEngine.SkipDirective.AutoSkip -> {
                if (invokeSeekTo(directive.targetTime)) {
                    val skippedSec = (directive.targetTime - timeSec).coerceAtLeast(0.0)
                    appContextRef?.get()?.let { SettingsRepository.recordSkippedDuration(it, skippedSec) }
                    logI(
                        "AUTO-SKIPPED ${directive.segments.joinToString { it.category.id }} " +
                            "${String.format("%.1f", timeSec)}s -> ${String.format("%.1f", directive.targetTime)}s",
                    )
                    mainHandler.post {
                        if (generation != activeGeneration.get()) return@post
                        obtainOverlayToast()?.showAutoSkipNotice(
                            segments = directive.segments,
                            durationSec = cachedSettings.skipNoticeDurationSec,
                            onUndo = {
                                if (generation != activeGeneration.get()) return@showAutoSkipNotice
                                val latestSegments = currentSegments
                                val undoTarget = SkipEngine.computeUndoTargetTime(
                                    directive.segments,
                                    directive.undoStartTime,
                                )
                                synchronized(skipStateLock) {
                                    skipState = SkipEngine.markSegmentsUndone(
                                        skipState,
                                        directive.segments,
                                        latestSegments,
                                    )
                                }
                                val affected = (directive.segments + latestSegments.filter { other ->
                                    directive.segments.any { u -> other.start < u.end && other.end > u.start }
                                }).distinctBy { it.id }
                                activeUndoneSegments = affected
                                lastPromptSegmentId = affected.firstOrNull()?.id
                                invokeSeekTo(undoTarget, isUndo = true)
                                scheduleNextPoll()
                            },
                            onReskip = {
                                if (generation != activeGeneration.get()) return@showAutoSkipNotice
                                val toReskip = if (activeUndoneSegments.isNotEmpty()) {
                                    activeUndoneSegments
                                } else {
                                    directive.segments
                                }
                                synchronized(skipStateLock) {
                                    skipState = SkipEngine.markSegmentsReskipped(skipState, toReskip)
                                }
                                activeUndoneSegments = emptyList()
                                lastPromptSegmentId = null
                                invokeSeekTo(directive.targetTime, isUndo = false)
                                scheduleNextPoll()
                            },
                        )
                    }
                }
            }
            is SkipEngine.SkipDirective.ManualPrompt -> {
                val coveredByUndone = activeUndoneSegments.any { it.id == directive.segment.id }
                if (!coveredByUndone && lastPromptSegmentId != directive.segment.id) {
                    lastPromptSegmentId = directive.segment.id
                    mainHandler.post {
                        if (generation != activeGeneration.get()) return@post
                        obtainOverlayToast()?.showManualPrompt(
                            segment = directive.segment,
                            onSkip = {
                                if (generation != activeGeneration.get()) return@showManualPrompt
                                val target = SkipEngine.clampSeekTarget(directive.segment.end, durSec)
                                synchronized(skipStateLock) {
                                    skipState = SkipEngine.markSegmentsReskipped(skipState, listOf(directive.segment))
                                }
                                if (invokeSeekTo(target)) {
                                    appContextRef?.get()?.let {
                                        SettingsRepository.recordSkippedDuration(it, (target - timeSec).coerceAtLeast(0.0))
                                    }
                                }
                                scheduleNextPoll()
                            },
                            onDismiss = {
                                if (generation != activeGeneration.get()) return@showManualPrompt
                                synchronized(skipStateLock) {
                                    skipState = SkipEngine.markSegmentsUndone(
                                        skipState,
                                        listOf(directive.segment),
                                        currentSegments,
                                    )
                                }
                            },
                        )
                    }
                }
            }
            SkipEngine.SkipDirective.None -> {
                val undoneSegs = activeUndoneSegments
                if (undoneSegs.isNotEmpty()) {
                    val hasPendingUndo = synchronized(skipStateLock) {
                        undoneSegs.any { skipState.visits[it.id]?.pendingUndoEntry == true }
                    }
                    val minStart = undoneSegs.minOf { it.start }
                    val maxEnd = undoneSegs.maxOf { it.end }
                    if (!hasPendingUndo && (timeSec < minStart - 0.5 || timeSec >= maxEnd)) {
                        activeUndoneSegments = emptyList()
                        lastPromptSegmentId = null
                        mainHandler.post {
                            val activity = currentActivityRef?.get() ?: return@post
                            val decor = activity.window?.decorView as? ViewGroup ?: return@post
                            val toast = decor.findViewWithTag<SponsorOverlayToast>(TOAST_TAG)
                            if (toast != null && toast.getCurrentNoticeKind() == SponsorOverlayToast.NoticeKind.UNDONE) {
                                toast.hide()
                            }
                        }
                    }
                }

                val promptId = lastPromptSegmentId
                if (promptId != null && activeUndoneSegments.isEmpty()) {
                    val seg = segments.firstOrNull { it.id == promptId }
                    if (seg == null || timeSec < seg.start - 0.5 || timeSec >= seg.end) {
                        lastPromptSegmentId = null
                        mainHandler.post {
                            val activity = currentActivityRef?.get() ?: return@post
                            val decor = activity.window?.decorView as? ViewGroup ?: return@post
                            val toast = decor.findViewWithTag<SponsorOverlayToast>(TOAST_TAG)
                            if (toast != null && toast.getCurrentNoticeKind() == SponsorOverlayToast.NoticeKind.PENDING) {
                                toast.hide()
                            }
                        }
                    }
                }
            }
        }
    }

    private fun scheduleNextPoll() {
        if (resolveActivePlayer() == null || currentSegments.isEmpty()) return
        if (!pollScheduled.compareAndSet(false, true)) return
        val delayMs = runCatching {
            val player = resolveActivePlayer() ?: return@runCatching 150L
            val posMs = player.getPositionMs() ?: 0L
            val isPlaying = player.isPlaying()
            val rate = player.getPlaybackRate()
            SkipEngine.computeNextBoundaryDelayMs(posMs / 1000.0, rate, !isPlaying, false, currentSegments)
        }.getOrDefault(120L)
        mainHandler.postDelayed(pollRunnable, delayMs)
    }

    private fun logI(msg: String) {
        Log.i(TAG, msg)
        runCatching { XposedBridge.log("$LOG_PREFIX $msg") }
    }

    private fun logW(msg: String) {
        Log.w(TAG, msg)
        runCatching { XposedBridge.log("$LOG_PREFIX [WARN] $msg") }
    }
}
