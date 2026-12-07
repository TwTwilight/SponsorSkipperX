package io.github.twtwilight.sponsorskipper.ai

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import android.content.Context
import android.os.SystemClock
import android.util.Log
import io.github.twtwilight.sponsorskipper.core.KaldiFbank
import io.github.twtwilight.sponsorskipper.core.ScanWindow
import io.github.twtwilight.sponsorskipper.core.SponsorDecoder
import io.github.twtwilight.sponsorskipper.model.ExtensionSettings
import io.github.twtwilight.sponsorskipper.model.SegmentCategory
import io.github.twtwilight.sponsorskipper.model.SponsorSegment
import io.github.twtwilight.sponsorskipper.model.TimeRange
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.File
import java.nio.FloatBuffer
import java.nio.IntBuffer
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.roundToLong

/**
 * On-device Pure-Audio AI Sponsor Detection Engine using ONNX Runtime Android.
 *
 * Full pipeline:
 *   MediaExtractor/MediaCodec -> 16 kHz Mono PCM -> Overlapping 30s Chunks (2s overlap, 6s tail absorb)
 *   -> Kaldi 80-mel Fbank + LFR(7,6) + CMVN + 8-dim Acoustic Boundary Cues
 *   -> SenseVoice-Small ONNX Encoder (`sensevoice_encoder.onnx`) -> 4.0 Hz Pooling
 *   -> Sliding-Window SponsorNet V2/V1 ONNX Head (`sponsor_head.onnx`)
 *   -> Asymmetric Hysteresis + Boundary Centroid + ActionFormer Offset Consensus Decoder
 */
class OnnxSponsorEngine private constructor() {

    companion object {
        private const val TAG = "SponsorSkipperX"
        private const val MAX_WINDOW_SEC = 1200.0 // Matches RoPE 20-min training window
        private val NUM_CLASSES = SegmentCategory.MODEL_ORDER.size

        @Volatile
        private var instance: OnnxSponsorEngine? = null

        fun getInstance(): OnnxSponsorEngine =
            instance ?: synchronized(this) {
                instance ?: OnnxSponsorEngine().also { instance = it }
            }
    }

    data class ProgressUpdate(
        val phase: String,
        val percent: Int,
        val detail: String,
    )

    data class InferenceReport(
        val segments: List<SponsorSegment>,
        val durationSec: Double,
        val numChunks: Int,
        val decodeMs: Long,
        val fbankMs: Long,
        val encoderMs: Long,
        val headMs: Long,
        val totalMs: Long,
        val backend: String,
        val headArch: String,
        val modelSource: ModelLocator.ModelSource,
    )

    private data class HeadWindowOutputs(
        val frameProbs: FloatArray,
        val boundaryProbs: FloatArray?,
        val offsetPreds: FloatArray?,
        val videoProbs: FloatArray?,
    )

    private val mutex = Mutex()
    private var ortEnv: OrtEnvironment? = null
    private var encoderSession: OrtSession? = null
    private var headSession: OrtSession? = null
    private var cmvnStats: KaldiFbank.CmvnStats? = null
    private var headIsV2: Boolean = false
    private var activeBackend: String = "CPU-ARM64"
    private var loadedBundleKey: String? = null
    private var loadedModelSource: ModelLocator.ModelSource = ModelLocator.ModelSource.MISSING

    suspend fun release() = mutex.withLock {
        releaseInternal()
    }

    private fun releaseInternal() {
        runCatching { encoderSession?.close() }
        runCatching { headSession?.close() }
        encoderSession = null
        headSession = null
        cmvnStats = null
        loadedBundleKey = null
    }

    private fun buildSessionOptions(useNnapi: Boolean): Pair<OrtSession.SessionOptions, String> {
        val cores = Runtime.getRuntime().availableProcessors()
        val threads = (cores / 2).coerceIn(2, 4)
        val opts = OrtSession.SessionOptions().apply {
            setOptimizationLevel(OrtSession.SessionOptions.OptLevel.ALL_OPT)
            setIntraOpNumThreads(threads)
            setInterOpNumThreads(1)
        }
        var backendLabel = "CPU-ARM64 (${threads}T)"
        if (useNnapi) {
            val nnapiOk = runCatching {
                opts.addNnapi()
                true
            }.getOrDefault(false)
            if (nnapiOk) {
                backendLabel = "NNAPI + CPU (${threads}T)"
            }
        }
        return opts to backendLabel
    }

    private fun prepareOnnxRuntimeForProcess(context: Context) {
        NativeLibLoader.ensureLoaded(context, "onnxruntime")
        NativeLibLoader.ensureLoaded(context, "onnxruntime4j_jni")
    }

