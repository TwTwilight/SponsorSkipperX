package io.github.twtwilight.sponsorskipper.ui

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.app.Activity
import android.app.AlertDialog
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Color
import android.graphics.Rect
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.OpenableColumns
import android.text.TextUtils
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.view.ViewTreeObserver
import android.view.Window
import android.view.WindowInsets
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import android.window.OnBackInvokedCallback
import android.window.OnBackInvokedDispatcher
import io.github.twtwilight.sponsorskipper.BuildConfig
import io.github.twtwilight.sponsorskipper.R
import io.github.twtwilight.sponsorskipper.ai.ModelLocator
import io.github.twtwilight.sponsorskipper.ai.OnnxSponsorEngine
import io.github.twtwilight.sponsorskipper.core.FormatUtils
import io.github.twtwilight.sponsorskipper.dexkit.BiliDexFinder
import io.github.twtwilight.sponsorskipper.ipc.SettingsRepository
import io.github.twtwilight.sponsorskipper.model.ExtensionSettings
import io.github.twtwilight.sponsorskipper.model.HookHealthReport
import io.github.twtwilight.sponsorskipper.model.SegmentCategory
import io.github.twtwilight.sponsorskipper.model.SkipAction
import io.github.twtwilight.sponsorskipper.model.SponsorSegment
import io.github.twtwilight.sponsorskipper.model.TimeRange
import io.github.twtwilight.sponsorskipper.util.HostUtils
import io.github.twtwilight.sponsorskipper.xposed.ModuleStatus
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.abs
import kotlin.math.roundToInt

class SettingsActivity : Activity() {

    companion object {
        const val EXTRA_PAGE = "settings_page"
        const val EXTRA_AUTO_SELFTEST = "auto_selftest"
        const val EXTRA_TEST_AUDIO_PATH = "test_audio_path"

        const val PAGE_ROOT = "root"
        const val PAGE_RULES = "rules"
        const val PAGE_TUNE = "tune"
        const val PAGE_OVERLAY = "overlay"
        const val PAGE_MODEL = "model"
        const val PAGE_CACHE = "cache"
        const val PAGE_ABOUT = "about"

        const val REPO_URL = "https://github.com/TwTwilight/SponsorSkipperX"

        private const val KEY_PAGE_STACK = "ssx_page_stack"
        private const val REQ_IMPORT_MODEL = 0x4101
        private const val REQ_PICK_AUDIO = 0x4102
        private const val REQ_EXPORT_CONFIG = 0x4103
        private const val REQ_IMPORT_CONFIG = 0x4104
    }

