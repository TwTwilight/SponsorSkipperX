package io.github.twtwilight.sponsorskipper.core

import io.github.twtwilight.sponsorskipper.model.SegmentCategory
import io.github.twtwilight.sponsorskipper.model.SponsorSegment
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.round
import kotlin.math.roundToInt
import kotlin.math.roundToLong

/**
 * 1:1 Kotlin port of `extension/src/core/sponsor-decoder.ts`
 * (SenseVoice 4.0 Hz / 1.0 Hz feature pooling + SponsorNet V1/V2 position features & segment decoder).
 */
object SponsorDecoder {

    const val SENSEVOICE_CHUNK_SEC = 30.0
    const val SENSEVOICE_OVERLAP_SEC = 2.0
    const val SENSEVOICE_MIN_TAIL_SEC = 6.0
    const val SENSEVOICE_LFR_FRAME_SEC = 0.06 // 10ms frame_shift * lfr_n=6
    const val SENSEVOICE_HIDDEN_DIM = 512
    const val POS_FEAT_DIM = 3 // [rel_pos, from_start_600s, from_end_600s]
    const val SPONSOR_V2_HZ = 4
    const val SPONSOR_V2_STEP_SEC = 0.25

    // Dual-Gate moving-average plateau rescue + short-segment strictness guard (sponsor @ high-res)
    const val SPONSOR_PLAT_VIDEO_GATE = 0.96
    const val SPONSOR_PLAT_FRAME_RATIO = 0.82
    const val SPONSOR_PLAT_MEAN_RATIO = 0.96
    const val SPONSOR_PLAT_MIN_DUR_SEC = 20.0
    const val SPONSOR_SHORT_STRICT_MAX_DUR_SEC = 15.0
    const val SPONSOR_SHORT_STRICT_VIDEO_GATE = 0.97

    data class Pooled1HzResult(
        val feats1Hz: FloatArray,
        val numSeconds: Int,
    )

    data class ChunkEncoderOutput(
        val encoderOut: FloatArray,
        val numLfrFrames: Int,
    )

    data class AudioSubChunkPlan(
        val padStartSample: Int,
        val padEndSample: Int,
        val padStartSec: Double,
        val keepStartSec: Double,
        val keepEndSec: Double,
    )

    data class DecodeSegmentsOptions(
        val frameProbs: FloatArray,
        val numSteps: Int,
        val boundaryProbs: FloatArray? = null,
        val offsetPreds: FloatArray? = null,
        val videoProbs: FloatArray? = null,
        val offsetSec: Double = 0.0,
        val totalDuration: Double = 0.0,
        val stepSec: Double = 1.0,
        val sponsorThreshold: Double = 0.85,
        val otherThreshold: Double = 0.65,
        val thresholds: Map<SegmentCategory, Double>? = null,
        val minDurationSec: Map<SegmentCategory, Double>? = null,
        val gapMergeSec: Double = 2.5,
        val videoGate: Double = 0.25,
    )

