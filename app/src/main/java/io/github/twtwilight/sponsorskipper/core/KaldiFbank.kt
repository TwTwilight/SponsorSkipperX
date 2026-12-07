package io.github.twtwilight.sponsorskipper.core

import org.json.JSONArray
import org.json.JSONObject
import kotlin.math.PI
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.ln
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * 1:1 Kotlin port of `extension/src/core/fbank.ts` (FunASR `WavFrontend` for SenseVoice-Small
 * + 8-dim acoustic boundary cues matching `training/src/extract_features.py`).
 *
 * Pure JVM/Kotlin with zero Android dependencies for deterministic unit testing.
 */
object KaldiFbank {

    const val SAMPLE_RATE = 16000
    const val NUM_MELS = 80
    const val FRAME_LENGTH_SAMPLES = 400 // 25 ms @ 16 kHz
    const val FRAME_SHIFT_SAMPLES = 160 // 10 ms @ 16 kHz
    const val FFT_SIZE = 512 // next power of 2 >= 400
    const val LFR_M = 7
    const val LFR_N = 6
    const val LFR_FEAT_DIM = NUM_MELS * LFR_M // 560
    const val ACOUSTIC_FEAT_DIM = 8

    private const val FBANK_SHIFT_SEC = 0.01
    private const val FBANK_CENTER_OFFSET_SEC = 0.0125 // 25ms frame center
    private const val UPSCALE_FACTOR = 32768.0 // FunASR upsacle_samples=True
    private const val PREEMPH_COEFF = 0.97
    private const val LOW_FREQ_HZ = 20.0
    private const val HIGH_FREQ_HZ = 8000.0
    const val FLOAT32_EPSILON = 1.1920928955078125e-7 // torch.finfo(torch.float32).eps

    data class CmvnStats(
        val means: FloatArray,
        val vars: FloatArray,
    )

    data class FbankResult(
        val data: FloatArray,
        val numFrames: Int,
        val numMels: Int,
    )

    data class LfrResult(
        val data: FloatArray,
        val numFrames: Int,
        val featDim: Int,
    )

    data class SenseVoiceFrontendResult(
        val feats: FloatArray,
        val numFrames: Int,
        val featDim: Int,
    )

    data class SenseVoiceFrontendWithFbankResult(
        val feats: FloatArray,
        val numFrames: Int,
        val featDim: Int,
        val fbankData: FloatArray,
        val numFbankFrames: Int,
    )

    private class SparseMelFilter(
        val startBin: Int,
        val endBin: Int,
        val weights: DoubleArray,
    )

    private class DspTables(
        val hammingWindow: DoubleArray,
        val bitReverse: IntArray,
        val stageCos: Array<DoubleArray>,
        val stageSin: Array<DoubleArray>,
        val melFilters: Array<SparseMelFilter>,
    )

    private fun melScale(freqHz: Double): Double = 1127.0 * ln(1.0 + freqHz / 700.0)

