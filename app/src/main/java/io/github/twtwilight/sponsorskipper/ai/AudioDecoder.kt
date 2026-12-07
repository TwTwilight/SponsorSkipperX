package io.github.twtwilight.sponsorskipper.ai

import android.media.AudioFormat
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.os.Build
import android.os.SystemClock
import android.util.Log
import io.github.twtwilight.sponsorskipper.core.KaldiFbank
import kotlinx.coroutines.CancellationException
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.nio.ByteOrder
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min

/**
 * Pure Android MediaExtractor + MediaCodec audio decoder to 16 kHz mono float32 PCM,
 * with resilient multi-profile Bilibili DASH audio downloading (eliminating CDN HTTP 403s).
 */
object AudioDecoder {

    private const val TAG = "SponsorSkipperX"
    private const val TARGET_RATE = KaldiFbank.SAMPLE_RATE
    private const val DEQUEUE_TIMEOUT_US = 2_000L

    private const val UA_BILI_MARKII = "Bilibili Freedoooooom/MarkII"
    private const val UA_BILIDROID = "Mozilla/5.0 BiliDroid/9.22.0 (bbcallen@gmail.com) os/android model/23049RAD8C mobi_app/android"
    private const val UA_CHROME = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"

    data class DecodedAudio(
        val pcm16k: FloatArray,
        val durationSec: Double,
        val sourceSampleRate: Int,
        val sourceChannels: Int,
        val mimeType: String,
    )

    data class StreamDecodeStats(
        val totalSamples: Int,
        val durationSec: Double,
        val trackDurationSec: Double,
        val sourceSampleRate: Int,
        val sourceChannels: Int,
        val mimeType: String,
    )

    private class FloatGrowBuffer(initialCapacity: Int = 16000 * 60) {
        private var buf = FloatArray(max(1024, initialCapacity))
        var size: Int = 0
            private set

        fun append(v: Float) {
            if (size >= buf.size) {
                val nextCap = max(buf.size + (buf.size ushr 1), size + 16384)
                buf = buf.copyOf(nextCap)
            }
            buf[size++] = v
        }

        fun toFloatArray(): FloatArray = buf.copyOf(size)
    }

    private class StreamingResampler(
        private var srcRate: Int,
        private val dstRate: Int = TARGET_RATE,
        private val emitSample: (Float) -> Unit,
    ) {
        private var ratio: Double = srcRate.toDouble() / dstRate.toDouble()
        private var srcPos: Double = 0.0
        private var hasPrev: Boolean = false
        private var prevSample: Float = 0f

        fun updateSrcRate(newRate: Int) {
            if (newRate > 0 && newRate != srcRate) {
                srcRate = newRate
                ratio = srcRate.toDouble() / dstRate.toDouble()
            }
        }

        fun pushMono(chunk: FloatArray, count: Int) {
            if (count <= 0) return
            if (srcRate == dstRate) {
                for (i in 0 until count) emitSample(chunk[i])
                return
            }
            var pos = srcPos
            while (pos < count - 1) {
                val idx0 = floor(pos).toInt()
                val frac = (pos - idx0).toFloat()
                val s0 = if (idx0 < 0) prevSample else chunk[idx0]
                val s1 = chunk[idx0 + 1]
                emitSample(s0 + (s1 - s0) * frac)
                pos += ratio
            }
            prevSample = chunk[count - 1]
            hasPrev = true
            srcPos = pos - count
        }

        fun flush() {
            if (srcRate != dstRate && hasPrev && srcPos < 0.0 && srcPos > -1.0) {
                emitSample(prevSample)
            }
        }
    }

