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
}
