package io.github.twtwilight.sponsorskipper.ui

import android.app.Activity
import android.app.AlertDialog
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.text.Editable
import android.text.TextWatcher
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import io.github.twtwilight.sponsorskipper.R

internal object SettingsSearchDialog {

    fun show(
        activity: Activity,
        entries: List<SearchEntry>,
        initialEnabledOnly: Boolean = false,
        onSelect: (SearchEntry) -> Unit,
    ) {
        val ui = UiToolkit(activity)
        var enabledOnly = initialEnabledOnly
        var query = ""

        lateinit var dialog: AlertDialog
        val listContainer = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
        }

        fun renderList() {
            listContainer.removeAllViews()
            val q = query.trim().lowercase()
            val filtered = entries.filter { item ->
                (!enabledOnly || item.enabled) &&
                    (q.isEmpty() ||
                        item.title.lowercase().contains(q) ||
                        item.summary.lowercase().contains(q) ||
                        item.section.lowercase().contains(q))
            }
            if (filtered.isEmpty()) {
                listContainer.addView(TextView(activity).apply {
                    text = activity.getString(R.string.search_empty)
                    textSize = 13f
                    setTextColor(ui.summaryColor)
                    gravity = Gravity.CENTER
                    setPadding(ui.dp(16), ui.dp(24), ui.dp(16), ui.dp(24))
                })
                return
            }

            filtered.forEachIndexed { idx, entry ->
                val row = LinearLayout(activity).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    setPadding(ui.dp(14), ui.dp(11), ui.dp(14), ui.dp(11))
                    isClickable = true
                    isFocusable = true
                    ui.applyRowRipple(this)
                    setOnClickListener {
                        dialog.dismiss()
                        onSelect(entry)
                    }
                    addView(
                        LinearLayout(activity).apply {
                            orientation = LinearLayout.VERTICAL
                            addView(TextView(activity).apply {
                                text = entry.title
                                textSize = 14.5f
                                setTextColor(ui.titleColor)
                            })
                            addView(TextView(activity).apply {
                                text = "${entry.section} · ${entry.summary}"
                                textSize = 12f
                                setTextColor(ui.summaryColor)
                                setPadding(0, ui.dp(2), 0, 0)
                            })
                        },
                        LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f),
                    )
                    if (entry.enabled) {
                        addView(ui.statusChip(
                            label = "已启用",
                            bgColor = ui.withAlpha(ui.accentPrimary, 0x22),
                            fgColor = ui.accentPrimary,
                        ))
                    }
                }
                listContainer.addView(row)
                if (idx != filtered.lastIndex) {
                    listContainer.addView(View(activity).apply {
                        setBackgroundColor(ui.dividerColor)
                        layoutParams = LinearLayout.LayoutParams(
                            ViewGroup.LayoutParams.MATCH_PARENT,
                            ui.dp(1).coerceAtLeast(1),
                        ).apply { marginStart = ui.dp(14) }
                    })
                }
            }
        }

        val input = EditText(activity).apply {
            hint = activity.getString(R.string.search_hint)
            setSingleLine(true)
            textSize = 14f
            setTextColor(ui.titleColor)
            setHintTextColor(ui.summaryColor)
            setPadding(ui.dp(12), ui.dp(10), ui.dp(12), ui.dp(10))
            background = GradientDrawable().apply {
                cornerRadius = ui.dpF(10f)
                setColor(ui.secondaryBtnBg)
            }
            addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
                override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
                override fun afterTextChanged(s: Editable?) {
                    query = s?.toString().orEmpty()
                    renderList()
                }
            })
        }

        lateinit var filterChip: TextView
        fun updateFilterChip() {
            val bg = if (enabledOnly) ui.accentPrimary else ui.secondaryBtnBg
            val fg = if (enabledOnly) ui.onAccentPrimary else ui.titleColor
            filterChip.text = if (enabledOnly) "仅已启用 ✓" else "仅已启用"
            filterChip.setTextColor(fg)
            ui.applyRoundedRipple(filterChip, bg, ui.dpF(12f), fg)
        }
        filterChip = TextView(activity).apply {
            textSize = 12f
            setTypeface(typeface, Typeface.BOLD)
            setPadding(ui.dp(12), ui.dp(6), ui.dp(12), ui.dp(6))
            isClickable = true
            isFocusable = true
            setOnClickListener {
                enabledOnly = !enabledOnly
                updateFilterChip()
                renderList()
            }
        }
        updateFilterChip()

        val root = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(ui.dp(16), ui.dp(14), ui.dp(16), ui.dp(8))
            addView(input, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
            addView(
                LinearLayout(activity).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    setPadding(0, ui.dp(10), 0, ui.dp(8))
                    addView(filterChip)
                },
            )
            addView(
                ScrollView(activity).apply {
                    addView(listContainer)
                },
                LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ui.dp(340)),
            )
        }

        renderList()
        dialog = AlertDialog.Builder(activity)
            .setTitle(R.string.settings_search_desc)
            .setView(root)
            .setNegativeButton(R.string.dialog_cancel, null)
            .create()
        dialog.show()
    }
}
