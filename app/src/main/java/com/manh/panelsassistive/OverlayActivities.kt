package com.manh.panelsassistive

import android.app.Activity
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Typeface
import android.graphics.drawable.Drawable
import android.media.AudioManager
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.util.Log
import android.view.Gravity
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
 * Minimal home screen so Panels can be picked as the default launcher just
 * long enough for LauncherApps to expose the full shortcut set (the dynamic
 * entries that never show up in the picker otherwise). App grid, clock and a
 * way back to the settings — assembled from the glass components already in
 * the app instead of shipping a second launcher.
 */
class PanelsHomeActivity : Activity() {
    private val clockHandler = Handler(Looper.getMainLooper())
    private var clockView: TextView? = null
    private var dateView: TextView? = null
    private var statusView: TextView? = null
    private var grid: GridLayout? = null
    private var loadToken = 0
    private val tick = object : Runnable {
        override fun run() {
            renderClock()
            clockHandler.postDelayed(this, 30_000L)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.statusBarColor = GlassUi.PAGE_COLOR
        window.navigationBarColor = GlassUi.PAGE_COLOR
        buildUi()
    }

    override fun onResume() {
        super.onResume()
        renderClock()
        renderStatus()
        clockHandler.postDelayed(tick, 30_000L)
        loadApps()
    }

    override fun onPause() {
        super.onPause()
        clockHandler.removeCallbacks(tick)
    }

    override fun onBackPressed() {
        // A home screen never closes onto the app stacked underneath.
        if (isDefaultHome()) return
        super.onBackPressed()
    }

    private fun buildUi() {
        val statusBar = systemBarHeight("status_bar_height")
        val navBar = systemBarHeight("navigation_bar_height")
        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), statusBar + dp(14), dp(16), navBar + dp(12))
        }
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
        content.addView(clock)
        content.addView(date)

        val banner = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = GlassUi.glassSurface(this@PanelsHomeActivity, 16)
            setPadding(dp(12), dp(8), dp(10), dp(8))
            isClickable = true
            setOnClickListener { openDefaultHomeSettings(this@PanelsHomeActivity) }
        }
        val status = TextView(this).apply {
            textSize = 12f
            setTextColor(GlassUi.TEXT_SECONDARY)
            includeFontPadding = false
        }
        statusView = status
        banner.addView(status, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        banner.addView(TextView(this).apply {
            text = "Đổi"
            textSize = 12f
            setTextColor(GlassUi.ACCENT)
            setPadding(dp(8), dp(6), dp(4), dp(6))
        })
        content.addView(banner, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply { topMargin = dp(14) })

        val appGrid = GridLayout(this).apply {
            columnCount = columns()
            useDefaultMargins = false
            setPadding(0, dp(10), 0, dp(6))
        }
        grid = appGrid
        content.addView(appGrid, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        ))

        val actions = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, dp(10), 0, 0)
        }
        actions.addView(homeAction("Cài đặt Panels") {
            startActivity(Intent(this@PanelsHomeActivity, MainActivity::class.java))
        }, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
            marginEnd = dp(8)
        })
        actions.addView(homeAction("Trình khởi chạy") {
            openDefaultHomeSettings(this@PanelsHomeActivity)
        }, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        content.addView(actions)

        setContentView(ScrollView(this).apply {
            isFillViewport = true
            clipToPadding = false
            background = GlassUi.pageBackground()
            addView(content)
        })
    }

    private fun homeAction(label: String, action: () -> Unit): TextView =
        TextView(this).apply {
            text = label
            textSize = 13f
            gravity = Gravity.CENTER
            setTextColor(GlassUi.TEXT_PRIMARY)
            isClickable = true
            isFocusable = true
            background = GlassUi.glassSurface(this@PanelsHomeActivity, 16)
            setPadding(dp(10), dp(12), dp(10), dp(12))
            setOnClickListener { action() }
        }

    private fun renderClock() {
        val now = java.util.Date()
        clockView?.text = SimpleDateFormat("HH:mm", Locale.getDefault()).format(now)
        dateView?.text = SimpleDateFormat("EEEE, d MMMM", Locale.getDefault()).format(now)
    }

    private fun renderStatus() {
        statusView?.text = if (LauncherShortcut.hasAccess(this)) {
            "Đã có quyền launcher · lối tắt động hiện đầy đủ"
        } else {
            "Chưa phải màn hình chính · lối tắt động có thể bị ẩn"
        }
    }

    private fun loadApps() {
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
                if (token == loadToken && !isFinishing && !isDestroyed) renderApps(apps)
            }
        }.start()
    }

    private fun renderApps(apps: List<HomeApp>) {
        val grid = grid ?: return
        grid.removeAllViews()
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
        setOnLongClickListener {
            runCatching {
                startActivity(
                    Intent(
                        Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                        Uri.parse("package:${app.component.packageName}")
                    )
                )
            }
            true
        }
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
        }, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        ))
    }

    private fun openApp(app: HomeApp) {
        val opened = runCatching {
            startActivity(
                Intent(Intent.ACTION_MAIN)
                    .addCategory(Intent.CATEGORY_LAUNCHER)
                    .setComponent(app.component)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED)
            )
        }.isSuccess
        if (!opened) {
            Toast.makeText(this, "Không mở được ${app.label}", Toast.LENGTH_SHORT).show()
        }
    }

    private fun isDefaultHome(): Boolean {
        val resolved = packageManager.resolveActivity(
            Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME),
            PackageManager.MATCH_DEFAULT_ONLY
        )
        return resolved?.activityInfo?.packageName == packageName
    }

    private fun columns(): Int {
        val widthDp = resources.displayMetrics.widthPixels / resources.displayMetrics.density
        return (widthDp / 84f).toInt().coerceIn(4, 6)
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