    fun buildOverlappingSubChunkPlan(
        totalSamples: Int,
        sampleRate: Int,
        decodeStartSec: Double,
        keepStartSec: Double,
        keepEndSec: Double,
        chunkSec: Double = SENSEVOICE_CHUNK_SEC,
        overlapSec: Double = SENSEVOICE_OVERLAP_SEC,
        minTailSec: Double = SENSEVOICE_MIN_TAIL_SEC,
    ): List<AudioSubChunkPlan> {
        val batchDurSec = totalSamples.toDouble() / sampleRate.toDouble()
        if (totalSamples < 400 || batchDurSec <= 0.0) return emptyList()

        val decodeEndSec = decodeStartSec + batchDurSec
        val effKeepStart = max(decodeStartSec, keepStartSec)
        val effKeepEnd = min(decodeEndSec, keepEndSec)
        if (effKeepEnd <= effKeepStart + 1e-4) return emptyList()

        val coreEdges = ArrayList<Pair<Double, Double>>()
        var cur = effKeepStart
        while (cur < effKeepEnd - 1e-4) {
            var nxt = min(effKeepEnd, cur + chunkSec)
            val rem = effKeepEnd - nxt
            if (rem > 1e-4 && rem < minTailSec) {
                nxt = effKeepEnd
            }
            coreEdges.add(cur to nxt)
            cur = nxt
        }

        val plan = ArrayList<AudioSubChunkPlan>(coreEdges.size)
        for ((ks, ke) in coreEdges) {
            val padS = max(decodeStartSec, ks - overlapSec)
            val padE = min(decodeEndSec, ke + overlapSec)
            val s0 = max(0, ((padS - decodeStartSec) * sampleRate).roundToInt())
            val s1 = min(totalSamples, ((padE - decodeStartSec) * sampleRate).roundToInt())
            if (s1 - s0 < 400) continue
            plan.add(
                AudioSubChunkPlan(
                    padStartSample = s0,
                    padEndSample = s1,
                    padStartSec = decodeStartSec + s0.toDouble() / sampleRate.toDouble(),
                    keepStartSec = ks,
                    keepEndSec = ke,
                )
            )
        }
        return plan
    }

    fun accumulateEncoderOutputToGrid(
        encoderOut: FloatArray,
        numLfrFrames: Int,
        hiddenDim: Int,
        padStartSec: Double,
        keepStartSec: Double,
        keepEndSec: Double,
        outAccum: FloatArray,
        outCounts: FloatArray,
        totalBins: Int,
        stepSec: Double = SPONSOR_V2_STEP_SEC,
        binOffset: Int = 0,
    ) {
        if (numLfrFrames <= 0 || hiddenDim <= 0 || totalBins <= 0) return

        for (f in 0 until numLfrFrames) {
            val frameTime = padStartSec + (f + 0.5) * SENSEVOICE_LFR_FRAME_SEC
            if (frameTime < keepStartSec - 1e-6 || frameTime >= keepEndSec + 1e-6) continue

            val localIdx = floor(frameTime / stepSec).toInt() - binOffset
            if (localIdx < 0 || localIdx >= totalBins) continue

            val srcOffset = f * hiddenDim
            val dstOffset = localIdx * hiddenDim
            for (d in 0 until hiddenDim) {
                outAccum[dstOffset + d] += encoderOut[srcOffset + d]
            }
            outCounts[localIdx] += 1.0f
        }
    }

    fun downsample4HzTo1Hz(
        feats4Hz: FloatArray,
        numBins4Hz: Int,
        hiddenDim: Int = SENSEVOICE_HIDDEN_DIM,
    ): Pooled1HzResult {
        if (numBins4Hz <= 0 || hiddenDim <= 0) return Pooled1HzResult(FloatArray(0), 0)
        val numSeconds = (numBins4Hz + SPONSOR_V2_HZ - 1) / SPONSOR_V2_HZ
        val out = FloatArray(numSeconds * hiddenDim)

        for (s in 0 until numSeconds) {
            val b0 = s * SPONSOR_V2_HZ
            val b1 = min(numBins4Hz, b0 + SPONSOR_V2_HZ)
            val cnt = b1 - b0
            if (cnt <= 0) continue
            val inv = 1.0f / cnt.toFloat()
            val dstOff = s * hiddenDim
            for (b in b0 until b1) {
                val srcOff = b * hiddenDim
                for (d in 0 until hiddenDim) {
                    out[dstOff + d] += feats4Hz[srcOff + d]
                }
            }
            for (d in 0 until hiddenDim) {
                out[dstOff + d] *= inv
            }
        }
        return Pooled1HzResult(out, numSeconds)
    }