    private val tables: DspTables by lazy {
        // 1. Symmetric Hamming window (torch.hamming_window(400, periodic=False, alpha=0.54, beta=0.46))
        val hammingWindow = DoubleArray(FRAME_LENGTH_SAMPLES)
        val denom = (FRAME_LENGTH_SAMPLES - 1).toDouble()
        for (n in 0 until FRAME_LENGTH_SAMPLES) {
            hammingWindow[n] = 0.54 - 0.46 * cos((2.0 * PI * n) / denom)
        }

        // 2. Radix-2 DIT FFT tables for N = 512 (log2(512) = 9)
        val n = FFT_SIZE
        val bits = 9
        val bitReverse = IntArray(n)
        for (i in 0 until n) {
            var x = i
            var rev = 0
            for (b in 0 until bits) {
                rev = (rev shl 1) or (x and 1)
                x = x ushr 1
            }
            bitReverse[i] = rev
        }

        val stageCosList = ArrayList<DoubleArray>(bits)
        val stageSinList = ArrayList<DoubleArray>(bits)
        var len = 2
        while (len <= n) {
            val half = len ushr 1
            val cosArr = DoubleArray(half)
            val sinArr = DoubleArray(half)
            val angleStep = (-2.0 * PI) / len
            for (k in 0 until half) {
                val angle = angleStep * k
                cosArr[k] = cos(angle)
                sinArr[k] = sin(angle)
            }
            stageCosList.add(cosArr)
            stageSinList.add(sinArr)
            len = len shl 1
        }

        // 3. Kaldi triangular Mel filterbank (bins 0..255; Nyquist bin 256 has weight 0)
        val numFftBins = FFT_SIZE ushr 1 // 256
        val fftBinWidth = SAMPLE_RATE.toDouble() / FFT_SIZE.toDouble() // 31.25 Hz
        val melLow = melScale(LOW_FREQ_HZ)
        val melHigh = melScale(HIGH_FREQ_HZ)
        val melDelta = (melHigh - melLow) / (NUM_MELS + 1)

        val fftMel = DoubleArray(numFftBins) { k -> melScale(k * fftBinWidth) }

        val melFilters = Array(NUM_MELS) { b ->
            val leftMel = melLow + b * melDelta
            val centerMel = melLow + (b + 1) * melDelta
            val rightMel = melLow + (b + 2) * melDelta
            val upDenom = centerMel - leftMel
            val downDenom = rightMel - centerMel

            var startBin = numFftBins
            var endBin = 0
            val dense = DoubleArray(numFftBins)
            for (k in 0 until numFftBins) {
                val m = fftMel[k]
                val upSlope = (m - leftMel) / upDenom
                val downSlope = (rightMel - m) / downDenom
                val w = max(0.0, min(upSlope, downSlope))
                if (w > 0.0) {
                    dense[k] = w
                    if (k < startBin) startBin = k
                    if (k + 1 > endBin) endBin = k + 1
                }
            }
            if (startBin >= endBin) {
                SparseMelFilter(0, 0, DoubleArray(0))
            } else {
                SparseMelFilter(startBin, endBin, dense.copyOfRange(startBin, endBin))
            }
        }

        DspTables(
            hammingWindow = hammingWindow,
            bitReverse = bitReverse,
            stageCos = stageCosList.toTypedArray(),
            stageSin = stageSinList.toTypedArray(),
            melFilters = melFilters,
        )
    }

    /**
     * Parse `sensevoice_cmvn.json` (`{ cmvn: [means[560], vars[560]] }` or `{ means: [...], vars: [...] }`).
     */
    fun parseCmvnJson(jsonText: String): CmvnStats {
        val obj = JSONObject(jsonText)
        val rawMeans: JSONArray
        val rawVars: JSONArray

        if (obj.has("cmvn")) {
            val cmvnArr = obj.getJSONArray("cmvn")
            require(cmvnArr.length() >= 2) { "Invalid CMVN JSON: cmvn array length < 2" }
            rawMeans = cmvnArr.getJSONArray(0)
            rawVars = cmvnArr.getJSONArray(1)
        } else if (obj.has("means") && obj.has("vars")) {
            rawMeans = obj.getJSONArray("means")
            rawVars = obj.getJSONArray("vars")
        } else {
            throw IllegalArgumentException(
                "Invalid CMVN JSON: expected `cmvn: [means, vars]` or `{ means, vars }`"
            )
        }

        val dim = rawMeans.length()
        require(dim > 0 && dim == rawVars.length()) {
            "Invalid CMVN JSON: mismatched lengths (means=$dim, vars=${rawVars.length()})"
        }

        val means = FloatArray(dim)
        val vars = FloatArray(dim)
        for (i in 0 until dim) {
            val m = rawMeans.getDouble(i)
            val v = rawVars.getDouble(i)
            require(m.isFinite() && v.isFinite()) {
                "Invalid CMVN JSON: non-finite value at index $i"
            }
            means[i] = m.toFloat()
            vars[i] = v.toFloat()
        }
        return CmvnStats(means = means, vars = vars)
    }

