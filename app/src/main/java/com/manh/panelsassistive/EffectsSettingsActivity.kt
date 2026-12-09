package com.manh.panelsassistive

import android.app.Activity
import android.app.Dialog
import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.provider.Settings
import android.view.Gravity
import android.view.View
import android.view.Window
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast

class EffectsSettingsActivity : Activity() {
    /** The blur-activation chooser stays collapsed until its chevron is tapped. */
    private var blurModeExpanded = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.statusBarColor = GlassUi.PAGE_COLOR
        window.navigationBarColor = GlassUi.PAGE_COLOR
        render()
    }

    // Window blur can be toggled while the app is in the background (battery
    // saver, animations, developer option), so the state is re-read on return.
    override fun onResume() {
        super.onResume()
        render()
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
            getString(R.string.effects_settings_title),
            "Làm mờ, rung phản hồi và chuyển động giữa các tab."
        ))
        root.addView(panelSurfaceCard())
        root.addView(hapticsCard())
        root.addView(transitionCard())
        GlassUi.setPageContent(this, ScrollView(this).apply { addView(root) })
    }

    private fun panelSurfaceCard(): LinearLayout = GlassUi.glassCard(this).apply {
        val supported = WindowBlur.supported()
        val blurActive = WindowBlur.enabled(this@EffectsSettingsActivity)
        addView(cardHeader("layers", "Nền & làm mờ bảng"))
        addView(hint(
            if (supported) getString(R.string.popup_blur_description)
            else "Android trên máy này cũ hơn 12 nên không có làm mờ nền thời gian thực."
        ))
        val controls = LinearLayout(this@EffectsSettingsActivity).apply {
            orientation = LinearLayout.VERTICAL
            visibility = if (AppPrefs.popupBlurEnabled(this@EffectsSettingsActivity) && supported) {
                View.VISIBLE
            } else View.GONE
        }
        // The activation mode decides who produces the blur: the system's
        // cross-window pipeline or a Trợ năng screenshot backdrop. It stays
        // collapsed to one row until the chevron is tapped.
        val currentMode = AppPrefs.popupBlurMode(this@EffectsSettingsActivity)
        val modeHeader = LinearLayout(this@EffectsSettingsActivity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            isClickable = true
            isFocusable = true
            setPadding(0, dp(4), 0, dp(4))
            addView(
                label("Cách kích hoạt làm mờ", 13, GlassUi.TEXT_SECONDARY),
                LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            )
            addView(label(blurModeLabel(currentMode), 13, GlassUi.ACCENT, true).apply {
                setPadding(0, 0, dp(6), 0)
            })
            addView(
                LucideGlyphView(
                    this@EffectsSettingsActivity,
                    if (blurModeExpanded) "chevron-up" else "chevron-down",
                    GlassUi.TEXT_SECONDARY
                ),
                LinearLayout.LayoutParams(dp(18), dp(18))
            )
            setOnClickListener {
                blurModeExpanded = !blurModeExpanded
                render()
            }
        }
        controls.addView(modeHeader)
        // Persistent shortcut under the header: stays visible after the guide
        // window is closed, one tap to the exact system screen.
        modeShortcutRow(currentMode)?.let { controls.addView(it) }
        val modeRow = LinearLayout(this@EffectsSettingsActivity).apply {
            orientation = LinearLayout.VERTICAL
            visibility = if (blurModeExpanded) View.VISIBLE else View.GONE
            setPadding(0, dp(6), 0, 0)
        }
        val modeOptions = listOf(
            AppPrefs.BLUR_MODE_AUTO to "Mặc định",
            AppPrefs.BLUR_MODE_ACCESSIBILITY to "Dùng Trợ năng",
            AppPrefs.BLUR_MODE_DEVELOPER to "Dùng nhà phát triển",
            AppPrefs.BLUR_MODE_SHIZUKU to "Dùng Shizuku"
        )
        modeOptions.forEachIndexed { index, (key, text) ->
            val selected = currentMode == key
            modeRow.addView(
                chip(text) {
                    AppPrefs.setPopupBlurMode(this@EffectsSettingsActivity, key)
                    blurModeExpanded = false
                    FloatBallService.refreshPopupAppearance(this@EffectsSettingsActivity)
                    render()
                    // Selecting a mode whose prerequisite is off opens a small
                    // opaque window with the link and how-to steps.
                    val missing = when (key) {
                        AppPrefs.BLUR_MODE_ACCESSIBILITY ->
                            !AccessibilityActionService.isEnabled(this@EffectsSettingsActivity)
                        AppPrefs.BLUR_MODE_DEVELOPER ->
                            !WindowBlur.enabled(this@EffectsSettingsActivity)
                        AppPrefs.BLUR_MODE_SHIZUKU ->
                            !FloatingApps.shizukuReady()
                        else -> false
                    }
                    if (missing) showBlurModeHelp(key)
                }.apply {
                    setTextColor(if (selected) GlassUi.ACCENT else GlassUi.TEXT_MUTED)
                    background = GlassUi.tabSurface(this@EffectsSettingsActivity, selected)
                },
                LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    dp(40)
                ).apply { if (index != 0) topMargin = dp(6) }
            )
        }
        modeRow.addView(hint(
            when (currentMode) {
                AppPrefs.BLUR_MODE_ACCESSIBILITY ->
                    "Chụp nền một lần khi mở bảng rồi giữ nguyên nên nền mờ ổn định, không nhấp nháy; cần bật Trợ năng cho Panels."
                AppPrefs.BLUR_MODE_DEVELOPER ->
                    "Chỉ dùng làm mờ của hệ thống nên mượt nhất: bật \"Cho phép làm mờ cửa sổ\" trong Tùy chọn nhà phát triển. Panels không chụp nền ở chế độ này."
                AppPrefs.BLUR_MODE_SHIZUKU ->
                    "Như làm mờ hệ thống nhưng Panels nhờ Shizuku bật lại \"wm disable-blur 0\" mỗi lần mở bảng, dành cho máy tự tắt công tắc làm mờ (vd One UI)."
                else ->
                    "Chỉ dùng làm mờ hệ thống. Khi hệ thống tắt làm mờ, bảng dùng kính đặc và Panels hỏi bạn có muốn thử Dùng Trợ năng không, không tự đổi."
            }
        ))
        controls.addView(modeRow)
        val scopeRow = LinearLayout(this@EffectsSettingsActivity).apply {
            orientation = LinearLayout.VERTICAL
        }
        val intensityValue = label(
            getString(R.string.blur_intensity) + ": " + AppPrefs.popupBlurRadius(this@EffectsSettingsActivity),
            12,
            GlassUi.TEXT_SECONDARY
        ).apply { setPadding(0, dp(8), 0, 0) }
        val intensity = GlassUi.slider(this@EffectsSettingsActivity).apply {
            max = 80
            progress = AppPrefs.popupBlurRadius(this@EffectsSettingsActivity)
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                    if (!fromUser) return
                    AppPrefs.setPopupBlurRadius(this@EffectsSettingsActivity, progress)
                    intensityValue.text = getString(R.string.blur_intensity) + ": $progress"
                    FloatBallService.refreshPopupAppearance(this@EffectsSettingsActivity)
                }
                override fun onStartTrackingTouch(seekBar: SeekBar?) = Unit
                override fun onStopTrackingTouch(seekBar: SeekBar?) = Unit
            })
        }
        lateinit var screenChip: TextView
        lateinit var panelChip: TextView
        fun refreshScope() {
            val panel = AppPrefs.popupBlurScope(this@EffectsSettingsActivity) == AppPrefs.BLUR_SCOPE_PANEL
            screenChip.isSelected = !panel
            screenChip.setTextColor(if (!panel) GlassUi.ACCENT else GlassUi.TEXT_MUTED)
            screenChip.background = GlassUi.tabSurface(this@EffectsSettingsActivity, !panel)
            panelChip.isSelected = panel
            panelChip.setTextColor(if (panel) GlassUi.ACCENT else GlassUi.TEXT_MUTED)
            panelChip.background = GlassUi.tabSurface(this@EffectsSettingsActivity, panel)
        }
        fun chooseScope(panel: Boolean) {
            AppPrefs.setPopupBlurScope(
                this@EffectsSettingsActivity,
                if (panel) AppPrefs.BLUR_SCOPE_PANEL else AppPrefs.BLUR_SCOPE_SCREEN
            )
            refreshScope()
            FloatBallService.refreshPopupAppearance(this@EffectsSettingsActivity)
        }
        screenChip = chip(getString(R.string.popup_blur_scope_screen)) { chooseScope(false) }
        panelChip = chip(getString(R.string.popup_blur_scope_panel)) { chooseScope(true) }
        // Two full-width rows so the longer Vietnamese labels stay readable.
        scopeRow.addView(screenChip, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            dp(44)
        ))
        scopeRow.addView(panelChip, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            dp(44)
        ).apply { topMargin = dp(6) })
        controls.addView(label(getString(R.string.popup_blur_scope), 13, GlassUi.TEXT_SECONDARY).apply {
            setPadding(0, dp(10), 0, dp(4))
        })
        controls.addView(scopeRow)
        controls.addView(intensityValue)
        controls.addView(intensity)
        refreshScope()
        addView(GlassUi.switch(
            this@EffectsSettingsActivity,
            AppPrefs.popupBlurEnabled(this@EffectsSettingsActivity) && supported
        ) { enabled ->
            AppPrefs.setPopupBlurEnabled(this@EffectsSettingsActivity, enabled)
            FloatBallService.refreshPopupAppearance(this@EffectsSettingsActivity)
            render()
        }.apply {
            text = getString(R.string.popup_blur)
            setTextColor(GlassUi.TEXT_PRIMARY)
            setPadding(0, dp(6), 0, dp(6))
            isEnabled = supported
        })
        if (supported && !blurActive &&
            AppPrefs.popupBlurMode(this@EffectsSettingsActivity) != AppPrefs.BLUR_MODE_ACCESSIBILITY
        ) addView(blurStatusBlock())
        addView(controls)
        addView(GlassUi.divider(this@EffectsSettingsActivity))
        addView(hint("Màu nền, độ trong suốt, bo góc và viền trắng dùng chung cho bảng mở rộng và thanh độ sáng."))
        addView(GlassUi.actionButton(
            this@EffectsSettingsActivity,
            getString(R.string.background_panel_settings)
        ) {
            startActivity(Intent(this@EffectsSettingsActivity, BackgroundSettingsActivity::class.java))
        })
    }

    // Cross-window blur is switched off by the system in three common cases:
    // battery saver, animations disabled (Accessibility / Developer options),
    // or the ROM simply never enables the blur pipeline (Tecno/HiOS, Galaxy A/F).
    // The preference is kept so the glass returns as soon as blur is allowed;
    // meanwhile the panel paints its own blurred screenshot when Trợ năng is on.
    private fun blurStatusBlock(): LinearLayout = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        val powerSaving = WindowBlur.powerSaving(this@EffectsSettingsActivity)
        val animationsOff = WindowBlur.animationsOff(this@EffectsSettingsActivity)
        val accessibilityOn = AccessibilityActionService.isEnabled(this@EffectsSettingsActivity)
        val message = when {
            powerSaving && animationsOff ->
                "Tiết kiệm pin đang bật và hiệu ứng chuyển động đang tắt nên hệ thống tạm ngừng làm mờ."
            powerSaving ->
                "Tiết kiệm pin đang bật nên hệ thống tạm ngừng làm mờ."
            animationsOff ->
                "Hiệu ứng chuyển động đang tắt (Giảm chuyển động/Tùy chọn nhà phát triển) nên hệ thống tạm ngừng làm mờ."
            AppPrefs.popupBlurMode(this@EffectsSettingsActivity) == AppPrefs.BLUR_MODE_SHIZUKU ->
                "Làm mờ đang tắt. Ở chế độ Dùng Shizuku, Panels tự chạy \"wm disable-blur 0\" mỗi lần mở bảng; hãy chắc Shizuku đang chạy và đã cấp quyền cho Panels."
            else ->
                "Hệ thống đang không bật làm mờ cửa sổ. Panels dùng đúng cơ chế làm mờ của Gboard (setBackgroundBlurRadius, Android 12+) nên chỉ cần mục \"Cho phép làm mờ cửa sổ\" trong Tùy chọn nhà phát triển đang bật."
        }
        addView(label(message, 12, GlassUi.ACCENT).apply { setPadding(0, dp(4), 0, dp(6)) })
        if (!powerSaving && !animationsOff) {
            addView(hint("Trên One UI công tắc này có thể tự tắt; bật lại ngay trước khi mở bảng. Không cần Trợ năng cho cơ chế này."))
        }
        addView(hint("Thiết lập của bạn vẫn được giữ, không bị tắt."))
        if (accessibilityOn) {
            addView(hint(
                "Muốn bảng vẫn mờ khi hệ thống tắt làm mờ thì chọn chế độ Dùng Trợ năng ở trên; Panels chụp nền một lần nên nền mờ đứng yên, không nhấp nháy."
            ))
        }
        if (powerSaving) {
            addView(GlassUi.actionButton(
                this@EffectsSettingsActivity,
                "Mở cài đặt tiết kiệm pin"
            ) {
                openSystemSettings(Settings.ACTION_BATTERY_SAVER_SETTINGS)
            })
        }
        if (!accessibilityOn) {
            addView(GlassUi.actionButton(
                this@EffectsSettingsActivity,
                "Bật Trợ năng cho Panels"
            ) {
                openSystemSettings(Settings.ACTION_ACCESSIBILITY_SETTINGS)
            })
        } else {
            addView(GlassUi.actionButton(
                this@EffectsSettingsActivity,
                if (animationsOff) "Mở Trợ năng" else "Mở Tùy chọn nhà phát triển"
            ) {
                openSystemSettings(
                    if (animationsOff) Settings.ACTION_ACCESSIBILITY_SETTINGS
                    else Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS
                )
            })
        }
    }

    private fun openSystemSettings(action: String) {
        HideFromRecents.beginExternalResult()
        try {
            startActivity(Intent(action))
        } catch (error: Exception) {
            HideFromRecents.endExternalResult()
            Toast.makeText(this, "Không mở được cài đặt này", Toast.LENGTH_SHORT).show()
        }
    }

    private fun hapticsCard(): LinearLayout = GlassUi.glassCard(this).apply {
        addView(cardHeader("vibrate", getString(R.string.haptic_feedback)))
        addView(hint(getString(R.string.haptic_feedback_description)))
        val strengthValue = label(
            getString(R.string.haptic_strength) + ": " + AppPrefs.hapticStrength(this@EffectsSettingsActivity) + "%",
            12,
            GlassUi.TEXT_SECONDARY
        )
        val strength = GlassUi.slider(this@EffectsSettingsActivity).apply {
            max = 99
            progress = AppPrefs.hapticStrength(this@EffectsSettingsActivity) - 1
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                    if (!fromUser) return
                    val value = progress + 1
                    AppPrefs.setHapticStrength(this@EffectsSettingsActivity, value)
                    strengthValue.text = getString(R.string.haptic_strength) + ": $value%"
                }
                override fun onStartTrackingTouch(seekBar: SeekBar?) = Unit
                override fun onStopTrackingTouch(seekBar: SeekBar?) = Unit
            })
        }
        val controls = LinearLayout(this@EffectsSettingsActivity).apply {
            orientation = LinearLayout.VERTICAL
            visibility = if (AppPrefs.hapticsEnabled(this@EffectsSettingsActivity)) View.VISIBLE else View.GONE
            addView(strengthValue)
            addView(strength)
        }
        addView(GlassUi.switch(
            this@EffectsSettingsActivity,
            AppPrefs.hapticsEnabled(this@EffectsSettingsActivity)
        ) { enabled ->
            AppPrefs.setHapticsEnabled(this@EffectsSettingsActivity, enabled)
            controls.visibility = if (enabled) View.VISIBLE else View.GONE
        }.apply {
            text = getString(R.string.haptic_feedback)
            setTextColor(GlassUi.TEXT_PRIMARY)
            setPadding(0, dp(6), 0, dp(6))
        })
        addView(controls)
    }

    private fun transitionCard(): LinearLayout = GlassUi.glassCard(this).apply {
        addView(cardHeader("sparkles", "Chuyển động giữa các tab"))
        addView(hint("Hiệu ứng khi bạn chuyển tab trong bảng tiện ích."))
        val preview = TextView(this@EffectsSettingsActivity).apply {
            text = "Tab A → Tab B"
            textSize = 16f
            setTypeface(typeface, Typeface.BOLD)
            gravity = Gravity.CENTER
            setTextColor(GlassUi.TEXT_PRIMARY)
            background = GlassUi.glassSurface(this@EffectsSettingsActivity, 14)
            minHeight = dp(56)
        }
        val row = LinearLayout(this@EffectsSettingsActivity).apply { orientation = LinearLayout.HORIZONTAL }
        val options = listOf(
            "none" to "Không",
            "fade" to "Mờ dần",
            "slide" to "Trượt",
            "flip" to "Lật thẻ"
        )
        val chips = options.map { (key, text) ->
            chip(text) {
                AppPrefs.setTabTransition(this@EffectsSettingsActivity, key)
                render()
            }.apply {
                isSelected = AppPrefs.tabTransition(this@EffectsSettingsActivity) == key
            }
        }
        chips.forEachIndexed { index, view ->
            view.text = options[index].second
            val transition = AppPrefs.tabTransition(this@EffectsSettingsActivity)
            val selected = transition == options[index].first
            view.setTextColor(if (selected) GlassUi.ACCENT else GlassUi.TEXT_MUTED)
            view.background = GlassUi.tabSurface(this@EffectsSettingsActivity, selected)
            row.addView(view, LinearLayout.LayoutParams(0, dp(42), 1f).apply {
                if (index != chips.lastIndex) marginEnd = dp(4)
            })
        }
        addView(row, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply { topMargin = dp(10) })
        addView(preview, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply { topMargin = dp(10) })
        addView(GlassUi.actionButton(
            this@EffectsSettingsActivity,
            "Xem thử"
        ) {
            when (AppPrefs.tabTransition(this@EffectsSettingsActivity)) {
                "none" -> Unit
                "fade" -> {
                    preview.alpha = 0f
                    preview.animate().alpha(1f).setDuration(180L).start()
                }
                "slide" -> {
                    preview.translationX = dp(26).toFloat()
                    preview.alpha = 0.35f
                    preview.animate().translationX(0f).alpha(1f).setDuration(220L).start()
                }
                "flip" -> {
                    preview.cameraDistance = dp(8000).toFloat()
                    preview.rotationY = 65f
                    preview.alpha = 0.4f
                    preview.animate().rotationY(0f).alpha(1f).setDuration(240L).start()
                }
            }
        })
    }

    private fun blurModeLabel(mode: String): String = when (mode) {
        AppPrefs.BLUR_MODE_ACCESSIBILITY -> "Trợ năng"
        AppPrefs.BLUR_MODE_DEVELOPER -> "Nhà phát triển"
        AppPrefs.BLUR_MODE_SHIZUKU -> "Shizuku"
        else -> "Mặc định"
    }

    /** One-tap row to the exact system screen for the selected mode. */
    private fun modeShortcutRow(mode: String): LinearLayout? {
        val (text, action) = when (mode) {
            AppPrefs.BLUR_MODE_ACCESSIBILITY ->
                "Lối tắt: mở Cài đặt Trợ năng" to Settings.ACTION_ACCESSIBILITY_SETTINGS
            AppPrefs.BLUR_MODE_DEVELOPER ->
                "Lối tắt: mở Tùy chọn nhà phát triển" to
                    Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS
            AppPrefs.BLUR_MODE_SHIZUKU -> "Lối tắt: mở Shizuku / cấp quyền" to null
            else -> return null
        }
        return LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(12), 0, dp(12), 0)
            background = GlassUi.fieldBackground(this@EffectsSettingsActivity, 14)
            isClickable = true
            isFocusable = true
            addView(
                label(text, 12, GlassUi.ACCENT),
                LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            )
            addView(label("›", 15, GlassUi.ACCENT))
            setOnClickListener {
                if (action != null) openSystemSettings(action) else openShizuku()
            }
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                dp(40)
            ).apply { topMargin = dp(6) }
        }
    }

    private fun openShizuku() {
        HideFromRecents.beginExternalResult()
        val intent = packageManager.getLaunchIntentForPackage(FloatingApps.SHIZUKU_PACKAGE)
            ?: Intent(
                Intent.ACTION_VIEW,
                android.net.Uri.parse("https://shizuku.rikka.app/download/")
            )
        try {
            startActivity(intent)
        } catch (error: Exception) {
            HideFromRecents.endExternalResult()
            Toast.makeText(this, "Chưa mở được Shizuku, hãy cài Shizuku trước.", Toast.LENGTH_SHORT).show()
        }
    }

    /**
     * Small glass window shown when a picked blur mode still lacks its
     * prerequisite: a link to the exact system screen, the steps to enable it
     * underneath, and an ✕ in the header to close.
     */
    private fun showBlurModeHelp(mode: String) {
        val accessibilityMode = mode == AppPrefs.BLUR_MODE_ACCESSIBILITY
        val shizukuMode = mode == AppPrefs.BLUR_MODE_SHIZUKU
        val title = when {
            accessibilityMode -> "Bật Trợ năng cho Panels"
            shizukuMode -> "Bật Shizuku để ép làm mờ"
            else -> "Bật làm mờ nhà phát triển"
        }
        val dialog = Dialog(this)
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE)
        dialog.window?.apply {
            setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            addFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND)
            attributes = attributes.apply { dimAmount = 0.6f }
            setGravity(Gravity.CENTER)
        }
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            // Opaque card: the translucent glass let the settings behind show
            // through and made the steps hard to read.
            background = solidDialogCard(22)
            setPadding(dp(18), dp(14), dp(18), dp(14))
        }
        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            addView(
                label(title, 17, GlassUi.TEXT_PRIMARY, true),
                LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            )
            val close = FrameLayout(this@EffectsSettingsActivity).apply {
                background = GlassUi.fieldBackground(this@EffectsSettingsActivity, 16)
                isClickable = true
                isFocusable = true
                contentDescription = "Đóng"
                addView(
                    LucideGlyphView(this@EffectsSettingsActivity, "x", GlassUi.TEXT_SECONDARY),
                    FrameLayout.LayoutParams(dp(13), dp(13), Gravity.CENTER)
                )
                setOnClickListener { dialog.dismiss() }
            }
            addView(close, LinearLayout.LayoutParams(dp(30), dp(30)))
        }
        card.addView(header)
        card.addView(label(
            when {
                accessibilityMode ->
                    "Chế độ Dùng Trợ năng cần quyền Trợ năng để Panels tự chụp nền và làm mờ."
                shizukuMode ->
                    "Chế độ Dùng Shizuku ép bật lại làm mờ hệ thống trên máy tự tắt công tắc (vd One UI)."
                else ->
                    "Chế độ Dùng nhà phát triển chỉ dùng làm mờ của hệ thống, cần bật công tắc bên dưới."
            },
            12,
            GlassUi.TEXT_SECONDARY
        ).apply { setPadding(0, dp(8), 0, dp(2)) })
        val steps = when {
            accessibilityMode -> listOf(
                "1. Mở Cài đặt → Trợ năng (Hỗ trợ tiếp cận).",
                "2. Chọn Panels trong danh sách ứng dụng đã tải.",
                "3. Bật công tắc và đồng ý cho phép."
            )
            shizukuMode -> listOf(
                "1. Cài Shizuku và khởi động dịch vụ (Wireless debugging hoặc root).",
                "2. Mở Shizuku → cấp quyền cho Panels khi được hỏi.",
                "3. Chọn lại Dùng Shizuku; mỗi lần mở bảng Panels tự chạy \"wm disable-blur 0\"."
            )
            else -> listOf(
                "1. Cài đặt → Giới thiệu điện thoại → nhấn Số bản dựng 7 lần nếu chưa có Tùy chọn nhà phát triển.",
                "2. Mở Tùy chọn nhà phát triển → bật \"Cho phép làm mờ cửa sổ\".",
                "3. Giữ hiệu ứng chuyển động bật và tạm tắt tiết kiệm pin khi dùng."
            )
        }
        steps.forEach { line ->
            card.addView(label(line, 12, GlassUi.TEXT_MUTED).apply {
                setPadding(0, dp(3), 0, dp(3))
            })
        }
        if (shizukuMode && FloatingApps.shizukuInstalled(this) && !FloatingApps.shizukuReady()) {
            card.addView(GlassUi.actionButton(this, "Cấp quyền Shizuku") {
                dialog.dismiss()
                val ready = FloatingApps.requestShizukuPermission(this)
                Toast.makeText(
                    this,
                    if (ready) "Shizuku đã sẵn sàng." else "Làm theo hướng dẫn của Shizuku để cấp quyền.",
                    Toast.LENGTH_SHORT
                ).show()
                render()
            })
        }
        card.addView(GlassUi.actionButton(
            this,
            when {
                accessibilityMode -> "Mở cài đặt Trợ năng"
                shizukuMode -> "Mở Shizuku"
                else -> "Mở Tùy chọn nhà phát triển"
            }
        ) {
            dialog.dismiss()
            when {
                accessibilityMode -> openSystemSettings(Settings.ACTION_ACCESSIBILITY_SETTINGS)
                shizukuMode -> openShizuku()
                else -> openSystemSettings(Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS)
            }
        })
        dialog.setContentView(card)
        dialog.setCanceledOnTouchOutside(true)
        dialog.show()
        val metrics = resources.displayMetrics
        dialog.window?.setLayout(
            minOf((metrics.widthPixels * 0.9f).toInt(), dp(430)),
            WindowManager.LayoutParams.WRAP_CONTENT
        )
    }

    /** Fully opaque dialog surface so the text stays readable over any app. */
    private fun solidDialogCard(radiusDp: Int): GradientDrawable =
        GradientDrawable(
            GradientDrawable.Orientation.TOP_BOTTOM,
            intArrayOf(Color.argb(252, 20, 27, 39), Color.argb(252, 13, 20, 30))
        ).apply {
            cornerRadius = dp(radiusDp).toFloat()
            setStroke(dp(1).coerceAtLeast(1), Color.argb(64, 255, 255, 255))
        }

    private fun cardHeader(icon: String, title: String): LinearLayout =
        LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            addView(GlassUi.iconTile(this@EffectsSettingsActivity, icon, sizeDp = 36, glyphDp = 20))
            addView(
                GlassUi.cardTitle(this@EffectsSettingsActivity, title).apply {
                    setPadding(dp(12), 0, 0, 0)
                },
                LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            )
        }

    private fun chip(text: CharSequence, onClick: () -> Unit): TextView = TextView(this).apply {
        this.text = text
        textSize = 13f
        gravity = Gravity.CENTER
        setPadding(dp(8), dp(9), dp(8), dp(9))
        isClickable = true
        isFocusable = true
        setOnClickListener { onClick() }
    }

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

    private fun dp(value: Int): Int = GlassUi.dp(this, value)
}
