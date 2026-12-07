package io.github.twtwilight.sponsorskipper.ui

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.SeekBar
import android.widget.Switch
import android.widget.TextView
import io.github.twtwilight.sponsorskipper.R

/**
 * Reusable BBZQ-inspired UI primitives (cards, tinted icon tiles, pill chips, switches, sliders).
 */
internal enum class TileTone(val bgRes: Int, val iconRes: Int) {
    GENERAL(R.color.tile_general_background, R.color.tile_general_icon),
    PAGE(R.color.tile_page_background, R.color.tile_page_icon),
    ADVANCED(R.color.tile_advanced_background, R.color.tile_advanced_icon),
}

internal enum class RowBadge(
    val labelRes: Int,
    val textColorRes: Int,
    val bgColorRes: Int,
) {
    RESTART(R.string.badge_restart, R.color.badge_restart_text, R.color.badge_restart_background),
    LOCAL(R.string.badge_local, R.color.badge_info_text, R.color.badge_info_background),
}

internal data class SearchEntry(
    val key: String,
    val page: String,
    val section: String,
    val title: String,
    val summary: String,
    val enabled: Boolean = false,
)

internal class UiToolkit(val context: Context) {

    val pageBg: Int get() = context.getColor(R.color.page_background)
    val cardBg: Int get() = context.getColor(R.color.card_background)
    val toolbarBg: Int get() = context.getColor(R.color.toolbar_background)
    val titleColor: Int get() = context.getColor(R.color.title_text)
    val summaryColor: Int get() = context.getColor(R.color.summary_text)
    val sectionColor: Int get() = context.getColor(R.color.section_label)
    val dividerColor: Int get() = context.getColor(R.color.divider)
    val accentPrimary: Int get() = context.getColor(R.color.accent_primary)
    val onAccentPrimary: Int get() = context.getColor(R.color.on_accent_primary)
    val accentPink: Int get() = context.getColor(R.color.accent_pink)
    val secondaryBtnBg: Int get() = context.getColor(R.color.secondary_button_background)

    fun dp(value: Int): Int = (value * context.resources.displayMetrics.density).toInt()
    fun dpF(value: Float): Float = value * context.resources.displayMetrics.density

    fun withAlpha(color: Int, alpha: Int): Int =
        Color.argb(alpha, Color.red(color), Color.green(color), Color.blue(color))

    fun applyRowRipple(view: View) {
        val mask = GradientDrawable().apply { setColor(Color.WHITE) }
        view.background = RippleDrawable(ColorStateList.valueOf(withAlpha(summaryColor, 0x28)), null, mask)
    }

    fun applyRoundedRipple(
        view: View,
        fillColor: Int,
        cornerRadiusPx: Float,
        rippleBaseColor: Int = summaryColor,
    ) {
        val content = GradientDrawable().apply {
            cornerRadius = cornerRadiusPx
            setColor(fillColor)
        }
        val mask = GradientDrawable().apply {
            cornerRadius = cornerRadiusPx
            setColor(Color.WHITE)
        }
        view.background = RippleDrawable(
            ColorStateList.valueOf(withAlpha(rippleBaseColor, 0x33)),
            content,
            mask,
        )
    }

    fun toolbarRipple(baseColor: Int): RippleDrawable {
        val mask = GradientDrawable().apply {
            cornerRadius = dpF(8f)
            setColor(Color.WHITE)
        }
        return RippleDrawable(ColorStateList.valueOf(withAlpha(baseColor, 0x2C)), null, mask)
    }

    fun sectionLabel(text: String): TextView = TextView(context).apply {
        this.text = text
        textSize = 12f
        setTypeface(typeface, Typeface.BOLD)
        setTextColor(sectionColor)
        setPadding(dp(4), dp(14), dp(4), dp(8))
    }

