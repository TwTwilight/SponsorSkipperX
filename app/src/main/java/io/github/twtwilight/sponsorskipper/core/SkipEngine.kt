package io.github.twtwilight.sponsorskipper.core

import io.github.twtwilight.sponsorskipper.model.ExtensionSettings
import io.github.twtwilight.sponsorskipper.model.SkipAction
import io.github.twtwilight.sponsorskipper.model.SponsorSegment
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min

/**
 * 1:1 Kotlin port of `extension/src/core/skip-engine.ts`.
 */
object SkipEngine {

    data class SegmentVisit(
        val inside: Boolean = false,
        val excludedByUndo: Boolean = false,
        val manualOnlyThisVisit: Boolean = false,
        val autoSkippedThisVisit: Boolean = false,
        val pendingUndoEntry: Boolean = false,
    )

    data class SkipEngineState(
        val visits: Map<String, SegmentVisit> = emptyMap(),
    )

    sealed class SkipDirective {
        data object None : SkipDirective()
        data class AutoSkip(
            val segments: List<SponsorSegment>,
            val targetTime: Double,
            val undoStartTime: Double,
        ) : SkipDirective()

        data class ManualPrompt(
            val segment: SponsorSegment,
        ) : SkipDirective()
    }

    data class EvaluateInput(
        val time: Double,
        val duration: Double,
        val paused: Boolean,
        val waiting: Boolean,
        val isUserSeek: Boolean,
        val segments: List<SponsorSegment>,
        val settings: ExtensionSettings,
        val state: SkipEngineState,
    )

    data class EvaluateResult(
        val nextState: SkipEngineState,
        val directive: SkipDirective,
    )

    fun createInitialState(): SkipEngineState = SkipEngineState()

    fun getSegmentAction(seg: SponsorSegment, settings: ExtensionSettings): SkipAction =
        settings.actionFor(seg.category)

    fun isInsideHalfOpen(time: Double, seg: SponsorSegment): Boolean =
        time >= seg.start && time < seg.end

    fun clampSeekTarget(end: Double, duration: Double): Double {
        if (!duration.isFinite() || duration <= 0.0) return end
        if (end >= duration - 0.05) {
            return max(0.0, duration - 0.1)
        }
        return max(0.0, min(end, duration))
    }

    fun mergeChainedAutoSkips(
        triggerSegment: SponsorSegment,
        allAutoSegments: List<SponsorSegment>,
    ): List<SponsorSegment> {
        val included = ArrayList<SponsorSegment>().apply { add(triggerSegment) }
        val includedIds = HashSet<String>().apply { add(triggerSegment.id) }
        var currentEnd = triggerSegment.end
        var changed = true

        while (changed) {
            changed = false
            for (seg in allAutoSegments) {
                if (seg.id in includedIds) continue
                if (seg.start <= currentEnd + 0.5 && seg.end > currentEnd) {
                    included.add(seg)
                    includedIds.add(seg.id)
                    currentEnd = seg.end
                    changed = true
                }
            }
        }
        included.sortBy { it.start }
        return included
    }

    fun computeUndoTargetTime(
        segments: List<SponsorSegment>,
        undoStartTime: Double,
    ): Double {
        val firstEnd = segments.minOfOrNull { it.end } ?: undoStartTime
        val safeInsideOffset = min(0.05, max(0.01, (firstEnd - undoStartTime) / 4.0))
        return max(0.0, undoStartTime + safeInsideOffset)
    }

    fun markSegmentsUndone(
        state: SkipEngineState,
        undoneSegments: List<SponsorSegment>,
        allSegments: List<SponsorSegment>,
    ): SkipEngineState {
        val nextVisits = state.visits.toMutableMap()
        val idsToExclude = undoneSegments.map { it.id }.toMutableSet()

        for (undone in undoneSegments) {
            for (other in allSegments) {
                if (other.start < undone.end && other.end > undone.start) {
                    idsToExclude.add(other.id)
                }
            }
        }
        for (id in idsToExclude) {
            val prev = nextVisits[id] ?: SegmentVisit()
            nextVisits[id] = prev.copy(
                inside = false,
                excludedByUndo = true,
                autoSkippedThisVisit = false,
                pendingUndoEntry = true,
            )
        }
        return SkipEngineState(nextVisits)
    }

    fun markSegmentsReskipped(
        state: SkipEngineState,
        segments: List<SponsorSegment>,
    ): SkipEngineState {
        if (segments.isEmpty()) return state
        val nextVisits = state.visits.toMutableMap()
        for (seg in segments) {
            nextVisits[seg.id] = SegmentVisit(
                inside = true,
                excludedByUndo = false,
                manualOnlyThisVisit = false,
                autoSkippedThisVisit = true,
                pendingUndoEntry = false,
            )
        }
        return SkipEngineState(nextVisits)
    }

    fun migrateVisitsForUpdatedSegments(
        state: SkipEngineState,
        prevSegments: List<SponsorSegment>,
        nextSegments: List<SponsorSegment>,
    ): SkipEngineState {
        if (prevSegments.isEmpty() || nextSegments.isEmpty() || state.visits.isEmpty()) return state
        val nextVisits = state.visits.toMutableMap()
        var changed = false
        for (nextSeg in nextSegments) {
            if (nextVisits.containsKey(nextSeg.id)) continue
            for (oldSeg in prevSegments) {
                if (oldSeg.category != nextSeg.category) continue
                val inter = max(0.0, min(oldSeg.end, nextSeg.end) - max(oldSeg.start, nextSeg.start))
                if (inter <= 0.0) continue
                val union = max(oldSeg.end, nextSeg.end) - min(oldSeg.start, nextSeg.start)
                val minLen = max(0.5, min(oldSeg.end - oldSeg.start, nextSeg.end - nextSeg.start))
                if ((union > 0.0 && inter / union >= 0.3) || inter / minLen >= 0.5) {
                    val oldVisit = state.visits[oldSeg.id]
                    if (oldVisit != null) {
                        nextVisits[nextSeg.id] = oldVisit
                        changed = true
                    }
                    break
                }
            }
        }
        return if (changed) SkipEngineState(nextVisits) else state
    }

