package io.github.twtwilight.sponsorskipper.core

import io.github.twtwilight.sponsorskipper.model.SponsorSegment
import io.github.twtwilight.sponsorskipper.model.TimeRange
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToLong

/**
 * 1:1 Kotlin port of `extension/src/core/scan-window.ts`.
 */
object ScanWindow {

    private const val DEFAULT_GAP_TOLERANCE_SEC = 1.0
    private const val MIN_UNSCANNED_SLIVER_SEC = 3.0

    private fun round2(v: Double): Double = (v * 100.0).roundToLong() / 100.0

    fun mergeTimeRanges(
        ranges: List<TimeRange>,
        duration: Double = Double.POSITIVE_INFINITY,
        gapToleranceSec: Double = DEFAULT_GAP_TOLERANCE_SEC,
    ): List<TimeRange> {
        val valid = ArrayList<TimeRange>()
        for (r in ranges) {
            if (!r.start.isFinite() || !r.end.isFinite()) continue
            val start = max(0.0, min(r.start, duration))
            val end = max(start, min(r.end, duration))
            if (end - start <= 0.05) continue
            valid.add(TimeRange(round2(start), round2(end)))
        }
        if (valid.size <= 1) return valid
        valid.sortWith(compareBy<TimeRange> { it.start }.thenBy { it.end })

        val merged = ArrayList<TimeRange>()
        merged.add(valid[0])
        for (i in 1 until valid.size) {
            val prev = merged.last()
            val cur = valid[i]
            if (cur.start <= prev.end + gapToleranceSec) {
                merged[merged.lastIndex] = prev.copy(end = max(prev.end, cur.end))
            } else {
                merged.add(cur)
            }
        }
        return merged
    }

    fun subtractCoveredRanges(
        target: TimeRange,
        covered: List<TimeRange>,
        minSliverSec: Double = MIN_UNSCANNED_SLIVER_SEC,
    ): List<TimeRange> {
        if (target.end <= target.start) return emptyList()
        val mergedCovered = mergeTimeRanges(covered)
        val result = ArrayList<TimeRange>()
        var cursor = target.start

        for (cov in mergedCovered) {
            if (cov.end <= cursor) continue
            if (cov.start >= target.end) break
            if (cov.start > cursor) {
                val segEnd = min(cov.start, target.end)
                if (segEnd - cursor >= minSliverSec) {
                    result.add(TimeRange(round2(cursor), round2(segEnd)))
                }
            }
            cursor = max(cursor, cov.end)
            if (cursor >= target.end) break
        }
        if (target.end - cursor >= minSliverSec) {
            result.add(TimeRange(round2(cursor), round2(target.end)))
        }
        return result
    }

    fun findContainingRange(
        time: Double,
        ranges: List<TimeRange>,
        toleranceSec: Double = 0.5,
    ): TimeRange? = ranges.firstOrNull { time >= it.start - toleranceSec && time <= it.end + toleranceSec }

    fun getTotalScannedSeconds(ranges: List<TimeRange>): Double =
        mergeTimeRanges(ranges).sumOf { max(0.0, it.end - it.start) }

    data class PlanWindowInput(
        val currentTime: Double,
        val duration: Double,
        val scannedRanges: List<TimeRange>,
        val inFlightRanges: List<TimeRange>,
        val windowSec: Double,
        val lookaheadSec: Double? = null,
        val seekBackwardSec: Double? = null,
    )

    fun planNextScanWindows(input: PlanWindowInput): List<TimeRange> {
        val duration = input.duration
        if (!duration.isFinite() || duration <= 0.0) return emptyList()

        val currentTime = max(0.0, min(input.currentTime, duration))
        val known = mergeTimeRanges(input.scannedRanges + input.inFlightRanges, duration)

        if (input.windowSec <= 0.0 || duration <= input.windowSec + 15.0) {
            return subtractCoveredRanges(TimeRange(0.0, duration), known)
        }

        val lookaheadSec = input.lookaheadSec ?: min(600.0, input.windowSec / 2.0)
        val seekBackwardSec = input.seekBackwardSec ?: min(600.0, input.windowSec / 2.0)

        val containing = findContainingRange(currentTime, known)
        if (containing == null) {
            val desiredStart = if (currentTime <= 5.0) 0.0 else max(0.0, currentTime - seekBackwardSec)
            val desiredEnd = min(duration, max(desiredStart + input.windowSec, currentTime + input.windowSec))
            val missing = subtractCoveredRanges(TimeRange(desiredStart, desiredEnd), known)
            return missing.sortedWith(
                compareBy<TimeRange> {
                    if (currentTime >= it.start && currentTime <= it.end) 0 else 1
                }.thenBy { abs(it.start - currentTime) }
            )
        }

        val remainingAhead = containing.end - currentTime
        if (containing.end < duration - MIN_UNSCANNED_SLIVER_SEC && remainingAhead <= lookaheadSec) {
            val nextStart = containing.end
            val nextEnd = min(duration, nextStart + input.windowSec)
            return subtractCoveredRanges(TimeRange(nextStart, nextEnd), known)
        }
        return emptyList()
    }

