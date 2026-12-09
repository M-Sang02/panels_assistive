package com.manh.panelsassistive

import android.accessibilityservice.AccessibilityService
import android.app.Activity
import android.app.PendingIntent
import android.appwidget.AppWidgetHost
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProviderInfo
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.pm.LauncherApps
import android.content.pm.PackageManager
import android.content.pm.ShortcutInfo
import android.content.res.Resources
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.media.AudioManager
import android.net.Uri
import android.os.Bundle
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.Process
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.provider.MediaStore
import android.provider.Settings
import android.speech.RecognitionService
import android.speech.SpeechRecognizer
import android.service.voice.VoiceInteractionSession
import android.service.voice.VoiceInteractionSessionService
import android.service.voice.VoiceInteractionService
import android.text.InputType
import android.text.TextUtils
import android.util.Log
import android.view.Gravity
import android.view.Surface
import android.view.View
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityWindowInfo
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.core.content.res.ResourcesCompat
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import org.xmlpull.v1.XmlPullParser
import java.io.File
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.roundToInt

data class PanelItem(
    val type: String,
    val value: String,
    val label: String,
    val position: Int = -1,
    /** Column span; fractional values (2.4) are allowed and drawn exactly. */
    val spanX: Float = 1f,
    /** Row span; fractional values (3.5) are allowed and drawn exactly. */
    val spanY: Float = 1f,
    val instanceId: String = "$type:$value:${UUID.randomUUID()}",
    /** Fraction (0..1) of a cell the tile is shifted right, set by half-cell moves. */
    val offsetX: Float = 0f,
    /** Fraction (0..1) of a row the tile is shifted down. */
    val offsetY: Float = 0f
) {
    val id: String get() = instanceId

    /**
     * Grid cells reserved for this item. A 2×3.5 item still occupies four
     * rows: neighbours keep clear of the whole cells, so the remaining half
     * row stays empty below the item instead of being overlapped.
     */
    val occupiedColumns: Int get() = ceil(spanX).toInt().coerceAtLeast(1)
    val occupiedRows: Int get() = ceil(spanY).toInt().coerceAtLeast(1)
}

enum class PanelMoveResult { MOVED, BLOCKED, UNCHANGED }

data class ExpansionShortcut(
    val type: String,
    val value: String,
    val label: String
)

/** A home-screen folder holding flat component names in display order. */
data class LauncherFolder(
    val id: String,
    val name: String,
    val apps: List<String>
)

/** One chip of the ringer bar; disabled chips stay listed but are not drawn. */
data class RingerModeChoice(
    val key: String,
    val enabled: Boolean = true
)

/** What the panel was created for; only the starting geometry differs. */
object PanelKind {
    const val WIDGET = "widget"
    const val APP = "app"
}

data class WidgetPanelPage(
    val id: String,
    val name: String,
    val items: List<PanelItem> = emptyList(),
    val columns: Int = 10,
    val rows: Int = 10,
    val cellWidthDp: Int = 30,
    val rowHeightDp: Int = 30,
    val areaColumns: Int = 10,
    val areaRows: Int = 10,
    val areaPaddingDp: Int = 0,
    val backgroundOpacity: Int = 78,
    val backgroundColor: Int = 0xFF152438.toInt(),
    val kind: String = PanelKind.WIDGET,
    // Appearance is owned by each panel: the rim, corner radius and blur
    // tuned on one panel never follow the others. Fresh installs start
    // border-less with the widget panel blurring the full screen behind it.
    val cornerDp: Int = 26,
    val borderEnabled: Boolean = false,
    val borderAlpha: Int = 65,
    val borderWidthDp: Float = 1f,
    val blurEnabled: Boolean = true,
    val blurRadius: Int = 24,
    val blurScope: String = AppPrefs.BLUR_SCOPE_SCREEN
)

internal object PanelViewportMetrics {
    private const val CELL_GAP_DP = 6
    private const val CELL_MARGIN_DP = 3
    private const val GRID_INSET_DP = 4

    fun widthDp(columns: Int, cellWidthDp: Int) =
        columns.coerceAtLeast(1) * (cellWidthDp.coerceAtLeast(1) + CELL_GAP_DP) + GRID_INSET_DP

    fun heightDp(rows: Int, rowHeightDp: Int) =
        rows.coerceAtLeast(1) * (rowHeightDp.coerceAtLeast(1) + CELL_GAP_DP) + GRID_INSET_DP

    fun panelWidthDp(page: WidgetPanelPage) =
        widthDp(page.areaColumns, page.cellWidthDp) + page.areaPaddingDp.coerceIn(0, 100) * 2

    fun panelHeightDp(page: WidgetPanelPage) =
        heightDp(page.areaRows, page.rowHeightDp) + page.areaPaddingDp.coerceIn(0, 100) * 2

    /**
     * Single source of truth for the pixel geometry of the panel grids.
     *
     * Every slot is `sizePx + gapPx` wide, where `gapPx` is exactly twice the
     * 3dp margin each child gets. A cell spanning n slots therefore has to be
     * `sizePx * n + gapPx * (n - 1)` wide; using `dp(cell * n)` instead left
     * spanned widgets several pixels narrower than the slots they cover and
     * made them drift from the edit guides whenever the cell size changed.
     */
    fun sizePx(context: Context, sizeDp: Int): Int =
        (sizeDp.coerceAtLeast(1) * context.resources.displayMetrics.density).toInt()

    fun marginPx(context: Context): Int =
        (CELL_MARGIN_DP * context.resources.displayMetrics.density).toInt()

    fun gapPx(context: Context): Int = marginPx(context) * 2

    /** 2dp padding that GridLayout grids are created with. */
    fun insetPx(context: Context): Int =
        (2 * context.resources.displayMetrics.density).toInt()

    fun spanPx(context: Context, sizeDp: Int, span: Int): Int {
        val slots = span.coerceAtLeast(1)
        return sizePx(context, sizeDp) * slots + gapPx(context) * (slots - 1)
    }

    /**
     * Fractional span (for example 2.4 columns): cells are drawn exactly and
     * the last cell is only partially covered, so its trailing gap is
     * proportional too.
     */
    fun spanPx(context: Context, sizeDp: Int, span: Float): Int {
        val slots = span.coerceAtLeast(1f)
        return (sizePx(context, sizeDp) * slots + gapPx(context) * (slots - 1f))
            .roundToInt()
            .coerceAtLeast(1)
    }

    /** Distance between a cell edge and a fractional position inside the grid. */
    fun shiftPx(context: Context, sizeDp: Int, fraction: Float): Int =
        ((sizePx(context, sizeDp) + gapPx(context)).toFloat() * fraction)
            .roundToInt()
            .coerceAtLeast(0)

    /**
     * The spanned slot width converted back to dp with the same rounding used
     * to build the view. RemoteViews sizes are compared against this value, so
     * reporting `sizeDp * span + 6 * (span - 1)` overestimated wide widgets and
     * cropped their right/bottom edge. At one cell the two are identical.
     */
    fun spanDp(context: Context, sizeDp: Int, span: Int): Int =
        (spanPx(context, sizeDp, span) / context.resources.displayMetrics.density).toInt()

    fun spanDp(context: Context, sizeDp: Int, span: Float): Int =
        (spanPx(context, sizeDp, span) / context.resources.displayMetrics.density).toInt()
}

object AppPrefs {
    private const val FILE_NAME = "panels_assistive"
    private const val KEY_FLOAT_BALL_ENABLED = "float_ball_enabled"
    private const val KEY_FLOAT_BALL_HIDDEN_UNTIL = "float_ball_hidden_until"
    private const val KEY_START_ON_BOOT = "start_on_boot"
    private const val KEY_CIRCLE_SEARCH_DELAY = "circle_search_delay"
    private const val KEY_CIRCLE_SEARCH_VIBRATE = "circle_search_vibrate"
    private const val KEY_EXPANSION_SHORTCUTS = "expansion_shortcuts"
    private const val MAX_FLOAT_BALL_ICON_BYTES = 16 * 1024 * 1024
    private const val KEY_FLOAT_BALL_SIZE = "float_ball_size"
    private const val KEY_FLOAT_BALL_X = "float_ball_x"
    private const val KEY_FLOAT_BALL_Y = "float_ball_y"
    private const val KEY_FLOAT_BALL_SNAP = "float_ball_snap"
    private const val KEY_TAP_GESTURE_PREFIX = "tap_custom_"
    private const val KEY_PORTRAIT_PANELS = "portrait_panels"
    private const val KEY_LANDSCAPE_PANELS = "landscape_panels"
    private const val KEY_CURRENT_PORTRAIT_PANEL = "current_portrait_panel"
    private const val KEY_CURRENT_LANDSCAPE_PANEL = "current_landscape_panel"
    private const val KEY_PANEL_EDGE_PADDING_MIGRATED = "panel_edge_padding_migrated"
    private const val KEY_PANEL_BACKGROUNDS_MIGRATED = "panel_backgrounds_migrated"
    private const val KEY_LANDSCAPE_LAYOUT_ENABLED = "landscape_layout_enabled"
    private const val KEY_WIDGET_POPUP_ENABLED = "widget_popup_enabled"
    private const val KEY_POPUP_BLUR = "popup_blur"
    private const val KEY_POPUP_BLUR_RADIUS = "popup_blur_radius"
    private const val KEY_POPUP_BLUR_SCOPE = "popup_blur_scope"
    private const val KEY_POPUP_BLUR_MODE = "popup_blur_mode"
    private const val KEY_WIDGET_PANEL_BLUR = "widget_panel_blur"
    private const val KEY_WIDGET_PANEL_BLUR_RADIUS = "widget_panel_blur_radius"
    private const val KEY_WIDGET_PANEL_BLUR_SCOPE = "widget_panel_blur_scope"
    private const val KEY_QUICK_TILE_PRIMARY = "quick_tile_primary"
    private const val KEY_QUICK_TILE_SECONDARY = "quick_tile_secondary"
    private const val KEY_THEME = "app_theme"
    private const val KEY_THEME_ACCENT = "app_theme_accent"
    private const val KEY_THEME_BG = "app_theme_bg"
    private const val KEY_THEME_TEXT = "app_theme_text"
    private const val KEY_THEME_ICON = "app_theme_icon"
    private const val KEY_THEME_SLIDER = "app_theme_slider"
    private const val KEY_THEME_SLIDER_ALPHA = "app_theme_slider_alpha"
    private const val KEY_SHARED_PANEL_COLOR = "shared_panel_color"
    private const val KEY_SHARED_PANEL_OPACITY = "shared_panel_opacity"
    private const val KEY_SHARED_PANEL_CORNER = "shared_panel_corner"
    private const val KEY_POPUP_PANEL_COLOR = "popup_panel_color"
    private const val KEY_POPUP_PANEL_OPACITY = "popup_panel_opacity"
    private const val KEY_POPUP_PANEL_CORNER = "popup_panel_corner"
    private const val KEY_PANEL_BORDER = "panel_border_enabled"
    private const val KEY_PANEL_BORDER_ALPHA = "panel_border_alpha"
    private const val KEY_PANEL_BORDER_WIDTH = "panel_border_width"
    private const val KEY_WIDGET_BORDER = "widget_panel_border_enabled"
    private const val KEY_WIDGET_BORDER_ALPHA = "widget_panel_border_alpha"
    private const val KEY_WIDGET_BORDER_WIDTH = "widget_panel_border_width"
    private const val KEY_TAB_TRANSITION = "tab_transition"
    private const val KEY_PANEL_FREE_MODE = "panel_free_mode"
    private const val KEY_FREEFORM_APPS = "freeform_apps"
    private const val KEY_FREEFORM_ACTION_APPS = "freeform_action_apps"
    private const val KEY_FREEFORM_SHORTCUTS = "freeform_shortcuts"
    private const val KEY_FREEFORM_POLICY = "freeform_launch_policy"
    private const val KEY_FREEFORM_MODE = "freeform_oem_mode"
    private const val KEY_FREEFORM_FOLLOW = "freeform_follow_trigger"
    private const val KEY_FREEFORM_PORTRAIT = "freeform_layout_portrait"
    private const val KEY_FREEFORM_LANDSCAPE = "freeform_layout_landscape"
    private const val KEY_ICON_PACK_ENABLED = "icon_pack_enabled"
    private const val KEY_ICON_PACK_PACKAGE = "icon_pack_package"
    private const val KEY_ICON_MASK_ENABLED = "icon_mask_enabled"
    private const val KEY_ICON_OVERRIDES = "icon_overrides"
    private const val KEY_WIDGET_ACCENT = "widget_accent_color"
    private const val KEY_WIDGET_SHORTCUT = "widget_shortcut"
    private const val KEY_WIDGET_CONFIRM = "widget_confirm_before_add"
    private const val KEY_MUSIC_WIDGET_SOURCE = "music_widget_source"
    private const val KEY_MUSIC_WIDGET_PACKAGE = "music_widget_package"

    /** Sentinel in the shared music key: tapping any music widget opens no app. */
    const val WIDGET_NO_APP = "__none__"
    private const val KEY_EXPANSION_SLIDERS = "expansion_sliders"
    private const val KEY_EXPANSION_RINGER = "expansion_ringer_modes"
    private const val KEY_EXPANSION_QUICK_TOGGLES = "expansion_quick_toggles"
    private const val KEY_EXPANSION_AUTO_CLOSE = "expansion_auto_close_shortcut"
    private const val KEY_PANEL_LABELS = "panel_labels"
    private const val KEY_PANEL_MOVE_STEP = "panel_move_step"
    private const val KEY_CLOSE_PANEL_AFTER_TAP = "close_panel_after_tap"
    private const val KEY_FLOAT_BALL_ICON_URI = "float_ball_icon_uri"
    private const val KEY_FLOAT_BALL_ICON_MODE = "float_ball_icon_mode"
    private const val KEY_FLOAT_BALL_STATIC_URIS = "float_ball_static_uris"
    private const val KEY_FLOAT_BALL_GIF_URI = "float_ball_gif_uri"
    private const val KEY_FLOAT_BALL_GIF_PLAY = "float_ball_gif_play"
    private const val KEY_FLOAT_BALL_GIF_PAUSE_IDLE = "float_ball_gif_pause_idle"
    private const val KEY_FLOAT_BALL_GIF_IDLE_SECONDS = "float_ball_gif_idle_seconds"
    private const val KEY_FLOAT_BALL_SLIDESHOW = "float_ball_slideshow"
    private const val KEY_FLOAT_BALL_SLIDESHOW_INTERVAL = "float_ball_slideshow_interval"
    private const val KEY_FLOAT_BALL_SLIDESHOW_PAUSE_SCREEN_OFF = "float_ball_slideshow_pause_screen_off"
    private const val KEY_FLOAT_BALL_CROP_STATIC_SCALE = "float_ball_crop_static_scale"
    private const val KEY_FLOAT_BALL_CROP_STATIC_X = "float_ball_crop_static_x"
    private const val KEY_FLOAT_BALL_CROP_STATIC_Y = "float_ball_crop_static_y"
    private const val KEY_FLOAT_BALL_CROP_STATIC_CORNER = "float_ball_crop_static_corner"
    private const val KEY_FLOAT_BALL_CROP_GIF_SCALE = "float_ball_crop_gif_scale"
    private const val KEY_FLOAT_BALL_CROP_GIF_X = "float_ball_crop_gif_x"
    private const val KEY_FLOAT_BALL_CROP_GIF_Y = "float_ball_crop_gif_y"
    private const val KEY_FLOAT_BALL_CROP_GIF_CORNER = "float_ball_crop_gif_corner"
    private const val KEY_FLOAT_BALL_OPACITY = "float_ball_opacity"
    private const val KEY_FLOAT_BALL_CORNER = "float_ball_corner"
    private const val KEY_FLOAT_BALL_EDGE_HIDE_ENABLED = "float_ball_edge_hide_enabled"
    private const val KEY_FLOAT_BALL_EDGE_HIDE_PORTRAIT = "float_ball_edge_hide_portrait"
    private const val KEY_FLOAT_BALL_EDGE_HIDE_LANDSCAPE = "float_ball_edge_hide_landscape"
    private const val KEY_FLOAT_BALL_EDGE_VALUE_PORTRAIT = "float_ball_edge_value_portrait"
    private const val KEY_FLOAT_BALL_EDGE_VALUE_LANDSCAPE = "float_ball_edge_value_landscape"
    private const val KEY_FLOAT_BALL_AUTO_MIRROR = "float_ball_auto_mirror"
    private const val KEY_FLOAT_BALL_EDIT_ORIENTATION = "float_ball_edit_orientation"
    private const val KEY_FLOAT_BALL_FIXED_SIDE = "float_ball_fixed_side"
    private const val KEY_FLOAT_BALL_PORTRAIT_RIGHT_OFFSET = "float_ball_portrait_right_offset"
    private const val KEY_FLOAT_BALL_PORTRAIT_LEFT_OFFSET = "float_ball_portrait_left_offset"
    private const val KEY_FLOAT_BALL_LANDSCAPE_RIGHT_OFFSET = "float_ball_landscape_right_offset"
    private const val KEY_FLOAT_BALL_LANDSCAPE_LEFT_OFFSET = "float_ball_landscape_left_offset"
    private const val KEY_DIM_WHEN_IDLE = "dim_when_idle"
    private const val KEY_IDLE_OPACITY = "idle_opacity"
    private const val KEY_IDLE_DELAY_SECONDS = "idle_delay_seconds"
    private const val KEY_HAPTICS_ENABLED = "haptics_enabled"
    private const val KEY_HAPTIC_STRENGTH = "haptic_strength"
    private const val KEY_RECORDING_CONTROL_LABELS = "recording_control_labels"
    private const val KEY_RECORDING_PHONE_SOURCE = "recording_phone_source"
    private const val KEY_RECORDING_EXTERNAL_SOURCE = "recording_external_source"
    private const val KEY_ASSISTANT_REPLACEMENT_ENABLED = "assistant_replacement_enabled"
    private const val KEY_ASSISTANT_REPLACEMENT_ACTION = "assistant_replacement_action"
    private const val KEY_ROTATION_FORCED = "rotation_forced_mode"
    private const val KEY_ROTATION_ORIGINAL_AUTO = "rotation_original_auto"
    private const val KEY_ROTATION_ORIGINAL_USER = "rotation_original_user"
    private const val KEY_ROTATION_LAST_MODE = "rotation_last_mode"
    private const val KEY_FLASHLIGHT_ENABLED = "flashlight_enabled"
    private const val KEY_KEEP_SCREEN_ON = "keep_screen_on"
    private const val KEY_KEEP_SCREEN_ON_TIMEOUT = "keep_screen_on_timeout"
    private const val KEY_LAUNCHER_COLUMNS = "launcher_columns"
    private const val KEY_LAUNCHER_SHOW_CLOCK = "launcher_show_clock"
    private const val KEY_LAUNCHER_SHOW_LABELS = "launcher_show_labels"
    private const val KEY_LAUNCHER_OPEN_EFFECT = "launcher_open_effect"
    private const val KEY_LAUNCHER_MENU_BLUR = "launcher_menu_blur"
    private const val KEY_LAUNCHER_WIDGETS = "launcher_widgets"
    private const val KEY_LAUNCHER_SHORTCUTS = "launcher_shortcuts"
    private const val KEY_LAUNCHER_DOCK = "launcher_dock"
    private const val KEY_LAUNCHER_SEARCH_BAR = "launcher_search_bar"
    private const val KEY_LAUNCHER_WIDGET_SIZES = "launcher_widget_sizes"
    private const val KEY_LAUNCHER_FOLDERS = "launcher_folders"
    private const val KEY_GLASS_BLUR = "glass_blur"
    private const val KEY_PENDING_OVERLAY_ENABLE = "pending_overlay_enable"
    private const val KEY_BLACKLIST = "blacklist_apps"
    private const val KEY_CLOCK_LUNAR = "clock_lunar_enabled"
    private const val KEY_HIDE_FROM_RECENTS = "hide_from_recents"
    private const val KEY_PENDING_IMAGE_WIDGETS = "pending_image_widgets"
    private const val KEY_PENDING_BOARD_WIDGETS = "pending_board_widgets"
    private const val KEY_IMAGE_WIDGET_BASELINE = "pending_image_widget_baseline"
    private const val KEY_BOARD_BIND_IN_FLIGHT = "pending_board_bind_in_flight"
    private const val MAX_BACKUP_IMAGE_BYTES = 4 * 1024 * 1024
    private const val MAX_BACKUP_IMAGE_TOTAL_BYTES = 24 * 1024 * 1024

    /** Apps whose foreground window hides the Float Ball until the user leaves. */
    fun blacklistedPackages(context: Context): Set<String> =
        store(context).getStringSet(KEY_BLACKLIST, emptySet()) ?: emptySet()

    fun isBlacklisted(context: Context, packageName: String?): Boolean =
        !packageName.isNullOrBlank() && packageName in blacklistedPackages(context)

    fun setBlacklisted(context: Context, packageName: String, blocked: Boolean) {
        if (packageName.isBlank()) return
        val current = blacklistedPackages(context).toMutableSet()
        if (blocked) current.add(packageName) else current.remove(packageName)
        store(context).edit().putStringSet(KEY_BLACKLIST, current).apply()
    }

    /** Lunar line under the clock widget's date; on by default. */
    fun clockLunarEnabled(context: Context) =
        store(context).getBoolean(KEY_CLOCK_LUNAR, true)

    fun setClockLunarEnabled(context: Context, enabled: Boolean) {
        store(context).edit().putBoolean(KEY_CLOCK_LUNAR, enabled).apply()
    }

    fun hideFromRecents(context: Context) =
        store(context).getBoolean(KEY_HIDE_FROM_RECENTS, false)

    fun setHideFromRecents(context: Context, enabled: Boolean) {
        store(context).edit().putBoolean(KEY_HIDE_FROM_RECENTS, enabled).apply()
    }

    private fun store(context: Context) =
        context.getSharedPreferences(FILE_NAME, Context.MODE_PRIVATE)

    const val BLUR_SCOPE_SCREEN = "screen"
    const val BLUR_SCOPE_PANEL = "panel"

    /**
     * How the blurred backdrop behind a panel is produced:
     *  - [BLUR_MODE_AUTO]: the system cross-window blur only; when the system
     *    has blur off the panel asks once whether to try the Trợ năng backdrop
     *    instead of switching on its own;
     *  - [BLUR_MODE_ACCESSIBILITY]: always the Trợ năng screenshot backdrop;
     *  - [BLUR_MODE_DEVELOPER]: only the system blur, gated on the
     *    "Cho phép làm mờ cửa sổ" developer switch, never screenshots;
     *  - [BLUR_MODE_SHIZUKU]: like the system blur, but Shizuku re-issues
     *    "wm disable-blur 0" on every panel open for ROMs that switch the
     *    developer toggle off on their own (One UI).
     */
    const val BLUR_MODE_AUTO = "auto"
    const val BLUR_MODE_ACCESSIBILITY = "accessibility"
    const val BLUR_MODE_DEVELOPER = "developer"
    const val BLUR_MODE_SHIZUKU = "shizuku"

    val panelPalette = intArrayOf(
        0xFF152438.toInt(), 0xFF182A3A.toInt(), 0xFF1E3042.toInt(),
        0xFF202735.toInt(), 0xFF172E36.toInt(), 0xFF292238.toInt(),
        0xFF26313B.toInt()
    )

    fun floatBallEnabled(context: Context) =
        store(context).getBoolean(KEY_FLOAT_BALL_ENABLED, false)

    fun setFloatBallEnabled(context: Context, enabled: Boolean) {
        store(context).edit().putBoolean(KEY_FLOAT_BALL_ENABLED, enabled).apply()
    }

    /** Wall-clock end of a temporary hide; 0 when the Float Ball is not hidden. */
    fun floatBallHiddenUntil(context: Context) =
        store(context).getLong(KEY_FLOAT_BALL_HIDDEN_UNTIL, 0L)

    fun setFloatBallHiddenUntil(context: Context, until: Long) {
        store(context).edit().putLong(KEY_FLOAT_BALL_HIDDEN_UNTIL, until).apply()
    }

    fun startOnBoot(context: Context) =
        store(context).getBoolean(KEY_START_ON_BOOT, false)

    fun setStartOnBoot(context: Context, enabled: Boolean) {
        store(context).edit().putBoolean(KEY_START_ON_BOOT, enabled).apply()
    }

