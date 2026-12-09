package com.manh.panelsassistive

import android.app.Activity
import android.appwidget.AppWidgetHost
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProviderInfo
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.media.AudioManager
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.util.Log
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.GridLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import java.text.SimpleDateFormat
import java.util.Locale

/**
 * Transparent trampoline used by the music widget. Tapping the card opens the
 * app that is actually playing right now (MediaSession, then Audio
 * playback configs), falling back to the music app shared by every music
 * widget. Tapping Play while idle opens that app and asks it to start playing.
 */
class WidgetLaunchActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        when {
            intent.getBooleanExtra(EXTRA_OPEN_WRITE_SETTINGS, false) -> openWriteSettings(this)
            intent.getBooleanExtra(EXTRA_PLAY_NOW, false) -> playNow(this)
            intent.getBooleanExtra(EXTRA_MEDIA_TAP, false) -> openMusicApp(this)
        }
        finish()
        overridePendingTransition(0, 0)
    }

    companion object {
        const val EXTRA_MEDIA_TAP = "com.manh.panelsassistive.extra.MEDIA_TAP"
        const val EXTRA_PLAY_NOW = "com.manh.panelsassistive.extra.PLAY_NOW"
        const val EXTRA_OPEN_WRITE_SETTINGS =
            "com.manh.panelsassistive.extra.OPEN_WRITE_SETTINGS"

        /** Brightness widget tapped without the WRITE_SETTINGS grant. */
        fun openWriteSettings(context: Context) {
            val intent = Intent(
                android.provider.Settings.ACTION_MANAGE_WRITE_SETTINGS,
                android.net.Uri.parse("package:${context.packageName}")
            ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            val opened = runCatching { context.startActivity(intent) }.isSuccess ||
                runCatching {
                    context.startActivity(
                        Intent(android.provider.Settings.ACTION_MANAGE_WRITE_SETTINGS)
                            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    )
                }.isSuccess
            if (!opened) return
            // Rebinding once the user flips the toggle keeps the widget usable
            // without waiting for the 30-minute provider refresh.
            val app = context.applicationContext
            val handler = android.os.Handler(android.os.Looper.getMainLooper())
            longArrayOf(1500L, 5000L, 15000L).forEach { delay ->
                handler.postDelayed({ GlassWidgets.refreshLevelWidgets(app) }, delay)
            }
        }

        /**
         * Opens the app whose session the card is showing — even when that
         * session is paused — then the shared music app, then the phone's
         * default music app. The clock's quick-open shortcut is deliberately
         * not used here: it may point at a chat app (Zalo) and must not
         * hijack the music card when nothing is playing.
         */
        fun openMusicApp(context: Context) {
            // "Không mở app" assignment: the card stays purely informational.
            if (AppPrefs.musicWidgetNoApp(context)) return
            val assigned = AppPrefs.musicWidgetPackage(context)
            // A paused session still present on the notification shade wins
            // over the widget's default app.
            val shown = WidgetMedia.shownPackage(context, assigned)
            if (shown != null && WidgetMedia.launch(context, shown)) return
            if (assigned.isNotEmpty() && WidgetMedia.launch(context, assigned)) return
            val musicApps = Intent.makeMainSelectorActivity(Intent.ACTION_MAIN, Intent.CATEGORY_APP_MUSIC)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            val opened = runCatching { context.startActivity(musicApps) }.isSuccess
            if (!opened) {
                context.startActivity(
                    Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                )
            }
        }

        /** "Play music now": resume the card's session, else the assigned app. */
        fun playNow(context: Context) {
            val assigned = AppPrefs.musicWidgetPackage(context)
            // A paused session the card is still showing wins over the
            // assigned default, so pausing YouTube Music and pressing Play
            // continues YouTube Music rather than the default app.
            val shown = WidgetMedia.shownPackage(context, assigned)
            if (shown != null && WidgetMedia.resume(context, shown)) {
                GlassWidgets.refreshMusicSoon(context)
                Handler(Looper.getMainLooper()).postDelayed({
                    GlassWidgets.refreshMusicWidgets(context)
                }, 700L)
                return
            }
            if (assigned.isNotEmpty()) {
                WidgetMedia.playNow(context, assigned)
                return
            }
            if (WidgetMedia.activePackage(context) != null) {
                WidgetMedia.send(context, GlassWidgets.ACTION_MEDIA_TOGGLE)
            } else {
                openMusicApp(context)
            }
        }
    }
}

