package com.manh.panelsassistive

import android.app.Activity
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
import rikka.shizuku.Shizuku

class AdvancedSettingsActivity : Activity() {
    private val shizukuPermissionListener =
        Shizuku.OnRequestPermissionResultListener { _, _ -> runOnUiThread { render() } }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.statusBarColor = GlassUi.PAGE_COLOR
        window.navigationBarColor = GlassUi.PAGE_COLOR
        try {
            Shizuku.addRequestPermissionResultListener(shizukuPermissionListener)
        } catch (_: Throwable) {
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

    override fun onResume() {
        super.onResume()
        render()
    }

    private fun exportBackup() {
        val intent = Intent(Intent.ACTION_CREATE_DOCUMENT)
            .addCategory(Intent.CATEGORY_OPENABLE)
            .setType("application/json")
            .putExtra(Intent.EXTRA_TITLE, "panels-assistive-settings.json")
        HideFromRecents.beginExternalResult()
        try {
            startActivityForResult(intent, REQUEST_EXPORT_SETTINGS)
        } catch (error: Exception) {
            HideFromRecents.endExternalResult()
            android.util.Log.e(TAG, "Unable to open the export picker", error)
            Toast.makeText(this, R.string.settings_file_error, Toast.LENGTH_LONG).show()
        }
    }

    private fun importBackup() {
        val intent = Intent(Intent.ACTION_OPEN_DOCUMENT)
            .addCategory(Intent.CATEGORY_OPENABLE)
            .setType("*/*")
            .putExtra(
                Intent.EXTRA_MIME_TYPES,
                arrayOf("application/json", "text/plain", "application/octet-stream")
            )
        HideFromRecents.beginExternalResult()
        try {
            startActivityForResult(intent, REQUEST_IMPORT_SETTINGS)
        } catch (error: Exception) {
            HideFromRecents.endExternalResult()
            android.util.Log.e(TAG, "Unable to open the import picker", error)
            Toast.makeText(this, R.string.settings_file_error, Toast.LENGTH_LONG).show()
        }
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        HideFromRecents.endExternalResult()
        if (AppPrefs.handleRestoreResult(this, requestCode, resultCode)) return
        if (resultCode != RESULT_OK) return
        val uri = data?.data ?: return
        when (requestCode) {
            REQUEST_EXPORT_SETTINGS -> try {
                val serialized = AppPrefs.exportSettings(this)
                if (serialized.isBlank()) throw java.io.IOException("Empty settings backup.")
                val output = contentResolver.openOutputStream(uri, "w")
                    ?: throw java.io.IOException("Unable to open the selected file.")
                output.use { it.write(serialized.toByteArray(Charsets.UTF_8)) }
                Toast.makeText(this, R.string.settings_exported, Toast.LENGTH_SHORT).show()
            } catch (error: Exception) {
                android.util.Log.e(TAG, "Unable to export settings", error)
                Toast.makeText(this, R.string.settings_file_error, Toast.LENGTH_LONG).show()
            }
            REQUEST_IMPORT_SETTINGS -> try {
                val input = contentResolver.openInputStream(uri)
                    ?: throw java.io.IOException("Unable to open the selected file.")
                val serialized = input.bufferedReader(Charsets.UTF_8).use {
                    it.readText().removePrefix("\uFEFF").trim()
                }
                if (serialized.isBlank()) throw java.io.IOException("Empty settings backup.")
                AppPrefs.importSettings(this, serialized)
                if (AppPrefs.floatBallEnabled(this)) {
                    if (Settings.canDrawOverlays(this)) {
                        FloatBallService.start(this)
                    } else {
                        AppPrefs.setPendingOverlayEnable(this, true)
                        startActivity(
                            Intent(
                                Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                                Uri.parse("package:$packageName")
                            )
                        )
                    }
                } else {
                    FloatBallService.stop(this)
                }
                Toast.makeText(this, R.string.settings_imported, Toast.LENGTH_SHORT).show()
                render()
                AppPrefs.restoreWidgets(this)
            } catch (error: Exception) {
                android.util.Log.e(TAG, "Unable to import settings", error)
                Toast.makeText(this, R.string.settings_file_error, Toast.LENGTH_LONG).show()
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
            getString(R.string.advanced_settings_title),
            "Quyền hệ thống, ô cài đặt nhanh, sao lưu và trạng thái dự án."
        ))
        root.addView(permissionsCard())
        root.addView(recentsCard())
        root.addView(notificationCard())
        root.addView(freeformCard())
        root.addView(rotationCard())
        root.addView(tilesCard())
        root.addView(widgetPromptCard())
        root.addView(backupCard())
        root.addView(statusCard())
        setContentView(ScrollView(this).apply { addView(root) })
    }

    private fun permissionsCard(): LinearLayout = GlassUi.glassCard(this).apply {
        addView(cardHeader("shield", getString(R.string.permissions_section)))
        addView(label(getString(R.string.overlay_permission_title), 15, GlassUi.TEXT_PRIMARY, true).apply {
            setPadding(0, dp(10), 0, 0)
        })
        addView(label(
            getString(
                if (Settings.canDrawOverlays(this@AdvancedSettingsActivity)) {
                    R.string.overlay_permission_granted
                } else {
                    R.string.overlay_permission_required
                }
            ),
            13,
            GlassUi.TEXT_SECONDARY
        ).apply { setPadding(0, dp(4), 0, dp(4)) })
        if (!Settings.canDrawOverlays(this@AdvancedSettingsActivity)) {
            addView(GlassUi.actionButton(
                this@AdvancedSettingsActivity,
                getString(R.string.grant_overlay_permission)
            ) {
                startActivity(
                    Intent(
                        Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                        Uri.parse("package:$packageName")
                    )
                )
            })
        }
        addView(label(getString(R.string.accessibility_optional_title), 15, GlassUi.TEXT_PRIMARY, true).apply {
            setPadding(0, dp(14), 0, 0)
        })
        addView(label(
            getString(
                if (AccessibilityActionService.isEnabled(this@AdvancedSettingsActivity)) {
                    R.string.accessibility_enabled
                } else {
                    R.string.accessibility_disabled
                }
            ),
            13,
            GlassUi.TEXT_SECONDARY
        ).apply { setPadding(0, dp(4), 0, dp(4)) })
        addView(GlassUi.actionRow(
            this@AdvancedSettingsActivity,
            getString(R.string.open_accessibility_settings),
            getString(R.string.open_battery_optimization_settings),
            onFirst = { ActionDispatcher.openAccessibilitySettings(this@AdvancedSettingsActivity) },
            onSecond = {
                val intent = Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                if (intent.resolveActivity(packageManager) != null) {
                    startActivity(intent)
                } else {
                    startActivity(
                        Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS)
                            .setData(Uri.parse("package:$packageName"))
                            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    )
                }
            }
        ))
        addView(label(getString(R.string.accessibility_optional_description), 12, GlassUi.TEXT_MUTED).apply {
            setPadding(0, dp(8), 0, 0)
        })
    }

