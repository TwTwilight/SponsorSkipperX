package io.github.twtwilight.sponsorskipper.core

import io.github.twtwilight.sponsorskipper.model.SegmentCategory
import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.exp
import kotlin.math.floor
import kotlin.math.max

class SponsorDecoderTest {

    @Test
    fun pools60msLfrTo1HzAndForwardFillsTail() {
        val hiddenDim = 4
        val numLfrFrames = 500
        val encoderOut = FloatArray(numLfrFrames * hiddenDim)
        for (f in 0 until numLfrFrames) {
            val sec = floor((f + 0.5) * SponsorDecoder.SENSEVOICE_LFR_FRAME_SEC).toInt()
            for (d in 0 until hiddenDim) {
                encoderOut[f * hiddenDim + d] = (sec * 10 + d).toFloat()
            }
        }
        val pooled = SponsorDecoder.poolEncoderOutputTo1Hz(encoderOut, numLfrFrames, hiddenDim, 30.0)
        assertEquals(30, pooled.numSeconds)
        for (s in 0 until 30) {
            for (d in 0 until hiddenDim) {
                assertEquals((s * 10 + d).toFloat(), pooled.feats1Hz[s * hiddenDim + d], 1e-5f)
            }
        }

        val shortEnc = FloatArray(20 * 2)
        for (f in 0 until 20) {
            val sec = floor((f + 0.5) * SponsorDecoder.SENSEVOICE_LFR_FRAME_SEC).toInt()
            shortEnc[f * 2] = if (sec == 0) 1.0f else 5.0f
            shortEnc[f * 2 + 1] = if (sec == 0) 2.0f else 6.0f
        }
        val shortPooled = SponsorDecoder.poolEncoderOutputTo1Hz(shortEnc, 20, 2, 2.4)
        assertEquals(3, shortPooled.numSeconds)
        assertArrayEquals(floatArrayOf(1f, 2f, 5f, 6f, 5f, 6f), shortPooled.feats1Hz, 1e-5f)
    }

    @Test
    fun buildsExact3ChannelPositionFeatures() {
        val startPos = SponsorDecoder.buildPositionFeatures(3, 0.0, 1200.0)
        assertEquals(3 * SponsorDecoder.POS_FEAT_DIM, startPos.size)
        assertEquals((0.5 / 1200.0).toFloat(), startPos[0], 1e-6f)
        assertEquals((0.5 / 600.0).toFloat(), startPos[1], 1e-6f)
        assertEquals(1.0f, startPos[2], 1e-6f)

        val midPos = SponsorDecoder.buildPositionFeatures(2, 600.0, 1200.0)
        assertEquals((600.5 / 1200.0).toFloat(), midPos[0], 1e-6f)
        assertEquals(1.0f, midPos[1], 1e-6f)
        assertEquals((599.5 / 600.0).toFloat(), midPos[2], 1e-6f)
    }

    @Test
    fun decodesWithHysteresisGapBridgingMinDurationAndOffset() {
        val numSec = 60
        val frameProbs = FloatArray(numSec * 5)
        for (t in 10..17) frameProbs[t * 5 + 0] = 0.92f
        for (t in 20..25) frameProbs[t * 5 + 0] = 0.90f
        for (t in 40..42) frameProbs[t * 5 + 0] = 0.95f // too short (<6s)
        for (t in 48..51) frameProbs[t * 5 + 2] = 0.72f // interaction >= 3s

        val segments = SponsorDecoder.decodeSegmentsFromProbs(
            SponsorDecoder.DecodeSegmentsOptions(
                frameProbs = frameProbs,
                numSteps = numSec,
                offsetSec = 100.0,
                totalDuration = 300.0,
                sponsorThreshold = 0.85,
                otherThreshold = 0.65,
            )
        )
        assertEquals(2, segments.size)
        assertEquals(SegmentCategory.SPONSOR, segments[0].category)
        assertEquals(110.0, segments[0].start, 1e-6)
        assertEquals(126.0, segments[0].end, 1e-6)
        assertEquals("sponsor-1100-1260", segments[0].id)
        assertTrue(segments[0].confidence > 0.7)

        assertEquals(SegmentCategory.INTERACTION, segments[1].category)
        assertEquals(148.0, segments[1].start, 1e-6)
        assertEquals(152.0, segments[1].end, 1e-6)
    }