    fun evaluateSkipStep(input: EvaluateInput): EvaluateResult {
        val (time, duration, paused, waiting, isUserSeek, segments, settings, state) = input
        val nextVisits = HashMap<String, SegmentVisit>(segments.size)

        for (seg in segments) {
            val prev = state.visits[seg.id] ?: SegmentVisit()
            val nowInside = isInsideHalfOpen(time, seg)
            nextVisits[seg.id] = when {
                nowInside && prev.pendingUndoEntry -> prev.copy(
                    inside = true,
                    excludedByUndo = true,
                    autoSkippedThisVisit = false,
                    pendingUndoEntry = false,
                )
                !nowInside && prev.pendingUndoEntry -> {
                    if (isUserSeek) {
                        SegmentVisit()
                    } else {
                        prev.copy(inside = false)
                    }
                }
                nowInside && !prev.inside -> SegmentVisit(
                    inside = true,
                    excludedByUndo = false,
                    manualOnlyThisVisit = isUserSeek && !settings.skipOnSeekToSegment,
                    autoSkippedThisVisit = false,
                )
                !nowInside && prev.inside -> {
                    if (!isUserSeek && prev.excludedByUndo && time < seg.start && time >= seg.start - 5.0) {
                        prev.copy(
                            inside = false,
                            pendingUndoEntry = true,
                            autoSkippedThisVisit = false,
                        )
                    } else {
                        SegmentVisit()
                    }
                }
                else -> prev.copy(inside = nowInside)
            }
        }

        if (!settings.enabled || segments.isEmpty()) {
            return EvaluateResult(SkipEngineState(nextVisits), SkipDirective.None)
        }
        if (duration > 1.0 && time >= duration - 0.15) {
            return EvaluateResult(SkipEngineState(nextVisits), SkipDirective.None)
        }

        val activeSegments = segments.filter { isInsideHalfOpen(time, it) }
        if (activeSegments.isEmpty()) {
            return EvaluateResult(SkipEngineState(nextVisits), SkipDirective.None)
        }

        fun isFullVideoAdGuard(spanSec: Double): Boolean =
            duration.isFinite() && duration >= 30.0 && spanSec / duration >= 0.75

        if (!paused && !waiting) {
            val eligibleAuto = segments.filter { s ->
                if (getSegmentAction(s, settings) != SkipAction.AUTO) return@filter false
                val v = nextVisits[s.id]
                v == null || (!v.excludedByUndo && !v.manualOnlyThisVisit && !v.autoSkippedThisVisit)
            }
            val eligibleIds = eligibleAuto.map { it.id }.toSet()
            val activeAuto = activeSegments.firstOrNull { it.id in eligibleIds }
            if (activeAuto != null) {
                val merged = mergeChainedAutoSkips(activeAuto, eligibleAuto)
                val minStart = merged.minOf { it.start }
                val maxEnd = merged.maxOf { it.end }
                val targetTime = clampSeekTarget(maxEnd, duration)
                if (!isFullVideoAdGuard(maxEnd - minStart) && targetTime > time + 0.15) {
                    for (m in merged) {
                        val prev = nextVisits[m.id] ?: SegmentVisit()
                        nextVisits[m.id] = prev.copy(autoSkippedThisVisit = true)
                    }
                    return EvaluateResult(
                        nextState = SkipEngineState(nextVisits),
                        directive = SkipDirective.AutoSkip(
                            segments = merged,
                            targetTime = targetTime,
                            undoStartTime = minStart,
                        ),
                    )
                }
            }
        }

        val manualCandidate = activeSegments.firstOrNull { s ->
            when (getSegmentAction(s, settings)) {
                SkipAction.MANUAL -> true
                SkipAction.AUTO -> {
                    if (isFullVideoAdGuard(s.end - s.start)) true
                    else {
                        val v = nextVisits[s.id]
                        v?.manualOnlyThisVisit == true || v?.excludedByUndo == true
                    }
                }
                SkipAction.DISABLED -> false
            }
        }
        if (manualCandidate != null) {
            return EvaluateResult(
                nextState = SkipEngineState(nextVisits),
                directive = SkipDirective.ManualPrompt(manualCandidate),
            )
        }

        return EvaluateResult(SkipEngineState(nextVisits), SkipDirective.None)
    }

    fun computeNextBoundaryDelayMs(
        time: Double,
        playbackRate: Double,
        paused: Boolean,
        waiting: Boolean,
        segments: List<SponsorSegment>,
    ): Long {
        if (paused || waiting || segments.isEmpty()) return 120L
        val rate = if (playbackRate > 0.0) playbackRate else 1.0
        var nextEdge = Double.POSITIVE_INFINITY
        for (s in segments) {
            if (s.start > time && s.start < nextEdge) nextEdge = s.start
            if (s.end > time && s.end < nextEdge) nextEdge = s.end
        }
        if (!nextEdge.isFinite()) return 120L
        val msUntilEdge = ((nextEdge - time) * 1000.0) / rate
        return max(8L, min(100L, floor(msUntilEdge).toLong()))
    }
}