    fun poolEncoderOutputTo1Hz(
        encoderOut: FloatArray,
        numLfrFrames: Int,
        hiddenDim: Int,
        chunkDurationSec: Double,
    ): Pooled1HzResult {
        val numSeconds = ceil(chunkDurationSec).toInt()
        if (numSeconds <= 0 || numLfrFrames <= 0 || hiddenDim <= 0) {
            return Pooled1HzResult(FloatArray(0), 0)
        }
        val out = FloatArray(numSeconds * hiddenDim)
        val counts = FloatArray(numSeconds)

        accumulateEncoderOutputToGrid(
            encoderOut, numLfrFrames, hiddenDim,
            0.0, 0.0, numSeconds.toDouble(),
            out, counts, numSeconds, 1.0, 0
        )

        for (s in 0 until numSeconds) {
            val c = counts[s]
            if (c > 0f) {
                val inv = 1.0f / c
                val rowOffset = s * hiddenDim
                for (d in 0 until hiddenDim) out[rowOffset + d] *= inv
            }
        }
        for (s in 1 until numSeconds) {
            if (counts[s] == 0f && counts[s - 1] > 0f) {
                System.arraycopy(out, (s - 1) * hiddenDim, out, s * hiddenDim, hiddenDim)
                counts[s] = 1.0f
            }
        }
        return Pooled1HzResult(out, numSeconds)
    }

    fun poolChunkOutputsTo1Hz(
        chunks: List<ChunkEncoderOutput>,
        hiddenDim: Int,
        totalSec: Int,
        chunkSec: Double = SENSEVOICE_CHUNK_SEC,
    ): FloatArray {
        if (totalSec <= 0 || chunks.isEmpty() || hiddenDim <= 0) return FloatArray(0)
        val out = FloatArray(totalSec * hiddenDim)
        val counts = FloatArray(totalSec)

        for (cIdx in chunks.indices) {
            val c = chunks[cIdx]
            val chunkStartSec = cIdx * chunkSec
            accumulateEncoderOutputToGrid(
                c.encoderOut, c.numLfrFrames, hiddenDim,
                chunkStartSec, chunkStartSec, chunkStartSec + chunkSec,
                out, counts, totalSec, 1.0, 0
            )
        }
        for (s in 0 until totalSec) {
            val c = counts[s]
            if (c > 0f) {
                val inv = 1.0f / c
                val rowOffset = s * hiddenDim
                for (d in 0 until hiddenDim) out[rowOffset + d] *= inv
            }
        }
        for (s in 1 until totalSec) {
            if (counts[s] == 0f && counts[s - 1] > 0f) {
                System.arraycopy(out, (s - 1) * hiddenDim, out, s * hiddenDim, hiddenDim)
                counts[s] = 1.0f
            }
        }
        return out
    }

    fun forwardBackwardFillRows(
        data: FloatArray,
        counts: FloatArray,
        numRows: Int,
        rowDim: Int,
    ) {
        for (r in 1 until numRows) {
            if (counts[r] == 0f && counts[r - 1] > 0f) {
                System.arraycopy(data, (r - 1) * rowDim, data, r * rowDim, rowDim)
                counts[r] = 1.0f
            }
        }
        for (r in numRows - 2 downTo 0) {
            if (counts[r] == 0f && counts[r + 1] > 0f) {
                System.arraycopy(data, (r + 1) * rowDim, data, r * rowDim, rowDim)
                counts[r] = 1.0f
            }
        }
    }

    private fun clamp01(v: Double): Double = when {
        v <= 0.0 -> 0.0
        v >= 1.0 -> 1.0
        else -> v
    }

    private fun clampRange(v: Double, lo: Double, hi: Double): Double = when {
        v < lo -> lo
        v > hi -> hi
        else -> v
    }

    fun buildPositionFeatures(
        numSteps: Int,
        offsetSec: Double,
        totalDuration: Double,
        stepSec: Double = 1.0,
    ): FloatArray {
        if (numSteps <= 0) return FloatArray(0)
        val dur = max(totalDuration, max(offsetSec + numSteps * stepSec, 1.0))
        val out = FloatArray(numSteps * POS_FEAT_DIM)
        for (i in 0 until numSteps) {
            val t = offsetSec + (i + 0.5) * stepSec
            val base = i * POS_FEAT_DIM
            out[base] = clamp01(t / dur).toFloat()
            out[base + 1] = clamp01(t / 600.0).toFloat()
            out[base + 2] = clamp01((dur - t) / 600.0).toFloat()
        }
        return out
    }