    /**
     * Download a Bilibili DASH audio stream trying primary + backup URLs in reliability order
     * with multiple header profiles when a CDN node responds with HTTP 403.
     */
    fun downloadAudioWithFallback(
        urls: List<String>,
        destFile: File,
        headers: Map<String, String> = emptyMap(),
        maxBytes: Long = 64L * 1024L * 1024L,
        cancelFlag: AtomicBoolean? = null,
    ): File {
        val ordered = urls
            .map { it.trim() }
            .filter { it.startsWith("http://") || it.startsWith("https://") }
            .distinct()
            .sortedBy { urlPriority(it) }
        require(ordered.isNotEmpty()) { "No valid audio URLs provided" }

        val headerProfiles = buildHeaderProfiles(headers)
        var lastError: Throwable? = null

        for ((idx, candidate) in ordered.withIndex()) {
            if (cancelFlag?.get() == true) throw CancellationException("Download cancelled")
            val host = runCatching { URL(candidate).host }.getOrDefault("unknown")
            val t0 = SystemClock.elapsedRealtime()

            for ((pIdx, profile) in headerProfiles.withIndex()) {
                if (cancelFlag?.get() == true) throw CancellationException("Download cancelled")
                val attempt = runCatching {
                    downloadAudioToFile(candidate, destFile, profile, maxBytes, cancelFlag)
                    require(destFile.isFile && destFile.length() > 1024L) {
                        "Downloaded audio too small (${destFile.length()}B)"
                    }
                }
                if (attempt.isSuccess) {
                    val dt = SystemClock.elapsedRealtime() - t0
                    Log.i(TAG, "Audio URL #${idx + 1}/$host OK (profile#$pIdx, ${destFile.length()}B in ${dt}ms)")
                    return destFile
                }
                val err = attempt.exceptionOrNull()
                destFile.delete()
                if (err is CancellationException) throw err
                lastError = err
                // Only retry alternative header profiles on 403/401/400; move to next CDN on timeout/connection errors
                val msg = err?.message.orEmpty()
                if (!msg.contains("HTTP 403") && !msg.contains("HTTP 401") && !msg.contains("HTTP 400")) {
                    break
                }
            }
            val dt = SystemClock.elapsedRealtime() - t0
            Log.w(TAG, "Audio URL #${idx + 1}/$host failed in ${dt}ms: ${lastError?.message}")
        }

        throw IllegalStateException(
            "All ${ordered.size} audio stream URLs failed (last=${lastError?.message})",
            lastError,
        )
    }

    private fun buildHeaderProfiles(nativeHeaders: Map<String, String>): List<Map<String, String>> {
        val profiles = mutableListOf<Map<String, String>>()
        if (nativeHeaders.isNotEmpty()) {
            val p0 = LinkedHashMap<String, String>()
            p0.putAll(nativeHeaders)
            if (p0.keys.none { it.equals("User-Agent", true) }) {
                p0["User-Agent"] = UA_BILI_MARKII
            }
            profiles += p0
        }
        // Profile A: Classic Bilibili mobile player UA (no Referer)
        profiles += mapOf("User-Agent" to UA_BILI_MARKII)
        // Profile B: BiliDroid Android app UA + bilibili.com Referer
        profiles += mapOf(
            "User-Agent" to UA_BILIDROID,
            "Referer" to "https://www.bilibili.com/",
        )
        // Profile C: Web browser UA + Referer + Origin (required by certain upos/mcdn edge nodes)
        profiles += mapOf(
            "User-Agent" to UA_CHROME,
            "Referer" to "https://www.bilibili.com/",
            "Origin" to "https://www.bilibili.com",
        )
        return profiles
    }

    private fun urlPriority(url: String): Int {
        val low = url.lowercase()
        return when {
            low.contains("upos-") && !low.contains("mirrorakm") -> 0
            low.contains("bilivideo.com") && !low.contains("mcdn") -> 1
            low.contains("bilivideo.cn") && !low.contains("mcdn") -> 2
            low.contains("mcdn") || low.contains("szbdyd") -> 4
            else -> 3
        }
    }

    fun downloadAudioToFile(
        url: String,
        destFile: File,
        headers: Map<String, String> = emptyMap(),
        maxBytes: Long = 64L * 1024L * 1024L,
        cancelFlag: AtomicBoolean? = null,
    ): File {
        if (cancelFlag?.get() == true) throw CancellationException("Download cancelled")
        destFile.parentFile?.mkdirs()
        val conn = (URL(url).openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            connectTimeout = 4_500
            readTimeout = 10_000
            instanceFollowRedirects = true
            setRequestProperty("Accept", "*/*")
            setRequestProperty("Accept-Encoding", "identity")
            val ua = headers.entries.firstOrNull { it.key.equals("User-Agent", true) }?.value ?: UA_BILI_MARKII
            setRequestProperty("User-Agent", ua)
            for ((k, v) in headers) {
                if (!k.equals("User-Agent", true) && v.isNotBlank()) {
                    setRequestProperty(k, v)
                }
            }
        }
        try {
            val code = conn.responseCode
            if (code !in 200..299) {
                throw IllegalStateException("HTTP $code downloading audio stream")
            }
            conn.inputStream.use { input ->
                FileOutputStream(destFile).use { output ->
                    val buf = ByteArray(32 * 1024)
                    var total = 0L
                    while (true) {
                        if (cancelFlag?.get() == true) throw CancellationException("Download cancelled")
                        val n = input.read(buf)
                        if (n <= 0) break
                        output.write(buf, 0, n)
                        total += n
                        if (total > maxBytes) break
                    }
                }
            }
            return destFile
        } finally {
            conn.disconnect()
        }
    }