    fun circleSearchDelay(context: Context) =
        store(context).getInt(KEY_CIRCLE_SEARCH_DELAY, 300).coerceIn(0, 2000)

    fun setCircleSearchDelay(context: Context, value: Int) {
        store(context).edit().putInt(KEY_CIRCLE_SEARCH_DELAY, value.coerceIn(0, 2000)).apply()
    }

    fun circleSearchVibrate(context: Context) =
        store(context).getBoolean(KEY_CIRCLE_SEARCH_VIBRATE, true)

    fun setCircleSearchVibrate(context: Context, enabled: Boolean) {
        store(context).edit().putBoolean(KEY_CIRCLE_SEARCH_VIBRATE, enabled).apply()
    }

    const val EXPANSION_SHORTCUT_SLOTS = 8

    fun expansionShortcuts(context: Context): List<ExpansionShortcut?> {
        val slots = EXPANSION_SHORTCUT_SLOTS
        val saved = store(context).getString(KEY_EXPANSION_SHORTCUTS, null) ?: return List(slots) { null }
        return try {
            val array = JSONArray(saved)
            List(slots) { index ->
                if (index >= array.length() || array.isNull(index)) {
                    null
                } else {
                    array.getJSONObject(index).let { item ->
                        ExpansionShortcut(
                            item.getString("type"),
                            item.getString("value"),
                            item.getString("label")
                        )
                    }
                }
            }
        } catch (error: JSONException) {
            Log.e("PanelsAssistive", "Unable to read expansion shortcuts", error)
            List(slots) { null }
        }
    }

    fun setExpansionShortcut(context: Context, index: Int, shortcut: ExpansionShortcut?) {
        require(index in 0 until EXPANSION_SHORTCUT_SLOTS)
        val items = expansionShortcuts(context).toMutableList()
        items[index] = shortcut
        val array = JSONArray()
        items.forEach { item ->
            array.put(item?.let {
                JSONObject()
                    .put("type", it.type)
                    .put("value", it.value)
                    .put("label", it.label)
            })
        }
        store(context).edit().putString(KEY_EXPANSION_SHORTCUTS, array.toString()).apply()
    }

    /** Ordered keys shown as vertical bars in the expansion panel; media sits last by default. */
    val EXPANSION_SLIDER_KEYS = listOf("brightness", "ring", "notification", "alarm", "media")
    private val DEFAULT_EXPANSION_SLIDERS = EXPANSION_SLIDER_KEYS

    fun expansionSliders(context: Context): List<String> {
        val saved = store(context).getString(KEY_EXPANSION_SLIDERS, null) ?: return DEFAULT_EXPANSION_SLIDERS
        val keys = saved.split(',').filter { it in EXPANSION_SLIDER_KEYS }.distinct()
        return keys.ifEmpty { DEFAULT_EXPANSION_SLIDERS }
    }

    fun setExpansionSliders(context: Context, keys: List<String>) {
        val valid = keys.filter { it in EXPANSION_SLIDER_KEYS }.distinct()
        store(context).edit()
            .putString(KEY_EXPANSION_SLIDERS, valid.ifEmpty { DEFAULT_EXPANSION_SLIDERS }.joinToString(","))
            .apply()
    }

    /** Ringer chips in display order; a disabled chip keeps its place but is hidden. */
    val RINGER_MODE_KEYS = listOf("normal", "vibrate", "silent")
    private const val DEFAULT_EXPANSION_RINGER = "normal:1,vibrate:1,silent:1"

    fun expansionRingerModes(context: Context): List<RingerModeChoice> {
        val saved = store(context).getString(KEY_EXPANSION_RINGER, null) ?: DEFAULT_EXPANSION_RINGER
        val parsed = saved.split(',').mapNotNull { entry ->
            val key = entry.substringBefore(':')
            if (key !in RINGER_MODE_KEYS) return@mapNotNull null
            RingerModeChoice(key, entry.substringAfter(':', "1") != "0")
        }.distinctBy { it.key }
        if (parsed.isEmpty()) return RINGER_MODE_KEYS.map { RingerModeChoice(it) }
        val missing = RINGER_MODE_KEYS.filter { key -> parsed.none { it.key == key } }
        return parsed + missing.map { RingerModeChoice(it) }
    }

    fun setExpansionRingerModes(context: Context, choices: List<RingerModeChoice>) {
        val ordered = choices.filter { it.key in RINGER_MODE_KEYS }.distinctBy { it.key }
        store(context).edit()
            .putString(KEY_EXPANSION_RINGER, ordered.joinToString(",") {
                "${it.key}:${if (it.enabled) 1 else 0}"
            })
            .apply()
    }

    /** Quick buttons that flank the ringer pill: one slot per side, null = empty side. */
    val QUICK_TOGGLE_KEYS = listOf(
        "auto_brightness", "media_play_pause", "torch", "auto_rotate", "night_light",
        "keep_screen_on"
    )
    const val EXPANSION_QUICK_TOGGLE_SLOTS = 2

    fun expansionQuickToggles(context: Context): List<String?> {
        val saved = store(context).getString(KEY_EXPANSION_QUICK_TOGGLES, null)
            ?: return List(EXPANSION_QUICK_TOGGLE_SLOTS) { null }
        val parts = saved.split(',')
        return List(EXPANSION_QUICK_TOGGLE_SLOTS) { index ->
            parts.getOrNull(index)?.takeIf { it in QUICK_TOGGLE_KEYS }
        }
    }

    fun setExpansionQuickToggle(context: Context, index: Int, key: String?) {
        require(index in 0 until EXPANSION_QUICK_TOGGLE_SLOTS)
        val items = expansionQuickToggles(context).toMutableList()
        items[index] = key?.takeIf { it in QUICK_TOGGLE_KEYS }
        store(context).edit()
            .putString(KEY_EXPANSION_QUICK_TOGGLES, items.joinToString(",") { it ?: "" })
            .apply()
    }

    // --- Home screen (PanelsHomeActivity / LauncherSettingsActivity) ------

    /** 0 = automatic column count, otherwise 4..6 columns. */
    fun launcherColumns(context: Context): Int =
        store(context).getInt(KEY_LAUNCHER_COLUMNS, 0).coerceIn(0, 6)

    fun setLauncherColumns(context: Context, columns: Int) {
        store(context).edit().putInt(KEY_LAUNCHER_COLUMNS, columns.coerceIn(0, 6)).apply()
    }

    fun launcherShowClock(context: Context): Boolean =
        store(context).getBoolean(KEY_LAUNCHER_SHOW_CLOCK, true)

    fun setLauncherShowClock(context: Context, enabled: Boolean) {
        store(context).edit().putBoolean(KEY_LAUNCHER_SHOW_CLOCK, enabled).apply()
    }

    fun launcherShowLabels(context: Context): Boolean =
        store(context).getBoolean(KEY_LAUNCHER_SHOW_LABELS, true)

    fun setLauncherShowLabels(context: Context, enabled: Boolean) {
        store(context).edit().putBoolean(KEY_LAUNCHER_SHOW_LABELS, enabled).apply()
    }

    /** "none" | "fade" | "zoom" — animated before an app opens from the home screen. */
    fun launcherOpenEffect(context: Context): String =
        store(context).getString(KEY_LAUNCHER_OPEN_EFFECT, "fade") ?: "fade"

    fun setLauncherOpenEffect(context: Context, effect: String) {
        val valid = effect.takeIf { it in setOf("none", "fade", "zoom") } ?: "fade"
        store(context).edit().putString(KEY_LAUNCHER_OPEN_EFFECT, valid).apply()
    }

    fun launcherMenuBlur(context: Context): Boolean =
        store(context).getBoolean(KEY_LAUNCHER_MENU_BLUR, true)

    fun setLauncherMenuBlur(context: Context, enabled: Boolean) {
        store(context).edit().putBoolean(KEY_LAUNCHER_MENU_BLUR, enabled).apply()
    }

    /** Flat component strings in the dock; null means "not customised yet". */
    fun launcherDock(context: Context): List<String>? =
        store(context).getString(KEY_LAUNCHER_DOCK, null)
            ?.split('|')
            ?.filter { it.isNotBlank() }

    fun setLauncherDock(context: Context, dock: List<String>) {
        store(context).edit().putString(KEY_LAUNCHER_DOCK, dock.joinToString("|")).apply()
    }

    fun resetLauncherDock(context: Context) {
        store(context).edit().remove(KEY_LAUNCHER_DOCK).apply()
    }

    fun launcherSearchBar(context: Context): Boolean =
        store(context).getBoolean(KEY_LAUNCHER_SEARCH_BAR, true)

    fun setLauncherSearchBar(context: Context, enabled: Boolean) {
        store(context).edit().putBoolean(KEY_LAUNCHER_SEARCH_BAR, enabled).apply()
    }

    fun launcherWidgetIds(context: Context): List<Int> =
        store(context).getString(KEY_LAUNCHER_WIDGETS, null)
            ?.split(',')
            ?.mapNotNull { it.trim().toIntOrNull() }
            ?: emptyList()

    fun setLauncherWidgetIds(context: Context, ids: List<Int>) {
        store(context).edit().putString(KEY_LAUNCHER_WIDGETS, ids.joinToString(",")).apply()
    }

    fun launcherShortcuts(context: Context): List<ExpansionShortcut> {
        val saved = store(context).getString(KEY_LAUNCHER_SHORTCUTS, null)
            ?: return emptyList()
        return try {
            val array = JSONArray(saved)
            (0 until array.length()).mapNotNull { index ->
                if (array.isNull(index)) {
                    null
                } else {
                    array.getJSONObject(index).let {
                        ExpansionShortcut(
                            it.getString("type"),
                            it.getString("value"),
                            it.getString("label")
                        )
                    }
                }
            }
        } catch (error: JSONException) {
            Log.e("PanelsAssistive", "Unable to read launcher shortcuts", error)
            emptyList()
        }
    }

    fun setLauncherShortcuts(context: Context, shortcuts: List<ExpansionShortcut>) {
        val array = JSONArray()
        shortcuts.forEach { item ->
            array.put(
                JSONObject()
                    .put("type", item.type)
                    .put("value", item.value)
                    .put("label", item.label)
            )
        }
        store(context).edit().putString(KEY_LAUNCHER_SHORTCUTS, array.toString()).apply()
    }

    /** Frosted-glass surfaces on the home screen; battery saver wins at draw time. */
    fun glassBlurEnabled(context: Context): Boolean =
        store(context).getBoolean(KEY_GLASS_BLUR, true)

    fun setGlassBlurEnabled(context: Context, enabled: Boolean) {
        store(context).edit().putBoolean(KEY_GLASS_BLUR, enabled).apply()
    }

    /**
     * Per-widget size token: first char = width (1 half, 2 full),
     * second char = height (1 compact, 2 wrap, 3 tall).
     */
    fun launcherWidgetSizes(context: Context): Map<Int, String> {
        val saved = store(context).getString(KEY_LAUNCHER_WIDGET_SIZES, null)
            ?: return emptyMap()
        val result = LinkedHashMap<Int, String>()
        saved.split('|').forEach { entry ->
            val id = entry.substringBefore(':', "").toIntOrNull() ?: return@forEach
            val token = entry.substringAfter(':', "")
            if (token.length == 2) result[id] = token
        }
        return result
    }

    fun setLauncherWidgetSizes(context: Context, sizes: Map<Int, String>) {
        store(context).edit().putString(
            KEY_LAUNCHER_WIDGET_SIZES,
            sizes.entries.joinToString("|") { "${it.key}:${it.value}" }
        ).apply()
    }

    fun launcherFolders(context: Context): List<LauncherFolder> {
        val saved = store(context).getString(KEY_LAUNCHER_FOLDERS, null)
            ?: return emptyList()
        return try {
            val array = JSONArray(saved)
            (0 until array.length()).mapNotNull { index ->
                if (array.isNull(index)) return@mapNotNull null
                val item = array.getJSONObject(index)
                val encodedApps = item.optJSONArray("apps") ?: JSONArray()
                val apps = (0 until encodedApps.length()).mapNotNull { appIndex ->
                    encodedApps.optString(appIndex).takeIf { it.isNotBlank() }
                }
                LauncherFolder(
                    item.getString("id"),
                    item.getString("name"),
                    apps
                )
            }
        } catch (error: JSONException) {
            Log.e("PanelsAssistive", "Unable to read launcher folders", error)
            emptyList()
        }
    }

    fun setLauncherFolders(context: Context, folders: List<LauncherFolder>) {
        val array = JSONArray()
        folders.forEach { folder ->
            val apps = JSONArray()
            folder.apps.forEach { apps.put(it) }
            array.put(
                JSONObject()
                    .put("id", folder.id)
                    .put("name", folder.name)
                    .put("apps", apps)
            )
        }
        store(context).edit().putString(KEY_LAUNCHER_FOLDERS, array.toString()).apply()
    }

    fun exportSettings(context: Context): String {
        val values = JSONObject()
        store(context).all.forEach { (key, value) ->
            // Restore bookkeeping is transient and must not travel with a backup.
            if (key.startsWith("pending_")) return@forEach
            val encoded = JSONObject()
            when (value) {
                is Boolean -> encoded.put("type", "boolean").put("value", value)
                is Int -> encoded.put("type", "int").put("value", value)
                is Long -> encoded.put("type", "long").put("value", value)
                is Float -> {
                    if (!value.isFinite()) return@forEach
                    encoded.put("type", "float").put("value", value.toDouble())
                }
                is String -> encoded.put("type", "string").put("value", value)
                is Set<*> -> {
                    // Skip exotic sets instead of failing the whole backup.
                    if (!value.all { it is String }) return@forEach
                    encoded.put("type", "string_set").put("value", JSONArray(value))
                }
                else -> return@forEach
            }
            values.put(key, encoded)
        }
        val result = JSONObject()
            .put("format", "panels-assistive-settings")
            .put("version", 1)
            .put("preferences", values)
        runCatching {
            floatBallIconUri(context)?.let { savedUri ->
                val uri = android.net.Uri.parse(savedUri)
                val bytes = context.contentResolver.openInputStream(uri)?.use { input ->
                    val output = java.io.ByteArrayOutputStream()
                    val buffer = ByteArray(8192)
                    var total = 0
                    while (true) {
                        val read = input.read(buffer)
                        if (read < 0) break
                        total += read
                        if (total > MAX_FLOAT_BALL_ICON_BYTES) {
                            throw java.io.IOException("Float Ball icon exceeds the 16 MB export limit.")
                        }
                        output.write(buffer, 0, read)
                    }
                    output.toByteArray()
                } ?: throw java.io.IOException("Unable to read the selected Float Ball icon.")
                result.put(
                    "floatBallIcon",
                    JSONObject()
                        .put("mimeType", context.contentResolver.getType(uri) ?: "image/*")
                        .put(
                            "base64",
                            android.util.Base64.encodeToString(bytes, android.util.Base64.NO_WRAP)
                        )
                )
            }
        }
        // The panel JSON is already part of the preferences above; the widget
        // providers are recorded too so the cards can be re-bound on restore.
        runCatching {
            val boardWidgets = JSONArray()
            val widgetManager = AppWidgetManager.getInstance(context)
            listOf(false, true).forEach { landscape ->
                panelPages(context, landscape).forEach pageLoop@ { page ->
                    page.items.filter { it.type == PanelItemType.WIDGET }.forEach itemLoop@ { item ->
                        val widgetId = item.value.toIntOrNull() ?: return@itemLoop
                        val info = widgetManager.getAppWidgetInfo(widgetId) ?: return@itemLoop
                        boardWidgets.put(
                            JSONObject()
                                .put("landscape", landscape)
                                .put("pageId", page.id)
                                .put("instanceId", item.instanceId)
                                .put("provider", info.provider.flattenToString())
                                .put("label", item.label)
                                .put("sourceId", widgetId)
                        )
                    }
                }
            }
            result.put("boardWidgets", boardWidgets)
        }.onFailure { Log.w(TAG, "Unable to export board widget metadata", it) }
        // Gallery URIs rarely survive another device, so each image card that
        // lives inside a panel is embedded as one picture (the cover) inside
        // the JSON backup. Cards pinned on the launcher are not backed up.
        runCatching {
            val boardWidgetIds = listOf(false, true).flatMap { landscape ->
                panelPages(context, landscape).flatMap { page ->
                    page.items.filter { it.type == PanelItemType.WIDGET }
                        .mapNotNull { it.value.toIntOrNull() }
                }
            }.toSet()
            val imageWidgets = JSONArray()
            var imageBudget = MAX_BACKUP_IMAGE_TOTAL_BYTES
            imageWidgetIds(context).filter { it in boardWidgetIds }.forEach { widgetId ->
                val uris = imageWidgetUris(context, widgetId)
                val cover = imageWidgetCover(context, widgetId)?.takeIf { it in uris }
                    ?: uris.first()
                val entry = JSONObject()
                    .put("sourceId", widgetId)
                    .put("uris", JSONArray(uris))
                    .put("cover", cover)
                    .put("qrMode", imageWidgetQrMode(context, widgetId))
                    .put("qr", imageWidgetQr(context, widgetId)?.toJson().orEmpty())
                if (!cover.isNullOrBlank()) {
                    val bytes = readImageBytes(context, cover, minOf(imageBudget, MAX_BACKUP_IMAGE_BYTES))
                    if (bytes != null && bytes.isNotEmpty()) {
                        imageBudget -= bytes.size
                        entry.put(
                            "image",
                            JSONObject()
                                .put(
                                    "mimeType",
                                    context.contentResolver.getType(Uri.parse(cover)) ?: "image/*"
                                )
                                .put(
                                    "base64",
                                    android.util.Base64.encodeToString(
                                        bytes,
                                        android.util.Base64.NO_WRAP
                                    )
                                )
                        )
                    }
                }
                imageWidgets.put(entry)
            }
            result.put("imageWidgets", imageWidgets)
        }.onFailure { Log.w(TAG, "Unable to export image widget contents", it) }
        return result.toString(2)
    }

    private fun readImageBytes(context: Context, uri: String, limit: Int): ByteArray? {
        if (limit <= 0) return null
        return runCatching {
            val input = context.contentResolver.openInputStream(Uri.parse(uri)) ?: return null
            input.use { stream ->
                val output = java.io.ByteArrayOutputStream()
                val buffer = ByteArray(8192)
                var total = 0
                while (true) {
                    val read = stream.read(buffer)
                    if (read < 0) break
                    total += read
                    if (total > limit) return null
                    output.write(buffer, 0, read)
                }
                output.toByteArray()
            }
        }.getOrNull()
    }

    fun importSettings(context: Context, serialized: String) {
        val root = JSONObject(serialized)
        require(root.optString("format") == "panels-assistive-settings" && root.optInt("version") == 1) {
            "Unsupported settings file."
        }
        val values = root.optJSONObject("preferences") ?: throw JSONException("Missing preferences.")
        val iconMimeType = root.optJSONObject("floatBallIcon")?.optString("mimeType", "image/*")
        val iconBytes = runCatching {
            root.optJSONObject("floatBallIcon")?.let { icon ->
                val encoded = icon.getString("base64")
                if (encoded.isBlank()) throw JSONException("Empty Float Ball icon.")
                if (encoded.length > ((MAX_FLOAT_BALL_ICON_BYTES + 2) / 3) * 4) {
                    throw java.io.IOException("Float Ball icon exceeds the 16 MB import limit.")
                }
                android.util.Base64.decode(encoded, android.util.Base64.DEFAULT).also {
                    if (it.isEmpty() || it.size > MAX_FLOAT_BALL_ICON_BYTES) {
                        throw java.io.IOException("Float Ball icon is empty or exceeds the 16 MB import limit.")
                    }
                }
            }
        }.getOrNull()
        val editor = store(context).edit().clear()
        val keys = values.keys()
        while (keys.hasNext()) {
            val key = keys.next()
            val encoded = values.optJSONObject(key) ?: continue
            runCatching {
                when (encoded.getString("type")) {
                    "boolean" -> editor.putBoolean(key, encoded.getBoolean("value"))
                    "int" -> editor.putInt(key, encoded.getInt("value"))
                    "long" -> editor.putLong(key, encoded.getLong("value"))
                    "float" -> editor.putFloat(key, encoded.getDouble("value").toFloat())
                    "string" -> editor.putString(key, encoded.getString("value"))
                    "string_set" -> {
                        val value = encoded.optJSONArray("value")
                        if (value != null) {
                            val items = (0 until value.length()).map { value.getString(it) }.toSet()
                            editor.putStringSet(key, items)
                        }
                    }
                }
            }
        }
        iconBytes?.let { bytes ->
            val name = "float-ball-icon-${UUID.randomUUID()}"
            val file = java.io.File(context.filesDir, name)
            val temporaryFile = java.io.File(context.filesDir, "$name.tmp")
            val importedUri = runCatching {
                try {
                    temporaryFile.outputStream().use { it.write(bytes) }
                    if (!temporaryFile.renameTo(file)) {
                        throw java.io.IOException("Unable to store the imported Float Ball icon.")
                    }
                } finally {
                    if (temporaryFile.exists()) temporaryFile.delete()
                }
                android.net.Uri.fromFile(file).toString()
            }.getOrNull()
            if (importedUri != null) {
                editor.putString(KEY_FLOAT_BALL_ICON_URI, importedUri)
                if (iconMimeType.equals("image/gif", ignoreCase = true)) {
                    editor.putString(KEY_FLOAT_BALL_ICON_MODE, "gif")
                    editor.putString(KEY_FLOAT_BALL_GIF_URI, importedUri)
                    editor.putBoolean(KEY_FLOAT_BALL_GIF_PLAY, false)
                } else {
                    editor.putString(KEY_FLOAT_BALL_ICON_MODE, "static")
                    editor.putString(
                        KEY_FLOAT_BALL_STATIC_URIS,
                        JSONArray().put(importedUri).toString()
                    )
                    editor.putBoolean(KEY_FLOAT_BALL_SLIDESHOW, false)
                }
            }
        }
        val pendingImages = JSONArray()
        val importedImages = root.optJSONArray("imageWidgets")
        if (importedImages != null) {
            for (index in 0 until importedImages.length()) {
                val entry = importedImages.optJSONObject(index) ?: continue
                val stored = JSONObject()
                    .put("sourceId", entry.optInt("sourceId", -1))
                    .put("uris", entry.optJSONArray("uris") ?: JSONArray())
                    .put("cover", entry.optString("cover", ""))
                    .put("qrMode", entry.optBoolean("qrMode", false))
                    .put("qr", entry.optString("qr", ""))
                val image = entry.optJSONObject("image")
                if (image != null) {
                    val bytes = runCatching {
                        android.util.Base64.decode(
                            image.optString("base64"),
                            android.util.Base64.DEFAULT
                        )
                    }.getOrNull()
                    if (bytes != null && bytes.isNotEmpty()) {
                        val file = java.io.File(
                            context.filesDir,
                            "restored-image-${UUID.randomUUID()}.png"
                        )
                        runCatching { file.outputStream().use { it.write(bytes) } }
                        stored.put("imageUri", Uri.fromFile(file).toString())
                    }
                }
                if (stored.optJSONArray("uris")?.length() == 0 &&
                    stored.optString("imageUri").isBlank()
                ) {
                    continue
                }
                pendingImages.put(stored)
            }
        }
        if (pendingImages.length() > 0) {
            editor.putString(KEY_PENDING_IMAGE_WIDGETS, pendingImages.toString())
        } else {
            editor.remove(KEY_PENDING_IMAGE_WIDGETS)
        }
        val importedBoardWidgets = root.optJSONArray("boardWidgets")
        if (importedBoardWidgets != null && importedBoardWidgets.length() > 0) {
            editor.putString(KEY_PENDING_BOARD_WIDGETS, importedBoardWidgets.toString())
        } else {
            editor.remove(KEY_PENDING_BOARD_WIDGETS)
        }
        if (!editor.commit()) {
            throw java.io.IOException("Unable to save imported settings.")
        }
    }

    const val REQUEST_BIND_BOARD = 47

    fun widgetsPending(context: Context): Boolean =
        pendingImageWidgets(context).isNotEmpty() || pendingBoardWidgets(context).isNotEmpty()

