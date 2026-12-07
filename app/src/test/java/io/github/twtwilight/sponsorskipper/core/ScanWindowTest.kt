package io.github.twtwilight.sponsorskipper.core

import io.github.twtwilight.sponsorskipper.model.SegmentCategory
import io.github.twtwilight.sponsorskipper.model.SponsorSegment
import io.github.twtwilight.sponsorskipper.model.TimeRange
import org.junit.Assert.assertEquals
import org.junit.Test

class ScanWindowTest {

    private val oneHour = 3600.0
    private val window20m = 1200.0

    @Test
    fun plansInitialLookaheadAndSeekWindows() {
        assertEquals(
            listOf(TimeRange(0.0, 1200.0)),
            ScanWindow.planNextScanWindows(
                ScanWindow.PlanWindowInput(0.0, oneHour, emptyList(), emptyList(), window20m)
            )
        )

        // Minute 9 -> 11m ahead -> no prescan yet
        assertEquals(
            emptyList<TimeRange>(),
            ScanWindow.planNextScanWindows(
                ScanWindow.PlanWindowInput(540.0, oneHour, listOf(TimeRange(0.0, 1200.0)), emptyList(), window20m)
            )
        )

        // Minute 10 -> 10m ahead -> triggers [1200, 2400]
        assertEquals(
            listOf(TimeRange(1200.0, 2400.0)),
            ScanWindow.planNextScanWindows(
                ScanWindow.PlanWindowInput(600.0, oneHour, listOf(TimeRange(0.0, 1200.0)), emptyList(), window20m)
            )
        )

        // Seek to 50:00 -> [40m, 60m]
        assertEquals(
            listOf(TimeRange(2400.0, 3600.0)),
            ScanWindow.planNextScanWindows(
                ScanWindow.PlanWindowInput(3000.0, oneHour, listOf(TimeRange(0.0, 1200.0)), emptyList(), window20m)
            )
        )
    }

    @Test
    fun mergesRangesSubtractsCoveredAndStabilizesStreamingSegments() {
        assertEquals(
            listOf(TimeRange(0.0, 3600.0)),
            ScanWindow.mergeTimeRanges(
                listOf(TimeRange(2400.0, 3600.0), TimeRange(0.0, 1200.0), TimeRange(1199.5, 2400.0))
            )
        )

        assertEquals(
            listOf(TimeRange(200.0, 300.0), TimeRange(350.0, 500.0)),
            ScanWindow.subtractCoveredRanges(
                TimeRange(100.0, 500.0),
                listOf(TimeRange(100.0, 200.0), TimeRange(300.0, 350.0))
            )
        )

        val settledOld = SponsorSegment("sponsor-400-850", SegmentCategory.SPONSOR, 40.0, 85.0, 0.92, "old")
        val jittered = SponsorSegment("sponsor-406-845", SegmentCategory.SPONSOR, 40.6, 84.5, 0.91, "jitter")
        val frontierCut = SponsorSegment("sponsor-2250-2380", SegmentCategory.SPONSOR, 225.0, 238.0, 0.90, "cut")

        val mid = ScanWindow.stabilizeStreamingSegments(
            ScanWindow.StabilizeStreamingOptions(
                existing = listOf(settledOld),
                incoming = listOf(jittered, frontierCut),
                islandStart = 0.0,
                islandEnd = 240.0,
                totalDuration = 600.0,
                isFinalPass = false,
            )
        )
        assertEquals(1, mid.size)
        assertEquals(40.0, mid[0].start, 1e-6)
        assertEquals(85.0, mid[0].end, 1e-6)

        val finalSegs = ScanWindow.stabilizeStreamingSegments(
            ScanWindow.StabilizeStreamingOptions(
                existing = mid,
                incoming = listOf(jittered, frontierCut),
                islandStart = 0.0,
                islandEnd = 600.0,
                totalDuration = 600.0,
                isFinalPass = true,
            )
        )
        assertEquals(2, finalSegs.size)
        assertEquals(40.6, finalSegs[0].start, 1e-6)
        assertEquals(238.0, finalSegs[1].end, 1e-6)
    }

    @Test
    fun holdsBackShortUnfinishedIslandsToPreventOodFalsePositives() {
        val oodPrefix = SponsorSegment("sponsor-195-447", SegmentCategory.SPONSOR, 19.5, 44.7, 0.80, "ood")
        val oodMid = SponsorSegment("sponsor-1440-1599", SegmentCategory.SPONSOR, 144.0, 159.9, 0.82, "ood")

        assertEquals(
            emptyList<SponsorSegment>(),
            ScanWindow.stabilizeStreamingSegments(
                ScanWindow.StabilizeStreamingOptions(
                    existing = emptyList(),
                    incoming = listOf(oodPrefix),
                    islandStart = 0.0,
                    islandEnd = 60.0,
                    totalDuration = 564.0,
                    isFinalPass = false,
                )
            )
        )

        assertEquals(
            emptyList<SponsorSegment>(),
            ScanWindow.stabilizeStreamingSegments(
                ScanWindow.StabilizeStreamingOptions(
                    existing = emptyList(),
                    incoming = listOf(oodMid),
                    islandStart = 120.0,
                    islandEnd = 180.0,
                    totalDuration = 564.0,
                    isFinalPass = false,
                )
            )
        )

        val shortVideoFinal = ScanWindow.stabilizeStreamingSegments(
            ScanWindow.StabilizeStreamingOptions(
                existing = emptyList(),
                incoming = listOf(oodPrefix),
                islandStart = 0.0,
                islandEnd = 60.0,
                totalDuration = 60.0,
                isFinalPass = true,
            )
        )
        assertEquals(1, shortVideoFinal.size)
        assertEquals(19.5, shortVideoFinal[0].start, 1e-6)
    }
}
