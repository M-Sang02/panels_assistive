package com.manh.panelsassistive

import android.app.Activity
import android.app.WallpaperManager
import android.appwidget.AppWidgetHost
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProviderInfo
import android.content.BroadcastReceiver
import android.content.ClipData
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.text.Editable
import android.text.TextUtils
import android.text.TextWatcher
import android.view.DragEvent
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.GridLayout
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.core.content.ContextCompat
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.abs

/**
 * Panels' home screen: a real launcher layout instead of a single scrolling
 * page. Swipeable app pages with page dots, a permanent dock, a leftmost
 * utilities page holding hosted widgets and pinned shortcuts, the system
 * wallpaper as backdrop and a searchable app drawer. All chrome keeps the
 * shared glass language; no runtime blur dependency is used.
 */
class PanelsHomeActivity : Activity() {
    private lateinit var widgetHost: AppWidgetHost
    private lateinit var root: FrameLayout
    private var wallpaperView: ImageView? = null
    private var pager: SnapPager? = null
    private var pagesContainer: LinearLayout? = null
    private var clockView: TextView? = null
    private var dateView: TextView? = null
    private var dotsRow: LinearLayout? = null
    private var dockRow: LinearLayout? = null
    private var widgetArea: LinearLayout? = null
    private var widgetEmptyHint: LinearLayout? = null
    private var shortcutGrid: GridLayout? = null
    private var menuOverlay: FrameLayout? = null
    private var drawerOverlay: FrameLayout? = null
    private var drawerContent: LinearLayout? = null
    private var drawerSearch: EditText? = null
    private var drawerEmpty: TextView? = null

    private var cachedApps: List<HomeApp>? = null
    private var cachedSignature: String? = null
    private var renderedApps: List<HomeApp>? = null
    private var loadToken = 0
    private var currentPage = 1
    private var pageWidth = 1
    private var screenHeight = 1
    private var columns = 4
    private var rows = 5
    private var cellHeight = 100
    private var statusBar = 24
    private var navBar = 24
    private var headerHeight = 100
    private var bottomHeight = 160
    private var builtSignature: String? = null
    private var pendingWidgetId = -1
    private var pendingWidgetProvider: ComponentName? = null
    private var draggingWidgetId = -1
    private var contentInset = 0
    private var compactHeader = false
    private var dockPx = 148
    private var renderedFoldersSignature: String? = null
    private var folderOverlay: FrameLayout? = null
    private var promptOverlay: FrameLayout? = null
    private var drawerScroll: ScrollView? = null
    private var drawerFastBar: LinearLayout? = null
    private var drawerBubble: TextView? = null
    private var drawerLetters: List<Char> = emptyList()
    private var drawerLetterPositions: Map<Char, Int> = emptyMap()
    private var drawerSectionViews: Map<Char, View> = emptyMap()
    private var gestureDownX = 0f
    private var gestureDownY = 0f
    private var gestureDownTime = 0L
    private var gestureTracking = false

    private val clockHandler = Handler(Looper.getMainLooper())
    private val timeFormat = SimpleDateFormat("HH:mm", Locale.getDefault())
    private val dateFormat = SimpleDateFormat("EEEE, d MMMM", Locale.getDefault())

    private val clockRunnable = object : Runnable {
        override fun run() {
            updateClock()
            clockHandler.postDelayed(this, 30_000L)
        }
    }