    /**
     * Runs after a settings import: restores the image cards that live inside
     * the panels, then re-binds the panel widgets. Nothing is offered to the
     * home screen — the backup only covers in-app content.
     */
    fun restoreWidgets(activity: Activity) {
        if (applyPendingImageWidgets(activity) > 0) {
            GlassWidgets.refreshAll(activity)
        }
        restoreBoardWidgets(activity)
    }

    private fun restoreBoardWidgets(activity: Activity) {
        val pending = pendingBoardWidgets(activity)
        if (pending.isEmpty()) return
        val manager = AppWidgetManager.getInstance(activity)
        val host = AppWidgetHost(activity, FloatBallService.WIDGET_HOST_ID)
        var missing = 0
        pending.toList().forEach { entry ->
            val info = manager.installedProviders.firstOrNull { providerInfo ->
                providerInfo.provider.flattenToString() == entry.provider
            } ?: manager.installedProviders.firstOrNull { providerInfo ->
                val flattened = entry.provider.split('/', limit = 2)
                flattened.size == 2 &&
                    providerInfo.provider.packageName == flattened[0] &&
                    providerInfo.provider.className == flattened[1]
            }
            if (info == null) {
                missing++
                removePendingBoardWidget(activity, entry.instanceId)
                return@forEach
            }
            val widgetId = runCatching { host.allocateAppWidgetId() }.getOrNull() ?: run {
                missing++
                removePendingBoardWidget(activity, entry.instanceId)
                return@forEach
            }
            if (manager.bindAppWidgetIdIfAllowed(widgetId, info.provider)) {
                completeBoardWidget(activity, entry, info, widgetId)
                return@forEach
            }
            setBoardBindInFlight(activity, entry.instanceId, widgetId)
            val intent = Intent(AppWidgetManager.ACTION_APPWIDGET_BIND)
                .putExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, widgetId)
                .putExtra(AppWidgetManager.EXTRA_APPWIDGET_PROVIDER, info.provider)
            val launched = runCatching {
                activity.startActivityForResult(intent, REQUEST_BIND_BOARD)
            }.isSuccess
            if (!launched) {
                clearBoardBindInFlight(activity)
                missing++
                removePendingBoardWidget(activity, entry.instanceId)
            } else {
                return
            }
        }
        if (missing > 0) {
            Toast.makeText(
                activity,
                "Không thể khôi phục $missing widget trong bảng tiện ích.",
                Toast.LENGTH_LONG
            ).show()
        }
    }

    fun handleRestoreResult(activity: Activity, requestCode: Int, resultCode: Int): Boolean {
        if (requestCode != REQUEST_BIND_BOARD) return false
        val inFlight = boardBindInFlight(activity)
        clearBoardBindInFlight(activity)
        if (inFlight == null) return true
        val (instanceId, widgetId) = inFlight
        val entry = pendingBoardWidgets(activity).firstOrNull { it.instanceId == instanceId }
        if (entry != null) {
            val manager = AppWidgetManager.getInstance(activity)
            val info = manager.getAppWidgetInfo(widgetId)
            if (resultCode == Activity.RESULT_OK && info != null &&
                manager.bindAppWidgetIdIfAllowed(widgetId, info.provider)
            ) {
                completeBoardWidget(activity, entry, info, widgetId)
            } else {
                removePendingBoardWidget(activity, instanceId)
            }
        }
        restoreBoardWidgets(activity)
        return true
    }

    private fun completeBoardWidget(
        activity: Activity,
        entry: PendingBoardWidget,
        info: AppWidgetProviderInfo,
        widgetId: Int
    ) {
        replacePanelWidgetId(activity, entry.landscape, entry.pageId, entry.instanceId, widgetId)
        removePendingBoardWidget(activity, entry.instanceId)
        if (info.provider == ComponentName(activity, GlassImageWidget::class.java)) {
            val pending = pendingImageWidgets(activity)
            val index = pending.indexOfFirst { it.sourceId == entry.sourceId }
            if (index >= 0) {
                applyImageWidgetPayload(activity, widgetId, pending[index])
                pending.removeAt(index)
                savePendingImageWidgets(activity, pending)
            } else {
                copyImageWidgetData(activity, entry.sourceId, widgetId)
            }
            if (entry.sourceId > 0 && entry.sourceId != widgetId) {
                clearImageWidget(activity, entry.sourceId)
            }
        }
        runCatching {
            activity.sendBroadcast(Intent(AppWidgetManager.ACTION_APPWIDGET_UPDATE).apply {
                component = info.provider
                putExtra(AppWidgetManager.EXTRA_APPWIDGET_IDS, intArrayOf(widgetId))
            })
        }
        info.configure?.let { configure ->
            runCatching {
                activity.startActivity(Intent(AppWidgetManager.ACTION_APPWIDGET_CONFIGURE).apply {
                    component = configure
                    putExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, widgetId)
                })
            }
        }
    }

    fun floatBallSize(context: Context) =
        store(context).getInt(KEY_FLOAT_BALL_SIZE, 52).coerceIn(20, 80)

    fun setFloatBallSize(context: Context, size: Int) {
        store(context).edit().putInt(KEY_FLOAT_BALL_SIZE, size.coerceIn(20, 80)).apply()
    }

    fun position(context: Context): Pair<Float, Float>? {
        val prefs = store(context)
        if (!prefs.contains(KEY_FLOAT_BALL_X) || !prefs.contains(KEY_FLOAT_BALL_Y)) return null
        return Pair(prefs.getFloat(KEY_FLOAT_BALL_X, 1f), prefs.getFloat(KEY_FLOAT_BALL_Y, 0.5f))
    }

    fun setPosition(context: Context, x: Float, y: Float) {
        store(context).edit()
            .putFloat(KEY_FLOAT_BALL_X, x.coerceIn(0f, 1f))
            .putFloat(KEY_FLOAT_BALL_Y, y.coerceIn(0f, 1f))
            .apply()
    }

    fun snapToEdge(context: Context) =
        store(context).getBoolean(KEY_FLOAT_BALL_SNAP, true)

    fun setSnapToEdge(context: Context, enabled: Boolean) {
        store(context).edit().putBoolean(KEY_FLOAT_BALL_SNAP, enabled).apply()
    }

    fun action(context: Context, gesture: Gesture, default: String): String =
        store(context).getString(gesture.preferenceKey, default) ?: default

    fun setAction(context: Context, gesture: Gesture, action: String) {
        store(context).edit().putString(gesture.preferenceKey, action).apply()
    }

    /** Custom "chạm N lần" gestures; one pref entry per tap count. */
    data class TapGesture(val count: Int, val action: String)

    fun tapGestures(context: Context): List<TapGesture> =
        store(context).all.mapNotNull { (key, value) ->
            if (!key.startsWith(KEY_TAP_GESTURE_PREFIX)) return@mapNotNull null
            val count = key.removePrefix(KEY_TAP_GESTURE_PREFIX).toIntOrNull()
            val action = value as? String
            if (count == null || action.isNullOrEmpty()) null else TapGesture(count, action)
        }.sortedBy { it.count }

    fun setTapGesture(context: Context, count: Int, action: String) {
        store(context).edit().putString(KEY_TAP_GESTURE_PREFIX + count, action).apply()
    }

    fun removeTapGesture(context: Context, count: Int) {
        store(context).edit().remove(KEY_TAP_GESTURE_PREFIX + count).apply()
    }

    private fun migratePanelEdgePadding(context: Context) {
        val prefs = store(context)
        if (prefs.getBoolean(KEY_PANEL_EDGE_PADDING_MIGRATED, false)) return

        val editor = prefs.edit()
        listOf(KEY_PORTRAIT_PANELS, KEY_LANDSCAPE_PANELS).forEach { key ->
            val serialized = prefs.getString(key, null) ?: return@forEach
            try {
                val pages = JSONArray(serialized)
                var changed = false
                for (index in 0 until pages.length()) {
                    val page = pages.optJSONObject(index) ?: continue
                    if (page.optInt("areaPaddingDp", 10) == 10) {
                        page.put("areaPaddingDp", 0)
                        changed = true
                    }
                }
                if (changed) editor.putString(key, pages.toString())
            } catch (error: JSONException) {
                Log.e(TAG, "Unable to migrate panel edge padding for $key", error)
            }
        }
        editor.putBoolean(KEY_PANEL_EDGE_PADDING_MIGRATED, true).apply()
    }

    /**
     * Before per-panel backgrounds every panel shared the popup surface colour.
     * Seeding each saved page with that current look keeps existing panels
     * unchanged; from then on each page owns its background.
     */
    private fun migratePanelBackgrounds(context: Context) {
        val prefs = store(context)
        if (prefs.getBoolean(KEY_PANEL_BACKGROUNDS_MIGRATED, false)) return
        val color = popupPanelColor(context)
        val opacity = popupPanelOpacity(context)
        val editor = prefs.edit()
        listOf(KEY_PORTRAIT_PANELS, KEY_LANDSCAPE_PANELS).forEach { key ->
            val serialized = prefs.getString(key, null) ?: return@forEach
            try {
                val pages = JSONArray(serialized)
                for (index in 0 until pages.length()) {
                    val page = pages.optJSONObject(index) ?: continue
                    page.put("backgroundColor", color)
                    page.put("backgroundOpacity", opacity)
                }
                editor.putString(key, pages.toString())
            } catch (error: JSONException) {
                Log.e(TAG, "Unable to migrate panel backgrounds for $key", error)
            }
        }
        editor.putBoolean(KEY_PANEL_BACKGROUNDS_MIGRATED, true).apply()
    }

    fun maxGridColumns(landscape: Boolean): Int = if (landscape) 20 else 10

    fun maxGridRows(landscape: Boolean): Int = if (landscape) 10 else 20

    fun panelPages(context: Context, landscape: Boolean = false): List<WidgetPanelPage> {
        migratePanelEdgePadding(context)
        migratePanelBackgrounds(context)
        val key = if (landscape) KEY_LANDSCAPE_PANELS else KEY_PORTRAIT_PANELS
        val serialized = store(context).getString(key, null) ?: return defaultPanel(context, landscape)
        return try {
            val array = JSONArray(serialized)
            val pages = buildList {
                for (index in 0 until array.length()) {
                    val jsonPage = array.getJSONObject(index)
                    val itemsJson = jsonPage.optJSONArray("items") ?: JSONArray()
                    val items = buildList {
                        for (itemIndex in 0 until itemsJson.length()) {
                            val jsonItem = itemsJson.getJSONObject(itemIndex)
                            add(
                                PanelItem(
                                    jsonItem.optString("type"),
                                    jsonItem.optString("value"),
                                    jsonItem.optString("label"),
                                    jsonItem.optInt("position", itemIndex).coerceAtLeast(-1),
                                    jsonItem.optDouble("spanX", 1.0).toFloat().coerceIn(1f, 20f),
                                    jsonItem.optDouble("spanY", 1.0).toFloat().coerceIn(1f, 10f),
                                    jsonItem.optString(
                                        "id",
                                        "${jsonItem.optString("type")}:${jsonItem.optString("value")}:$itemIndex"
                                    ),
                                    jsonItem.optDouble("offsetX", 0.0).toFloat()
                                        .coerceIn(0f, 0.95f),
                                    jsonItem.optDouble("offsetY", 0.0).toFloat()
                                        .coerceIn(0f, 0.95f)
                                )
                            )
                        }
                    }
                    val cellSize = jsonPage.optInt(
                        "cellWidthDp",
                        jsonPage.optInt("rowHeightDp", 30)
                    ).coerceIn(20, 120)
                    add(
                        WidgetPanelPage(
                            jsonPage.optString("id", UUID.randomUUID().toString()),
                            jsonPage.optString("name", context.getString(R.string.default_panel_name)),
                            items,
                            jsonPage.optInt("columns", 10)
                                .coerceIn(1, maxGridColumns(landscape)),
                            jsonPage.optInt("rows", 10)
                                .coerceIn(1, maxGridRows(landscape)),
                            cellSize,
                            cellSize,
                            jsonPage.optInt("areaColumns", jsonPage.optInt("columns", 10))
                                .coerceIn(1, 30),
                            jsonPage.optInt("areaRows", jsonPage.optInt("rows", 10))
                                .coerceIn(1, 30),
                            jsonPage.optInt("areaPaddingDp", 0).coerceIn(0, 100),
                            jsonPage.optInt("backgroundOpacity", 78).coerceIn(0, 100),
                            jsonPage.optInt("backgroundColor", 0xFF152438.toInt()),
                            jsonPage.optString("kind", PanelKind.WIDGET),
                            // Panels saved before the split inherit the rim and
                            // blur the widget popup currently uses.
                            jsonPage.optInt("cornerDp", popupPanelCorner(context))
                                .coerceIn(0, 48),
                            jsonPage.optBoolean(
                                "borderEnabled",
                                widgetPanelBorderEnabled(context)
                            ),
                            jsonPage.optInt("borderAlpha", widgetPanelBorderAlpha(context))
                                .coerceIn(0, 255),
                            jsonPage.optDouble(
                                "borderWidthDp",
                                widgetPanelBorderWidth(context).toDouble()
                            ).toFloat().coerceIn(0.5f, 3f),
                            jsonPage.optBoolean("blurEnabled", widgetPanelBlurEnabled(context)),
                            jsonPage.optInt("blurRadius", widgetPanelBlurRadius(context))
                                .coerceIn(0, 80),
                            jsonPage.optString("blurScope", widgetPanelBlurScope(context))
                        )
                    )
                }
            }
            pages.ifEmpty { defaultPanel(context, landscape) }
        } catch (error: JSONException) {
            Log.e(TAG, "Saved widget panel data is invalid", error)
            defaultPanel(context, landscape)
        }
    }

    fun savePanelPages(
        context: Context,
        landscape: Boolean,
        pages: List<WidgetPanelPage>,
        selectedId: String? = null
    ) {
        val safePages = pages.ifEmpty { defaultPanel(context, landscape) }
        val json = JSONArray()
        safePages.forEach { page ->
            val items = JSONArray()
            page.items.forEach { item ->
                items.put(
                    JSONObject()
                        .put("type", item.type)
                        .put("value", item.value)
                        .put("label", item.label)
                        .put("position", item.position)
                        .put("spanX", item.spanX.coerceIn(1f, 20f).toDouble())
                        .put("spanY", item.spanY.coerceIn(1f, 10f).toDouble())
                        .put("offsetX", item.offsetX.coerceIn(0f, 0.95f).toDouble())
                        .put("offsetY", item.offsetY.coerceIn(0f, 0.95f).toDouble())
                        .put("id", item.id)
                )
            }
            json.put(
                JSONObject()
                    .put("id", page.id)
                    .put("name", page.name)
                    .put("columns", page.columns.coerceIn(1, maxGridColumns(landscape)))
                    .put("rows", page.rows.coerceIn(1, maxGridRows(landscape)))
                    .put("cellWidthDp", page.cellWidthDp.coerceIn(20, 120))
                    .put("rowHeightDp", page.cellWidthDp.coerceIn(20, 120))
                    .put("areaColumns", page.areaColumns.coerceIn(1, 30))
                    .put("areaRows", page.areaRows.coerceIn(1, 30))
                    .put("areaPaddingDp", page.areaPaddingDp.coerceIn(0, 100))
                    .put("backgroundOpacity", page.backgroundOpacity.coerceIn(0, 100))
                    .put("backgroundColor", page.backgroundColor)
                    .put("kind", if (page.kind == PanelKind.APP) PanelKind.APP else PanelKind.WIDGET)
                    .put("cornerDp", page.cornerDp.coerceIn(0, 48))
                    .put("borderEnabled", page.borderEnabled)
                    .put("borderAlpha", page.borderAlpha.coerceIn(0, 255))
                    .put("borderWidthDp", page.borderWidthDp.coerceIn(0.5f, 3f).toDouble())
                    .put("blurEnabled", page.blurEnabled)
                    .put("blurRadius", page.blurRadius.coerceIn(0, 80))
                    .put(
                        "blurScope",
                        if (page.blurScope == AppPrefs.BLUR_SCOPE_SCREEN) {
                            AppPrefs.BLUR_SCOPE_SCREEN
                        } else {
                            AppPrefs.BLUR_SCOPE_PANEL
                        }
                    )
                    .put("items", items)
            )
        }
        val currentKey = if (landscape) KEY_CURRENT_LANDSCAPE_PANEL else KEY_CURRENT_PORTRAIT_PANEL
        val prefs = store(context)
        val currentId = selectedId
            ?: prefs.getString(currentKey, null)?.takeIf { id -> safePages.any { it.id == id } }
            ?: safePages.first().id
        prefs.edit()
            .putString(if (landscape) KEY_LANDSCAPE_PANELS else KEY_PORTRAIT_PANELS, json.toString())
            .putString(currentKey, currentId)
            .apply()
    }

    fun currentPanelId(context: Context, landscape: Boolean = false): String {
        val key = if (landscape) KEY_CURRENT_LANDSCAPE_PANEL else KEY_CURRENT_PORTRAIT_PANEL
        val pages = panelPages(context, landscape)
        return store(context).getString(key, null)?.takeIf { id -> pages.any { it.id == id } }
            ?: pages.first().id
    }

    fun setCurrentPanel(context: Context, landscape: Boolean, id: String) {
        if (panelPages(context, landscape).any { it.id == id }) {
            val key = if (landscape) KEY_CURRENT_LANDSCAPE_PANEL else KEY_CURRENT_PORTRAIT_PANEL
            store(context).edit().putString(key, id).apply()
        }
    }

    fun addPanel(
        context: Context,
        landscape: Boolean,
        name: String,
        kind: String = PanelKind.WIDGET
    ): WidgetPanelPage {
        val pages = panelPages(context, landscape)
        // Every new panel starts with its own background: walk the palette so a
        // fresh panel never looks identical to the one created before it.
        val background = panelPalette[pages.size % panelPalette.size]
        val opacity = popupPanelOpacity(context)
        // A new panel starts with the look currently used by the widget popup,
        // then keeps its own copy for later edits.
        val corner = popupPanelCorner(context)
        val borderOn = widgetPanelBorderEnabled(context)
        val borderAlpha = widgetPanelBorderAlpha(context)
        val borderWidth = widgetPanelBorderWidth(context)
        val blurOn = widgetPanelBlurEnabled(context)
        val blurRadius = widgetPanelBlurRadius(context)
        val blurScope = widgetPanelBlurScope(context)
        val page = if (kind == PanelKind.APP) {
            WidgetPanelPage(
                id = UUID.randomUUID().toString(),
                name = name,
                kind = PanelKind.APP,
                columns = 5,
                rows = 5,
                cellWidthDp = 70,
                rowHeightDp = 70,
                areaColumns = 5,
                areaRows = 5,
                areaPaddingDp = 0,
                backgroundOpacity = opacity,
                backgroundColor = background,
                cornerDp = corner,
                borderEnabled = borderOn,
                borderAlpha = borderAlpha,
                borderWidthDp = borderWidth,
                blurEnabled = blurOn,
                blurRadius = blurRadius,
                // App panels blur only inside themselves; only the widget
                // panel defaults to blurring the full screen behind it.
                blurScope = AppPrefs.BLUR_SCOPE_PANEL
            )
        } else {
            WidgetPanelPage(
                id = UUID.randomUUID().toString(),
                name = name,
                kind = PanelKind.WIDGET,
                backgroundOpacity = opacity,
                backgroundColor = background,
                cornerDp = corner,
                borderEnabled = borderOn,
                borderAlpha = borderAlpha,
                borderWidthDp = borderWidth,
                blurEnabled = blurOn,
                blurRadius = blurRadius,
                blurScope = blurScope
            )
        }
        savePanelPages(context, landscape, pages + page, page.id)
        return page
    }

    fun updatePanel(context: Context, landscape: Boolean, page: WidgetPanelPage) {
        val pages = panelPages(context, landscape).map { if (it.id == page.id) page else it }
        savePanelPages(context, landscape, pages)
    }

    fun removePanel(context: Context, landscape: Boolean, id: String) {
        val pages = panelPages(context, landscape).filterNot { it.id == id }
        savePanelPages(context, landscape, pages)
    }

    /** Copies a panel (layout, style and items) right after the source page. */
    fun duplicatePanel(
        context: Context,
        landscape: Boolean,
        id: String,
        name: String
    ): WidgetPanelPage? {
        val pages = panelPages(context, landscape).toMutableList()
        val index = pages.indexOfFirst { it.id == id }
        if (index < 0) return null
        val source = pages[index]
        // A bound widget id can only live in one panel, so the copy keeps
        // apps, shortcuts and actions but starts without the widgets.
        val copy = source.copy(
            id = UUID.randomUUID().toString(),
            name = name,
            items = source.items.filter { it.type != PanelItemType.WIDGET }
        )
        pages.add(index + 1, copy)
        savePanelPages(context, landscape, pages)
        return copy
    }

    fun movePanel(context: Context, landscape: Boolean, fromIndex: Int, toIndex: Int) {
        val pages = panelPages(context, landscape).toMutableList()
        if (fromIndex !in pages.indices || toIndex !in pages.indices || fromIndex == toIndex) return
        val page = pages.removeAt(fromIndex)
        pages.add(toIndex, page)
        savePanelPages(context, landscape, pages)
    }

    fun addPanelItem(
        context: Context,
        landscape: Boolean,
        panelId: String,
        item: PanelItem,
        allowOverlap: Boolean = false
    ) {
        val pages = panelPages(context, landscape)
        val targetId = pages.firstOrNull { it.id == panelId }?.id ?: pages.first().id
        val target = pages.first { it.id == targetId }
        val columns = target.columns.coerceIn(1, maxGridColumns(landscape))
        val maxRows = maxGridRows(landscape)
        val occupied = target.items.flatMap { existing ->
            val start = existing.position.coerceAtLeast(0)
            val row = start / columns
            val column = start % columns
            val nameRow = labelRows(context, existing.type)
            (0 until (existing.occupiedRows + nameRow).coerceAtMost(maxRows)).flatMap { dy ->
                (0 until existing.occupiedColumns.coerceAtMost(columns - column)).map { dx ->
                    (row + dy) * columns + column + dx
                }
            }
        }.toSet()
        val startPosition = item.position.coerceAtLeast(0)
        val newNameRow = labelRows(context, item.type)
        fun fits(position: Int): Boolean {
            val column = position % columns
            val spanColumns = item.occupiedColumns.coerceAtMost(columns - column)
            val row = position / columns
            return (0 until (item.occupiedRows + newNameRow).coerceAtMost(maxRows)).all { dy ->
                (0 until spanColumns).all { dx -> (row + dy) * columns + column + dx !in occupied }
            }
        }
        val position = if (allowOverlap) {
            startPosition
        } else {
            generateSequence(startPosition) { it + 1 }
                .take(columns * target.rows.coerceIn(1, maxRows) * 10)
                .firstOrNull(::fits) ?: startPosition
        }
        val column = position % columns
        val spanX = item.spanX.coerceIn(1f, (columns - column).toFloat())
        savePanelPages(
            context,
            landscape,
            pages.map { page ->
                if (page.id == targetId) {
                    page.copy(items = page.items + item.copy(
                        position = position,
                        spanX = spanX,
                        spanY = item.spanY.coerceIn(1f, maxRows.toFloat())
                    ))
                } else page
            },
            targetId
        )
    }

    fun removePanelItem(context: Context, landscape: Boolean, panelId: String, itemId: String) {
        val pages = panelPages(context, landscape).map { page ->
            if (page.id == panelId) page.copy(items = page.items.filterNot { it.id == itemId }) else page
        }
        savePanelPages(context, landscape, pages)
    }

    fun widgetIds(context: Context, landscape: Boolean = false): Set<String> =
        panelPages(context, landscape).flatMap { page ->
            page.items.filter { it.type == PanelItemType.WIDGET }.map { it.value }
        }.toSet()

    fun removeWidget(context: Context, appWidgetId: Int) {
        listOf(false, true).forEach { landscape ->
            val pages = panelPages(context, landscape).map { page ->
                page.copy(items = page.items.filterNot {
                    it.type == PanelItemType.WIDGET && it.value == appWidgetId.toString()
                })
            }
            savePanelPages(context, landscape, pages)
        }
    }

    fun landscapeWidgetLayoutEnabled(context: Context) =
        store(context).getBoolean(KEY_LANDSCAPE_LAYOUT_ENABLED, false)

    fun setLandscapeWidgetLayoutEnabled(context: Context, enabled: Boolean) {
        store(context).edit().putBoolean(KEY_LANDSCAPE_LAYOUT_ENABLED, enabled).apply()
    }

    fun widgetPopupEnabled(context: Context) =
        store(context).getBoolean(KEY_WIDGET_POPUP_ENABLED, true)

    fun setWidgetPopupEnabled(context: Context, enabled: Boolean) {
        store(context).edit().putBoolean(KEY_WIDGET_POPUP_ENABLED, enabled).apply()
    }

    // Blur is on by default: the shared panels (expansion, sliders) blur
    // inside themselves, the widget popup blurs the full screen behind it.
    fun popupBlurEnabled(context: Context) =
        store(context).getBoolean(KEY_POPUP_BLUR, true)

    fun setPopupBlurEnabled(context: Context, enabled: Boolean) {
        store(context).edit().putBoolean(KEY_POPUP_BLUR, enabled).apply()
    }

    fun popupBlurRadius(context: Context) =
        store(context).getInt(KEY_POPUP_BLUR_RADIUS, 24).coerceIn(0, 80)

    fun setPopupBlurRadius(context: Context, radius: Int) {
        store(context).edit().putInt(KEY_POPUP_BLUR_RADIUS, radius.coerceIn(0, 80)).apply()
    }

    fun popupBlurScope(context: Context) =
        store(context).getString(KEY_POPUP_BLUR_SCOPE, BLUR_SCOPE_PANEL) ?: BLUR_SCOPE_PANEL

    fun setPopupBlurScope(context: Context, scope: String) {
        require(scope == BLUR_SCOPE_SCREEN || scope == BLUR_SCOPE_PANEL)
        store(context).edit().putString(KEY_POPUP_BLUR_SCOPE, scope).apply()
    }

    fun popupBlurMode(context: Context) =
        store(context).getString(KEY_POPUP_BLUR_MODE, BLUR_MODE_AUTO) ?: BLUR_MODE_AUTO

    fun setPopupBlurMode(context: Context, mode: String) {
        require(
            mode == BLUR_MODE_AUTO ||
                mode == BLUR_MODE_ACCESSIBILITY ||
                mode == BLUR_MODE_DEVELOPER ||
                mode == BLUR_MODE_SHIZUKU
        )
        store(context).edit().putString(KEY_POPUP_BLUR_MODE, mode).apply()
    }

    /** Widget popup has its own blur so it can be tuned independently of the shared panels. */
    fun widgetPanelBlurEnabled(context: Context) =
        store(context).getBoolean(KEY_WIDGET_PANEL_BLUR, true)

    fun setWidgetPanelBlurEnabled(context: Context, enabled: Boolean) {
        store(context).edit().putBoolean(KEY_WIDGET_PANEL_BLUR, enabled).apply()
    }

    fun widgetPanelBlurRadius(context: Context) =
        store(context).getInt(KEY_WIDGET_PANEL_BLUR_RADIUS, 24).coerceIn(0, 80)

    fun setWidgetPanelBlurRadius(context: Context, radius: Int) {
        store(context).edit().putInt(KEY_WIDGET_PANEL_BLUR_RADIUS, radius.coerceIn(0, 80)).apply()
    }

    fun widgetPanelBlurScope(context: Context) =
        store(context).getString(KEY_WIDGET_PANEL_BLUR_SCOPE, BLUR_SCOPE_SCREEN) ?: BLUR_SCOPE_SCREEN

    fun setWidgetPanelBlurScope(context: Context, scope: String) {
        require(scope == BLUR_SCOPE_SCREEN || scope == BLUR_SCOPE_PANEL)
        store(context).edit().putString(KEY_WIDGET_PANEL_BLUR_SCOPE, scope).apply()
    }

    // Quick settings tile: tap runs the first action, long-press (via the
    // QS tile preferences activity) runs the second one.
    fun quickTilePrimaryAction(context: Context) =
        store(context).getString(KEY_QUICK_TILE_PRIMARY, ActionDispatcher.WIDGET_POPUP)
            ?: ActionDispatcher.WIDGET_POPUP

    fun setQuickTilePrimaryAction(context: Context, action: String) {
        store(context).edit().putString(KEY_QUICK_TILE_PRIMARY, action).apply()
    }

    fun quickTileSecondaryAction(context: Context) =
        store(context).getString(KEY_QUICK_TILE_SECONDARY, ActionDispatcher.FLASHLIGHT)
            ?: ActionDispatcher.FLASHLIGHT

    fun setQuickTileSecondaryAction(context: Context, action: String) {
        store(context).edit().putString(KEY_QUICK_TILE_SECONDARY, action).apply()
    }

    fun themeKey(context: Context) =
        store(context).getString(KEY_THEME, AppThemes.DEFAULT_KEY) ?: AppThemes.DEFAULT_KEY

    fun setThemeKey(context: Context, key: String) {
        store(context).edit().putString(KEY_THEME, key).apply()
    }

    /** 0 means "follow the selected background palette". */
    fun themeAccent(context: Context): Int =
        store(context).getInt(KEY_THEME_ACCENT, 0)

    fun setThemeAccent(context: Context, color: Int) {
        store(context).edit().putInt(KEY_THEME_ACCENT, color).apply()
    }

    /** 0 means "no custom background picked yet". */
    fun themeBackgroundColor(context: Context): Int =
        store(context).getInt(KEY_THEME_BG, 0)

    fun setThemeBackgroundColor(context: Context, color: Int) {
        store(context).edit().putInt(KEY_THEME_BG, color).apply()
    }

    fun themeTextColor(context: Context): Int = store(context).getInt(KEY_THEME_TEXT, 0)
    fun setThemeTextColor(context: Context, color: Int) {
        store(context).edit().putInt(KEY_THEME_TEXT, color).apply()
    }

    fun themeIconColor(context: Context): Int = store(context).getInt(KEY_THEME_ICON, 0)
    fun setThemeIconColor(context: Context, color: Int) {
        store(context).edit().putInt(KEY_THEME_ICON, color).apply()
    }

    fun themeSliderColor(context: Context): Int = store(context).getInt(KEY_THEME_SLIDER, 0)
    fun setThemeSliderColor(context: Context, color: Int) {
        store(context).edit().putInt(KEY_THEME_SLIDER, color).apply()
    }

    /** Opacity of the slider fills in percent; 100 keeps the solid bar. */
    fun themeSliderOpacity(context: Context): Int =
        store(context).getInt(KEY_THEME_SLIDER_ALPHA, 100).coerceIn(20, 100)

    fun setThemeSliderOpacity(context: Context, value: Int) {
        store(context).edit().putInt(KEY_THEME_SLIDER_ALPHA, value.coerceIn(20, 100)).apply()
    }

    /** Drops the free-picked accent and the three detail colours. */
    fun resetThemeColors(context: Context) {
        store(context).edit()
            .remove(KEY_THEME_ACCENT)
            .remove(KEY_THEME_BG)
            .remove(KEY_THEME_TEXT)
            .remove(KEY_THEME_ICON)
            .remove(KEY_THEME_SLIDER)
            .remove(KEY_THEME_SLIDER_ALPHA)
            .apply()
    }

    fun sharedPanelColor(context: Context) = store(context).getInt(KEY_SHARED_PANEL_COLOR, android.graphics.Color.rgb(24, 41, 61))
    fun setSharedPanelColor(context: Context, color: Int) { store(context).edit().putInt(KEY_SHARED_PANEL_COLOR, color).apply() }
    fun sharedPanelOpacity(context: Context) = store(context).getInt(KEY_SHARED_PANEL_OPACITY, 82).coerceIn(0, 100)
    fun setSharedPanelOpacity(context: Context, value: Int) { store(context).edit().putInt(KEY_SHARED_PANEL_OPACITY, value.coerceIn(0, 100)).apply() }
    fun sharedPanelCorner(context: Context) = store(context).getInt(KEY_SHARED_PANEL_CORNER, 26).coerceIn(0, 48)
    fun setSharedPanelCorner(context: Context, value: Int) { store(context).edit().putInt(KEY_SHARED_PANEL_CORNER, value.coerceIn(0, 48)).apply() }

    // Widget popup keeps its own surface so it can differ from the shared panels;
    // until customized it inherits the shared values.
    fun popupPanelColor(context: Context) =
        store(context).getInt(KEY_POPUP_PANEL_COLOR, sharedPanelColor(context))
    fun setPopupPanelColor(context: Context, color: Int) {
        store(context).edit().putInt(KEY_POPUP_PANEL_COLOR, color).apply()
    }
    fun popupPanelOpacity(context: Context) =
        store(context).getInt(KEY_POPUP_PANEL_OPACITY, sharedPanelOpacity(context)).coerceIn(0, 100)
    fun setPopupPanelOpacity(context: Context, value: Int) {
        store(context).edit().putInt(KEY_POPUP_PANEL_OPACITY, value.coerceIn(0, 100)).apply()
    }
    fun popupPanelCorner(context: Context) =
        store(context).getInt(KEY_POPUP_PANEL_CORNER, sharedPanelCorner(context)).coerceIn(0, 48)
    fun setPopupPanelCorner(context: Context, value: Int) {
        store(context).edit().putInt(KEY_POPUP_PANEL_CORNER, value.coerceIn(0, 48)).apply()
    }

    // One shared switch for the light 1dp rim drawn around every overlay panel.
    // Fresh installs start without the white rim; it stays one tap away.
    fun panelBorderEnabled(context: Context) = store(context).getBoolean(KEY_PANEL_BORDER, false)
    fun setPanelBorderEnabled(context: Context, enabled: Boolean) {
        store(context).edit().putBoolean(KEY_PANEL_BORDER, enabled).apply()
    }
    // Rim alpha (0 = invisible, 255 = solid white) and thickness in dp.
    fun panelBorderAlpha(context: Context) =
        store(context).getInt(KEY_PANEL_BORDER_ALPHA, 65).coerceIn(0, 255)
    fun setPanelBorderAlpha(context: Context, value: Int) {
        store(context).edit().putInt(KEY_PANEL_BORDER_ALPHA, value.coerceIn(0, 255)).apply()
    }
    fun panelBorderWidth(context: Context) =
        store(context).getFloat(KEY_PANEL_BORDER_WIDTH, 1f).coerceIn(0.5f, 3f)
    fun setPanelBorderWidth(context: Context, value: Float) {
        store(context).edit().putFloat(KEY_PANEL_BORDER_WIDTH, value.coerceIn(0.5f, 3f)).apply()
    }

    // The widget popup has its own rim settings; toggling it never touches the
    // expansion/brightness panels.
    fun widgetPanelBorderEnabled(context: Context) =
        store(context).getBoolean(KEY_WIDGET_BORDER, false)
    fun setWidgetPanelBorderEnabled(context: Context, enabled: Boolean) {
        store(context).edit().putBoolean(KEY_WIDGET_BORDER, enabled).apply()
    }
    fun widgetPanelBorderAlpha(context: Context) =
        store(context).getInt(KEY_WIDGET_BORDER_ALPHA, 65).coerceIn(0, 255)
    fun setWidgetPanelBorderAlpha(context: Context, value: Int) {
        store(context).edit().putInt(KEY_WIDGET_BORDER_ALPHA, value.coerceIn(0, 255)).apply()
    }
    fun widgetPanelBorderWidth(context: Context) =
        store(context).getFloat(KEY_WIDGET_BORDER_WIDTH, 1f).coerceIn(0.5f, 3f)
    fun setWidgetPanelBorderWidth(context: Context, value: Float) {
        store(context).edit().putFloat(KEY_WIDGET_BORDER_WIDTH, value.coerceIn(0.5f, 3f)).apply()
    }

    fun tabTransition(context: Context): String {
        val value = store(context).getString(KEY_TAB_TRANSITION, "slide") ?: "slide"
        return if (value in setOf("none", "fade", "slide", "flip")) value else "slide"
    }
    fun setTabTransition(context: Context, value: String) {
        require(value in setOf("none", "fade", "slide", "flip"))
        store(context).edit().putString(KEY_TAB_TRANSITION, value).apply()
    }

    fun showPanelLabels(context: Context) =
        store(context).getBoolean(KEY_PANEL_LABELS, false)

    fun setShowPanelLabels(context: Context, enabled: Boolean) {
        store(context).edit().putBoolean(KEY_PANEL_LABELS, enabled).apply()
    }

    /** One grid row under the icon holds the name; widgets keep their own content. */
    fun labelRows(context: Context, type: String): Int =
        if (showPanelLabels(context) && type != PanelItemType.WIDGET) 1 else 0

    /** Step of the move dialog's arrows, in cells (0.5 = half a cell). */
    fun panelMoveStep(context: Context): Float =
        store(context).getFloat(KEY_PANEL_MOVE_STEP, 1f).coerceIn(0.1f, 5f)

    fun setPanelMoveStep(context: Context, step: Float) {
        store(context).edit().putFloat(KEY_PANEL_MOVE_STEP, step.coerceIn(0.1f, 5f)).apply()
    }

    /**
     * Moves one panel item by a fractional number of cells, keeping the
     * fractional part as an offset so half-cell positions survive a reload.
     */
    fun movePanelItem(
        context: Context,
        landscape: Boolean,
        panelId: String,
        itemId: String,
        dx: Float,
        dy: Float
    ): PanelMoveResult {
        val pages = panelPages(context, landscape)
        val page = pages.firstOrNull { it.id == panelId } ?: return PanelMoveResult.UNCHANGED
        val current = page.items.firstOrNull { it.id == itemId } ?: return PanelMoveResult.UNCHANGED
        val columns = page.columns.coerceIn(1, maxGridColumns(landscape))
        val maxRows = maxOf(page.rows, maxGridRows(landscape))
        val baseColumn = current.position.coerceAtLeast(0) % columns
        val baseRow = current.position.coerceAtLeast(0) / columns
        val labelRow = labelRows(context, current.type)
        fun snap(value: Float) = (value * 100f).roundToInt() / 100f
        val startX = baseColumn + current.offsetX
        val startY = baseRow + current.offsetY
        var originX = snap(startX + dx)
            .coerceIn(0f, (columns - current.spanX).coerceAtLeast(0f))
        var originY = snap(startY + dy)
            .coerceIn(0f, (maxRows - current.spanY - labelRow).coerceAtLeast(0f))
        if (originX == snap(startX) && originY == snap(startY)) {
            return PanelMoveResult.UNCHANGED
        }
        val targetColumn = floor(originX).toInt().coerceIn(0, columns - 1)
        val targetRow = floor(originY).toInt().coerceAtLeast(0)
        originX = targetColumn + snap(originX - targetColumn)
        originY = targetRow + snap(originY - targetRow)
        fun upper(value: Float) = ceil((value - 0.001f)).toInt()
        if (!panelFreeMode(context)) {
            val left = floor(originX).toInt()
            val right = upper(originX + current.spanX)
            val top = targetRow
            val bottom = upper(originY + current.spanY) + labelRow
            val collides = page.items.any { other ->
                if (other.id == current.id) return@any false
                val otherOriginX = other.position.coerceAtLeast(0) % columns + other.offsetX
                val otherOriginY = other.position.coerceAtLeast(0) / columns + other.offsetY
                val otherRight = upper(otherOriginX + other.spanX)
                val otherBottom = upper(otherOriginY + other.spanY) +
                    labelRows(context, other.type)
                left < otherRight &&
                    right > floor(otherOriginX).toInt() &&
                    top < otherBottom &&
                    bottom > floor(otherOriginY).toInt()
            }
            if (collides) return PanelMoveResult.BLOCKED
        }
        val updated = page.copy(items = page.items.map {
            if (it.id == current.id) {
                it.copy(
                    position = targetRow * columns + targetColumn,
                    offsetX = snap(originX - targetColumn),
                    offsetY = snap(originY - targetRow)
                )
            } else {
                it
            }
        })
        updatePanel(context, landscape, updated)
        return PanelMoveResult.MOVED
    }

    fun closePanelAfterTap(context: Context) =
        store(context).getBoolean(KEY_CLOSE_PANEL_AFTER_TAP, true)

    fun setClosePanelAfterTap(context: Context, enabled: Boolean) {
        store(context).edit().putBoolean(KEY_CLOSE_PANEL_AFTER_TAP, enabled).apply()
    }

    /** Expansion panel: close after a shortcut? A few feature actions always close. */
    fun expansionAutoCloseShortcut(context: Context) =
        store(context).getBoolean(KEY_EXPANSION_AUTO_CLOSE, true)

    fun setExpansionAutoCloseShortcut(context: Context, enabled: Boolean) {
        store(context).edit().putBoolean(KEY_EXPANSION_AUTO_CLOSE, enabled).apply()
    }

    /** Free mode lets panel items overlap each other; manual resize/move stays unchanged. */
    fun panelFreeMode(context: Context) =
        store(context).getBoolean(KEY_PANEL_FREE_MODE, false)

    fun setPanelFreeMode(context: Context, enabled: Boolean) {
        store(context).edit().putBoolean(KEY_PANEL_FREE_MODE, enabled).apply()
    }

    /**
     * Panel-only freeform: apps on the widget and expansion panels. Turning it
     * on takes effect on the next panel launch, no restart needed.
     */
    fun freeformApps(context: Context) =
        store(context).getBoolean(KEY_FREEFORM_APPS, false)

    fun setFreeformApps(context: Context, enabled: Boolean) {
        store(context).edit().putBoolean(KEY_FREEFORM_APPS, enabled).apply()
    }

    /**
     * Action-only freeform for apps opened by floating-ball gestures or the
     * assistant replacement. Deliberately independent from [freeformApps].
     */
    fun freeformActionApps(context: Context) =
        store(context).getBoolean(KEY_FREEFORM_ACTION_APPS, false)

    fun setFreeformActionApps(context: Context, enabled: Boolean) {
        store(context).edit().putBoolean(KEY_FREEFORM_ACTION_APPS, enabled).apply()
    }

    /** Action-only freeform for shortcuts opened from gestures/assistant. */
    fun freeformShortcuts(context: Context) =
        store(context).getBoolean(KEY_FREEFORM_SHORTCUTS, false)

    fun setFreeformShortcuts(context: Context, enabled: Boolean) {
        store(context).edit().putBoolean(KEY_FREEFORM_SHORTCUTS, enabled).apply()
    }

    /** One orientation's freeform geometry; every value is a percent of the screen. */
    data class FreeformLayout(
        val width: Int,
        val height: Int,
        val left: Int,
        val top: Int
    )

    /** 0 = always fullscreen … 3 = freeform, long-press fullscreen (see FloatingApps.Policy). */
    fun freeformPolicy(context: Context) =
        store(context).getInt(KEY_FREEFORM_POLICY, 1)

    fun setFreeformPolicy(context: Context, id: Int) {
        store(context).edit().putInt(KEY_FREEFORM_POLICY, id).apply()
    }

    /** Chosen OEM windowing mode; -1 auto-detects from the manufacturer. */
    fun freeformMode(context: Context) =
        store(context).getInt(KEY_FREEFORM_MODE, -1)

    fun setFreeformMode(context: Context, id: Int) {
        store(context).edit().putInt(KEY_FREEFORM_MODE, id).apply()
    }

    fun freeformFollowTrigger(context: Context) =
        store(context).getBoolean(KEY_FREEFORM_FOLLOW, false)

    fun setFreeformFollowTrigger(context: Context, enabled: Boolean) {
        store(context).edit().putBoolean(KEY_FREEFORM_FOLLOW, enabled).apply()
    }

    fun freeformLayout(context: Context, landscape: Boolean): FreeformLayout {
        val fallback = if (landscape) {
            FreeformLayout(width = 68, height = 40, left = 16, top = 25)
        } else {
            FreeformLayout(width = 80, height = 55, left = 10, top = 20)
        }
        val raw = store(context).getString(
            if (landscape) KEY_FREEFORM_LANDSCAPE else KEY_FREEFORM_PORTRAIT,
            null
        ) ?: return fallback
        val parts = raw.split(',').mapNotNull { it.trim().toIntOrNull() }
        if (parts.size != 4) return fallback
        return FreeformLayout(
            width = parts[0].coerceIn(35, 95),
            height = parts[1].coerceIn(35, 90),
            left = parts[2].coerceIn(0, 65),
            top = parts[3].coerceIn(0, 65)
        )
    }

    fun setFreeformLayout(context: Context, landscape: Boolean, layout: FreeformLayout) {
        store(context).edit().putString(
            if (landscape) KEY_FREEFORM_LANDSCAPE else KEY_FREEFORM_PORTRAIT,
            "${layout.width},${layout.height},${layout.left},${layout.top}"
        ).apply()
    }

    fun iconPackEnabled(context: Context) =
        store(context).getBoolean(KEY_ICON_PACK_ENABLED, false)

    fun setIconPackEnabled(context: Context, enabled: Boolean) {
        store(context).edit().putBoolean(KEY_ICON_PACK_ENABLED, enabled).apply()
    }

    fun iconPackPackage(context: Context): String =
        store(context).getString(KEY_ICON_PACK_PACKAGE, null).orEmpty()

    fun setIconPackPackage(context: Context, packageName: String) {
        store(context).edit().putString(KEY_ICON_PACK_PACKAGE, packageName).apply()
    }

    /** Draw iconback/iconmask/iconupon shapes for apps the pack has no icon for. */
    fun iconMaskEnabled(context: Context) =
        store(context).getBoolean(KEY_ICON_MASK_ENABLED, true)

    fun setIconMaskEnabled(context: Context, enabled: Boolean) {
        store(context).edit().putBoolean(KEY_ICON_MASK_ENABLED, enabled).apply()
    }

    /**
     * Presets for the widget accent. Still saturated enough to read over the
     * frosted white card, but the first (default) swatch is a lighter, softer
     * blue that matches the light tone of the colour picker plane.
     */
    val WIDGET_ACCENT_PALETTE = intArrayOf(
        0xFF4E96E8.toInt(),
        0xFF00A884.toInt(),
        0xFFFF5A36.toInt(),
        0xFFE0266B.toInt(),
        0xFF7B4DFF.toInt(),
        0xFFF0A020.toInt()
    )

    /**
     * Accent used by the home-screen widgets. Widgets used to inherit the
     * theme accent, which made a pale theme leave the Play disc washed out;
     * they now have their own saturated palette, independent of "Giao diện".
     */
    fun widgetAccent(context: Context): Int =
        store(context).getInt(KEY_WIDGET_ACCENT, WIDGET_ACCENT_PALETTE[0])

    fun setWidgetAccent(context: Context, color: Int) {
        store(context).edit().putInt(KEY_WIDGET_ACCENT, color).apply()
    }

    /** App opened when a widget card is tapped; empty keeps the Panels activity. */
    fun widgetShortcut(context: Context): String =
        store(context).getString(KEY_WIDGET_SHORTCUT, null).orEmpty()

    fun setWidgetShortcut(context: Context, value: String?) {
        store(context).edit().putString(KEY_WIDGET_SHORTCUT, value.orEmpty()).apply()
    }

    /**
     * Ask before a widget is pinned. Turning this off ("Không hiện lần sau")
     * makes later pins create and allow the widget immediately; Advanced
     * settings can switch the question back on.
     */
    fun widgetConfirmEnabled(context: Context) =
        store(context).getBoolean(KEY_WIDGET_CONFIRM, true)

    fun setWidgetConfirmEnabled(context: Context, enabled: Boolean) {
        store(context).edit().putBoolean(KEY_WIDGET_CONFIRM, enabled).apply()
    }

    /** Music card: true opens the playing app, false opens the assigned shortcut. */
    fun musicWidgetOpensSource(context: Context) =
        store(context).getBoolean(KEY_MUSIC_WIDGET_SOURCE, true)

    fun setMusicWidgetOpensSource(context: Context, enabled: Boolean) {
        store(context).edit().putBoolean(KEY_MUSIC_WIDGET_SOURCE, enabled).apply()
    }

    /**
     * One music app shared by every music widget, so pinning several widgets
     * still means a single assignment. [WIDGET_NO_APP] keeps the cards
     * informational without launching anything.
     */
    fun musicWidgetPackage(context: Context): String {
        val value = store(context).getString(KEY_MUSIC_WIDGET_PACKAGE, null).orEmpty()
        return if (value == WIDGET_NO_APP) "" else value
    }

    fun musicWidgetNoApp(context: Context): Boolean =
        store(context).getString(KEY_MUSIC_WIDGET_PACKAGE, null) == WIDGET_NO_APP

    fun setMusicWidgetPackage(context: Context, packageName: String?) {
        store(context).edit().putString(KEY_MUSIC_WIDGET_PACKAGE, packageName.orEmpty()).apply()
    }

    /** Per-widget: the cover card hides the track title but keeps its space. */
    fun musicCoverTitleHidden(context: Context, widgetId: Int): Boolean =
        store(context).getBoolean("cover_title_hidden_$widgetId", false)

    fun setMusicCoverTitleHidden(context: Context, widgetId: Int, hidden: Boolean) {
        store(context).edit().putBoolean("cover_title_hidden_$widgetId", hidden).apply()
    }

    /** One bank-transfer QR: the info typed by the user, kept per widget id. */
    data class ImageWidgetQr(
        val account: String = "",
        val bank: String = "",
        val name: String = "",
        val note: String = ""
    ) {
        fun isEmpty(): Boolean =
            account.isBlank() && bank.isBlank() && name.isBlank() && note.isBlank()

        /** Plain-text payload shown on the info page; empty lines are dropped. */
        fun payload(): String = buildList {
            if (bank.isNotBlank()) add("NGÂN HÀNG: ${bank.trim()}")
            if (account.isNotBlank()) add("SỐ TÀI KHOẢN: ${account.trim()}")
            if (name.isNotBlank()) add("NGƯỜI NHẬN: ${name.trim()}")
            if (note.isNotBlank()) add("GHI CHÚ: ${note.trim()}")
        }.joinToString("\n")

        fun toJson(): String = JSONObject()
            .put("account", account)
            .put("bank", bank)
            .put("name", name)
            .put("note", note)
            .toString()
    }

    fun imageWidgetUris(context: Context, widgetId: Int): List<String> =
        store(context).getString("image_widget_uris_$widgetId", null).orEmpty()
            .split('\n')
            .filter { it.isNotBlank() }

    fun setImageWidgetUris(context: Context, widgetId: Int, uris: List<String>) {
        store(context).edit()
            .putString("image_widget_uris_$widgetId", uris.filter { it.isNotBlank() }
                .joinToString("\n"))
            .apply()
    }

    /** The picture the viewer showed last; the widget displays it when valid. */
    fun imageWidgetCover(context: Context, widgetId: Int): String? =
        store(context).getString("image_widget_cover_$widgetId", null)?.takeIf { it.isNotBlank() }

    fun setImageWidgetCover(context: Context, widgetId: Int, uri: String?) {
        val editor = store(context).edit()
        if (uri.isNullOrBlank()) {
            editor.remove("image_widget_cover_$widgetId")
        } else {
            editor.putString("image_widget_cover_$widgetId", uri)
        }
        editor.apply()
    }

    /**
     * True while the card came from the "thêm mã QR" flow: the picture is
     * shown whole (never centre-cropped) so a square code stays square.
     */
    fun imageWidgetQrMode(context: Context, widgetId: Int): Boolean =
        store(context).getBoolean("image_widget_qr_mode_$widgetId", false)

    fun setImageWidgetQrMode(context: Context, widgetId: Int, enabled: Boolean) {
        store(context).edit().putBoolean("image_widget_qr_mode_$widgetId", enabled).apply()
    }

    fun imageWidgetQr(context: Context, widgetId: Int): ImageWidgetQr? {
        val raw = store(context).getString("image_widget_qr_$widgetId", null) ?: return null
        return try {
            val json = JSONObject(raw)
            ImageWidgetQr(
                account = json.optString("account"),
                bank = json.optString("bank"),
                name = json.optString("name"),
                note = json.optString("note")
            ).takeIf { !it.isEmpty() }
        } catch (_: Exception) {
            null
        }
    }

    fun setImageWidgetQr(context: Context, widgetId: Int, qr: ImageWidgetQr?) {
        val editor = store(context).edit()
        if (qr == null || qr.isEmpty()) {
            editor.remove("image_widget_qr_$widgetId")
        } else {
            val json = JSONObject()
                .put("account", qr.account)
                .put("bank", qr.bank)
                .put("name", qr.name)
                .put("note", qr.note)
            editor.putString("image_widget_qr_$widgetId", json.toString())
        }
        editor.apply()
    }

    fun hasImageWidgetContent(context: Context, widgetId: Int): Boolean =
        imageWidgetUris(context, widgetId).isNotEmpty()

    fun clearImageWidget(context: Context, widgetId: Int) {
        store(context).edit()
            .remove("image_widget_uris_$widgetId")
            .remove("image_widget_qr_$widgetId")
            .remove("image_widget_qr_mode_$widgetId")
            .remove("image_widget_cover_$widgetId")
            .apply()
    }

    /** Every stored image card, including the ones hosted inside the widget panel. */
    fun imageWidgetIds(context: Context): List<Int> =
        store(context).all.keys.mapNotNull { key ->
            key.takeIf { it.startsWith("image_widget_uris_") }
                ?.removePrefix("image_widget_uris_")
                ?.toIntOrNull()
        }.filter { imageWidgetUris(context, it).isNotEmpty() }
            .distinct()
            .sorted()

    /** Image cards pinned on the launcher, without the ones hosted by our panel. */
    fun homeImageWidgetIds(context: Context): Set<Int> {
        val all = AppWidgetManager.getInstance(context)
            .getAppWidgetIds(ComponentName(context, GlassImageWidget::class.java))
            .toSet()
        val board = (widgetIds(context, false) + widgetIds(context, true))
            .mapNotNull { it.toIntOrNull() }
            .toSet()
        return all - board
    }

    data class PendingImageWidget(
        val sourceId: Int,
        val uris: List<String>,
        val cover: String,
        val qrMode: Boolean,
        val qr: String,
        val imageUri: String?
    )

    data class PendingBoardWidget(
        val landscape: Boolean,
        val pageId: String,
        val instanceId: String,
        val provider: String,
        val label: String,
        val sourceId: Int
    )

    fun pendingImageWidgets(context: Context): MutableList<PendingImageWidget> {
        val raw = store(context).getString(KEY_PENDING_IMAGE_WIDGETS, null)
            ?: return mutableListOf()
        return try {
            val array = JSONArray(raw)
            buildList {
                for (index in 0 until array.length()) {
                    val entry = array.optJSONObject(index) ?: continue
                    val uriArray = entry.optJSONArray("uris") ?: JSONArray()
                    add(
                        PendingImageWidget(
                            sourceId = entry.optInt("sourceId", -1),
                            uris = buildList {
                                for (uriIndex in 0 until uriArray.length()) {
                                    uriArray.optString(uriIndex)
                                        .takeIf { it.isNotBlank() }
                                        ?.let(::add)
                                }
                            },
                            cover = entry.optString("cover", ""),
                            qrMode = entry.optBoolean("qrMode", false),
                            qr = entry.optString("qr", ""),
                            imageUri = entry.optString("imageUri", "")
                                .takeIf { it.isNotBlank() }
                        )
                    )
                }
            }.toMutableList()
        } catch (error: JSONException) {
            Log.e(TAG, "Unable to read pending image widgets", error)
            mutableListOf()
        }
    }

    fun savePendingImageWidgets(context: Context, items: List<PendingImageWidget>) {
        val array = JSONArray()
        items.forEach { item ->
            array.put(
                JSONObject()
                    .put("sourceId", item.sourceId)
                    .put("uris", JSONArray(item.uris))
                    .put("cover", item.cover)
                    .put("qrMode", item.qrMode)
                    .put("qr", item.qr)
                    .put("imageUri", item.imageUri.orEmpty())
            )
        }
        val editor = store(context).edit()
        if (array.length() == 0) {
            editor.remove(KEY_PENDING_IMAGE_WIDGETS)
            editor.remove(KEY_IMAGE_WIDGET_BASELINE)
        } else {
            editor.putString(KEY_PENDING_IMAGE_WIDGETS, array.toString())
        }
        editor.apply()
    }

    /**
     * Copies restored cards onto image widgets that now exist: an unchanged
     * source id (same device) wins, otherwise the first widget added since the
     * import (through the pin request or manually) takes the next card.
     */
    fun applyPendingImageWidgets(context: Context): Int {
        val all = pendingImageWidgets(context)
        if (all.isEmpty()) return 0
        // Cards that belong to a panel widget are restored together with it.
        val boardSourceIds = pendingBoardWidgets(context).map { it.sourceId }.toSet()
        val boardImages = all.filter { it.sourceId in boardSourceIds }
        val pending = all.filterNot { it.sourceId in boardSourceIds }
        if (pending.isEmpty()) return 0
        val manager = AppWidgetManager.getInstance(context)
        val provider = ComponentName(context, GlassImageWidget::class.java)
        val current = homeImageWidgetIds(context)
        var baseline = store(context).getString(KEY_IMAGE_WIDGET_BASELINE, null)
            ?.split(',')
            ?.mapNotNull { it.trim().toIntOrNull() }
            ?.toSet()
        if (baseline == null) {
            baseline = current
            store(context).edit()
                .putString(KEY_IMAGE_WIDGET_BASELINE, current.joinToString(","))
                .apply()
        }
        val candidates = (current - baseline).toMutableList()
        val used = mutableSetOf<Int>()
        val remaining = mutableListOf<PendingImageWidget>()
        var applied = 0
        pending.forEach { item ->
            val existing = item.sourceId.takeIf { source ->
                source > 0 && source in current &&
                    manager.getAppWidgetInfo(source)?.provider == provider
            }
            val target = existing ?: candidates.firstOrNull { it !in used }
            if (target == null) {
                remaining.add(item)
            } else {
                used.add(target)
                applyImageWidgetPayload(context, target, item)
                applied++
            }
        }
        savePendingImageWidgets(context, remaining + boardImages)
        if (remaining.isEmpty() && boardImages.isEmpty()) {
            store(context).edit().remove(KEY_IMAGE_WIDGET_BASELINE).apply()
        }
        return applied
    }

    private fun applyImageWidgetPayload(
        context: Context,
        targetId: Int,
        item: PendingImageWidget
    ) {
        val uris = if (!item.imageUri.isNullOrBlank()) listOf(item.imageUri) else item.uris
        if (uris.isEmpty()) return
        setImageWidgetUris(context, targetId, uris)
        val cover = item.imageUri?.takeIf { it in uris }
            ?: item.cover.takeIf { it in uris }
            ?: uris.first()
        setImageWidgetCover(context, targetId, cover)
        setImageWidgetQrMode(context, targetId, item.qrMode)
        if (item.qr.isNotBlank()) {
            runCatching {
                val json = JSONObject(item.qr)
                setImageWidgetQr(
                    context,
                    targetId,
                    ImageWidgetQr(
                        account = json.optString("account"),
                        bank = json.optString("bank"),
                        name = json.optString("name"),
                        note = json.optString("note")
                    )
                )
            }
        }
    }

    fun pendingBoardWidgets(context: Context): MutableList<PendingBoardWidget> {
        val raw = store(context).getString(KEY_PENDING_BOARD_WIDGETS, null)
            ?: return mutableListOf()
        return try {
            val array = JSONArray(raw)
            buildList {
                for (index in 0 until array.length()) {
                    val entry = array.optJSONObject(index) ?: continue
                    add(
                        PendingBoardWidget(
                            landscape = entry.optBoolean("landscape", false),
                            pageId = entry.optString("pageId", ""),
                            instanceId = entry.optString("instanceId", ""),
                            provider = entry.optString("provider", ""),
                            label = entry.optString("label", ""),
                            sourceId = entry.optInt("sourceId", -1)
                        )
                    )
                }
            }.toMutableList()
        } catch (error: JSONException) {
            Log.e(TAG, "Unable to read pending panel widgets", error)
            mutableListOf()
        }
    }

    fun removePendingBoardWidget(context: Context, instanceId: String) {
        val remaining = pendingBoardWidgets(context).filterNot { it.instanceId == instanceId }
        if (remaining.isEmpty()) {
            store(context).edit().remove(KEY_PENDING_BOARD_WIDGETS).apply()
            return
        }
        val array = JSONArray()
        remaining.forEach { entry ->
            array.put(
                JSONObject()
                    .put("landscape", entry.landscape)
                    .put("pageId", entry.pageId)
                    .put("instanceId", entry.instanceId)
                    .put("provider", entry.provider)
                    .put("label", entry.label)
                    .put("sourceId", entry.sourceId)
            )
        }
        store(context).edit().putString(KEY_PENDING_BOARD_WIDGETS, array.toString()).apply()
    }

    fun replacePanelWidgetId(
        context: Context,
        landscape: Boolean,
        pageId: String,
        instanceId: String,
        newWidgetId: Int
    ) {
        val pages = panelPages(context, landscape).map { page ->
            if (page.id != pageId) page else page.copy(
                items = page.items.map { item ->
                    if (item.id == instanceId) item.copy(value = newWidgetId.toString()) else item
                }
            )
        }
        savePanelPages(context, landscape, pages)
    }

    fun copyImageWidgetData(context: Context, fromId: Int, toId: Int) {
        val uris = imageWidgetUris(context, fromId)
        if (uris.isEmpty()) return
        setImageWidgetUris(context, toId, uris)
        setImageWidgetCover(context, toId, imageWidgetCover(context, fromId))
        setImageWidgetQrMode(context, toId, imageWidgetQrMode(context, fromId))
        imageWidgetQr(context, fromId)?.let { setImageWidgetQr(context, toId, it) }
    }

    fun setBoardBindInFlight(context: Context, instanceId: String, widgetId: Int) {
        store(context).edit().putString(
            KEY_BOARD_BIND_IN_FLIGHT,
            JSONObject().put("instanceId", instanceId).put("widgetId", widgetId).toString()
        ).apply()
    }

    fun boardBindInFlight(context: Context): Pair<String, Int>? {
        val raw = store(context).getString(KEY_BOARD_BIND_IN_FLIGHT, null) ?: return null
        return try {
            val json = JSONObject(raw)
            json.optString("instanceId").takeIf { it.isNotBlank() }
                ?.let { it to json.optInt("widgetId", -1) }
        } catch (_: JSONException) {
            null
        }
    }

    fun clearBoardBindInFlight(context: Context) {
        store(context).edit().remove(KEY_BOARD_BIND_IN_FLIGHT).apply()
    }

    private fun iconOverrideStore(context: Context) =
        store(context).getString(KEY_ICON_OVERRIDES, null)?.let {
            try { JSONObject(it) } catch (_: Exception) { JSONObject() }
        } ?: JSONObject()

    fun iconOverride(context: Context, key: String): String? {
        val saved = iconOverrideStore(context).optString(key, "")
        return saved.ifEmpty { null }
    }

    fun setIconOverride(context: Context, key: String, value: String?) {
        val json = iconOverrideStore(context)
        try {
            if (value == null) json.remove(key) else json.put(key, value)
        } catch (_: Exception) {
            return
        }
        store(context).edit().putString(KEY_ICON_OVERRIDES, json.toString()).apply()
    }

    fun floatBallIconUri(context: Context): String? =
        store(context).getString(KEY_FLOAT_BALL_ICON_URI, null)

    fun setFloatBallIconUri(context: Context, uri: String?) {
        store(context).edit().putString(KEY_FLOAT_BALL_ICON_URI, uri).apply()
    }

    enum class FloatBallIconMode { STATIC, GIF }

    fun floatBallIconMode(context: Context): FloatBallIconMode {
        return when (store(context).getString(KEY_FLOAT_BALL_ICON_MODE, null)) {
            "gif" -> FloatBallIconMode.GIF
            else -> FloatBallIconMode.STATIC
        }
    }

    fun setFloatBallIconMode(context: Context, mode: FloatBallIconMode) {
        store(context).edit().putString(
            KEY_FLOAT_BALL_ICON_MODE,
            if (mode == FloatBallIconMode.GIF) "gif" else "static"
        ).apply()
    }

    fun floatBallStaticUris(context: Context): List<String> {
        val saved = store(context).getString(KEY_FLOAT_BALL_STATIC_URIS, null)
        if (!saved.isNullOrBlank()) {
            return try {
                JSONArray(saved).let { array ->
                    (0 until array.length()).mapNotNull { index ->
                        array.optString(index).takeIf { it.isNotBlank() }
                    }
                }
            } catch (_: JSONException) {
                emptyList()
            }
        }
        val legacy = floatBallIconUri(context)
        return legacy?.let { listOf(it) } ?: emptyList()
    }

    fun setFloatBallStaticUris(context: Context, uris: List<String>) {
        val array = JSONArray()
        uris.distinct().take(20).forEach(array::put)
        store(context).edit()
            .putString(KEY_FLOAT_BALL_STATIC_URIS, array.toString())
            .putString(KEY_FLOAT_BALL_ICON_MODE, "static")
            .putString(KEY_FLOAT_BALL_ICON_URI, uris.firstOrNull())
            .apply()
    }

    fun floatBallGifUri(context: Context): String? =
        store(context).getString(KEY_FLOAT_BALL_GIF_URI, null)

    fun setFloatBallGifUri(context: Context, uri: String?) {
        store(context).edit()
            .putString(KEY_FLOAT_BALL_GIF_URI, uri)
            .putString(KEY_FLOAT_BALL_ICON_MODE, if (uri == null) "static" else "gif")
            .apply()
    }

    data class FloatBallCrop(val scale: Float, val x: Float, val y: Float, val corner: Int)

    fun floatBallCrop(context: Context, mode: FloatBallIconMode): FloatBallCrop {
        val p = store(context)
        val gif = mode == FloatBallIconMode.GIF
        return FloatBallCrop(
            p.getFloat(if (gif) KEY_FLOAT_BALL_CROP_GIF_SCALE else KEY_FLOAT_BALL_CROP_STATIC_SCALE, 1f).coerceIn(1f, 4f),
            p.getFloat(if (gif) KEY_FLOAT_BALL_CROP_GIF_X else KEY_FLOAT_BALL_CROP_STATIC_X, 0f).coerceIn(-1.5f, 1.5f),
            p.getFloat(if (gif) KEY_FLOAT_BALL_CROP_GIF_Y else KEY_FLOAT_BALL_CROP_STATIC_Y, 0f).coerceIn(-1.5f, 1.5f),
            p.getInt(if (gif) KEY_FLOAT_BALL_CROP_GIF_CORNER else KEY_FLOAT_BALL_CROP_STATIC_CORNER, 70).coerceIn(0, 100)
        )
    }

    fun setFloatBallCrop(context: Context, mode: FloatBallIconMode, scale: Float, x: Float, y: Float, corner: Int) {
        val gif = mode == FloatBallIconMode.GIF
        store(context).edit()
            .putFloat(if (gif) KEY_FLOAT_BALL_CROP_GIF_SCALE else KEY_FLOAT_BALL_CROP_STATIC_SCALE, scale.coerceIn(1f, 4f))
            .putFloat(if (gif) KEY_FLOAT_BALL_CROP_GIF_X else KEY_FLOAT_BALL_CROP_STATIC_X, x.coerceIn(-1.5f, 1.5f))
            .putFloat(if (gif) KEY_FLOAT_BALL_CROP_GIF_Y else KEY_FLOAT_BALL_CROP_STATIC_Y, y.coerceIn(-1.5f, 1.5f))
            .putInt(if (gif) KEY_FLOAT_BALL_CROP_GIF_CORNER else KEY_FLOAT_BALL_CROP_STATIC_CORNER, corner.coerceIn(0, 100))
            .apply()
    }

    fun clearFloatBallIcon(context: Context) {
        store(context).edit()
            .remove(KEY_FLOAT_BALL_ICON_URI)
            .remove(KEY_FLOAT_BALL_STATIC_URIS)
            .remove(KEY_FLOAT_BALL_GIF_URI)
            .remove(KEY_FLOAT_BALL_CROP_STATIC_SCALE)
            .remove(KEY_FLOAT_BALL_CROP_STATIC_X)
            .remove(KEY_FLOAT_BALL_CROP_STATIC_Y)
            .remove(KEY_FLOAT_BALL_CROP_STATIC_CORNER)
            .remove(KEY_FLOAT_BALL_CROP_GIF_SCALE)
            .remove(KEY_FLOAT_BALL_CROP_GIF_X)
            .remove(KEY_FLOAT_BALL_CROP_GIF_Y)
            .remove(KEY_FLOAT_BALL_CROP_GIF_CORNER)
            .putString(KEY_FLOAT_BALL_ICON_MODE, "static")
            .putBoolean(KEY_FLOAT_BALL_GIF_PLAY, false)
            .putBoolean(KEY_FLOAT_BALL_SLIDESHOW, false)
            .apply()
    }

    fun floatBallGifPlayEnabled(context: Context) =
        store(context).getBoolean(KEY_FLOAT_BALL_GIF_PLAY, false)

    fun setFloatBallGifPlayEnabled(context: Context, enabled: Boolean) {
        store(context).edit().putBoolean(KEY_FLOAT_BALL_GIF_PLAY, enabled).apply()
    }

    fun floatBallGifPauseWhenIdle(context: Context) =
        store(context).getBoolean(KEY_FLOAT_BALL_GIF_PAUSE_IDLE, true)

    fun setFloatBallGifPauseWhenIdle(context: Context, enabled: Boolean) {
        store(context).edit().putBoolean(KEY_FLOAT_BALL_GIF_PAUSE_IDLE, enabled).apply()
    }

    fun floatBallGifIdleSeconds(context: Context) =
        store(context).getInt(KEY_FLOAT_BALL_GIF_IDLE_SECONDS, 10).coerceIn(5, 30)

    fun setFloatBallGifIdleSeconds(context: Context, seconds: Int) {
        store(context).edit().putInt(
            KEY_FLOAT_BALL_GIF_IDLE_SECONDS,
            seconds.coerceIn(5, 30)
        ).apply()
    }

    fun floatBallSlideshowEnabled(context: Context) =
        store(context).getBoolean(KEY_FLOAT_BALL_SLIDESHOW, false)

    fun setFloatBallSlideshowEnabled(context: Context, enabled: Boolean) {
        store(context).edit().putBoolean(KEY_FLOAT_BALL_SLIDESHOW, enabled).apply()
    }

    fun floatBallSlideshowIntervalSeconds(context: Context) =
        store(context).getInt(KEY_FLOAT_BALL_SLIDESHOW_INTERVAL, 10).coerceIn(5, 300)

    fun setFloatBallSlideshowIntervalSeconds(context: Context, seconds: Int) {
        store(context).edit().putInt(
            KEY_FLOAT_BALL_SLIDESHOW_INTERVAL,
            seconds.coerceIn(5, 300)
        ).apply()
    }

    fun floatBallSlideshowPauseWhenScreenOff(context: Context) =
        store(context).getBoolean(KEY_FLOAT_BALL_SLIDESHOW_PAUSE_SCREEN_OFF, true)

    fun setFloatBallSlideshowPauseWhenScreenOff(context: Context, enabled: Boolean) {
        store(context).edit().putBoolean(KEY_FLOAT_BALL_SLIDESHOW_PAUSE_SCREEN_OFF, enabled).apply()
    }

    fun floatBallOpacity(context: Context) =
        store(context).getInt(KEY_FLOAT_BALL_OPACITY, 100).coerceIn(15, 100)

    fun setFloatBallOpacity(context: Context, opacity: Int) {
        store(context).edit().putInt(KEY_FLOAT_BALL_OPACITY, opacity.coerceIn(15, 100)).apply()
    }

    // Fresh installs start as a full circle; lowering the slider rounds the
    // corners into a squircle.
    fun floatBallCorner(context: Context) =
        store(context).getInt(KEY_FLOAT_BALL_CORNER, 100).coerceIn(0, 100)

    fun setFloatBallCorner(context: Context, percent: Int) {
        store(context).edit().putInt(KEY_FLOAT_BALL_CORNER, percent.coerceIn(0, 100)).apply()
    }

    fun floatBallEdgeHideEnabled(context: Context) =
        store(context).getBoolean(KEY_FLOAT_BALL_EDGE_HIDE_ENABLED, false)

    fun setFloatBallEdgeHideEnabled(context: Context, enabled: Boolean) {
        store(context).edit().putBoolean(KEY_FLOAT_BALL_EDGE_HIDE_ENABLED, enabled).apply()
    }

    // Edge hiding is applied per screen orientation; until toggled individually
    // it follows the master switch so existing users keep their behaviour.
    fun floatBallEdgeHideForOrientation(context: Context, landscape: Boolean): Boolean {
        val key = if (landscape) KEY_FLOAT_BALL_EDGE_HIDE_LANDSCAPE else KEY_FLOAT_BALL_EDGE_HIDE_PORTRAIT
        return store(context).getBoolean(key, floatBallEdgeHideEnabled(context))
    }

    fun setFloatBallEdgeHideForOrientation(context: Context, landscape: Boolean, enabled: Boolean) {
        val key = if (landscape) KEY_FLOAT_BALL_EDGE_HIDE_LANDSCAPE else KEY_FLOAT_BALL_EDGE_HIDE_PORTRAIT
        store(context).edit().putBoolean(key, enabled).apply()
    }

    /** -100 = hide on the left, +100 = hide on the right, 0 = stay centred. */
    fun floatBallEdgeValue(context: Context, landscape: Boolean): Int {
        val key = if (landscape) KEY_FLOAT_BALL_EDGE_VALUE_LANDSCAPE else KEY_FLOAT_BALL_EDGE_VALUE_PORTRAIT
        return store(context).getInt(key, 50).coerceIn(-100, 100)
    }

    fun setFloatBallEdgeValue(context: Context, landscape: Boolean, value: Int) {
        val key = if (landscape) KEY_FLOAT_BALL_EDGE_VALUE_LANDSCAPE else KEY_FLOAT_BALL_EDGE_VALUE_PORTRAIT
        store(context).edit().putInt(key, value.coerceIn(-100, 100)).apply()
    }

    fun floatBallAutoMirror(context: Context) =
        store(context).getBoolean(KEY_FLOAT_BALL_AUTO_MIRROR, false)

    fun setFloatBallAutoMirror(context: Context, enabled: Boolean) {
        store(context).edit().putBoolean(KEY_FLOAT_BALL_AUTO_MIRROR, enabled).apply()
    }

    fun floatBallFixedSide(context: Context): String =
        store(context).getString(KEY_FLOAT_BALL_FIXED_SIDE, "right") ?: "right"

    fun setFloatBallFixedSide(context: Context, side: String) {
        store(context).edit()
            .putString(KEY_FLOAT_BALL_FIXED_SIDE, if (side == "left") "left" else "right")
            .apply()
    }

    fun floatBallEditOrientation(context: Context): String =
        store(context).getString(KEY_FLOAT_BALL_EDIT_ORIENTATION, "both")
            ?: "both"

    fun setFloatBallEditOrientation(context: Context, orientation: String) {
        store(context).edit()
            .putString(
                KEY_FLOAT_BALL_EDIT_ORIENTATION,
                when (orientation) {
                    "portrait" -> "portrait"
                    "landscape" -> "landscape"
                    else -> "both"
                }
            )
            .apply()
    }

    fun floatBallEdgeOffset(context: Context, landscape: Boolean, left: Boolean): Int {
        val key = when {
            landscape && left -> KEY_FLOAT_BALL_LANDSCAPE_LEFT_OFFSET
            landscape -> KEY_FLOAT_BALL_LANDSCAPE_RIGHT_OFFSET
            left -> KEY_FLOAT_BALL_PORTRAIT_LEFT_OFFSET
            else -> KEY_FLOAT_BALL_PORTRAIT_RIGHT_OFFSET
        }
        return store(context).getInt(key, 0).coerceIn(0, 80)
    }

    fun setFloatBallEdgeOffset(context: Context, landscape: Boolean, left: Boolean, percent: Int) {
        val key = when {
            landscape && left -> KEY_FLOAT_BALL_LANDSCAPE_LEFT_OFFSET
            landscape -> KEY_FLOAT_BALL_LANDSCAPE_RIGHT_OFFSET
            left -> KEY_FLOAT_BALL_PORTRAIT_LEFT_OFFSET
            else -> KEY_FLOAT_BALL_PORTRAIT_RIGHT_OFFSET
        }
        store(context).edit().putInt(key, percent.coerceIn(0, 80)).apply()
    }

    fun dimWhenIdle(context: Context) =
        store(context).getBoolean(KEY_DIM_WHEN_IDLE, false)

    fun setDimWhenIdle(context: Context, enabled: Boolean) {
        store(context).edit().putBoolean(KEY_DIM_WHEN_IDLE, enabled).apply()
    }

    fun idleOpacity(context: Context) =
        store(context).getInt(KEY_IDLE_OPACITY, 25).coerceIn(5, 80)

    fun setIdleOpacity(context: Context, opacity: Int) {
        store(context).edit().putInt(KEY_IDLE_OPACITY, opacity.coerceIn(5, 80)).apply()
    }

    fun idleDelaySeconds(context: Context) =
        store(context).getInt(KEY_IDLE_DELAY_SECONDS, 5).coerceIn(1, 60)

    fun setIdleDelaySeconds(context: Context, seconds: Int) {
        store(context).edit().putInt(KEY_IDLE_DELAY_SECONDS, seconds.coerceIn(1, 60)).apply()
    }

    fun hapticsEnabled(context: Context) =
        store(context).getBoolean(KEY_HAPTICS_ENABLED, false)

    fun setHapticsEnabled(context: Context, enabled: Boolean) {
        store(context).edit().putBoolean(KEY_HAPTICS_ENABLED, enabled).apply()
    }

    fun hapticStrength(context: Context) =
        store(context).getInt(KEY_HAPTIC_STRENGTH, 50).coerceIn(1, 100)

    fun setHapticStrength(context: Context, strength: Int) {
        store(context).edit().putInt(KEY_HAPTIC_STRENGTH, strength.coerceIn(1, 100)).apply()
    }

    fun recordingControlLabels(context: Context) =
        store(context).getBoolean(KEY_RECORDING_CONTROL_LABELS, false)

    fun setRecordingControlLabels(context: Context, enabled: Boolean) {
        store(context).edit().putBoolean(KEY_RECORDING_CONTROL_LABELS, enabled).apply()
    }

    fun recordingPhoneSourceEnabled(context: Context) =
        store(context).getBoolean(KEY_RECORDING_PHONE_SOURCE, true)

    fun setRecordingPhoneSourceEnabled(context: Context, enabled: Boolean) {
        store(context).edit().putBoolean(KEY_RECORDING_PHONE_SOURCE, enabled).apply()
    }

    fun recordingExternalSourceEnabled(context: Context) =
        store(context).getBoolean(KEY_RECORDING_EXTERNAL_SOURCE, true)

    fun setRecordingExternalSourceEnabled(context: Context, enabled: Boolean) {
        store(context).edit().putBoolean(KEY_RECORDING_EXTERNAL_SOURCE, enabled).apply()
    }

    fun assistantReplacementEnabled(context: Context) =
        store(context).getBoolean(KEY_ASSISTANT_REPLACEMENT_ENABLED, false)

    fun setAssistantReplacementEnabled(context: Context, enabled: Boolean) {
        store(context).edit().putBoolean(KEY_ASSISTANT_REPLACEMENT_ENABLED, enabled).apply()
    }

    fun assistantReplacementAction(context: Context) =
        store(context).getString(KEY_ASSISTANT_REPLACEMENT_ACTION, ActionDispatcher.WIDGET_POPUP)
            ?: ActionDispatcher.WIDGET_POPUP

    fun setAssistantReplacementAction(context: Context, action: String) {
        store(context).edit().putString(KEY_ASSISTANT_REPLACEMENT_ACTION, action).apply()
    }

    /** Non-null while "Xoay 360 độ" holds a forced orientation. */
    fun rotationForcedMode(context: Context): String? =
        store(context).getString(KEY_ROTATION_FORCED, null)?.takeIf { it.isNotBlank() }

    fun setRotationForcedMode(context: Context, mode: String?) {
        store(context).edit().apply {
            if (mode == null) remove(KEY_ROTATION_FORCED) else putString(KEY_ROTATION_FORCED, mode)
        }.apply()
    }

    /** Device rotation values captured before the first lock; -1 means "not saved". */
    fun rotationOriginalAuto(context: Context): Int =
        store(context).getInt(KEY_ROTATION_ORIGINAL_AUTO, -1)

    fun rotationOriginalUser(context: Context): Int =
        store(context).getInt(KEY_ROTATION_ORIGINAL_USER, -1)

    fun setRotationOriginal(context: Context, auto: Int, user: Int) {
        store(context).edit()
            .putInt(KEY_ROTATION_ORIGINAL_AUTO, auto)
            .putInt(KEY_ROTATION_ORIGINAL_USER, user)
            .apply()
    }

    fun clearRotationOriginal(context: Context) {
        store(context).edit()
            .remove(KEY_ROTATION_ORIGINAL_AUTO)
            .remove(KEY_ROTATION_ORIGINAL_USER)
            .apply()
    }

    /** Last mode picked for "Xoay 360 độ"; shown as the menu's default choice. */
    fun rotationLastMode(context: Context): String? =
        store(context).getString(KEY_ROTATION_LAST_MODE, null)?.takeIf { it.isNotBlank() }

    fun setRotationLastMode(context: Context, mode: String?) {
        store(context).edit().apply {
            if (mode == null) remove(KEY_ROTATION_LAST_MODE) else putString(KEY_ROTATION_LAST_MODE, mode)
        }.apply()
    }

    fun flashlightEnabled(context: Context) =
        store(context).getBoolean(KEY_FLASHLIGHT_ENABLED, false)

    fun setFlashlightEnabled(context: Context, enabled: Boolean) {
        store(context).edit().putBoolean(KEY_FLASHLIGHT_ENABLED, enabled).apply()
    }

    fun keepScreenOn(context: Context) =
        store(context).getBoolean(KEY_KEEP_SCREEN_ON, false)

    fun setKeepScreenOn(context: Context, enabled: Boolean) {
        store(context).edit().putBoolean(KEY_KEEP_SCREEN_ON, enabled).apply()
    }

    /** Screen timeout saved before "keep screen on" raised it to the maximum. */
    fun keepScreenOnTimeout(context: Context) =
        store(context).getInt(KEY_KEEP_SCREEN_ON_TIMEOUT, 60000)

    fun setKeepScreenOnTimeout(context: Context, millis: Int) {
        store(context).edit().putInt(KEY_KEEP_SCREEN_ON_TIMEOUT, millis).apply()
    }

    fun setPendingOverlayEnable(context: Context, pending: Boolean) {
        store(context).edit().putBoolean(KEY_PENDING_OVERLAY_ENABLE, pending).apply()
    }

    fun takePendingOverlayEnable(context: Context): Boolean {
        val prefs = store(context)
        val pending = prefs.getBoolean(KEY_PENDING_OVERLAY_ENABLE, false)
        if (pending && android.provider.Settings.canDrawOverlays(context)) {
            prefs.edit().remove(KEY_PENDING_OVERLAY_ENABLE).apply()
        } else {
            return false
        }
        return pending
    }

    private fun defaultPanel(context: Context, landscape: Boolean) = listOf(
        WidgetPanelPage(
            id = if (landscape) "landscape-default" else "portrait-default",
            name = context.getString(R.string.default_panel_name),
            backgroundOpacity = popupPanelOpacity(context),
            backgroundColor = popupPanelColor(context),
            cornerDp = popupPanelCorner(context),
            borderEnabled = widgetPanelBorderEnabled(context),
            borderAlpha = widgetPanelBorderAlpha(context),
            borderWidthDp = widgetPanelBorderWidth(context),
            blurEnabled = widgetPanelBlurEnabled(context),
            blurRadius = widgetPanelBlurRadius(context),
            blurScope = widgetPanelBlurScope(context)
        )
    )

    private const val TAG = "AppPrefs"
}

