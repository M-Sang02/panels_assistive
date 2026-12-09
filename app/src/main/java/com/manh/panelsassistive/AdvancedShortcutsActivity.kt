package com.manh.panelsassistive

import android.app.Activity
import android.content.ComponentName
import android.content.Intent
import android.graphics.Typeface
import android.net.Uri
import android.os.Bundle
import android.provider.Settings
import android.view.Gravity
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast

/** Quick access to the system screens that are hard to reach in Settings. */
class AdvancedShortcutsActivity : Activity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.statusBarColor = GlassUi.PAGE_COLOR
        window.navigationBarColor = GlassUi.PAGE_COLOR
        render()
    }

    private fun render() {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(18), dp(16), dp(18), dp(28))
            background = GlassUi.pageBackground()
        }
        root.addView(GlassUi.backBar(this) { finish() })
        root.addView(
            GlassUi.pageHeader(
                this,
                "Lối tắt nâng cao",
                "Mở nhanh các màn hình hệ thống ít dùng tới."
            )
        )
        root.addView(shortcutsCard())
        GlassUi.setPageContent(this, ScrollView(this).apply { addView(root) })
    }

    private fun shortcutsCard(): LinearLayout = GlassUi.glassCard(this).apply {
        addView(cardHeader("settings-2", "Màn hình hệ thống"))
        addView(shortcutRow(
            "sliders-horizontal",
            "Mục cài đặt ẩn",
            "Mở trực tiếp System UI Tuner: thanh trạng thái, Không làm phiền, Plugins"
        ) { openHiddenSettings() })
        addView(shortcutRow(
            "battery-charging",
            "Tiết kiệm pin",
            "Chế độ và hẹn giờ tiết kiệm pin"
        ) { openSystemSettings(Settings.ACTION_BATTERY_SAVER_SETTINGS) })
        addView(shortcutRow(
            "accessibility",
            "Trợ năng",
            "Dịch vụ trợ năng, phím tắt và thời gian chờ"
        ) { openAccessibility() })
        addView(shortcutRow(
            "code",
            "Tùy chọn nhà phát triển",
            "Gỡ lỗi USB, thang hiển thị, hoạt ảnh"
        ) { openSystemSettings(Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS) })
        addView(shortcutRow(
            "info",
            "Thông tin ứng dụng",
            "Quyền, dung lượng và thông báo của ứng dụng này"
        ) { openAppInfo() })
        addView(label(
            "Mục cài đặt ẩn mở thẳng màn hình System UI Tuner có sẵn trong hệ thống, " +
                "không cần cài thêm ứng dụng. Một số máy đã gỡ bỏ trang này.",
            12,
            GlassUi.TEXT_MUTED
        ).apply { setPadding(dp(2), dp(10), dp(2), 0) })
    }

    private fun shortcutRow(
        icon: String,
        title: String,
        subtitle: String,
        onClick: () -> Unit
    ): LinearLayout = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        setPadding(dp(12), dp(12), dp(10), dp(12))
        background = GlassUi.glassSurface(this@AdvancedShortcutsActivity, 18)
        isClickable = true
        isFocusable = true
        setOnClickListener { onClick() }
        addView(GlassUi.iconTile(this@AdvancedShortcutsActivity, icon, sizeDp = 38, glyphDp = 20))
        addView(LinearLayout(this@AdvancedShortcutsActivity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(12), 0, dp(8), 0)
            addView(label(title, 15, GlassUi.TEXT_PRIMARY, true))
            addView(label(subtitle, 12, GlassUi.TEXT_MUTED).apply {
                setPadding(0, dp(3), 0, 0)
            })
        }, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        addView(
            LucideGlyphView(this@AdvancedShortcutsActivity, "chevron-right", GlassUi.TEXT_MUTED)
                .apply { alpha = 0.7f },
            LinearLayout.LayoutParams(dp(18), dp(18)).apply { marginStart = dp(4) }
        )
        layoutParams = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply { topMargin = dp(10) }
    }

    /**
     * Opens the hidden System UI Tuner that still ships inside SystemUI on
     * Android 9+ (the same way the "System UI Tuner" shortcut apps do).
     */
    private fun openHiddenSettings() {
        val intent = Intent()
            .setComponent(ComponentName(HIDDEN_SETTINGS_PACKAGE, HIDDEN_SETTINGS_COMPONENT))
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        launchExternal(intent) {
            Toast.makeText(
                this,
                "Máy này không còn màn hình cài đặt ẩn",
                Toast.LENGTH_SHORT
            ).show()
        }
    }

    private fun openSystemSettings(action: String) {
        val intent = Intent(action).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        if (intent.resolveActivity(packageManager) == null) {
            toastFailure()
            return
        }
        launchExternal(intent) { toastFailure() }
    }

    private fun openAccessibility() {
        val intent = Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        if (intent.resolveActivity(packageManager) == null) {
            toastFailure()
            return
        }
        launchExternal(intent) { toastFailure() }
    }

    private fun openAppInfo() {
        val intent = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS)
            .setData(Uri.parse("package:$packageName"))
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        if (intent.resolveActivity(packageManager) == null) {
            toastFailure()
            return
        }
        launchExternal(intent) { toastFailure() }
    }

    private fun launchExternal(intent: Intent, onFailure: () -> Unit) {
        HideFromRecents.beginExternalResult()
        try {
            startActivity(intent)
        } catch (_: Exception) {
            HideFromRecents.endExternalResult()
            onFailure()
        }
    }

    private fun toastFailure() {
        Toast.makeText(this, "Không mở được màn hình này trên thiết bị", Toast.LENGTH_SHORT).show()
    }

    private fun cardHeader(icon: String, title: String): LinearLayout =
        LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            addView(GlassUi.iconTile(this@AdvancedShortcutsActivity, icon, sizeDp = 36, glyphDp = 20))
            addView(
                GlassUi.cardTitle(this@AdvancedShortcutsActivity, title).apply {
                    setPadding(dp(12), 0, 0, 0)
                },
                LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            )
        }

    private fun label(
        text: String,
        sizeSp: Int,
        color: Int,
        bold: Boolean = false
    ): TextView = TextView(this).apply {
        this.text = text
        textSize = sizeSp.toFloat()
        setTextColor(color)
        gravity = Gravity.START
        includeFontPadding = false
        if (bold) setTypeface(typeface, Typeface.BOLD)
    }

    private fun dp(value: Int): Int = GlassUi.dp(this, value)

    private companion object {
        private const val HIDDEN_SETTINGS_PACKAGE = "com.android.systemui"
        private const val HIDDEN_SETTINGS_COMPONENT = "com.android.systemui.DemoMode"
    }
}