    private fun fft512InPlace(re: DoubleArray, im: DoubleArray, t: DspTables) {
        val n = FFT_SIZE
        val bitRev = t.bitReverse
        for (i in 0 until n) {
            val j = bitRev[i]
            if (i < j) {
                val tmpRe = re[i]
                re[i] = re[j]
                re[j] = tmpRe
                val tmpIm = im[i]
                im[i] = im[j]
                im[j] = tmpIm
            }
        }

        var stageIdx = 0
        var len = 2
        while (len <= n) {
            val half = len ushr 1
            val cosArr = t.stageCos[stageIdx]
            val sinArr = t.stageSin[stageIdx]
            stageIdx++

            var i = 0
            while (i < n) {
                for (j in 0 until half) {
                    val idxA = i + j
                    val idxB = idxA + half
                    val wRe = cosArr[j]
                    val wIm = sinArr[j]
                    val bRe = re[idxB]
                    val bIm = im[idxB]

                    val tRe = wRe * bRe - wIm * bIm
                    val tIm = wRe * bIm + wIm * bRe

                    val aRe = re[idxA]
                    val aIm = im[idxA]
                    re[idxA] = aRe + tRe
                    im[idxA] = aIm + tIm
                    re[idxB] = aRe - tRe
                    im[idxB] = aIm - tIm
                }
                i += len
            }
            len = len shl 1
        }
    }

    /**
     * Compute 80-bin Kaldi log Mel filterbank features matching FunASR `WavFrontend`.
     */
    fun computeKaldiFbank(waveform: FloatArray): FbankResult {
        val numSamples = waveform.size
        if (numSamples < FRAME_LENGTH_SAMPLES) {
            return FbankResult(FloatArray(0), 0, NUM_MELS)
        }

        val t = tables
        val numFrames = 1 + (numSamples - FRAME_LENGTH_SAMPLES) / FRAME_SHIFT_SAMPLES
        val out = FloatArray(numFrames * NUM_MELS)

        val frameBuf = DoubleArray(FRAME_LENGTH_SAMPLES)
        val fftRe = DoubleArray(FFT_SIZE)
        val fftIm = DoubleArray(FFT_SIZE)
        val powerSpec = DoubleArray(FFT_SIZE ushr 1)
        val hamming = t.hammingWindow
        val melFilters = t.melFilters

        for (f in 0 until numFrames) {
            val startSample = f * FRAME_SHIFT_SAMPLES

            // 1. Copy & upscale by 32768.0, accumulate mean for remove_dc_offset
            var sum = 0.0
            for (i in 0 until FRAME_LENGTH_SAMPLES) {
                val v = waveform[startSample + i].toDouble() * UPSCALE_FACTOR
                frameBuf[i] = v
                sum += v
            }
            val mean = sum / FRAME_LENGTH_SAMPLES

            // 2. Subtract DC offset
            for (i in 0 until FRAME_LENGTH_SAMPLES) {
                frameBuf[i] -= mean
            }

            // 3. Pre-emphasis (reverse order)
            for (i in FRAME_LENGTH_SAMPLES - 1 downTo 1) {
                frameBuf[i] -= PREEMPH_COEFF * frameBuf[i - 1]
            }
            frameBuf[0] -= PREEMPH_COEFF * frameBuf[0]

            // 4. Hamming window & zero-pad to 512
            for (i in 0 until FRAME_LENGTH_SAMPLES) {
                fftRe[i] = frameBuf[i] * hamming[i]
            }
            fftRe.fill(0.0, FRAME_LENGTH_SAMPLES, FFT_SIZE)
            fftIm.fill(0.0)

            // 5. 512-point FFT & power spectrum (bins 0..255)
            fft512InPlace(fftRe, fftIm, t)
            for (k in 0 until 256) {
                val re = fftRe[k]
                val im = fftIm[k]
                powerSpec[k] = re * re + im * im
            }

            // 6. Sparse triangular Mel filterbank + log floor
            val rowOffset = f * NUM_MELS
            for (b in 0 until NUM_MELS) {
                val filter = melFilters[b]
                val weights = filter.weights
                val startBin = filter.startBin
                var energy = 0.0
                for (j in weights.indices) {
                    energy += powerSpec[startBin + j] * weights[j]
                }
                val floored = if (energy > FLOAT32_EPSILON) energy else FLOAT32_EPSILON
                out[rowOffset + b] = ln(floored).toFloat()
            }
        }

        return FbankResult(out, numFrames, NUM_MELS)
    }