object PanelItemType {
    const val WIDGET = "widget"
    const val APP = "app"
    const val SHORTCUT = "shortcut"
    const val ACTION = "action"
}

enum class Gesture(val preferenceKey: String) {
    SINGLE_TAP("single_action"),
    DOUBLE_TAP("double_action"),
    TRIPLE_TAP("triple_action"),
    LONG_PRESS("long_action"),
    SWIPE_UP("swipe_up_action")
}

data class ActionChoice(
    val id: String,
    val label: String,
    val requiresAccessibility: Boolean = false
)

object ActionDispatcher {
    const val WIDGET_POPUP = "widget_popup"
    const val EXPANSION_PANEL = "expansion_panel"
    const val BRIGHTNESS_SLIDER = "brightness_slider"
    const val MEDIA_VOLUME = "media_volume"
    const val FLASHLIGHT = "flashlight"
    const val TOGGLE_FLOAT_BALL = "toggle_float_ball"
    /** Group entry; the chosen duration is stored after the colon ("hide_float_ball:15"). */
    const val HIDE_FLOAT_BALL = "hide_float_ball"
    const val NAV_BACK = "navigation_back"
    const val NAV_RECENTS = "navigation_recents"
    const val NAV_HOME = "navigation_home"
    const val CALL_ASSISTANT = "call_assistant"
    const val OPEN_ASSISTANT_SETTINGS = "open_assistant_settings"
    const val BACKGROUND_RECORDING = "background_recording"
    const val NOTIFICATION_PANEL = "notification_panel"
    const val ACCESSIBILITY_SETTINGS = "accessibility_settings"
    const val OPEN_APP = "open_app"
    const val OPEN_SELECTED_APP = "open_selected_app"
    const val OPEN_SELECTED_SHORTCUT = "open_selected_shortcut"
    const val AUTO_ROTATION = "auto_rotation"
    const val KEEP_SCREEN_ON = "keep_screen_on"
    const val ROTATION_360 = "rotation_360"
    const val CIRCLE_SEARCH = "circle_search"
    const val NAV_GROUP = "navigation_group"
    const val NONE = "none"