    private fun ensureLoadedLocked(context: Context, useNnapi: Boolean): ModelLocator.ModelBundle {
        val probe = ModelLocator.probeBundle(context)
        val bundle = probe.bundle ?: throw IllegalStateException(
            "未找到本地 ONNX 模型文件（需要 sensevoice_encoder.onnx、sponsor_head.onnx、sensevoice_cmvn.json）。" +
                "已检查目录：${probe.searchedPaths.joinToString(", ")}"
        )

        val bundleKey = buildString {
            append(bundle.encoderFile.absolutePath).append(':').append(bundle.encoderFile.length())
            append('|').append(bundle.headFile.absolutePath).append(':').append(bundle.headFile.length())
            append('|').append(bundle.cmvnFile.length()).append("|nnapi=").append(useNnapi)
        }
        if (loadedBundleKey == bundleKey && encoderSession != null && headSession != null && cmvnStats != null) {
            return bundle
        }

        releaseInternal()
        // Ensure ONNX Runtime native libraries load cleanly even inside Xposed/LSPosed hooked host processes
        prepareOnnxRuntimeForProcess(context)
        val env = ortEnv ?: OrtEnvironment.getEnvironment().also { ortEnv = it }
        cmvnStats = KaldiFbank.parseCmvnJson(bundle.cmvnFile.readText(Charsets.UTF_8))

        val (encOpts, backend) = buildSessionOptions(useNnapi)
        val encSess = try {
            env.createSession(bundle.encoderFile.absolutePath, encOpts)
        } catch (e: Throwable) {
            if (useNnapi) {
                Log.w(TAG, "Encoder NNAPI init failed, falling back to CPU EP: ${e.message}")
                val (cpuOpts, cpuLabel) = buildSessionOptions(false)
                activeBackend = cpuLabel
                env.createSession(bundle.encoderFile.absolutePath, cpuOpts).also { cpuOpts.close() }
            } else {
                throw e
            }
        } finally {
            encOpts.close()
        }

        val (headOpts, headBackend) = buildSessionOptions(false) // Head is tiny (<10ms on CPU, avoid NNAPI dynamic shape issue)
        val hSess = try {
            env.createSession(bundle.headFile.absolutePath, headOpts)
        } finally {
            headOpts.close()
        }

        val inputs = hSess.inputNames
        val outputs = hSess.outputNames
        require("feats" in inputs && "pos_feats" in inputs && "mask" in inputs && "frame_probs" in outputs) {
            "无效的 SponsorNet ONNX 模型: inputs=$inputs outputs=$outputs"
        }

        encoderSession = encSess
        headSession = hSess
        headIsV2 = "acoustic_feats" in inputs
        activeBackend = if (activeBackend.isBlank()) backend else backend
        loadedBundleKey = bundleKey
        loadedModelSource = bundle.source
        Log.i(TAG, "Loaded ONNX bundle (${bundle.source.name}, arch=${if (headIsV2) "v2-4Hz" else "v1-1Hz"}, backend=$activeBackend, head=$headBackend)")
        return bundle
    }

