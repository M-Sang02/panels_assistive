package com.manh.panelsassistive

import android.app.Activity
import android.content.Intent
import android.graphics.Typeface
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast

/**
 * Settings for the built-in home screen. The card order is the same as the
 * long-press menu: basic launcher options first, everything extra grouped
 * under "Thêm cài đặt" (opened when the menu sends EXTRA_ADVANCED).
 */
class LauncherSettingsActivity : Activity() {
    private var advancedJump = false
    private var lastScroll: ScrollView? = null
    private var advancedView: View? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.statusBarColor = GlassUi.PAGE_COLOR
        window.navigationBarColor = GlassUi.PAGE_COLOR
        advancedJump = intent.getBooleanExtra(EXTRA_ADVANCED, false)
        render()
    }

    override fun onResume() {
        super.onResume()
        render()
        // The menu's "Thêm cài đặt" entry scrolls straight to the advanced card,
        // after the resume re-render so the offset lands on the live ScrollView.
        if (advancedJump) {
            advancedJump = false
            intent.removeExtra(EXTRA_ADVANCED)
            val scroll = lastScroll
            val target = advancedView
            if (scroll != null && target != null) {
                // Delay one frame so the re-rendered content has been measured.
                scroll.postDelayed({ scroll.smoothScrollTo(0, target.top) }, 160L)
            }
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
            "Cài đặt launcher",
            "Trang ứng dụng, dock, thanh tìm kiếm, hiệu ứng mở app và lối tắt hệ thống."
        ))
        root.addView(gridCard())
        root.addView(clockCard())
        val advanced = advancedCard()
        root.addView(advanced)
        val scroll = ScrollView(this).apply { addView(root) }
        lastScroll = scroll
        advancedView = advanced
        GlassUi.setPageContent(this, scroll)
    }

    private fun gridCard(): LinearLayout = GlassUi.glassCard(this).apply {
        addView(cardHeader("layout-grid", "Lưới ứng dụng"))
        addView(hint("Số cột của màn hình chính. Tự động chọn theo chiều rộng màn hình."))
        val row = LinearLayout(this@LauncherSettingsActivity).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, dp(6), 0, 0)
        }
        val options = listOf(
            0 to "Tự động",
            4 to "4",
            5 to "5",
            6 to "6"
        )
        val current = AppPrefs.launcherColumns(this@LauncherSettingsActivity)
        options.forEachIndexed { index, (value, text) ->
            val selected = current == value
            row.addView(chip(text) {
                AppPrefs.setLauncherColumns(this@LauncherSettingsActivity, value)
                render()
            }.apply {
                setTextColor(if (selected) GlassUi.ACCENT else GlassUi.TEXT_MUTED)
                background = GlassUi.tabSurface(this@LauncherSettingsActivity, selected)
            }, LinearLayout.LayoutParams(0, dp(40), 1f).apply {
                if (index != options.lastIndex) marginEnd = dp(4)
            })
        }
        addView(row)
    }

    private fun clockCard(): LinearLayout = GlassUi.glassCard(this).apply {
        addView(cardHeader("clock", "Màn hình chính"))
        addView(styledSwitch(
            "Hiện đồng hồ và ngày",
            AppPrefs.launcherShowClock(this@LauncherSettingsActivity)
        ) { AppPrefs.setLauncherShowClock(this@LauncherSettingsActivity, it) })
        addView(styledSwitch(
            "Hiện tên ứng dụng",
            AppPrefs.launcherShowLabels(this@LauncherSettingsActivity)
        ) { AppPrefs.setLauncherShowLabels(this@LauncherSettingsActivity, it) })
        addView(styledSwitch(
            "Hiện thanh tìm kiếm trên màn hình chính",
            AppPrefs.launcherSearchBar(this@LauncherSettingsActivity)
        ) { AppPrefs.setLauncherSearchBar(this@LauncherSettingsActivity, it) })
        addView(styledSwitch(
            "Nền mờ khi mở menu nhấn giữ",
            AppPrefs.launcherMenuBlur(this@LauncherSettingsActivity)
        ) { AppPrefs.setLauncherMenuBlur(this@LauncherSettingsActivity, it) })
        addView(styledSwitch(
            "Hiệu ứng kính mờ (dock, ngăn kéo, thư mục)",
            AppPrefs.glassBlurEnabled(this@LauncherSettingsActivity)
        ) { AppPrefs.setGlassBlurEnabled(this@LauncherSettingsActivity, it) })
        addView(hint(
            "Vuốt ngang để chuyển trang, vuốt lên để mở ngăn kéo ứng dụng. Nhấn giữ ứng dụng " +
                "để ghim vào dock, tạo thư mục hoặc xem thông tin."
        ))
        addView(hint(
            "Kính mờ dùng ảnh nền đã làm mờ sẵn và tự tắt khi bật tiết kiệm pin, nên máy yếu " +
                "vẫn mượt. Menu nhấn giữ vẫn dùng ảnh chụp màn hình, không cần máy hỗ trợ làm mờ hệ thống."
        ))
    }

    private fun advancedCard(): LinearLayout = GlassUi.glassCard(this).apply {
        addView(cardHeader("ellipsis", "Thêm cài đặt"))
        addView(label("Hiệu ứng mở ứng dụng", 13, GlassUi.TEXT_SECONDARY).apply {
            setPadding(0, dp(8), 0, dp(4))
        })
        val row = LinearLayout(this@LauncherSettingsActivity).apply {
            orientation = LinearLayout.HORIZONTAL
        }
        val options = listOf(
            "none" to "Không",
            "fade" to "Mờ dần",
            "zoom" to "Thu nhỏ"
        )
        val current = AppPrefs.launcherOpenEffect(this@LauncherSettingsActivity)
        options.forEachIndexed { index, (value, text) ->
            val selected = current == value
            row.addView(chip(text) {
                AppPrefs.setLauncherOpenEffect(this@LauncherSettingsActivity, value)
                render()
            }.apply {
                setTextColor(if (selected) GlassUi.ACCENT else GlassUi.TEXT_MUTED)
                background = GlassUi.tabSurface(this@LauncherSettingsActivity, selected)
            }, LinearLayout.LayoutParams(0, dp(40), 1f).apply {
                if (index != options.lastIndex) marginEnd = dp(4)
            })
        }
        addView(row)
        val preview = TextView(this@LauncherSettingsActivity).apply {
            text = "Mở ứng dụng"
            textSize = 15f
            setTypeface(typeface, Typeface.BOLD)
            gravity = Gravity.CENTER
            setTextColor(GlassUi.TEXT_PRIMARY)
            background = GlassUi.glassSurface(this@LauncherSettingsActivity, 14)
            minHeight = dp(54)
            setPadding(dp(12), dp(14), dp(12), dp(14))
        }
        addView(preview, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply { topMargin = dp(8) })
        addView(GlassUi.actionButton(this@LauncherSettingsActivity, "Xem thử") {
            when (AppPrefs.launcherOpenEffect(this@LauncherSettingsActivity)) {
                "none" -> Toast.makeText(
                    this@LauncherSettingsActivity,
                    "Hiệu ứng đang tắt",
                    Toast.LENGTH_SHORT
                ).show()
                "zoom" -> {
                    preview.scaleX = 0.9f
                    preview.scaleY = 0.9f
                    preview.alpha = 0.3f
                    preview.animate().scaleX(1f).scaleY(1f).alpha(1f)
                        .setDuration(320L).start()
                }
                else -> {
                    preview.alpha = 0.2f
                    preview.animate().alpha(1f).setDuration(320L).start()
                }
            }
        })
        addView(GlassUi.divider(this@LauncherSettingsActivity))
        addView(GlassUi.actionButton(
            this@LauncherSettingsActivity,
            "Giao diện & gói icon"
        ) { startActivity(Intent(this@LauncherSettingsActivity, ThemeSettingsActivity::class.java)) })
        addView(GlassUi.actionButton(
            this@LauncherSettingsActivity,
            "Hiệu ứng chung của ứng dụng"
        ) { startActivity(Intent(this@LauncherSettingsActivity, EffectsSettingsActivity::class.java)) })
        addView(GlassUi.actionButton(
            this@LauncherSettingsActivity,
            "Đặt Panels làm launcher mặc định",
            prominent = true
        ) {
            PanelsHomeActivity.openDefaultHomeSettings(this@LauncherSettingsActivity)
        })
        addView(hint("Nhấn giữ widget để di chuyển, đổi kích thước hoặc xoá; nhấn giữ lối tắt để bỏ ghim."))
        addView(GlassUi.actionButton(this@LauncherSettingsActivity, "Đặt lại dock về mặc định") {
            AppPrefs.resetLauncherDock(this@LauncherSettingsActivity)
            Toast.makeText(
                this@LauncherSettingsActivity,
                "Dock sẽ dùng lại 4 ứng dụng đầu tiên",
                Toast.LENGTH_SHORT
            ).show()
            render()
        })
        addView(GlassUi.actionButton(this@LauncherSettingsActivity, "Đặt lại cài đặt launcher") {
            AppPrefs.setLauncherColumns(this@LauncherSettingsActivity, 0)
            AppPrefs.setLauncherShowClock(this@LauncherSettingsActivity, true)
            AppPrefs.setLauncherShowLabels(this@LauncherSettingsActivity, true)
            AppPrefs.setLauncherSearchBar(this@LauncherSettingsActivity, true)
            AppPrefs.setLauncherOpenEffect(this@LauncherSettingsActivity, "fade")
            AppPrefs.setLauncherMenuBlur(this@LauncherSettingsActivity, true)
            AppPrefs.setGlassBlurEnabled(this@LauncherSettingsActivity, true)
            AppPrefs.resetLauncherDock(this@LauncherSettingsActivity)
            Toast.makeText(
                this@LauncherSettingsActivity,
                "Đã đặt lại cài đặt launcher",
                Toast.LENGTH_SHORT
            ).show()
            render()
        })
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

    private fun styledSwitch(title: String, checked: Boolean, onChanged: (Boolean) -> Unit) =
        GlassUi.switch(this, checked, onChanged).apply {
            text = title
            setTextColor(GlassUi.TEXT_PRIMARY)
            setPadding(0, dp(6), 0, dp(6))
        }

    private fun cardHeader(icon: String, title: String): LinearLayout =
        LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            addView(GlassUi.iconTile(this@LauncherSettingsActivity, icon, sizeDp = 36, glyphDp = 20))
            addView(
                GlassUi.cardTitle(this@LauncherSettingsActivity, title).apply {
                    setPadding(dp(12), 0, 0, 0)
                },
                LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            )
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

    companion object {
        const val EXTRA_ADVANCED = "com.manh.panelsassistive.extra.LAUNCHER_ADVANCED"
    }
}