    val NAV_IDS = setOf(NAV_BACK, NAV_HOME, NAV_RECENTS)

    private const val MAX_HIDE_MINUTES = 24 * 60

    private val QUICK_ACTION_IDS = setOf(
        WIDGET_POPUP, BACKGROUND_RECORDING, FLASHLIGHT, AUTO_ROTATION, KEEP_SCREEN_ON,
        ROTATION_360, CIRCLE_SEARCH, NOTIFICATION_PANEL, NAV_BACK, NAV_HOME, NAV_RECENTS,
        CALL_ASSISTANT, OPEN_ASSISTANT_SETTINGS
    )

    private val SELECTABLE_ACTION_IDS = QUICK_ACTION_IDS + setOf(
        EXPANSION_PANEL, MEDIA_VOLUME, BRIGHTNESS_SLIDER, ACCESSIBILITY_SETTINGS,
        TOGGLE_FLOAT_BALL, OPEN_APP
    )

    /** Single source of truth for the order shown by every action picker. */
    private fun orderedActions(
        context: Context,
        includeAssistant: Boolean,
        expandedNav: Boolean
    ): List<ActionChoice> = buildList {
        add(ActionChoice(NONE, context.getString(R.string.action_none)))
        add(ActionChoice(HIDE_FLOAT_BALL, context.getString(R.string.action_hide_float_ball)))
        add(ActionChoice(WIDGET_POPUP, context.getString(R.string.action_widget_popup)))
        add(ActionChoice(EXPANSION_PANEL, context.getString(R.string.action_expansion_panel)))
        add(ActionChoice(MEDIA_VOLUME, context.getString(R.string.action_media_volume)))
        add(ActionChoice(BRIGHTNESS_SLIDER, context.getString(R.string.action_brightness_slider)))
        add(ActionChoice(BACKGROUND_RECORDING, context.getString(R.string.action_background_recording)))
        add(ActionChoice(FLASHLIGHT, context.getString(R.string.action_flashlight)))
        add(ActionChoice(AUTO_ROTATION, context.getString(R.string.action_auto_rotation)))
        add(ActionChoice(KEEP_SCREEN_ON, context.getString(R.string.action_keep_screen_on)))
        add(ActionChoice(ROTATION_360, context.getString(R.string.action_rotate_360)))
        add(ActionChoice(CIRCLE_SEARCH, context.getString(R.string.action_circle_search)))
        add(ActionChoice(OPEN_SELECTED_APP, context.getString(R.string.action_open_selected_app)))
        add(ActionChoice(OPEN_SELECTED_SHORTCUT, context.getString(R.string.action_open_selected_shortcut)))
        if (includeAssistant) {
            add(ActionChoice(OPEN_ASSISTANT_SETTINGS, context.getString(R.string.action_open_assistant_settings)))
            add(ActionChoice(CALL_ASSISTANT, context.getString(R.string.action_call_assistant)))
        }
        if (expandedNav) {
            addAll(navChoices(context))
        } else {
            add(ActionChoice(NAV_GROUP, context.getString(R.string.action_nav_group)))
        }
        add(ActionChoice(NOTIFICATION_PANEL, context.getString(R.string.action_notification_panel), true))
        add(ActionChoice(ACCESSIBILITY_SETTINGS, context.getString(R.string.action_accessibility_settings)))
        add(ActionChoice(TOGGLE_FLOAT_BALL, context.getString(R.string.action_toggle_float_ball)))
        add(ActionChoice(OPEN_APP, context.getString(R.string.action_open_settings)))
    }

