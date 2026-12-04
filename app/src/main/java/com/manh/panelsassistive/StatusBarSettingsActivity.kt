package com.manh.panelsassistive

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Typeface
import android.net.Uri
import android.os.Bundle
import android.provider.Settings
import android.view.Gravity
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import androidx.core.content.ContextCompat
import rikka.shizuku.Shizuku

/**
 * Settings for the O.status-style status bar indicator plus the edu.wong-style
 * shortcut that hides the real system icons through Shizuku.
 */
class StatusBarSettingsActivity : Activity() {

    private val shizukuPermissionListener =
        Shizuku.OnRequestPermissionResultListener { _, _ ->
            runOnUiThread { render() }
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.statusBarColor = GlassUi.PAGE_COLOR
        window.navigationBarColor = GlassUi.PAGE_COLOR
        try {
            Shizuku.addRequestPermissionResultListener(shizukuPermissionListener)
        } catch (_: Throwable) {
        }
        if (intent.getBooleanExtra(StatusBarService.EXTRA_REQUEST_OVERLAY, false) &&
            !Settings.canDrawOverlays(this)
        ) {
            openOverlaySettings()
        }
        render()
    }

    override fun onResume() {
        super.onResume()
        if (AppPrefs.statusBarEnabled(this) &&
            Settings.canDrawOverlays(this) &&
            !StatusBarService.running
        ) {
            StatusBarService.start(this)
        }
        render()
    }

