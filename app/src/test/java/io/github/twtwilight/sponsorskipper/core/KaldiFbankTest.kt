package io.github.twtwilight.sponsorskipper.core

import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs
import kotlin.math.ln

class KaldiFbankTest {

    private fun readFixture(name: String): JSONObject {
        val stream = javaClass.classLoader!!.getResourceAsStream("fixtures/$name")
        assertNotNull("Missing fixture $name", stream)
        return JSONObject(stream!!.bufferedReader(Charsets.UTF_8).use { it.readText() })
    }

    @Test
    fun parsesBothCmvnJsonFormats() {
        val a = KaldiFbank.parseCmvnJson("""{"cmvn":[[-1,-2],[0.5,0.25]]}""")
        assertArrayEquals(floatArrayOf(-1f, -2f), a.means, 1e-6f)
        assertArrayEquals(floatArrayOf(0.5f, 0.25f), a.vars, 1e-6f)

        val b = KaldiFbank.parseCmvnJson("""{"means":[1,2,3],"vars":[4,5,6]}""")
        assertArrayEquals(floatArrayOf(1f, 2f, 3f), b.means, 1e-6f)
        assertArrayEquals(floatArrayOf(4f, 5f, 6f), b.vars, 1e-6f)

        assertTrue(runCatching { KaldiFbank.parseCmvnJson("""{"means":[1],"vars":[1,2]}""") }.isFailure)
    }

    @Test
    fun handlesEmptyShortAndSilentWaveformsCleanly() {
        val empty = KaldiFbank.computeKaldiFbank(FloatArray(0))
        assertEquals(0, empty.numFrames)
        assertEquals(KaldiFbank.NUM_MELS, empty.numMels)
        assertEquals(0, empty.data.size)

        val tooShort = KaldiFbank.computeKaldiFbank(FloatArray(KaldiFbank.FRAME_LENGTH_SAMPLES - 1))
        assertEquals(0, tooShort.numFrames)

        val exactOne = KaldiFbank.computeKaldiFbank(FloatArray(KaldiFbank.FRAME_LENGTH_SAMPLES))
        assertEquals(1, exactOne.numFrames)
        assertEquals(KaldiFbank.NUM_MELS, exactOne.data.size)
        val expectedFloor = ln(KaldiFbank.FLOAT32_EPSILON).toFloat()
        for (v in exactOne.data) {
            assertTrue(v.isFinite())
            assertEquals(expectedFloor, v, 1e-3f)
        }

        val twoFrames = KaldiFbank.computeKaldiFbank(FloatArray(400 + 160))
        assertEquals(2, twoFrames.numFrames)
    }

    @Test
    fun appliesLfrStackingWithExactPadding() {
        val emptyLfr = KaldiFbank.applyLfr(FloatArray(0), 0)
        assertEquals(0, emptyLfr.numFrames)
        assertEquals(KaldiFbank.LFR_FEAT_DIM, emptyLfr.featDim)

        val numFrames = 7
        val numMels = 2
        val fbank = FloatArray(numFrames * numMels)
        for (t in 0 until numFrames) {
            fbank[t * 2] = t.toFloat()
            fbank[t * 2 + 1] = t + 0.5f
        }
        val lfr = KaldiFbank.applyLfr(fbank, numFrames, numMels, 7, 6)
        assertEquals(2, lfr.numFrames)
        assertEquals(14, lfr.featDim)
        assertArrayEquals(
            floatArrayOf(0f, 0.5f, 0f, 0.5f, 0f, 0.5f, 0f, 0.5f, 1f, 1.5f, 2f, 2.5f, 3f, 3.5f),
            lfr.data.copyOfRange(0, 14),
            1e-6f
        )
        assertArrayEquals(
            floatArrayOf(3f, 3.5f, 4f, 4.5f, 5f, 5.5f, 6f, 6.5f, 6f, 6.5f, 6f, 6.5f, 6f, 6.5f),
            lfr.data.copyOfRange(14, 28),
            1e-6f
        )
    }

    @Test
    fun appliesCmvnWithoutMutatingInput() {
        val input = floatArrayOf(10f, 20f, 30f, 40f)
        val snapshot = input.copyOf()
        val cmvn = KaldiFbank.CmvnStats(floatArrayOf(-2f, -5f), floatArrayOf(0.5f, 2.0f))
        val out = KaldiFbank.applyCmvn(input, 2, 2, cmvn)
        assertArrayEquals(floatArrayOf(4f, 30f, 14f, 70f), out, 1e-6f)
        assertArrayEquals(snapshot, input, 1e-6f)
    }