    fun quickActions(context: Context, includeAssistant: Boolean = true): List<ActionChoice> =
        orderedActions(context, includeAssistant, expandedNav = true)
            .filter { it.id in QUICK_ACTION_IDS }

    /** Every action that can run on its own; used by the pin-a-feature shortcut screen. */
    fun selectableActions(context: Context, includeAssistant: Boolean = true): List<ActionChoice> =
        orderedActions(context, includeAssistant, expandedNav = true)
            .filter { it.id in SELECTABLE_ACTION_IDS }

    /**
     * Ordered list shown by every action picker. The three navigation buttons
     * share one entry ([NAV_GROUP]) and the temporary hide shares [HIDE_FLOAT_BALL];
     * picking either opens its own chooser.
     */
    fun pickerActions(context: Context, includeAssistant: Boolean = true): List<ActionChoice> =
        orderedActions(context, includeAssistant, expandedNav = false)

    fun navChoices(context: Context): List<ActionChoice> = listOf(
        ActionChoice(NAV_BACK, context.getString(R.string.action_nav_back), true),
        ActionChoice(NAV_HOME, context.getString(R.string.action_nav_home), true),
        ActionChoice(NAV_RECENTS, context.getString(R.string.action_nav_recents), true)
    )

    fun navLabel(context: Context, id: String): String? =
        navChoices(context).firstOrNull { it.id == id }?.label

    fun hideBallId(minutes: Int) = "$HIDE_FLOAT_BALL:$minutes"

    fun hideBallMinutes(action: String): Int =
        action.substringAfter(':', "").toIntOrNull()?.coerceIn(0, MAX_HIDE_MINUTES) ?: 0

    fun hideBallLabel(context: Context, minutes: Int): String =
        context.getString(R.string.action_hide_float_ball) + " · " + durationLabel(context, minutes)

    /** "Tạm ẩn bóng nổi · 15 phút"; null when [action] hides nothing. */
    fun hideBallLabel(context: Context, action: String): String? {
        val minutes = hideBallMinutes(action)
        return if (minutes > 0) hideBallLabel(context, minutes) else null
    }

    fun rotationId(mode: String) = "$ROTATION_360:$mode"

    /** Mode carried by a "rotation_360:<mode>" action; null for the group entry. */
    fun rotationMode(action: String): String? =
        if (action.startsWith("$ROTATION_360:")) {
            action.substringAfter(':').takeIf { it.isNotBlank() }
        } else {
            null
        }

    fun rotationLabel(context: Context, action: String): String? {
        val label = RotationController.label(context, rotationMode(action) ?: return null)
            ?: return null
        return "$label (${context.getString(R.string.action_rotate_360)})"
    }

    /** Rotation group entry: picks the fixed mode that becomes the real action. */
    fun pickRotationMode(activity: Activity, current: String?, onPicked: (String) -> Unit) {
        val options = RotationController.options(activity)
        GlassDialogs.show(
            activity,
            activity.getString(R.string.action_rotate_360),
            options.map {
                GlassDialogs.Item(
                    id = it.mode,
                    label = it.label,
                    glyph = it.glyph,
                    selected = it.mode == current
                )
            },
            "Chọn hướng cho hành động này"
        ) { picked ->
            if (options.any { it.mode == picked.id }) onPicked(picked.id)
        }
    }

    private fun durationLabel(context: Context, minutes: Int): String {
        val hours = minutes / 60
        val rest = minutes % 60
        return when {
            hours > 0 && rest > 0 ->
                context.getString(R.string.action_hide_float_ball_time, hours, rest)
            hours > 0 -> context.getString(R.string.action_hide_float_ball_hours, hours)
            else -> context.getString(R.string.action_hide_float_ball_minutes, rest)
        }
    }

    /** Shared duration chooser for the gesture and widget-panel action pickers. */
    fun pickHideBallDuration(activity: Activity, onPicked: (Int) -> Unit) {
        val durations = listOf(5, 15, 30, 60, 120)
        val customId = "custom"
        val items = durations.map {
            GlassDialogs.Item(
                id = it.toString(),
                label = durationLabel(activity, it),
                actionId = HIDE_FLOAT_BALL
            )
        } + GlassDialogs.Item(id = customId, label = "Tuỳ chỉnh", glyph = "pencil")
        GlassDialogs.show(
            activity,
            activity.getString(R.string.action_hide_float_ball),
            items,
            "Bóng nổi sẽ hiện lại sau:"
        ) { picked ->
            if (picked.id == customId) {
                pickCustomHideDuration(activity, onPicked)
            } else {
                picked.id.toIntOrNull()?.let(onPicked)
            }
        }
    }