    override fun onDestroy() {
        try {
            Shizuku.removeRequestPermissionResultListener(shizukuPermissionListener)
        } catch (_: Throwable) {
        }
        super.onDestroy()
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQUEST_PHONE) {
            StatusBarService.refresh(this)
            render()
        }
    }

    private fun render() {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(18), dp(16), dp(18), dp(28))
            background = GlassUi.pageBackground()
        }
        root.addView(GlassUi.backBar(this) { finish() })
        root.addView(GlassUi.pageHeader(
            this,
            "Thanh trạng thái",
            "Chỉ báo pin, Wi-Fi, sóng và lối tắt ẩn biểu tượng."
        ))
        root.addView(masterCard())
        root.addView(contentCard())
        root.addView(layoutCard())
        root.addView(iconBlacklistCard())
        setContentView(ScrollView(this).apply { addView(root) })
    }

    // ---- master ----

    private fun masterCard(): LinearLayout = GlassUi.glassCard(this).apply {
        addView(cardTitle("Chỉ báo thanh trạng thái"))
        addView(switchRow(
            "Bật chỉ báo",
            AppPrefs.statusBarEnabled(this@StatusBarSettingsActivity)
        ) { enabled -> setStatusBarEnabled(enabled) })
        addView(hint(
            "Chip nhỏ nằm trong dải thanh trạng thái và không nhận chạm, nên " +
                "kéo thông báo và các nút hệ thống vẫn dùng bình thường. Nên ẩn " +
                "biểu tượng thật ở thẻ bên dưới để chip không bị chồng lấn."
        ))
        if (AppPrefs.statusBarEnabled(this@StatusBarSettingsActivity) &&
            !Settings.canDrawOverlays(this@StatusBarSettingsActivity)
        ) {
            addView(GlassUi.actionButton(
                this@StatusBarSettingsActivity,
                "Cấp quyền hiển thị trên ứng dụng khác",
                prominent = true
            ) { openOverlaySettings() }, rowParams())
            addView(hint("Chỉ báo chỉ hiện sau khi cấp quyền này."))
        }
    }

    private fun setStatusBarEnabled(enabled: Boolean) {
        AppPrefs.setStatusBarEnabled(this, enabled)
        if (!enabled) {
            StatusBarService.stop(this)
        } else if (Settings.canDrawOverlays(this)) {
            StatusBarService.start(this)
        } else {
            openOverlaySettings()
        }
        render()
    }

    // ---- content ----

    private fun contentCard(): LinearLayout = GlassUi.glassCard(this).apply {
        val context = this@StatusBarSettingsActivity
        addView(cardTitle("Nội dung hiển thị"))
        addView(switchRow("Wi-Fi", AppPrefs.statusBarShowWifi(context)) { show ->
            AppPrefs.setStatusBarShowWifi(context, show)
            StatusBarService.refresh(context)
        })
        addView(switchRow("Sóng di động", AppPrefs.statusBarShowMobile(context)) { show ->
            AppPrefs.setStatusBarShowMobile(context, show)
            StatusBarService.refresh(context)
        })
        addView(switchRow(
            "Loại mạng (5G/4G/3G)",
            AppPrefs.statusBarShowNetworkType(context)
        ) { show ->
            AppPrefs.setStatusBarShowNetworkType(context, show)
            StatusBarService.refresh(context)
        })
        addView(switchRow("Pin", AppPrefs.statusBarShowBattery(context)) { show ->
            AppPrefs.setStatusBarShowBattery(context, show)
            StatusBarService.refresh(context)
        })
        addView(switchRow(
            "Phần trăm pin",
            AppPrefs.statusBarShowPercent(context)
        ) { show ->
            AppPrefs.setStatusBarShowPercent(context, show)
            StatusBarService.refresh(context)
        })
        val needsPhone = ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.READ_PHONE_STATE
        ) != PackageManager.PERMISSION_GRANTED
        if (needsPhone) {
            addView(GlassUi.actionButton(
                context,
                "Cấp quyền trạng thái điện thoại",
                prominent = true
            ) {
                requestPermissions(
                    arrayOf(Manifest.permission.READ_PHONE_STATE),
                    REQUEST_PHONE
                )
            }, rowParams())
            addView(hint("Cần quyền này để đọc tên mạng (5G/4G) và cường độ sóng."))
        } else {
            addView(hint("Đã có quyền đọc trạng thái điện thoại."))
        }
    }

    // ---- position, colour, size ----

    private fun layoutCard(): LinearLayout = GlassUi.glassCard(this).apply {
        val context = this@StatusBarSettingsActivity
        addView(cardTitle("Vị trí và màu"))
        val right = AppPrefs.statusBarPositionRight(context)
        addView(choiceRow("Vị trí", listOf("Bên phải", "Bên trái"), if (right) 0 else 1) { index ->
            AppPrefs.setStatusBarPositionRight(context, index == 0)
            StatusBarService.refresh(context)
            render()
        })
        val colorMode = AppPrefs.statusBarColorMode(context)
        val colorIndex = when (colorMode) {
            AppPrefs.STATUS_BAR_COLOR_WHITE -> 1
            AppPrefs.STATUS_BAR_COLOR_BLACK -> 2
            else -> 0
        }
        addView(choiceRow(
            "Màu",
            listOf("Tự động", "Trắng", "Đen"),
            colorIndex
        ) { index ->
            AppPrefs.setStatusBarColorMode(
                context,
                when (index) {
                    1 -> AppPrefs.STATUS_BAR_COLOR_WHITE
                    2 -> AppPrefs.STATUS_BAR_COLOR_BLACK
                    else -> AppPrefs.STATUS_BAR_COLOR_AUTO
                }
            )
            StatusBarService.refresh(context)
            render()
        })
        addView(hint("Tự động theo chế độ sáng/tối của hệ thống."))

        addView(label("Kích thước", 14, GlassUi.TEXT_SECONDARY).apply {
            setPadding(0, dp(12), 0, 0)
        })
        val scaleValue = GlassUi.bodyText(context, "", 13f, GlassUi.ACCENT, true)
        scaleValue.text = "${AppPrefs.statusBarScale(context)}%"
        addView(scaleValue)
        addView(GlassUi.slider(context).apply {
            max = 50
            progress = AppPrefs.statusBarScale(context) - 80
            setOnSeekBarChangeListener(simpleListener { value ->
                AppPrefs.setStatusBarScale(context, value + 80)
                scaleValue.text = "${value + 80}%"
                StatusBarService.refresh(context)
            })
        })

        addView(label("Lề mép", 14, GlassUi.TEXT_SECONDARY).apply {
            setPadding(0, dp(12), 0, 0)
        })
        val marginValue = GlassUi.bodyText(context, "", 13f, GlassUi.ACCENT, true)
        marginValue.text = "Cách mép ${AppPrefs.statusBarMarginDp(context)}dp"
        addView(marginValue)
        addView(GlassUi.slider(context).apply {
            max = 40
            progress = AppPrefs.statusBarMarginDp(context)
            setOnSeekBarChangeListener(simpleListener { value ->
                AppPrefs.setStatusBarMarginDp(context, value)
                marginValue.text = "Cách mép ${value}dp"
                StatusBarService.refresh(context)
            })
        })
    }

    // ---- edu.wong-style icon hiding ----

    private fun iconBlacklistCard(): LinearLayout = GlassUi.glassCard(this).apply {
        val context = this@StatusBarSettingsActivity
        addView(cardTitle("Ẩn biểu tượng thanh trạng thái"))
        addView(hint(
            "Ẩn các biểu tượng thật của hệ thống để chip chỉ báo không bị chồng " +
                "lên chúng. Cần Shizuku vì lệnh này ghi vào cài đặt bảo mật."
        ))
        addView(warningBox(
            "Những tính năng thử nghiệm này có thể thay đổi, hỏng hoặc biến mất " +
                "trong các phiên bản tương lai. Hãy thận trọng khi tiếp tục."
        ))
        val ready = FloatingApps.shizukuReady()
        addView(label(
            if (ready) "Shizuku đã kết nối" else "Shizuku chưa kết nối",
            13,
            if (ready) GlassUi.ACCENT else GlassUi.TEXT_MUTED,
            true
        ).apply { setPadding(0, dp(8), 0, dp(2)) })
        if (!ready) {
            addView(GlassUi.actionButton(
                context,
                "Kết nối Shizuku",
                prominent = true
            ) { requestShizuku() }, rowParams())
            addView(GlassUi.actionButton(context, "Mở Shizuku") { openShizuku() }, rowParams())
            addView(hint("Bật Shizuku, khởi động dịch vụ rồi quay lại đây để cấp quyền."))
        }
        val hidden = AppPrefs.statusBarHiddenIcons(context)
        StatusBarIconBlacklist.options.forEach { (key, title) ->
            addView(switchRow(title, hidden.contains(key)) { checked ->
                AppPrefs.setStatusBarHiddenIcon(context, key, checked)
                if (FloatingApps.shizukuReady()) {
                    StatusBarIconBlacklist.apply(context)
                } else {
                    Toast.makeText(
                        context,
                        "Cần kết nối Shizuku để áp dụng thay đổi.",
                        Toast.LENGTH_SHORT
                    ).show()
                }
            })
        }
        addView(GlassUi.actionButton(context, "Bỏ ẩn tất cả") {
            AppPrefs.setStatusBarHiddenIcons(context, emptySet())
            StatusBarIconBlacklist.apply(context)
            render()
        }, rowParams(top = 10))
    }

    // ---- helpers ----

    private fun requestShizuku() {
        if (!FloatingApps.requestShizukuPermission(this)) {
            Toast.makeText(
                this,
                "Shizuku chưa chạy. Hãy mở Shizuku và khởi động dịch vụ trước.",
                Toast.LENGTH_LONG
            ).show()
        }
    }

    private fun openShizuku() {
        HideFromRecents.beginExternalResult()
        val intent = packageManager.getLaunchIntentForPackage(FloatingApps.SHIZUKU_PACKAGE)
            ?: Intent(
                Intent.ACTION_VIEW,
                Uri.parse("https://shizuku.rikka.app/download/")
            )
        try {
            startActivity(intent)
        } catch (error: Exception) {
            HideFromRecents.endExternalResult()
            Toast.makeText(this, "Chưa mở được Shizuku, hãy cài Shizuku trước.", Toast.LENGTH_SHORT)
                .show()
        }
    }

    private fun openOverlaySettings() {
        startActivity(
            Intent(
                Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                Uri.parse("package:$packageName")
            )
        )
    }

    private fun switchRow(
        title: String,
        checked: Boolean,
        onChanged: (Boolean) -> Unit
    ): LinearLayout = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        setPadding(0, dp(10), 0, dp(2))
        addView(
            label(title, 14, GlassUi.TEXT_PRIMARY),
            LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        )
        addView(GlassUi.switch(this@StatusBarSettingsActivity, checked) { onChanged(it) })
    }

    private fun choiceRow(
        title: String,
        options: List<String>,
        selected: Int,
        onPick: (Int) -> Unit
    ): LinearLayout = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(0, dp(10), 0, 0)
        addView(label(title, 14, GlassUi.TEXT_SECONDARY))
        val row = LinearLayout(this@StatusBarSettingsActivity).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, dp(6), 0, 0)
        }
        options.forEachIndexed { index, text ->
            row.addView(
                tab(text, index == selected) { onPick(index) },
                LinearLayout.LayoutParams(0, dp(40), 1f).apply {
                    if (index != 0) marginStart = dp(6)
                }
            )
        }
        addView(row)
    }

    private fun tab(text: String, selected: Boolean, onClick: () -> Unit): TextView =
        TextView(this).apply {
            this.text = text
            textSize = 13f
            gravity = Gravity.CENTER
            isClickable = true
            isFocusable = true
            setTextColor(if (selected) GlassUi.ACCENT else GlassUi.TEXT_MUTED)
            background = GlassUi.tabSurface(this@StatusBarSettingsActivity, selected)
            setOnClickListener { onClick() }
        }

    private fun warningBox(text: String): TextView = TextView(this).apply {
        this.text = text
        textSize = 12f
        setTextColor(GlassUi.TEXT_SECONDARY)
        setPadding(dp(12), dp(10), dp(12), dp(10))
        background = GlassUi.fieldBackground(this@StatusBarSettingsActivity, 14)
        layoutParams = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply { topMargin = dp(6) }
    }

    private fun simpleListener(onChanged: (Int) -> Unit) = object : SeekBar.OnSeekBarChangeListener {
        override fun onProgressChanged(bar: SeekBar?, progress: Int, fromUser: Boolean) {
            if (fromUser) onChanged(progress)
        }

        override fun onStartTrackingTouch(bar: SeekBar?) = Unit
        override fun onStopTrackingTouch(bar: SeekBar?) = Unit
    }

    private fun cardTitle(text: String): TextView =
        GlassUi.cardTitle(this, text).apply { setPadding(0, 0, 0, dp(2)) }

    private fun hint(text: String): TextView = label(text, 12, GlassUi.TEXT_MUTED).apply {
        setPadding(0, dp(4), 0, dp(6))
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

    private fun rowParams(top: Int = 6): LinearLayout.LayoutParams =
        LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply { topMargin = dp(top) }

    private fun dp(value: Int): Int = GlassUi.dp(this, value)

    companion object {
        private const val REQUEST_PHONE = 911
    }
}