    @Test
    fun matchesFunAsrWavFrontendOnFbankParityFixture() {
        val fixture = readFixture("fbank_parity.json")
        val wavArr = fixture.getJSONArray("waveform")
        val waveform = FloatArray(wavArr.length()) { wavArr.getDouble(it).toFloat() }
        val cmvn = KaldiFbank.parseCmvnJson(JSONObject().put("cmvn", fixture.getJSONArray("cmvn")).toString())

        // 1. Raw 80-mel Kaldi Fbank parity
        val fbankRes = KaldiFbank.computeKaldiFbank(waveform)
        val fbankShape = fixture.getJSONArray("fbank_shape")
        assertEquals(fbankShape.getInt(0), fbankRes.numFrames)
        assertEquals(fbankShape.getInt(1), fbankRes.numMels)

        val expectedFbank = fixture.getJSONArray("fbank")
        var maxFbankDiff = 0.0
        for (t in 0 until fbankRes.numFrames) {
            val row = expectedFbank.getJSONArray(t)
            for (m in 0 until fbankRes.numMels) {
                val diff = abs(fbankRes.data[t * fbankRes.numMels + m].toDouble() - row.getDouble(m))
                if (diff > maxFbankDiff) maxFbankDiff = diff
            }
        }
        assertTrue("maxFbankDiff=$maxFbankDiff >= 1e-3", maxFbankDiff < 1e-3)

        // 2. Full Fbank + LFR(7,6) + CMVN parity
        val frontendRes = KaldiFbank.extractSenseVoiceFrontend(waveform, cmvn)
        val expShape = fixture.getJSONArray("expected_shape")
        assertEquals(expShape.getInt(0), frontendRes.numFrames)
        assertEquals(expShape.getInt(1), frontendRes.featDim)

        val expectedFeats = fixture.getJSONArray("expected")
        var maxFrontendDiff = 0.0
        for (t in 0 until frontendRes.numFrames) {
            val row = expectedFeats.getJSONArray(t)
            for (d in 0 until frontendRes.featDim) {
                val diff = abs(frontendRes.feats[t * frontendRes.featDim + d].toDouble() - row.getDouble(d))
                if (diff > maxFrontendDiff) maxFrontendDiff = diff
            }
        }
        assertTrue("maxFrontendDiff=$maxFrontendDiff >= 1e-3", maxFrontendDiff < 1e-3)
    }

    @Test
    fun matchesPython4HzAcousticBoundaryFeaturesOnV2ParityFixture() {
        val fixture = readFixture("v2_parity.json")
        val wavArr = fixture.getJSONArray("waveform")
        val wav = FloatArray(wavArr.length()) { wavArr.getDouble(it).toFloat() }
        val expectedAc = fixture.getJSONArray("acoustic_4hz")

        val fb = KaldiFbank.computeKaldiFbank(wav)
        val totalBins = expectedAc.length()
        val outAc = FloatArray(totalBins * KaldiFbank.ACOUSTIC_FEAT_DIM)
        val outCnt = FloatArray(totalBins)

        KaldiFbank.computeAcousticBoundaryFeaturesSlice(
            wavChunk = wav,
            fbankChunk = fb.data,
            numFbankFrames = fb.numFrames,
            chunkStartSec = 0.0,
            keepStartSec = 0.0,
            keepEndSec = 1.0,
            outAcoustic = outAc,
            outCounts = outCnt,
            totalBins = totalBins,
            stepSec = 0.25,
            binOffset = 0,
        )

        var maxDiff = 0.0
        for (b in 0 until totalBins) {
            assertEquals(1.0f, outCnt[b], 1e-6f)
            val row = expectedAc.getJSONArray(b)
            for (d in 0 until KaldiFbank.ACOUSTIC_FEAT_DIM) {
                val diff = abs(outAc[b * KaldiFbank.ACOUSTIC_FEAT_DIM + d].toDouble() - row.getDouble(d))
                if (diff > maxDiff) maxDiff = diff
            }
        }
        assertTrue("maxAcousticDiff=$maxDiff >= 1e-4", maxDiff < 1e-4)
    }
}