    /**
     * End-to-end streaming analysis from a local audio file (`.m4s` / `.m4a` / `.mp4` / `.opus` / `.wav`).
     * Decodes and encodes incrementally in 30s chunks (+ 2s overlap) so `onBatchUpdate` fires live
     * across the SeekBar within ~1s of video open instead of waiting for full-file MediaCodec decode.
     */
    suspend fun analyzeAudioFile(
        context: Context,
        audioFile: File,
        settings: ExtensionSettings,
        durationHintSec: Double = 0.0,
        onProgress: ((ProgressUpdate) -> Unit)? = null,
        cancelFlag: AtomicBoolean? = null,
        onBatchUpdate: ((scannedRanges: List<TimeRange>, segments: List<SponsorSegment>, durationSec: Double) -> Unit)? = null,
    ): InferenceReport = mutex.withLock {
        if (cancelFlag?.get() == true) throw CancellationException("Scan cancelled before start")
        val tTotal0 = SystemClock.elapsedRealtime()

        onProgress?.invoke(ProgressUpdate("loading_model", 5, "加载本地 SenseVoice + SponsorNet 模型…"))
        ensureLoadedLocked(context, settings.useNnapi)
        if (cancelFlag?.get() == true) throw CancellationException("Scan cancelled after model load")

        onProgress?.invoke(ProgressUpdate("decoding_audio", 10, "流式解码与 SenseVoice 推理中…"))

        val env = ortEnv!!
        val encSess = encoderSession!!
        val hSess = headSession!!
        val cmvn = cmvnStats!!
        val encOutName = if ("encoder_out" in encSess.outputNames) "encoder_out" else encSess.outputNames.first()

        var estDurationSec = max(0.0, durationHintSec)
        var capBins = max(256, ceil(max(estDurationSec, 60.0) * SponsorDecoder.SPONSOR_V2_HZ).toInt() + 16)
        var feats4Hz = FloatArray(capBins * SponsorDecoder.SENSEVOICE_HIDDEN_DIM)
        var featCounts = FloatArray(capBins)
        var acoustic4Hz = FloatArray(capBins * KaldiFbank.ACOUSTIC_FEAT_DIM)
        var acousticCounts = FloatArray(capBins)

        fun ensureGridCapacity(minBins: Int) {
            if (minBins <= capBins) return
            val nextCap = max(minBins + 64, capBins + (capBins ushr 1))
            feats4Hz = feats4Hz.copyOf(nextCap * SponsorDecoder.SENSEVOICE_HIDDEN_DIM)
            featCounts = featCounts.copyOf(nextCap)
            acoustic4Hz = acoustic4Hz.copyOf(nextCap * KaldiFbank.ACOUSTIC_FEAT_DIM)
            acousticCounts = acousticCounts.copyOf(nextCap)
            capBins = nextCap
        }

        // Sliding 16 kHz PCM window: keeps peak RAM under ~3 MB even on multi-hour videos
        var pcmBuf = FloatArray(KaldiFbank.SAMPLE_RATE * 45)
        var pcmBaseSample = 0L
        var pcmLen = 0

        fun appendPcm(samples: FloatArray, count: Int) {
            if (pcmLen + count > pcmBuf.size) {
                val nextCap = max(pcmBuf.size + (pcmBuf.size ushr 1), pcmLen + count + KaldiFbank.SAMPLE_RATE * 8)
                pcmBuf = pcmBuf.copyOf(nextCap)
            }
            System.arraycopy(samples, 0, pcmBuf, pcmLen, count)
            pcmLen += count
        }

        fun dropPcmBefore(keepFromSample: Long) {
            val drop = (keepFromSample - pcmBaseSample).toInt()
            if (drop <= 0) return
            if (drop >= pcmLen) {
                pcmBaseSample += pcmLen
                pcmLen = 0
                return
            }
            System.arraycopy(pcmBuf, drop, pcmBuf, 0, pcmLen - drop)
            pcmBaseSample += drop
            pcmLen -= drop
        }

        var fbankMs = 0L
        var encoderMs = 0L
        var headMs = 0L
        var numChunks = 0
        var nextKeepStartSec = 0.0
        var streamingSegments: List<SponsorSegment> = emptyList()

        fun encodeOneSubChunk(
            subWav: FloatArray,
            padStartSec: Double,
            keepStartSec: Double,
            keepEndSec: Double,
            emitBatchUpdate: Boolean,
        ) {
            if (cancelFlag?.get() == true) throw CancellationException("Scan cancelled at chunk $numChunks")
            val neededBins = max(1, ceil(keepEndSec * SponsorDecoder.SPONSOR_V2_HZ).toInt())
            ensureGridCapacity(neededBins)

            val tf0 = SystemClock.elapsedRealtime()
            val fe = KaldiFbank.extractSenseVoiceFrontendWithFbank(subWav, cmvn)
            if (fe.numFrames <= 0) {
                fbankMs += SystemClock.elapsedRealtime() - tf0
                return
            }
            KaldiFbank.computeAcousticBoundaryFeaturesSlice(
                wavChunk = subWav,
                fbankChunk = fe.fbankData,
                numFbankFrames = fe.numFbankFrames,
                chunkStartSec = padStartSec,
                keepStartSec = keepStartSec,
                keepEndSec = keepEndSec,
                outAcoustic = acoustic4Hz,
                outCounts = acousticCounts,
                totalBins = capBins,
                stepSec = SponsorDecoder.SPONSOR_V2_STEP_SEC,
                binOffset = 0,
            )
            fbankMs += SystemClock.elapsedRealtime() - tf0
            if (cancelFlag?.get() == true) throw CancellationException("Scan cancelled before encoder")

            val te0 = SystemClock.elapsedRealtime()
            val speechTensor = OnnxTensor.createTensor(
                env,
                FloatBuffer.wrap(fe.feats),
                longArrayOf(1L, fe.numFrames.toLong(), fe.featDim.toLong()),
            )
            val lengthsTensor = OnnxTensor.createTensor(
                env,
                IntBuffer.wrap(intArrayOf(fe.numFrames)),
                longArrayOf(1L),
            )
            try {
                encSess.run(
                    mapOf(
                        "speech" to speechTensor,
                        "speech_lengths" to lengthsTensor,
                    )
                ).use { result ->
                    val outVal = result.get(encOutName).orElse(null) as? OnnxTensor
                        ?: throw IllegalStateException("SenseVoice encoder returned empty output")
                    val shape = outVal.info.shape
                    val outFrames = if (shape.size >= 2) shape[1].toInt() else fe.numFrames
                    val hiddenDim = if (shape.size >= 3) shape[2].toInt() else SponsorDecoder.SENSEVOICE_HIDDEN_DIM
                    val encFlat = tensorToFloatArray(outVal)

                    SponsorDecoder.accumulateEncoderOutputToGrid(
                        encoderOut = encFlat,
                        numLfrFrames = outFrames,
                        hiddenDim = hiddenDim,
                        padStartSec = padStartSec,
                        keepStartSec = keepStartSec,
                        keepEndSec = keepEndSec,
                        outAccum = feats4Hz,
                        outCounts = featCounts,
                        totalBins = capBins,
                        stepSec = SponsorDecoder.SPONSOR_V2_STEP_SEC,
                        binOffset = 0,
                    )
                }
            } finally {
                speechTensor.close()
                lengthsTensor.close()
            }
            encoderMs += SystemClock.elapsedRealtime() - te0
            numChunks++

            if (cancelFlag?.get() == true) throw CancellationException("Scan cancelled after chunk $numChunks")

            val effDur = max(estDurationSec, keepEndSec)
            val pct = if (effDur > 0.0) {
                (12 + ((keepEndSec / effDur) * 78.0).roundToInt()).coerceIn(12, 90)
            } else {
                50
            }
            onProgress?.invoke(
                ProgressUpdate(
                    "encoding",
                    pct,
                    "SenseVoice 流式推理 #${numChunks} (${keepStartSec.roundToInt()}s–${keepEndSec.roundToInt()}s)",
                )
            )

            if (emitBatchUpdate && onBatchUpdate != null && effDur > 0.0) {
                val coveredEnd = keepEndSec.coerceIn(0.0, effDur)
                val hasUnfinishedFrontier = coveredEnd < effDur - 5.0
                val hasEnoughContext = !hasUnfinishedFrontier || coveredEnd >= 120.0
                val shouldRunPartialHead = hasEnoughContext && (numChunks % 4 == 0)
                if (shouldRunPartialHead) {
                    val prefixBins = ceil(coveredEnd * SponsorDecoder.SPONSOR_V2_HZ).toInt().coerceIn(1, capBins)
                    val thp0 = SystemClock.elapsedRealtime()
                    val partialFeats = feats4Hz.copyOf(prefixBins * SponsorDecoder.SENSEVOICE_HIDDEN_DIM)
                    val partialCounts = featCounts.copyOf(prefixBins)
                    normalizeFeatsInPlace(partialFeats, partialCounts, prefixBins)
                    SponsorDecoder.forwardBackwardFillRows(partialFeats, partialCounts, prefixBins, SponsorDecoder.SENSEVOICE_HIDDEN_DIM)

                    val partialAcoustic = acoustic4Hz.copyOf(prefixBins * KaldiFbank.ACOUSTIC_FEAT_DIM)
                    val partialAcCounts = acousticCounts.copyOf(prefixBins)
                    SponsorDecoder.forwardBackwardFillRows(partialAcoustic, partialAcCounts, prefixBins, KaldiFbank.ACOUSTIC_FEAT_DIM)

                    val rawPartial = runHeadAndDecode(
                        env = env,
                        hSess = hSess,
                        feats4Hz = partialFeats,
                        acoustic4Hz = partialAcoustic,
                        numBins4Hz = prefixBins,
                        effDuration = effDur,
                        settings = settings,
                    )
                    headMs += SystemClock.elapsedRealtime() - thp0
                    streamingSegments = ScanWindow.stabilizeStreamingSegments(
                        ScanWindow.StabilizeStreamingOptions(
                            existing = streamingSegments,
                            incoming = rawPartial,
                            islandStart = 0.0,
                            islandEnd = coveredEnd,
                            totalDuration = effDur,
                            isFinalPass = false,
                        )
                    )
                }
                onBatchUpdate.invoke(listOf(TimeRange(0.0, coveredEnd)), streamingSegments, effDur)
            }
        }

        val decodeT0 = SystemClock.elapsedRealtime()
        var decodeOnlyMs = 0L
        val stats = AudioDecoder.decodeFileStreaming16k(
            file = audioFile,
            cancelFlag = cancelFlag,
            onTrackDuration = { trackDurSec ->
                if (trackDurSec > estDurationSec) {
                    estDurationSec = trackDurSec
                    ensureGridCapacity(ceil(estDurationSec * SponsorDecoder.SPONSOR_V2_HZ).toInt() + 16)
                }
            },
            onPcmBlock = { block, count, decMs ->
                decodeOnlyMs = decMs
                appendPcm(block, count)
                val totalDecodedSamples = pcmBaseSample + pcmLen

                while (true) {
                    val nextKeepEndSec = nextKeepStartSec + SponsorDecoder.SENSEVOICE_CHUNK_SEC
                    val minSamplesToCommit = ((nextKeepEndSec + SponsorDecoder.SENSEVOICE_MIN_TAIL_SEC) * KaldiFbank.SAMPLE_RATE).roundToLong()
                    val padEndSec = nextKeepEndSec + SponsorDecoder.SENSEVOICE_OVERLAP_SEC
                    val padEndSample = (padEndSec * KaldiFbank.SAMPLE_RATE).roundToLong()
                    if (totalDecodedSamples < max(minSamplesToCommit, padEndSample)) break

                    val padStartSec = max(0.0, nextKeepStartSec - SponsorDecoder.SENSEVOICE_OVERLAP_SEC)
                    val padStartSample = max(0L, (padStartSec * KaldiFbank.SAMPLE_RATE).roundToLong())
                    val localStart = (padStartSample - pcmBaseSample).toInt().coerceAtLeast(0)
                    val localEnd = (padEndSample - pcmBaseSample).toInt().coerceAtMost(pcmLen)
                    if (localEnd - localStart >= KaldiFbank.FRAME_LENGTH_SAMPLES) {
                        val subWav = pcmBuf.copyOfRange(localStart, localEnd)
                        val actualPadStartSec = (pcmBaseSample + localStart).toDouble() / KaldiFbank.SAMPLE_RATE.toDouble()
                        encodeOneSubChunk(
                            subWav = subWav,
                            padStartSec = actualPadStartSec,
                            keepStartSec = nextKeepStartSec,
                            keepEndSec = nextKeepEndSec,
                            emitBatchUpdate = true,
                        )
                    }
                    nextKeepStartSec = nextKeepEndSec
                    val keepFrom = max(0L, ((nextKeepStartSec - SponsorDecoder.SENSEVOICE_OVERLAP_SEC - 1.0) * KaldiFbank.SAMPLE_RATE).roundToLong())
                    dropPcmBefore(keepFrom)
                }
            },
        )
        val decodeMs = if (decodeOnlyMs > 0L) decodeOnlyMs else (SystemClock.elapsedRealtime() - decodeT0 - fbankMs - encoderMs - headMs).coerceAtLeast(0L)
        if (cancelFlag?.get() == true) throw CancellationException("Scan cancelled after streaming decode")

        val audioDurSec = stats.durationSec
        val effDuration = max(estDurationSec, audioDurSec)
        if (stats.totalSamples < KaldiFbank.FRAME_LENGTH_SAMPLES || audioDurSec < 0.25) {
            return InferenceReport(
                segments = emptyList(),
                durationSec = effDuration,
                numChunks = numChunks,
                decodeMs = decodeMs,
                fbankMs = fbankMs,
                encoderMs = encoderMs,
                headMs = headMs,
                totalMs = SystemClock.elapsedRealtime() - tTotal0,
                backend = activeBackend,
                headArch = if (headIsV2) "v2-4Hz" else "v1-1Hz",
                modelSource = loadedModelSource,
            )
        }

        // Encode remaining tail chunks using exact SponsorDecoder plan (handles minTailSec=6.0 absorb)
        val tailChunks = SponsorDecoder.buildOverlappingSubChunkPlan(
            totalSamples = pcmLen,
            sampleRate = KaldiFbank.SAMPLE_RATE,
            decodeStartSec = pcmBaseSample.toDouble() / KaldiFbank.SAMPLE_RATE.toDouble(),
            keepStartSec = nextKeepStartSec,
            keepEndSec = audioDurSec,
        )
        for ((tIdx, chunk) in tailChunks.withIndex()) {
            val subWav = pcmBuf.copyOfRange(chunk.padStartSample, chunk.padEndSample)
            encodeOneSubChunk(
                subWav = subWav,
                padStartSec = chunk.padStartSec,
                keepStartSec = chunk.keepStartSec,
                keepEndSec = chunk.keepEndSec,
                emitBatchUpdate = tIdx < tailChunks.lastIndex,
            )
        }

        if (cancelFlag?.get() == true) throw CancellationException("Scan cancelled before final head")

        val totalBins4Hz = max(1, ceil(audioDurSec * SponsorDecoder.SPONSOR_V2_HZ).toInt())
        ensureGridCapacity(totalBins4Hz)
        val finalFeats = if (feats4Hz.size == totalBins4Hz * SponsorDecoder.SENSEVOICE_HIDDEN_DIM) {
            feats4Hz
        } else {
            feats4Hz.copyOf(totalBins4Hz * SponsorDecoder.SENSEVOICE_HIDDEN_DIM)
        }
        val finalCounts = if (featCounts.size == totalBins4Hz) featCounts else featCounts.copyOf(totalBins4Hz)
        val finalAcoustic = if (acoustic4Hz.size == totalBins4Hz * KaldiFbank.ACOUSTIC_FEAT_DIM) {
            acoustic4Hz
        } else {
            acoustic4Hz.copyOf(totalBins4Hz * KaldiFbank.ACOUSTIC_FEAT_DIM)
        }
        val finalAcCounts = if (acousticCounts.size == totalBins4Hz) acousticCounts else acousticCounts.copyOf(totalBins4Hz)

        normalizeFeatsInPlace(finalFeats, finalCounts, totalBins4Hz)
        SponsorDecoder.forwardBackwardFillRows(finalFeats, finalCounts, totalBins4Hz, SponsorDecoder.SENSEVOICE_HIDDEN_DIM)
        SponsorDecoder.forwardBackwardFillRows(finalAcoustic, finalAcCounts, totalBins4Hz, KaldiFbank.ACOUSTIC_FEAT_DIM)

        onProgress?.invoke(ProgressUpdate("predicting_head", 92, "SponsorNet 分类与边界精修…"))
        val th0 = SystemClock.elapsedRealtime()
        val segments = runHeadAndDecode(
            env = env,
            hSess = hSess,
            feats4Hz = finalFeats,
            acoustic4Hz = finalAcoustic,
            numBins4Hz = totalBins4Hz,
            effDuration = effDuration,
            settings = settings,
        )
        headMs += SystemClock.elapsedRealtime() - th0
        val totalMs = SystemClock.elapsedRealtime() - tTotal0

        onProgress?.invoke(ProgressUpdate("ready", 100, "分析完成（检出 ${segments.size} 段，耗时 ${totalMs}ms）"))

        return InferenceReport(
            segments = segments,
            durationSec = effDuration,
            numChunks = numChunks,
            decodeMs = decodeMs,
            fbankMs = fbankMs,
            encoderMs = encoderMs,
            headMs = headMs,
            totalMs = totalMs,
            backend = activeBackend,
            headArch = if (headIsV2) "v2-4Hz" else "v1-1Hz",
            modelSource = loadedModelSource,
        )
    }

