package io.github.twtwilight.sponsorskipper.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.drawable.LayerDrawable
import android.util.AttributeSet
import android.view.View
import android.widget.ProgressBar
import io.github.twtwilight.sponsorskipper.model.ExtensionSettings
import io.github.twtwilight.sponsorskipper.model.SkipAction
import io.github.twtwilight.sponsorskipper.model.SponsorSegment
import io.github.twtwilight.sponsorskipper.model.TimeRange
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * 1:1 PC-aligned (`extension/public/content.css`) timeline renderer:
 *  - `.ssn-scanned-track`: `#7dd3fc` @ 0.28 opacity (`0x477DD3FC`), `border-radius: 0` (crisp flat rect)
 *  - `.ssn-segment-bar`: category colors @ 0.85 opacity (`0xD9`), `min-width: 2dp`, `border-radius: 0`,
 *    sorted longest-first so shorter overlapping segments render on top.
 *  - Aligns horizontally & vertically with Bilibili's exact `progressDrawable` track bounds on both
 *    expanded `SeekBar` (`PlayerSeekWidget3`, `StorySeekBar`) and collapsed slim bottom `ProgressBar`.
 */
class SponsorTimelineOverlayView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0,
) : View(context, attrs, defStyleAttr) {

    private var durationSec: Double = 0.0
    private var segments: List<SponsorSegment> = emptyList()
    private var scannedRanges: List<TimeRange> = emptyList()
    private var settings: ExtensionSettings = ExtensionSettings()
    private var barHeightPx: Float = dp(4f)
    private var drawBaseTrack: Boolean = true
    private var playheadFraction: Float = -1f

    private val baseTrackPaint = Paint().apply {
        color = 0x33FFFFFF
        style = Paint.Style.FILL
    }
    private val playedTrackPaint = Paint().apply {
        color = 0xFFFB7299.toInt()
        style = Paint.Style.FILL
    }
    private val scannedPaint = Paint().apply {
        color = SCANNED_TRACK_COLOR
        style = Paint.Style.FILL
    }
    private val segmentPaint = Paint().apply {
        style = Paint.Style.FILL
    }
    private val thumbPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFFFFFFFF.toInt()
        style = Paint.Style.FILL
    }
    private val rect = RectF()

    init {
        isClickable = false
        isFocusable = false
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
    }

    fun setBarHeightDp(heightDp: Float) {
        barHeightPx = dp(heightDp)
        invalidate()
    }

    fun setPlayheadFraction(fraction: Float) {
        playheadFraction = fraction.coerceIn(-1f, 1f)
        invalidate()
    }

    fun updateTimeline(
        durationSec: Double,
        segments: List<SponsorSegment>,
        scannedRanges: List<TimeRange> = emptyList(),
        settings: ExtensionSettings = this.settings,
    ) {
        this.durationSec = durationSec
        this.segments = segments
        this.scannedRanges = scannedRanges
        this.settings = settings
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = (width - paddingLeft - paddingRight).toFloat()
        if (w <= 2f) return

        val leftX = paddingLeft.toFloat()
        val centerY = paddingTop + (height - paddingTop - paddingBottom) / 2f
        val halfH = min(barHeightPx / 2f, (height - paddingTop - paddingBottom) / 2f)
        val topY = centerY - halfH
        val bottomY = centerY + halfH

        if (drawBaseTrack) {
            rect.set(leftX, topY, leftX + w, bottomY)
            canvas.drawRect(rect, baseTrackPaint)
        }

        if (playheadFraction in 0f..1f) {
            rect.set(leftX, topY, leftX + w * playheadFraction, bottomY)
            canvas.drawRect(rect, playedTrackPaint)
        }

        if (durationSec > 0.0 && settings.enabled && settings.showSeekBarOverlay) {
            if (settings.showScannedTrack) {
                for (range in scannedRanges) {
                    val f0 = (range.start / durationSec).coerceIn(0.0, 1.0).toFloat()
                    val f1 = (range.end / durationSec).coerceIn(0.0, 1.0).toFloat()
                    if (f1 <= f0) continue
                    rect.set(leftX + f0 * w, topY, leftX + f1 * w, bottomY)
                    canvas.drawRect(rect, scannedPaint)
                }
            }

            val minWidthPx = dp(2f)
            val sorted = if (segments.size > 1) segments.sortedByDescending { it.end - it.start } else segments
            for (seg in sorted) {
                if (settings.actionFor(seg.category) == SkipAction.DISABLED) continue
                val f0 = (seg.start / durationSec).coerceIn(0.0, 1.0).toFloat()
                val f1 = (seg.end / durationSec).coerceIn(0.0, 1.0).toFloat()
                if (f1 <= f0) continue
                val x0 = leftX + f0 * w
                val x1 = max(x0 + minWidthPx, leftX + f1 * w).coerceAtMost(leftX + w)
                segmentPaint.color = (seg.category.colorInt and 0x00FFFFFF) or SEGMENT_ALPHA_BITS
                rect.set(x0, topY, x1, bottomY)
                canvas.drawRect(rect, segmentPaint)
            }
        }

        if (playheadFraction in 0f..1f) {
            canvas.drawCircle(leftX + w * playheadFraction, centerY, dp(5f), thumbPaint)
        }
    }

    private fun dp(v: Float): Float = v * resources.displayMetrics.density

    companion object {
        // Exact PC `content.css` constants:
        // .ssn-scanned-track { background-color: #7dd3fc; opacity: 0.28; border-radius: 0; }
        // .ssn-segment-bar   { min-width: 2px; opacity: 0.85; border-radius: 0; }
        private const val SCANNED_TRACK_COLOR = 0x477DD3FC // #7dd3fc @ 28% alpha
        private val SEGMENT_ALPHA_BITS = (255f * 0.85f).roundToInt().coerceIn(0, 255) shl 24

        private val sharedScannedPaint = Paint().apply {
            color = SCANNED_TRACK_COLOR
            style = Paint.Style.FILL
        }
        private val sharedSegmentPaint = Paint().apply {
            style = Paint.Style.FILL
        }
        private val sharedRect = RectF()

        /**
         * Resolves the exact slim visual track rect inside a Bilibili `ProgressBar`/`SeekBar`
         * matching `ProgressBar.drawTrack()` coordinates (`paddingLeft + bounds.left`, etc.).
         */
        private fun resolveTrackBounds(progressBar: ProgressBar, out: RectF): Boolean {
            val viewW = progressBar.width
            val viewH = progressBar.height
            if (viewW <= 16 || viewH <= 0) return false

            val d = progressBar.resources.displayMetrics.density
            val maxThinTrackPx = (10f * d).roundToInt()

            val drawable = progressBar.progressDrawable
            val trackBounds: Rect? = when (drawable) {
                is LayerDrawable -> {
                    val bg = drawable.findDrawableByLayerId(android.R.id.background)
                        ?: drawable.findDrawableByLayerId(android.R.id.progress)
                        ?: if (drawable.numberOfLayers > 0) drawable.getDrawable(0) else null
                    bg?.bounds?.takeIf { it.width() > 16 && it.height() > 0 }
                        ?: drawable.bounds.takeIf { it.width() > 16 && it.height() > 0 }
                }
                else -> drawable?.bounds?.takeIf { it.width() > 16 && it.height() > 0 }
            }

            val leftX: Float
            val rightX: Float
            val topY: Float
            val bottomY: Float

            if (trackBounds != null) {
                leftX = progressBar.paddingLeft + trackBounds.left.toFloat()
                rightX = progressBar.paddingLeft + trackBounds.right.toFloat()
                if (trackBounds.height() in 1..maxThinTrackPx) {
                    topY = progressBar.paddingTop + trackBounds.top.toFloat()
                    bottomY = progressBar.paddingTop + trackBounds.bottom.toFloat()
                } else {
                    val centerY = progressBar.paddingTop + trackBounds.exactCenterY()
                    val halfH = min(1.5f * d, max(1f * d, trackBounds.height() / 2f))
                    topY = centerY - halfH
                    bottomY = centerY + halfH
                }
            } else {
                leftX = progressBar.paddingLeft.toFloat()
                rightX = (viewW - progressBar.paddingRight).toFloat()
                val contentH = max(0, viewH - progressBar.paddingTop - progressBar.paddingBottom)
                val centerY = progressBar.paddingTop + contentH / 2f
                val halfH = min(1.5f * d, max(1f * d, contentH / 2f))
                topY = centerY - halfH
                bottomY = centerY + halfH
            }

            if (rightX - leftX <= 16f || bottomY <= topY) return false
            out.set(leftX, topY, rightX, bottomY)
            return true
        }

        fun drawOnProgressBarCanvas(
            progressBar: ProgressBar,
            canvas: Canvas,
            durationSec: Double,
            segments: List<SponsorSegment>,
            scannedRanges: List<TimeRange>,
            settings: ExtensionSettings,
        ) {
            if (durationSec <= 0.0 || !settings.enabled || !settings.showSeekBarOverlay) return
            if (segments.isEmpty() && scannedRanges.isEmpty()) return

            if (!resolveTrackBounds(progressBar, sharedRect)) return
            val trackLeft = sharedRect.left
            val trackRight = sharedRect.right
            val trackTop = sharedRect.top
            val trackBottom = sharedRect.bottom
            val trackWidth = trackRight - trackLeft
            val isRtl = progressBar.layoutDirection == View.LAYOUT_DIRECTION_RTL
            val d = progressBar.resources.displayMetrics.density

            // 1. PC-aligned pale-blue scanned range (`#7dd3fc` @ 0.28 opacity, border-radius: 0)
            if (settings.showScannedTrack) {
                for (range in scannedRanges) {
                    val f0 = (range.start / durationSec).coerceIn(0.0, 1.0).toFloat()
                    val f1 = (range.end / durationSec).coerceIn(0.0, 1.0).toFloat()
                    if (f1 <= f0) continue
                    val x0 = if (isRtl) trackRight - f1 * trackWidth else trackLeft + f0 * trackWidth
                    val x1 = if (isRtl) trackRight - f0 * trackWidth else trackLeft + f1 * trackWidth
                    sharedRect.set(x0, trackTop, x1, trackBottom)
                    canvas.drawRect(sharedRect, sharedScannedPaint)
                }
            }

            // 2. PC-aligned category colored segments (0.85 opacity, min-width: 2dp, border-radius: 0, longest-first)
            val minWidthPx = 2f * d
            val sorted = if (segments.size > 1) segments.sortedByDescending { it.end - it.start } else segments
            for (seg in sorted) {
                if (settings.actionFor(seg.category) == SkipAction.DISABLED) continue
                val f0 = (seg.start / durationSec).coerceIn(0.0, 1.0).toFloat()
                val f1 = (seg.end / durationSec).coerceIn(0.0, 1.0).toFloat()
                if (f1 <= f0) continue
                val raw0 = if (isRtl) trackRight - f1 * trackWidth else trackLeft + f0 * trackWidth
                val raw1 = if (isRtl) trackRight - f0 * trackWidth else trackLeft + f1 * trackWidth
                val x0 = raw0.coerceIn(trackLeft, trackRight)
                val x1 = max(x0 + minWidthPx, raw1).coerceAtMost(trackRight)
                sharedSegmentPaint.color = (seg.category.colorInt and 0x00FFFFFF) or SEGMENT_ALPHA_BITS
                sharedRect.set(x0, trackTop, x1, trackBottom)
                canvas.drawRect(sharedRect, sharedSegmentPaint)
            }
        }
    }
}