    fun decodeFileToMono16k(
        file: File,
        startSec: Double = 0.0,
        endSec: Double = Double.POSITIVE_INFINITY,
        cancelFlag: AtomicBoolean? = null,
    ): DecodedAudio {
        val outBuf = FloatGrowBuffer(16000 * 60)
        val stats = decodeFileStreaming16k(
            file = file,
            startSec = startSec,
            endSec = endSec,
            cancelFlag = cancelFlag,
            onPcmBlock = { block, count, _ ->
                for (i in 0 until count) outBuf.append(block[i])
            },
        )
        val pcm = outBuf.toFloatArray()
        return DecodedAudio(
            pcm16k = pcm,
            durationSec = pcm.size.toDouble() / TARGET_RATE.toDouble(),
            sourceSampleRate = stats.sourceSampleRate,
            sourceChannels = stats.sourceChannels,
            mimeType = stats.mimeType,
        )
    }

    /**
     * Streams decoded 16 kHz mono float32 PCM blocks incrementally as `MediaCodec` outputs frames,
     * allowing downstream SenseVoice encoding to start after the first ~36s instead of blocking
     * for the entire audio file to finish decoding.
     */
    fun decodeFileStreaming16k(
        file: File,
        startSec: Double = 0.0,
        endSec: Double = Double.POSITIVE_INFINITY,
        cancelFlag: AtomicBoolean? = null,
        onTrackDuration: ((trackDurationSec: Double) -> Unit)? = null,
        onPcmBlock: (samples: FloatArray, count: Int, decodeMsSoFar: Long) -> Unit,
    ): StreamDecodeStats {
        require(file.exists() && file.length() > 0L) {
            "Audio file missing or empty: ${file.absolutePath}"
        }

        val extractor = MediaExtractor()
        var codec: MediaCodec? = null
        try {
            extractor.setDataSource(file.absolutePath)
            var audioTrackIndex = -1
            var trackFormat: MediaFormat? = null
            for (i in 0 until extractor.trackCount) {
                val fmt = extractor.getTrackFormat(i)
                val mime = fmt.getString(MediaFormat.KEY_MIME) ?: continue
                if (mime.startsWith("audio/")) {
                    audioTrackIndex = i
                    trackFormat = fmt
                    break
                }
            }
            require(audioTrackIndex >= 0 && trackFormat != null) {
                "No audio track found in ${file.name}"
            }

            extractor.selectTrack(audioTrackIndex)
            val mime = trackFormat.getString(MediaFormat.KEY_MIME)!!
            var sampleRate = trackFormat.getInteger(MediaFormat.KEY_SAMPLE_RATE)
            var channelCount = trackFormat.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
            var pcmEncoding = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N &&
                trackFormat.containsKey(MediaFormat.KEY_PCM_ENCODING)
            ) {
                trackFormat.getInteger(MediaFormat.KEY_PCM_ENCODING)
            } else {
                AudioFormat.ENCODING_PCM_16BIT
            }

            val trackDurationUs = if (trackFormat.containsKey(MediaFormat.KEY_DURATION)) {
                trackFormat.getLong(MediaFormat.KEY_DURATION)
            } else {
                0L
            }
            val trackDurationSec = if (trackDurationUs > 0L) trackDurationUs / 1_000_000.0 else 0.0
            if (trackDurationSec > 0.0) {
                onTrackDuration?.invoke(trackDurationSec)
            }

            val hasEndLimit = endSec.isFinite()
            val startUs = max(0L, (startSec * 1_000_000.0).toLong())
            val endUs = if (hasEndLimit) (endSec * 1_000_000.0).toLong() else Long.MAX_VALUE
            if (startUs > 0L) {
                extractor.seekTo(startUs, MediaExtractor.SEEK_TO_PREVIOUS_SYNC)
            }

            val blockSize = 16000 // ~1.0s per callback batch
            val blockBuf = FloatArray(blockSize)
            var blockCount = 0
            var totalSamples = 0
            var decodeAccumMs = 0L

            fun flushBlock() {
                if (blockCount > 0) {
                    val c = blockCount
                    blockCount = 0
                    onPcmBlock(blockBuf, c, decodeAccumMs)
                }
            }

            val resampler = StreamingResampler(sampleRate, TARGET_RATE) { v ->
                blockBuf[blockCount++] = v
                totalSamples++
                if (blockCount >= blockSize) {
                    flushBlock()
                }
            }

            codec = MediaCodec.createDecoderByType(mime)
            codec.configure(trackFormat, null, null, 0)
            codec.start()

            val bufferInfo = MediaCodec.BufferInfo()
            var inputDone = false
            var outputDone = false
            var monoScratch = FloatArray(4096)

            while (!outputDone) {
                if (cancelFlag?.get() == true) throw CancellationException("Audio decode cancelled")
                val iterT0 = SystemClock.elapsedRealtime()
                if (!inputDone) {
                    var inIdx = codec.dequeueInputBuffer(DEQUEUE_TIMEOUT_US)
                    while (inIdx >= 0 && !inputDone) {
                        val inBuf = codec.getInputBuffer(inIdx)!!
                        val sampleSize = extractor.readSampleData(inBuf, 0)
                        if (sampleSize < 0) {
                            codec.queueInputBuffer(inIdx, 0, 0, 0L, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                            inputDone = true
                        } else {
                            val ptsUs = extractor.sampleTime
                            val flags = if (hasEndLimit && ptsUs > endUs + 500_000L) {
                                inputDone = true
                                MediaCodec.BUFFER_FLAG_END_OF_STREAM
                            } else {
                                0
                            }
                            codec.queueInputBuffer(inIdx, 0, sampleSize, ptsUs, flags)
                            extractor.advance()
                        }
                        if (!inputDone) {
                            inIdx = codec.dequeueInputBuffer(0L)
                        }
                    }
                }

                var outIdx = codec.dequeueOutputBuffer(bufferInfo, DEQUEUE_TIMEOUT_US)
                decodeAccumMs += SystemClock.elapsedRealtime() - iterT0
                while (outIdx >= 0 || outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    if (cancelFlag?.get() == true) throw CancellationException("Audio decode cancelled")
                    val frameT0 = SystemClock.elapsedRealtime()
                    when {
                        outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                            val newFmt = codec.outputFormat
                            if (newFmt.containsKey(MediaFormat.KEY_SAMPLE_RATE)) {
                                sampleRate = newFmt.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                                resampler.updateSrcRate(sampleRate)
                            }
                            if (newFmt.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) {
                                channelCount = newFmt.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
                            }
                            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N &&
                                newFmt.containsKey(MediaFormat.KEY_PCM_ENCODING)
                            ) {
                                pcmEncoding = newFmt.getInteger(MediaFormat.KEY_PCM_ENCODING)
                            }
                            decodeAccumMs += SystemClock.elapsedRealtime() - frameT0
                        }
                        outIdx >= 0 -> {
                            val outByteBuf = codec.getOutputBuffer(outIdx)
                            val ptsUs = bufferInfo.presentationTimeUs
                            val inWindow = (startUs == 0L || ptsUs >= startUs - 50_000L) &&
                                (!hasEndLimit || ptsUs <= endUs + 50_000L)

                            var numFrames = 0
                            if (outByteBuf != null && bufferInfo.size > 0 && inWindow) {
                                outByteBuf.position(bufferInfo.offset)
                                outByteBuf.limit(bufferInfo.offset + bufferInfo.size)
                                val ch = max(1, channelCount)
                                val invCh = 1.0f / ch.toFloat()

                                if (pcmEncoding == AudioFormat.ENCODING_PCM_FLOAT) {
                                    val fb = outByteBuf.slice().order(ByteOrder.LITTLE_ENDIAN).asFloatBuffer()
                                    numFrames = fb.remaining() / ch
                                    if (monoScratch.size < numFrames) monoScratch = FloatArray(numFrames)
                                    for (f in 0 until numFrames) {
                                        var sum = 0f
                                        for (c in 0 until ch) sum += fb.get()
                                        monoScratch[f] = sum * invCh
                                    }
                                } else {
                                    val sb = outByteBuf.slice().order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
                                    numFrames = sb.remaining() / ch
                                    if (monoScratch.size < numFrames) monoScratch = FloatArray(numFrames)
                                    val scale = invCh / 32768.0f
                                    for (f in 0 until numFrames) {
                                        var sum = 0f
                                        for (c in 0 until ch) sum += sb.get().toFloat()
                                        monoScratch[f] = sum * scale
                                    }
                                }
                            }

                            codec.releaseOutputBuffer(outIdx, false)
                            decodeAccumMs += SystemClock.elapsedRealtime() - frameT0

                            if (numFrames > 0) {
                                resampler.pushMono(monoScratch, numFrames)
                            }

                            if ((bufferInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                                outputDone = true
                                break
                            }
                        }
                    }
                    val nextT0 = SystemClock.elapsedRealtime()
                    outIdx = codec.dequeueOutputBuffer(bufferInfo, 0L)
                    decodeAccumMs += SystemClock.elapsedRealtime() - nextT0
                }
            }

            resampler.flush()
            flushBlock()
            val decodedDurSec = totalSamples.toDouble() / TARGET_RATE.toDouble()
            return StreamDecodeStats(
                totalSamples = totalSamples,
                durationSec = decodedDurSec,
                trackDurationSec = trackDurationSec,
                sourceSampleRate = sampleRate,
                sourceChannels = channelCount,
                mimeType = mime,
            )
        } finally {
            runCatching { codec?.stop() }
            runCatching { codec?.release() }
            runCatching { extractor.release() }
        }
    }
}