    /**
     * End-to-end analysis directly from a 16 kHz mono float32 waveform `[-1, 1]`.
     */
    suspend fun analyzePcm16k(
        context: Context,
        pcm16k: FloatArray,
        totalDurationSec: Double,
        settings: ExtensionSettings,
        onProgress: ((ProgressUpdate) -> Unit)? = null,
        cancelFlag: AtomicBoolean? = null,
        onBatchUpdate: ((scannedRanges: List<TimeRange>, segments: List<SponsorSegment>, durationSec: Double) -> Unit)? = null,
    ): InferenceReport = mutex.withLock {
        if (cancelFlag?.get() == true) throw CancellationException("Scan cancelled before start")
        val tTotal0 = SystemClock.elapsedRealtime()
        onProgress?.invoke(ProgressUpdate("loading_model", 5, "加载本地 ONNX 模型…"))
        ensureLoadedLocked(context, settings.useNnapi)
        analyzePcmLocked(
            pcm16k = pcm16k,
            totalDurationSec = totalDurationSec,
            settings = settings,
            decodeMs = 0L,
            tTotalStart = tTotal0,
            onProgress = onProgress,
            cancelFlag = cancelFlag,
            onBatchUpdate = onBatchUpdate,
        )
    }

    private fun analyzePcmLocked(
        pcm16k: FloatArray,
        totalDurationSec: Double,
        settings: ExtensionSettings,
        decodeMs: Long,
        tTotalStart: Long,
        onProgress: ((ProgressUpdate) -> Unit)?,
        cancelFlag: AtomicBoolean? = null,
        onBatchUpdate: ((scannedRanges: List<TimeRange>, segments: List<SponsorSegment>, durationSec: Double) -> Unit)? = null,
    ): InferenceReport {
        val env = ortEnv!!
        val encSess = encoderSession!!
        val hSess = headSession!!
        val cmvn = cmvnStats!!

        val audioDurSec = pcm16k.size.toDouble() / KaldiFbank.SAMPLE_RATE.toDouble()
        val effDuration = max(totalDurationSec, audioDurSec)
        if (pcm16k.size < KaldiFbank.FRAME_LENGTH_SAMPLES || audioDurSec < 0.25) {
            return InferenceReport(
                segments = emptyList(),
                durationSec = effDuration,
                numChunks = 0,
                decodeMs = decodeMs,
                fbankMs = 0L,
                encoderMs = 0L,
                headMs = 0L,
                totalMs = SystemClock.elapsedRealtime() - tTotalStart,
                backend = activeBackend,
                headArch = if (headIsV2) "v2-4Hz" else "v1-1Hz",
                modelSource = loadedModelSource,
            )
        }

        val subChunks = SponsorDecoder.buildOverlappingSubChunkPlan(
            totalSamples = pcm16k.size,
            sampleRate = KaldiFbank.SAMPLE_RATE,
            decodeStartSec = 0.0,
            keepStartSec = 0.0,
            keepEndSec = audioDurSec,
        )

        val totalBins4Hz = max(1, ceil(audioDurSec * SponsorDecoder.SPONSOR_V2_HZ).toInt())
        val feats4Hz = FloatArray(totalBins4Hz * SponsorDecoder.SENSEVOICE_HIDDEN_DIM)
        val featCounts = FloatArray(totalBins4Hz)
        val acoustic4Hz = FloatArray(totalBins4Hz * KaldiFbank.ACOUSTIC_FEAT_DIM)
        val acousticCounts = FloatArray(totalBins4Hz)

        var fbankMs = 0L
        var encoderMs = 0L
        var headMs = 0L
        var streamingSegments: List<SponsorSegment> = emptyList()
        val encOutName = if ("encoder_out" in encSess.outputNames) "encoder_out" else encSess.outputNames.first()

        for (idx in subChunks.indices) {
            if (cancelFlag?.get() == true) throw CancellationException("Scan cancelled at chunk $idx")
            val chunk = subChunks[idx]
            val pct = 18 + ((idx.toFloat() / max(1, subChunks.size)) * 70f).roundToInt()
            onProgress?.invoke(
                ProgressUpdate(
                    "encoding",
                    pct,
                    "SenseVoice 编码分段 ${idx + 1}/${subChunks.size} (${chunk.keepStartSec.roundToInt()}s–${chunk.keepEndSec.roundToInt()}s)",
                )
            )

            val subWav = pcm16k.copyOfRange(chunk.padStartSample, chunk.padEndSample)

            val tf0 = SystemClock.elapsedRealtime()
            val fe = KaldiFbank.extractSenseVoiceFrontendWithFbank(subWav, cmvn)
            if (fe.numFrames <= 0) continue

            KaldiFbank.computeAcousticBoundaryFeaturesSlice(
                wavChunk = subWav,
                fbankChunk = fe.fbankData,
                numFbankFrames = fe.numFbankFrames,
                chunkStartSec = chunk.padStartSec,
                keepStartSec = chunk.keepStartSec,
                keepEndSec = chunk.keepEndSec,
                outAcoustic = acoustic4Hz,
                outCounts = acousticCounts,
                totalBins = totalBins4Hz,
                stepSec = SponsorDecoder.SPONSOR_V2_STEP_SEC,
                binOffset = 0,
            )
            fbankMs += SystemClock.elapsedRealtime() - tf0
            if (cancelFlag?.get() == true) throw CancellationException("Scan cancelled before encoder")

            val te0 = SystemClock.elapsedRealtime()
            val speechTensor = OnnxTensor.createTensor(
                env,
                FloatBuffer.wrap(fe.feats),
                longArrayOf(1L, fe.numFrames.toLong(), fe.featDim.toLong()),
            )
            val lengthsTensor = OnnxTensor.createTensor(
                env,
                IntBuffer.wrap(intArrayOf(fe.numFrames)),
                longArrayOf(1L),
            )
            try {
                encSess.run(
                    mapOf(
                        "speech" to speechTensor,
                        "speech_lengths" to lengthsTensor,
                    )
                ).use { result ->
                    val outVal = result.get(encOutName).orElse(null) as? OnnxTensor
                        ?: throw IllegalStateException("SenseVoice encoder returned empty output")
                    val shape = outVal.info.shape
                    val outFrames = if (shape.size >= 2) shape[1].toInt() else fe.numFrames
                    val hiddenDim = if (shape.size >= 3) shape[2].toInt() else SponsorDecoder.SENSEVOICE_HIDDEN_DIM
                    val encFlat = tensorToFloatArray(outVal)

                    SponsorDecoder.accumulateEncoderOutputToGrid(
                        encoderOut = encFlat,
                        numLfrFrames = outFrames,
                        hiddenDim = hiddenDim,
                        padStartSec = chunk.padStartSec,
                        keepStartSec = chunk.keepStartSec,
                        keepEndSec = chunk.keepEndSec,
                        outAccum = feats4Hz,
                        outCounts = featCounts,
                        totalBins = totalBins4Hz,
                        stepSec = SponsorDecoder.SPONSOR_V2_STEP_SEC,
                        binOffset = 0,
                    )
                }
            } finally {
                speechTensor.close()
                lengthsTensor.close()
            }
            encoderMs += SystemClock.elapsedRealtime() - te0

            if (cancelFlag?.get() == true) throw CancellationException("Scan cancelled after chunk $idx")

            // Progressive streaming update: push scanned range + stabilized partial segments to SeekBar!
            val isLastChunk = idx == subChunks.lastIndex
            if (onBatchUpdate != null && !isLastChunk) {
                val coveredEnd = chunk.keepEndSec.coerceIn(0.0, effDuration)
                val hasUnfinishedFrontier = effDuration > 0.0 && coveredEnd < effDuration - 5.0
                val hasEnoughContext = !hasUnfinishedFrontier || coveredEnd >= 120.0
                val shouldRunPartialHead = hasEnoughContext && ((idx + 1) % 2 == 0)
                if (shouldRunPartialHead) {
                    val prefixBins = ceil(coveredEnd * SponsorDecoder.SPONSOR_V2_HZ).toInt().coerceIn(1, totalBins4Hz)
                    val thp0 = SystemClock.elapsedRealtime()
                    val partialFeats = feats4Hz.copyOf(prefixBins * SponsorDecoder.SENSEVOICE_HIDDEN_DIM)
                    val partialCounts = featCounts.copyOf(prefixBins)
                    normalizeFeatsInPlace(partialFeats, partialCounts, prefixBins)
                    SponsorDecoder.forwardBackwardFillRows(partialFeats, partialCounts, prefixBins, SponsorDecoder.SENSEVOICE_HIDDEN_DIM)

                    val partialAcoustic = acoustic4Hz.copyOf(prefixBins * KaldiFbank.ACOUSTIC_FEAT_DIM)
                    val partialAcCounts = acousticCounts.copyOf(prefixBins)
                    SponsorDecoder.forwardBackwardFillRows(partialAcoustic, partialAcCounts, prefixBins, KaldiFbank.ACOUSTIC_FEAT_DIM)

                    val rawPartial = runHeadAndDecode(
                        env = env,
                        hSess = hSess,
                        feats4Hz = partialFeats,
                        acoustic4Hz = partialAcoustic,
                        numBins4Hz = prefixBins,
                        effDuration = effDuration,
                        settings = settings,
                    )
                    headMs += SystemClock.elapsedRealtime() - thp0
                    streamingSegments = ScanWindow.stabilizeStreamingSegments(
                        ScanWindow.StabilizeStreamingOptions(
                            existing = streamingSegments,
                            incoming = rawPartial,
                            islandStart = 0.0,
                            islandEnd = coveredEnd,
                            totalDuration = effDuration,
                            isFinalPass = false,
                        )
                    )
                }
                onBatchUpdate.invoke(listOf(TimeRange(0.0, coveredEnd)), streamingSegments, effDuration)
            }
        }

        if (cancelFlag?.get() == true) throw CancellationException("Scan cancelled before final head")

        // Normalize 4.0 Hz bins & fill any unfilled edge bins
        normalizeFeatsInPlace(feats4Hz, featCounts, totalBins4Hz)
        SponsorDecoder.forwardBackwardFillRows(feats4Hz, featCounts, totalBins4Hz, SponsorDecoder.SENSEVOICE_HIDDEN_DIM)
        SponsorDecoder.forwardBackwardFillRows(acoustic4Hz, acousticCounts, totalBins4Hz, KaldiFbank.ACOUSTIC_FEAT_DIM)

        onProgress?.invoke(ProgressUpdate("predicting_head", 92, "SponsorNet 分类与边界精修…"))
        val th0 = SystemClock.elapsedRealtime()
        val segments = runHeadAndDecode(
            env = env,
            hSess = hSess,
            feats4Hz = feats4Hz,
            acoustic4Hz = acoustic4Hz,
            numBins4Hz = totalBins4Hz,
            effDuration = effDuration,
            settings = settings,
        )
        headMs += SystemClock.elapsedRealtime() - th0
        val totalMs = SystemClock.elapsedRealtime() - tTotalStart

        onProgress?.invoke(ProgressUpdate("ready", 100, "分析完成（检出 ${segments.size} 段，耗时 ${totalMs}ms）"))

        return InferenceReport(
            segments = segments,
            durationSec = effDuration,
            numChunks = subChunks.size,
            decodeMs = decodeMs,
            fbankMs = fbankMs,
            encoderMs = encoderMs,
            headMs = headMs,
            totalMs = totalMs,
            backend = activeBackend,
            headArch = if (headIsV2) "v2-4Hz" else "v1-1Hz",
            modelSource = loadedModelSource,
        )
    }