    private fun weightedMedian(values: List<Double>, weights: List<Double>): Double {
        val n = values.size
        if (n == 0) return 0.0
        if (n == 1) return values[0]
        val indices = (0 until n).sortedBy { values[it] }
        var totalW = 0.0
        for (i in 0 until n) totalW += max(weights[i], 1e-6)
        val half = 0.5 * totalW
        var acc = 0.0
        for (idx in indices) {
            acc += max(weights[idx], 1e-6)
            if (acc >= half) return values[idx]
        }
        return values[indices.last()]
    }

    private fun centroidPeakTime(
        bCol: FloatArray,
        peakIdx: Int,
        stepSec: Double,
        offsetSec: Double,
        floorVal: Double = 0.12,
    ): Double {
        val tLen = bCol.size
        val radius = max(1, round(0.5 / stepSec).toInt())
        val lo = max(0, peakIdx - radius)
        val hi = min(tLen, peakIdx + radius + 1)

        var wSum = 0.0
        var weightedIdx = 0.0
        for (k in lo until hi) {
            val w = max(0.0, bCol[k].toDouble() - floorVal)
            wSum += w
            weightedIdx += k * w
        }
        if (wSum <= 1e-6) {
            return offsetSec + (peakIdx + 0.5) * stepSec
        }
        val centerIdx = weightedIdx / wSum
        return offsetSec + (centerIdx + 0.5) * stepSec
    }

