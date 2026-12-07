package io.github.twtwilight.sponsorskipper.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.ColorFilter
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.drawable.Drawable
import android.graphics.drawable.LayerDrawable
import android.util.AttributeSet
import android.view.View
import android.widget.AbsSeekBar
import android.widget.ProgressBar
import io.github.twtwilight.sponsorskipper.model.ExtensionSettings
import io.github.twtwilight.sponsorskipper.model.SkipAction
import io.github.twtwilight.sponsorskipper.model.SponsorSegment
import io.github.twtwilight.sponsorskipper.model.TimeRange
import java.lang.ref.WeakReference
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

    data class TimelineDrawState(
        val durationSec: Double,
        val segments: List<SponsorSegment>,
        val scannedRanges: List<TimeRange>,
        val settings: ExtensionSettings,
    )

    /**
     * Drawable wrapper installed directly onto Bilibili's `ProgressBar.progressDrawable` layers
     * (matching BBZQ's `SkipVideoAdMarkerDrawableWrapper` architecture):
     * - Draws inside the EXACT `Canvas` transform and `bounds` that `ProgressBar`/`LayerDrawable`
     *   uses for its own track, eliminating left/right padding or `thumbOffset` gaps.
     * - Renders scanned range on the `background` layer (under the pink played bar & TV thumb)
     *   and sponsor segments on the `progress` layer (over the played bar, still under the TV thumb).
     */
    class SponsorTrackDrawableWrapper(
        private val wrapped: Drawable,
        private val progressBarRef: WeakReference<ProgressBar>,
        private val drawScanned: Boolean,
        private val drawSegments: Boolean,
        private val stateProvider: (ProgressBar) -> TimelineDrawState?,
    ) : Drawable(), Drawable.Callback {

        private val rect = RectF()
        private val clipPath = Path()
        private val scannedPaint = Paint().apply {
            color = SCANNED_TRACK_COLOR
            style = Paint.Style.FILL
        }
        private val segmentPaint = Paint().apply {
            style = Paint.Style.FILL
        }

        init {
            wrapped.callback = this
        }

        override fun draw(canvas: Canvas) {
            wrapped.draw(canvas)

            val pb = progressBarRef.get() ?: return
            val state = stateProvider(pb) ?: return
            val dur = state.durationSec
            val settings = state.settings
            if (dur <= 0.0 || !settings.enabled || !settings.showSeekBarOverlay) return

            val b = bounds
            if (b.width() <= 4 || b.height() <= 0) return

            val trackLeft = b.left.toFloat()
            val trackRight = b.right.toFloat()
            val trackTop = b.top.toFloat()
            val trackBottom = b.bottom.toFloat()
            val trackWidth = trackRight - trackLeft
            if (trackWidth <= 4f || trackBottom <= trackTop) return

            // Bilibili's PlayerSeekWidget3 visually extends its rounded track caps by `thumbOffset`
            // on both sides of `bounds.left..bounds.right` while thumb center travels `0..trackWidth`.
            val capExt = if (pb is AbsSeekBar &&
                pb.thumbOffset > 0 &&
                pb.paddingLeft >= pb.thumbOffset &&
                pb.paddingRight >= pb.thumbOffset
            ) {
                pb.thumbOffset.toFloat()
            } else {
                0f
            }
            val fullLeft = trackLeft - capExt
            val fullRight = trackRight + capExt
            val isRtl = pb.layoutDirection == View.LAYOUT_DIRECTION_RTL
            val d = pb.resources.displayMetrics.density

            val saveCount = canvas.save()
            if (capExt > 0f) {
                val radius = (trackBottom - trackTop) / 2f
                clipPath.rewind()
                clipPath.addRoundRect(fullLeft, trackTop, fullRight, trackBottom, radius, radius, Path.Direction.CW)
                canvas.clipPath(clipPath)
            } else {
                canvas.clipRect(fullLeft, trackTop, fullRight, trackBottom)
            }

            if (drawScanned && settings.showScannedTrack && state.scannedRanges.isNotEmpty()) {
                for (range in state.scannedRanges) {
                    val f0 = (range.start / dur).coerceIn(0.0, 1.0).toFloat()
                    val f1 = (range.end / dur).coerceIn(0.0, 1.0).toFloat()
                    if (f1 <= f0) continue
                    val x0 = if (isRtl) {
                        if (f1 >= 0.999f) fullLeft else trackRight - f1 * trackWidth
                    } else {
                        if (f0 <= 0.001f) fullLeft else trackLeft + f0 * trackWidth
                    }
                    val x1 = if (isRtl) {
                        if (f0 <= 0.001f) fullRight else trackRight - f0 * trackWidth
                    } else {
                        if (f1 >= 0.999f) fullRight else trackLeft + f1 * trackWidth
                    }
                    rect.set(x0, trackTop, x1, trackBottom)
                    canvas.drawRect(rect, scannedPaint)
                }
            }

            if (drawSegments && state.segments.isNotEmpty()) {
                val minWidthPx = 2f * d
                val segs = state.segments
                val sorted = if (segs.size > 1) segs.sortedByDescending { it.end - it.start } else segs
                for (seg in sorted) {
                    if (settings.actionFor(seg.category) == SkipAction.DISABLED) continue
                    val f0 = (seg.start / dur).coerceIn(0.0, 1.0).toFloat()
                    val f1 = (seg.end / dur).coerceIn(0.0, 1.0).toFloat()
                    if (f1 <= f0) continue
                    val raw0 = if (isRtl) {
                        if (f1 >= 0.999f) fullLeft else trackRight - f1 * trackWidth
                    } else {
                        if (f0 <= 0.001f) fullLeft else trackLeft + f0 * trackWidth
                    }
                    val raw1 = if (isRtl) {
                        if (f0 <= 0.001f) fullRight else trackRight - f0 * trackWidth
                    } else {
                        if (f1 >= 0.999f) fullRight else trackLeft + f1 * trackWidth
                    }
                    val x0 = raw0.coerceIn(fullLeft, fullRight)
                    val x1 = max(x0 + minWidthPx, raw1).coerceAtMost(fullRight)
                    segmentPaint.color = (seg.category.colorInt and 0x00FFFFFF) or SEGMENT_ALPHA_BITS
                    rect.set(x0, trackTop, x1, trackBottom)
                    canvas.drawRect(rect, segmentPaint)
                }
            }

            canvas.restoreToCount(saveCount)
        }

        override fun setBounds(left: Int, top: Int, right: Int, bottom: Int) {
            super.setBounds(left, top, right, bottom)
            wrapped.setBounds(left, top, right, bottom)
        }

        override fun setBounds(bounds: Rect) {
            super.setBounds(bounds)
            wrapped.bounds = bounds
        }

        override fun setAlpha(alpha: Int) {
            wrapped.alpha = alpha
        }

        override fun setColorFilter(colorFilter: ColorFilter?) {
            wrapped.colorFilter = colorFilter
        }

        @Deprecated("Deprecated in Java")
        @Suppress("DEPRECATION")
        override fun getOpacity(): Int = PixelFormat.TRANSLUCENT

        override fun getIntrinsicWidth(): Int = wrapped.intrinsicWidth
        override fun getIntrinsicHeight(): Int = wrapped.intrinsicHeight
        override fun getPadding(padding: Rect): Boolean = wrapped.getPadding(padding)
        override fun isStateful(): Boolean = wrapped.isStateful
        override fun onStateChange(state: IntArray): Boolean = wrapped.setState(state)
        override fun onLevelChange(level: Int): Boolean = wrapped.setLevel(level)
        override fun onLayoutDirectionChanged(layoutDirection: Int): Boolean = wrapped.setLayoutDirection(layoutDirection)
        override fun invalidateDrawable(who: Drawable) = invalidateSelf()
        override fun scheduleDrawable(who: Drawable, what: Runnable, `when`: Long) = scheduleSelf(what, `when`)
        override fun unscheduleDrawable(who: Drawable, what: Runnable) = unscheduleSelf(what)
    }

    companion object {
        // Exact PC `content.css` constants:
        // .ssn-scanned-track { background-color: #7dd3fc; opacity: 0.28; border-radius: 0; }
        // .ssn-segment-bar   { min-width: 2px; opacity: 0.85; border-radius: 0; }
        private const val SCANNED_TRACK_COLOR = 0x477DD3FC // #7dd3fc @ 28% alpha
        private val SEGMENT_ALPHA_BITS = (255f * 0.85f).roundToInt().coerceIn(0, 255) shl 24

        /**
         * Installs `SponsorTrackDrawableWrapper` onto a Bilibili `ProgressBar`'s `progressDrawable`
         * if not already attached. Safe to call repeatedly from `ProgressBar.onDraw` (O(1) no-op
         * once wrapped) and coexists cleanly with BBZQ's `SkipVideoAdMarkerDrawableWrapper`.
         */
        fun ensureAttached(
            progressBar: ProgressBar,
            stateProvider: (ProgressBar) -> TimelineDrawState?,
        ): Boolean {
            val drawable = progressBar.progressDrawable ?: return false
            val weakBar = WeakReference(progressBar)
            if (drawable is LayerDrawable) {
                val count = drawable.numberOfLayers
                if (count <= 0) return false
                val bgIndex = (0 until count).firstOrNull { drawable.getId(it) == android.R.id.background } ?: 0
                val progIndex = (0 until count).firstOrNull { drawable.getId(it) == android.R.id.progress }
                    ?: (count - 1)

                var changed = false
                if (bgIndex == progIndex) {
                    val cur = drawable.getDrawable(bgIndex)
                    if (cur != null && cur !is SponsorTrackDrawableWrapper) {
                        val b = Rect(cur.bounds)
                        val wrapper = SponsorTrackDrawableWrapper(cur, weakBar, drawScanned = true, drawSegments = true, stateProvider = stateProvider)
                        if (!b.isEmpty) wrapper.bounds = b
                        drawable.setDrawable(bgIndex, wrapper)
                        changed = true
                    }
                } else {
                    val curBg = drawable.getDrawable(bgIndex)
                    if (curBg != null && curBg !is SponsorTrackDrawableWrapper) {
                        val b = Rect(curBg.bounds)
                        val wrapper = SponsorTrackDrawableWrapper(curBg, weakBar, drawScanned = true, drawSegments = false, stateProvider = stateProvider)
                        if (!b.isEmpty) wrapper.bounds = b
                        drawable.setDrawable(bgIndex, wrapper)
                        changed = true
                    }
                    val curProg = drawable.getDrawable(progIndex)
                    if (curProg != null && curProg !is SponsorTrackDrawableWrapper) {
                        val b = Rect(curProg.bounds)
                        val wrapper = SponsorTrackDrawableWrapper(curProg, weakBar, drawScanned = false, drawSegments = true, stateProvider = stateProvider)
                        if (!b.isEmpty) wrapper.bounds = b
                        drawable.setDrawable(progIndex, wrapper)
                        changed = true
                    }
                }
                if (changed) {
                    drawable.invalidateSelf()
                    progressBar.invalidate()
                }
                return true
            } else if (drawable !is SponsorTrackDrawableWrapper) {
                val b = Rect(drawable.bounds)
                val wrapper = SponsorTrackDrawableWrapper(drawable, weakBar, drawScanned = true, drawSegments = true, stateProvider = stateProvider)
                if (!b.isEmpty) wrapper.bounds = b
                progressBar.progressDrawable = wrapper
                progressBar.invalidate()
                return true
            }
            return true
        }
    }
}