    private fun normalizeFeatsInPlace(feats4Hz: FloatArray, featCounts: FloatArray, numBins: Int) {
        for (i in 0 until numBins) {
            val c = featCounts[i]
            if (c > 0f) {
                val inv = 1.0f / c
                val base = i * SponsorDecoder.SENSEVOICE_HIDDEN_DIM
                for (d in 0 until SponsorDecoder.SENSEVOICE_HIDDEN_DIM) {
                    feats4Hz[base + d] *= inv
                }
            }
        }
    }

    private fun runHeadAndDecode(
        env: OrtEnvironment,
        hSess: OrtSession,
        feats4Hz: FloatArray,
        acoustic4Hz: FloatArray,
        numBins4Hz: Int,
        effDuration: Double,
        settings: ExtensionSettings,
    ): List<SponsorSegment> {
        return if (headIsV2) {
            val out = runSlidingWindowHead(
                env = env,
                session = hSess,
                isV2 = true,
                feats = feats4Hz,
                acoustic = acoustic4Hz,
                numSteps = numBins4Hz,
                offsetSec = 0.0,
                totalDuration = effDuration,
                stepSec = SponsorDecoder.SPONSOR_V2_STEP_SEC,
            )
            SponsorDecoder.decodeSegmentsFromProbs(
                SponsorDecoder.DecodeSegmentsOptions(
                    frameProbs = out.frameProbs,
                    numSteps = numBins4Hz,
                    boundaryProbs = out.boundaryProbs,
                    offsetPreds = out.offsetPreds,
                    videoProbs = out.videoProbs,
                    offsetSec = 0.0,
                    totalDuration = effDuration,
                    stepSec = SponsorDecoder.SPONSOR_V2_STEP_SEC,
                    sponsorThreshold = settings.sponsorThreshold,
                    otherThreshold = settings.otherThreshold,
                )
            )
        } else {
            val pooled1Hz = SponsorDecoder.downsample4HzTo1Hz(feats4Hz, numBins4Hz, SponsorDecoder.SENSEVOICE_HIDDEN_DIM)
            val out = runSlidingWindowHead(
                env = env,
                session = hSess,
                isV2 = false,
                feats = pooled1Hz.feats1Hz,
                acoustic = null,
                numSteps = pooled1Hz.numSeconds,
                offsetSec = 0.0,
                totalDuration = effDuration,
                stepSec = 1.0,
            )
            SponsorDecoder.decodeSegmentsFromProbs(
                SponsorDecoder.DecodeSegmentsOptions(
                    frameProbs = out.frameProbs,
                    numSteps = pooled1Hz.numSeconds,
                    boundaryProbs = out.boundaryProbs,
                    offsetPreds = null,
                    videoProbs = out.videoProbs,
                    offsetSec = 0.0,
                    totalDuration = effDuration,
                    stepSec = 1.0,
                    sponsorThreshold = settings.sponsorThreshold,
                    otherThreshold = settings.otherThreshold,
                )
            )
        }
    }

