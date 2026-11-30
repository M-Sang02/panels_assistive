package com.manh.panelsassistive

import android.app.Activity
import android.appwidget.AppWidgetManager
import android.content.ComponentName
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ShortcutInfo
import android.content.pm.ShortcutManager
import android.graphics.Typeface
import android.graphics.drawable.Icon
import android.net.Uri
import android.provider.Settings
import android.text.Editable
import android.text.InputType
import android.text.TextWatcher
import android.view.Gravity
import android.view.View
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import java.text.Normalizer

class SettingsScreen(private val activity: Activity) {
    fun createView(): ScrollView {
        val content = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(18), dp(16), dp(18), dp(28))
            background = GlassUi.pageBackground()
        }

        val rowEntries = mutableListOf<Pair<View, String>>()
        val footer = label(
            "Chạm nhẹ vào từng mục để mở cài đặt chi tiết. Công tắc bên phải bật/tắt nhanh.",
            12,
            GlassUi.TEXT_MUTED
        ).apply { setPadding(dp(4), dp(16), dp(4), 0) }
        val emptyState = label("Không tìm thấy mục cài đặt nào.", 13, GlassUi.TEXT_MUTED).apply {
            gravity = Gravity.CENTER
            setPadding(0, dp(28), 0, dp(8))
            visibility = View.GONE
        }
        fun filter(rawQuery: String) {
            val query = normalize(rawQuery.trim())
            var visible = 0
            rowEntries.forEach { (row, haystack) ->
                val match = query.isEmpty() || haystack.contains(query)
                row.visibility = if (match) View.VISIBLE else View.GONE
                if (match) visible++
            }
            emptyState.visibility = if (query.isNotEmpty() && visible == 0) View.VISIBLE else View.GONE
            footer.visibility = if (query.isEmpty()) View.VISIBLE else View.GONE
        }

        val headerRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        headerRow.addView(
            label(activity.getString(R.string.brand_name), 11, GlassUi.ACCENT, true).apply {
                letterSpacing = 0.18f
            },
            LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        )
        headerRow.addView(searchField { query -> filter(query) }, LinearLayout.LayoutParams(dp(148), dp(38)))
        content.addView(headerRow)

        content.addView(label(activity.getString(R.string.settings_title), 28, GlassUi.TEXT_PRIMARY, true).apply {
            setPadding(0, dp(6), 0, dp(4))
        })
        content.addView(label(activity.getString(R.string.settings_subtitle), 14, GlassUi.TEXT_SECONDARY))
        content.addView(PermissionGuide.shortcutCard(activity), LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply { topMargin = dp(12) })
        PermissionGuide.card(activity)?.let {
            content.addView(it, LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(12) })
        }

        fun addRow(
            icon: String,
            title: String,
            subtitle: String,
            checked: Boolean? = null,
            onChecked: ((Boolean) -> Unit)? = null,
            tile: View? = null,
            onClick: () -> Unit
        ) {
            val row = menuRow(icon, title, subtitle, checked, onChecked, tile, onClick)
            content.addView(row)
            rowEntries.add(row to searchText(title, subtitle))
        }

        addRow(
            icon = "circle-dot",
            title = "Bóng nổi",
            subtitle = "Biểu tượng, kích thước, ghim cạnh, ẩn cạnh",
            checked = AppPrefs.floatBallEnabled(activity),
            onChecked = ::setFloatBallEnabled,
            tile = GlassUi.floatBallTile(activity)
        ) {
            activity.startActivity(Intent(activity, FloatBallSettingsActivity::class.java))
        }

        addRow(
            icon = "hand",
            title = "Thao tác và cử chỉ",
            subtitle = "Chạm, chạm đôi, chạm ba, nhấn giữ, ô cài đặt nhanh"
        ) {
            activity.startActivity(Intent(activity, GestureSettingsActivity::class.java))
        }

        addRow(
            icon = "scan-search",
            title = "Khoanh vùng tìm kiếm",
            subtitle = "Độ trễ kích hoạt và rung khi quét"
        ) {
            activity.startActivity(Intent(activity, CircleSearchSettingsActivity::class.java))
        }

        addRow(
            icon = "square-stack",
            title = "Bảng tiện ích",
            subtitle = "Bố cục, kích thước ô và nền riêng",
            checked = AppPrefs.widgetPopupEnabled(activity),
            onChecked = { enabled ->
                AppPrefs.setWidgetPopupEnabled(activity, enabled)
                if (!enabled && FloatBallService.running) {
                    activity.startService(Intent(activity, FloatBallService::class.java).apply {
                        action = FloatBallService.ACTION_HIDE_POPUP
                    })
                }
            }
        ) {
            activity.startActivity(
                Intent(activity, WidgetPanelSettingsActivity::class.java)
                    .putExtra(WidgetPanelSettingsActivity.EXTRA_LANDSCAPE_LAYOUT, false)
            )
        }

        addRow(
            icon = "sliders-horizontal",
            title = "Bảng mở rộng",
            subtitle = "Thứ tự thanh độ sáng, âm lượng, nút chuông và lối tắt"
        ) {
            activity.startActivity(Intent(activity, ExpansionSettingsActivity::class.java))
        }

        addRow(
            icon = "audio-lines",
            title = "Ghi âm nhanh",
            subtitle = "Nguồn micro, nhãn điều khiển, quyền ghi âm"
        ) {
            activity.startActivity(Intent(activity, RecordingSettingsActivity::class.java))
        }

        addRow(
            icon = "sparkles",
            title = "Hiệu ứng",
            subtitle = "Làm mờ, rung và chuyển động tab"
        ) {
            activity.startActivity(Intent(activity, EffectsSettingsActivity::class.java))
        }

        addRow(
            icon = "layout-grid",
            title = "Widget",
            subtitle = "Âm lượng, độ sáng, đồng hồ, nhạc cho màn hình chính"
        ) {
            activity.startActivity(Intent(activity, WidgetSettingsActivity::class.java))
        }

        addRow(
            icon = "palette",
            title = "Giao diện",
            subtitle = "Bảng màu cho bảng nổi và toàn ứng dụng"
        ) {
            activity.startActivity(Intent(activity, ThemeSettingsActivity::class.java))
        }

        addRow(
            icon = "ban",
            title = "Danh sách đen",
            subtitle = blacklistSubtitle()
        ) {
            showBlacklistSheet()
        }

        addRow(
            icon = "settings-2",
            title = activity.getString(R.string.advanced_settings_title),
            subtitle = "Quyền hệ thống, ô cài đặt nhanh, sao lưu"
        ) {
            activity.startActivity(Intent(activity, AdvancedSettingsActivity::class.java))
        }

        addRow(
            icon = "home",
            title = "Trình khởi chạy",
            subtitle = launcherSubtitle()
        ) {
            if (isDefaultHome()) {
                activity.startActivity(Intent(activity, PanelsHomeActivity::class.java))
            } else {
                PanelsHomeActivity.openDefaultHomeSettings(activity)
            }
        }

        content.addView(emptyState)
        content.addView(footer)

        return ScrollView(activity).apply {
            isFillViewport = true
            clipToPadding = false
            addView(content)
        }
    }

    private fun isDefaultHome(): Boolean = runCatching {
        activity.packageManager.resolveActivity(
            Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME),
            PackageManager.MATCH_DEFAULT_ONLY
        )?.activityInfo?.packageName == activity.packageName
    }.getOrDefault(false)

    private fun launcherSubtitle(): String = if (isDefaultHome()) {
        "Panels đang là màn hình chính · lối tắt động hiện đầy đủ"
    } else {
        "Chọn Panels thay launcher gốc để hiện và mở mọi lối tắt"
    }

    private fun searchField(onQuery: (String) -> Unit): FrameLayout {
        val input = EditText(activity).apply {
            background = null
            hint = "Tìm cài đặt"
            setHintTextColor(GlassUi.TEXT_MUTED)
            setTextColor(GlassUi.TEXT_PRIMARY)
            textSize = 13f
            isSingleLine = true
            gravity = Gravity.CENTER_VERTICAL
            inputType = InputType.TYPE_CLASS_TEXT
            imeOptions = android.view.inputmethod.EditorInfo.IME_ACTION_SEARCH
            setPadding(dp(34), 0, dp(28), 0)
            includeFontPadding = false
        }
        val clear = LucideGlyphView(activity, "x", GlassUi.TEXT_MUTED).apply {
            visibility = View.GONE
            isClickable = true
            contentDescription = "Xóa tìm kiếm"
            setOnClickListener { input.setText("") }
        }
        input.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
            override fun afterTextChanged(s: Editable?) {
                clear.visibility = if (s.isNullOrEmpty()) View.GONE else View.VISIBLE
                onQuery(s?.toString().orEmpty())
            }
        })
        return FrameLayout(activity).apply {
            background = GlassUi.fieldBackground(activity, 19)
            addView(LucideGlyphView(activity, "search", GlassUi.TEXT_MUTED), FrameLayout.LayoutParams(
                dp(16), dp(16), Gravity.START or Gravity.CENTER_VERTICAL
            ).apply { marginStart = dp(12) })
            addView(input, FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            ))
            addView(clear, FrameLayout.LayoutParams(
                dp(15), dp(15), Gravity.END or Gravity.CENTER_VERTICAL
            ).apply { marginEnd = dp(10) })
        }
    }

    private fun menuRow(
        icon: String,
        title: String,
        subtitle: String,
        checked: Boolean? = null,
        onChecked: ((Boolean) -> Unit)? = null,
        tile: View? = null,
        onClick: () -> Unit
    ): LinearLayout {
        val row = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(14), dp(14), dp(12), dp(14))
            background = GlassUi.glassSurface(activity, 20)
            isClickable = true
            isFocusable = true
            setOnClickListener { onClick() }
        }
        if (tile != null) {
            row.addView(tile)
        } else {
            row.addView(GlassUi.iconTile(activity, icon, sizeDp = 40, glyphDp = 22))
        }
        row.addView(LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(12), 0, dp(8), 0)
            addView(label(title, 15, GlassUi.TEXT_PRIMARY, true))
            addView(label(subtitle, 12, GlassUi.TEXT_MUTED).apply {
                setPadding(0, dp(3), 0, 0)
            })
        }, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        if (checked != null) {
            row.addView(GlassUi.switch(activity, checked) { enabled -> onChecked?.invoke(enabled) })
        }
        row.addView(LucideGlyphView(activity, "chevron-right", GlassUi.TEXT_MUTED).apply {
            alpha = 0.7f
        }, LinearLayout.LayoutParams(dp(18), dp(18)).apply { marginStart = dp(4) })
        row.layoutParams = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply {
            topMargin = dp(10)
            bottomMargin = dp(2)
        }
        return row
    }

    private fun setFloatBallEnabled(enabled: Boolean) {
        if (!enabled) {
            FloatBallService.stop(activity)
        } else if (Settings.canDrawOverlays(activity)) {
            FloatBallService.start(activity)
        } else {
            AppPrefs.setPendingOverlayEnable(activity, true)
            activity.startActivity(
                Intent(
                    Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                    Uri.parse("package:${activity.packageName}")
                )
            )
        }
    }

    private fun blacklistSubtitle(): String {
        val count = AppPrefs.blacklistedPackages(activity).size
        return if (count == 0) {
            "Tự động ẩn bóng nổi trong ứng dụng đã chọn"
        } else {
            "$count ứng dụng tự động ẩn bóng nổi"
        }
    }

    private fun showBlacklistSheet() {
        val sheet = GlassDialogs.sheet(
            activity,
            "Danh sách đen",
            "Bật ứng dụng để bóng nổi tự ẩn khi bạn đang dùng. Cần quyền trợ năng.",
            "Đóng"
        )
        if (!AccessibilityActionService.isEnabled(activity)) {
            val hint = label(
                "Trợ năng chưa bật nên danh sách đen chưa có tác dụng.",
                12,
                GlassUi.ACCENT
            ).apply { setPadding(0, dp(6), 0, dp(2)) }
            sheet.content.addView(hint)
            sheet.content.addView(GlassUi.actionButton(activity, "Mở cài đặt trợ năng") {
                sheet.dismiss()
                ActionDispatcher.openAccessibilitySettings(activity)
            })
        }
        val packageManager = activity.packageManager
        val launcher = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        val apps = packageManager.queryIntentActivities(launcher, 0)
            .mapNotNull { it.activityInfo?.packageName }
            .distinct()
            .filter { it != activity.packageName }
            .map { packageName ->
                val label = runCatching {
                    packageManager.getApplicationLabel(
                        packageManager.getApplicationInfo(packageName, 0)
                    ).toString()
                }.getOrDefault(packageName)
                packageName to label
            }
            .sortedBy { it.second.lowercase() }
        val list = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, dp(8), 0, dp(4))
        }
        apps.forEach { (packageName, name) ->
            list.addView(blacklistRow(packageName, name))
        }
        sheet.content.addView(ScrollView(activity).apply {
            isVerticalScrollBarEnabled = false
            addView(list)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                dp(340)
            )
        })
        sheet.show()
    }

    private fun blacklistRow(packageName: String, name: String): LinearLayout {
        val row = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(4), dp(6), dp(4), dp(6))
        }
        runCatching {
            row.addView(ImageView(activity).apply {
                setImageDrawable(activity.packageManager.getApplicationIcon(packageName))
            }, LinearLayout.LayoutParams(dp(32), dp(32)))
        }
        row.addView(label(name, 14, GlassUi.TEXT_PRIMARY).apply {
            setPadding(dp(10), 0, dp(8), 0)
        }, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        row.addView(GlassUi.switch(
            activity,
            AppPrefs.isBlacklisted(activity, packageName)
        ) { enabled ->
            AppPrefs.setBlacklisted(activity, packageName, enabled)
            PanelsAccessibilityEnvironment.onAppsChanged(activity)
        })
        return row
    }

    /** Diacritic-insensitive search so "bong noi" also finds "Bóng nổi". */
    private fun searchText(title: String, subtitle: String): String =
        normalize("$title $subtitle")

    private fun normalize(text: String): String =
        Normalizer.normalize(text, Normalizer.Form.NFD)
            .replace(Regex("\\p{M}+"), "")
            .lowercase()

    private fun label(
        text: String,
        sizeSp: Int,
        color: Int,
        bold: Boolean = false
    ): TextView = TextView(activity).apply {
        this.text = text
        textSize = sizeSp.toFloat()
        setTextColor(color)
        gravity = Gravity.START
        includeFontPadding = false
        if (bold) setTypeface(typeface, Typeface.BOLD)
    }

    private fun dp(value: Int): Int = GlassUi.dp(activity, value)
}