    fun sectionCard(rows: List<View>): LinearLayout = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
        background = GradientDrawable().apply {
            cornerRadius = dpF(14f)
            setColor(cardBg)
        }
        clipToOutline = true
        rows.forEachIndexed { idx, row ->
            if (row.isClickable && row.background == null) applyRowRipple(row)
            addView(row)
            if (idx != rows.lastIndex) {
                addView(
                    View(context).apply {
                        setBackgroundColor(dividerColor)
                        layoutParams = LinearLayout.LayoutParams(
                            ViewGroup.LayoutParams.MATCH_PARENT,
                            dp(1).coerceAtLeast(1),
                        ).apply { marginStart = dp(16) }
                    },
                )
            }
        }
    }

    fun badgeView(badge: RowBadge): TextView = TextView(context).apply {
        text = context.getString(badge.labelRes)
        textSize = 10f
        setTypeface(typeface, Typeface.BOLD)
        setTextColor(context.getColor(badge.textColorRes))
        setPadding(dp(6), dp(1), dp(6), dp(1))
        background = GradientDrawable().apply {
            cornerRadius = dpF(6f)
            setColor(context.getColor(badge.bgColorRes))
        }
        layoutParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT,
            ViewGroup.LayoutParams.WRAP_CONTENT,
        ).apply { marginStart = dp(8) }
    }

    fun textColumn(
        title: String,
        summary: String,
        badges: List<RowBadge> = emptyList(),
        summaryOut: ((TextView) -> Unit)? = null,
    ): LinearLayout = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(0, 0, dp(12), 0)

        val titleView = TextView(context).apply {
            text = title
            textSize = 15f
            setTextColor(titleColor)
        }
        if (badges.isEmpty()) {
            addView(titleView)
        } else {
            addView(LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                addView(titleView)
                badges.forEach { addView(badgeView(it)) }
            })
        }
        if (summary.isNotBlank() || summaryOut != null) {
            val tv = TextView(context).apply {
                text = summary
                textSize = 12f
                setTextColor(summaryColor)
                setPadding(0, dp(3), 0, 0)
            }
            summaryOut?.invoke(tv)
            addView(tv)
        }
    }

    fun iconTile(iconRes: Int, tone: TileTone): ImageView = ImageView(context).apply {
        setImageResource(iconRes)
        setColorFilter(context.getColor(tone.iconRes))
        setPadding(dp(9), dp(9), dp(9), dp(9))
        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        background = GradientDrawable().apply {
            cornerRadius = dpF(12f)
            setColor(context.getColor(tone.bgRes))
        }
        layoutParams = LinearLayout.LayoutParams(dp(38), dp(38)).apply { marginEnd = dp(14) }
    }

    fun navigationRow(
        title: String,
        summary: String,
        iconRes: Int? = null,
        tone: TileTone = TileTone.PAGE,
        badges: List<RowBadge> = emptyList(),
        pillText: String? = null,
        onClick: () -> Unit,
    ): LinearLayout = LinearLayout(context).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        minimumHeight = dp(66)
        setPadding(dp(16), dp(12), dp(14), dp(12))
        isClickable = true
        isFocusable = true
        applyRowRipple(this)
        setOnClickListener { onClick() }

        if (iconRes != null) addView(iconTile(iconRes, tone))
        addView(
            textColumn(title, summary, badges),
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f),
        )
        if (!pillText.isNullOrBlank()) {
            addView(
                TextView(context).apply {
                    text = pillText
                    textSize = 11f
                    setTypeface(typeface, Typeface.BOLD)
                    setTextColor(accentPrimary)
                    gravity = Gravity.CENTER
                    setPadding(dp(8), dp(2), dp(8), dp(2))
                    background = GradientDrawable().apply {
                        cornerRadius = dpF(10f)
                        setColor(withAlpha(accentPrimary, 0x22))
                    }
                },
                LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                ).apply { marginEnd = dp(8) },
            )
        }
        addView(ImageView(context).apply {
            setImageResource(R.drawable.ic_chevron_right)
            setColorFilter(summaryColor)
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            layoutParams = LinearLayout.LayoutParams(dp(18), dp(18))
        })
    }

    fun switchRow(
        title: String,
        summary: String,
        checked: Boolean,
        badges: List<RowBadge> = emptyList(),
        enabled: Boolean = true,
        onToggle: (Boolean) -> Unit,
    ): LinearLayout {
        val sw = Switch(context).apply {
            isChecked = checked
            isEnabled = enabled
            setOnCheckedChangeListener { _, isChecked -> onToggle(isChecked) }
        }
        return LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(16), dp(14), dp(16), dp(14))
            isClickable = true
            isFocusable = true
            alpha = if (enabled) 1f else 0.48f
            applyRowRipple(this)
            setOnClickListener {
                if (sw.isEnabled) sw.toggle()
            }
            addView(
                textColumn(title, summary, badges),
                LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f),
            )
            addView(sw)
        }
    }

    fun infoRow(
        title: String,
        summary: String,
        onClick: (() -> Unit)? = null,
        summaryOut: ((TextView) -> Unit)? = null,
    ): LinearLayout = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(16), dp(14), dp(16), dp(14))
        addView(textColumn(title, summary, summaryOut = summaryOut))
        if (onClick != null) {
            isClickable = true
            isFocusable = true
            applyRowRipple(this)
            setOnClickListener { onClick() }
        }
    }

    fun sliderRow(
        title: String,
        initialSummary: String,
        max: Int,
        progress: Int,
        formatSummary: (Int) -> String,
        onChanged: (Int) -> Unit,
    ): LinearLayout {
        lateinit var summaryView: TextView
        val seekBar = SeekBar(context).apply {
            this.max = max
            this.progress = progress.coerceIn(0, max)
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(sb: SeekBar?, value: Int, fromUser: Boolean) {
                    summaryView.text = formatSummary(value)
                    if (fromUser) onChanged(value)
                }
                override fun onStartTrackingTouch(sb: SeekBar?) = Unit
                override fun onStopTrackingTouch(sb: SeekBar?) = Unit
            })
        }
        return LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(14), dp(16), dp(12))
            addView(TextView(context).apply {
                text = title
                textSize = 15f
                setTextColor(titleColor)
            })
            summaryView = TextView(context).apply {
                text = initialSummary
                textSize = 12f
                setTextColor(summaryColor)
                setPadding(0, dp(3), 0, dp(8))
            }
            addView(summaryView)
            addView(seekBar)
        }
    }

    fun statusChip(
        label: String,
        bgColor: Int,
        fgColor: Int,
        onClick: (() -> Unit)? = null,
    ): TextView = TextView(context).apply {
        text = label
        textSize = 11f
        setTypeface(typeface, Typeface.BOLD)
        setTextColor(fgColor)
        setPadding(dp(10), dp(4), dp(10), dp(4))
        if (onClick != null) {
            isClickable = true
            isFocusable = true
            applyRoundedRipple(this, bgColor, dpF(12f), fgColor)
            setOnClickListener { onClick() }
        } else {
            background = GradientDrawable().apply {
                cornerRadius = dpF(12f)
                setColor(bgColor)
            }
        }
    }

    fun pillButton(
        label: String,
        bgColor: Int,
        fgColor: Int,
        onClick: () -> Unit,
    ): TextView = TextView(context).apply {
        text = label
        textSize = 14.5f
        gravity = Gravity.CENTER
        setPadding(dp(16), 0, dp(16), 0)
        setTextColor(fgColor)
        setTypeface(typeface, Typeface.BOLD)
        isClickable = true
        isFocusable = true
        applyRoundedRipple(this, bgColor, dpF(22f), fgColor)
        setOnClickListener { onClick() }
    }
}