    private val packageReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            cachedApps = null
            cachedSignature = null
            loadApps()
        }
    }

    @Suppress("DEPRECATION")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
        window.statusBarColor = Color.TRANSPARENT
        window.navigationBarColor = Color.TRANSPARENT
        window.decorView.systemUiVisibility =
            View.SYSTEM_UI_FLAG_LAYOUT_STABLE or
                View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN or
                View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
        window.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
        // Rotation recreates the activity; keep the user on the same page.
        currentPage = savedInstanceState?.getInt(STATE_PAGE, 0) ?: 0
        widgetHost = AppWidgetHost(this, LAUNCHER_WIDGET_HOST)
        builtSignature = uiSignature()
        computeMetrics()
        buildRoot()
        registerPackageReceiver()
    }

    override fun onStart() {
        super.onStart()
        runCatching { widgetHost.startListening() }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putInt(STATE_PAGE, currentPage)
    }

    override fun onStop() {
        super.onStop()
        runCatching { widgetHost.stopListening() }
    }

    override fun onResume() {
        super.onResume()
        val signature = uiSignature()
        if (builtSignature != null && signature != builtSignature) {
            recreate()
            return
        }
        builtSignature = signature
        applyWallpaper()
        updateClock()
        clockHandler.removeCallbacks(clockRunnable)
        clockHandler.post(clockRunnable)
        loadApps()
    }

    override fun onPause() {
        super.onPause()
        clockHandler.removeCallbacks(clockRunnable)
        hideLauncherMenu()
        hideAppDrawer(immediate = true)
        hideFolder()
        hidePrompt()
    }

    override fun onDestroy() {
        super.onDestroy()
        clockHandler.removeCallbacks(clockRunnable)
        runCatching { widgetHost.stopListening() }
        if (pendingWidgetId >= 0) {
            runCatching { widgetHost.deleteAppWidgetId(pendingWidgetId) }
        }
        runCatching { unregisterReceiver(packageReceiver) }
    }

    override fun onBackPressed() {
        if (promptOverlay != null) {
            hidePrompt()
            return
        }
        if (folderOverlay != null) {
            hideFolder()
            return
        }
        if (drawerOverlay != null) {
            hideAppDrawer()
            return
        }
        if (menuOverlay != null) {
            hideLauncherMenu()
            return
        }
        if (!isDefaultHome()) super.onBackPressed()
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != REQUEST_BIND_WIDGET) return
        val widgetId = pendingWidgetId
        val provider = pendingWidgetProvider
        pendingWidgetId = -1
        pendingWidgetProvider = null
        if (widgetId < 0) return
        if (resultCode == Activity.RESULT_OK && provider != null) {
            val manager = AppWidgetManager.getInstance(this)
            if (runCatching { manager.bindAppWidgetIdIfAllowed(widgetId, provider) }.getOrDefault(false)) {
                attachWidget(widgetId)
            } else {
                runCatching { widgetHost.deleteAppWidgetId(widgetId) }
                toast("Không gắn được widget")
            }
        } else {
            runCatching { widgetHost.deleteAppWidgetId(widgetId) }
        }
    }

    /** Swipe up from the lower half of an app page opens the frosted drawer. */
    override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
        when (ev.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                gestureDownX = ev.rawX
                gestureDownY = ev.rawY
                gestureDownTime = ev.eventTime
                gestureTracking = drawerOverlay == null &&
                    menuOverlay == null &&
                    folderOverlay == null &&
                    promptOverlay == null &&
                    currentPage != 0 &&
                    ev.rawY > screenHeight * 0.40f
            }
            MotionEvent.ACTION_UP -> {
                if (gestureTracking) {
                    val dx = ev.rawX - gestureDownX
                    val dy = ev.rawY - gestureDownY
                    val duration = ev.eventTime - gestureDownTime
                    if (duration in 40..380 &&
                        dy < -dp(90) &&
                        abs(dx) < dp(56) &&
                        abs(dy) > abs(dx) * 1.6f
                    ) {
                        showAppDrawer(focusSearch = false)
                    }
                }
                gestureTracking = false
            }
            MotionEvent.ACTION_CANCEL -> gestureTracking = false
        }
        return super.dispatchTouchEvent(ev)
    }

    // --- Layout -----------------------------------------------------------

    private fun computeMetrics() {
        val metrics = resources.displayMetrics
        statusBar = systemBarHeight("status_bar_height").takeIf { it > 0 } ?: dp(24)
        navBar = systemBarHeight("navigation_bar_height").takeIf { it > 0 } ?: dp(24)
        pageWidth = metrics.widthPixels.coerceAtLeast(1)
        screenHeight = metrics.heightPixels.coerceAtLeast(1)
        val widthDp = (metrics.widthPixels / metrics.density).toInt()
        val heightDp = (metrics.heightPixels / metrics.density).toInt()
        // Landscape phones get a slimmer clock and dock so rows stay usable.
        compactHeader = heightDp < 500 ||
            (widthDp > heightDp * 1.25f && heightDp < 620)
        val prefColumns = AppPrefs.launcherColumns(this)
        columns = if (prefColumns > 0) {
            prefColumns
        } else if (widthDp >= 600) {
            (widthDp / 88).coerceIn(5, 7)
        } else {
            (widthDp / 92).coerceIn(4, 6)
        }
        // Wide windows/tablets centre a phone-width column instead of
        // stretching the dock, search bar and widget page edge to edge.
        contentInset = if (widthDp >= 600) {
            ((metrics.widthPixels - dp(560)) / 2).coerceAtLeast(0)
        } else {
            0
        }
        headerHeight = if (!AppPrefs.launcherShowClock(this)) {
            dp(if (compactHeader) 8 else 16)
        } else {
            dp(if (compactHeader) 74 else 102)
        }
        dockPx = dp(if (compactHeader) 64 else 74)
        val search = if (AppPrefs.launcherSearchBar(this)) dp(50) else 0
        bottomHeight = search + dp(if (compactHeader) 8 else 12) + dp(8) + dockPx +
            dp(if (compactHeader) 8 else 14)
        val available = metrics.heightPixels - statusBar - navBar - headerHeight - bottomHeight - dp(8)
        rows = (available / dp(if (compactHeader) 72 else 82))
            .coerceIn(if (compactHeader) 2 else 3, 6)
        cellHeight = (available / rows).coerceAtLeast(dp(if (compactHeader) 66 else 78))
    }

    private fun buildRoot() {
        val frame = FrameLayout(this)
        root = frame
        val wallpaper = ImageView(this).apply {
            scaleType = ImageView.ScaleType.CENTER_CROP
            setBackground(GlassUi.pageBackground())
        }
        wallpaperView = wallpaper
        frame.addView(wallpaper, match())
        frame.addView(View(this).apply {
            background = GradientDrawable(
                GradientDrawable.Orientation.TOP_BOTTOM,
                intArrayOf(0x33000000, 0x59000000)
            )
        }, match())

        val pages = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        pagesContainer = pages
        val snapPager = SnapPager(this)
        pager = snapPager
        snapPager.pageWidth = pageWidth
        snapPager.alpha = 0f
        snapPager.onPageChanged = { page ->
            currentPage = page
            updateDots(page)
        }
        snapPager.addView(
            pages,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        )
        frame.addView(snapPager, match())

        buildWidgetPage()

        // Scrims the clock area: pages (and the widget page once scrolled)
        // slide underneath a soft fade instead of colliding with the time.
        frame.addView(
            View(this).apply {
                background = GradientDrawable(
                    GradientDrawable.Orientation.TOP_BOTTOM,
                    intArrayOf(
                        Color.argb(214, 4, 9, 16),
                        Color.argb(120, 4, 9, 16),
                        Color.argb(0, 4, 9, 16)
                    )
                )
            },
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                statusBar + headerHeight + dp(28),
                Gravity.TOP
            )
        )

        if (AppPrefs.launcherShowClock(this)) {
            frame.addView(
                buildHeader(),
                FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply {
                    gravity = Gravity.TOP or Gravity.START
                    topMargin = statusBar + dp(if (compactHeader) 2 else 8)
                    marginStart = dp(22) + contentInset
                }
            )
        }

        frame.addView(
            buildBottomChrome(),
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                gravity = Gravity.BOTTOM
                setMargins(0, 0, 0, navBar + dp(6))
            }
        )

        setContentView(frame)
        applyWallpaper()
    }

    private fun buildHeader(): LinearLayout {
        val header = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        clockView = TextView(this).apply {
            text = "00:00"
            textSize = if (compactHeader) 31f else 46f
            setTextColor(GlassUi.TEXT_PRIMARY)
            setTypeface(typeface, Typeface.BOLD)
            includeFontPadding = false
            letterSpacing = -0.02f
            setShadowLayer(10f, 0f, 2f, 0xB3000000.toInt())
        }
        header.addView(clockView)
        dateView = TextView(this).apply {
            text = ""
            textSize = if (compactHeader) 11.5f else 13f
            setTextColor(GlassUi.TEXT_SECONDARY)
            includeFontPadding = false
            setShadowLayer(6f, 0f, 1f, 0xB3000000.toInt())
            setPadding(0, dp(if (compactHeader) 3 else 6), 0, 0)
        }
        header.addView(dateView)
        return header
    }

    private fun buildBottomChrome(): LinearLayout {
        val chrome = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
        }
        if (AppPrefs.launcherSearchBar(this)) {
            chrome.addView(
                searchPill(),
                LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    dp(42)
                ).apply {
                    marginStart = dp(16) + contentInset
                    marginEnd = dp(16) + contentInset
                    bottomMargin = dp(8)
                }
            )
        }
        val dots = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
        }
        dotsRow = dots
        chrome.addView(
            dots,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                dp(12)
            ).apply { bottomMargin = dp(8) }
        )
        val dock = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(6), dp(6), dp(6), dp(6))
            background = LiquidGlass.panel(
                this@PanelsHomeActivity,
                if (compactHeader) 32 else 37,
                alpha = 0.30f
            )
        }
        dockRow = dock
        chrome.addView(
            dock,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                dockPx
            ).apply {
                marginStart = dp(12) + contentInset
                marginEnd = dp(12) + contentInset
            }
        )
        return chrome
    }

    private fun searchPill(): LinearLayout = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        background = LiquidGlass.panel(this@PanelsHomeActivity, 21, alpha = 0.24f)
        setPadding(dp(14), 0, dp(14), 0)
        isClickable = true
        isFocusable = true
        setOnClickListener { showAppDrawer(focusSearch = true) }
        addView(
            LucideGlyphView(this@PanelsHomeActivity, "search", GlassUi.TEXT_SECONDARY),
            LinearLayout.LayoutParams(dp(17), dp(17))
        )
        addView(TextView(this@PanelsHomeActivity).apply {
            text = "Tìm kiếm ứng dụng"
            textSize = 13f
            setTextColor(GlassUi.TEXT_SECONDARY)
            includeFontPadding = false
            setPadding(dp(10), 0, 0, 0)
        }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
    }

    // --- Pages ------------------------------------------------------------

    private fun buildWidgetPage() {
        val container = pagesContainer ?: return
        val page = ScrollView(this).apply {
            layoutParams = LinearLayout.LayoutParams(pageWidth, screenHeight)
            isFillViewport = true
            isVerticalScrollBarEnabled = false
        }
        val inner = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(
                dp(14) + contentInset,
                statusBar + headerHeight + dp(6),
                dp(14) + contentInset,
                navBar + bottomHeight + dp(10)
            )
        }
        inner.addView(TextView(this).apply {
            text = "Trang tiện ích"
            textSize = 13f
            setTextColor(GlassUi.TEXT_SECONDARY)
            includeFontPadding = false
            setShadowLayer(4f, 0f, 1f, 0x99000000.toInt())
        })
        val widgets = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, dp(10), 0, 0)
        }
        widgetArea = widgets
        widgets.setOnDragListener { view, event -> handleWidgetDrag(view, event) }
        inner.addView(widgets)
        val shortcuts = GridLayout(this).apply {
            columnCount = columns
            useDefaultMargins = false
            visibility = View.GONE
            setPadding(0, dp(10), 0, 0)
        }
        shortcutGrid = shortcuts
        inner.addView(shortcuts)

        val hint = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(0, dp(34), 0, 0)
        }
        widgetEmptyHint = hint
        hint.addView(TextView(this).apply {
            text = "Nhấn giữ vùng trống để thêm widget, hoặc dùng các nút bên dưới."
            textSize = 12f
            setTextColor(GlassUi.TEXT_MUTED)
            gravity = Gravity.CENTER
            includeFontPadding = false
        })
        hint.addView(GlassUi.actionButton(this, "Thêm widget") { addWidget() })
        hint.addView(GlassUi.actionButton(this, "Thêm lối tắt") { addShortcut() })
        inner.addView(hint)

        page.addView(
            inner,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        )
        setPageLongPress(page)
        setPageLongPress(inner)
        container.addView(page)
        restoreWidgets()
        renderShortcuts()
    }

    private fun buildAppsPage(entries: List<HomeEntry>): ScrollView {
        val page = ScrollView(this).apply {
            layoutParams = LinearLayout.LayoutParams(pageWidth, screenHeight)
            isFillViewport = true
            isVerticalScrollBarEnabled = false
        }
        val inner = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(
                dp(10) + contentInset,
                statusBar + headerHeight,
                dp(10) + contentInset,
                navBar + bottomHeight + dp(6)
            )
        }
        val grid = GridLayout(this).apply {
            columnCount = columns
            useDefaultMargins = false
        }
        entries.forEachIndexed { index, entry ->
            val cell = when (entry) {
                is HomeEntry.App -> appCell(entry.app)
                is HomeEntry.Folder -> folderCell(entry.folder)
            }
            grid.addView(
                cell,
                GridLayout.LayoutParams(
                    GridLayout.spec(index / columns),
                    GridLayout.spec(index % columns, 1f)
                ).apply {
                    width = 0
                    height = cellHeight
                }
            )
        }
        inner.addView(
            grid,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        )
        setPageLongPress(page)
        setPageLongPress(inner)
        setPageLongPress(grid)
        page.addView(
            inner,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        )
        return page
    }

    private fun setPageLongPress(view: View) {
        view.setOnLongClickListener {
            showLauncherMenu()
            true
        }
    }

    private fun buildAppPages(entries: List<HomeEntry>) {
        val container = pagesContainer ?: return
        val snapPager = pager ?: return
        while (container.childCount > 1) {
            container.removeViewAt(container.childCount - 1)
        }
        val capacity = (columns * rows).coerceAtLeast(1)
        val pageCount = ((entries.size + capacity - 1) / capacity).coerceAtLeast(1)
        for (index in 0 until pageCount) {
            val from = index * capacity
            val to = minOf(entries.size, from + capacity)
            container.addView(buildAppsPage(entries.subList(from, to)))
        }
        snapPager.pageCount = pageCount + 1
        buildDots(pageCount)
        val target = currentPage.coerceIn(0, snapPager.pageCount - 1)
        currentPage = target
        snapPager.post {
            snapPager.scrollTo(target * pageWidth, 0)
            snapPager.alpha = 1f
        }
        updateDots(target)
    }

    private fun buildDots(pages: Int) {
        val row = dotsRow ?: return
        row.removeAllViews()
        for (index in 0 until pages) {
            row.addView(
                View(this),
                LinearLayout.LayoutParams(dp(6), dp(6)).apply { marginEnd = dp(5) }
            )
        }
    }

    private fun updateDots(page: Int) {
        val row = dotsRow ?: return
        for (index in 0 until row.childCount) {
            val dot = row.getChildAt(index)
            val params = dot.layoutParams as? LinearLayout.LayoutParams ?: continue
            val active = index == page - 1
            params.width = dp(if (active) 18 else 6)
            params.height = dp(6)
            params.marginEnd = dp(5)
            dot.layoutParams = params
            dot.background = GradientDrawable().apply {
                cornerRadius = dp(3).toFloat()
                setColor(if (active) GlassUi.ACCENT else Color.argb(110, 255, 255, 255))
            }
        }
    }

    // --- App cells --------------------------------------------------------

    private fun appCell(app: HomeApp): LinearLayout = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
        setPadding(dp(2), dp(8), dp(2), dp(4))
        isClickable = true
        isFocusable = true
        setOnClickListener { openApp(app) }
        setOnLongClickListener {
            showAppMenu(app)
            true
        }
        LiquidGlass.pressFeedback(this)
        val iconSize = (cellHeight - dp(32)).coerceIn(dp(40), dp(56))
        addView(
            ImageView(this@PanelsHomeActivity).apply {
                setImageDrawable(app.icon)
                scaleType = ImageView.ScaleType.FIT_CENTER
                contentDescription = app.label
            },
            LinearLayout.LayoutParams(iconSize, iconSize)
        )
        if (AppPrefs.launcherShowLabels(this@PanelsHomeActivity)) {
            addView(
                TextView(this@PanelsHomeActivity).apply {
                    text = app.label
                    textSize = 11f
                    maxLines = 1
                    ellipsize = TextUtils.TruncateAt.END
                    gravity = Gravity.CENTER
                    setTextColor(GlassUi.TEXT_PRIMARY)
                    includeFontPadding = false
                    setShadowLayer(4f, 0f, 1f, 0xB3000000.toInt())
                    setPadding(dp(2), dp(6), dp(2), 0)
                },
                LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                )
            )
        }
    }

    private fun drawerCell(app: HomeApp): LinearLayout = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
        setPadding(dp(2), dp(8), dp(2), dp(2))
        isClickable = true
        isFocusable = true
        setOnClickListener {
            hideAppDrawer(immediate = true)
            openApp(app)
        }
        setOnLongClickListener {
            showAppMenu(app)
            true
        }
        LiquidGlass.pressFeedback(this)
        addView(
            ImageView(this@PanelsHomeActivity).apply {
                setImageDrawable(app.icon)
                scaleType = ImageView.ScaleType.FIT_CENTER
                contentDescription = app.label
            },
            LinearLayout.LayoutParams(dp(46), dp(46))
        )
        addView(
            TextView(this@PanelsHomeActivity).apply {
                text = app.label
                textSize = 10.5f
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
                gravity = Gravity.CENTER
                setTextColor(GlassUi.TEXT_PRIMARY)
                includeFontPadding = false
                setPadding(dp(2), dp(5), dp(2), 0)
            },
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        )
    }

    private fun folderCell(folder: LauncherFolder): LinearLayout = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
        setPadding(dp(2), dp(8), dp(2), dp(4))
        isClickable = true
        isFocusable = true
        setOnClickListener { showFolder(folder) }
        setOnLongClickListener {
            showFolderMenu(folder)
            true
        }
        LiquidGlass.pressFeedback(this)
        val iconSize = (cellHeight - dp(32)).coerceIn(dp(40), dp(56))
        val byComponent = cachedApps.orEmpty().associateBy { it.component.flattenToString() }
        val previewApps = folder.apps.take(4).mapNotNull { byComponent[it] }
        val tile = FrameLayout(this@PanelsHomeActivity).apply {
            background = LiquidGlass.panel(this@PanelsHomeActivity, 16, alpha = 0.30f)
        }
        val mini = GridLayout(this@PanelsHomeActivity).apply {
            columnCount = 2
            useDefaultMargins = false
            val inset = dp(7)
            setPadding(inset, inset, inset, inset)
        }
        for (index in 0 until 4) {
            val preview = previewApps.getOrNull(index)
            mini.addView(
                ImageView(this@PanelsHomeActivity).apply {
                    setImageDrawable(preview?.icon)
                    scaleType = ImageView.ScaleType.FIT_CENTER
                },
                GridLayout.LayoutParams(
                    GridLayout.spec(index / 2, 1f),
                    GridLayout.spec(index % 2, 1f)
                ).apply {
                    width = 0
                    height = 0
                }
            )
        }
        tile.addView(
            mini,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        )
        addView(tile, LinearLayout.LayoutParams(iconSize, iconSize))
        addView(
            TextView(this@PanelsHomeActivity).apply {
                text = folder.name
                textSize = 10.5f
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
                gravity = Gravity.CENTER
                setTextColor(GlassUi.TEXT_PRIMARY)
                includeFontPadding = false
                setShadowLayer(4f, 0f, 1f, 0xB3000000.toInt())
                setPadding(0, dp(4), 0, 0)
            },
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        )
    }

    // --- Apps -------------------------------------------------------------

    private fun loadApps() {
        val signature = "${AppPrefs.iconPackEnabled(this)}|${AppPrefs.iconPackPackage(this)}"
        val cached = cachedApps
        if (cached != null && signature == cachedSignature) {
            renderAll(cached)
            return
        }
        val token = ++loadToken
        Thread {
            val apps = runCatching { queryApps() }.getOrElse { emptyList() }
            runOnUiThread {
                if (token != loadToken || isFinishing || isDestroyed) return@runOnUiThread
                cachedApps = apps
                cachedSignature = signature
                renderAll(apps)
            }
        }.start()
    }

    private fun queryApps(): List<HomeApp> {
        val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        @Suppress("DEPRECATION")
        val resolved = packageManager.queryIntentActivities(intent, 0)
        val seen = HashSet<String>()
        val apps = ArrayList<HomeApp>()
        resolved.forEach { info ->
            val activityInfo = info.activityInfo ?: return@forEach
            val component = ComponentName(activityInfo.packageName, activityInfo.name)
            val flat = component.flattenToString()
            if (!seen.add(flat)) return@forEach
            val label = runCatching { info.loadLabel(packageManager).toString() }
                .getOrDefault(activityInfo.packageName)
            if (label.isEmpty()) return@forEach
            val original = runCatching { packageManager.getActivityIcon(component) }.getOrNull()
            val icon = IconPacks.resolve(this, PanelItemType.APP, flat, original, dp(52)) ?: original
            apps.add(HomeApp(component, label, icon))
        }
        return apps.sortedBy { it.label.lowercase(Locale.getDefault()) }
    }

    private fun renderAll(apps: List<HomeApp>) {
        val container = pagesContainer
        val folders = sanitizeFolders(apps)
        val foldersSignature = folders.joinToString(";") {
            "${it.id}:${it.name}:${it.apps.joinToString(",")}"
        }
        if (apps !== renderedApps ||
            foldersSignature != renderedFoldersSignature ||
            container == null ||
            container.childCount <= 1
        ) {
            buildAppPages(homeEntries(apps, folders))
            renderedApps = apps
            renderedFoldersSignature = foldersSignature
        }
        renderDock(apps)
        if (drawerOverlay != null) {
            renderDrawer(drawerSearch?.text?.toString().orEmpty())
        }
    }

    private sealed class HomeEntry {
        class App(val app: HomeApp) : HomeEntry()
        class Folder(val folder: LauncherFolder) : HomeEntry()
    }

    private fun homeEntries(
        apps: List<HomeApp>,
        folders: List<LauncherFolder>
    ): List<HomeEntry> {
        val inFolder = HashSet<String>()
        val folderByApp = HashMap<String, LauncherFolder>()
        folders.forEach { folder ->
            folder.apps.forEach { flat ->
                inFolder.add(flat)
                folderByApp[flat] = folder
            }
        }
        val entries = ArrayList<HomeEntry>()
        val added = HashSet<String>()
        apps.forEach { app ->
            val flat = app.component.flattenToString()
            if (flat in inFolder) {
                val folder = folderByApp[flat]
                if (folder != null && added.add(folder.id)) {
                    entries.add(HomeEntry.Folder(folder))
                }
            } else {
                entries.add(HomeEntry.App(app))
            }
        }
        return entries
    }

    /** Drops uninstalled members (and empty folders) from persisted folders. */
    private fun sanitizeFolders(apps: List<HomeApp>): List<LauncherFolder> {
        val saved = AppPrefs.launcherFolders(this)
        if (saved.isEmpty()) return saved
        val alive = apps.map { it.component.flattenToString() }.toHashSet()
        var changed = false
        val cleaned = saved.map { folder ->
            val kept = folder.apps.filter { it in alive }
            if (kept.size != folder.apps.size) changed = true
            folder.copy(apps = kept)
        }.filter { folder ->
            val keep = folder.apps.isNotEmpty()
            if (!keep) changed = true
            keep
        }
        if (changed) AppPrefs.setLauncherFolders(this, cleaned)
        return cleaned
    }

    private fun savedFolders(): List<LauncherFolder> = AppPrefs.launcherFolders(this)

    private fun saveFolders(folders: List<LauncherFolder>) {
        AppPrefs.setLauncherFolders(this, folders)
        if (cachedApps != null) {
            renderAll(cachedApps.orEmpty())
        } else {
            loadApps()
        }
    }

    private fun folderOf(flat: String): LauncherFolder? =
        savedFolders().firstOrNull { flat in it.apps }

    private fun openApp(app: HomeApp) {
        hideLauncherMenu()
        hideAppDrawer(immediate = true)
        val launch: () -> Unit = {
            val intent = Intent(Intent.ACTION_MAIN)
                .addCategory(Intent.CATEGORY_LAUNCHER)
                .setComponent(app.component)
                .addFlags(
                    Intent.FLAG_ACTIVITY_NEW_TASK or
                        Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED
                )
            runCatching { startActivity(intent) }.onFailure {
                toast("Không mở được ${app.label}")
            }
        }
        val effect = AppPrefs.launcherOpenEffect(this)
        val target = pager
        if (effect == "none" || target == null) {
            launch()
            return
        }
        if (effect == "zoom") {
            target.animate()
                .alpha(0.25f)
                .scaleX(0.92f)
                .scaleY(0.92f)
                .setDuration(130L)
                .withEndAction {
                    launch()
                    target.alpha = 1f
                    target.scaleX = 1f
                    target.scaleY = 1f
                }
                .start()
        } else {
            target.animate()
                .alpha(0.35f)
                .setDuration(110L)
                .withEndAction {
                    launch()
                    target.alpha = 1f
                }
                .start()
        }
    }

    private fun openPackageInfo(app: HomeApp) {
        val intent = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS)
            .setData(Uri.parse("package:${app.component.packageName}"))
        runCatching { startActivity(intent) }.onFailure {
            toast("Không mở được thông tin ứng dụng")
        }
    }

    private fun showAppMenu(app: HomeApp) {
        val flat = app.component.flattenToString()
        val docked = effectiveDock().contains(flat)
        val items = ArrayList<GlassDialogs.Item>()
        items.add(GlassDialogs.Item("open", "Mở ứng dụng", glyph = "arrow-up-right"))
        if (docked) {
            items.add(GlassDialogs.Item("undock", "Bỏ khỏi dock", glyph = "circle-minus"))
        } else {
            items.add(GlassDialogs.Item("dock", "Ghim vào dock", glyph = "panel-top"))
        }
        val folder = folderOf(flat)
        if (folder != null) {
            items.add(
                GlassDialogs.Item(
                    "unfolder",
                    "Bỏ khỏi thư mục “${folder.name}”",
                    glyph = "circle-minus"
                )
            )
        } else {
            items.add(GlassDialogs.Item("newfolder", "Tạo thư mục", glyph = "folder-plus"))
            if (savedFolders().isNotEmpty()) {
                items.add(GlassDialogs.Item("addfolder", "Thêm vào thư mục", glyph = "folder"))
            }
        }
        items.add(GlassDialogs.Item("info", "Thông tin ứng dụng", glyph = "app-window"))
        GlassDialogs.show(
            this,
            app.label,
            items,
            subtitle = app.component.packageName
        ) { picked ->
            when (picked.id) {
                "open" -> openApp(app)
                "dock" -> addToDock(app)
                "undock" -> removeFromDock(app)
                "newfolder" -> createFolder(app)
                "addfolder" -> addToFolder(app)
                "unfolder" -> removeFromFolder(app)
                "info" -> openPackageInfo(app)
            }
        }
    }

    // --- Folders ----------------------------------------------------------

    private fun createFolder(app: HomeApp) {
        promptText("Tên thư mục", "Thư mục mới") { name ->
            val label = name.ifBlank { "Thư mục mới" }
            val folders = savedFolders().toMutableList()
            val existing = folderOf(app.component.flattenToString())
            if (existing != null) {
                toast("Ứng dụng đã ở trong thư mục “${existing.name}”")
                return@promptText
            }
            folders.add(
                LauncherFolder(
                    id = "f" + System.currentTimeMillis(),
                    name = label,
                    apps = listOf(app.component.flattenToString())
                )
            )
            saveFolders(folders)
            toast("Đã tạo thư mục “$label”")
        }
    }

    private fun addToFolder(app: HomeApp) {
        val flat = app.component.flattenToString()
        val folders = savedFolders()
        if (folders.isEmpty()) return
        val items = folders.map { folder ->
            GlassDialogs.Item(folder.id, folder.name, caption = "${folder.apps.size} ứng dụng")
        }
        GlassDialogs.show(
            this,
            "Thêm vào thư mục",
            items,
            subtitle = app.label
        ) { picked ->
            val current = savedFolders().toMutableList()
            val index = current.indexOfFirst { it.id == picked.id }
            if (index < 0) return@show
            val folder = current[index]
            if (flat in folder.apps) {
                toast("Ứng dụng đã ở trong thư mục này")
                return@show
            }
            current[index] = folder.copy(apps = folder.apps + flat)
            saveFolders(current)
            toast("Đã thêm vào “${folder.name}”")
        }
    }

    private fun removeFromFolder(app: HomeApp) {
        val flat = app.component.flattenToString()
        val folder = folderOf(flat) ?: return
        val folders = savedFolders().mapNotNull { current ->
            if (current.id != folder.id) {
                current
            } else {
                val kept = current.apps.filterNot { it == flat }
                // A folder with a single remaining app dissolves back into the grid.
                if (kept.size < 2) null else current.copy(apps = kept)
            }
        }
        saveFolders(folders)
        hideFolder()
        toast("Đã bỏ khỏi thư mục “${folder.name}”")
    }

    /** Adds more apps from the folder window's "+" button. */
    private fun addAppsToFolder(folder: LauncherFolder) {
        val present = folder.apps.toHashSet()
        val candidates = cachedApps.orEmpty().filter {
            it.component.flattenToString() !in present
        }
        if (candidates.isEmpty()) {
            toast("Đã có mọi ứng dụng trong thư mục")
            return
        }
        val items = candidates.map { app ->
            GlassDialogs.Item(
                id = app.component.flattenToString(),
                label = app.label,
                caption = app.component.packageName,
                iconDrawable = app.icon
            )
        }
        GlassDialogs.show(
            this,
            "Thêm vào “${folder.name}”",
            items,
            subtitle = "${folder.apps.size} ứng dụng trong thư mục"
        ) { picked ->
            val updated = savedFolders().map { current ->
                if (current.id == folder.id && picked.id !in current.apps) {
                    current.copy(apps = current.apps + picked.id)
                } else {
                    current
                }
            }
            saveFolders(updated)
            hideFolder()
            savedFolders().firstOrNull { it.id == folder.id }?.let { showFolder(it) }
        }
    }

    private fun showFolderMenu(folder: LauncherFolder) {
        val items = listOf(
            GlassDialogs.Item("open", "Mở thư mục", glyph = "folder"),
            GlassDialogs.Item("rename", "Đổi tên thư mục", glyph = "pencil"),
            GlassDialogs.Item("delete", "Xoá thư mục", glyph = "trash-2")
        )
        GlassDialogs.show(
            this,
            folder.name,
            items,
            subtitle = "${folder.apps.size} ứng dụng"
        ) { picked ->
            when (picked.id) {
                "open" -> showFolder(folder)
                "rename" -> promptText("Đổi tên thư mục", folder.name) { name ->
                    val updated = savedFolders().map {
                        if (it.id == folder.id) it.copy(name = name.ifBlank { folder.name }) else it
                    }
                    saveFolders(updated)
                }
                "delete" -> GlassDialogs.confirm(
                    this,
                    "Xoá thư mục “${folder.name}”?",
                    "Các ứng dụng sẽ trở lại màn hình chính."
                ) {
                    saveFolders(savedFolders().filterNot { it.id == folder.id })
                    hideFolder()
                    toast("Đã xoá thư mục")
                }
            }
        }
    }

    // --- Folder window ----------------------------------------------------

    private fun showFolder(folder: LauncherFolder) {
        hideLauncherMenu()
        hideAppDrawer(immediate = true)
        hideFolder()
        val byComponent = cachedApps.orEmpty().associateBy { it.component.flattenToString() }
        val items = folder.apps.mapNotNull { byComponent[it] }
        if (items.isEmpty()) {
            toast("Thư mục trống")
            return
        }
        val overlay = FrameLayout(this).apply {
            isClickable = true
            isFocusable = true
            setOnClickListener { hideFolder() }
        }
        val backdrop = LiquidGlass.blurredBackdrop(this, pageWidth, screenHeight)
        if (backdrop != null) {
            overlay.addView(
                ImageView(this).apply {
                    scaleType = ImageView.ScaleType.CENTER_CROP
                    setImageBitmap(backdrop)
                },
                match()
            )
        }
        overlay.addView(
            View(this).apply {
                setBackgroundColor(Color.argb(if (backdrop != null) 150 else 220, 5, 10, 18))
            },
            match()
        )

        val window = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(16), dp(16), dp(10))
            isClickable = true
            background = LiquidGlass.panel(this@PanelsHomeActivity, 28, alpha = 0.34f)
        }
        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(4), 0, 0, dp(8))
        }
        header.addView(
            TextView(this).apply {
                text = folder.name
                textSize = 15f
                setTypeface(typeface, Typeface.BOLD)
                setTextColor(GlassUi.TEXT_PRIMARY)
                includeFontPadding = false
            },
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        )
        header.addView(
            FrameLayout(this).apply {
                background = GlassUi.glassSurface(this@PanelsHomeActivity, 17)
                isClickable = true
                isFocusable = true
                contentDescription = "Thêm ứng dụng vào thư mục"
                setOnClickListener { addAppsToFolder(folder) }
                addView(
                    LucideGlyphView(this@PanelsHomeActivity, "plus", GlassUi.ACCENT),
                    FrameLayout.LayoutParams(dp(16), dp(16), Gravity.CENTER)
                )
            },
            LinearLayout.LayoutParams(dp(34), dp(34))
        )
        window.addView(header)
        val grid = GridLayout(this).apply {
            columnCount = 4
            useDefaultMargins = false
        }
        items.forEachIndexed { index, app ->
            grid.addView(
                folderAppCell(app, folder),
                GridLayout.LayoutParams(
                    GridLayout.spec(index / 4),
                    GridLayout.spec(index % 4, 1f)
                ).apply {
                    width = 0
                    height = dp(86)
                }
            )
        }
        val rows = (items.size + 3) / 4
        val gridHeight = rows * dp(86)
        val maxGrid = (screenHeight - statusBar - navBar - dp(130)).coerceAtLeast(dp(150))
        val scroller = ScrollView(this).apply {
            isVerticalScrollBarEnabled = false
            addView(
                grid,
                FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    gridHeight
                )
            )
        }
        window.addView(
            scroller,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                minOf(gridHeight, maxGrid)
            )
        )
        val width = minOf(
            pageWidth - dp(40) - contentInset * 2,
            dp(if (contentInset > 0) 480 else 380)
        ).coerceAtLeast(dp(240))
        overlay.addView(
            window,
            FrameLayout.LayoutParams(
                width,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.CENTER
            )
        )
        overlay.alpha = 0f
        root.addView(overlay, match())
        folderOverlay = overlay
        overlay.animate().alpha(1f).setDuration(140L).start()
        LiquidGlass.springScaleIn(window)
    }

    private fun folderAppCell(app: HomeApp, folder: LauncherFolder): LinearLayout =
        LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
            setPadding(dp(2), dp(6), dp(2), dp(2))
            isClickable = true
            isFocusable = true
            setOnClickListener {
                hideFolder()
                openApp(app)
            }
            setOnLongClickListener {
                showFolderAppMenu(app, folder)
                true
            }
            LiquidGlass.pressFeedback(this)
            addView(
                ImageView(this@PanelsHomeActivity).apply {
                    setImageDrawable(app.icon)
                    scaleType = ImageView.ScaleType.FIT_CENTER
                    contentDescription = app.label
                },
                LinearLayout.LayoutParams(dp(46), dp(46))
            )
            addView(
                TextView(this@PanelsHomeActivity).apply {
                    text = app.label
                    textSize = 10.5f
                    maxLines = 1
                    ellipsize = TextUtils.TruncateAt.END
                    gravity = Gravity.CENTER
                    setTextColor(GlassUi.TEXT_PRIMARY)
                    includeFontPadding = false
                    setPadding(0, dp(4), 0, 0)
                },
                LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                )
            )
        }

    private fun showFolderAppMenu(app: HomeApp, folder: LauncherFolder) {
        val items = listOf(
            GlassDialogs.Item("open", "Mở ứng dụng", glyph = "arrow-up-right"),
            GlassDialogs.Item("remove", "Bỏ khỏi thư mục", glyph = "circle-minus"),
            GlassDialogs.Item("info", "Thông tin ứng dụng", glyph = "app-window")
        )
        GlassDialogs.show(this, app.label, items, subtitle = folder.name) { picked ->
            when (picked.id) {
                "open" -> {
                    hideFolder()
                    openApp(app)
                }
                "remove" -> {
                    hideFolder()
                    removeFromFolder(app)
                }
                "info" -> openPackageInfo(app)
            }
        }
    }

    private fun hideFolder() {
        val overlay = folderOverlay ?: return
        folderOverlay = null
        overlay.animate().alpha(0f).setDuration(110L)
            .withEndAction { root.removeView(overlay) }
            .start()
    }

    private fun promptText(title: String, initial: String, onAccept: (String) -> Unit) {
        if (promptOverlay != null) return
        val overlay = FrameLayout(this).apply {
            isClickable = true
            isFocusable = true
            setOnClickListener { hidePrompt() }
        }
        overlay.addView(
            View(this).apply { setBackgroundColor(Color.argb(190, 0, 0, 0)) },
            match()
        )
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(18), dp(16), dp(18), dp(12))
            isClickable = true
            background = LiquidGlass.panel(this@PanelsHomeActivity, 24, alpha = 0.38f)
        }
        card.addView(TextView(this).apply {
            text = title
            textSize = 15f
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(GlassUi.TEXT_PRIMARY)
            includeFontPadding = false
        })
        val input = EditText(this).apply {
            setText(initial)
            setSelection(text.length)
            textSize = 14f
            setTextColor(GlassUi.TEXT_PRIMARY)
            setHintTextColor(GlassUi.TEXT_MUTED)
            background = GlassUi.fieldBackground(this@PanelsHomeActivity, 16)
            setPadding(dp(12), 0, dp(12), 0)
            setSingleLine()
            imeOptions = android.view.inputmethod.EditorInfo.IME_ACTION_DONE
        }
        card.addView(
            input,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                dp(46)
            ).apply { topMargin = dp(10) }
        )
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, dp(12), 0, 0)
        }
        row.addView(
            GlassUi.actionButton(this, "Huỷ") { hidePrompt() },
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = dp(8)
            }
        )
        row.addView(
            GlassUi.actionButton(this, "Lưu", prominent = true) {
                val value = input.text.toString().trim()
                hidePrompt()
                onAccept(value)
            },
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        )
        card.addView(
            row,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        )
        val width = minOf(pageWidth - dp(40) - contentInset * 2, dp(380))
            .coerceAtLeast(dp(240))
        overlay.addView(
            card,
            FrameLayout.LayoutParams(
                width,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.CENTER
            )
        )
        overlay.alpha = 0f
        root.addView(overlay, match())
        promptOverlay = overlay
        overlay.animate().alpha(1f).setDuration(120L).start()
        input.postDelayed({
            input.requestFocus()
            getSystemService(InputMethodManager::class.java)
                ?.showSoftInput(input, InputMethodManager.SHOW_IMPLICIT)
        }, 170L)
    }

    private fun hidePrompt() {
        val overlay = promptOverlay ?: return
        promptOverlay = null
        getSystemService(InputMethodManager::class.java)
            ?.hideSoftInputFromWindow(overlay.windowToken, 0)
        overlay.animate().alpha(0f).setDuration(100L)
            .withEndAction { root.removeView(overlay) }
            .start()
    }

    // --- Dock -------------------------------------------------------------

    private fun effectiveDock(apps: List<HomeApp> = cachedApps.orEmpty()): List<String> {
        val saved = AppPrefs.launcherDock(this)
        if (saved != null) return saved
        return apps.take(DOCK_SLOTS).map { it.component.flattenToString() }
    }

    private fun renderDock(apps: List<HomeApp>) {
        val row = dockRow ?: return
        row.removeAllViews()
        val byComponent = apps.associateBy { it.component.flattenToString() }
        val dock = effectiveDock(apps).take(DOCK_SLOTS)
        for (index in 0 until DOCK_SLOTS) {
            val app = dock.getOrNull(index)?.let { byComponent[it] }
            if (app == null) {
                row.addView(View(this), LinearLayout.LayoutParams(0, dp(48), 1f))
            } else {
                row.addView(dockCell(app), LinearLayout.LayoutParams(0, dp(56), 1f))
            }
        }
        row.addView(drawerButton(), LinearLayout.LayoutParams(0, dp(56), 1f))
    }

    private fun dockCell(app: HomeApp): FrameLayout = FrameLayout(this).apply {
        isClickable = true
        isFocusable = true
        contentDescription = app.label
        setOnClickListener { openApp(app) }
        setOnLongClickListener {
            showAppMenu(app)
            true
        }
        LiquidGlass.pressFeedback(this)
        addView(
            ImageView(this@PanelsHomeActivity).apply {
                setImageDrawable(app.icon)
                scaleType = ImageView.ScaleType.FIT_CENTER
            },
            FrameLayout.LayoutParams(dp(46), dp(46), Gravity.CENTER)
        )
    }

    private fun drawerButton(): FrameLayout = FrameLayout(this).apply {
        isClickable = true
        isFocusable = true
        contentDescription = "Tất cả ứng dụng"
        setOnClickListener { showAppDrawer(focusSearch = false) }
        addView(
            LucideGlyphView(this@PanelsHomeActivity, "layout-grid", GlassUi.TEXT_SECONDARY),
            FrameLayout.LayoutParams(dp(24), dp(24), Gravity.CENTER)
        )
    }

    private fun addToDock(app: HomeApp) {
        val flat = app.component.flattenToString()
        val dock = effectiveDock().toMutableList()
        if (flat in dock) return
        if (dock.size >= DOCK_SLOTS) {
            toast("Dock đã đủ $DOCK_SLOTS ứng dụng")
            return
        }
        dock.add(flat)
        AppPrefs.setLauncherDock(this, dock)
        renderDock(cachedApps.orEmpty())
        toast("Đã ghim ${app.label} vào dock")
    }

    private fun removeFromDock(app: HomeApp) {
        val flat = app.component.flattenToString()
        val dock = effectiveDock().filterNot { it == flat }
        AppPrefs.setLauncherDock(this, dock)
        renderDock(cachedApps.orEmpty())
        toast("Đã bỏ ${app.label} khỏi dock")
    }

    // --- App drawer -------------------------------------------------------

    private fun showAppDrawer(focusSearch: Boolean) {
        if (drawerOverlay != null) return
        hideLauncherMenu()
        val overlay = FrameLayout(this).apply { alpha = 0f }
        val backdrop = LiquidGlass.blurredBackdrop(this, pageWidth, screenHeight)
        if (backdrop != null) {
            overlay.addView(
                ImageView(this).apply {
                    scaleType = ImageView.ScaleType.CENTER_CROP
                    setImageBitmap(backdrop)
                },
                match()
            )
        }
        overlay.addView(
            View(this).apply {
                setBackgroundColor(
                    Color.argb(if (backdrop != null) 168 else 247, 9, 15, 24)
                )
            },
            match()
        )
        val column = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(
                dp(14) + contentInset,
                statusBar + dp(12),
                dp(14) + contentInset + dp(18),
                navBar + dp(10)
            )
        }
        overlay.addView(column, match())

        val bar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val search = EditText(this).apply {
            background = GlassUi.fieldBackground(this@PanelsHomeActivity, 20)
            hint = "Tìm ứng dụng"
            setHintTextColor(GlassUi.TEXT_MUTED)
            setTextColor(GlassUi.TEXT_PRIMARY)
            textSize = 14f
            gravity = Gravity.CENTER_VERTICAL
            setSingleLine()
            setPadding(dp(16), 0, dp(16), 0)
            imeOptions = android.view.inputmethod.EditorInfo.IME_ACTION_SEARCH
        }
        drawerSearch = search
        bar.addView(search, LinearLayout.LayoutParams(0, dp(46), 1f))
        val close = FrameLayout(this).apply {
            background = GlassUi.glassSurface(this@PanelsHomeActivity, 23)
            isClickable = true
            isFocusable = true
            contentDescription = "Đóng"
            setOnClickListener { hideAppDrawer() }
            addView(
                LucideGlyphView(this@PanelsHomeActivity, "x", GlassUi.TEXT_SECONDARY),
                FrameLayout.LayoutParams(dp(20), dp(20), Gravity.CENTER)
            )
        }
        bar.addView(close, LinearLayout.LayoutParams(dp(46), dp(46)).apply {
            marginStart = dp(10)
        })
        column.addView(bar)

        drawerEmpty = TextView(this).apply {
            text = "Không có ứng dụng"
            textSize = 13f
            setTextColor(GlassUi.TEXT_MUTED)
            includeFontPadding = false
            gravity = Gravity.CENTER
            visibility = View.GONE
            setPadding(0, dp(20), 0, dp(20))
        }
        column.addView(drawerEmpty)

        val scroller = ScrollView(this)
        drawerScroll = scroller
        drawerContent = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        scroller.addView(
            drawerContent,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        )
        column.addView(
            scroller,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f).apply {
                topMargin = dp(12)
            }
        )

        // iOS-style alphabet rail; only shown when the drawer has enough apps.
        val fastBar = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            visibility = View.GONE
        }
        drawerFastBar = fastBar
        overlay.addView(
            fastBar,
            FrameLayout.LayoutParams(
                dp(26),
                ViewGroup.LayoutParams.MATCH_PARENT,
                Gravity.END or Gravity.CENTER_VERTICAL
            ).apply {
                topMargin = statusBar + dp(92)
                bottomMargin = navBar + dp(16)
                marginEnd = dp(6)
            }
        )
        val bubble = TextView(this).apply {
            textSize = 30f
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(GlassUi.TEXT_PRIMARY)
            gravity = Gravity.CENTER
            background = LiquidGlass.panel(this@PanelsHomeActivity, 24, alpha = 0.45f)
            visibility = View.GONE
        }
        drawerBubble = bubble
        overlay.addView(
            bubble,
            FrameLayout.LayoutParams(dp(58), dp(58), Gravity.CENTER)
        )

        root.addView(overlay, match())
        drawerOverlay = overlay
        column.translationY = dp(46).toFloat()
        LiquidGlass.springFromTranslation(column, dp(46).toFloat())
        search.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
            override fun afterTextChanged(s: Editable?) {
                renderDrawer(s?.toString().orEmpty())
            }
        })
        renderDrawer("")
        overlay.animate().alpha(1f).setDuration(150L).start()
        if (focusSearch) {
            overlay.postDelayed({
                search.requestFocus()
                val imm = getSystemService(InputMethodManager::class.java)
                imm?.showSoftInput(search, InputMethodManager.SHOW_IMPLICIT)
            }, 180L)
        }
    }

    private fun hideAppDrawer(immediate: Boolean = false) {
        val overlay = drawerOverlay ?: return
        drawerOverlay = null
        drawerContent = null
        drawerSearch = null
        drawerEmpty = null
        drawerScroll = null
        drawerFastBar = null
        drawerBubble = null
        drawerLetters = emptyList()
        drawerLetterPositions = emptyMap()
        drawerSectionViews = emptyMap()
        val imm = getSystemService(InputMethodManager::class.java)
        imm?.hideSoftInputFromWindow(overlay.windowToken, 0)
        if (immediate) {
            root.removeView(overlay)
            return
        }
        overlay.animate().alpha(0f).setDuration(140L)
            .withEndAction { root.removeView(overlay) }
            .start()
    }

    private fun renderDrawer(query: String) {
        val content = drawerContent ?: return
        content.removeAllViews()
        val apps = cachedApps.orEmpty().filter {
            query.isBlank() || it.label.contains(query, ignoreCase = true)
        }
        drawerEmpty?.visibility = if (apps.isEmpty()) View.VISIBLE else View.GONE
        val sections = LinkedHashMap<Char, MutableList<HomeApp>>()
        apps.forEach { app ->
            sections.getOrPut(letterOf(app.label)) { ArrayList() }.add(app)
        }
        val sectionViews = LinkedHashMap<Char, View>()
        sections.forEach { (letter, sectionApps) ->
            val header = TextView(this).apply {
                text = letter.toString()
                textSize = 11f
                setTypeface(typeface, Typeface.BOLD)
                setTextColor(GlassUi.TEXT_SECONDARY)
                includeFontPadding = false
                setPadding(dp(6), dp(10), 0, dp(4))
            }
            content.addView(header)
            sectionViews[letter] = header
            val grid = GridLayout(this).apply {
                columnCount = DRAWER_COLUMNS
                useDefaultMargins = false
            }
            sectionApps.forEachIndexed { cellIndex, app ->
                grid.addView(
                    drawerCell(app),
                    GridLayout.LayoutParams(
                        GridLayout.spec(cellIndex / DRAWER_COLUMNS),
                        GridLayout.spec(cellIndex % DRAWER_COLUMNS, 1f)
                    ).apply {
                        width = 0
                        height = dp(84)
                    }
                )
            }
            content.addView(
                grid,
                LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                )
            )
        }
        drawerSectionViews = sectionViews
        drawerLetterPositions = LinkedHashMap<Char, Int>().apply {
            sections.keys.forEachIndexed { index, letter -> put(letter, index) }
        }
        drawerLetters = sections.keys.toList()
        renderFastBar()
    }

    private fun letterOf(label: String): Char {
        val first = label.trim().firstOrNull()?.uppercaseChar() ?: '#'
        return if (first in 'A'..'Z') first else '#'
    }

    private fun renderFastBar() {
        val bar = drawerFastBar ?: return
        bar.removeAllViews()
        bar.visibility = if (drawerLetters.size >= 6) View.VISIBLE else View.GONE
        bar.setOnTouchListener { view, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN,
                MotionEvent.ACTION_MOVE -> {
                    selectDrawerLetter(view, event.y)
                    true
                }
                MotionEvent.ACTION_UP,
                MotionEvent.ACTION_CANCEL -> {
                    view.postDelayed({ drawerBubble?.visibility = View.GONE }, 350L)
                    true
                }
                else -> false
            }
        }
        val letters = ('A'..'Z').toList() + '#'
        bar.addView(
            TextView(this).apply {
                text = "•"
                textSize = 9f
                gravity = Gravity.CENTER
                setTextColor(GlassUi.TEXT_MUTED)
                includeFontPadding = false
            },
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                dp(14)
            )
        )
        letters.forEach { letter ->
            val active = letter in drawerLetterPositions
            bar.addView(
                TextView(this).apply {
                    text = letter.toString()
                    textSize = 9f
                    gravity = Gravity.CENTER
                    includeFontPadding = false
                    setTextColor(if (active) GlassUi.ACCENT else GlassUi.TEXT_MUTED)
                    isClickable = true
                    setOnClickListener {
                        scrollToDrawerLetter(letter)
                        drawerBubble?.visibility = View.VISIBLE
                        drawerBubble?.text = letter.toString()
                        bar.postDelayed({ drawerBubble?.visibility = View.GONE }, 650L)
                    }
                },
                LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    0,
                    1f
                )
            )
        }
    }

    private fun selectDrawerLetter(bar: View, y: Float) {
        val height = bar.height.coerceAtLeast(1)
        val total = 27
        val index = ((y / height) * total).toInt().coerceIn(0, total - 1)
        val letters = ('A'..'Z').toList() + '#'
        val letter = letters[index]
        val bubble = drawerBubble ?: return
        bubble.text = letter.toString()
        bubble.visibility = View.VISIBLE
        scrollToDrawerLetter(letter)
    }

    private fun scrollToDrawerLetter(letter: Char) {
        val letters = drawerLetters
        if (letters.isEmpty()) return
        // Missing letters fall forward to the next section, like iOS. Sections
        // keep app order, so '#' may sit before 'A' instead of after 'Z'.
        val exact = letters.indexOf(letter)
        val next = if (exact >= 0) exact else letters.indexOfFirst { it > letter }
        val section = when {
            exact >= 0 -> exact
            next >= 0 -> next
            else -> letters.lastIndex
        }
        val anchor = drawerSectionViews[letters[section]] ?: return
        val scroller = drawerScroll ?: return
        scroller.post {
            scroller.smoothScrollTo(0, (anchor.top - dp(6)).coerceAtLeast(0))
        }
    }

    // --- Widgets & shortcuts ---------------------------------------------

    private fun restoreWidgets() {
        val area = widgetArea ?: return
        area.removeAllViews()
        val manager = AppWidgetManager.getInstance(this)
        val saved = AppPrefs.launcherWidgetIds(this)
        val alive = ArrayList<Int>()
        saved.forEach { widgetId ->
            val info = runCatching { manager.getAppWidgetInfo(widgetId) }.getOrNull()
            if (info == null) {
                runCatching { widgetHost.deleteAppWidgetId(widgetId) }
                return@forEach
            }
            val view = runCatching { widgetHost.createView(this, widgetId, info) }.getOrNull()
            if (view == null) {
                runCatching { widgetHost.deleteAppWidgetId(widgetId) }
                return@forEach
            }
            alive.add(widgetId)
            area.addView(widgetContainer(widgetId, view))
        }
        if (alive.size != saved.size) {
            AppPrefs.setLauncherWidgetIds(this, alive)
        }
        updateWidgetEmptyState()
    }

    private fun widgetContainer(widgetId: Int, view: View): FrameLayout {
        val token = AppPrefs.launcherWidgetSizes(this)[widgetId] ?: "22"
        val halfWidth = token.getOrNull(0) == '1'
        val heightMode = token.getOrNull(1) ?: '2'
        val card = FrameLayout(this).apply {
            background = LiquidGlass.panel(this@PanelsHomeActivity, 22, alpha = 0.22f)
            setPadding(dp(8), dp(8), dp(8), dp(8))
            setOnLongClickListener {
                showWidgetMenu(widgetId)
                true
            }
        }
        // Widgets often swallow their own long-click (config, etc.); keep the
        // launcher's manage menu reachable from the hosted view as well.
        view.setOnLongClickListener {
            showWidgetMenu(widgetId)
            true
        }
        card.addView(
            view,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                if (heightMode == '2') {
                    ViewGroup.LayoutParams.WRAP_CONTENT
                } else {
                    ViewGroup.LayoutParams.MATCH_PARENT
                }
            )
        )
        val innerWidth = (pageWidth - 2 * (dp(14) + contentInset)).coerceAtLeast(dp(200))
        val widthPx = if (halfWidth) {
            (innerWidth - dp(10)) / 2
        } else {
            LinearLayout.LayoutParams.MATCH_PARENT
        }
        val heightPx = when (heightMode) {
            '1' -> dp(130)
            '3' -> dp(250)
            else -> ViewGroup.LayoutParams.WRAP_CONTENT
        }
        card.layoutParams = LinearLayout.LayoutParams(widthPx, heightPx).apply {
            bottomMargin = dp(10)
        }
        return card
    }

    private fun showWidgetMenu(widgetId: Int) {
        val ids = AppPrefs.launcherWidgetIds(this)
        val index = ids.indexOf(widgetId)
        val items = ArrayList<GlassDialogs.Item>()
        if (index > 0) {
            items.add(GlassDialogs.Item("up", "Di chuyển lên", glyph = "chevron-up"))
        }
        if (index >= 0 && index < ids.lastIndex) {
            items.add(GlassDialogs.Item("down", "Di chuyển xuống", glyph = "chevron-down"))
        }
        if (index >= 0 && ids.size > 1) {
            items.add(GlassDialogs.Item("drag", "Di chuyển (kéo thả)", glyph = "move"))
        }
        items.add(GlassDialogs.Item("size", "Chỉnh kích thước", glyph = "scaling"))
        items.add(GlassDialogs.Item("remove", "Xoá widget", glyph = "trash-2"))
        GlassDialogs.show(
            this,
            "Widget",
            items,
            subtitle = "Nhấn giữ để quản lý"
        ) { picked ->
            when (picked.id) {
                "up" -> moveWidget(index, -1)
                "down" -> moveWidget(index, 1)
                "drag" -> startWidgetDrag(widgetId)
                "size" -> showWidgetSizes(widgetId)
                "remove" -> confirmRemoveWidget(widgetId)
            }
        }
    }

    private fun showWidgetSizes(widgetId: Int) {
        val current = AppPrefs.launcherWidgetSizes(this)[widgetId] ?: "22"
        val options = listOf(
            "11" to "Nhỏ · nửa chiều rộng",
            "12" to "Vừa · nửa chiều rộng",
            "13" to "Cao · nửa chiều rộng",
            "21" to "Nhỏ · toàn chiều rộng",
            "22" to "Vừa · toàn chiều rộng",
            "23" to "Cao · toàn chiều rộng"
        )
        val items = options.map { (token, label) ->
            GlassDialogs.Item(token, label, selected = token == current)
        }
        GlassDialogs.show(
            this,
            "Kích thước widget",
            items,
            subtitle = "Áp dụng cho widget này"
        ) { picked ->
            val sizes = AppPrefs.launcherWidgetSizes(this).toMutableMap()
            sizes[widgetId] = picked.id
            AppPrefs.setLauncherWidgetSizes(this, sizes)
            restoreWidgets()
            toast("Đã đổi kích thước widget")
        }
    }

    private fun moveWidget(index: Int, delta: Int) {
        val ids = AppPrefs.launcherWidgetIds(this).toMutableList()
        val target = index + delta
        if (index < 0 || index !in ids.indices || target !in ids.indices) return
        val moved = ids.removeAt(index)
        ids.add(target, moved)
        AppPrefs.setLauncherWidgetIds(this, ids)
        restoreWidgets()
    }

    @Suppress("DEPRECATION")
    private fun startWidgetDrag(widgetId: Int) {
        val area = widgetArea ?: return
        val index = AppPrefs.launcherWidgetIds(this).indexOf(widgetId)
        val card = area.getChildAt(index) ?: return
        toast("Kéo widget đến vị trí mới")
        // Let the manage sheet finish dismissing before the drag starts.
        card.postDelayed({
            val clip = ClipData.newPlainText("panels_widget", widgetId.toString())
            val shadow = View.DragShadowBuilder(card)
            draggingWidgetId = widgetId
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                card.startDragAndDrop(clip, shadow, null, 0)
            } else {
                card.startDrag(clip, shadow, null, 0)
            }
        }, 120L)
    }

    /** Accepts a dragged widget and reorders the saved list around the drop point. */
    private fun handleWidgetDrag(view: View, event: DragEvent): Boolean {
        when (event.action) {
            DragEvent.ACTION_DRAG_STARTED,
            DragEvent.ACTION_DRAG_ENTERED,
            DragEvent.ACTION_DRAG_LOCATION,
            DragEvent.ACTION_DRAG_EXITED -> return true
            DragEvent.ACTION_DROP -> {
                val id = draggingWidgetId
                draggingWidgetId = -1
                val area = view as? ViewGroup
                if (id >= 0 && area != null && area.childCount > 0) {
                    val ids = AppPrefs.launcherWidgetIds(this).toMutableList()
                    val from = ids.indexOf(id)
                    if (from >= 0) {
                        var slot = 0
                        for (index in 0 until area.childCount) {
                            val child = area.getChildAt(index)
                            if (event.y > child.top + child.height / 2f) slot = index + 1
                        }
                        if (slot != from) {
                            ids.removeAt(from)
                            ids.add(
                                (if (slot > from) slot - 1 else slot)
                                    .coerceIn(0, ids.size),
                                id
                            )
                            AppPrefs.setLauncherWidgetIds(this, ids)
                            restoreWidgets()
                            toast("Đã di chuyển widget")
                        }
                    }
                }
                return true
            }
            DragEvent.ACTION_DRAG_ENDED -> {
                draggingWidgetId = -1
                return true
            }
            else -> return false
        }
    }

    private fun confirmRemoveWidget(widgetId: Int) {
        GlassDialogs.confirm(
            this,
            "Xoá widget này?",
            "Widget sẽ được gỡ khỏi trang tiện ích."
        ) {
            runCatching { widgetHost.deleteAppWidgetId(widgetId) }
            AppPrefs.setLauncherWidgetIds(
                this,
                AppPrefs.launcherWidgetIds(this).filter { it != widgetId }
            )
            val sizes = AppPrefs.launcherWidgetSizes(this).toMutableMap()
            if (sizes.remove(widgetId) != null) {
                AppPrefs.setLauncherWidgetSizes(this, sizes)
            }
            restoreWidgets()
            toast("Đã xoá widget")
        }
    }

    private fun addWidget() {
        val manager = AppWidgetManager.getInstance(this)
        val providers = runCatching { manager.installedProviders }.getOrNull().orEmpty()
        if (providers.isEmpty()) {
            toast("Máy chưa có widget nào")
            return
        }
        val items = providers.map { info ->
            GlassDialogs.Item(
                id = info.provider.flattenToString(),
                label = runCatching { info.loadLabel(packageManager).toString() }
                    .getOrDefault(info.provider.packageName),
                caption = info.provider.packageName,
                glyph = "square-stack"
            )
        }
        GlassDialogs.show(
            this,
            "Thêm widget",
            items,
            subtitle = "Đặt widget lên trang tiện ích",
            searchable = true
        ) { picked ->
            providers.firstOrNull { it.provider.flattenToString() == picked.id }
                ?.let { bindWidget(it) }
        }
    }

    private fun bindWidget(info: AppWidgetProviderInfo) {
        val manager = AppWidgetManager.getInstance(this)
        val widgetId = runCatching { widgetHost.allocateAppWidgetId() }.getOrNull()
        if (widgetId == null) {
            toast("Không tạo được widget")
            return
        }
        val bound = runCatching {
            manager.bindAppWidgetIdIfAllowed(widgetId, info.provider)
        }.getOrDefault(false)
        if (bound) {
            attachWidget(widgetId)
            return
        }
        pendingWidgetId = widgetId
        pendingWidgetProvider = info.provider
        val intent = Intent(AppWidgetManager.ACTION_APPWIDGET_BIND)
            .putExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, widgetId)
            .putExtra(AppWidgetManager.EXTRA_APPWIDGET_PROVIDER, info.provider)
        val launched = runCatching {
            startActivityForResult(intent, REQUEST_BIND_WIDGET)
        }.isSuccess
        if (!launched) {
            pendingWidgetId = -1
            pendingWidgetProvider = null
            runCatching { widgetHost.deleteAppWidgetId(widgetId) }
            toast("Không mở được trình chọn widget")
        }
    }

    private fun attachWidget(widgetId: Int) {
        pendingWidgetId = -1
        pendingWidgetProvider = null
        val manager = AppWidgetManager.getInstance(this)
        val info = runCatching { manager.getAppWidgetInfo(widgetId) }.getOrNull()
        if (info == null) {
            runCatching { widgetHost.deleteAppWidgetId(widgetId) }
            toast("Không đọc được widget")
            return
        }
        val view = runCatching { widgetHost.createView(this, widgetId, info) }.getOrNull()
        if (view == null) {
            runCatching { widgetHost.deleteAppWidgetId(widgetId) }
            toast("Không tạo được widget")
            return
        }
        val ids = AppPrefs.launcherWidgetIds(this).toMutableList()
        if (!ids.contains(widgetId)) {
            ids.add(widgetId)
            AppPrefs.setLauncherWidgetIds(this, ids)
        }
        restoreWidgets()
        toast("Đã thêm widget")
    }

    private fun renderShortcuts() {
        val grid = shortcutGrid ?: return
        grid.removeAllViews()
        val shortcuts = AppPrefs.launcherShortcuts(this)
        grid.visibility = if (shortcuts.isEmpty()) View.GONE else View.VISIBLE
        shortcuts.forEachIndexed { index, item ->
            grid.addView(
                shortcutCell(item),
                GridLayout.LayoutParams(
                    GridLayout.spec(index / columns),
                    GridLayout.spec(index % columns, 1f)
                ).apply {
                    width = 0
                    height = dp(78)
                }
            )
        }
        updateWidgetEmptyState()
    }

    private fun shortcutCell(item: ExpansionShortcut): LinearLayout = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
        setPadding(dp(2), dp(6), dp(2), dp(2))
        isClickable = true
        isFocusable = true
        setOnClickListener {
            if (!LauncherShortcut.launch(this@PanelsHomeActivity, item.value)) {
                toast("Không mở được lối tắt")
            }
        }
        setOnLongClickListener {
            confirmRemoveShortcut(item)
            true
        }
        val icon = LauncherShortcut.shortcutIcon(this@PanelsHomeActivity, item.value, dp(44))
        if (icon != null) {
            addView(
                ImageView(this@PanelsHomeActivity).apply {
                    setImageDrawable(icon)
                    scaleType = ImageView.ScaleType.FIT_CENTER
                },
                LinearLayout.LayoutParams(dp(44), dp(44))
            )
        } else {
            addView(
                LucideGlyphView(this@PanelsHomeActivity, "arrow-up-right", GlassUi.ACCENT),
                LinearLayout.LayoutParams(dp(38), dp(38))
            )
        }
        addView(
            TextView(this@PanelsHomeActivity).apply {
                text = item.label
                textSize = 10.5f
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
                gravity = Gravity.CENTER
                setTextColor(GlassUi.TEXT_PRIMARY)
                includeFontPadding = false
                setShadowLayer(4f, 0f, 1f, 0xB3000000.toInt())
                setPadding(0, dp(4), 0, 0)
            },
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        )
    }

    private fun confirmRemoveShortcut(item: ExpansionShortcut) {
        GlassDialogs.confirm(
            this,
            "Xoá lối tắt “${item.label}”?",
            "Lối tắt chỉ bị gỡ khỏi màn hình chính."
        ) {
            val remaining = AppPrefs.launcherShortcuts(this)
                .filterNot { it.value == item.value }
            AppPrefs.setLauncherShortcuts(this, remaining)
            renderShortcuts()
            toast("Đã xoá lối tắt")
        }
    }

    private fun addShortcut() {
        if (!LauncherShortcut.hasAccess(this)) {
            toast("Cần đặt Panels làm launcher mặc định để đọc lối tắt")
            openDefaultHomeSettings(this)
            return
        }
        toast("Đang tải lối tắt…")
        Thread {
            val seen = HashSet<String>()
            val items = ArrayList<GlassDialogs.Item>()
            runCatching { LauncherShortcut.queryAll(this) }
                .getOrNull()
                .orEmpty()
                .sortedBy { it.`package`.orEmpty() }
                .forEach { info ->
                    val packageName = info.`package` ?: return@forEach
                    if (packageName == this.packageName) return@forEach
                    val shortcutId = info.id ?: return@forEach
                    val label = (info.shortLabel ?: info.longLabel)
                        ?.toString()
                        ?.trim()
                        .orEmpty()
                    if (label.isEmpty()) return@forEach
                    val value = LauncherShortcut.encode(packageName, shortcutId, info.intent?.toUri(0))
                    if (!seen.add(value)) return@forEach
                    items.add(
                        GlassDialogs.Item(
                            id = value,
                            label = label,
                            caption = packageName,
                            iconDrawable = LauncherShortcut.shortcutIcon(this, value, dp(34))
                        )
                    )
                }
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                if (items.isEmpty()) {
                    toast("Không tìm thấy lối tắt nào")
                    return@runOnUiThread
                }
                GlassDialogs.show(
                    this,
                    "Thêm lối tắt",
                    items,
                    subtitle = "Ghim lối tắt lên trang tiện ích",
                    searchable = true
                ) { picked ->
                    val existing = AppPrefs.launcherShortcuts(this).toMutableList()
                    if (existing.none { it.value == picked.id }) {
                        existing.add(ExpansionShortcut("shortcut", picked.id, picked.label))
                        AppPrefs.setLauncherShortcuts(this, existing)
                        renderShortcuts()
                        toast("Đã ghim lối tắt")
                    }
                }
            }
        }.start()
    }

    private fun updateWidgetEmptyState() {
        val hint = widgetEmptyHint ?: return
        val hasWidgets = (widgetArea?.childCount ?: 0) > 0
        val hasShortcuts = (shortcutGrid?.childCount ?: 0) > 0
        hint.visibility = if (hasWidgets || hasShortcuts) View.GONE else View.VISIBLE
    }

    // --- Long-press menu --------------------------------------------------

    private fun showLauncherMenu() {
        if (menuOverlay != null) return
        hideAppDrawer(immediate = true)
        val overlay = FrameLayout(this).apply {
            isClickable = true
            setOnClickListener { hideLauncherMenu() }
        }
        val blurred = if (AppPrefs.launcherMenuBlur(this)) frostedSnapshot() else null
        overlay.addView(ImageView(this).apply {
            scaleType = ImageView.ScaleType.CENTER_CROP
            if (blurred != null) {
                setImageBitmap(blurred)
            } else {
                setBackgroundColor(Color.argb(250, 9, 20, 34))
            }
        }, match())
        overlay.addView(
            View(this).apply { setBackgroundColor(Color.argb(90, 0, 0, 0)) },
            match()
        )

        val sheet = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(8), dp(10), dp(8), dp(8))
            isClickable = true
            background = LiquidGlass.panel(this@PanelsHomeActivity, 24, alpha = 0.46f)
        }
        buildMenuSheet(sheet)
        overlay.addView(
            sheet,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                gravity = Gravity.BOTTOM
                setMargins(
                    dp(10) + contentInset,
                    0,
                    dp(10) + contentInset,
                    navBar + dp(12)
                )
            }
        )
        overlay.alpha = 0f
        root.addView(overlay, match())
        menuOverlay = overlay
        overlay.animate().alpha(1f).setDuration(140L).start()
        sheet.translationY = dp(26).toFloat()
        sheet.animate().translationY(0f).setDuration(180L).start()
    }

    private fun hideLauncherMenu() {
        val overlay = menuOverlay ?: return
        menuOverlay = null
        overlay.animate().alpha(0f).setDuration(120L)
            .withEndAction { root.removeView(overlay) }
            .start()
    }

    private fun buildMenuSheet(sheet: LinearLayout) {
        menuRow(sheet, "house", "Launcher mặc định") { openDefaultHomeSettings(this) }
        menuRow(sheet, "settings-2", "Cài đặt Panels") {
            startActivity(Intent(this, MainActivity::class.java))
        }
        menuRow(sheet, "sliders-horizontal", "Cài đặt launcher") {
            startActivity(Intent(this, LauncherSettingsActivity::class.java))
        }
        menuRow(sheet, "square-stack", "Thêm widget") { addWidget() }
        menuRow(sheet, "arrow-up-right", "Thêm lối tắt") { addShortcut() }
        menuRow(sheet, "image", "Hình nền") { pickWallpaper() }
        menuRow(sheet, "ellipsis", "Thêm cài đặt") {
            startActivity(
                Intent(this, LauncherSettingsActivity::class.java)
                    .putExtra(LauncherSettingsActivity.EXTRA_ADVANCED, true)
            )
        }
    }

    private fun menuRow(
        sheet: LinearLayout,
        glyph: String,
        label: String,
        onClick: () -> Unit
    ) {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = dp(48)
            setPadding(dp(12), dp(6), dp(12), dp(6))
            background = RippleDrawable(
                ColorStateList.valueOf(Color.argb(40, 255, 255, 255)),
                null,
                GradientDrawable().apply { cornerRadius = dp(14).toFloat() }
            )
            isClickable = true
            isFocusable = true
            setOnClickListener {
                hideLauncherMenu()
                onClick()
            }
        }
        row.addView(
            LucideGlyphView(this, glyph, GlassUi.ACCENT),
            LinearLayout.LayoutParams(dp(19), dp(19))
        )
        row.addView(TextView(this).apply {
            text = label
            textSize = 14f
            setTextColor(GlassUi.TEXT_PRIMARY)
            includeFontPadding = false
            setPadding(dp(14), 0, 0, 0)
        }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        sheet.addView(
            row,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        )
    }

    private fun pickWallpaper() {
        val chooser = Intent.createChooser(
            Intent(Intent.ACTION_SET_WALLPAPER),
            "Hình nền"
        )
        val opened = runCatching { startActivity(chooser) }.isSuccess ||
            runCatching {
                startActivity(
                    Intent(Settings.ACTION_DISPLAY_SETTINGS)
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                )
            }.isSuccess
        if (!opened) toast("Không mở được trình chọn hình nền")
    }

    private fun frostedSnapshot(): Bitmap? {
        val view = window.decorView
        if (view.width <= 0 || view.height <= 0) return null
        return runCatching {
            val width = (view.width / 12).coerceAtLeast(1)
            val height = (view.height / 12).coerceAtLeast(1)
            val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
            val canvas = Canvas(bitmap)
            canvas.scale(1f / 12f, 1f / 12f)
            view.draw(canvas)
            bitmap
        }.getOrNull()
    }

    // --- System -----------------------------------------------------------

    private fun applyWallpaper() {
        val view = wallpaperView ?: return
        val drawable = runCatching { WallpaperManager.getInstance(this).drawable }.getOrNull()
        if (drawable != null) {
            view.setImageDrawable(drawable)
        } else {
            view.setImageDrawable(null)
            view.setBackground(GlassUi.pageBackground())
        }
    }

    private fun updateClock() {
        val now = Date()
        clockView?.text = timeFormat.format(now)
        val raw = dateFormat.format(now)
        dateView?.text = if (raw.isEmpty()) {
            raw
        } else {
            raw.substring(0, 1).uppercase(Locale.getDefault()) + raw.substring(1)
        }
    }

    private fun registerPackageReceiver() {
        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_PACKAGE_ADDED)
            addAction(Intent.ACTION_PACKAGE_REMOVED)
            addAction(Intent.ACTION_PACKAGE_CHANGED)
            addDataScheme("package")
        }
        runCatching {
            ContextCompat.registerReceiver(
                this,
                packageReceiver,
                filter,
                ContextCompat.RECEIVER_NOT_EXPORTED
            )
        }
    }

    private fun isDefaultHome(): Boolean {
        val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME)
        val resolved = runCatching {
            packageManager.resolveActivity(intent, PackageManager.MATCH_DEFAULT_ONLY)
        }.getOrNull()
        return resolved?.activityInfo?.packageName == packageName
    }

    private fun uiSignature(): String =
        "${AppPrefs.launcherColumns(this)}|${AppPrefs.launcherShowClock(this)}|" +
            "${AppPrefs.launcherShowLabels(this)}|${AppPrefs.launcherSearchBar(this)}|" +
            AppPrefs.glassBlurEnabled(this)

    private fun systemBarHeight(resource: String): Int {
        val id = resources.getIdentifier(resource, "dimen", "android")
        return if (id > 0) resources.getDimensionPixelSize(id) else 0
    }

    private fun match(): FrameLayout.LayoutParams = FrameLayout.LayoutParams(
        ViewGroup.LayoutParams.MATCH_PARENT,
        ViewGroup.LayoutParams.MATCH_PARENT
    )

    private fun dp(value: Int): Int = GlassUi.dp(this, value)

    private fun toast(message: String) {
        Toast.makeText(this, message, Toast.LENGTH_SHORT).show()
    }

    private class HomeApp(
        val component: ComponentName,
        val label: String,
        val icon: Drawable?
    )

    /**
     * Horizontal pager with page snapping: children keep taps and long
     * presses, horizontal drags scroll, and every fling settles on a page.
     */
    private class SnapPager(context: Context) : HorizontalScrollView(context) {
        var pageWidth = 1
        var pageCount = 1
        var onPageChanged: ((Int) -> Unit)? = null
        private var reportedPage = -1
        private var flingHandled = false

        init {
            isHorizontalScrollBarEnabled = false
            isHorizontalFadingEdgeEnabled = false
            overScrollMode = View.OVER_SCROLL_NEVER
        }

        override fun onScrollChanged(l: Int, t: Int, oldl: Int, oldt: Int) {
            super.onScrollChanged(l, t, oldl, oldt)
            if (pageWidth <= 0) return
            val page = ((l + pageWidth / 2) / pageWidth).coerceIn(0, pageCount - 1)
            if (page != reportedPage) {
                reportedPage = page
                onPageChanged?.invoke(page)
            }
        }

        override fun onInterceptTouchEvent(ev: MotionEvent): Boolean {
            if (ev.actionMasked == MotionEvent.ACTION_DOWN) flingHandled = false
            return super.onInterceptTouchEvent(ev)
        }

        override fun onTouchEvent(ev: MotionEvent): Boolean {
            if (ev.actionMasked == MotionEvent.ACTION_DOWN) flingHandled = false
            val handled = super.onTouchEvent(ev)
            if (!flingHandled &&
                (ev.actionMasked == MotionEvent.ACTION_UP ||
                    ev.actionMasked == MotionEvent.ACTION_CANCEL)
            ) {
                snapToNearest()
            }
            return handled
        }

        override fun fling(velocityX: Int) {
            flingHandled = true
            if (pageWidth <= 0) {
                super.fling(velocityX)
                return
            }
            val current = ((scrollX + pageWidth / 2) / pageWidth)
                .coerceIn(0, pageCount - 1)
            val direction = if (velocityX > 0) 1 else -1
            val target = (current + direction).coerceIn(0, pageCount - 1)
            smoothScrollTo(target * pageWidth, 0)
        }

        private fun snapToNearest() {
            if (pageWidth <= 0) return
            val page = ((scrollX + pageWidth / 2) / pageWidth)
                .coerceIn(0, pageCount - 1)
            smoothScrollTo(page * pageWidth, 0)
        }
    }

    companion object {
        const val LAUNCHER_WIDGET_HOST = 0x4C41
        private const val REQUEST_BIND_WIDGET = 611
        private const val DOCK_SLOTS = 4
        private const val DRAWER_COLUMNS = 5
        private const val STATE_PAGE = "launcher_page"

        /** Opens the ROM's default-home picker, degrading to app settings. */
        fun openDefaultHomeSettings(context: Context) {
            val intents = listOf(
                Intent(Settings.ACTION_HOME_SETTINGS)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                Intent(Settings.ACTION_MANAGE_DEFAULT_APPS_SETTINGS)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                Intent(Settings.ACTION_SETTINGS)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            )
            intents.forEach { intent ->
                if (runCatching { context.startActivity(intent) }.isSuccess) return
            }
        }
    }
}