    private fun pickCustomHideDuration(activity: Activity, onPicked: (Int) -> Unit) {
        val sheet = GlassDialogs.sheet(
            activity,
            activity.getString(R.string.action_hide_float_ball),
            "Nhập số giờ và phút"
        )
        val hours = numberField(activity, "Giờ")
        val minutes = numberField(activity, "Phút")
        sheet.content.addView(LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, GlassUi.dp(activity, 8), 0, 0)
            addView(hours, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
            addView(
                minutes,
                LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                    marginStart = GlassUi.dp(activity, 10)
                }
            )
        })
        sheet.content.addView(TextView(activity).apply {
            text = "Áp dụng"
            textSize = 15f
            setTextColor(GlassUi.ACCENT)
            setTypeface(typeface, android.graphics.Typeface.BOLD)
            setPadding(0, GlassUi.dp(activity, 14), 0, GlassUi.dp(activity, 8))
            isClickable = true
            isFocusable = true
            setOnClickListener {
                val total = (hours.text.toString().toIntOrNull() ?: 0) * 60 +
                    (minutes.text.toString().toIntOrNull() ?: 0)
                if (total < 1) {
                    Toast.makeText(activity, "Nhập thời gian hợp lệ", Toast.LENGTH_SHORT).show()
                    return@setOnClickListener
                }
                sheet.dismiss()
                onPicked(total.coerceAtMost(MAX_HIDE_MINUTES))
            }
        })
        sheet.show()
    }

    private fun numberField(activity: Activity, hint: String) = EditText(activity).apply {
        background = GlassUi.fieldBackground(activity, 14)
        this.hint = hint
        setHintTextColor(GlassUi.TEXT_MUTED)
        setTextColor(GlassUi.TEXT_PRIMARY)
        textSize = 16f
        inputType = InputType.TYPE_CLASS_NUMBER
        gravity = Gravity.CENTER
        setSingleLine()
        setPadding(0, GlassUi.dp(activity, 10), 0, GlassUi.dp(activity, 10))
    }

    fun openAssistantSettings(context: Context) {
        HideFromRecents.beginExternalResult()
        val actions = listOf(
            Settings.ACTION_VOICE_INPUT_SETTINGS,
            Settings.ACTION_MANAGE_DEFAULT_APPS_SETTINGS
        )
        for (action in actions) {
            try {
                context.startActivity(
                    Intent(action).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                )
                return
            } catch (error: android.content.ActivityNotFoundException) {
                Log.w("ActionDispatcher", "Assistant settings action is unavailable: $action", error)
            } catch (error: SecurityException) {
                Log.w("ActionDispatcher", "Assistant settings action is not accessible: $action", error)
            }
        }
        Toast.makeText(context, R.string.assistant_settings_unavailable, Toast.LENGTH_LONG).show()
    }

    fun selectedActionType(action: String): String = action.substringBefore(':')

    fun selectedActionLabel(action: String): String? {
        val parts = action.split(':', limit = 3)
        if (parts.size != 3 ||
            parts[0] !in setOf(OPEN_SELECTED_APP, OPEN_SELECTED_SHORTCUT)
        ) return null
        return Uri.decode(parts[2]).takeIf { it.isNotBlank() }
    }

    fun encodeSelectedAction(type: String, value: String, label: String): String =
        "$type:${Uri.encode(value)}:${Uri.encode(label)}"

    private fun dispatchSelectedApp(context: Context, action: String) {
        try {
            val value = Uri.decode(action.split(':', limit = 3).getOrNull(1).orEmpty())
            val component = ComponentName.unflattenFromString(value)
                ?: throw IllegalArgumentException("Invalid selected app component")
            FloatingApps.openActionApp(context, component)
        } catch (error: Exception) {
            Log.e("PanelsAssistive", "Unable to open the selected app", error)
            Toast.makeText(context, R.string.panel_item_launch_failed, Toast.LENGTH_SHORT).show()
        }
    }

    private fun dispatchSelectedShortcut(context: Context, action: String) {
        try {
            val value = Uri.decode(action.split(':', limit = 3).getOrNull(1).orEmpty())
            // Gesture/assistant shortcuts get their own freeform switch.
            if (FloatingApps.openShortcut(context, value)) return
            if (LauncherShortcut.isLauncherShortcut(value)) {
                if (LauncherShortcut.launch(context, value)) return
                // The assistant/launcher role was revoked since the shortcut
                // was saved: open the app instead of failing silently.
                val packageName = LauncherShortcut.decode(value)?.first
                    ?: throw IllegalArgumentException("Invalid launcher shortcut")
                val fallback = context.packageManager.getLaunchIntentForPackage(packageName)
                    ?: throw IllegalArgumentException("Shortcut host unavailable")
                context.startActivity(fallback.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                Toast.makeText(
                    context,
                    R.string.shortcut_launch_fallback_hint,
                    Toast.LENGTH_LONG
                ).show()
                return
            }
            context.startActivity(
                Intent.parseUri(value, 0).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            )
        } catch (error: Exception) {
            Log.e("PanelsAssistive", "Unable to open the selected shortcut", error)
            Toast.makeText(
                context,
                R.string.shortcut_launch_fallback_hint,
                Toast.LENGTH_LONG
            ).show()
        }
    }

    fun dispatch(context: Context, action: String) {
        performHapticFeedback(context)
        if (action.startsWith("$OPEN_SELECTED_APP:")) {
            dispatchSelectedApp(context, action)
            return
        }
        if (action.startsWith("$OPEN_SELECTED_SHORTCUT:")) {
            dispatchSelectedShortcut(context, action)
            return
        }
        if (action.startsWith("$HIDE_FLOAT_BALL:")) {
            val minutes = hideBallMinutes(action)
            if (minutes > 0) FloatBallService.hideFor(context, minutes)
            return
        }
        rotationMode(action)?.let { mode ->
            RotationController.toggle(context, mode)
            return
        }
        when (action) {
            NONE -> Unit
            WIDGET_POPUP -> {
                if (AppPrefs.widgetPopupEnabled(context)) {
                    FloatBallService.start(context, FloatBallService.ACTION_SHOW_POPUP)
                } else {
                    Toast.makeText(context, R.string.widget_popup_disabled, Toast.LENGTH_SHORT).show()
                }
            }
            EXPANSION_PANEL ->
                FloatBallService.start(context, FloatBallService.ACTION_SHOW_EXPANSION_PANEL)
            BRIGHTNESS_SLIDER ->
                FloatBallService.start(context, FloatBallService.ACTION_SHOW_BRIGHTNESS_SLIDER)
            MEDIA_VOLUME -> {
                val audioManager = context.getSystemService(AudioManager::class.java)
                audioManager?.adjustStreamVolume(
                    AudioManager.STREAM_MUSIC,
                    AudioManager.ADJUST_SAME,
                    AudioManager.FLAG_SHOW_UI
                )
            }
            FLASHLIGHT -> FloatBallService.toggleFlashlight(context)
            AUTO_ROTATION -> {
                if (!Settings.System.canWrite(context)) {
                    context.startActivity(
                        Intent(Settings.ACTION_MANAGE_WRITE_SETTINGS)
                            .setData(android.net.Uri.parse("package:${context.packageName}"))
                            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    )
                } else {
                    try {
                        val enabled = Settings.System.getInt(
                            context.contentResolver,
                            Settings.System.ACCELEROMETER_ROTATION,
                            0
                        ) == 1
                        val saved = Settings.System.putInt(
                            context.contentResolver,
                            Settings.System.ACCELEROMETER_ROTATION,
                            if (enabled) 0 else 1
                        )
                        if (!saved) {
                            Toast.makeText(
                                context,
                                R.string.auto_rotation_permission_required,
                                Toast.LENGTH_LONG
                            ).show()
                        }
                    } catch (error: SecurityException) {
                        Log.e("PanelsAssistive", "Unable to toggle auto-rotation", error)
                        Toast.makeText(context, R.string.auto_rotation_permission_required, Toast.LENGTH_LONG).show()
                    }
                }
            }
            CIRCLE_SEARCH -> CircleSearch.trigger(context)
            KEEP_SCREEN_ON -> toggleKeepScreenOn(context)
            ROTATION_360 -> RotationController.trigger(context)
            TOGGLE_FLOAT_BALL -> {
                if (FloatBallService.running && AppPrefs.floatBallEnabled(context)) {
                    FloatBallService.stop(context)
                } else {
                    FloatBallService.start(context)
                }
            }
            NAV_BACK -> performAccessibilityAction(context, AccessibilityService.GLOBAL_ACTION_BACK)
            NAV_RECENTS -> performAccessibilityAction(context, AccessibilityService.GLOBAL_ACTION_RECENTS)
            NAV_HOME -> performAccessibilityAction(context, AccessibilityService.GLOBAL_ACTION_HOME)
            CALL_ASSISTANT -> context.startActivity(
                Intent(Intent.ACTION_ASSIST).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            )
            OPEN_ASSISTANT_SETTINGS -> openAssistantSettings(context)
            BACKGROUND_RECORDING -> BackgroundRecordingService.requestStart(context)
            NOTIFICATION_PANEL -> {
                performAccessibilityAction(context, AccessibilityService.GLOBAL_ACTION_NOTIFICATIONS)
            }
            ACCESSIBILITY_SETTINGS -> openAccessibilitySettings(context)
            OPEN_APP -> context.startActivity(
                Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            )
        }
    }

    /**
     * Keep-screen-on: raises SCREEN_OFF_TIMEOUT to the maximum and restores the
     * saved timeout when turned off. Shared by gestures, assistant, quick tiles
     * and the expansion-panel buttons.
     */
    fun toggleKeepScreenOn(context: Context) {
        if (!Settings.System.canWrite(context)) {
            context.startActivity(
                Intent(Settings.ACTION_MANAGE_WRITE_SETTINGS)
                    .setData(android.net.Uri.parse("package:${context.packageName}"))
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            )
            return
        }
        try {
            if (AppPrefs.keepScreenOn(context)) {
                Settings.System.putInt(
                    context.contentResolver,
                    Settings.System.SCREEN_OFF_TIMEOUT,
                    AppPrefs.keepScreenOnTimeout(context)
                )
                AppPrefs.setKeepScreenOn(context, false)
            } else {
                val previous = Settings.System.getInt(
                    context.contentResolver, Settings.System.SCREEN_OFF_TIMEOUT, 60000
                ).takeIf { it in 15000..1800000 } ?: 60000
                AppPrefs.setKeepScreenOnTimeout(context, previous)
                Settings.System.putInt(
                    context.contentResolver, Settings.System.SCREEN_OFF_TIMEOUT, Int.MAX_VALUE
                )
                AppPrefs.setKeepScreenOn(context, true)
            }
        } catch (error: Exception) {
            Log.e("PanelsAssistive", "Unable to toggle keep-screen-on", error)
            Toast.makeText(context, R.string.keep_screen_on_failed, Toast.LENGTH_SHORT).show()
        }
    }

    fun openAccessibilitySettings(context: Context) {
        HideFromRecents.beginExternalResult()
        context.startActivity(
            Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        )
    }

    private fun performAccessibilityAction(context: Context, globalAction: Int) {
        if (!AccessibilityActionService.performGlobalAction(globalAction)) {
            Toast.makeText(
                context,
                context.getString(R.string.enable_accessibility_for_action),
                Toast.LENGTH_LONG
            ).show()
            openAccessibilitySettings(context)
        }
    }

    fun performHapticFeedback(context: Context) {
        if (!AppPrefs.hapticsEnabled(context)) return
        val vibrator = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            context.getSystemService(VibratorManager::class.java)?.defaultVibrator
        } else {
            @Suppress("DEPRECATION")
            context.getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator
        } ?: return
        if (!vibrator.hasVibrator()) return
        val strength = AppPrefs.hapticStrength(context)
        val duration = 20L + strength / 5L
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            vibrator.vibrate(
                VibrationEffect.createOneShot(
                    duration,
                    (strength * 255 / 100).coerceIn(1, 255)
                )
            )
        } else {
            @Suppress("DEPRECATION")
            vibrator.vibrate(duration)
        }
    }
}

/**
 * Screen-orientation controller shared by every action trigger (float ball,
 * assistant replacement, gestures and the quick-settings tile).
 *
 * Fixed directions are forced with the same trick Modern Rotation Control uses:
 * a zero-size, non-touchable TYPE_APPLICATION_OVERLAY window whose
 * screenOrientation becomes the display orientation for every window beneath
 * it. That needs only SYSTEM_ALERT_WINDOW - no Shizuku and no accessibility -
 * and it overrides launchers and apps that lock their own orientation.
 * "Xoay 360" simply drops the window and hands rotation back to the sensor.
 *
 * If the ROM ignores that window and the user enabled the optional Shizuku
 * fallback in Advanced settings, one `wm user-rotation lock` shell command is
 * sent as a second attempt. The original accelerometer/user pair is captured
 * before the first lock so the next trigger can restore it exactly.
 *
 * Every tap opens the picker, with the remembered mode highlighted; tapping
 * again while a mode is forced releases it, so the action toggles on/off.
 */
object RotationController {
    const val MODE_LANDSCAPE = "landscape"
    const val MODE_PORTRAIT = "portrait"
    const val MODE_REVERSE_LANDSCAPE = "reverse_landscape"
    const val MODE_REVERSE_PORTRAIT = "reverse_portrait"
    const val MODE_FULL = "full"

    /** Guard window kept alive while a fixed direction is forced. */
    private var forcedView: View? = null
    private var forcedWindowManager: WindowManager? = null

    class Option internal constructor(
        val mode: String,
        val label: String,
        val glyph: String,
        /** Surface rotation locked for fixed modes; null means "leave it to the sensor". */
        val rotation: Int?,
        /** ActivityInfo orientation carried by the guard overlay window. */
        val orientation: Int
    )

    // Reverse variants carry a rotation arrow so "screen turned over" is obvious.
    fun options(context: Context): List<Option> = listOf(
        Option(MODE_LANDSCAPE, context.getString(R.string.rotation_landscape),
            "rotate-cw", Surface.ROTATION_90, ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE),
        Option(MODE_PORTRAIT, context.getString(R.string.rotation_portrait),
            "rectangle-vertical", Surface.ROTATION_0, ActivityInfo.SCREEN_ORIENTATION_PORTRAIT),
        Option(MODE_REVERSE_LANDSCAPE, context.getString(R.string.rotation_reverse_landscape),
            "rotate-ccw", Surface.ROTATION_270, ActivityInfo.SCREEN_ORIENTATION_REVERSE_LANDSCAPE),
        Option(MODE_REVERSE_PORTRAIT, context.getString(R.string.rotation_reverse_portrait),
            "rotate-ccw-square", Surface.ROTATION_180, ActivityInfo.SCREEN_ORIENTATION_REVERSE_PORTRAIT),
        Option(MODE_FULL, context.getString(R.string.rotation_full_sensor),
            "refresh-cw", null, ActivityInfo.SCREEN_ORIENTATION_FULL_SENSOR)
    )

    fun label(context: Context, mode: String?): String? =
        options(context).firstOrNull { it.mode == mode }?.label

    /** Runs one fixed mode as its own action; triggering it again releases it. */
    fun toggle(context: Context, mode: String) {
        if (AppPrefs.rotationForcedMode(context) == mode) {
            forceOff(context)
        } else {
            applyMode(context, mode)
        }
    }

    /** Entry point for every trigger: toggle off, otherwise open the menu. */
    fun trigger(context: Context) {
        if (AppPrefs.rotationForcedMode(context) != null) {
            forceOff(context)
            return
        }
        if (!Settings.canDrawOverlays(context)) {
            guideOverlay(context)
            return
        }
        val current = AppPrefs.rotationLastMode(context) ?: currentMode(context)
        GlassDialogs.showOverlay(
            context = context,
            title = context.getString(R.string.rotation_menu_title),
            items = options(context).map { option ->
                GlassDialogs.Item(
                    id = option.mode,
                    label = option.label,
                    glyph = option.glyph,
                    selected = option.mode == current
                )
            },
            subtitle = context.getString(R.string.rotation_menu_hint),
            windowType = overlayWindowType(),
            searchable = false
        ) { item -> applyMode(context, item.id) }
    }

    /** Mirrors the device's current rotation into one of the five menu entries. */
    private fun currentMode(context: Context): String? = runCatching {
        val resolver = context.contentResolver
        val auto = Settings.System.getInt(resolver, Settings.System.ACCELEROMETER_ROTATION, 0) == 1
        if (auto) {
            MODE_FULL
        } else {
            when (Settings.System.getInt(resolver, Settings.System.USER_ROTATION, Surface.ROTATION_0)) {
                Surface.ROTATION_90 -> MODE_LANDSCAPE
                Surface.ROTATION_180 -> MODE_REVERSE_PORTRAIT
                Surface.ROTATION_270 -> MODE_REVERSE_LANDSCAPE
                else -> MODE_PORTRAIT
            }
        }
    }.getOrNull()

    /** Applies a mode right away. */
    fun applyMode(context: Context, mode: String) {
        val option = options(context).firstOrNull { it.mode == mode } ?: return
        if (AppPrefs.rotationForcedMode(context) == null) captureOriginal(context)
        if (option.rotation == null) {
            // "Auto": drop the guard window and hand rotation back to the sensor.
            removeGuardWindow()
            if (!Settings.System.canWrite(context)) {
                guideWriteSettings(context)
                return
            }
            writeInt(context, Settings.System.ACCELEROMETER_ROTATION, 1)
        } else {
            if (!Settings.canDrawOverlays(context)) {
                guideOverlay(context)
                return
            }
            showGuardWindow(context, option.orientation)
            // Mirror Modern Rotation Control: keep the sensor flag on while the
            // guard window dictates the display orientation.
            if (Settings.System.canWrite(context)) {
                val reversePortrait = option.rotation == Surface.ROTATION_180
                writeInt(
                    context,
                    Settings.System.ACCELEROMETER_ROTATION,
                    if (reversePortrait) 0 else 1
                )
                // Many ROMs filter 180° out of overlay orientation requests while
                // the sensor is free, so lock the user rotation as a second channel.
                if (reversePortrait) {
                    writeInt(context, Settings.System.USER_ROTATION, Surface.ROTATION_180)
                }
            }
        }
        AppPrefs.setRotationForcedMode(context, mode)
        AppPrefs.setRotationLastMode(context, mode)
        Toast.makeText(context, option.label, Toast.LENGTH_SHORT).show()
    }

    /** Releases the forced orientation and puts back the captured rotation pair. */
    fun forceOff(context: Context) {
        removeGuardWindow()
        val auto = AppPrefs.rotationOriginalAuto(context)
        val user = AppPrefs.rotationOriginalUser(context)
        if (Settings.System.canWrite(context)) {
            runCatching {
                if (auto >= 0) {
                    Settings.System.putInt(context.contentResolver, Settings.System.ACCELEROMETER_ROTATION, auto)
                }
                if (user >= 0) {
                    Settings.System.putInt(context.contentResolver, Settings.System.USER_ROTATION, user)
                }
            }
        }
        // Undo everything the guard window changed; nothing else to release.
        AppPrefs.setRotationForcedMode(context, null)
        AppPrefs.clearRotationOriginal(context)
        Toast.makeText(context, R.string.rotation_restored, Toast.LENGTH_SHORT).show()
    }

    private fun captureOriginal(context: Context) {
        val resolver = context.contentResolver
        AppPrefs.setRotationOriginal(
            context,
            runCatching {
                Settings.System.getInt(resolver, Settings.System.ACCELEROMETER_ROTATION, 0)
            }.getOrDefault(0),
            runCatching {
                Settings.System.getInt(resolver, Settings.System.USER_ROTATION, -1)
            }.getOrDefault(-1)
        )
    }

    /**
     * Zero-size, non-focusable overlay whose screenOrientation becomes the
     * display orientation for every window beneath it - the "guard" window of
     * Modern Rotation Control. Works for launchers and orientation-locked apps
     * and needs only SYSTEM_ALERT_WINDOW.
     */
    private fun showGuardWindow(context: Context, screenOrientation: Int) {
        val app = context.applicationContext
        val manager = forcedWindowManager
            ?: (app.getSystemService(Context.WINDOW_SERVICE) as WindowManager)
                .also { forcedWindowManager = it }
        val params = WindowManager.LayoutParams(
            0,
            0,
            overlayWindowType(),
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE,
            PixelFormat.TRANSPARENT
        ).apply {
            gravity = Gravity.TOP
            this.screenOrientation = screenOrientation
        }
        val view = forcedView
        if (view == null) {
            val created = View(app)
            if (runCatching { manager.addView(created, params) }.isSuccess) forcedView = created
        } else {
            runCatching { manager.updateViewLayout(view, params) }
        }
    }

    private fun removeGuardWindow() {
        val view = forcedView ?: return
        runCatching { forcedWindowManager?.removeView(view) }
        forcedView = null
        forcedWindowManager = null
    }

    private fun writeInt(context: Context, key: String, value: Int): Boolean =
        runCatching { Settings.System.putInt(context.contentResolver, key, value) }
            .getOrDefault(false)

    private fun guideOverlay(context: Context) {
        Toast.makeText(context, R.string.rotation_overlay_required, Toast.LENGTH_LONG).show()
        HideFromRecents.beginExternalResult()
        context.startActivity(
            Intent(
                Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                Uri.parse("package:${context.packageName}")
            ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        )
    }

    private fun guideWriteSettings(context: Context) {
        Toast.makeText(context, R.string.rotation_write_settings_required, Toast.LENGTH_LONG).show()
        HideFromRecents.beginExternalResult()
        context.startActivity(
            Intent(Settings.ACTION_MANAGE_WRITE_SETTINGS)
                .setData(Uri.parse("package:${context.packageName}"))
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        )
    }

    /** The menu is hosted by an overlay window so it works without an activity. */
    private fun overlayWindowType(): Int =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        } else {
            @Suppress("DEPRECATION")
            WindowManager.LayoutParams.TYPE_PHONE
        }
}

/**
 * Chrome's "Thẻ mới"/"Thẻ ẩn danh mới", Cốc Cốc's private tab and similar
 * entries are dynamic shortcuts: Android hides both their intent and their
 * existence from ordinary apps. Only the default launcher or the active
 * voice-interaction service (Panels registers one) may list and start them
 * through LauncherApps. Saved entries therefore carry a launcher-shortcut URI
 * instead of a serialized intent.
 */
object LauncherShortcut {
    private const val PREFIX = "panels-launcher-shortcut://"
    private const val ANDROID_NS = "http://schemas.android.com/apk/res/android"
    private const val SHORTCUTS_META_DATA = "android.app.shortcuts"

    fun isLauncherShortcut(value: String?): Boolean = value?.startsWith(PREFIX) == true

    fun encode(packageName: String, shortcutId: String, intentValue: String? = null): String {
        val base = PREFIX + Uri.encode(packageName) + "/" + Uri.encode(shortcutId)
        if (intentValue.isNullOrEmpty()) return base
        return base + "#" + Uri.encode(intentValue)
    }

    fun decode(value: String): Pair<String, String>? = parts(value)?.let { it.first to it.second }

    private fun parts(value: String): Triple<String, String, String?>? {
        if (!isLauncherShortcut(value)) return null
        var rest = value.substring(PREFIX.length)
        var intent: String? = null
        val hash = rest.indexOf('#')
        if (hash >= 0) {
            intent = Uri.decode(rest.substring(hash + 1)).ifEmpty { null }
            rest = rest.substring(0, hash)
        }
        val slash = rest.indexOf('/')
        if (slash <= 0) return null
        val packageName = Uri.decode(rest.substring(0, slash))
        val shortcutId = Uri.decode(rest.substring(slash + 1))
        if (packageName.isEmpty() || shortcutId.isEmpty()) return null
        return Triple(packageName, shortcutId, intent)
    }

    /** Intent captured while the shortcut was listed, if the ROM leaked it. */
    fun storedIntent(value: String): String? = parts(value)?.third