    private lateinit var ui: UiToolkit
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)

    private var settings = ExtensionSettings()
    private val pageStack = ArrayDeque<String>()
    private val pageScrollY = mutableMapOf<String, Int>()
    private var currentPage: String = PAGE_ROOT

    private lateinit var toolbarTitleView: TextView
    private lateinit var backButtonView: TextView
    private lateinit var contentContainer: FrameLayout
    private var currentBottomInset = 0
    private var toolbarBaseTop = 0

    private var backInvokedCallback: OnBackInvokedCallback? = null
    private var backCallbackRegistered = false
    private var hostSyncReceiverRegistered = false
    private val hostSyncReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (isFinishing || isDestroyed) return
            if (currentPage == PAGE_ROOT || currentPage == PAGE_CACHE) {
                renderPage(currentPage)
            }
        }
    }

    // Search highlight state
    private val rowByKey = mutableMapOf<String, View>()
    private var pendingHighlightKey: String? = null
    private var highlightView: View? = null
    private var highlightDrawable: GradientDrawable? = null
    private var highlightAnimator: ValueAnimator? = null

    // Self-test state persisted across page switches
    private var selfTestRunning = false
    private var selfTestProgress = 0
    private var selfTestStatus = "就绪 · 可选择任意音频或运行本地诊断"
    private var selfTestMetrics = ""
    private var selfTestReport: OnnxSponsorEngine.InferenceReport? = null
    private var dexDiagResult: BiliDexFinder.SelfDiagnosticResult? = null

    // Active self-test views on PAGE_MODEL (nullable when on other pages)
    private var modelProgressBar: ProgressBar? = null
    private var modelStatusText: TextView? = null
    private var modelMetricsText: TextView? = null
    private var modelTimelineView: SponsorTimelineOverlayView? = null
    private var modelSegmentsBox: LinearLayout? = null
    private var modelTestBtn: TextView? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        requestWindowFeature(Window.FEATURE_NO_TITLE)
        ui = UiToolkit(this)
        SettingsRepository.applyHostSnapshotBundle(this, intent?.extras)
        settings = SettingsRepository.loadSettings(this)
        SettingsRepository.saveSettings(this, settings)
        registerSyncReceiver()

        if (savedInstanceState != null) {
            savedInstanceState.getStringArrayList(KEY_PAGE_STACK)?.forEach { pageStack.addLast(it) }
        }
        val initialPage = pageStack.lastOrNull() ?: intent.getStringExtra(EXTRA_PAGE) ?: PAGE_ROOT
        if (pageStack.isEmpty()) pageStack.addLast(initialPage)

        val toolbar = createToolbar(initialPage)
        contentContainer = FrameLayout(this)

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(ui.pageBg)
            addView(toolbar)
            addView(
                contentContainer,
                LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.MATCH_PARENT,
                ),
            )
        }
        setContentView(root)
        renderPage(initialPage)
        applyWindowInsets(root, toolbar)
        updateBackCallback()
        runDexSelfDiagnosticAsync()
        handleLaunchIntent(intent)
    }

    override fun onResume() {
        super.onResume()
        settings = SettingsRepository.loadSettings(this)
        requestHostStateSync()
        if (currentPage == PAGE_ROOT || currentPage == PAGE_CACHE) {
            renderPage(currentPage)
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        SettingsRepository.applyHostSnapshotBundle(this, intent.extras)
        handleLaunchIntent(intent)
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        saveCurrentScrollY()
        outState.putStringArrayList(KEY_PAGE_STACK, ArrayList(pageStack))
    }

    override fun onDestroy() {
        unregisterBackCallback()
        if (hostSyncReceiverRegistered) {
            runCatching { unregisterReceiver(hostSyncReceiver) }
            hostSyncReceiverRegistered = false
        }
        clearHighlight()
        scope.cancel()
        super.onDestroy()
    }

    private fun registerSyncReceiver() {
        if (hostSyncReceiverRegistered) return
        val filter = IntentFilter(SettingsRepository.ACTION_HOST_STATE_SYNCED)
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                registerReceiver(hostSyncReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
            } else {
                registerReceiver(hostSyncReceiver, filter)
            }
            hostSyncReceiverRegistered = true
        }
    }

    private fun requestHostStateSync() {
        for (pkg in HostUtils.SUPPORTED_PACKAGES) {
            runCatching {
                sendBroadcast(Intent(SettingsRepository.ACTION_REQUEST_HOST_SYNC).setPackage(pkg))
            }
        }
    }

    private fun handleLaunchIntent(intent: Intent?) {
        if (intent == null) return
        val requestedPage = intent.getStringExtra(EXTRA_PAGE)
        if (!requestedPage.isNullOrBlank()) {
            if (requestedPage == PAGE_ROOT) {
                pageStack.clear()
                pageStack.addLast(PAGE_ROOT)
                renderPage(PAGE_ROOT)
            } else if (requestedPage != currentPage) {
                navigateTo(requestedPage)
            }
        }
        if (intent.getBooleanExtra(EXTRA_AUTO_SELFTEST, false)) {
            navigateTo(PAGE_MODEL)
            val path = intent.getStringExtra(EXTRA_TEST_AUDIO_PATH)
            val file = path?.let { File(it) }?.takeIf { it.isFile }
            if (file != null) {
                runSelfTestOnFile(file)
            } else {
                runSyntheticSelfTest()
            }
        }
    }

    // ── Toolbar & Navigation ─────────────────────────────────────────────────

    private fun createToolbar(initialPage: String): LinearLayout = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        setBackgroundColor(ui.toolbarBg)
        setPadding(ui.dp(16), ui.dp(14), ui.dp(12), ui.dp(14))
        elevation = ui.dpF(2f)

        backButtonView = TextView(this@SettingsActivity).apply {
            text = "←"
            textSize = 22f
            setTextColor(ui.titleColor)
            isClickable = true
            isFocusable = true
            background = ui.toolbarRipple(ui.titleColor)
            setPadding(ui.dp(4), ui.dp(2), ui.dp(10), ui.dp(2))
            visibility = if (pageStack.size > 1) View.VISIBLE else View.GONE
            setOnClickListener { navigateBack() }
        }
        addView(backButtonView)

        toolbarTitleView = TextView(this@SettingsActivity).apply {
            text = pageTitle(initialPage)
            textSize = 19f
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(ui.titleColor)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        addView(toolbarTitleView, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))

        addView(ImageView(this@SettingsActivity).apply {
            setImageResource(R.drawable.ic_search)
            setColorFilter(ui.titleColor)
            contentDescription = getString(R.string.settings_search_desc)
            isClickable = true
            isFocusable = true
            background = ui.toolbarRipple(ui.titleColor)
            setPadding(ui.dp(8), ui.dp(6), ui.dp(8), ui.dp(6))
            setOnClickListener { openSearchDialog(initialEnabledOnly = false) }
        })

        addView(TextView(this@SettingsActivity).apply {
            text = getString(R.string.toolbar_restart_bili)
            textSize = 14.5f
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(ui.accentPink)
            isClickable = true
            isFocusable = true
            background = ui.toolbarRipple(ui.accentPink)
            setPadding(ui.dp(10), ui.dp(6), ui.dp(10), ui.dp(6))
            setOnClickListener {
                HostUtils.showRestartBilibiliDialog(
                    this@SettingsActivity,
                    SettingsRepository.loadHookHealth(this@SettingsActivity)?.targetPackage,
                )
            }
        })
    }

    private fun pageTitle(page: String): String = when (page) {
        PAGE_RULES -> getString(R.string.cat_rules_title)
        PAGE_TUNE -> getString(R.string.cat_tune_title)
        PAGE_OVERLAY -> getString(R.string.cat_overlay_title)
        PAGE_MODEL -> getString(R.string.cat_model_title)
        PAGE_CACHE -> getString(R.string.cat_cache_title)
        PAGE_ABOUT -> getString(R.string.cat_about_title)
        else -> getString(R.string.settings_title)
    }

    private fun navigateTo(page: String) {
        if (pageStack.lastOrNull() == page) return
        saveCurrentScrollY()
        pageStack.addLast(page)
        renderPage(page)
    }

    private fun navigateBack() {
        if (pageStack.size <= 1) {
            finish()
            return
        }
        saveCurrentScrollY()
        pageStack.removeLast()
        renderPage(pageStack.last())
    }

    private fun saveCurrentScrollY() {
        val sv = contentContainer.getChildAt(0) as? ScrollView ?: return
        pageScrollY[currentPage] = sv.scrollY
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (event.keyCode == KeyEvent.KEYCODE_BACK && event.action == KeyEvent.ACTION_UP && pageStack.size > 1) {
            navigateBack()
            return true
        }
        return super.dispatchKeyEvent(event)
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        if (pageStack.size > 1) navigateBack() else finish()
    }

    private fun updateBackCallback() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return
        val need = pageStack.size > 1
        if (need && !backCallbackRegistered) {
            if (backInvokedCallback == null) {
                backInvokedCallback = OnBackInvokedCallback { navigateBack() }
            }
            onBackInvokedDispatcher.registerOnBackInvokedCallback(
                OnBackInvokedDispatcher.PRIORITY_DEFAULT,
                backInvokedCallback!!,
            )
            backCallbackRegistered = true
        } else if (!need && backCallbackRegistered) {
            unregisterBackCallback()
        }
    }

    private fun unregisterBackCallback() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU && backCallbackRegistered) {
            backInvokedCallback?.let { onBackInvokedDispatcher.unregisterOnBackInvokedCallback(it) }
            backCallbackRegistered = false
        }
    }

    private fun renderPage(page: String) {
        currentPage = page
        clearHighlight()
        rowByKey.clear()
        modelProgressBar = null
        modelStatusText = null
        modelMetricsText = null
        modelTimelineView = null
        modelSegmentsBox = null
        modelTestBtn = null

        toolbarTitleView.text = pageTitle(page)
        backButtonView.visibility = if (pageStack.size > 1) View.VISIBLE else View.GONE
        updateBackCallback()

        val pageRoot = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(ui.pageBg)
            setPadding(ui.dp(12), ui.dp(12), ui.dp(12), ui.dp(28) + currentBottomInset)
        }

        when (page) {
            PAGE_ROOT -> buildRootPage(pageRoot)
            PAGE_RULES -> buildRulesPage(pageRoot)
            PAGE_TUNE -> buildTunePage(pageRoot)
            PAGE_OVERLAY -> buildOverlayPage(pageRoot)
            PAGE_MODEL -> buildModelPage(pageRoot)
            PAGE_CACHE -> buildCachePage(pageRoot)
            PAGE_ABOUT -> buildAboutPage(pageRoot)
        }

        val scrollView = ScrollView(this).apply {
            setBackgroundColor(ui.pageBg)
            overScrollMode = View.OVER_SCROLL_IF_CONTENT_SCROLLS
            addView(
                pageRoot,
                ViewGroup.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                ),
            )
        }
        contentContainer.removeAllViews()
        contentContainer.addView(
            scrollView,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
            ),
        )

        val savedY = pageScrollY[page] ?: 0
        scrollView.viewTreeObserver.addOnGlobalLayoutListener(object : ViewTreeObserver.OnGlobalLayoutListener {
            override fun onGlobalLayout() {
                scrollView.viewTreeObserver.removeOnGlobalLayoutListener(this)
                if (contentContainer.getChildAt(0) !== scrollView) return
                scrollView.scrollTo(0, savedY)
                revealPendingHighlight(scrollView)
            }
        })
    }

    private fun updateSettings(transform: (ExtensionSettings) -> ExtensionSettings) {
        settings = transform(settings)
        SettingsRepository.saveSettings(this, settings)
    }

    // ── PAGE_ROOT (BBZQ Hero Card + Stats + Grouped Navigation Cards) ────────

    private fun buildRootPage(root: LinearLayout) {
        root.addView(createHeroStatusCard())
        root.addView(createStatsStripCard())

        root.addView(ui.sectionLabel(getString(R.string.section_core)))
        root.addView(
            ui.sectionCard(
                listOf(
                    ui.navigationRow(
                        title = getString(R.string.cat_rules_title),
                        summary = getString(R.string.cat_rules_summary),
                        iconRes = R.drawable.ic_category_rules,
                        tone = TileTone.PAGE,
                        pillText = if (settings.enabled) "${settings.activeRuleCount()}/5" else "已暂停",
                    ) { navigateTo(PAGE_RULES) },
                    ui.navigationRow(
                        title = getString(R.string.cat_tune_title),
                        summary = "恰饭 ${(settings.sponsorThreshold * 100).roundToInt()}% · 其他 ${(settings.otherThreshold * 100).roundToInt()}%",
                        iconRes = R.drawable.ic_category_tune,
                        tone = TileTone.GENERAL,
                    ) { navigateTo(PAGE_TUNE) },
                    ui.navigationRow(
                        title = getString(R.string.cat_overlay_title),
                        summary = getString(R.string.cat_overlay_summary),
                        iconRes = R.drawable.ic_category_playback,
                        tone = TileTone.PAGE,
                    ) { navigateTo(PAGE_OVERLAY) },
                ),
            ),
        )

        root.addView(ui.sectionLabel(getString(R.string.section_engine)))
        val probe = ModelLocator.probeBundle(this)
        val modelSummary = if (probe.ready) {
            "${probe.source.labelZh} · ${FormatUtils.formatBytes(probe.totalBytes)}"
        } else {
            getString(R.string.cat_model_summary)
        }
        val health = SettingsRepository.loadHookHealth(this)
        val cacheSummary = if (health != null) {
            "DexKit ${health.dexKitVersion} · 命中 ${health.matchedCount}/${health.hooks.size} · 缓存 ${SettingsRepository.getVideoCacheCount(this)} 条"
        } else {
            getString(R.string.cat_cache_summary)
        }
        root.addView(
            ui.sectionCard(
                listOf(
                    ui.navigationRow(
                        title = getString(R.string.cat_model_title),
                        summary = modelSummary,
                        iconRes = R.drawable.ic_category_model,
                        tone = TileTone.ADVANCED,
                        badges = listOf(RowBadge.LOCAL),
                    ) { navigateTo(PAGE_MODEL) },
                    ui.navigationRow(
                        title = getString(R.string.cat_cache_title),
                        summary = cacheSummary,
                        iconRes = R.drawable.ic_category_cache,
                        tone = TileTone.GENERAL,
                    ) { navigateTo(PAGE_CACHE) },
                ),
            ),
        )

        root.addView(ui.sectionLabel(getString(R.string.section_more)))
        root.addView(
            ui.sectionCard(
                listOf(
                    ui.navigationRow(
                        title = getString(R.string.cat_about_title),
                        summary = "v${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE}) · TwTwilight/SponsorSkipperX",
                        iconRes = R.drawable.ic_more_about,
                        tone = TileTone.GENERAL,
                    ) { navigateTo(PAGE_ABOUT) },
                ),
            ),
        )
    }

    private fun createHeroStatusCard(): View {
        val active = ModuleStatus.isModuleActive()
        val bridgeVer = ModuleStatus.getXposedBridgeVersion()
        val health = SettingsRepository.loadHookHealth(this)
        val installedHost = HostUtils.findInstalledBilibili(this, health?.targetPackage)
        val connected = (active || (health != null && health.matchedCount > 0)) && installedHost != null
        val ok = active || (health != null && health.matchedCount > 0)

        val statusIcon = ImageView(this).apply {
            setImageResource(if (ok) R.drawable.ic_status_check else R.drawable.ic_status_alert)
            setColorFilter(getColor(if (ok) R.color.status_ok_icon else R.color.status_warn_icon))
            setPadding(ui.dp(9), ui.dp(9), ui.dp(9), ui.dp(9))
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(getColor(if (ok) R.color.status_ok_background else R.color.status_warn_background))
            }
            layoutParams = LinearLayout.LayoutParams(ui.dp(42), ui.dp(42)).apply { marginEnd = ui.dp(14) }
        }

        val versionPill = TextView(this).apply {
            text = "v${BuildConfig.RELEASE_NAME}"
            textSize = 11f
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(ui.summaryColor)
            setPadding(ui.dp(9), ui.dp(3), ui.dp(9), ui.dp(3))
            background = GradientDrawable().apply {
                cornerRadius = ui.dpF(10f)
                setColor(ui.secondaryBtnBg)
            }
        }

        val titleText = when {
            connected -> getString(R.string.status_connected, installedHost!!.versionName)
            ok -> getString(R.string.status_active_waiting)
            else -> getString(R.string.status_inactive)
        }
        val subtitleText = if (ok) {
            getString(R.string.status_connected_hint)
        } else {
            getString(R.string.status_inactive_hint)
        }

        val textCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(LinearLayout(this@SettingsActivity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                addView(
                    TextView(this@SettingsActivity).apply {
                        text = titleText
                        textSize = 16f
                        setTypeface(typeface, Typeface.BOLD)
                        setTextColor(ui.titleColor)
                    },
                    LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f),
                )
                addView(
                    versionPill,
                    LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                        marginStart = ui.dp(8)
                    },
                )
            })
            addView(TextView(this@SettingsActivity).apply {
                text = subtitleText
                textSize = 12.5f
                setTextColor(ui.summaryColor)
                setPadding(0, ui.dp(3), 0, 0)
            })
        }

        val probe = ModelLocator.probeBundle(this)
        val chipsRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            val gap = ui.dp(8)
            if (bridgeVer > 0) {
                addView(
                    ui.statusChip(
                        getString(R.string.chip_lsposed, bridgeVer),
                        getColor(R.color.tile_general_background),
                        getColor(R.color.tile_general_icon),
                    ),
                    LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { marginEnd = gap },
                )
            }
            val symOk = health != null && health.matchedCount > 0
            addView(
                ui.statusChip(
                    label = if (symOk) getString(R.string.chip_symbol_ok, health!!.matchedCount, health.hooks.size)
                    else getString(R.string.chip_symbol_pending),
                    bgColor = getColor(if (symOk) R.color.status_ok_background else R.color.secondary_button_background),
                    fgColor = getColor(if (symOk) R.color.status_ok_icon else R.color.summary_text),
                    onClick = { navigateTo(PAGE_CACHE) },
                ),
                LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { marginEnd = gap },
            )
            addView(
                ui.statusChip(
                    label = getString(if (probe.ready) R.string.chip_model_ok else R.string.chip_model_missing),
                    bgColor = getColor(if (probe.ready) R.color.status_ok_background else R.color.status_warn_background),
                    fgColor = getColor(if (probe.ready) R.color.status_ok_icon else R.color.status_warn_icon),
                    onClick = { navigateTo(PAGE_MODEL) },
                ),
                LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { marginEnd = gap },
            )
            addView(
                ui.statusChip(
                    label = getString(R.string.chip_rules_enabled, settings.activeRuleCount()),
                    bgColor = ui.withAlpha(ui.accentPrimary, 0x22),
                    fgColor = ui.accentPrimary,
                    onClick = { openSearchDialog(initialEnabledOnly = true) },
                ),
            )
        }
        val chipsScroll = HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            overScrollMode = View.OVER_SCROLL_NEVER
            addView(chipsRow)
        }

        val primaryBtn = ui.pillButton(
            label = getString(R.string.action_restart_bilibili),
            bgColor = ui.accentPrimary,
            fgColor = ui.onAccentPrimary,
        ) {
            HostUtils.showRestartBilibiliDialog(this, health?.targetPackage)
        }
        val secondaryBtn = ui.pillButton(
            label = getString(R.string.action_open_selftest),
            bgColor = ui.secondaryBtnBg,
            fgColor = ui.titleColor,
        ) { navigateTo(PAGE_MODEL) }

        return LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(ui.dp(18), ui.dp(18), ui.dp(18), ui.dp(16))
            background = GradientDrawable().apply {
                cornerRadius = ui.dpF(16f)
                setColor(ui.cardBg)
            }
            addView(LinearLayout(this@SettingsActivity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                addView(statusIcon)
                addView(textCol, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            })
            addView(
                chipsScroll,
                LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    topMargin = ui.dp(12)
                },
            )
            addView(
                LinearLayout(this@SettingsActivity).apply {
                    orientation = LinearLayout.HORIZONTAL
                    addView(primaryBtn, LinearLayout.LayoutParams(0, ui.dp(42), 1f))
                    addView(
                        secondaryBtn,
                        LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ui.dp(42)).apply {
                            marginStart = ui.dp(10)
                        },
                    )
                },
                LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    topMargin = ui.dp(14)
                },
            )
        }
    }

    private fun createStatsStripCard(): View {
        val stats = SettingsRepository.loadStats(this)
        fun metricCell(value: String, label: String): View = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setPadding(ui.dp(8), ui.dp(12), ui.dp(8), ui.dp(12))
            addView(TextView(this@SettingsActivity).apply {
                text = value
                textSize = 18f
                gravity = Gravity.CENTER_HORIZONTAL
                setTypeface(typeface, Typeface.BOLD)
                setTextColor(ui.titleColor)
            })
            addView(TextView(this@SettingsActivity).apply {
                text = label
                textSize = 11.5f
                gravity = Gravity.CENTER_HORIZONTAL
                setTextColor(ui.summaryColor)
                setPadding(0, ui.dp(2), 0, 0)
            })
        }
        return LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = GradientDrawable().apply {
                cornerRadius = ui.dpF(14f)
                setColor(ui.cardBg)
            }
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = ui.dp(10) }

            addView(metricCell(stats.totalVideosScanned.toString(), "已扫描视频"), LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            addView(View(this@SettingsActivity).apply {
                setBackgroundColor(ui.dividerColor)
                layoutParams = LinearLayout.LayoutParams(ui.dp(1).coerceAtLeast(1), ui.dp(26))
            })
            addView(metricCell(stats.totalSegmentsFound.toString(), "检出片段"), LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            addView(View(this@SettingsActivity).apply {
                setBackgroundColor(ui.dividerColor)
                layoutParams = LinearLayout.LayoutParams(ui.dp(1).coerceAtLeast(1), ui.dp(26))
            })
            addView(metricCell(FormatUtils.formatDurationZh(stats.totalTimeSavedSec), "累计跳过"), LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        }
    }

    // ── PAGE_RULES ───────────────────────────────────────────────────────────

    private fun buildRulesPage(root: LinearLayout) {
        root.addView(ui.sectionLabel("总控开关"))
        val enabledRow = ui.switchRow(
            title = "启用 AI 广告跳过",
            summary = "关闭后将暂停音频扫描、进度条高亮与自动跳过",
            checked = settings.enabled,
        ) { checked ->
            updateSettings { it.copy(enabled = checked) }
            renderPage(PAGE_RULES)
        }.also { rowByKey["enabled"] = it }

        val autoAnalyzeRow = ui.switchRow(
            title = "播放时自动扫描音频",
            summary = "仅在真实起播时后台分析音频，忽略预加载视频",
            checked = settings.autoAnalyzeOnOpen,
            enabled = settings.enabled,
        ) { checked ->
            updateSettings { it.copy(autoAnalyzeOnOpen = checked) }
        }.also { rowByKey["autoAnalyzeOnOpen"] = it }

        root.addView(ui.sectionCard(listOf(enabledRow, autoAnalyzeRow)))

        root.addView(ui.sectionLabel("片段分类策略"))
        val catRows = SegmentCategory.MODEL_ORDER.map { cat -> createCategoryPolicyRow(cat) }
        root.addView(ui.sectionCard(catRows))
    }

    private fun createCategoryPolicyRow(category: SegmentCategory): View {
        val action = settings.categories[category] ?: category.defaultAction
        val pill = TextView(this).apply {
            text = action.labelZh
            textSize = 12f
            setTypeface(typeface, Typeface.BOLD)
            val isOn = settings.enabled && action != SkipAction.DISABLED
            setTextColor(if (isOn) ui.accentPrimary else ui.summaryColor)
            setPadding(ui.dp(11), ui.dp(5), ui.dp(11), ui.dp(5))
            background = GradientDrawable().apply {
                cornerRadius = ui.dpF(12f)
                setColor(if (isOn) ui.withAlpha(ui.accentPrimary, 0x20) else ui.secondaryBtnBg)
            }
        }

        fun swatch(color: Int): View = View(this).apply {
            background = GradientDrawable().apply {
                cornerRadius = ui.dpF(4f)
                setColor(color)
            }
            layoutParams = LinearLayout.LayoutParams(ui.dp(14), ui.dp(14)).apply { marginEnd = ui.dp(5) }
        }

        return LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(ui.dp(16), ui.dp(13), ui.dp(14), ui.dp(13))
            isClickable = settings.enabled
            isFocusable = settings.enabled
            alpha = if (settings.enabled) 1f else 0.48f
            if (settings.enabled) ui.applyRowRipple(this)
            setOnClickListener {
                if (settings.enabled) showCategoryActionDialog(category)
            }
            addView(
                ui.textColumn(category.nameZh, category.descriptionZh),
                LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f),
            )
            addView(LinearLayout(this@SettingsActivity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(0, 0, ui.dp(8), 0)
                addView(swatch(category.colorInt))
                addView(swatch(category.previewColorInt))
            })
            addView(pill)
            rowByKey["cat:${category.id}"] = this
        }
    }

    private fun showCategoryActionDialog(category: SegmentCategory) {
        val current = settings.categories[category] ?: category.defaultAction
        val actions = SkipAction.entries.toTypedArray()
        val labels = actions.map { "${it.labelZh} — ${it.summaryZh}" }.toTypedArray()
        AlertDialog.Builder(this)
            .setTitle("${category.shortNameZh} 处理策略")
            .setSingleChoiceItems(labels, current.ordinal) { dialog, which ->
                val chosen = actions[which]
                updateSettings { cur ->
                    val nextCats = cur.categories.toMutableMap().apply { put(category, chosen) }
                    cur.copy(categories = nextCats)
                }
                dialog.dismiss()
                renderPage(PAGE_RULES)
            }
            .setNegativeButton(R.string.dialog_cancel, null)
            .show()
    }

    // ── PAGE_TUNE ────────────────────────────────────────────────────────────

    private fun buildTunePage(root: LinearLayout) {
        root.addView(ui.sectionLabel("灵敏度预设"))
        val presets = listOf(
            Triple("保守", 0.90, 0.72),
            Triple("均衡（推荐）", 0.85, 0.65),
            Triple("灵敏", 0.75, 0.58),
        )
        val presetRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(ui.dp(14), ui.dp(14), ui.dp(14), ui.dp(14))
            presets.forEachIndexed { idx, (label, spT, otT) ->
                val active = abs(settings.sponsorThreshold - spT) < 0.015
                val chip = TextView(this@SettingsActivity).apply {
                    text = label
                    textSize = 13f
                    gravity = Gravity.CENTER
                    setTypeface(typeface, Typeface.BOLD)
                    val bg = if (active) ui.accentPrimary else ui.secondaryBtnBg
                    val fg = if (active) ui.onAccentPrimary else ui.titleColor
                    setTextColor(fg)
                    setPadding(ui.dp(8), ui.dp(9), ui.dp(8), ui.dp(9))
                    isClickable = true
                    isFocusable = true
                    ui.applyRoundedRipple(this, bg, ui.dpF(18f), fg)
                    setOnClickListener {
                        updateSettings { it.copy(sponsorThreshold = spT, otherThreshold = otT) }
                        renderPage(PAGE_TUNE)
                    }
                }
                addView(
                    chip,
                    LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                        if (idx > 0) marginStart = ui.dp(8)
                    },
                )
            }
        }
        root.addView(ui.sectionCard(listOf(presetRow)))

        root.addView(ui.sectionLabel("阈值与提示微调"))
        val sponsorSlider = ui.sliderRow(
            title = "恰饭广告判定阈值",
            initialSummary = "当前 ${(settings.sponsorThreshold * 100).roundToInt()}%（越高越保守，减少误跳）",
            max = 46, // 50..96
            progress = ((settings.sponsorThreshold * 100).roundToInt() - 50).coerceIn(0, 46),
            formatSummary = { p -> "当前 ${50 + p}%（越高越保守，减少误跳）" },
        ) { p ->
            updateSettings { it.copy(sponsorThreshold = (50 + p) / 100.0) }
        }.also { rowByKey["sponsorThreshold"] = it }

        val otherSlider = ui.sliderRow(
            title = "其他类别判定阈值",
            initialSummary = "当前 ${(settings.otherThreshold * 100).roundToInt()}%（适用于自我推广/三连/片头/片尾）",
            max = 55, // 40..95
            progress = ((settings.otherThreshold * 100).roundToInt() - 40).coerceIn(0, 55),
            formatSummary = { p -> "当前 ${40 + p}%（适用于自我推广/三连/片头/片尾）" },
        ) { p ->
            updateSettings { it.copy(otherThreshold = (40 + p) / 100.0) }
        }.also { rowByKey["otherThreshold"] = it }

        val noticeSlider = ui.sliderRow(
            title = "自动跳过提示停留时长",
            initialSummary = "跳过后悬浮提示条停留 ${settings.skipNoticeDurationSec} 秒",
            max = 14, // 1..15
            progress = (settings.skipNoticeDurationSec - 1).coerceIn(0, 14),
            formatSummary = { p -> "跳过后悬浮提示条停留 ${p + 1} 秒" },
        ) { p ->
            updateSettings { it.copy(skipNoticeDurationSec = p + 1) }
        }.also { rowByKey["skipNoticeDurationSec"] = it }

        root.addView(ui.sectionCard(listOf(sponsorSlider, otherSlider, noticeSlider)))

        root.addView(ui.sectionLabel("播放行为与推理后端"))
        val seekSkipRow = ui.switchRow(
            title = "手动拖入片段时仍然自动跳过",
            summary = "默认关闭，方便主动拖动进度条回看广告段落",
            checked = settings.skipOnSeekToSegment,
        ) { checked ->
            updateSettings { it.copy(skipOnSeekToSegment = checked) }
        }.also { rowByKey["skipOnSeekToSegment"] = it }

        val nnapiRow = ui.switchRow(
            title = "启用 NNAPI 硬件加速",
            summary = "尝试调用设备 NPU/DSP；如遇异常将自动回退 CPU-ARM64",
            checked = settings.useNnapi,
            badges = listOf(RowBadge.RESTART),
        ) { checked ->
            updateSettings { it.copy(useNnapi = checked) }
        }.also { rowByKey["useNnapi"] = it }

        root.addView(ui.sectionCard(listOf(seekSkipRow, nnapiRow)))
    }

    // ── PAGE_OVERLAY ─────────────────────────────────────────────────────────

    private fun buildOverlayPage(root: LinearLayout) {
        root.addView(ui.sectionLabel("播放器效果实时预览"))
        val sampleDuration = 360.0
        val sampleSegments = listOf(
            SponsorSegment("demo_intro", SegmentCategory.INTRO, 0.0, 14.0, 0.84, "preview"),
            SponsorSegment("demo_sponsor", SegmentCategory.SPONSOR, 118.0, 178.0, 0.96, "preview"),
            SponsorSegment("demo_self", SegmentCategory.SELFPROMO, 245.0, 272.0, 0.88, "preview"),
            SponsorSegment("demo_outro", SegmentCategory.OUTRO, 332.0, 360.0, 0.91, "preview"),
        )
        val previewToast = SponsorOverlayToast(this)
        val previewTimeline = SponsorTimelineOverlayView(this).apply {
            setBarHeightDp(6f)
            setPlayheadFraction(0.32f)
            updateTimeline(
                durationSec = sampleDuration,
                segments = sampleSegments,
                scannedRanges = listOf(TimeRange(0.0, 290.0)),
                settings = settings,
            )
        }
        val demoSponsor = sampleSegments[1]
        val demoSelf = sampleSegments[2]

        val stage = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(ui.dp(14), ui.dp(16), ui.dp(14), ui.dp(14))
            background = GradientDrawable().apply {
                cornerRadius = ui.dpF(14f)
                setColor(getColor(R.color.preview_surface))
            }
            addView(
                FrameLayout(this@SettingsActivity).apply {
                    minimumHeight = ui.dp(56)
                    addView(
                        TextView(this@SettingsActivity).apply {
                            text = "Bilibili 播放器浮层示意"
                            textSize = 11.5f
                            setTextColor(0x66FFFFFF)
                        },
                        FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.TOP or Gravity.START),
                    )
                    addView(
                        previewToast,
                        FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM or Gravity.END),
                    )
                },
                LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT),
            )
            addView(
                previewTimeline,
                LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ui.dp(24)).apply {
                    topMargin = ui.dp(10)
                },
            )
            addView(
                LinearLayout(this@SettingsActivity).apply {
                    orientation = LinearLayout.HORIZONTAL
                    setPadding(0, ui.dp(10), 0, 0)
                    val btnAuto = ui.statusChip("模拟自动跳过", 0x26FFFFFF, 0xFFEBEBEB.toInt()) {
                        previewToast.showAutoSkipNotice(
                            segments = listOf(demoSponsor),
                            durationSec = settings.skipNoticeDurationSec,
                            onUndo = { Toast.makeText(this@SettingsActivity, "已回退至广告起点", Toast.LENGTH_SHORT).show() },
                            onReskip = { Toast.makeText(this@SettingsActivity, "已重新跳过", Toast.LENGTH_SHORT).show() },
                        )
                    }
                    val btnManual = ui.statusChip("模拟手动提示", 0x26FFFFFF, 0xFFEBEBEB.toInt()) {
                        previewToast.showManualPrompt(
                            segment = demoSelf,
                            onSkip = { Toast.makeText(this@SettingsActivity, "已手动跳过自我推广", Toast.LENGTH_SHORT).show() },
                            onDismiss = {},
                        )
                    }
                    addView(btnAuto)
                    addView(btnManual, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                        marginStart = ui.dp(8)
                    })
                },
            )
        }
        // Show initial auto-skip sample right away so users see the visual immediately
        previewToast.showAutoSkipNotice(
            segments = listOf(demoSponsor),
            durationSec = settings.skipNoticeDurationSec,
            onUndo = {},
            onReskip = {},
        )
        root.addView(stage)

        root.addView(ui.sectionLabel("显示选项"))
        val showBarRow = ui.switchRow(
            title = "进度条片段高亮",
            summary = "在 B 站播放器进度条上用不同颜色标出已识别片段",
            checked = settings.showSeekBarOverlay,
        ) { checked ->
            updateSettings { it.copy(showSeekBarOverlay = checked) }
            previewTimeline.updateTimeline(sampleDuration, sampleSegments, listOf(TimeRange(0.0, 290.0)), settings)
        }.also { rowByKey["showSeekBarOverlay"] = it }

        val showScannedRow = ui.switchRow(
            title = "显示浅蓝已扫描进度",
            summary = "后台流式推理时实时绘制已覆盖的时间段",
            checked = settings.showScannedTrack,
            enabled = settings.showSeekBarOverlay,
        ) { checked ->
            updateSettings { it.copy(showScannedTrack = checked) }
            previewTimeline.updateTimeline(sampleDuration, sampleSegments, listOf(TimeRange(0.0, 290.0)), settings)
        }.also { rowByKey["showScannedTrack"] = it }

        val showToastRow = ui.switchRow(
            title = "显示播放器跳过提示条",
            summary = "自动跳过后提供「取消跳过」按钮，手动类提供「跳过」按钮",
            checked = settings.showToastNotice,
        ) { checked ->
            updateSettings { it.copy(showToastNotice = checked) }
        }.also { rowByKey["showToastNotice"] = it }

        root.addView(ui.sectionCard(listOf(showBarRow, showScannedRow, showToastRow)))
    }

    // ── PAGE_MODEL (ONNX Weights + On-Device Self-Test) ──────────────────────

    private fun buildModelPage(root: LinearLayout) {
        val probe = ModelLocator.probeBundle(this)
        root.addView(ui.sectionLabel("本地 ONNX 模型"))
        val metaLine = buildString {
            append(if (probe.ready) "状态：就绪（${probe.source.labelZh}）" else "状态：未找到模型文件")
            if (probe.ready) {
                append("\nSenseVoice 编码器：${FormatUtils.formatBytes(probe.encoderBytes)}")
                append(" · SponsorNet 头：${FormatUtils.formatBytes(probe.headBytes)}")
            }
            probe.metaSummary?.let { m ->
                append("\n版本：${m.modelVersion} (${m.arch} @ ${m.hz}Hz)")
                m.sponsorPrAuc?.let { append(String.format(Locale.US, " · PR-AUC %.3f", it)) }
                m.encoderQuantization?.let { append(" · $it") }
            }
        }
        val modelInfoRow = ui.infoRow("SenseVoice-Small + SponsorNet V2", metaLine).also {
            rowByKey["modelInfo"] = it
        }
        val importRow = ui.infoRow(
            title = "导入自定义模型文件",
            summary = "通过系统文件选择器导入 .onnx / .json 权重并热替换",
            onClick = { launchModelPicker() },
        ).also { rowByKey["importModel"] = it }
        val resetModelRow = ui.infoRow(
            title = "恢复 APK 内置权重",
            summary = "清除用户手动导入的模型文件，回退至内置权重",
            onClick = {
                ModelLocator.clearImportedModels(this)
                Toast.makeText(this, "已恢复内置模型权重", Toast.LENGTH_SHORT).show()
                renderPage(PAGE_MODEL)
            },
        )
        root.addView(ui.sectionCard(listOf(modelInfoRow, importRow, resetModelRow)))

        root.addView(ui.sectionLabel("离线端侧推理自测"))
        val testCard = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(ui.dp(16), ui.dp(16), ui.dp(16), ui.dp(16))
            background = GradientDrawable().apply {
                cornerRadius = ui.dpF(14f)
                setColor(ui.cardBg)
            }

            val statusTv = TextView(this@SettingsActivity).apply {
                text = selfTestStatus
                textSize = 13.5f
                setTypeface(typeface, Typeface.BOLD)
                setTextColor(ui.titleColor)
            }
            modelStatusText = statusTv
            addView(statusTv)

            val metricsTv = TextView(this@SettingsActivity).apply {
                text = selfTestMetrics
                textSize = 12f
                setTextColor(ui.summaryColor)
                setPadding(0, ui.dp(4), 0, 0)
                visibility = if (selfTestMetrics.isBlank()) View.GONE else View.VISIBLE
            }
            modelMetricsText = metricsTv
            addView(metricsTv)

            val pb = ProgressBar(this@SettingsActivity, null, android.R.attr.progressBarStyleHorizontal).apply {
                max = 100
                progress = selfTestProgress
                visibility = if (selfTestRunning) View.VISIBLE else View.GONE
            }
            modelProgressBar = pb
            addView(pb, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ui.dp(14)).apply {
                topMargin = ui.dp(8)
            })

            val timelineWrap = FrameLayout(this@SettingsActivity).apply {
                setPadding(ui.dp(10), ui.dp(8), ui.dp(10), ui.dp(8))
                background = GradientDrawable().apply {
                    cornerRadius = ui.dpF(10f)
                    setColor(getColor(R.color.preview_surface))
                }
                val tl = SponsorTimelineOverlayView(this@SettingsActivity).apply {
                    setBarHeightDp(6f)
                }
                modelTimelineView = tl
                addView(tl, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ui.dp(20)))
            }
            addView(timelineWrap, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                topMargin = ui.dp(10)
            })

            val segBox = LinearLayout(this@SettingsActivity).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(0, ui.dp(8), 0, 0)
            }
            modelSegmentsBox = segBox
            addView(segBox)

            val runSyntheticBtn = ui.pillButton(
                label = if (selfTestRunning) "推理中…" else "快速自测",
                bgColor = ui.accentPrimary,
                fgColor = ui.onAccentPrimary,
            ) {
                if (!selfTestRunning) runSyntheticSelfTest()
            }.also { modelTestBtn = it }

            val pickAudioBtn = ui.pillButton(
                label = "选择音频测试",
                bgColor = ui.secondaryBtnBg,
                fgColor = ui.titleColor,
            ) {
                if (!selfTestRunning) launchAudioPicker()
            }

            addView(
                LinearLayout(this@SettingsActivity).apply {
                    orientation = LinearLayout.HORIZONTAL
                    addView(runSyntheticBtn, LinearLayout.LayoutParams(0, ui.dp(40), 1f))
                    addView(
                        pickAudioBtn,
                        LinearLayout.LayoutParams(0, ui.dp(40), 1f).apply { marginStart = ui.dp(10) },
                    )
                },
                LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    topMargin = ui.dp(12)
                },
            )
        }
        root.addView(testCard)
        selfTestReport?.let { bindSelfTestReport(it) }
    }

    private fun runSyntheticSelfTest() {
        selfTestRunning = true
        selfTestProgress = 10
        selfTestStatus = "正在加载 SenseVoice + SponsorNet 执行端侧自测…"
        selfTestMetrics = ""
        refreshSelfTestWidgets()

        scope.launch {
            val result = withContext(Dispatchers.Default) {
                runCatching {
                    // Generate 16s synthetic speech-like multi-tone waveform to exercise full Fbank -> Encoder -> Head pipeline
                    val sr = 16000
                    val durSec = 16.0
                    val pcm = FloatArray((sr * durSec).toInt()) { i ->
                        val t = i.toDouble() / sr
                        (0.15 * kotlin.math.sin(2.0 * Math.PI * 220.0 * t) +
                            0.08 * kotlin.math.sin(2.0 * Math.PI * 660.0 * t)).toFloat()
                    }
                    OnnxSponsorEngine.getInstance().analyzePcm16k(
                        context = this@SettingsActivity,
                        pcm16k = pcm,
                        totalDurationSec = durSec,
                        settings = settings,
                        onProgress = { upd ->
                            runOnUiThread {
                                selfTestProgress = upd.percent
                                selfTestStatus = upd.detail
                                refreshSelfTestWidgets()
                            }
                        },
                    )
                }
            }
            selfTestRunning = false
            result.onSuccess { report ->
                selfTestReport = report
                selfTestProgress = 100
                selfTestStatus = "端侧推理通过（${report.headArch} · ${report.backend}）"
                selfTestMetrics = "音频 ${FormatUtils.formatDurationZh(report.durationSec)} · 总耗时 ${report.totalMs}ms " +
                    "（Fbank ${report.fbankMs}ms / Encoder ${report.encoderMs}ms / Head ${report.headMs}ms）"
                refreshSelfTestWidgets()
                bindSelfTestReport(report)
            }.onFailure { err ->
                selfTestStatus = "推理失败：${err.message}"
                refreshSelfTestWidgets()
            }
        }
    }

    private fun runSelfTestOnFile(file: File) {
        selfTestRunning = true
        selfTestProgress = 5
        selfTestStatus = "正在分析 ${file.name}…"
        selfTestMetrics = ""
        refreshSelfTestWidgets()

        scope.launch {
            val result = withContext(Dispatchers.IO) {
                runCatching {
                    OnnxSponsorEngine.getInstance().analyzeAudioFile(
                        context = this@SettingsActivity,
                        audioFile = file,
                        settings = settings,
                        onProgress = { upd ->
                            runOnUiThread {
                                selfTestProgress = upd.percent
                                selfTestStatus = upd.detail
                                refreshSelfTestWidgets()
                            }
                        },
                    )
                }
            }
            selfTestRunning = false
            result.onSuccess { report ->
                selfTestReport = report
                selfTestProgress = 100
                selfTestStatus = "分析完成 · 检出 ${report.segments.size} 个片段（${report.backend}）"
                selfTestMetrics = "时长 ${FormatUtils.formatDurationZh(report.durationSec)} · 总耗时 ${report.totalMs}ms " +
                    "（解码 ${report.decodeMs}ms / 编码 ${report.encoderMs}ms / 分类 ${report.headMs}ms）"
                refreshSelfTestWidgets()
                bindSelfTestReport(report)
            }.onFailure { err ->
                selfTestStatus = "分析失败：${err.message}"
                refreshSelfTestWidgets()
            }
        }
    }

    private fun refreshSelfTestWidgets() {
        modelProgressBar?.visibility = if (selfTestRunning) View.VISIBLE else View.GONE
        modelProgressBar?.progress = selfTestProgress
        modelStatusText?.text = selfTestStatus
        modelMetricsText?.text = selfTestMetrics
        modelMetricsText?.visibility = if (selfTestMetrics.isBlank()) View.GONE else View.VISIBLE
        modelTestBtn?.text = if (selfTestRunning) "推理中…" else "快速自测"
    }

    private fun bindSelfTestReport(report: OnnxSponsorEngine.InferenceReport) {
        modelTimelineView?.updateTimeline(
            durationSec = report.durationSec,
            segments = report.segments,
            scannedRanges = listOf(TimeRange(0.0, report.durationSec)),
            settings = settings,
        )
        val box = modelSegmentsBox ?: return
        box.removeAllViews()
        if (report.segments.isEmpty()) {
            box.addView(TextView(this).apply {
                text = "未检出广告片段（纯测试音或正片内容）"
                textSize = 12f
                setTextColor(ui.summaryColor)
                setPadding(0, ui.dp(4), 0, 0)
            })
            return
        }
        for (seg in report.segments) {
            box.addView(LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(0, ui.dp(5), 0, ui.dp(5))
                addView(View(this@SettingsActivity).apply {
                    background = GradientDrawable().apply {
                        shape = GradientDrawable.OVAL
                        setColor(seg.category.colorInt)
                    }
                    layoutParams = LinearLayout.LayoutParams(ui.dp(10), ui.dp(10)).apply { marginEnd = ui.dp(8) }
                })
                addView(
                    TextView(this@SettingsActivity).apply {
                        text = "${seg.category.shortNameZh}  ${FormatUtils.formatTimestamp(seg.start)}–${FormatUtils.formatTimestamp(seg.end)}"
                        textSize = 13f
                        setTextColor(ui.titleColor)
                    },
                    LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f),
                )
                addView(TextView(this@SettingsActivity).apply {
                    text = String.format(Locale.US, "%.0f%%", seg.confidence * 100.0)
                    textSize = 12f
                    setTypeface(typeface, Typeface.BOLD)
                    setTextColor(ui.summaryColor)
                })
            })
        }
    }

    // ── PAGE_CACHE (DexKit Symbol Report + Cache + Config Backup) ────────────

    private fun buildCachePage(root: LinearLayout) {
        val health = SettingsRepository.loadHookHealth(this)
        root.addView(ui.sectionLabel("DexKit 符号扫描状态"))
        val healthRows = mutableListOf<View>()
        if (health != null) {
            val timeStr = SimpleDateFormat("MM-dd HH:mm:ss", Locale.getDefault()).format(Date(health.updatedAtMs))
            val cacheTag = if (health.fromCache) "命中缓存" else "实时扫描"
            healthRows += ui.infoRow(
                title = "宿主：${health.targetPackage} ${health.targetVersionName.ifBlank { health.targetVersionCode.toString() }}",
                summary = "DexKit ${health.dexKitVersion} · $cacheTag（${health.dexKitScanMs}ms）· 更新于 $timeStr",
            )
            for (h in health.hooks) {
                healthRows += LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    setPadding(ui.dp(16), ui.dp(12), ui.dp(16), ui.dp(12))
                    addView(
                        ui.textColumn(h.name, h.detail),
                        LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f),
                    )
                    addView(
                        ui.statusChip(
                            label = if (h.matched) "已挂钩" else "未匹配",
                            bgColor = getColor(if (h.matched) R.color.status_ok_background else R.color.status_warn_background),
                            fgColor = getColor(if (h.matched) R.color.status_ok_icon else R.color.status_warn_icon),
                        ),
                    )
                }
            }
        } else {
            val diag = dexDiagResult
            val diagSummary = when {
                diag == null -> "正在自检 libdexkit.so…"
                diag.nativeLibraryOk -> "libdexkit.so 正常（${diag.scanMs}ms）· 尚未收到哔哩哔哩宿主上报，请先重启 B 站"
                else -> "libdexkit.so 加载异常：${diag.error}"
            }
            healthRows += ui.infoRow("尚未连接到哔哩哔哩", diagSummary)
        }
        root.addView(ui.sectionCard(healthRows))

        root.addView(ui.sectionLabel("缓存与配置管理"))
        val rescanRow = ui.infoRow(
            title = "强制刷新 DexKit 符号缓存",
            summary = "下次启动哔哩哔哩时重新扫描所有播放器与界面符号",
            onClick = {
                SettingsRepository.requestSymbolRescan(this)
                Toast.makeText(this, "已标记刷新，重启哔哩哔哩后重新扫描", Toast.LENGTH_SHORT).show()
                HostUtils.showRestartBilibiliDialog(this, health?.targetPackage)
            },
        ).also { rowByKey["symbolRescan"] = it }

        val cacheCount = SettingsRepository.getVideoCacheCount(this)
        val clearCacheRow = ui.infoRow(
            title = "清空视频分析缓存",
            summary = "当前已缓存 $cacheCount 条视频识别结果（有效期 ${settings.cacheTtlHours / 24} 天）",
            onClick = {
                val cleared = SettingsRepository.clearVideoCache(this)
                Toast.makeText(this, "已清空 $cleared 条视频缓存", Toast.LENGTH_SHORT).show()
                renderPage(PAGE_CACHE)
            },
        ).also { rowByKey["clearCache"] = it }

        val exportRow = ui.infoRow(
            title = "导出配置",
            summary = "将跳过规则与阈值设置导出为 JSON 文件",
            onClick = { launchExportConfig() },
        ).also { rowByKey["exportConfig"] = it }

        val importRow = ui.infoRow(
            title = "导入配置",
            summary = "从备份 JSON 恢复模块设置",
            onClick = { launchImportConfig() },
        ).also { rowByKey["importConfig"] = it }

        root.addView(ui.sectionCard(listOf(rescanRow, clearCacheRow, exportRow, importRow)))
    }

    // ── PAGE_ABOUT ───────────────────────────────────────────────────────────

    private fun buildAboutPage(root: LinearLayout) {
        root.addView(ui.sectionLabel("模块选项"))
        val hideIconRow = ui.switchRow(
            title = "隐藏桌面图标",
            summary = "隐藏后可从「哔哩哔哩 → 我的 → 设置 → 关于哔哩哔哩」进入本页",
            checked = settings.hideDesktopIcon,
        ) { checked ->
            updateSettings { it.copy(hideDesktopIcon = checked) }
            HostUtils.setDesktopIconHidden(this, checked)
            Toast.makeText(this, if (checked) "已隐藏桌面图标" else "已恢复桌面图标", Toast.LENGTH_SHORT).show()
        }.also { rowByKey["hideDesktopIcon"] = it }

        val resetStatsRow = ui.infoRow(
            title = "重置累计统计",
            summary = "清空已扫描视频数、检出片段数和累计跳过时长",
            onClick = {
                AlertDialog.Builder(this)
                    .setTitle("重置累计统计")
                    .setMessage("确认清空本地使用统计数据？")
                    .setPositiveButton(R.string.dialog_ok) { _, _ ->
                        SettingsRepository.resetStats(this)
                        Toast.makeText(this, "已重置统计", Toast.LENGTH_SHORT).show()
                    }
                    .setNegativeButton(R.string.dialog_cancel, null)
                    .show()
            },
        )
        root.addView(ui.sectionCard(listOf(hideIconRow, resetStatsRow)))

        root.addView(ui.sectionLabel("关于"))
        val versionRow = ui.infoRow(
            title = "版本与运行环境",
            summary = "v${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE}) · 点击查看诊断信息",
            onClick = { showEnvironmentDialog() },
        )
        val repoRow = ui.infoRow(
            title = "项目仓库",
            summary = "TwTwilight/SponsorSkipperX",
            onClick = { openUrl(REPO_URL) },
        )
        root.addView(ui.sectionCard(listOf(versionRow, repoRow)))
    }

    private fun showEnvironmentDialog() {
        val health = SettingsRepository.loadHookHealth(this)
        val probe = ModelLocator.probeBundle(this)
        val envJson = JSONObject().apply {
            put("moduleVersion", "${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE})")
            put("xposedActive", ModuleStatus.isModuleActive())
            put("xposedBridgeVersion", ModuleStatus.getXposedBridgeVersion())
            put("androidSdk", Build.VERSION.SDK_INT)
            put("device", "${Build.MANUFACTURER} ${Build.MODEL}")
            put("abis", Build.SUPPORTED_ABIS.joinToString(","))
            put("modelReady", probe.ready)
            put("modelSource", probe.source.name)
            put("host", HostUtils.findInstalledBilibili(this@SettingsActivity)?.let { "${it.packageName} ${it.versionName} (${it.versionCode})" } ?: "none")
            if (health != null) put("hookHealth", health.toJson())
        }.toString(2)

        val tv = TextView(this).apply {
            text = envJson
            textSize = 11.5f
            typeface = Typeface.MONOSPACE
            setTextColor(ui.titleColor)
            setTextIsSelectable(true)
            setPadding(ui.dp(18), ui.dp(12), ui.dp(18), ui.dp(12))
        }
        AlertDialog.Builder(this)
            .setTitle("运行环境诊断")
            .setView(ScrollView(this).apply { addView(tv) })
            .setPositiveButton(R.string.dialog_ok, null)
            .show()
    }

    // ── Search & Highlight Pulse (BBZQ style) ────────────────────────────────

    private fun buildAllSearchEntries(): List<SearchEntry> = buildList {
        add(SearchEntry("enabled", PAGE_RULES, "AI 跳过规则", "启用 AI 广告跳过", "总开关", settings.enabled))
        add(SearchEntry("autoAnalyzeOnOpen", PAGE_RULES, "AI 跳过规则", "播放时自动扫描音频", "仅起播时扫描", settings.enabled && settings.autoAnalyzeOnOpen))
        for (cat in SegmentCategory.MODEL_ORDER) {
            val action = settings.categories[cat] ?: cat.defaultAction
            add(SearchEntry("cat:${cat.id}", PAGE_RULES, "片段分类策略", cat.nameZh, "${action.labelZh} · ${cat.descriptionZh}", settings.enabled && action != SkipAction.DISABLED))
        }
        add(SearchEntry("sponsorThreshold", PAGE_TUNE, "识别精度", "恰饭广告判定阈值", "${(settings.sponsorThreshold * 100).roundToInt()}%", true))
        add(SearchEntry("otherThreshold", PAGE_TUNE, "识别精度", "其他类别判定阈值", "${(settings.otherThreshold * 100).roundToInt()}%", true))
        add(SearchEntry("skipNoticeDurationSec", PAGE_TUNE, "识别精度", "自动跳过提示停留时长", "${settings.skipNoticeDurationSec} 秒", true))
        add(SearchEntry("skipOnSeekToSegment", PAGE_TUNE, "播放行为", "手动拖入片段时仍然自动跳过", "回看防跳", settings.skipOnSeekToSegment))
        add(SearchEntry("useNnapi", PAGE_TUNE, "推理后端", "启用 NNAPI 硬件加速", "NPU/DSP 加速", settings.useNnapi))
        add(SearchEntry("showSeekBarOverlay", PAGE_OVERLAY, "播放器外观", "进度条片段高亮", "进度条颜色标记", settings.showSeekBarOverlay))
        add(SearchEntry("showScannedTrack", PAGE_OVERLAY, "播放器外观", "显示浅蓝已扫描进度", "流式扫描进度", settings.showScannedTrack))
        add(SearchEntry("showToastNotice", PAGE_OVERLAY, "播放器外观", "显示播放器跳过提示条", "跳过/撤销浮条", settings.showToastNotice))
        add(SearchEntry("modelInfo", PAGE_MODEL, "本地模型", "SenseVoice + SponsorNet V2", "查看内置模型与离线自测", true))
        add(SearchEntry("importModel", PAGE_MODEL, "本地模型", "导入自定义模型文件", "SAF 热替换权重", false))
        add(SearchEntry("symbolRescan", PAGE_CACHE, "符号与缓存", "强制刷新 DexKit 符号缓存", "重新扫描宿主符号", false))
        add(SearchEntry("clearCache", PAGE_CACHE, "符号与缓存", "清空视频分析缓存", "清理识别结果缓存", false))
        add(SearchEntry("exportConfig", PAGE_CACHE, "符号与缓存", "导出配置", "导出 JSON", false))
        add(SearchEntry("importConfig", PAGE_CACHE, "符号与缓存", "导入配置", "恢复 JSON", false))
        add(SearchEntry("hideDesktopIcon", PAGE_ABOUT, "关于模块", "隐藏桌面图标", "隐藏启动器入口", settings.hideDesktopIcon))
    }

    private fun openSearchDialog(initialEnabledOnly: Boolean) {
        SettingsSearchDialog.show(this, buildAllSearchEntries(), initialEnabledOnly) { entry ->
            pendingHighlightKey = entry.key
            if (currentPage != entry.page) {
                pageStack.clear()
                pageStack.addLast(PAGE_ROOT)
                if (entry.page != PAGE_ROOT) pageStack.addLast(entry.page)
                renderPage(entry.page)
            } else {
                val sv = contentContainer.getChildAt(0) as? ScrollView ?: return@show
                revealPendingHighlight(sv)
            }
        }
    }

    private fun revealPendingHighlight(scrollView: ScrollView) {
        val key = pendingHighlightKey ?: return
        val target = rowByKey[key] ?: return
        pendingHighlightKey = null
        scrollView.post {
            if (isFinishing || isDestroyed || target.parent == null) return@post
            val rect = Rect()
            target.getDrawingRect(rect)
            scrollView.offsetDescendantRectToMyCoords(target, rect)
            scrollView.smoothScrollTo(0, (rect.top - ui.dp(28)).coerceAtLeast(0))
            target.postDelayed({ pulseHighlight(target) }, 200L)
        }
    }

    private fun clearHighlight() {
        highlightAnimator?.cancel()
        highlightAnimator = null
        highlightDrawable?.let { d -> highlightView?.overlay?.remove(d) }
        highlightDrawable = null
        highlightView = null
    }

    private fun pulseHighlight(target: View) {
        clearHighlight()
        if (isFinishing || isDestroyed || !target.isAttachedToWindow || target.width <= 0) return
        val accent = ui.accentPink
        val drawable = GradientDrawable().apply {
            cornerRadius = ui.dpF(12f)
            setColor(ui.withAlpha(accent, 0x40))
            setStroke(ui.dp(2).coerceAtLeast(1), ui.withAlpha(accent, 0xCC))
            bounds = Rect(0, 0, target.width, target.height)
            alpha = 0
        }
        target.overlay.add(drawable)
        highlightView = target
        highlightDrawable = drawable
        highlightAnimator = ValueAnimator.ofFloat(0f, 1f, 0f).apply {
            duration = 620L
            addUpdateListener { anim -> drawable.alpha = (255f * (anim.animatedValue as Float)).toInt() }
            addListener(object : AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: Animator) = clearHighlight()
                override fun onAnimationCancel(animation: Animator) = clearHighlight()
            })
            start()
        }
    }

    // ── SAF File Pickers ─────────────────────────────────────────────────────

    private fun launchModelPicker() {
        val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "*/*"
            putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true)
        }
        runCatching { startActivityForResult(intent, REQ_IMPORT_MODEL) }
    }

    private fun launchAudioPicker() {
        val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "*/*"
        }
        runCatching { startActivityForResult(intent, REQ_PICK_AUDIO) }
    }

    private fun launchExportConfig() {
        val ts = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.getDefault()).format(Date())
        val intent = Intent(Intent.ACTION_CREATE_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "application/json"
            putExtra(Intent.EXTRA_TITLE, "sponsorskipper_config_$ts.json")
        }
        runCatching { startActivityForResult(intent, REQ_EXPORT_CONFIG) }
    }

    private fun launchImportConfig() {
        val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "application/json"
        }
        runCatching { startActivityForResult(intent, REQ_IMPORT_CONFIG) }
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (resultCode != RESULT_OK || data == null) return
        when (requestCode) {
            REQ_IMPORT_MODEL -> {
                val uris = buildList {
                    data.clipData?.let { cd ->
                        for (i in 0 until cd.itemCount) add(cd.getItemAt(i).uri)
                    }
                    if (isEmpty()) data.data?.let { add(it) }
                }
                importModelUris(uris)
            }
            REQ_PICK_AUDIO -> data.data?.let { copyAndTestAudioUri(it) }
            REQ_EXPORT_CONFIG -> data.data?.let { uri ->
                runCatching {
                    contentResolver.openOutputStream(uri)?.use { out ->
                        out.write(SettingsRepository.exportConfigJson(this).toByteArray(Charsets.UTF_8))
                    }
                    Toast.makeText(this, "配置已导出", Toast.LENGTH_SHORT).show()
                }.onFailure { Toast.makeText(this, "导出失败：${it.message}", Toast.LENGTH_LONG).show() }
            }
            REQ_IMPORT_CONFIG -> data.data?.let { uri ->
                runCatching {
                    val raw = contentResolver.openInputStream(uri)?.bufferedReader()?.use { it.readText() }.orEmpty()
                    SettingsRepository.importConfigJson(this, raw).getOrThrow()
                }.onSuccess { imported ->
                    settings = imported
                    Toast.makeText(this, "配置已导入", Toast.LENGTH_SHORT).show()
                    renderPage(currentPage)
                }.onFailure { Toast.makeText(this, "导入失败：${it.message}", Toast.LENGTH_LONG).show() }
            }
        }
    }

    private fun importModelUris(uris: List<Uri>) {
        if (uris.isEmpty()) return
        scope.launch {
            var importedCount = 0
            withContext(Dispatchers.IO) {
                for (uri in uris) {
                    val name = queryDisplayName(uri) ?: continue
                    val target = when {
                        name.contains("encoder", true) && name.endsWith(".onnx", true) -> ModelLocator.FILE_ENCODER
                        name.contains("head", true) && name.endsWith(".onnx", true) -> ModelLocator.FILE_HEAD
                        name.contains("cmvn", true) && name.endsWith(".json", true) -> ModelLocator.FILE_CMVN
                        name.contains("meta", true) && name.endsWith(".json", true) -> ModelLocator.FILE_META
                        else -> null
                    } ?: continue
                    runCatching {
                        ModelLocator.importModelFile(this@SettingsActivity, uri, target)
                        importedCount++
                    }
                }
            }
            Toast.makeText(
                this@SettingsActivity,
                if (importedCount > 0) "已导入 $importedCount 个模型文件" else "未识别到有效的模型文件名",
                Toast.LENGTH_SHORT,
            ).show()
            if (currentPage == PAGE_MODEL) renderPage(PAGE_MODEL)
        }
    }

    private fun copyAndTestAudioUri(uri: Uri) {
        scope.launch {
            val file = withContext(Dispatchers.IO) {
                val name = queryDisplayName(uri) ?: "picked_audio.m4s"
                val out = File(cacheDir, "selftest_${System.currentTimeMillis()}_$name")
                contentResolver.openInputStream(uri)?.use { input ->
                    FileOutputStream(out).use { output -> input.copyTo(output) }
                }
                out
            }
            if (file.isFile && file.length() > 0L) {
                runSelfTestOnFile(file)
            } else {
                Toast.makeText(this@SettingsActivity, "无法读取所选音频文件", Toast.LENGTH_SHORT).show()
            }
        }
    }

    private fun queryDisplayName(uri: Uri): String? = runCatching {
        contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
            if (c.moveToFirst()) c.getString(0) else null
        }
    }.getOrNull()

    private fun runDexSelfDiagnosticAsync() {
        scope.launch {
            dexDiagResult = withContext(Dispatchers.IO) {
                BiliDexFinder.runSelfDiagnostic(this@SettingsActivity)
            }
            if (currentPage == PAGE_CACHE) renderPage(PAGE_CACHE)
        }
    }

    private fun openUrl(url: String) {
        runCatching {
            startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        }.onFailure {
            Toast.makeText(this, "无法打开链接", Toast.LENGTH_SHORT).show()
        }
    }

    private fun applyWindowInsets(root: LinearLayout, toolbar: LinearLayout) {
        val tbL = toolbar.paddingLeft
        toolbarBaseTop = toolbar.paddingTop
        val tbR = toolbar.paddingRight
        val tbB = toolbar.paddingBottom

        root.setOnApplyWindowInsetsListener { _, insets ->
            val top: Int
            val bottom: Int
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                val bars = insets.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout())
                top = bars.top
                bottom = bars.bottom
            } else {
                @Suppress("DEPRECATION")
                top = insets.systemWindowInsetTop
                @Suppress("DEPRECATION")
                bottom = insets.systemWindowInsetBottom
            }
            toolbar.setPadding(tbL, toolbarBaseTop + top, tbR, tbB)
            currentBottomInset = bottom
            val sv = contentContainer.getChildAt(0) as? ScrollView
            val child = sv?.getChildAt(0)
            child?.setPadding(ui.dp(12), ui.dp(12), ui.dp(12), ui.dp(28) + bottom)
            insets
        }
        root.requestApplyInsets()
    }
}
