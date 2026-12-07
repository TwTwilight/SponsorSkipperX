package io.github.twtwilight.sponsorskipper.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.StateListDrawable
import android.os.Handler
import android.os.Looper
import android.text.TextUtils
import android.util.AttributeSet
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.widget.LinearLayout
import android.widget.TextView
import io.github.twtwilight.sponsorskipper.model.SponsorSegment
import kotlin.math.roundToInt

/**
 * Compact flat SkipNotice bar anchored over Bilibili's video player float layer.
 */
class SponsorOverlayToast @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0,
) : LinearLayout(context, attrs, defStyleAttr) {

    enum class NoticeKind {
        SKIPPED,
        UNDONE,
        PENDING,
    }

    private val handler = Handler(Looper.getMainLooper())
    private var countdownRunnable: Runnable? = null
    private var remainingSec: Int = 0
    private var currentKind: NoticeKind? = null
    private var currentSegmentId: String? = null

    private val iconView: ShieldSkipIconView
    private val titleView: TextView
    private val dividerView: View
    private val actionBtn: TextView
    private val countdownView: TextView
    private val closeBtn: TextView

    init {
        orientation = HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        minimumHeight = dp(34)
        setPadding(dp(10), dp(5), dp(6), dp(5))
        elevation = 0f
        outlineProvider = null
        isClickable = true
        isFocusable = false

        background = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dpF(8f)
            setColor(0xE81C1C1C.toInt())
        }

        iconView = ShieldSkipIconView(context).apply {
            layoutParams = LayoutParams(dp(16), dp(16)).apply { marginEnd = dp(6) }
        }
        addView(iconView)

        titleView = TextView(context).apply {
            layoutParams = LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT)
            maxWidth = dp(170)
            setTextColor(0xFFEBEBEB.toInt())
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            paint.isFakeBoldText = true
        }
        addView(titleView)

        dividerView = View(context).apply {
            layoutParams = LayoutParams(dp(1), dp(14)).apply {
                marginStart = dp(8)
                marginEnd = dp(4)
            }
            setBackgroundColor(0x66FFFFFF)
        }
        addView(dividerView)

        actionBtn = TextView(context).apply {
            layoutParams = LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT)
            setPadding(dp(6), dp(3), dp(6), dp(3))
            setTextColor(0xFFFB7299.toInt())
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            paint.isFakeBoldText = true
            maxLines = 1
            background = makeFlatHoverBackground()
        }
        addView(actionBtn)

        countdownView = TextView(context).apply {
            layoutParams = LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT).apply {
                marginStart = dp(4)
            }
            setPadding(dp(5), dp(1), dp(5), dp(1))
            setTextColor(0xFFD0D0D0.toInt())
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dpF(5f)
                setColor(0x22FFFFFF)
            }
            visibility = GONE
        }
        addView(countdownView)

        closeBtn = TextView(context).apply {
            layoutParams = LayoutParams(dp(24), dp(24)).apply { marginStart = dp(2) }
            gravity = Gravity.CENTER
            text = "×"
            setTextColor(0xB3EBEBEB.toInt())
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
            background = makeFlatHoverBackground()
            setOnClickListener { hide() }
        }
        addView(closeBtn)

        visibility = GONE
    }

    fun getCurrentNoticeKind(): NoticeKind? = if (visibility == VISIBLE) currentKind else null

    fun showAutoSkipNotice(
        segments: List<SponsorSegment>,
        durationSec: Int = 4,
        onUndo: () -> Unit,
        onReskip: (() -> Unit)? = null,
    ) {
        cancelTimers()
        val first = segments.firstOrNull() ?: return
        val catLabel = segments.map { it.category.shortNameZh }.distinct().joinToString(" + ")

        currentKind = NoticeKind.SKIPPED
        currentSegmentId = first.id
        iconView.setIconColor(first.category.colorInt)
        titleView.text = "$catLabel 已跳过"
        actionBtn.text = "取消跳过"
        actionBtn.setOnClickListener {
            cancelTimers()
            onUndo()
            if (onReskip != null) {
                showUndoneNotice(segments, onReskip)
            } else {
                hide()
            }
        }
        closeBtn.setOnClickListener { hide() }

        remainingSec = durationSec.coerceIn(1, 15)
        countdownView.text = "${remainingSec}s"
        countdownView.visibility = VISIBLE
        visibility = VISIBLE
        alpha = 0.88f

        val tick = object : Runnable {
            override fun run() {
                remainingSec--
                if (remainingSec <= 0) {
                    hide()
                } else {
                    countdownView.text = "${remainingSec}s"
                    handler.postDelayed(this, 1000L)
                }
            }
        }
        countdownRunnable = tick
        handler.postDelayed(tick, 1000L)
    }

    private fun showUndoneNotice(
        segments: List<SponsorSegment>,
        onReskip: () -> Unit,
    ) {
        cancelTimers()
        val first = segments.firstOrNull() ?: return
        val catLabel = segments.map { it.category.shortNameZh }.distinct().joinToString(" + ")

        currentKind = NoticeKind.UNDONE
        currentSegmentId = first.id
        iconView.setIconColor(first.category.colorInt)
        titleView.text = "跳过 $catLabel？"
        actionBtn.text = "重新跳过"
        actionBtn.setOnClickListener {
            cancelTimers()
            onReskip()
            hide()
        }
        closeBtn.setOnClickListener { hide() }
        countdownView.visibility = GONE
        visibility = VISIBLE
        alpha = 1f
    }

    fun showManualPrompt(
        segment: SponsorSegment,
        onSkip: () -> Unit,
        onDismiss: () -> Unit,
    ) {
        cancelTimers()
        currentKind = NoticeKind.PENDING
        currentSegmentId = segment.id
        iconView.setIconColor(segment.category.colorInt)
        titleView.text = "跳过 ${segment.category.shortNameZh}？"
        actionBtn.text = "跳过"
        actionBtn.setOnClickListener {
            cancelTimers()
            onSkip()
            hide()
        }
        closeBtn.setOnClickListener {
            cancelTimers()
            onDismiss()
            hide()
        }
        countdownView.visibility = GONE
        visibility = VISIBLE
        alpha = 1f
    }

    fun hide() {
        cancelTimers()
        currentKind = null
        currentSegmentId = null
        visibility = GONE
    }

    private fun cancelTimers() {
        countdownRunnable?.let { handler.removeCallbacks(it) }
        countdownRunnable = null
    }

    private fun makeFlatHoverBackground(): StateListDrawable {
        val pressed = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dpF(5f)
            setColor(0x33EBEBEB)
        }
        val idle = GradientDrawable().apply { setColor(Color.TRANSPARENT) }
        return StateListDrawable().apply {
            addState(intArrayOf(android.R.attr.state_pressed), pressed)
            addState(intArrayOf(), idle)
        }
    }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).roundToInt()
    private fun dpF(v: Float): Float = v * resources.displayMetrics.density

    private class ShieldSkipIconView(context: Context) : View(context) {
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
            color = 0xFF00D400.toInt()
        }
        private val path = Path().apply { fillType = Path.FillType.EVEN_ODD }

        fun setIconColor(color: Int) {
            if (paint.color != color) {
                paint.color = color
                invalidate()
            }
        }

        override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
            super.onSizeChanged(w, h, oldw, oldh)
            val sx = w / 24f
            val sy = h / 24f
            path.reset()
            path.moveTo(12f * sx, 2f * sy)
            path.lineTo(4f * sx, 5.4f * sy)
            path.lineTo(4f * sx, 11.2f * sy)
            path.cubicTo(4f * sx, 16.4f * sy, 7.4f * sx, 21.1f * sy, 12f * sx, 22.5f * sy)
            path.cubicTo(16.6f * sx, 21.1f * sy, 20f * sx, 16.4f * sy, 20f * sx, 11.2f * sy)
            path.lineTo(20f * sx, 5.4f * sy)
            path.close()
            path.moveTo(8.5f * sx, 8.2f * sy)
            path.lineTo(13.3f * sx, 11.5f * sy)
            path.lineTo(8.5f * sx, 14.8f * sy)
            path.close()
            path.addRect(14.2f * sx, 8.2f * sy, 15.8f * sx, 14.8f * sy, Path.Direction.CW)
        }

        override fun onDraw(canvas: Canvas) {
            canvas.drawPath(path, paint)
        }
    }
}