    @Test
    fun matchesPythonV2DecoderOnV2ParityFixture() {
        val stream = javaClass.classLoader!!.getResourceAsStream("fixtures/v2_parity.json")!!
        val fixture = JSONObject(stream.bufferedReader(Charsets.UTF_8).use { it.readText() })
        val expected = fixture.getJSONArray("decoder_expected")

        val tLen = 400
        val fp = FloatArray(tLen * 5)
        val bp = FloatArray(tLen * 5 * 2)
        val op = FloatArray(tLen * 5 * 2)
        val vp = floatArrayOf(0.95f, 0f, 0f, 0f, 0f)

        for (t in 52 until 183) fp[t * 5] = 0.65f
        for (t in 81 until 183) fp[t * 5] = 0.92f
        for (t in 183 until 189) fp[t * 5] = 0.68f
        for (t in 189 until 282) fp[t * 5] = 0.93f

        for (t in 0 until tLen) {
            val c = (t + 0.5) * 0.25
            val bs1 = exp(-0.5 * ((c - 20.3) / 0.5).let { it * it }) * 0.85
            val bs2 = exp(-0.5 * ((c - 47.2) / 0.5).let { it * it }) * 0.85
            val be1 = exp(-0.5 * ((c - 45.6) / 0.5).let { it * it }) * 0.85
            val be2 = exp(-0.5 * ((c - 70.4) / 0.5).let { it * it }) * 0.85
            bp[(t * 5 + 0) * 2 + 0] = max(bs1, bs2).toFloat()
            bp[(t * 5 + 0) * 2 + 1] = max(be1, be2).toFloat()

            if (t in 81 until 183) {
                op[(t * 5 + 0) * 2 + 0] = max(0.1, c - 20.3).toFloat()
                op[(t * 5 + 0) * 2 + 1] = max(0.1, 45.6 - c).toFloat()
            } else if (t in 189 until 282) {
                op[(t * 5 + 0) * 2 + 0] = max(0.1, c - 47.2).toFloat()
                op[(t * 5 + 0) * 2 + 1] = max(0.1, 70.4 - c).toFloat()
            }
        }

        val decoded = SponsorDecoder.decodeSegmentsFromProbs(
            SponsorDecoder.DecodeSegmentsOptions(
                frameProbs = fp,
                numSteps = tLen,
                boundaryProbs = bp,
                offsetPreds = op,
                videoProbs = vp,
                stepSec = 0.25,
                offsetSec = 0.0,
                totalDuration = 100.0,
                sponsorThreshold = 0.75,
                otherThreshold = 0.65,
            )
        )

        assertEquals(expected.length(), decoded.size)
        for (i in decoded.indices) {
            val expObj = expected.getJSONObject(i)
            assertEquals(expObj.getString("category"), decoded[i].category.id)
            assertEquals(expObj.getDouble("start"), decoded[i].start, 0.01)
            assertEquals(expObj.getDouble("end"), decoded[i].end, 0.01)
            assertEquals(expObj.getDouble("confidence"), decoded[i].confidence, 0.001)
        }
    }

    @Test
    fun buildsOverlappingSubChunksAndDownsamples4HzTo1Hz() {
        val plan = SponsorDecoder.buildOverlappingSubChunkPlan(
            totalSamples = (63.2 * 16000).toInt(),
            sampleRate = 16000,
            decodeStartSec = 0.0,
            keepStartSec = 0.0,
            keepEndSec = 63.2,
        )
        assertEquals(2, plan.size)
        assertEquals(0.0, plan[0].keepStartSec, 1e-6)
        assertEquals(30.0, plan[0].keepEndSec, 1e-6)
        assertEquals(28.0, plan[1].padStartSec, 1e-3)
        assertEquals(30.0, plan[1].keepStartSec, 1e-6)
        assertEquals(63.2, plan[1].keepEndSec, 1e-3)

        val feats4Hz = floatArrayOf(1f, 2f, 3f, 4f, 5f, 6f, 7f, 8f, 10f, 20f, 30f, 40f)
        val pooled = SponsorDecoder.downsample4HzTo1Hz(feats4Hz, 6, 2)
        assertEquals(2, pooled.numSeconds)
        assertArrayEquals(floatArrayOf(4f, 5f, 20f, 30f), pooled.feats1Hz, 1e-6f)

        val acc = FloatArray(4 * 2)
        val cnt = FloatArray(4)
        val enc = FloatArray(50 * 2) { 3.0f }
        SponsorDecoder.accumulateEncoderOutputToGrid(enc, 50, 2, 10.0, 10.0, 11.0, acc, cnt, 4, 0.25, 40)
        assertArrayEquals(floatArrayOf(4f, 4f, 4f, 5f), cnt, 1e-6f)
    }

