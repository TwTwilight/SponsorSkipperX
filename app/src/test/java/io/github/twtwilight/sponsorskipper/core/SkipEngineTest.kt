package io.github.twtwilight.sponsorskipper.core

import io.github.twtwilight.sponsorskipper.model.ExtensionSettings
import io.github.twtwilight.sponsorskipper.model.SegmentCategory
import io.github.twtwilight.sponsorskipper.model.SkipAction
import io.github.twtwilight.sponsorskipper.model.SponsorSegment
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class SkipEngineTest {

    private fun makeSeg(
        id: String = "sponsor-100-500",
        category: SegmentCategory = SegmentCategory.SPONSOR,
        start: Double = 10.0,
        end: Double = 50.0,
    ) = SponsorSegment(id, category, start, end, 0.95, "广告口播", "local-onnx")

    @Test
    fun autoSkipsSponsorDuringNormalPlayback() {
        val seg = makeSeg(start = 60.0, end = 110.0)
        val settings = ExtensionSettings()
        var state = SkipEngine.createInitialState()

        val step1 = SkipEngine.evaluateSkipStep(
            SkipEngine.EvaluateInput(59.5, 300.0, false, false, false, listOf(seg), settings, state)
        )
        assertEquals(SkipEngine.SkipDirective.None, step1.directive)
        state = step1.nextState

        val step2 = SkipEngine.evaluateSkipStep(
            SkipEngine.EvaluateInput(60.1, 300.0, false, false, false, listOf(seg), settings, state)
        )
        assertTrue(step2.directive is SkipEngine.SkipDirective.AutoSkip)
        val auto = step2.directive as SkipEngine.SkipDirective.AutoSkip
        assertEquals(110.0, auto.targetTime, 1e-6)
        assertEquals(60.0, auto.undoStartTime, 1e-6)
    }

    @Test
    fun preventsReSkipLoopAfterUndoUntilExit() {
        val seg = makeSeg(start = 60.0, end = 110.0)
        val settings = ExtensionSettings()
        val skipped = SkipEngine.evaluateSkipStep(
            SkipEngine.EvaluateInput(60.2, 300.0, false, false, false, listOf(seg), settings, SkipEngine.createInitialState())
        )
        assertTrue(skipped.directive is SkipEngine.SkipDirective.AutoSkip)

        val undoneState = SkipEngine.markSegmentsUndone(skipped.nextState, listOf(seg), listOf(seg))
        val afterUndo = SkipEngine.evaluateSkipStep(
            SkipEngine.EvaluateInput(60.5, 300.0, false, false, false, listOf(seg), settings, undoneState)
        )
        assertTrue(afterUndo.directive is SkipEngine.SkipDirective.ManualPrompt)

        val exited = SkipEngine.evaluateSkipStep(
            SkipEngine.EvaluateInput(115.0, 300.0, false, false, false, listOf(seg), settings, afterUndo.nextState)
        )
        assertEquals(SkipEngine.SkipDirective.None, exited.directive)

        val reEntered = SkipEngine.evaluateSkipStep(
            SkipEngine.EvaluateInput(60.2, 300.0, false, false, false, listOf(seg), settings, exited.nextState)
        )
        assertTrue(reEntered.directive is SkipEngine.SkipDirective.AutoSkip)
    }

    @Test
    fun demotesUserSeekIntoAutoSegmentToManualPrompt() {
        val seg = makeSeg(start = 60.0, end = 110.0)
        val settings = ExtensionSettings(skipOnSeekToSegment = false)
        val res = SkipEngine.evaluateSkipStep(
            SkipEngine.EvaluateInput(75.0, 300.0, false, false, true, listOf(seg), settings, SkipEngine.createInitialState())
        )
        assertTrue(res.directive is SkipEngine.SkipDirective.ManualPrompt)
    }

    @Test
    fun mergesChainedAutoSkipsIntoSingleJump() {
        val s1 = makeSeg(id = "s1", category = SegmentCategory.SPONSOR, start = 60.0, end = 100.0)
        val s2 = makeSeg(id = "s2", category = SegmentCategory.INTERACTION, start = 99.8, end = 120.0)
        val settings = ExtensionSettings(
            categories = ExtensionSettings.defaultCategoryActions() + mapOf(
                SegmentCategory.SPONSOR to SkipAction.AUTO,
                SegmentCategory.INTERACTION to SkipAction.AUTO,
            )
        )
        val res = SkipEngine.evaluateSkipStep(
            SkipEngine.EvaluateInput(60.1, 300.0, false, false, false, listOf(s1, s2), settings, SkipEngine.createInitialState())
        )
        assertTrue(res.directive is SkipEngine.SkipDirective.AutoSkip)
        val auto = res.directive as SkipEngine.SkipDirective.AutoSkip
        assertEquals(120.0, auto.targetTime, 1e-6)
        assertEquals(listOf("s1", "s2"), auto.segments.map { it.id })
    }

    @Test
    fun doesNotAutoSkipWhilePausedAndDemotesFullVideoAdGuardrail() {
        val seg = makeSeg(start = 60.0, end = 110.0)
        val pausedRes = SkipEngine.evaluateSkipStep(
            SkipEngine.EvaluateInput(65.0, 300.0, true, false, false, listOf(seg), ExtensionSettings(), SkipEngine.createInitialState())
        )
        assertEquals(SkipEngine.SkipDirective.None, pausedRes.directive)

        // Full-video >=75% sponsor span must demote to manual prompt
        val fullAd = makeSeg(id = "full-ad", start = 5.0, end = 295.0)
        val fullRes = SkipEngine.evaluateSkipStep(
            SkipEngine.EvaluateInput(10.0, 300.0, false, false, false, listOf(fullAd), ExtensionSettings(), SkipEngine.createInitialState())
        )
        assertTrue(fullRes.directive is SkipEngine.SkipDirective.ManualPrompt)
    }

    @Test
    fun clampsSeekTargetAndComputesAdaptiveBoundaryDelay() {
        assertEquals(299.9, SkipEngine.clampSeekTarget(300.0, 300.0), 1e-2)
        assertEquals(120.0, SkipEngine.clampSeekTarget(120.0, 300.0), 1e-6)

        val seg = makeSeg(start = 60.0, end = 100.0)
        assertEquals(20L, SkipEngine.computeNextBoundaryDelayMs(59.98, 1.0, false, false, listOf(seg)))
        assertEquals(8L, SkipEngine.computeNextBoundaryDelayMs(59.999, 2.0, false, false, listOf(seg)))
        assertEquals(100L, SkipEngine.computeNextBoundaryDelayMs(10.0, 1.0, false, false, listOf(seg)))
    }

    @Test
    fun undoSurvivesAsyncSeekStillReportingPostSkipPosition() {
        val seg = makeSeg(start = 60.0, end = 110.0)
        val settings = ExtensionSettings()

        // 1. Auto-skip at 60.1s -> player jumps to 112.0s
        val skipped = SkipEngine.evaluateSkipStep(
            SkipEngine.EvaluateInput(60.1, 300.0, false, false, false, listOf(seg), settings, SkipEngine.createInitialState())
        )
        assertTrue(skipped.directive is SkipEngine.SkipDirective.AutoSkip)

        val afterSkip = SkipEngine.evaluateSkipStep(
            SkipEngine.EvaluateInput(112.0, 300.0, false, false, false, listOf(seg), settings, skipped.nextState)
        )
        assertEquals(SkipEngine.SkipDirective.None, afterSkip.directive)

        // 2. User taps Undo while player is at 112.0s; async seekTo(60.05s) takes several ticks to take effect
        var state = SkipEngine.markSegmentsUndone(afterSkip.nextState, listOf(seg), listOf(seg))
        for (staleTime in listOf(112.05, 112.15, 112.25)) {
            val tick = SkipEngine.evaluateSkipStep(
                SkipEngine.EvaluateInput(staleTime, 300.0, false, false, false, listOf(seg), settings, state)
            )
            assertEquals(SkipEngine.SkipDirective.None, tick.directive)
            state = tick.nextState
        }

        // 3. Async seek completes at 60.05s -> must NOT auto-skip again
        val landed = SkipEngine.evaluateSkipStep(
            SkipEngine.EvaluateInput(60.05, 300.0, false, false, false, listOf(seg), settings, state)
        )
        assertTrue(landed.directive is SkipEngine.SkipDirective.ManualPrompt)

        // 4. Exit after watching -> re-entering later auto-skips again
        val exited = SkipEngine.evaluateSkipStep(
            SkipEngine.EvaluateInput(110.5, 300.0, false, false, false, listOf(seg), settings, landed.nextState)
        )
        assertEquals(SkipEngine.SkipDirective.None, exited.directive)

        val reEntered = SkipEngine.evaluateSkipStep(
            SkipEngine.EvaluateInput(60.2, 300.0, false, false, false, listOf(seg), settings, exited.nextState)
        )
        assertTrue(reEntered.directive is SkipEngine.SkipDirective.AutoSkip)
    }

    @Test
    fun undoSurvivesKeyframeSeekBeforeStartAndBriefBackwardSnap() {
        val seg = makeSeg(start = 60.0, end = 110.0)
        val settings = ExtensionSettings()

        var state = SkipEngine.markSegmentsUndone(SkipEngine.createInitialState(), listOf(seg), listOf(seg))

        // Keyframe seek lands 2 seconds before seg.start
        for (preTime in listOf(58.0, 59.0, 59.95)) {
            val tick = SkipEngine.evaluateSkipStep(
                SkipEngine.EvaluateInput(preTime, 300.0, false, false, false, listOf(seg), settings, state)
            )
            assertEquals(SkipEngine.SkipDirective.None, tick.directive)
            state = tick.nextState
        }

        // Enters seg -> must be ManualPrompt, never AutoSkip
        val entered = SkipEngine.evaluateSkipStep(
            SkipEngine.EvaluateInput(60.05, 300.0, false, false, false, listOf(seg), settings, state)
        )
        assertTrue(entered.directive is SkipEngine.SkipDirective.ManualPrompt)

        // Player A/V clock or keyframe briefly snaps backwards to 58.6s without user seek
        val snappedBack = SkipEngine.evaluateSkipStep(
            SkipEngine.EvaluateInput(58.6, 300.0, false, false, false, listOf(seg), settings, entered.nextState)
        )
        assertEquals(SkipEngine.SkipDirective.None, snappedBack.directive)

        // Crosses seg.start again -> STILL must not AutoSkip
        val reCrossed = SkipEngine.evaluateSkipStep(
            SkipEngine.EvaluateInput(60.1, 300.0, false, false, false, listOf(seg), settings, snappedBack.nextState)
        )
        assertTrue(reCrossed.directive is SkipEngine.SkipDirective.ManualPrompt)
    }

    @Test
    fun undoCoversChainedSegmentsAndMigratesAcrossSegmentIdRefinement() {
        val s1 = makeSeg(id = "sponsor-600-1000", category = SegmentCategory.SPONSOR, start = 60.0, end = 100.0)
        val s2 = makeSeg(id = "interaction-998-1200", category = SegmentCategory.INTERACTION, start = 99.8, end = 120.0)
        val settings = ExtensionSettings(
            categories = ExtensionSettings.defaultCategoryActions() + mapOf(
                SegmentCategory.SPONSOR to SkipAction.AUTO,
                SegmentCategory.INTERACTION to SkipAction.AUTO,
            )
        )

        val skipped = SkipEngine.evaluateSkipStep(
            SkipEngine.EvaluateInput(60.1, 300.0, false, false, false, listOf(s1, s2), settings, SkipEngine.createInitialState())
        )
        assertTrue(skipped.directive is SkipEngine.SkipDirective.AutoSkip)
        val auto = skipped.directive as SkipEngine.SkipDirective.AutoSkip

        val undoTarget = SkipEngine.computeUndoTargetTime(auto.segments, auto.undoStartTime)
        assertTrue(undoTarget > s1.start && undoTarget < s1.end)

        var state = SkipEngine.markSegmentsUndone(skipped.nextState, auto.segments, listOf(s1, s2))

        // Playing inside s1 (before s2 starts) must keep s2 pending-undone
        val inS1 = SkipEngine.evaluateSkipStep(
            SkipEngine.EvaluateInput(70.0, 300.0, false, false, false, listOf(s1, s2), settings, state)
        )
        assertTrue(inS1.directive is SkipEngine.SkipDirective.ManualPrompt)
        state = inS1.nextState

        // Progressive scan slightly shifts s2 boundaries (new ID)
        val s2Refined = makeSeg(id = "interaction-999-1201", category = SegmentCategory.INTERACTION, start = 99.9, end = 120.1)
        state = SkipEngine.migrateVisitsForUpdatedSegments(state, listOf(s1, s2), listOf(s1, s2Refined))

        // Entering s2Refined must NOT auto-skip
        val inS2 = SkipEngine.evaluateSkipStep(
            SkipEngine.EvaluateInput(100.5, 300.0, false, false, false, listOf(s1, s2Refined), settings, state)
        )
        assertTrue(inS2.directive is SkipEngine.SkipDirective.ManualPrompt)
    }

    @Test
    fun userSeekClearsPendingUndoAndReskipResetsCleanly() {
        val seg = makeSeg(start = 60.0, end = 110.0)
        val settings = ExtensionSettings()

        val undone = SkipEngine.markSegmentsUndone(SkipEngine.createInitialState(), listOf(seg), listOf(seg))
        val userSeekedAway = SkipEngine.evaluateSkipStep(
            SkipEngine.EvaluateInput(20.0, 300.0, false, false, true, listOf(seg), settings, undone)
        )
        assertEquals(SkipEngine.SkipDirective.None, userSeekedAway.directive)

        val reEntered = SkipEngine.evaluateSkipStep(
            SkipEngine.EvaluateInput(60.2, 300.0, false, false, false, listOf(seg), settings, userSeekedAway.nextState)
        )
        assertTrue(reEntered.directive is SkipEngine.SkipDirective.AutoSkip)

        // Reskip marks as autoSkippedThisVisit so staying inside briefly doesn't re-trigger, and exiting resets
        val reskipped = SkipEngine.markSegmentsReskipped(undone, listOf(seg))
        val stillInside = SkipEngine.evaluateSkipStep(
            SkipEngine.EvaluateInput(65.0, 300.0, false, false, false, listOf(seg), settings, reskipped)
        )
        assertEquals(SkipEngine.SkipDirective.None, stillInside.directive)

        val exited = SkipEngine.evaluateSkipStep(
            SkipEngine.EvaluateInput(111.0, 300.0, false, false, false, listOf(seg), settings, stillInside.nextState)
        )
        assertEquals(SkipEngine.SkipDirective.None, exited.directive)
    }
}