/**
 * Quick-grant panel for the permissions the core experience needs. Shizuku
 * and the accessibility/assistant role stay out of this list on purpose; the
 * panel disappears once every item is granted.
 */
object PermissionGuide {
    data class Item(
        val icon: String,
        val title: String,
        val detail: String,
        val granted: Boolean,
        val open: (Activity) -> Unit
    )

    fun items(activity: Activity): List<Item> = buildList {
        add(Item(
            "layers", "Hiển thị trên ứng dụng khác",
            "Bóng nổi, bảng nổi và thanh độ sáng",
            Settings.canDrawOverlays(activity),
            ::openOverlay
        ))
        add(Item(
            "settings-2", "Sửa cài đặt hệ thống",
            "Xoay màn hình, độ sáng và âm lượng",
            Settings.System.canWrite(activity),
            ::openWriteSettings
        ))
        add(Item(
            "music", "Truy cập thông báo",
            "Widget nhạc và nút điều khiển",
            hasNotificationAccess(activity),
            ::openNotificationAccess
        ))
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.TIRAMISU) {
            add(Item(
                "bell", "Thông báo",
                "Thẻ điều khiển bóng nổi và ghi âm",
                activity.checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) ==
                    PackageManager.PERMISSION_GRANTED,
                { item ->
                    HideFromRecents.beginExternalResult()
                    item.requestPermissions(
                        arrayOf(android.Manifest.permission.POST_NOTIFICATIONS),
                        REQUEST_NOTIFICATIONS
                    )
                }
            ))
        }
        add(Item(
            "battery-charging", "Không tối ưu pin",
            "Giữ bóng nổi chạy ổn định khi rời ứng dụng",
            ignoresBatteryOptimization(activity),
            ::openBatteryOptimization
        ))
    }

    /** Card at the top of settings; null when everything is already granted. */
    fun card(activity: Activity): View? {
        val missing = items(activity).filterNot { it.granted }
        if (missing.isEmpty()) return null
        return GlassUi.glassCard(activity).apply {
            addView(GlassUi.cardTitle(activity, "Cấp quyền"))
            addView(subtitle(activity, "Một số tính năng chưa chạy cho tới khi các quyền dưới đây được cấp."))
            missing.forEach { item ->
                addView(row(activity, item.icon, item.title, item.detail) { item.open(it) }, rowParams(activity))
            }
        }
    }

    /** Home-screen extras, kept above the permission list for quick access. */
    fun shortcutCard(activity: Activity): View = GlassUi.glassCard(activity).apply {
        addView(GlassUi.cardTitle(activity, "Lối tắt nhanh"))
        addView(subtitle(activity, "Ghim lối tắt bóng nổi, widget nhạc hoặc thêm ô cài đặt nhanh."))
        shortcuts().forEach { item ->
            addView(row(activity, item.icon, item.title, item.detail) { item.open(it) }, rowParams(activity))
        }
    }

    private fun shortcuts(): List<Item> = listOf(
        Item(
            "hand", "Lối tắt bóng nổi",
            "Ghim nút Bật/tắt bóng nổi ra màn hình chính", true,
            ::pinFloatBallShortcut
        ),
        Item(
            "music", "Widget nhạc",
            "Ghim widget nhạc 2×2 ra màn hình chính", true,
            ::pinMusicWidget
        ),
        Item(
            "grid-2x2", "Ô cài đặt nhanh",
            "Thêm ô chạy thao tác nhanh vào bảng cài đặt nhanh", true,
            { QuickSettingsTiles.requestAddQuickAction(it) }
        )
    )

    private fun row(
        activity: Activity,
        icon: String,
        title: String,
        detail: String,
        onClick: (Activity) -> Unit
    ): View = LinearLayout(activity).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        setPadding(
            GlassUi.dp(activity, 10), GlassUi.dp(activity, 10),
            GlassUi.dp(activity, 6), GlassUi.dp(activity, 10)
        )
        background = GlassUi.glassSurface(activity, 14)
        isClickable = true
        isFocusable = true
        addView(GlassUi.iconTile(activity, icon, sizeDp = 34, glyphDp = 18))
        addView(LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(GlassUi.dp(activity, 10), 0, GlassUi.dp(activity, 6), 0)
            addView(TextView(activity).apply {
                text = title
                textSize = 14f
                setTextColor(GlassUi.TEXT_PRIMARY)
            })
            addView(TextView(activity).apply {
                text = detail
                textSize = 11f
                setTextColor(GlassUi.TEXT_MUTED)
                setPadding(0, GlassUi.dp(activity, 2), 0, 0)
            })
        }, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        addView(
            LucideGlyphView(activity, "chevron-right", GlassUi.ACCENT),
            LinearLayout.LayoutParams(GlassUi.dp(activity, 16), GlassUi.dp(activity, 16))
        )
        setOnClickListener { onClick(activity) }
    }

    private fun subtitle(activity: Activity, text: String): TextView = TextView(activity).apply {
        this.text = text
        textSize = 12f
        setTextColor(GlassUi.TEXT_MUTED)
        setPadding(0, GlassUi.dp(activity, 4), 0, GlassUi.dp(activity, 6))
    }

    private fun rowParams(activity: Activity): LinearLayout.LayoutParams =
        LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply { bottomMargin = GlassUi.dp(activity, 8) }

    /** Dynamic launcher shortcut that toggles the float ball. */
    private fun pinFloatBallShortcut(activity: Activity) {
        if (android.os.Build.VERSION.SDK_INT < android.os.Build.VERSION_CODES.O) {
            Toast.makeText(activity, "Lối tắt cần Android 8 trở lên.", Toast.LENGTH_SHORT).show()
            return
        }
        val manager = activity.getSystemService(ShortcutManager::class.java)
        if (manager == null || !manager.isRequestPinShortcutSupported) {
            Toast.makeText(
                activity,
                "Launcher này không hỗ trợ ghim lối tắt trực tiếp.",
                Toast.LENGTH_LONG
            ).show()
            return
        }
        HideFromRecents.beginExternalResult()
        val action = ActionDispatcher.TOGGLE_FLOAT_BALL
        val label = QuickSettingsTiles.actionLabel(activity, action) ?: "Bóng nổi"
        val shortcut = ShortcutInfo.Builder(activity, "float_ball_" + System.currentTimeMillis())
            .setShortLabel(label)
            .setLongLabel(label)
            .setIcon(Icon.createWithBitmap(GlassUi.shortcutIcon(activity, action)))
            .setIntent(Intent(activity, QuickTileActionsActivity::class.java).apply {
                this.action = Intent.ACTION_VIEW
                putExtra(MainActivity.EXTRA_SHORTCUT_ACTION, action)
            })
            .build()
        val requested = runCatching { manager.requestPinShortcut(shortcut, null) }
            .getOrDefault(false)
        Toast.makeText(
            activity,
            if (requested) "Xác nhận thêm lối tắt trên màn hình chính."
            else "Không tạo được lối tắt lúc này.",
            Toast.LENGTH_SHORT
        ).show()
    }

    private fun pinMusicWidget(activity: Activity) {
        if (android.os.Build.VERSION.SDK_INT < android.os.Build.VERSION_CODES.O) {
            Toast.makeText(activity, "Widget cần Android 8 trở lên.", Toast.LENGTH_SHORT).show()
            return
        }
        val manager = activity.getSystemService(AppWidgetManager::class.java)
        if (manager == null || !manager.isRequestPinAppWidgetSupported) {
            Toast.makeText(
                activity,
                "Launcher này không hỗ trợ thêm trực tiếp. Hãy nhấn giữ màn hình chính → Widget → Panels Assistive.",
                Toast.LENGTH_LONG
            ).show()
            return
        }
        HideFromRecents.beginExternalResult()
        val requested = runCatching {
            manager.requestPinAppWidget(
                ComponentName(activity, GlassMusicWidget::class.java), null, null
            )
        }.getOrDefault(false)
        Toast.makeText(
            activity,
            if (requested) "Xác nhận thêm widget trên màn hình chính."
            else "Không thể thêm widget lúc này.",
            Toast.LENGTH_SHORT
        ).show()
    }

    private fun hasNotificationAccess(activity: Activity): Boolean = runCatching {
        val flat = Settings.Secure.getString(
            activity.contentResolver,
            "enabled_notification_listeners"
        )
        flat?.split(':')?.any { component ->
            android.content.ComponentName.unflattenFromString(component)?.packageName ==
                activity.packageName
        } == true
    }.getOrDefault(false)

    private fun ignoresBatteryOptimization(activity: Activity): Boolean = runCatching {
        activity.getSystemService(android.os.PowerManager::class.java)
            ?.isIgnoringBatteryOptimizations(activity.packageName) == true
    }.getOrDefault(false)

    private fun openOverlay(activity: Activity) {
        HideFromRecents.beginExternalResult()
        activity.startActivity(
            Intent(
                Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                Uri.parse("package:${activity.packageName}")
            )
        )
    }

    private fun openWriteSettings(activity: Activity) {
        HideFromRecents.beginExternalResult()
        runCatching {
            activity.startActivity(
                Intent(
                    Settings.ACTION_MANAGE_WRITE_SETTINGS,
                    Uri.parse("package:${activity.packageName}")
                )
            )
        }.onFailure {
            activity.startActivity(Intent(Settings.ACTION_SETTINGS))
        }
    }

    private fun openNotificationAccess(activity: Activity) {
        HideFromRecents.beginExternalResult()
        runCatching {
            activity.startActivity(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS))
        }.onFailure {
            activity.startActivity(Intent(Settings.ACTION_SETTINGS))
        }
    }

    private fun openBatteryOptimization(activity: Activity) {
        HideFromRecents.beginExternalResult()
        val direct = Intent(
            Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
            Uri.parse("package:${activity.packageName}")
        )
        if (direct.resolveActivity(activity.packageManager) != null) {
            activity.startActivity(direct)
        } else {
            activity.startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
        }
    }

    private const val REQUEST_NOTIFICATIONS = 91
}