    /**
     * Decode continuous `List<SponsorSegment>` from SponsorNet V1/V2 ONNX outputs,
     * matching `decodeSegmentsFromProbs` in `extension/src/core/sponsor-decoder.ts` 1:1.
     */
    fun decodeSegmentsFromProbs(options: DecodeSegmentsOptions): List<SponsorSegment> {
        val tLen = options.numSteps
        val numClasses = SegmentCategory.MODEL_ORDER.size
        if (tLen <= 0 || options.frameProbs.size < tLen * numClasses) return emptyList()

        val stepSec = options.stepSec
        val offsetSec = options.offsetSec
        val totalDuration = options.totalDuration
        val boundaryProbs = options.boundaryProbs
        val offsetPreds = options.offsetPreds
        val videoProbs = options.videoProbs

        val isHighRes = stepSec <= 0.5 + 1e-6
        val hasBoundary = boundaryProbs != null && boundaryProbs.size >= tLen * numClasses * 2
        val hasOffsets = offsetPreds != null && offsetPreds.size >= tLen * numClasses * 2
        val loRatioStart = if (isHighRes || hasOffsets) 0.80 else 0.65
        val loRatioEnd = if (isHighRes || hasOffsets) 0.68 else 0.65

        val winStartSec = offsetSec
        val winEndSec = offsetSec + tLen * stepSec

        val probsCol = FloatArray(tLen)
        val smooth = FloatArray(tLen)
        val bStartCol = if (hasBoundary) FloatArray(tLen) else null
        val bEndCol = if (hasBoundary) FloatArray(tLen) else null

        val results = ArrayList<SponsorSegment>()
        val gapSteps = round(options.gapMergeSec / stepSec).toInt()

        for (cIdx in 0 until numClasses) {
            val cat = SegmentCategory.MODEL_ORDER[cIdx]
            val baseTh = if (cat == SegmentCategory.SPONSOR) options.sponsorThreshold else options.otherThreshold
            val hiTh = options.thresholds?.get(cat) ?: baseTh
            val loThStart = hiTh * loRatioStart
            val loThEnd = hiTh * loRatioEnd
            val loTh = loThEnd
            val minDur = options.minDurationSec?.get(cat) ?: cat.defaultMinDurationSec

            val vidProb = if (videoProbs != null && videoProbs.size > cIdx) videoProbs[cIdx].toDouble() else null
            if (vidProb != null && vidProb < min(options.videoGate, hiTh * 0.5)) {
                continue
            }

            for (t in 0 until tLen) {
                probsCol[t] = options.frameProbs[t * numClasses + cIdx]
                if (hasBoundary && bStartCol != null && bEndCol != null) {
                    val bOff = (t * numClasses + cIdx) * 2
                    bStartCol[t] = boundaryProbs!![bOff]
                    bEndCol[t] = boundaryProbs[bOff + 1]
                }
            }

            // Adaptive 3-tap smoothing
            if (tLen >= 3) {
                val wSide = if (isHighRes) 0.2f else 0.25f
                val wMid = if (isHighRes) 0.6f else 0.5f
                smooth[0] = wMid * probsCol[0] + wSide * probsCol[1]
                for (t in 1 until tLen - 1) {
                    smooth[t] = wSide * probsCol[t - 1] + wMid * probsCol[t] + wSide * probsCol[t + 1]
                }
                smooth[tLen - 1] = wSide * probsCol[tLen - 2] + wMid * probsCol[tLen - 1]
            } else {
                System.arraycopy(probsCol, 0, smooth, 0, tLen)
            }

            // 1. Asymmetric hysteresis segmentation
            val rawSpans = ArrayList<IntArray>()
            var i = 0
            while (i < tLen) {
                if (smooth[i] >= hiTh) {
                    var s = i
                    while (s > 0 && smooth[s - 1] >= loThStart) s--
                    var e = i
                    while (e + 1 < tLen && smooth[e + 1] >= loThEnd) e++
                    if (rawSpans.isNotEmpty() && s <= rawSpans.last()[1] + 1) {
                        rawSpans.last()[1] = max(rawSpans.last()[1], e)
                    } else {
                        rawSpans.add(intArrayOf(s, e))
                    }
                    i = e + 1
                } else {
                    i++
                }
            }

            // 1b. O(T) moving-average relative sustained-plateau rescue gate (sponsor @ high-res)
            val platEnabled = cat == SegmentCategory.SPONSOR &&
                isHighRes &&
                (vidProb == null || vidProb >= SPONSOR_PLAT_VIDEO_GATE)
            if (platEnabled) {
                val effPlatFrame = hiTh * SPONSOR_PLAT_FRAME_RATIO
                val effPlatMean = hiTh * SPONSOR_PLAT_MEAN_RATIO
                if (effPlatMean < hiTh) {
                    val w = max(1, round(SPONSOR_PLAT_MIN_DUR_SEC / stepSec).toInt())
                    val platSpans = ArrayList<IntArray>()
                    if (tLen >= w) {
                        val cs = DoubleArray(tLen + 1)
                        val bad = if (effPlatFrame > 0.0) IntArray(tLen + 1) else null
                        for (t in 0 until tLen) {
                            val v = smooth[t].toDouble()
                            cs[t + 1] = cs[t] + v
                            if (bad != null) {
                                bad[t + 1] = bad[t] + if (v < effPlatFrame) 1 else 0
                            }
                        }
                        val winSpans = ArrayList<IntArray>()
                        val wDouble = w.toDouble()
                        for (rsI in 0..(tLen - w)) {
                            val winMean = (cs[rsI + w] - cs[rsI]) / wDouble
                            if (winMean >= effPlatMean && (bad == null || bad[rsI + w] - bad[rsI] == 0)) {
                                val reI = rsI + w - 1
                                if (winSpans.isNotEmpty() && rsI <= winSpans.last()[1] + 1) {
                                    winSpans.last()[1] = reI
                                } else {
                                    winSpans.add(intArrayOf(rsI, reI))
                                }
                            }
                        }
                        if (winSpans.isNotEmpty()) {
                            val refTh = if (effPlatFrame > 0.0) effPlatFrame else effPlatMean
                            for (ws in winSpans) {
                                val rsI = ws[0]
                                val reI = ws[1]
                                var spanMax = smooth[rsI].toDouble()
                                for (k in rsI + 1..reI) {
                                    val v = smooth[k].toDouble()
                                    if (v > spanMax) spanMax = v
                                }
                                val isRescuedOnly = spanMax < hiTh
                                val expLoS = if (isRescuedOnly) refTh * loRatioStart else min(loThStart, refTh)
                                val expLoE = if (isRescuedOnly) refTh * loRatioEnd else min(loThEnd, refTh)
                                var s = rsI
                                while (s > 0 && smooth[s - 1].toDouble() >= expLoS) s--
                                var e = reI
                                while (e + 1 < tLen && smooth[e + 1].toDouble() >= expLoE) e++
                                platSpans.add(intArrayOf(s, e))
                            }
                        }
                    }
                    if (platSpans.isNotEmpty()) {
                        val combined = ArrayList<IntArray>(rawSpans.size + platSpans.size)
                        combined.addAll(rawSpans)
                        combined.addAll(platSpans)
                        combined.sortWith(compareBy<IntArray> { it[0] }.thenBy { it[1] })
                        rawSpans.clear()
                        for (sp in combined) {
                            if (rawSpans.isNotEmpty() && sp[0] <= rawSpans.last()[1] + 1) {
                                rawSpans.last()[1] = max(rawSpans.last()[1], sp[1])
                            } else {
                                rawSpans.add(intArrayOf(sp[0], sp[1]))
                            }
                        }
                    }
                }
            }

            if (rawSpans.isEmpty()) continue

            // 2. Split accidentally merged adjacent segments via strong interior end+start boundary pairs
            val splitSpans = ArrayList<IntArray>()
            val minSteps = max(2, round(minDur / stepSec).toInt())
            val pairGapSteps = max(1, round(3.0 / stepSec).toInt())

            for (span in rawSpans) {
                val s = span[0]
                val e = span[1]
                if (bStartCol != null && bEndCol != null && e - s + 1 >= minSteps * 2 + 2) {
                    var curS = s
                    var scan = s + minSteps
                    while (scan <= e - minSteps) {
                        if (bEndCol[scan] >= 0.45f) {
                            val nb0 = max(curS + 1, scan - 2)
                            val nb1 = min(e, scan + 3)
                            var nbMax = bEndCol[nb0]
                            for (k in nb0 + 1 until nb1) {
                                if (bEndCol[k] > nbMax) nbMax = bEndCol[k]
                            }
                            if (bEndCol[scan] >= nbMax - 1e-6f) {
                                val ks0 = scan + 1
                                val ks1 = min(e - minSteps + 1, scan + pairGapSteps + 1)
                                if (ks1 > ks0) {
                                    var kStart = ks0
                                    var bestStartVal = bStartCol[ks0]
                                    for (k in ks0 + 1 until ks1) {
                                        if (bStartCol[k] > bestStartVal) {
                                            bestStartVal = bStartCol[k]
                                            kStart = k
                                        }
                                    }
                                    if (bestStartVal >= 0.45f) {
                                        var valley = smooth[scan]
                                        for (k in scan + 1..kStart) {
                                            if (smooth[k] < valley) valley = smooth[k]
                                        }
                                        val strongPair = bEndCol[scan] >= 0.65f && bestStartVal >= 0.65f
                                        if (valley < hiTh * 0.95 || strongPair) {
                                            splitSpans.add(intArrayOf(curS, scan))
                                            curS = kStart
                                            scan = curS + minSteps
                                            continue
                                        }
                                    }
                                }
                            }
                        }
                        scan++
                    }
                    splitSpans.add(intArrayOf(curS, e))
                } else {
                    splitSpans.add(intArrayOf(s, e))
                }
            }

            // 3. Gap bridging (blocked if strong end+start double boundary sits in the gap)
            val mergedSpans = ArrayList<IntArray>()
            for (span in splitSpans) {
                val s = span[0]
                val e = span[1]
                if (mergedSpans.isNotEmpty() && s - mergedSpans.last()[1] - 1 <= gapSteps) {
                    val prevE = mergedSpans.last()[1]
                    var blocked = false
                    if (bStartCol != null && bEndCol != null) {
                        var maxEnd = 0f
                        val e0 = max(0, prevE - 1)
                        val e1 = min(tLen, s + 1)
                        for (k in e0 until e1) {
                            if (bEndCol[k] > maxEnd) maxEnd = bEndCol[k]
                        }
                        var maxStart = 0f
                        val s0 = max(0, prevE)
                        val s1 = min(tLen, s + 2)
                        for (k in s0 until s1) {
                            if (bStartCol[k] > maxStart) maxStart = bStartCol[k]
                        }
                        blocked = maxEnd >= 0.5f && maxStart >= 0.5f
                    }
                    if (!blocked) {
                        mergedSpans.last()[1] = e
                        continue
                    }
                }
                mergedSpans.add(intArrayOf(s, e))
            }

            // 4. Asymmetric boundary centroid + ActionFormer offset consensus refinement
            for (span in mergedSpans) {
                val s = span[0]
                val e = span[1]
                val rawStart = offsetSec + s * stepSec
                val rawEnd = offsetSec + (e + 1) * stepSec

                var tBStart: Double? = null
                var peakSVal = 0.0
                var tBEnd: Double? = null
                var peakEVal = 0.0

                if (bStartCol != null && bEndCol != null) {
                    val sBack = round(4.0 / stepSec).toInt()
                    val sFwd = round((if (isHighRes) 10.0 else 6.0) / stepSec).toInt()
                    val minGuard = max(1, round(2.0 / stepSec).toInt())
                    val wS0 = max(0, s - sBack)
                    val wS1 = min(tLen, min(e - minGuard + 1, s + sFwd + 1))
                    if (wS1 > wS0) {
                        var peakS = wS0
                        var bestS = bStartCol[wS0]
                        for (t in wS0 + 1 until wS1) {
                            if (bStartCol[t] > bestS) {
                                bestS = bStartCol[t]
                                peakS = t
                            }
                        }
                        peakSVal = bestS.toDouble()
                        if (peakSVal >= 0.25) {
                            tBStart = centroidPeakTime(bStartCol, peakS, stepSec, offsetSec)
                        }
                    }

                    val eBack = round((if (isHighRes) 8.0 else 5.0) / stepSec).toInt()
                    val eFwd = round(5.0 / stepSec).toInt()
                    val wE0 = max(0, max(s + minGuard, e - eBack))
                    val wE1 = min(tLen, e + eFwd + 1)
                    if (wE1 > wE0) {
                        var peakE = wE0
                        var bestE = bEndCol[wE0]
                        for (t in wE0 + 1 until wE1) {
                            if (bEndCol[t] > bestE) {
                                bestE = bEndCol[t]
                                peakE = t
                            }
                        }
                        peakEVal = bestE.toDouble()
                        if (peakEVal >= 0.25) {
                            tBEnd = centroidPeakTime(bEndCol, peakE, stepSec, offsetSec)
                        }
                    }
                }

                var tOffStart: Double? = null
                var tOffEnd: Double? = null
                if (hasOffsets) {
                    val offsets = offsetPreds!!
                    val confTh = max(loTh, hiTh * 0.85)
                    val vStarts = ArrayList<Double>()
                    val vEnds = ArrayList<Double>()
                    val vWeights = ArrayList<Double>()

                    for (t in s..e) {
                        if (probsCol[t] >= confTh) {
                            val center = offsetSec + (t + 0.5) * stepSec
                            val oBase = (t * numClasses + cIdx) * 2
                            vStarts.add(center - offsets[oBase])
                            vEnds.add(center + offsets[oBase + 1])
                            vWeights.add(probsCol[t].toDouble())
                        }
                    }
                    if (vStarts.isEmpty()) {
                        for (t in s..e) {
                            val center = offsetSec + (t + 0.5) * stepSec
                            val oBase = (t * numClasses + cIdx) * 2
                            vStarts.add(center - offsets[oBase])
                            vEnds.add(center + offsets[oBase + 1])
                            vWeights.add(probsCol[t].toDouble())
                        }
                    }
                    if (vStarts.isNotEmpty()) {
                        tOffStart = weightedMedian(vStarts, vWeights)
                        tOffEnd = weightedMedian(vEnds, vWeights)
                    }
                }

                var startSec: Double = when {
                    tBStart != null -> {
                        if (peakSVal >= 0.45) {
                            if (tOffStart != null && abs(tBStart - tOffStart) <= 6.0) {
                                0.7 * tBStart + 0.3 * tOffStart
                            } else tBStart
                        } else {
                            if (tOffStart != null && abs(tBStart - tOffStart) <= 10.0) {
                                0.55 * tBStart + 0.45 * tOffStart
                            } else tBStart
                        }
                    }
                    tOffStart != null -> {
                        val clampedOff = clampRange(tOffStart, rawStart - 5.0, rawEnd - minDur)
                        0.65 * clampedOff + 0.35 * rawStart
                    }
                    else -> rawStart
                }

                var endSec: Double = when {
                    tBEnd != null -> {
                        if (peakEVal >= 0.45) {
                            if (tOffEnd != null && abs(tBEnd - tOffEnd) <= 6.0) {
                                0.7 * tBEnd + 0.3 * tOffEnd
                            } else tBEnd
                        } else {
                            if (tOffEnd != null && abs(tBEnd - tOffEnd) <= 10.0) {
                                0.55 * tBEnd + 0.45 * tOffEnd
                            } else tBEnd
                        }
                    }
                    tOffEnd != null -> {
                        val clampedOff = clampRange(tOffEnd, startSec + minDur, rawEnd + 5.0)
                        0.65 * clampedOff + 0.35 * rawEnd
                    }
                    else -> rawEnd
                }

                startSec = clampRange(startSec, winStartSec, winEndSec)
                endSec = clampRange(endSec, startSec, winEndSec)
                if (totalDuration > 0.0 && endSec > totalDuration) {
                    endSec = totalDuration
                }
                val segDur = endSec - startSec
                if (segDur < minDur) continue
                if (
                    cat == SegmentCategory.SPONSOR &&
                    isHighRes &&
                    segDur < SPONSOR_SHORT_STRICT_MAX_DUR_SEC &&
                    vidProb != null &&
                    vidProb < SPONSOR_SHORT_STRICT_VIDEO_GATE
                ) {
                    continue
                }

                val sliceS = max(0, floor((startSec - offsetSec) / stepSec).toInt())
                val sliceE = min(tLen, max(sliceS + 1, ceil((endSec - offsetSec) / stepSec).toInt()))
                var sumProb = 0.0
                for (t in sliceS until sliceE) sumProb += probsCol[t]
                var conf = sumProb / max(1, sliceE - sliceS)
                if (vidProb != null) {
                    conf = 0.75 * conf + 0.25 * vidProb
                }

                val roundedStart = (startSec * 100.0).roundToLong() / 100.0
                val roundedEnd = (endSec * 100.0).roundToLong() / 100.0
                val roundedConf = (conf * 10000.0).roundToLong() / 10000.0

                results.add(
                    SponsorSegment(
                        id = "${cat.id}-${(roundedStart * 10.0).roundToLong()}-${(roundedEnd * 10.0).roundToLong()}",
                        category = cat,
                        start = roundedStart,
                        end = roundedEnd,
                        confidence = roundedConf,
                        reason = "本地模型置信度 ${(roundedConf * 100.0).roundToInt()}%",
                        source = "local-onnx",
                    )
                )
            }
        }

        results.sortWith(compareBy<SponsorSegment> { it.start }.thenBy { it.end })
        return results
    }
}