    private fun recentsCard(): LinearLayout = GlassUi.glassCard(this).apply {
        addView(cardHeader("eye-off", "Ứng dụng"))
        addView(GlassUi.switch(
            this@AdvancedSettingsActivity,
            AppPrefs.hideFromRecents(this@AdvancedSettingsActivity)
        ) { enabled ->
            AppPrefs.setHideFromRecents(this@AdvancedSettingsActivity, enabled)
        }.apply {
            text = "Tự động ẩn khỏi màn hình gần đây"
            setTextColor(GlassUi.TEXT_PRIMARY)
        })
        addView(label(
            "Khi rời ứng dụng, tác vụ được đóng và xoá khỏi danh sách ứng dụng gần đây.",
            12,
            GlassUi.TEXT_MUTED
        ).apply { setPadding(0, dp(6), 0, 0) })
    }

    /** Hides the mandatory foreground-service card as far as Android allows. */
    private fun notificationCard(): LinearLayout = GlassUi.glassCard(this).apply {
        val activity = this@AdvancedSettingsActivity
        addView(cardHeader("bell-off", "Thông báo bóng nổi"))
        addView(label(
            "Bóng nổi cần một thông báo dịch vụ để hệ thống giữ nó chạy. Khi bật ẩn, thông báo " +
                "thu về mức tối thiểu: không âm thanh, không huy hiệu, không icon trên thanh trạng thái " +
                "(một số máy vẫn hiện trong khay thông báo hoặc trình quản lý tác vụ).",
            13,
            GlassUi.TEXT_SECONDARY
        ).apply { setPadding(0, dp(8), 0, dp(6)) })
        addView(LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            addView(label("Ẩn thông báo bóng nổi đang hoạt động", 14, GlassUi.TEXT_PRIMARY),
                LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
            addView(GlassUi.switch(activity, AppPrefs.hideFloatNotification(activity)) { on ->
                AppPrefs.setHideFloatNotification(activity, on)
                FloatBallService.refreshNotification(activity)
            })
        })
    }