    fun mergeDiscoveredSegments(
        existing: List<SponsorSegment>,
        incoming: List<SponsorSegment>,
    ): List<SponsorSegment> {
        if (incoming.isEmpty()) return existing.sortedBy { it.start }
        val all = (existing + incoming).sortedBy { it.start }
        val merged = ArrayList<SponsorSegment>()

        for (seg in all) {
            val prev = merged.lastOrNull()
            if (prev != null && prev.category == seg.category && seg.start <= prev.end + 2.5) {
                val newEnd = max(prev.end, seg.end)
                val newConf = max(prev.confidence, seg.confidence)
                val newReason = if (seg.reason.isNotEmpty() && !prev.reason.contains(seg.reason)) {
                    if (prev.reason.isNotEmpty()) "${prev.reason}；${seg.reason}".take(80) else seg.reason
                } else prev.reason
                merged[merged.lastIndex] = prev.copy(
                    end = newEnd,
                    confidence = newConf,
                    reason = newReason,
                    id = "${prev.category.id}-${(prev.start * 10.0).roundToLong()}-${(newEnd * 10.0).roundToLong()}",
                )
            } else {
                merged.add(seg)
            }
        }
        return merged
    }

    data class StabilizeStreamingOptions(
        val existing: List<SponsorSegment>,
        val incoming: List<SponsorSegment>,
        val islandStart: Double,
        val islandEnd: Double,
        val totalDuration: Double,
        val isFinalPass: Boolean,
        val frontierGuardSec: Double = 10.0,
        val settledMarginSec: Double = 90.0,
        val antiJitterThresholdSec: Double = 4.0,
        val minUnfinishedIslandSec: Double = 120.0,
    )

    private fun segmentOverlapSec(a: SponsorSegment, b: SponsorSegment): Double =
        max(0.0, min(a.end, b.end) - max(a.start, b.start))

    private fun segmentIou(a: SponsorSegment, b: SponsorSegment): Double {
        val inter = segmentOverlapSec(a, b)
        if (inter <= 0.0) return 0.0
        val union = max(a.end, b.end) - min(a.start, b.start)
        return if (union > 0.0) inter / union else 0.0
    }

    fun stabilizeStreamingSegments(options: StabilizeStreamingOptions): List<SponsorSegment> {
        val outside = ArrayList<SponsorSegment>()
        val insideOld = ArrayList<SponsorSegment>()
        for (seg in options.existing) {
            val mid = (seg.start + seg.end) / 2.0
            if (mid < options.islandStart - 0.5 || mid > options.islandEnd + 0.5) {
                outside.add(seg)
            } else {
                insideOld.add(seg)
            }
        }

        if (options.isFinalPass) {
            return mergeDiscoveredSegments(outside, options.incoming)
        }

        val hasUnfinishedRightFrontier = options.totalDuration > 0.0 && options.islandEnd < options.totalDuration - 5.0
        val hasUnfinishedLeftFrontier = options.islandStart > 5.0
        val islandSpan = max(0.0, options.islandEnd - options.islandStart)

        if ((hasUnfinishedRightFrontier || hasUnfinishedLeftFrontier) && islandSpan < options.minUnfinishedIslandSec) {
            return mergeDiscoveredSegments(outside, emptyList())
        }

        val filteredIncoming = options.incoming.filter { seg ->
            if (hasUnfinishedRightFrontier && seg.end >= options.islandEnd - options.frontierGuardSec) return@filter false
            if (hasUnfinishedLeftFrontier && seg.start <= options.islandStart + options.frontierGuardSec) return@filter false
            true
        }

        val usedIncoming = HashSet<Int>()
        val stabilizedInside = ArrayList<SponsorSegment>()

        for (oldSeg in insideOld) {
            val isSettledRight = !hasUnfinishedRightFrontier || oldSeg.end <= options.islandEnd - options.settledMarginSec
            val isSettledLeft = !hasUnfinishedLeftFrontier || oldSeg.start >= options.islandStart + options.settledMarginSec
            val isSettled = isSettledRight && isSettledLeft

            var bestIdx = -1
            var bestIou = 0.0
            for (i in filteredIncoming.indices) {
                if (i in usedIncoming) continue
                val cand = filteredIncoming[i]
                if (cand.category != oldSeg.category) continue
                val iou = segmentIou(oldSeg, cand)
                val ov = segmentOverlapSec(oldSeg, cand)
                val minLen = max(0.5, min(oldSeg.end - oldSeg.start, cand.end - cand.start))
                if ((iou >= 0.4 || ov / minLen >= 0.5) && iou >= bestIou) {
                    bestIou = iou
                    bestIdx = i
                }
            }

            if (bestIdx >= 0) {
                usedIncoming.add(bestIdx)
                val cand = filteredIncoming[bestIdx]
                val deltaStart = abs(cand.start - oldSeg.start)
                val deltaEnd = abs(cand.end - oldSeg.end)
                if (isSettled && deltaStart <= options.antiJitterThresholdSec && deltaEnd <= options.antiJitterThresholdSec) {
                    stabilizedInside.add(oldSeg.copy(confidence = max(oldSeg.confidence, cand.confidence)))
                } else {
                    stabilizedInside.add(cand)
                }
            } else if (isSettled && oldSeg.confidence >= 0.88) {
                stabilizedInside.add(oldSeg)
            }
        }

        for (i in filteredIncoming.indices) {
            if (i !in usedIncoming) {
                stabilizedInside.add(filteredIncoming[i])
            }
        }
        return mergeDiscoveredSegments(outside, stabilizedInside)
    }
}