    /**
     * Apply FunASR Low Frame Rate (LFR) stacking (`lfrM=7, lfrN=6`).
     */
    fun applyLfr(
        fbank: FloatArray,
        numFrames: Int,
        numMels: Int = NUM_MELS,
        lfrM: Int = LFR_M,
        lfrN: Int = LFR_N,
    ): LfrResult {
        val featDim = numMels * lfrM
        if (numFrames <= 0 || fbank.isEmpty()) {
            return LfrResult(FloatArray(0), 0, featDim)
        }

        val outFrames = (numFrames + lfrN - 1) / lfrN
        val leftPad = (lfrM - 1) / 2
        val out = FloatArray(outFrames * featDim)

        for (t in 0 until outFrames) {
            val baseSrc = t * lfrN - leftPad
            val dstFrameOffset = t * featDim
            for (m in 0 until lfrM) {
                var srcIdx = baseSrc + m
                if (srcIdx < 0) srcIdx = 0
                else if (srcIdx >= numFrames) srcIdx = numFrames - 1

                val srcOffset = srcIdx * numMels
                val dstOffset = dstFrameOffset + m * numMels
                System.arraycopy(fbank, srcOffset, out, dstOffset, numMels)
            }
        }
        return LfrResult(out, outFrames, featDim)
    }

    /**
     * Apply FunASR CMVN normalization: `out[t, d] = (lfr[t, d] + means[d]) * vars[d]`.
     */
    fun applyCmvn(
        lfr: FloatArray,
        numFrames: Int,
        featDim: Int,
        cmvn: CmvnStats,
    ): FloatArray {
        if (numFrames <= 0 || featDim <= 0) return FloatArray(0)
        require(cmvn.means.size >= featDim && cmvn.vars.size >= featDim) {
            "CMVN dimension (${cmvn.means.size}) < featDim ($featDim)"
        }

        val out = FloatArray(numFrames * featDim)
        val means = cmvn.means
        val vars = cmvn.vars
        for (t in 0 until numFrames) {
            val rowOffset = t * featDim
            for (d in 0 until featDim) {
                out[rowOffset + d] = (lfr[rowOffset + d] + means[d]) * vars[d]
            }
        }
        return out
    }

    fun extractSenseVoiceFrontendWithFbank(
        waveform16k: FloatArray,
        cmvn: CmvnStats,
    ): SenseVoiceFrontendWithFbankResult {
        val fbank = computeKaldiFbank(waveform16k)
        if (fbank.numFrames == 0) {
            return SenseVoiceFrontendWithFbankResult(
                feats = FloatArray(0),
                numFrames = 0,
                featDim = LFR_FEAT_DIM,
                fbankData = FloatArray(0),
                numFbankFrames = 0,
            )
        }
        val lfr = applyLfr(fbank.data, fbank.numFrames, fbank.numMels, LFR_M, LFR_N)
        val feats = applyCmvn(lfr.data, lfr.numFrames, lfr.featDim, cmvn)
        return SenseVoiceFrontendWithFbankResult(
            feats = feats,
            numFrames = lfr.numFrames,
            featDim = lfr.featDim,
            fbankData = fbank.data,
            numFbankFrames = fbank.numFrames,
        )
    }