    private fun freeformCard(): LinearLayout = GlassUi.glassCard(this).apply {
        val activity = this@AdvancedSettingsActivity
        addView(cardHeader("app-window", "Cửa sổ tự do"))
        addView(label(
            "Mở app trên bảng tiện ích/bảng mở rộng trong cửa sổ nổi. Bật là áp dụng ngay. " +
                "Cửa sổ tự do cho app/lối tắt của thao tác được bật riêng trong Thao tác và cử chỉ.",
            13,
            GlassUi.TEXT_SECONDARY
        ).apply { setPadding(0, dp(8), 0, dp(6)) })
        addView(LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            addView(label("Bật cửa sổ tự do cho bảng", 14, GlassUi.TEXT_PRIMARY),
                LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
            addView(GlassUi.switch(activity, AppPrefs.freeformApps(activity)) { on ->
                AppPrefs.setFreeformApps(activity, on)
                if (on) {
                    if (AppPrefs.freeformPolicy(activity) == FloatingApps.Policy.ALWAYS_FULLSCREEN.id) {
                        AppPrefs.setFreeformPolicy(activity, FloatingApps.Policy.ALWAYS_FREE_WINDOW.id)
                    }
                    FloatingApps.enableFreeformSupport()
                    if (FloatingApps.shizukuInstalled(activity) && !FloatingApps.shizukuReady()) {
                        FloatingApps.requestShizukuPermission(activity)
                    }
                }
                render()
            })
        })
        addView(LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(12), 0, dp(4))
            isClickable = true
            isFocusable = true
            addView(label("Cài đặt cửa sổ tự do", 14, GlassUi.TEXT_PRIMARY),
                LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
            addView(LucideGlyphView(activity, "chevron-right", GlassUi.TEXT_MUTED),
                LinearLayout.LayoutParams(dp(18), dp(18)))
            setOnClickListener {
                startActivity(Intent(activity, FreeformSettingsActivity::class.java))
            }
        })
    }

    /** Dedicated section: optional Shizuku fallback for ROMs that block the guard overlay. */
    private fun rotationCard(): LinearLayout = GlassUi.glassCard(this).apply {
        val activity = this@AdvancedSettingsActivity
        addView(cardHeader("refresh-cw", getString(R.string.rotation_shizuku_section)))
        addView(label(getString(R.string.rotation_shizuku_description), 13, GlassUi.TEXT_SECONDARY).apply {
            setPadding(0, dp(8), 0, dp(6))
        })
        val installed = FloatingApps.shizukuInstalled(activity)
        val ready = FloatingApps.shizukuReady()
        addView(label(
            getString(
                when {
                    ready -> R.string.rotation_shizuku_ready
                    installed -> R.string.rotation_shizuku_not_granted
                    else -> R.string.rotation_shizuku_missing
                }
            ),
            13,
            GlassUi.TEXT_SECONDARY
        ).apply { setPadding(0, dp(2), 0, dp(4)) })
        addView(LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            addView(
                label(getString(R.string.rotation_use_shizuku), 14, GlassUi.TEXT_PRIMARY),
                LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            )
            addView(GlassUi.switch(activity, AppPrefs.rotationShizukuFallback(activity)) { on ->
                AppPrefs.setRotationShizukuFallback(activity, on)
                if (on) FloatingApps.requestShizukuPermission(activity)
            })
        })
        if (installed && !ready) {
            addView(GlassUi.actionButton(
                activity,
                getString(R.string.rotation_shizuku_grant)
            ) { FloatingApps.requestShizukuPermission(activity) })
        }
        addView(label(getString(R.string.rotation_shizuku_footnote), 12, GlassUi.TEXT_MUTED).apply {
            setPadding(0, dp(6), 0, 0)
        })
    }

    private fun tilesCard(): LinearLayout = GlassUi.glassCard(this).apply {
        addView(cardHeader("layout-grid", getString(R.string.quick_settings_section)))
        addView(label(getString(R.string.quick_settings_description), 13, GlassUi.TEXT_SECONDARY).apply {
            setPadding(0, dp(8), 0, dp(4))
        })
        addView(GlassUi.actionRow(
            this@AdvancedSettingsActivity,
            getString(R.string.add_panels_tile),
            getString(R.string.add_accessibility_tile),
            onFirst = {
                QuickSettingsTiles.requestAdd(this@AdvancedSettingsActivity, accessibilityTile = false)
            },
            onSecond = {
                QuickSettingsTiles.requestAdd(this@AdvancedSettingsActivity, accessibilityTile = true)
            }
        ))
    }

    /** Re-enables the short "Add this widget?" question after it was skipped. */
    private fun widgetPromptCard(): LinearLayout = GlassUi.glassCard(this).apply {
        val activity = this@AdvancedSettingsActivity
        addView(cardHeader("layout-grid", "Widget màn hình chính"))
        addView(label(
            "Hỏi một câu ngắn trước khi tạo widget và xin quyền hiển thị. " +
                "Tắt để lần sau bấm Thêm là tạo và cho phép luôn.",
            13,
            GlassUi.TEXT_SECONDARY
        ).apply { setPadding(0, dp(8), 0, dp(6)) })
        addView(LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            addView(label("Hỏi trước khi thêm tiện ích", 14, GlassUi.TEXT_PRIMARY),
                LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
            addView(GlassUi.switch(activity, AppPrefs.widgetConfirmEnabled(activity)) { on ->
                AppPrefs.setWidgetConfirmEnabled(activity, on)
            })
        })
    }

    private fun backupCard(): LinearLayout = GlassUi.glassCard(this).apply {
        addView(cardHeader("download", getString(R.string.settings_backup_section)))
        addView(GlassUi.actionRow(
            this@AdvancedSettingsActivity,
            getString(R.string.export_settings),
            getString(R.string.import_settings),
            prominentFirst = true,
            onFirst = { exportBackup() },
            onSecond = {
                GlassDialogs.confirm(
                    this@AdvancedSettingsActivity,
                    getString(R.string.import_settings),
                    getString(R.string.import_settings_confirmation)
                ) { importBackup() }
            }
        ))
    }

    private fun statusCard(): LinearLayout = GlassUi.glassCard(this).apply {
        addView(cardHeader("info", getString(R.string.project_status_section)))
        addView(label(getString(R.string.implemented_title), 15, GlassUi.TEXT_PRIMARY, true).apply {
            setPadding(0, dp(8), 0, 0)
        })
        addView(label(getString(R.string.implemented_description), 13, GlassUi.TEXT_SECONDARY).apply {
            setPadding(0, dp(4), 0, 0)
        })
    }

    private fun cardHeader(icon: String, title: String): LinearLayout =
        LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            addView(GlassUi.iconTile(this@AdvancedSettingsActivity, icon, sizeDp = 36, glyphDp = 20))
            addView(
                GlassUi.cardTitle(this@AdvancedSettingsActivity, title).apply {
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
        private const val TAG = "AdvancedSettingsActivity"
        private const val REQUEST_EXPORT_SETTINGS = 45
        private const val REQUEST_IMPORT_SETTINGS = 46
    }
}