    private fun launcherApps(context: Context): LauncherApps? =
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) null
        else context.getSystemService(LauncherApps::class.java)

    /** True while Panels is the default launcher or the current assistant. */
    fun hasAccess(context: Context): Boolean = runCatching {
        launcherApps(context)?.hasShortcutHostPermission() == true
    }.getOrDefault(false)

    fun launch(context: Context, value: String): Boolean {
        val (packageName, shortcutId) = decode(value) ?: return false
        val service = launcherApps(context)
        val user = Process.myUserHandle()
        if (service != null) {
            val started = runCatching {
                service.startShortcut(packageName, shortcutId, null, null, user)
                true
            }.getOrDefault(false)
            if (started) return true
            // Shortcuts carrying private extras (VSTools' PI config…) make some
            // ROMs throw from the id-based call but honour the info-based one.
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                val info = findInfo(context, packageName, shortcutId)
                if (info != null) {
                    val delivered = runCatching {
                        service.startShortcut(info, null, null)
                        true
                    }.getOrDefault(false)
                    if (delivered) return true
                }
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                val delivered = runCatching {
                    val pending = service.getShortcutIntent(packageName, shortcutId, null, user)
                    pending?.send()
                    pending != null
                }.getOrDefault(false)
                if (delivered) return true
            }
        }
        // Last resort: the intent captured when the shortcut was listed.
        val stored = storedIntent(value) ?: return false
        return runCatching {
            val intent = Intent.parseUri(stored, 0).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            context.startActivity(intent)
            true
        }.getOrDefault(false)
    }

    /**
     * Starts the shortcut with ActivityOptions in the bundle so the platform
     * can place it in a freeform window. Falls back to the info-based call.
     */
    fun launchWithOptions(context: Context, value: String, options: Bundle): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return false
        val (packageName, shortcutId) = decode(value) ?: return false
        val service = launcherApps(context) ?: return false
        val user = Process.myUserHandle()
        val started = runCatching {
            service.startShortcut(packageName, shortcutId, null, options, user)
            true
        }.getOrDefault(false)
        if (started) return true
        val info = findInfo(context, packageName, shortcutId) ?: return false
        return runCatching {
            service.startShortcut(info, null, options)
            true
        }.getOrDefault(false)
    }

    /** Manifest, dynamic and pinned shortcuts of every launcher app. */
    fun queryAll(context: Context): List<ShortcutInfo> {
        if (!hasAccess(context)) return emptyList()
        val service = launcherApps(context) ?: return emptyList()
        val query = LauncherApps.ShortcutQuery().apply {
            setQueryFlags(
                LauncherApps.ShortcutQuery.FLAG_MATCH_MANIFEST or
                    LauncherApps.ShortcutQuery.FLAG_MATCH_DYNAMIC or
                    LauncherApps.ShortcutQuery.FLAG_MATCH_PINNED
            )
        }
        return runCatching {
            service.getShortcuts(query, Process.myUserHandle())
        }.getOrNull() ?: emptyList()
    }

    /**
     * A host query only returns this app's own shortcuts on most ROMs, so the
     * picker also asks package by package. Denied packages simply answer null.
     */
    fun queryPackage(context: Context, packageName: String): List<ShortcutInfo> {
        if (!hasAccess(context)) return emptyList()
        val service = launcherApps(context) ?: return emptyList()
        val query = LauncherApps.ShortcutQuery().apply {
            setPackage(packageName)
            setQueryFlags(
                LauncherApps.ShortcutQuery.FLAG_MATCH_MANIFEST or
                    LauncherApps.ShortcutQuery.FLAG_MATCH_DYNAMIC or
                    LauncherApps.ShortcutQuery.FLAG_MATCH_PINNED
            )
        }
        return runCatching {
            service.getShortcuts(query, Process.myUserHandle())
        }.getOrNull() ?: emptyList()
    }

    private val infoCache = HashMap<String, List<ShortcutInfo>>()
    private val bitmapCache = HashMap<String, Bitmap>()

    /** Drops cached shortcut info/artwork after the launcher role changes. */
    @Synchronized
    fun invalidateCache() {
        infoCache.clear()
        bitmapCache.clear()
    }

    @Synchronized
    private fun shortcutsOf(context: Context, packageName: String): List<ShortcutInfo> =
        infoCache.getOrPut(packageName) { queryPackage(context, packageName) }

    private fun findInfo(context: Context, packageName: String, shortcutId: String): ShortcutInfo? =
        shortcutsOf(context, packageName).firstOrNull { it.id == shortcutId }

    /**
     * The shortcut's own artwork with the app icon shrunk into the bottom
     * right corner. Artwork comes from LauncherApps while Panels holds the
     * launcher/assistant role and otherwise from the host app's shortcuts
     * XML, so shortcut tiles never degrade to the plain app icon. The badge
     * follows the active icon pack like every other app icon in the app.
     */
    @Synchronized
    fun shortcutIcon(context: Context, value: String, sizePx: Int = 128): Drawable? {
        val size = sizePx.coerceIn(32, 512)
        if (isLauncherShortcut(value)) {
            val (packageName, shortcutId) = decode(value) ?: return null
            val appIcon = runCatching {
                context.packageManager.getApplicationIcon(packageName)
            }.getOrNull()
            val key = "shortcut|$packageName|$shortcutId|$size|" +
                AppPrefs.iconPackPackage(context) + "|" + AppPrefs.iconPackEnabled(context)
            bitmapCache[key]?.let { return BitmapDrawable(context.resources, it) }
            val artwork = shortcutArtwork(context, packageName, shortcutId)
            if (artwork == null || appIcon == null) return artwork ?: appIcon
            val badged = badged(context, artwork, appIcon, packageName, size)
            bitmapCache[key] = badged
            return BitmapDrawable(context.resources, badged)
        }
        return runCatching {
            Intent.parseUri(value, 0).resolveActivity(context.packageManager)
                ?.let { context.packageManager.getActivityIcon(it) }
        }.getOrNull()
    }

    private fun shortcutArtwork(context: Context, packageName: String, shortcutId: String): Drawable? =
        hostedArtwork(context, packageName, shortcutId)
            ?: xmlArtwork(context, packageName, shortcutId)

    private fun hostedArtwork(context: Context, packageName: String, shortcutId: String): Drawable? {
        var info = findInfo(context, packageName, shortcutId)
        if (info == null && hasAccess(context)) {
            // A cache filled before the launcher role was granted would keep
            // falling back to the app icon, so ask the system again once.
            infoCache.remove(packageName)
            info = findInfo(context, packageName, shortcutId)
        }
        val shortcut = info ?: return null
        return runCatching {
            launcherApps(context)?.getShortcutIconDrawable(
                shortcut,
                context.resources.displayMetrics.densityDpi
            )
        }.getOrNull()
    }

    /** android:icon of the matching <shortcut> in the host app's XML. */
    private fun xmlArtwork(context: Context, packageName: String, shortcutId: String): Drawable? {
        val manager = context.packageManager
        val info = runCatching {
            manager.getPackageInfo(
                packageName,
                PackageManager.GET_ACTIVITIES or PackageManager.GET_META_DATA
            )
        }.getOrNull() ?: return null
        val appInfo = info.applicationInfo ?: return null
        val resources = runCatching {
            manager.getResourcesForApplication(appInfo)
        }.getOrNull() ?: return null
        val resourceIds = LinkedHashSet<Int>()
        appInfo.metaData?.getInt(SHORTCUTS_META_DATA)?.takeIf { it != 0 }?.let { resourceIds += it }
        info.activities?.forEach { activity ->
            activity.metaData?.getInt(SHORTCUTS_META_DATA)?.takeIf { it != 0 }
                ?.let { resourceIds += it }
        }
        resourceIds.forEach { resourceId ->
            xmlShortcutIcon(resources, resourceId, shortcutId)?.let { return it }
        }
        return null
    }

    private fun xmlShortcutIcon(
        resources: Resources,
        resourceId: Int,
        shortcutId: String
    ): Drawable? {
        val parser = runCatching { resources.getXml(resourceId) }.getOrNull() ?: return null
        try {
            var currentId: String? = null
            var iconId = 0
            while (parser.next() != XmlPullParser.END_DOCUMENT) {
                when (parser.eventType) {
                    XmlPullParser.START_TAG -> if (parser.name == "shortcut") {
                        currentId = parser.getAttributeValue(ANDROID_NS, "shortcutId")
                        iconId = parser.getAttributeResourceValue(ANDROID_NS, "icon", 0)
                    }
                    XmlPullParser.END_TAG -> if (parser.name == "shortcut") {
                        if (currentId == shortcutId && iconId != 0) {
                            return runCatching {
                                ResourcesCompat.getDrawable(resources, iconId, null)
                            }.getOrNull()
                        }
                    }
                }
            }
        } catch (_: Exception) {
        } finally {
            runCatching { parser.close() }
        }
        return null
    }

    private fun badged(
        context: Context,
        artwork: Drawable,
        appIcon: Drawable,
        packageName: String,
        size: Int
    ): Bitmap {
        val out = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(out)
        val inset = (size * 0.02f).toInt()
        artwork.setBounds(inset, inset, size - inset, size - inset)
        artwork.draw(canvas)
        // Badge about a third of the tile, tucked into the bottom-right
        // corner like the launcher's own shortcut artwork. No backing plate:
        // a white disc showed through every icon pack.
        val badge = (size * 0.36f).toInt().coerceAtLeast(12)
        val margin = size * 0.01f
        val center = size - badge / 2f - margin
        val packed = IconPacks.resolve(
            context,
            PanelItemType.APP,
            appComponent(context, packageName),
            appIcon,
            badge
        ) ?: appIcon
        val inner = (badge * 0.92f).toInt()
        val start = (center - inner / 2f).toInt()
        packed.setBounds(start, start, start + inner, start + inner)
        packed.draw(canvas)
        return out
    }

    private fun appComponent(context: Context, packageName: String): String {
        runCatching { context.packageManager.getLaunchIntentForPackage(packageName) }
            .getOrNull()?.component?.let { return it.flattenToString() }
        return runCatching {
            context.packageManager
                .queryIntentActivities(
                    Intent(Intent.ACTION_MAIN)
                        .addCategory(Intent.CATEGORY_LAUNCHER)
                        .setPackage(packageName),
                    0
                )
                .firstOrNull()
                ?.activityInfo
                ?.let { ComponentName(it.packageName, it.name).flattenToString() }
        }.getOrNull() ?: packageName
    }
}

/** Opens the system photo picker with gallery and content-provider fallbacks. */
object ImagePicker {
    fun start(
        activity: Activity,
        requestCode: Int,
        multiple: Boolean = false,
        mime: String = "image/*"
    ): Boolean {
        // Same candidate order as v2.1, which resolved fine on ROMs whose
        // photo picker ignores the extras or returns nothing.
        val photoPicker = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            Intent(MediaStore.ACTION_PICK_IMAGES).apply {
                type = mime
                if (multiple) {
                    putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true)
                    runCatching {
                        putExtra(
                            MediaStore.EXTRA_PICK_IMAGES_MAX,
                            MediaStore.getPickImagesMaxLimit()
                        )
                    }
                }
            }
        } else {
            null
        }
        val multiplePicker = Intent(Intent.ACTION_GET_CONTENT)
            .addCategory(Intent.CATEGORY_OPENABLE)
            .setType(mime)
            .putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true)
        val singlePicker = Intent(Intent.ACTION_PICK, MediaStore.Images.Media.EXTERNAL_CONTENT_URI)
            .apply { if (mime != "image/*") type = mime }
        val fallback = if (multiple) multiplePicker else singlePicker
        val resolved = listOfNotNull(photoPicker, fallback, multiplePicker)
            .firstOrNull { it.resolveActivity(activity.packageManager) != null }
            ?: multiplePicker
        HideFromRecents.beginExternalResult()
        val candidates = listOf(resolved, multiplePicker, singlePicker).distinct()
        candidates.forEach { intent ->
            try {
                activity.startActivityForResult(intent, requestCode)
                return true
            } catch (_: android.content.ActivityNotFoundException) {
            } catch (_: SecurityException) {
            }
        }
        HideFromRecents.endExternalResult()
        return false
    }
}

/**
 * Copies picked pictures into app storage. Picker URIs are only readable
 * while the granting task lives, so a stored URI alone loses the icon once
 * the settings task is removed from Recents.
 */
object FloatBallIconFiles {
    private const val DIR = "float_ball_icons"

    fun importStatic(context: Context, uris: List<Uri>): List<String> {
        val dir = directory(context)
        val stamp = System.currentTimeMillis()
        val saved = uris.mapIndexedNotNull { index, uri ->
            copy(context, uri, dir, "static-$stamp-$index")
        }
        if (saved.isNotEmpty()) prune(dir, saved, "static-")
        return saved
    }

    fun importGif(context: Context, uri: Uri): String? {
        val dir = directory(context)
        val saved = copy(context, uri, dir, "gif-" + System.currentTimeMillis())
        if (saved != null) prune(dir, listOf(saved), "gif-")
        return saved
    }

    private fun directory(context: Context): File =
        File(context.filesDir, DIR).apply { mkdirs() }

    private fun copy(context: Context, uri: Uri, dir: File, name: String): String? =
        runCatching {
            val file = File(dir, name)
            context.contentResolver.openInputStream(uri)?.use { input ->
                file.outputStream().use { output -> input.copyTo(output) }
            } ?: return@runCatching null
            if (file.length() == 0L) {
                file.delete()
                null
            } else {
                androidx.core.content.FileProvider.getUriForFile(
                    context,
                    context.packageName + ".files",
                    file
                ).toString()
            }
        }.getOrNull()

    private fun prune(dir: File, keep: List<String>, prefix: String) {
        val names = keep.mapNotNull { Uri.parse(it).lastPathSegment }.toSet()
        dir.listFiles()?.forEach { file ->
            if (file.name.startsWith(prefix) && file.name !in names) file.delete()
        }
    }
}

/** Applies a float-ball picker result, then reports which mode to crop. */
object FloatBallIconImport {
    fun apply(context: Context, data: Intent?, gif: Boolean): AppPrefs.FloatBallIconMode? {
        try {
            val uris = buildList {
                data?.data?.let(::add)
                data?.clipData?.let { clip ->
                    for (index in 0 until clip.itemCount) add(clip.getItemAt(index).uri)
                }
            }.distinct()
            if (uris.isEmpty()) return null
            uris.forEach { uri ->
                runCatching {
                    context.contentResolver.takePersistableUriPermission(
                        uri,
                        Intent.FLAG_GRANT_READ_URI_PERMISSION
                    )
                }
            }
            if (gif) {
                // Like v2.1, trust the picker's GIF tab instead of rejecting
                // picks some ROM galleries cannot type reliably.
                val uri = uris.firstOrNull() ?: return null
                val saved = FloatBallIconFiles.importGif(context, uri) ?: uri.toString()
                AppPrefs.setFloatBallGifUri(context, saved)
                AppPrefs.setFloatBallGifPlayEnabled(context, false)
                return AppPrefs.FloatBallIconMode.GIF
            }
            val images = uris.filterNot { isGif(context, it) }
            if (images.isEmpty()) {
                Toast.makeText(context, R.string.gif_choose_from_gif_tab, Toast.LENGTH_SHORT).show()
                return null
            }
            val saved = FloatBallIconFiles.importStatic(context, images)
            // Copying into app storage is an upgrade; the picker URI still
            // works for this session, so never fail the pick over it.
            AppPrefs.setFloatBallStaticUris(
                context,
                saved.ifEmpty { images.map(Uri::toString) }
            )
            AppPrefs.setFloatBallSlideshowEnabled(context, false)
            return AppPrefs.FloatBallIconMode.STATIC
        } catch (error: Exception) {
            Log.e("FloatBallIconImport", "Unable to import the picked media", error)
            Toast.makeText(context, R.string.icon_permission_failed, Toast.LENGTH_LONG).show()
            return null
        }
    }

    /** Some galleries omit the MIME type, so the GIF header is checked too. */
    private fun isGif(context: Context, uri: Uri): Boolean {
        val type = runCatching { context.contentResolver.getType(uri) }.getOrNull()
        if (type?.equals("image/gif", ignoreCase = true) == true) return true
        if (uri.toString().lowercase().substringBefore('?').endsWith(".gif")) return true
        return runCatching {
            context.contentResolver.openInputStream(uri)?.use { input ->
                val head = ByteArray(6)
                var read = 0
                while (read < head.size) {
                    val step = input.read(head, read, head.size - read)
                    if (step <= 0) break
                    read += step
                }
                read == 6 &&
                    head[0] == 'G'.code.toByte() && head[1] == 'I'.code.toByte() &&
                    head[2] == 'F'.code.toByte() && head[3] == '8'.code.toByte() &&
                    (head[4] == '7'.code.toByte() || head[4] == '9'.code.toByte()) &&
                    head[5] == 'a'.code.toByte()
            } ?: false
        }.getOrDefault(false)
    }
}

class AccessibilityActionService : AccessibilityService() {
    override fun onServiceConnected() {
        activeService = this
        PanelsAccessibilityEnvironment.attach(this)
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event != null) PanelsAccessibilityEnvironment.onEvent(this, event)
    }

    override fun onInterrupt() = Unit

    override fun onDestroy() {
        PanelsAccessibilityEnvironment.detach(this)
        if (activeService === this) activeService = null
        super.onDestroy()
    }

    companion object {
        @Volatile
        private var activeService: AccessibilityActionService? = null

        fun performGlobalAction(action: Int): Boolean =
            activeService?.performGlobalAction(action) == true

        fun isEnabled(context: Context): Boolean {
            val enabledServices = Settings.Secure.getString(
                context.contentResolver,
                Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
            ) ?: return false
            val expected = ComponentName(context, AccessibilityActionService::class.java)
                .flattenToString()
            val splitter = TextUtils.SimpleStringSplitter(':')
            splitter.setString(enabledServices)
            while (splitter.hasNext()) {
                if (splitter.next().equals(expected, ignoreCase = true)) return true
            }
            return false
        }

        /**
         * Grabs one frame so a panel can paint its own blurred backdrop on ROMs
         * that never composite window blur (Tecno/HiOS, Galaxy A/F). Returns
         * null when the service is off, the API is too old, or the screen is
         * protected; callers then keep the denser glass.
         */
        fun captureScreen(callback: (android.graphics.Bitmap?) -> Unit) {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) {
                callback(null)
                return
            }
            val service = activeService
            if (service == null) {
                callback(null)
                return
            }
            val delivered = java.util.concurrent.atomic.AtomicBoolean(false)
            fun finish(frame: android.graphics.Bitmap?) {
                if (delivered.compareAndSet(false, true)) callback(frame)
            }
            runCatching {
                service.takeScreenshot(
                    android.view.Display.DEFAULT_DISPLAY,
                    service.mainExecutor,
                    object : android.accessibilityservice.AccessibilityService.TakeScreenshotCallback {
                        override fun onSuccess(
                            result: android.accessibilityservice.AccessibilityService.ScreenshotResult
                        ) {
                            val frame = runCatching {
                                android.graphics.Bitmap.wrapHardwareBuffer(
                                    result.hardwareBuffer,
                                    result.colorSpace
                                )?.copy(android.graphics.Bitmap.Config.ARGB_8888, false)
                            }.getOrNull()
                            runCatching { result.hardwareBuffer.close() }
                            finish(frame)
                        }

                        override fun onFailure(errorCode: Int) = finish(null)
                    }
                )
            }.onFailure { finish(null) }
        }

    }

}

class PanelsVoiceInteractionService : VoiceInteractionService() {
    override fun onReady() {
        super.onReady()
        // Useful when the ROM silently swaps the assistant back to Google.
        Log.i("PanelsAssistant", "VoiceInteractionService bound and ready")
    }
}

class PanelsRecognitionService : RecognitionService() {
    override fun onStartListening(recognizerIntent: Intent, listener: Callback) {
        listener.error(SpeechRecognizer.ERROR_CLIENT)
    }

    override fun onStopListening(listener: Callback) = Unit

    override fun onCancel(listener: Callback) = Unit
}

class PanelsVoiceInteractionSessionService : VoiceInteractionSessionService() {
    override fun onNewSession(args: Bundle?): VoiceInteractionSession =
        PanelsVoiceInteractionSession(this)
}

private class PanelsVoiceInteractionSession(private val appContext: Context) :
    VoiceInteractionSession(appContext) {
    override fun onShow(args: Bundle?, showFlags: Int) {
        super.onShow(args, showFlags)
        Handler(Looper.getMainLooper()).post {
            // A throwing action (for example a foreground-service start that the
            // system refuses) must never crash the session process: a crashed
            // assistant makes the system fall back to Google on later gestures.
            try {
                if (AppPrefs.assistantReplacementEnabled(appContext)) {
                    ActionDispatcher.dispatch(
                        appContext,
                        AppPrefs.assistantReplacementAction(appContext)
                    )
                }
            } catch (error: Exception) {
                Log.e("PanelsAssistant", "Assistant action failed", error)
            } finally {
                hide()
            }
        }
    }
}

/**
 * Tracks the foreground app through the accessibility service so the float
 * ball can follow the blacklist. Everything is event driven: no polling.
 */
object PanelsAccessibilityEnvironment {
    @Volatile
    private var serviceRef: AccessibilityService? = null
    @Volatile
    private var lastEventPackage: String? = null
    @Volatile
    private var blockedPackage: String? = null

    private val listeners = CopyOnWriteArrayList<() -> Unit>()
    private val handler = Handler(Looper.getMainLooper())
    private var scheduled = false

    fun blockedPackage(): String? = blockedPackage

    fun isBlocked(context: Context): Boolean =
        AppPrefs.isBlacklisted(context, blockedPackage)

    fun addListener(listener: () -> Unit) {
        if (listener !in listeners) listeners.add(listener)
    }

    fun removeListener(listener: () -> Unit) {
        listeners.remove(listener)
    }

    fun attach(service: AccessibilityService) {
        serviceRef = service
        refresh(service)
    }

    fun detach(service: AccessibilityService) {
        if (serviceRef === service) serviceRef = null
        if (blockedPackage != null) {
            blockedPackage = null
            notifyListeners()
        }
    }

    fun onEvent(service: AccessibilityService, event: AccessibilityEvent) {
        when (event.eventType) {
            AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED -> {
                event.packageName?.toString()
                    ?.takeIf { it.isNotBlank() }
                    ?.let { lastEventPackage = it }
                scheduleRefresh(service)
            }
            AccessibilityEvent.TYPE_WINDOWS_CHANGED -> scheduleRefresh(service)
        }
    }

    fun onAppsChanged(context: Context) {
        serviceRef?.let(::scheduleRefresh)
    }

    private fun scheduleRefresh(service: AccessibilityService) {
        if (scheduled) return
        scheduled = true
        handler.post {
            scheduled = false
            if (serviceRef === service) refresh(service)
        }
    }

    private fun refresh(service: AccessibilityService) {
        val windows = runCatching { service.windows }.getOrNull().orEmpty()
        var foreground: String? = null
        windows.forEach { window ->
            if (window.type == AccessibilityWindowInfo.TYPE_APPLICATION && window.isFocused) {
                foreground = runCatching { window.root?.packageName?.toString() }.getOrNull()
            }
        }
        if (foreground.isNullOrBlank()) foreground = lastEventPackage
        val blocked = foreground?.takeIf {
            it != service.packageName && AppPrefs.isBlacklisted(service, it)
        }
        val changed = blocked != blockedPackage
        blockedPackage = blocked
        if (changed) notifyListeners()
    }

    private fun notifyListeners() {
        listeners.forEach { listener -> runCatching { listener() } }
    }
}

/** Removes the task from Recents right after the user leaves the app. */
object HideFromRecents {
    private val started = java.util.concurrent.atomic.AtomicInteger(0)
    private val resumed = java.util.concurrent.atomic.AtomicInteger(0)
    private val handler = Handler(Looper.getMainLooper())
    private var pendingHide: Runnable? = null

    @Volatile
    private var awaitingExternalResult = false

    @Volatile
    private var installed = false

    fun beginExternalResult() {
        awaitingExternalResult = true
        pendingHide?.let { handler.removeCallbacks(it) }
        pendingHide = null
    }

    fun endExternalResult() {
        awaitingExternalResult = false
    }

    fun install(application: android.app.Application) {
        if (installed) return
        installed = true
        application.registerActivityLifecycleCallbacks(
            object : android.app.Application.ActivityLifecycleCallbacks {
                override fun onActivityStarted(activity: Activity) {
                    if (started.incrementAndGet() == 1 &&
                        !AppPrefs.hideFromRecents(activity)
                    ) {
                        setExcluded(activity, false)
                    }
                }

                override fun onActivityResumed(activity: Activity) {
                    resumed.incrementAndGet()
                    awaitingExternalResult = false
                    pendingHide?.let { handler.removeCallbacks(it) }
                    pendingHide = null
                }

                override fun onActivityPaused(activity: Activity) {
                    if (resumed.decrementAndGet() > 0) return
                    if (activity.isChangingConfigurations || activity.isFinishing) return
                    if (!AppPrefs.hideFromRecents(activity)) {
                        setExcluded(activity, false)
                        return
                    }
                    // Some ROMs ignore a late finish-on-stop and keep the task
                    // card; excluding the task at pause time keeps it out of the
                    // overview before its snapshot is taken.
                    setExcluded(activity, true)
                    if (awaitingExternalResult) return
                    // Sub-screens keep the task alive: finishing them on pause is
                    // what kicked the user out of a settings tab whenever a system
                    // screen (permissions, accessibility, widget pin) was opened.
                    if (activity !is MainActivity) return
                    val runnable = Runnable {
                        pendingHide = null
                        if (resumed.get() > 0) return@Runnable
                        if (awaitingExternalResult) return@Runnable
                        if (!AppPrefs.hideFromRecents(activity)) return@Runnable
                        if (activity.isFinishing || activity.isDestroyed) return@Runnable
                        runCatching { activity.finishAndRemoveTask() }
                    }
                    pendingHide = runnable
                    handler.postDelayed(runnable, 400L)
                }

                override fun onActivityStopped(activity: Activity) {
                    started.decrementAndGet()
                }

                override fun onActivityCreated(activity: Activity, state: Bundle?) = Unit

                override fun onActivitySaveInstanceState(activity: Activity, state: Bundle) = Unit

                override fun onActivityDestroyed(activity: Activity) = Unit
            }
        )
    }

    private fun setExcluded(activity: Activity, excluded: Boolean) {
        val manager = activity.getSystemService(Context.ACTIVITY_SERVICE)
            as? android.app.ActivityManager ?: return
        manager.appTasks.forEach { task ->
            runCatching { task.setExcludeFromRecents(excluded) }
        }
    }
}

/**
 * Cross-window blur probe. The API exists from Android 12, but support is
 * OEM-declared (ro.surface_flinger.supports_background_blur) — several budget
 * Tecno/HiOS and Galaxy A/F builds never enable it — and the system can switch
 * blurs off at runtime (battery saver, animations disabled, developer
 * override). Wrapped in runCatching because some ROMs throw from the hidden
 * implementation instead of reporting false.
 */
object WindowBlur {
    fun supported(): Boolean = Build.VERSION.SDK_INT >= Build.VERSION_CODES.S

    fun enabled(context: Context): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return false
        val manager = context.getSystemService(Context.WINDOW_SERVICE) as? WindowManager
            ?: return false
        return runCatching { manager.isCrossWindowBlurEnabled }.getOrDefault(false)
    }

    fun powerSaving(context: Context): Boolean =
        (context.getSystemService(Context.POWER_SERVICE) as? PowerManager)?.isPowerSaveMode == true

    fun animationsOff(context: Context): Boolean = runCatching {
        Settings.Global.getFloat(
            context.contentResolver,
            Settings.Global.ANIMATOR_DURATION_SCALE,
            1f
        ) == 0f
    }.getOrDefault(false)
}