    private fun runSingleWindowPass(
        env: OrtEnvironment,
        session: OrtSession,
        isV2: Boolean,
        feats: FloatArray,
        acoustic: FloatArray?,
        numSteps: Int,
        offsetSec: Double,
        totalDuration: Double,
        stepSec: Double,
    ): HeadWindowOutputs {
        val posFeats = SponsorDecoder.buildPositionFeatures(numSteps, offsetSec, totalDuration, stepSec)
        val mask = FloatArray(numSteps) { 1.0f }

        val featsTensor = OnnxTensor.createTensor(
            env, FloatBuffer.wrap(feats), longArrayOf(1L, numSteps.toLong(), SponsorDecoder.SENSEVOICE_HIDDEN_DIM.toLong())
        )
        val posTensor = OnnxTensor.createTensor(
            env, FloatBuffer.wrap(posFeats), longArrayOf(1L, numSteps.toLong(), SponsorDecoder.POS_FEAT_DIM.toLong())
        )
        val maskTensor = OnnxTensor.createTensor(
            env, FloatBuffer.wrap(mask), longArrayOf(1L, numSteps.toLong())
        )
        var acousticTensor: OnnxTensor? = null

        val feeds = LinkedHashMap<String, OnnxTensor>(4)
        feeds["feats"] = featsTensor
        feeds["pos_feats"] = posTensor
        feeds["mask"] = maskTensor
        if (isV2 && acoustic != null) {
            acousticTensor = OnnxTensor.createTensor(
                env, FloatBuffer.wrap(acoustic), longArrayOf(1L, numSteps.toLong(), KaldiFbank.ACOUSTIC_FEAT_DIM.toLong())
            )
            feeds["acoustic_feats"] = acousticTensor
        }

        try {
            session.run(feeds).use { res ->
                val fpTensor = res.get("frame_probs").orElse(null) as? OnnxTensor
                    ?: throw IllegalStateException("SponsorNet head returned no frame_probs")
                val bpTensor = res.get("boundary_probs").orElse(null) as? OnnxTensor
                val opTensor = res.get("offset_preds").orElse(null) as? OnnxTensor
                val vpTensor = res.get("video_probs").orElse(null) as? OnnxTensor

                return HeadWindowOutputs(
                    frameProbs = tensorToFloatArray(fpTensor),
                    boundaryProbs = bpTensor?.let { tensorToFloatArray(it) },
                    offsetPreds = opTensor?.let { tensorToFloatArray(it) },
                    videoProbs = vpTensor?.let { tensorToFloatArray(it) },
                )
            }
        } finally {
            featsTensor.close()
            acousticTensor?.close()
            posTensor.close()
            maskTensor.close()
        }
    }