    @Test
    fun rescuesSustainedSponsorPlateauWithRelativeDualGate() {
        val tLen = 320 // 80s at 4Hz
        val fp = FloatArray(tLen * 5)
        // 24s sustained plateau [20s..44s) at 0.83 (< hiTh=0.85, >= 0.85*0.96=0.816)
        for (t in 80 until 176) fp[t * 5 + 0] = 0.83f
        // Shoulders within rescued-only hysteresis expansion
        for (t in 76 until 80) fp[t * 5 + 0] = 0.60f
        for (t in 176 until 180) fp[t * 5 + 0] = 0.50f

        // Rescued when videoProb >= 0.96
        val rescued = SponsorDecoder.decodeSegmentsFromProbs(
            SponsorDecoder.DecodeSegmentsOptions(
                frameProbs = fp,
                numSteps = tLen,
                videoProbs = floatArrayOf(0.98f, 0f, 0f, 0f, 0f),
                stepSec = 0.25,
                totalDuration = 80.0,
                sponsorThreshold = 0.85,
                otherThreshold = 0.65,
            )
        )
        assertEquals(1, rescued.size)
        assertEquals(SegmentCategory.SPONSOR, rescued[0].category)
        assertEquals(19.0, rescued[0].start, 0.26)
        assertEquals(45.0, rescued[0].end, 0.26)

        // Not rescued when videoProb < 0.96
        val blocked = SponsorDecoder.decodeSegmentsFromProbs(
            SponsorDecoder.DecodeSegmentsOptions(
                frameProbs = fp,
                numSteps = tLen,
                videoProbs = floatArrayOf(0.92f, 0f, 0f, 0f, 0f),
                stepSec = 0.25,
                totalDuration = 80.0,
                sponsorThreshold = 0.85,
                otherThreshold = 0.65,
            )
        )
        assertEquals(0, blocked.size)

        // Dip below effPlatFrame (0.85 * 0.82 = 0.697) splits plateau so no 20s window qualifies
        val fpDipped = fp.copyOf()
        for (t in 126 until 130) fpDipped[t * 5 + 0] = 0.40f
        val dipped = SponsorDecoder.decodeSegmentsFromProbs(
            SponsorDecoder.DecodeSegmentsOptions(
                frameProbs = fpDipped,
                numSteps = tLen,
                videoProbs = floatArrayOf(0.98f, 0f, 0f, 0f, 0f),
                stepSec = 0.25,
                totalDuration = 80.0,
                sponsorThreshold = 0.85,
                otherThreshold = 0.65,
            )
        )
        assertEquals(0, dipped.size)
    }

    @Test
    fun enforcesShortSegmentStrictnessGuardForSponsor() {
        val tLen = 240 // 60s at 4Hz
        val fp = FloatArray(tLen * 5)
        // 10s spike [20s..30s) at 0.92 (< 15s)
        for (t in 80 until 120) fp[t * 5 + 0] = 0.92f

        // Rejected when videoProb = 0.92 < 0.97
        val rejected = SponsorDecoder.decodeSegmentsFromProbs(
            SponsorDecoder.DecodeSegmentsOptions(
                frameProbs = fp,
                numSteps = tLen,
                videoProbs = floatArrayOf(0.92f, 0f, 0f, 0f, 0f),
                stepSec = 0.25,
                totalDuration = 60.0,
                sponsorThreshold = 0.85,
                otherThreshold = 0.65,
            )
        )
        assertEquals(0, rejected.size)

        // Accepted when videoProb = 0.98 >= 0.97
        val accepted = SponsorDecoder.decodeSegmentsFromProbs(
            SponsorDecoder.DecodeSegmentsOptions(
                frameProbs = fp,
                numSteps = tLen,
                videoProbs = floatArrayOf(0.98f, 0f, 0f, 0f, 0f),
                stepSec = 0.25,
                totalDuration = 60.0,
                sponsorThreshold = 0.85,
                otherThreshold = 0.65,
            )
        )
        assertEquals(1, accepted.size)
        assertEquals(20.0, accepted[0].start, 0.26)
        assertEquals(30.0, accepted[0].end, 0.26)
    }
}