    fun extractSenseVoiceFrontend(
        waveform16k: FloatArray,
        cmvn: CmvnStats,
    ): SenseVoiceFrontendResult {
        val res = extractSenseVoiceFrontendWithFbank(waveform16k, cmvn)
        return SenseVoiceFrontendResult(res.feats, res.numFrames, res.featDim)
    }

    private fun clipRange(v: Double, lo: Double, hi: Double): Double = when {
        v < lo -> lo
        v > hi -> hi
        else -> v
    }

    /**
     * 1:1 port of `computeAcousticBoundaryFeaturesSlice` in `extension/src/core/fbank.ts`.
     * Computes 8 strictly local acoustic boundary cues per `stepSec` bin (0.25s = 4.0 Hz).
     */
    fun computeAcousticBoundaryFeaturesSlice(
        wavChunk: FloatArray,
        fbankChunk: FloatArray,
        numFbankFrames: Int,
        chunkStartSec: Double,
        keepStartSec: Double,
        keepEndSec: Double,
        outAcoustic: FloatArray,
        outCounts: FloatArray,
        totalBins: Int,
        stepSec: Double = 0.25,
        binOffset: Int = 0,
    ) {
        if (totalBins <= 0 || wavChunk.isEmpty()) return

        val bStart = max(binOffset, floor(keepStartSec / stepSec).toInt())
        val bEnd = min(binOffset + totalBins, ceil(keepEndSec / stepSec).toInt())
        val nSamples = wavChunk.size
        val subRms = DoubleArray(10)
        val subLog = DoubleArray(10)
        val melMean = DoubleArray(NUM_MELS)

        for (b in bStart until bEnd) {
            val localIdx = b - binOffset
            if (localIdx < 0 || localIdx >= totalBins) continue
            val binT0 = b * stepSec
            val binT1 = (b + 1) * stepSec
            val binMid = 0.5 * (binT0 + binT1)
            if (binMid < keepStartSec - 1e-6 || binMid >= keepEndSec + 1e-6) continue

            val s0 = max(0, ((binT0 - chunkStartSec) * SAMPLE_RATE).roundToInt())
            val s1 = min(nSamples, ((binT1 - chunkStartSec) * SAMPLE_RATE).roundToInt())
            val winLen = s1 - s0
            if (winLen <= 0) continue

            // 1. RMS energy & ZCR
            var sumSqAll = 0.0
            var zcCount = 0
            var prevNonNeg = wavChunk[s0] >= 0.0f
            for (i in s0 until s1) {
                val sample = wavChunk[i].toDouble()
                sumSqAll += sample * sample
                if (i > s0) {
                    val curNonNeg = sample >= 0.0
                    if (curNonNeg != prevNonNeg) zcCount++
                    prevNonNeg = curNonNeg
                }
            }
            val rmsAll = sqrt(sumSqAll / winLen)
            val ch0 = clipRange((log10(rmsAll + 1e-5) + 2.5) / 2.0, -2.0, 2.0)

            // 2. 10 sub-frames for silence fraction & syllabic log-RMS std
            val subN = 10
            val subLen = max(1, winLen / subN)
            var actualSubs = 0
            var silentSubs = 0
            var sumSubLog = 0.0
            for (k in 0 until subN) {
                val a = k * subLen
                if (a >= winLen) break
                val bIdx = if (k == subN - 1) winLen else min(winLen, a + subLen)
                var sSq = 0.0
                for (i in (s0 + a) until (s0 + bIdx)) {
                    val v = wavChunk[i].toDouble()
                    sSq += v * v
                }
                val r = sqrt(sSq / max(1, bIdx - a))
                val lr = log10(r + 1e-5)
                subRms[actualSubs] = r
                subLog[actualSubs] = lr
                if (r < 0.008) silentSubs++
                sumSubLog += lr
                actualSubs++
            }
            val ch1 = if (actualSubs > 0) silentSubs.toDouble() / actualSubs else 1.0
            var ch2 = 0.0
            if (actualSubs > 1) {
                val meanLog = sumSubLog / actualSubs
                var varLog = 0.0
                for (k in 0 until actualSubs) {
                    val d = subLog[k] - meanLog
                    varLog += d * d
                }
                ch2 = clipRange(sqrt(varLog / actualSubs), 0.0, 2.0)
            }
            val zcr = if (winLen >= 2) zcCount.toDouble() / (winLen - 1) else 0.0
            val ch3 = clipRange(zcr * 4.0, 0.0, 2.0)

            // 3. Raw 80-mel Kaldi Fbank cues inside [binT0, binT1)
            var ch4 = 0.0
            var ch5 = 0.0
            var ch6 = 0.0
            var ch7 = 0.0
            if (numFbankFrames > 0) {
                val relT0 = binT0 - chunkStartSec
                val relT1 = binT1 - chunkStartSec
                val f0 = max(
                    0,
                    ceil((relT0 - FBANK_CENTER_OFFSET_SEC - 1e-9) / FBANK_SHIFT_SEC).toInt()
                )
                val f1 = min(
                    numFbankFrames,
                    ceil((relT1 - FBANK_CENTER_OFFSET_SEC - 1e-9) / FBANK_SHIFT_SEC).toInt()
                )
                val nf = f1 - f0
                if (nf > 0) {
                    melMean.fill(0.0)
                    for (f in f0 until f1) {
                        val off = f * NUM_MELS
                        for (m in 0 until NUM_MELS) {
                            melMean[m] += fbankChunk[off + m].toDouble()
                        }
                    }
                    val invNf = 1.0 / nf
                    var overall = 0.0
                    var lowSum = 0.0
                    var highSum = 0.0
                    for (m in 0 until NUM_MELS) {
                        val v = melMean[m] * invNf
                        melMean[m] = v
                        overall += v
                        if (m < 20) lowSum += v
                        if (m >= 55) highSum += v
                    }
                    overall /= NUM_MELS
                    ch4 = clipRange((lowSum / 20.0 - overall) / 10.0, -2.0, 2.0)
                    ch5 = clipRange((highSum / 25.0 - overall) / 10.0, -2.0, 2.0)

                    if (nf >= 2) {
                        var fluxSum = 0.0
                        for (f in (f0 + 1) until f1) {
                            val curOff = f * NUM_MELS
                            val prevOff = (f - 1) * NUM_MELS
                            var dSq = 0.0
                            for (m in 0 until NUM_MELS) {
                                val d = fbankChunk[curOff + m].toDouble() - fbankChunk[prevOff + m].toDouble()
                                dSq += d * d
                            }
                            fluxSum += sqrt(dSq)
                        }
                        ch6 = clipRange(fluxSum / (nf - 1) / 30.0, 0.0, 2.5)
                    }

                    var melVar = 0.0
                    for (m in 0 until NUM_MELS) {
                        val d = melMean[m] - overall
                        melVar += d * d
                    }
                    ch7 = clipRange(sqrt(melVar / NUM_MELS) / 5.0, 0.0, 2.5)
                }
            }

            val dst = localIdx * ACOUSTIC_FEAT_DIM
            outAcoustic[dst] = ch0.toFloat()
            outAcoustic[dst + 1] = ch1.toFloat()
            outAcoustic[dst + 2] = ch2.toFloat()
            outAcoustic[dst + 3] = ch3.toFloat()
            outAcoustic[dst + 4] = ch4.toFloat()
            outAcoustic[dst + 5] = ch5.toFloat()
            outAcoustic[dst + 6] = ch6.toFloat()
            outAcoustic[dst + 7] = ch7.toFloat()
            outCounts[localIdx] = 1.0f
        }
    }
}