    private fun runSlidingWindowHead(
        env: OrtEnvironment,
        session: OrtSession,
        isV2: Boolean,
        feats: FloatArray,
        acoustic: FloatArray?,
        numSteps: Int,
        offsetSec: Double,
        totalDuration: Double,
        stepSec: Double,
    ): HeadWindowOutputs {
        val maxWinSteps = (MAX_WINDOW_SEC / stepSec).roundToInt()
        if (numSteps <= maxWinSteps) {
            return runSingleWindowPass(env, session, isV2, feats, acoustic, numSteps, offsetSec, totalDuration, stepSec)
        }

        val strideSteps = max(1, (maxWinSteps * 0.75).roundToInt())
        val starts = ArrayList<Int>()
        var cur = 0
        while (cur < numSteps) {
            if (cur + maxWinSteps >= numSteps) {
                starts.add(max(0, numSteps - maxWinSteps))
                break
            }
            starts.add(cur)
            cur += strideSteps
        }

        val fpAcc = FloatArray(numSteps * NUM_CLASSES)
        val bpAcc = FloatArray(numSteps * NUM_CLASSES * 2)
        val offAcc = FloatArray(numSteps * NUM_CLASSES * 2)
        val wAcc = FloatArray(numSteps)
        val vpMax = FloatArray(NUM_CLASSES)
        var sawBoundary = false
        var sawOffset = false
        var sawVideo = false

        val fade = max(1, floor((maxWinSteps - strideSteps) / 2.0).toInt())

        for (wIdx in starts.indices) {
            val s0 = starts[wIdx]
            val s1 = min(numSteps, s0 + maxWinSteps)
            val wLen = s1 - s0

            val subFeats = feats.copyOfRange(
                s0 * SponsorDecoder.SENSEVOICE_HIDDEN_DIM,
                s1 * SponsorDecoder.SENSEVOICE_HIDDEN_DIM,
            )
            val subAc = if (isV2 && acoustic != null) {
                acoustic.copyOfRange(
                    s0 * KaldiFbank.ACOUSTIC_FEAT_DIM,
                    s1 * KaldiFbank.ACOUSTIC_FEAT_DIM,
                )
            } else null

            val out = runSingleWindowPass(
                env, session, isV2, subFeats, subAc, wLen,
                offsetSec + s0 * stepSec, totalDuration, stepSec
            )

            if (out.boundaryProbs != null) sawBoundary = true
            if (out.offsetPreds != null) sawOffset = true
            if (out.videoProbs != null) {
                sawVideo = true
                for (c in 0 until NUM_CLASSES) {
                    if (out.videoProbs[c] > vpMax[c]) vpMax[c] = out.videoProbs[c]
                }
            }

            for (i in 0 until wLen) {
                val w = when {
                    wIdx > 0 && i < fade -> (0.05 + 0.95 * i / max(1, fade - 1)).toFloat()
                    wIdx < starts.lastIndex && i >= wLen - fade -> {
                        val tailPos = wLen - 1 - i
                        (0.05 + 0.95 * tailPos / max(1, fade - 1)).toFloat()
                    }
                    else -> 1.0f
                }

                val gIdx = s0 + i
                wAcc[gIdx] += w
                val dstC = gIdx * NUM_CLASSES
                val srcC = i * NUM_CLASSES
                for (c in 0 until NUM_CLASSES) {
                    fpAcc[dstC + c] += out.frameProbs[srcC + c] * w
                }
                if (out.boundaryProbs != null) {
                    val dstB = dstC * 2
                    val srcB = srcC * 2
                    for (k in 0 until NUM_CLASSES * 2) bpAcc[dstB + k] += out.boundaryProbs[srcB + k] * w
                }
                if (out.offsetPreds != null) {
                    val dstO = dstC * 2
                    val srcO = srcC * 2
                    for (k in 0 until NUM_CLASSES * 2) offAcc[dstO + k] += out.offsetPreds[srcO + k] * w
                }
            }
        }

        for (i in 0 until numSteps) {
            val invW = 1.0f / max(wAcc[i], 1e-6f)
            val baseC = i * NUM_CLASSES
            for (c in 0 until NUM_CLASSES) fpAcc[baseC + c] *= invW
            if (sawBoundary) {
                val baseB = baseC * 2
                for (k in 0 until NUM_CLASSES * 2) bpAcc[baseB + k] *= invW
            }
            if (sawOffset) {
                val baseO = baseC * 2
                for (k in 0 until NUM_CLASSES * 2) offAcc[baseO + k] *= invW
            }
        }

        return HeadWindowOutputs(
            frameProbs = fpAcc,
            boundaryProbs = if (sawBoundary) bpAcc else null,
            offsetPreds = if (sawOffset) offAcc else null,
            videoProbs = if (sawVideo) vpMax else null,
        )
    }

    private fun tensorToFloatArray(tensor: OnnxTensor): FloatArray {
        val fb = tensor.floatBuffer
        val copy = FloatArray(fb.remaining())
        fb.get(copy)
        return copy
    }
}