/**
 * Some OEM ROMs (OnePlus/Oppo/Realme and others) silently ignore volume changes
 * requested by a background service. Applying the change from a briefly visible
 * transparent activity works around that restriction; the service only launches
 * it after verifying that the direct call had no effect.
 */
class VolumeApplyActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val stream = intent.getIntExtra(EXTRA_STREAM, AudioManager.STREAM_MUSIC)
        val value = intent.getIntExtra(EXTRA_VALUE, -1)
        if (value >= 0) {
            try {
                val audio = getSystemService(AudioManager::class.java)
                if (audio != null) {
                    audio.setStreamVolume(
                        stream,
                        value.coerceIn(0, audio.getStreamMaxVolume(stream).coerceAtLeast(1)),
                        AudioManager.FLAG_SHOW_UI
                    )
                }
            } catch (error: SecurityException) {
                Log.e("VolumeApply", "Unable to apply volume $stream=$value", error)
            }
        }
        finish()
        overridePendingTransition(0, 0)
    }

    companion object {
        private const val EXTRA_STREAM = "com.manh.panelsassistive.extra.VOLUME_STREAM"
        private const val EXTRA_VALUE = "com.manh.panelsassistive.extra.VOLUME_VALUE"

        fun request(context: Context, stream: Int, value: Int) {
            context.startActivity(
                Intent(context, VolumeApplyActivity::class.java)
                    .putExtra(EXTRA_STREAM, stream)
                    .putExtra(EXTRA_VALUE, value)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_NO_ANIMATION)
            )
        }
    }
}

/**
 * Catches the plain `android.intent.action.ASSIST` intent some launchers send
 * when the active VoiceInteractionService is not bound yet (right after a
 * reboot, an app update or when the process was killed by the ROM). Without a
 * handler in this app that fallback lands on Google Assistant, even though
 * Panels still owns the assistant role. Here the configured assistant action
 * runs exactly like it does from the voice session.
 */
class AssistFallbackActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (AppPrefs.assistantReplacementEnabled(this)) {
            try {
                ActionDispatcher.dispatch(this, AppPrefs.assistantReplacementAction(this))
            } catch (error: Exception) {
                Log.e("PanelsAssistant", "Assistant fallback action failed", error)
            }
        }
        finish()
        overridePendingTransition(0, 0)
    }
}

/**
 * Default home screen for Panels: clock, one-page app grid, hosted widgets
 * and pinned shortcuts. A long press on empty space opens the glass menu
 * with a frosted backdrop rendered in-app (a downscaled snapshot stretched
 * back to full size), so it looks blurred on ROMs without blur support.
 */
class PanelsHomeActivity : Activity() {
    private val clockHandler = Handler(Looper.getMainLooper())
    private lateinit var widgetHost: AppWidgetHost
    private var clockView: TextView? = null
    private var dateView: TextView? = null
    private var grid: GridLayout? = null
    private var shortcutGrid: GridLayout? = null
    private var widgetArea: LinearLayout? = null
    private var homeBody: LinearLayout? = null
    private var menuOverlay: View? = null
    private var pendingWidgetId = AppWidgetManager.INVALID_APPWIDGET_ID
    private var pendingWidgetProvider: ComponentName? = null
    private var loadToken = 0
    private var cachedApps: List<HomeApp>? = null
    private var cachedIconPack: String? = null
    private val tick = object : Runnable {
        override fun run() {
            renderClock()
            clockHandler.postDelayed(this, 30_000L)
        }
    }
    private val packageReceiver = object : android.content.BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            cachedApps = null
            loadApps()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.statusBarColor = GlassUi.PAGE_COLOR
        window.navigationBarColor = GlassUi.PAGE_COLOR
        widgetHost = AppWidgetHost(this, LAUNCHER_WIDGET_HOST)
        buildUi()
        restoreWidgets()
        val filter = android.content.IntentFilter().apply {
            addAction(Intent.ACTION_PACKAGE_ADDED)
            addAction(Intent.ACTION_PACKAGE_REMOVED)
            addAction(Intent.ACTION_PACKAGE_CHANGED)
            addDataScheme("package")
        }
        androidx.core.content.ContextCompat.registerReceiver(
            this,
            packageReceiver,
            filter,
            androidx.core.content.ContextCompat.RECEIVER_NOT_EXPORTED
        )
    }

    override fun onStart() {
        super.onStart()
        widgetHost.startListening()
    }

    override fun onStop() {
        super.onStop()
        widgetHost.stopListening()
    }

    override fun onResume() {
        super.onResume()
        homeBody?.alpha = 1f
        homeBody?.scaleX = 1f
        homeBody?.scaleY = 1f
        renderClock()
        clockHandler.postDelayed(tick, 30_000L)
        loadApps()
        renderShortcuts()
    }

    override fun onPause() {
        super.onPause()
        clockHandler.removeCallbacks(tick)
        hideLauncherMenu()
    }

    override fun onDestroy() {
        runCatching { unregisterReceiver(packageReceiver) }
        if (pendingWidgetId != AppWidgetManager.INVALID_APPWIDGET_ID) {
            runCatching { widgetHost.deleteAppWidgetId(pendingWidgetId) }
        }
        super.onDestroy()
    }

    override fun onBackPressed() {
        if (menuOverlay != null) {
            hideLauncherMenu()
            return
        }
        // A home screen never closes onto the app stacked underneath.
        if (isDefaultHome()) return
        super.onBackPressed()
    }

    private fun buildUi() {
        val statusBar = systemBarHeight("status_bar_height")
        val navBar = systemBarHeight("navigation_bar_height")
        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14), statusBar + dp(12), dp(14), navBar + dp(10))
            setOnLongClickListener { showLauncherMenu(); true }
        }
        homeBody = content
        val clock = TextView(this).apply {
            textSize = 34f
            setTextColor(GlassUi.TEXT_PRIMARY)
            includeFontPadding = false
            setTypeface(typeface, Typeface.BOLD)
        }
        clockView = clock
        val date = TextView(this).apply {
            textSize = 13f
            setTextColor(GlassUi.TEXT_MUTED)
            includeFontPadding = false
            setPadding(0, dp(2), 0, 0)
        }
        dateView = date
        val clockShown = AppPrefs.launcherShowClock(this)
        clock.visibility = if (clockShown) View.VISIBLE else View.GONE
        date.visibility = if (clockShown) View.VISIBLE else View.GONE
        content.addView(clock)
        content.addView(date)

        val widgets = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, dp(6), 0, 0)
            setOnLongClickListener { showLauncherMenu(); true }
        }
        widgetArea = widgets
        content.addView(widgets, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        ))

        val appGrid = GridLayout(this).apply {
            columnCount = gridColumns()
            useDefaultMargins = false
            setPadding(0, dp(10), 0, dp(2))
            setOnLongClickListener { showLauncherMenu(); true }
        }
        grid = appGrid
        content.addView(appGrid, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        ))

        val shortcuts = GridLayout(this).apply {
            columnCount = gridColumns()
            useDefaultMargins = false
            setPadding(0, dp(2), 0, dp(4))
            visibility = View.GONE
            setOnLongClickListener { showLauncherMenu(); true }
        }
        shortcutGrid = shortcuts
        content.addView(shortcuts, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        ))

        content.addView(TextView(this).apply {
            text = "Nhấn giữ vùng trống để mở tuỳ chọn"
            textSize = 11f
            setTextColor(GlassUi.TEXT_MUTED)
            gravity = Gravity.CENTER
            includeFontPadding = false
            setPadding(0, dp(20), 0, dp(2))
        })

        setContentView(ScrollView(this).apply {
            isFillViewport = true
            clipToPadding = false
            background = GlassUi.pageBackground()
            setOnLongClickListener { showLauncherMenu(); true }
            addView(content)
        })
    }

    private fun renderClock() {
        val now = java.util.Date()
        clockView?.text = SimpleDateFormat("HH:mm", Locale.getDefault()).format(now)
        dateView?.text = SimpleDateFormat("EEEE, d MMMM", Locale.getDefault()).format(now)
    }

    private fun loadApps() {
        val changedIcons = cachedIconPack != iconPackSignature()
        val cached = cachedApps
        if (cached != null && !changedIcons) {
            renderApps(cached)
            return
        }
        val token = ++loadToken
        val manager = packageManager
        val query = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        Thread {
            val apps = runCatching { manager.queryIntentActivities(query, 0) }
                .getOrDefault(emptyList())
                .mapNotNull { it.activityInfo }
                .distinctBy { ComponentName(it.packageName, it.name).flattenToString() }
                .map { info ->
                    val component = ComponentName(info.packageName, info.name)
                    val original = runCatching { info.loadIcon(manager) }.getOrNull()
                    HomeApp(
                        component = component,
                        label = runCatching { info.loadLabel(manager).toString() }
                            .getOrDefault(info.packageName),
                        icon = IconPacks.resolve(
                            this,
                            PanelItemType.APP,
                            component.flattenToString(),
                            original,
                            dp(48)
                        )
                    )
                }
                .sortedBy { it.label.lowercase() }
            runOnUiThread {
                if (token == loadToken && !isFinishing && !isDestroyed) {
                    cachedApps = apps
                    cachedIconPack = iconPackSignature()
                    renderApps(apps)
                }
            }
        }.start()
    }

    private fun iconPackSignature(): String =
        if (AppPrefs.iconPackEnabled(this)) AppPrefs.iconPackPackage(this) ?: "" else ""

    private fun renderApps(apps: List<HomeApp>) {
        val grid = grid ?: return
        grid.removeAllViews()
        grid.columnCount = gridColumns()
        val columns = grid.columnCount.coerceAtLeast(1)
        apps.forEachIndexed { index, app ->
            grid.addView(appCell(app), GridLayout.LayoutParams(
                GridLayout.spec(index / columns),
                GridLayout.spec(index % columns, 1f)
            ).apply {
                width = 0
                height = dp(80)
            })
        }
    }

    private fun appCell(app: HomeApp): LinearLayout = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        gravity = Gravity.CENTER_HORIZONTAL
        isClickable = true
        isFocusable = true
        contentDescription = app.label
        setPadding(dp(4), dp(8), dp(4), dp(8))
        setOnClickListener { openApp(app) }
        setOnLongClickListener { showAppMenu(app); true }
        addView(ImageView(this@PanelsHomeActivity).apply {
            setImageDrawable(app.icon ?: packageManager.defaultActivityIcon)
            scaleType = ImageView.ScaleType.FIT_CENTER
        }, LinearLayout.LayoutParams(dp(46), dp(46)))
        addView(TextView(this@PanelsHomeActivity).apply {
            text = app.label
            textSize = 11f
            setTextColor(GlassUi.TEXT_PRIMARY)
            gravity = Gravity.CENTER
            maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.END
            includeFontPadding = false
            setPadding(0, dp(5), 0, 0)
            visibility = if (AppPrefs.launcherShowLabels(this@PanelsHomeActivity)) {
                View.VISIBLE
            } else {
                View.GONE
            }
        }, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        ))
    }

    private fun showAppMenu(app: HomeApp) {
        GlassDialogs.show(
            this,
            app.label,
            listOf(
                GlassDialogs.Item("info", "Thông tin ứng dụng", glyph = "app-window"),
                GlassDialogs.Item("open", "Mở ứng dụng", glyph = "arrow-up-right")
            )
        ) { picked ->
            if (picked.id == "info") {
                openPackageInfo(app.component.packageName)
            } else {
                openApp(app)
            }
        }
    }

    private fun openPackageInfo(packageName: String) {
        runCatching {
            startActivity(
                Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName"))
            )
        }
    }

    private fun openApp(app: HomeApp) {
        openWithEffect {
            val opened = runCatching {
                startActivity(
                    Intent(Intent.ACTION_MAIN)
                        .addCategory(Intent.CATEGORY_LAUNCHER)
                        .setComponent(app.component)
                        .addFlags(
                            Intent.FLAG_ACTIVITY_NEW_TASK or
                                Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED
                        )
                )
            }.isSuccess
            if (!opened) {
                Toast.makeText(this, "Không mở được ${app.label}", Toast.LENGTH_SHORT).show()
            }
        }
    }

    /** Fade/zoom of the page just before the launch intent, like Nova's app-open effect. */
    private fun openWithEffect(action: () -> Unit) {
        val body = homeBody
        val effect = AppPrefs.launcherOpenEffect(this)
        if (body == null || effect == "none") {
            action()
            return
        }
        body.animate().apply {
            if (effect == "zoom") {
                scaleX(0.94f)
                scaleY(0.94f)
            }
            alpha(0.35f)
            duration = 120
            withEndAction {
                action()
                body.animate().alpha(1f).scaleX(1f).scaleY(1f).setDuration(0).start()
            }
        }.start()
    }

    private fun renderShortcuts() {
        val strip = shortcutGrid ?: return
        strip.removeAllViews()
        val shortcuts = AppPrefs.launcherShortcuts(this)
        if (shortcuts.isEmpty()) {
            strip.visibility = View.GONE
            return
        }
        strip.visibility = View.VISIBLE
        strip.columnCount = gridColumns()
        val columns = strip.columnCount.coerceAtLeast(1)
        shortcuts.forEachIndexed { index, item ->
            strip.addView(shortcutCell(item), GridLayout.LayoutParams(
                GridLayout.spec(index / columns),
                GridLayout.spec(index % columns, 1f)
            ).apply {
                width = 0
                height = dp(74)
            })
        }
    }

    private fun shortcutCell(item: ExpansionShortcut): LinearLayout = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        gravity = Gravity.CENTER_HORIZONTAL
        isClickable = true
        isFocusable = true
        contentDescription = item.label
        setPadding(dp(4), dp(6), dp(4), dp(6))
        setOnClickListener {
            openWithEffect {
                if (!LauncherShortcut.launch(this@PanelsHomeActivity, item.value)) {
                    Toast.makeText(
                        this@PanelsHomeActivity,
                        "Không mở được ${item.label}",
                        Toast.LENGTH_SHORT
                    ).show()
                }
            }
        }
        setOnLongClickListener { confirmRemoveShortcut(item); true }
        addView(ImageView(this@PanelsHomeActivity).apply {
            setImageDrawable(
                LauncherShortcut.shortcutIcon(this@PanelsHomeActivity, item.value, dp(42))
                    ?: packageManager.defaultActivityIcon
            )
            scaleType = ImageView.ScaleType.FIT_CENTER
        }, LinearLayout.LayoutParams(dp(42), dp(42)))
        addView(TextView(this@PanelsHomeActivity).apply {
            text = item.label
            textSize = 10f
            setTextColor(GlassUi.TEXT_SECONDARY)
            gravity = Gravity.CENTER
            maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.END
            includeFontPadding = false
            setPadding(0, dp(4), 0, 0)
        }, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        ))
    }

    private fun confirmRemoveShortcut(item: ExpansionShortcut) {
        GlassDialogs.show(
            this,
            item.label,
            listOf(GlassDialogs.Item("remove", "Xoá lối tắt", glyph = "trash-2"))
        ) {
            AppPrefs.setLauncherShortcuts(
                this,
                AppPrefs.launcherShortcuts(this).filterNot {
                    it.type == item.type && it.value == item.value
                }
            )
            renderShortcuts()
        }
    }

    private fun addShortcut() {
        if (!LauncherShortcut.hasAccess(this)) {
            Toast.makeText(
                this,
                "Đặt Panels làm launcher mặc định để xem toàn bộ lối tắt",
                Toast.LENGTH_LONG
            ).show()
            openDefaultHomeSettings(this)
            return
        }
        Toast.makeText(this, "Đang tải lối tắt…", Toast.LENGTH_SHORT).show()
        Thread {
            val seen = HashSet<String>()
            val items = runCatching { LauncherShortcut.queryAll(this) }
                .getOrNull()
                .orEmpty()
                .sortedBy { it.`package`.orEmpty() }
                .mapNotNull { info ->
                    val packageName = info.`package` ?: return@mapNotNull null
                    if (packageName == this.packageName) return@mapNotNull null
                    val shortcutId = info.id ?: return@mapNotNull null
                    val label = (info.shortLabel ?: info.longLabel)
                        ?.toString()?.trim().orEmpty()
                    if (label.isEmpty()) return@mapNotNull null
                    val value = LauncherShortcut.encode(
                        packageName,
                        shortcutId,
                        info.intent?.toUri(0)
                    )
                    if (!seen.add(value)) return@mapNotNull null
                    GlassDialogs.Item(
                        id = value,
                        label = label,
                        caption = packageName,
                        iconDrawable = LauncherShortcut.shortcutIcon(this, value, dp(34))
                    )
                }
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                if (items.isEmpty()) {
                    Toast.makeText(this, "Không tìm thấy lối tắt nào", Toast.LENGTH_SHORT).show()
                    return@runOnUiThread
                }
                GlassDialogs.show(
                    this,
                    "Thêm lối tắt",
                    items,
                    subtitle = "Ghim lối tắt lên màn hình chính",
                    searchable = true
                ) { picked ->
                    val value = picked.id
                    val existing = AppPrefs.launcherShortcuts(this)
                    if (existing.none { it.value == value }) {
                        AppPrefs.setLauncherShortcuts(
                            this,
                            existing + ExpansionShortcut("shortcut", value, picked.label)
                        )
                        renderShortcuts()
                    }
                }
            }
        }.start()
    }

    private fun addWidget() {
        val manager = AppWidgetManager.getInstance(this)
        val providers = runCatching { manager.installedProviders }.getOrNull().orEmpty()
        if (providers.isEmpty()) {
            Toast.makeText(this, "Không có widget nào cài trên máy", Toast.LENGTH_SHORT).show()
            return
        }
        val items = providers.map { info ->
            GlassDialogs.Item(
                id = info.provider.flattenToString(),
                label = runCatching { info.loadLabel(packageManager) }.getOrNull()
                    ?.toString()?.takeIf { it.isNotBlank() } ?: info.provider.packageName,
                caption = info.provider.packageName,
                glyph = "square-stack"
            )
        }
        GlassDialogs.show(
            this,
            "Thêm widget",
            items,
            subtitle = "Widget sẽ nằm trên màn hình chính",
            searchable = true
        ) { picked ->
            val info = providers.firstOrNull { it.provider.flattenToString() == picked.id }
            if (info != null) bindWidget(info)
        }
    }

    private fun bindWidget(info: AppWidgetProviderInfo) {
        val manager = AppWidgetManager.getInstance(this)
        val id = runCatching { widgetHost.allocateAppWidgetId() }.getOrNull()
        if (id == null) {
            Toast.makeText(this, "Không thêm được widget", Toast.LENGTH_SHORT).show()
            return
        }
        if (runCatching { manager.bindAppWidgetIdIfAllowed(id, info.provider) }
                .getOrDefault(false)
        ) {
            attachWidget(id)
            return
        }
        pendingWidgetId = id
        pendingWidgetProvider = info.provider
        val intent = Intent(AppWidgetManager.ACTION_APPWIDGET_BIND)
            .putExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, id)
            .putExtra(AppWidgetManager.EXTRA_APPWIDGET_PROVIDER, info.provider)
        val launched = runCatching { startActivityForResult(intent, REQUEST_BIND_WIDGET) }.isSuccess
        if (!launched) {
            widgetHost.deleteAppWidgetId(id)
            pendingWidgetId = AppWidgetManager.INVALID_APPWIDGET_ID
            pendingWidgetProvider = null
            Toast.makeText(this, "Không thêm được widget", Toast.LENGTH_SHORT).show()
        }
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != REQUEST_BIND_WIDGET) return
        val id = pendingWidgetId
        val provider = pendingWidgetProvider
        pendingWidgetId = AppWidgetManager.INVALID_APPWIDGET_ID
        pendingWidgetProvider = null
        if (id == AppWidgetManager.INVALID_APPWIDGET_ID) return
        if (resultCode == RESULT_OK) {
            val manager = AppWidgetManager.getInstance(this)
            if (manager.getAppWidgetInfo(id) == null && provider != null) {
                runCatching { manager.bindAppWidgetIdIfAllowed(id, provider) }
            }
            attachWidget(id)
        } else {
            widgetHost.deleteAppWidgetId(id)
            Toast.makeText(this, "Chưa thêm widget", Toast.LENGTH_SHORT).show()
        }
    }

    private fun attachWidget(id: Int) {
        val manager = AppWidgetManager.getInstance(this)
        val info = manager.getAppWidgetInfo(id)
        val view = if (info == null) {
            null
        } else {
            runCatching { widgetHost.createView(this, id, info) }.getOrNull()
        }
        if (view == null) {
            widgetHost.deleteAppWidgetId(id)
            Toast.makeText(this, "Không thêm được widget", Toast.LENGTH_SHORT).show()
            return
        }
        widgetArea?.addView(widgetContainer(id, view))
        val ids = AppPrefs.launcherWidgetIds(this).toMutableList()
        if (id !in ids) ids.add(id)
        AppPrefs.setLauncherWidgetIds(this, ids)
    }

    private fun widgetContainer(id: Int, view: View): FrameLayout = FrameLayout(this).apply {
        setPadding(0, dp(4), 0, dp(4))
        isLongClickable = true
        setOnLongClickListener { removeWidget(id); true }
        addView(view, FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT,
            FrameLayout.LayoutParams.WRAP_CONTENT
        ))
    }

    private fun removeWidget(id: Int) {
        runCatching { widgetHost.deleteAppWidgetId(id) }
        AppPrefs.setLauncherWidgetIds(this, AppPrefs.launcherWidgetIds(this) - id)
        restoreWidgets()
        Toast.makeText(this, "Đã xoá widget", Toast.LENGTH_SHORT).show()
    }

    private fun restoreWidgets() {
        val area = widgetArea ?: return
        area.removeAllViews()
        val manager = AppWidgetManager.getInstance(this)
        val alive = mutableListOf<Int>()
        AppPrefs.launcherWidgetIds(this).forEach { id ->
            val info = manager.getAppWidgetInfo(id) ?: return@forEach
            val view = runCatching { widgetHost.createView(this, id, info) }.getOrNull()
                ?: return@forEach
            alive.add(id)
            area.addView(widgetContainer(id, view))
        }
        if (alive != AppPrefs.launcherWidgetIds(this)) {
            AppPrefs.setLauncherWidgetIds(this, alive)
        }
    }

    // --- Long-press menu ---------------------------------------------------

    private fun showLauncherMenu() {
        if (menuOverlay != null) return
        val root = findViewById<ViewGroup>(android.R.id.content) ?: return
        val overlay = FrameLayout(this).apply {
            isClickable = true
            setOnClickListener { hideLauncherMenu() }
        }
        // Frosted backdrop without system blur: snapshot the page, downscale it
        // ~12x and let the ImageView's filtering stretch it back to size.
        if (AppPrefs.launcherMenuBlur(this)) {
            overlay.addView(frostedSnapshot(), FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            ))
        } else {
            overlay.addView(View(this).apply {
                setBackgroundColor(Color.argb(226, 8, 12, 20))
            }, FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            ))
        }
        overlay.addView(View(this).apply {
            setBackgroundColor(Color.argb(90, 0, 0, 0))
        }, FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT,
            FrameLayout.LayoutParams.MATCH_PARENT
        ))
        val sheet = buildMenuSheet()
        sheet.translationY = dp(26).toFloat()
        overlay.addView(sheet, FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT,
            FrameLayout.LayoutParams.WRAP_CONTENT,
            Gravity.BOTTOM
        ).apply {
            setMargins(dp(10), 0, dp(10), systemBarHeight("navigation_bar_height") + dp(12))
        })
        root.addView(overlay, ViewGroup.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.MATCH_PARENT
        ))
        menuOverlay = overlay
        overlay.alpha = 0f
        overlay.animate().alpha(1f).setDuration(140).start()
        sheet.animate().translationY(0f).setDuration(180).start()
    }

    private fun hideLauncherMenu() {
        val overlay = menuOverlay ?: return
        menuOverlay = null
        overlay.animate().alpha(0f).setDuration(110).withEndAction {
            (overlay.parent as? ViewGroup)?.removeView(overlay)
        }.start()
    }

    private fun frostedSnapshot(): ImageView {
        val decor = window.decorView
        val width = decor.width.takeIf { it > 0 } ?: resources.displayMetrics.widthPixels
        val height = decor.height.takeIf { it > 0 } ?: resources.displayMetrics.heightPixels
        val factor = 12
        val bitmap = Bitmap.createBitmap(
            (width / factor).coerceAtLeast(1),
            (height / factor).coerceAtLeast(1),
            Bitmap.Config.ARGB_8888
        )
        val canvas = Canvas(bitmap)
        canvas.scale(1f / factor, 1f / factor)
        runCatching { decor.draw(canvas) }
        return ImageView(this).apply {
            scaleType = ImageView.ScaleType.CENTER_CROP
            setImageBitmap(bitmap)
        }
    }

    private fun buildMenuSheet(): LinearLayout {
        val sheet = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = GradientDrawable().apply {
                cornerRadius = dp(24).toFloat()
                setColor(Color.argb(234, 13, 18, 28))
                setStroke(dp(1).coerceAtLeast(1), Color.argb(46, 235, 244, 255))
            }
            setPadding(dp(8), dp(8), dp(8), dp(10))
            isClickable = true
            setOnClickListener { }
        }
        sheet.addView(TextView(this).apply {
            text = "Màn hình chính"
            textSize = 12f
            setTextColor(GlassUi.TEXT_MUTED)
            includeFontPadding = false
            setPadding(dp(12), dp(4), dp(12), dp(6))
        })
        menuRow(sheet, "house", "Launcher mặc định") {
            hideLauncherMenu()
            openDefaultHomeSettings(this)
        }
        menuRow(sheet, "settings-2", "Cài đặt Panels") {
            hideLauncherMenu()
            startActivity(Intent(this, MainActivity::class.java))
        }
        menuRow(sheet, "sliders-horizontal", "Cài đặt launcher") {
            hideLauncherMenu()
            startActivity(Intent(this, LauncherSettingsActivity::class.java))
        }
        menuRow(sheet, "square-stack", "Thêm widget") {
            hideLauncherMenu()
            addWidget()
        }
        menuRow(sheet, "arrow-up-right", "Thêm lối tắt") {
            hideLauncherMenu()
            addShortcut()
        }
        menuRow(sheet, "image", "Hình nền") {
            hideLauncherMenu()
            openWallpaper()
        }
        menuRow(sheet, "ellipsis", "Thêm cài đặt") {
            hideLauncherMenu()
            startActivity(
                Intent(this, LauncherSettingsActivity::class.java)
                    .putExtra(LauncherSettingsActivity.EXTRA_ADVANCED, true)
            )
        }
        return sheet
    }

    private fun menuRow(sheet: LinearLayout, glyph: String, title: String, onClick: () -> Unit) {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(12), dp(11), dp(12), dp(11))
            isClickable = true
            isFocusable = true
            setOnClickListener { onClick() }
            background = RippleDrawable(
                ColorStateList.valueOf(Color.argb(40, 255, 255, 255)),
                null,
                GradientDrawable().apply {
                    cornerRadius = dp(14).toFloat()
                    setColor(Color.WHITE)
                }
            )
            addView(
                LucideGlyphView(this@PanelsHomeActivity, glyph, GlassUi.ACCENT),
                LinearLayout.LayoutParams(dp(18), dp(18))
            )
            addView(TextView(this@PanelsHomeActivity).apply {
                text = title
                textSize = 14f
                setTextColor(GlassUi.TEXT_PRIMARY)
                includeFontPadding = false
                setPadding(dp(12), 0, 0, 0)
            }, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        }
        sheet.addView(row, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        ))
    }

    private fun openWallpaper() {
        val opened = runCatching {
            startActivity(Intent.createChooser(Intent(Intent.ACTION_SET_WALLPAPER), "Hình nền"))
        }.isSuccess
        if (!opened) {
            Toast.makeText(this, "Không mở được hình nền", Toast.LENGTH_SHORT).show()
        }
    }

    private fun isDefaultHome(): Boolean {
        val resolved = packageManager.resolveActivity(
            Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME),
            PackageManager.MATCH_DEFAULT_ONLY
        )
        return resolved?.activityInfo?.packageName == packageName
    }

    private fun gridColumns(): Int {
        val saved = AppPrefs.launcherColumns(this)
        if (saved > 0) return saved
        val widthDp = resources.displayMetrics.widthPixels / resources.displayMetrics.density
        return (widthDp / 78f).toInt().coerceIn(4, 6)
    }

    private fun systemBarHeight(name: String): Int =
        resources.getIdentifier(name, "dimen", "android")
            .takeIf { it != 0 }
            ?.let { resources.getDimensionPixelSize(it) } ?: 0

    private fun dp(value: Int): Int = GlassUi.dp(this, value)

    private data class HomeApp(
        val component: ComponentName,
        val label: String,
        val icon: Drawable?
    )

    companion object {
        private const val LAUNCHER_WIDGET_HOST = 0x4C41
        private const val REQUEST_BIND_WIDGET = 611

        /** Opens the system default-home chooser, falling back gracefully. */
        fun openDefaultHomeSettings(context: Context) {
            val candidates = listOf(
                Intent(Settings.ACTION_HOME_SETTINGS),
                Intent(Settings.ACTION_MANAGE_DEFAULT_APPS_SETTINGS),
                Intent(Settings.ACTION_SETTINGS)
            )
            val intent = candidates.firstOrNull { candidate ->
                candidate.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                context.packageManager.resolveActivity(candidate, 0) != null
            } ?: return
            val opened = runCatching { context.startActivity(intent) }.isSuccess
            if (!opened) {
                Toast.makeText(
                    context,
                    "Không mở được cài đặt trình khởi chạy",
                    Toast.LENGTH_SHORT
                ).show()
            }
        }
    }
}
