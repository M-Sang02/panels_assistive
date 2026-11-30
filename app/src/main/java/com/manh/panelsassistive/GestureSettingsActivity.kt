package com.manh.panelsassistive

import android.app.Activity
import android.app.AlertDialog
import android.app.role.RoleManager
import android.content.Intent
import android.content.pm.ShortcutInfo
import android.content.pm.ShortcutManager
import android.graphics.Typeface
import android.graphics.drawable.Icon
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast

class GestureSettingsActivity : Activity() {
    /** Set when the user leaves for accessibility settings; applied on return. */
    private var pendingAccessibilityCommit: (() -> Unit)? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.statusBarColor = GlassUi.PAGE_COLOR
        window.navigationBarColor = GlassUi.PAGE_COLOR
        render()
    }

    override fun onResume() {
        super.onResume()
        val pending = pendingAccessibilityCommit
        if (pending != null) {
            pendingAccessibilityCommit = null
            // Apply on return only when the permission was actually granted;
            // a cancelled trip must not fire later on an unrelated resume.
            if (AccessibilityActionService.isEnabled(this)) pending()
        }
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
            "Thao tác và cử chỉ",
            "Gán hành động cho chạm bóng nổi và nút trợ lý."
        ))
        root.addView(gestureCard())
        root.addView(quickTileCard())
        root.addView(shortcutCard())
        root.addView(assistantCard())
        root.addView(freeformActionCard())
        setContentView(ScrollView(this).apply { addView(root) })
    }

    /** Remembered open/closed state per section so a re-render alone never collapses it. */
    private val expandedSections = mutableMapOf<String, Boolean>()

    /**
     * Glass card whose content sits behind an icon + title header; tapping the
     * header expands or hides it again. Sections start open unless [collapsed].
     */
    private fun collapsibleCard(
        icon: String,
        title: String,
        collapsed: Boolean = false,
        build: LinearLayout.() -> Unit
    ): LinearLayout = GlassUi.glassCard(this).apply {
        val activity = this@GestureSettingsActivity
        val expanded = expandedSections[title] ?: !collapsed
        val body = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            visibility = if (expanded) View.VISIBLE else View.GONE
            build()
        }
        val arrow = LucideGlyphView(activity, "chevron-down", GlassUi.TEXT_MUTED).apply {
            rotation = if (expanded) 180f else 0f
        }
        addView(LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            isClickable = true
            isFocusable = true
            addView(GlassUi.iconTile(activity, icon, sizeDp = 34, glyphDp = 18))
            addView(
                label(title, 16, GlassUi.TEXT_PRIMARY, true).apply {
                    setPadding(dp(10), 0, 0, 0)
                },
                LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            )
            addView(arrow, LinearLayout.LayoutParams(dp(18), dp(18)))
            setOnClickListener {
                val show = body.visibility != View.VISIBLE
                body.visibility = if (show) View.VISIBLE else View.GONE
                arrow.rotation = if (show) 180f else 0f
                expandedSections[title] = show
            }
        })
        addView(body)
    }

    private fun gestureCard(): LinearLayout = collapsibleCard("hand", getString(R.string.gestures_section)) {
        addView(hint("Chạm, chạm đôi, chạm ba và nhấn giữ trên bóng nổi."))
        addGestureSelector(Gesture.SINGLE_TAP, R.string.single_tap)
        addGestureSelector(Gesture.DOUBLE_TAP, R.string.double_tap)
        addGestureSelector(Gesture.TRIPLE_TAP, R.string.triple_tap)
        addGestureSelector(Gesture.LONG_PRESS, R.string.long_press)
        addView(label("Cử chỉ chạm tuỳ chỉnh", 15, GlassUi.TEXT_PRIMARY, true).apply {
            setPadding(0, dp(16), 0, dp(2))
        })
        addCustomTapSection()
    }

    private fun LinearLayout.addGestureSelector(gesture: Gesture, title: Int) {
        addView(label(getString(title), 14, GlassUi.TEXT_PRIMARY, true).apply {
            setPadding(0, dp(10), 0, dp(5))
        })
        val defaultAction = when (gesture) {
            Gesture.SINGLE_TAP -> ActionDispatcher.WIDGET_POPUP
            Gesture.DOUBLE_TAP -> ActionDispatcher.FLASHLIGHT
            Gesture.TRIPLE_TAP -> ActionDispatcher.EXPANSION_PANEL
            Gesture.LONG_PRESS -> ActionDispatcher.TOGGLE_FLOAT_BALL
            Gesture.SWIPE_UP -> ActionDispatcher.WIDGET_POPUP
        }
        val savedAction = AppPrefs.action(this@GestureSettingsActivity, gesture, defaultAction)
        addView(actionSpinner(savedAction, pickerTarget = gesture.preferenceKey) { action ->
            AppPrefs.setAction(this@GestureSettingsActivity, gesture, action)
            if (action == ActionDispatcher.BACKGROUND_RECORDING) requestRecordingPermission()
        })
    }

    /**
     * Action-only freeform. Kept apart from the panel switches in the freeform
     * settings so changing it here never alters the widget/expansion panels.
     */
    private fun freeformActionCard(): LinearLayout = collapsibleCard(
        "app-window",
        "Cửa sổ tự do cho hành động",
        collapsed = true
    ) {
        addView(hint(
            "Chỉ áp dụng cho app/lối tắt được chọn cho thao tác bóng nổi hoặc thay trợ lý. " +
                "Độc lập với cửa sổ tự do của bảng tiện ích/bảng mở rộng."
        ))
        addView(actionFreeformSwitch(
            "App mở bằng thao tác",
            AppPrefs.freeformActionApps(this@GestureSettingsActivity)
        ) { enabled ->
            AppPrefs.setFreeformActionApps(this@GestureSettingsActivity, enabled)
            if (enabled) prepareFreeformSupport()
        })
        addView(actionFreeformSwitch(
            "Lối tắt mở bằng thao tác",
            AppPrefs.freeformShortcuts(this@GestureSettingsActivity)
        ) { enabled ->
            AppPrefs.setFreeformShortcuts(this@GestureSettingsActivity, enabled)
            if (enabled) prepareFreeformSupport()
        })
    }

    private fun actionFreeformSwitch(
        title: String,
        checked: Boolean,
        onChanged: (Boolean) -> Unit
    ): View = GlassUi.switch(this, checked) { onChanged(it) }.apply {
        text = title
        setTextColor(GlassUi.TEXT_PRIMARY)
        setPadding(0, dp(10), 0, dp(6))
    }

    private fun prepareFreeformSupport() {
        FloatingApps.enableFreeformSupport()
        if (FloatingApps.shizukuInstalled(this) && !FloatingApps.shizukuReady()) {
            FloatingApps.requestShizukuPermission(this)
        }
    }

    private fun LinearLayout.addCustomTapSection() {
        addView(hint(
            "Thêm cử chỉ theo số lần chạm bóng nổi (từ 4 lần trở lên). Mỗi số lần chạm " +
                "chỉ tạo được một cử chỉ; bấm X để xoá."
        ))
        val gestures = AppPrefs.tapGestures(this@GestureSettingsActivity)
        if (gestures.isEmpty()) {
            addView(label("Chưa có cử chỉ tuỳ chỉnh.", 13, GlassUi.TEXT_MUTED).apply {
                setPadding(0, dp(6), 0, dp(6))
            })
        }
        gestures.forEach { gesture ->
            addView(LinearLayout(this@GestureSettingsActivity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(0, dp(8), 0, 0)
                addView(
                    label("Chạm ${gesture.count} lần", 14, GlassUi.TEXT_PRIMARY, true),
                    LinearLayout.LayoutParams(dp(104), LinearLayout.LayoutParams.WRAP_CONTENT)
                )
                addView(
                    actionSpinner(
                        gesture.action,
                        pickerTarget = WidgetPickerActivity.ACTION_PICKER_TAP_PREFIX + gesture.count
                    ) { action ->
                        AppPrefs.setTapGesture(this@GestureSettingsActivity, gesture.count, action)
                        if (action == ActionDispatcher.BACKGROUND_RECORDING) requestRecordingPermission()
                    },
                    LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                )
                addView(
                    deleteTapButton(gesture.count),
                    LinearLayout.LayoutParams(dp(36), dp(36)).apply { marginStart = dp(6) }
                )
            })
        }
        addView(GlassUi.actionButton(
            this@GestureSettingsActivity,
            "Thêm cử chỉ",
            prominent = true
        ) { addTapGesture() })
    }

    private fun deleteTapButton(count: Int): View = FrameLayout(this).apply {
        contentDescription = "Xoá cử chỉ chạm $count lần"
        isClickable = true
        isFocusable = true
        addView(
            LucideGlyphView(this@GestureSettingsActivity, "x", GlassUi.ACCENT),
            FrameLayout.LayoutParams(dp(18), dp(18), Gravity.CENTER)
        )
        setOnClickListener {
            AppPrefs.removeTapGesture(this@GestureSettingsActivity, count)
            render()
        }
    }

    private fun addTapGesture() {
        val existing = AppPrefs.tapGestures(this).map { it.count }.toSet()
        val sheet = GlassDialogs.sheet(
            this,
            "Cử chỉ chạm tuỳ chỉnh",
            "Nhập số lần chạm (từ 4 đến 9) rồi xác nhận để chọn thao tác.",
            cancelLabel = null
        )
        val countField = EditText(this).apply {
            background = GlassUi.fieldBackground(this@GestureSettingsActivity, 14)
            hint = "Số lần chạm"
            setHintTextColor(GlassUi.TEXT_MUTED)
            setTextColor(GlassUi.TEXT_PRIMARY)
            textSize = 16f
            inputType = InputType.TYPE_CLASS_NUMBER
            gravity = Gravity.CENTER
            setSingleLine()
            setPadding(0, dp(10), 0, dp(10))
        }
        sheet.content.addView(countField, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply { topMargin = dp(8) })
        fun confirm() {
            val count = countField.text.toString().toIntOrNull()
            when {
                count == null || count !in 4..9 -> Toast.makeText(
                    this,
                    "Nhập số lần chạm từ 4 đến 9",
                    Toast.LENGTH_SHORT
                ).show()
                count in existing -> Toast.makeText(
                    this,
                    "Cử chỉ này đã tồn tại",
                    Toast.LENGTH_SHORT
                ).show()
                else -> {
                    sheet.dismiss()
                    pickTapGestureAction(count)
                }
            }
        }
        sheet.content.addView(LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(12), 0, dp(10))
            addView(
                GlassDialogs.roundButton(this@GestureSettingsActivity, "x", prominent = false) {
                    sheet.dismiss()
                },
                LinearLayout.LayoutParams(0, dp(52), 1f)
            )
            addView(
                GlassDialogs.roundButton(this@GestureSettingsActivity, "check", prominent = true) {
                    confirm()
                },
                LinearLayout.LayoutParams(0, dp(52), 1f).apply { marginStart = dp(10) }
            )
        })
        sheet.show()
    }

    private fun pickTapGestureAction(count: Int) {
        showActionPicker(
            ActionDispatcher.NONE,
            includeAssistant = true,
            pickerTarget = WidgetPickerActivity.ACTION_PICKER_TAP_PREFIX + count
        ) { choice ->
            if (choice.id == ActionDispatcher.NONE) {
                AppPrefs.removeTapGesture(this, count)
                render()
                return@showActionPicker
            }
            AppPrefs.setTapGesture(this, count, choice.id)
            if (choice.id == ActionDispatcher.BACKGROUND_RECORDING) requestRecordingPermission()
            render()
        }
    }

    private fun quickTileCard(): LinearLayout = collapsibleCard("grid-2x2", "Cài đặt nhanh") {
        addView(hint(
            "Tạo một ô trong bảng cài đặt nhanh. Icon của ô lấy theo hành động 1; " +
                "chạm để chạy hành động 1, nhấn giữ để chạy hành động 2."
        ))
        addView(label("Hành động 1 · Chạm trên ô", 14, GlassUi.TEXT_PRIMARY, true).apply {
            setPadding(0, dp(10), 0, dp(5))
        })
        addView(actionSpinner(
            AppPrefs.quickTilePrimaryAction(this@GestureSettingsActivity),
            pickerTarget = WidgetPickerActivity.ACTION_PICKER_QUICK_TILE_PRIMARY
        ) { action ->
            AppPrefs.setQuickTilePrimaryAction(this@GestureSettingsActivity, action)
            if (action == ActionDispatcher.BACKGROUND_RECORDING) requestRecordingPermission()
            QuickSettingsTiles.updateListeningServices(this@GestureSettingsActivity)
        })
        addView(label("Hành động 2 · Nhấn giữ trên ô", 14, GlassUi.TEXT_PRIMARY, true).apply {
            setPadding(0, dp(12), 0, dp(5))
        })
        addView(actionSpinner(
            AppPrefs.quickTileSecondaryAction(this@GestureSettingsActivity),
            pickerTarget = WidgetPickerActivity.ACTION_PICKER_QUICK_TILE_SECONDARY
        ) { action ->
            AppPrefs.setQuickTileSecondaryAction(this@GestureSettingsActivity, action)
            if (action == ActionDispatcher.BACKGROUND_RECORDING) requestRecordingPermission()
        })
        addView(GlassUi.actionButton(
            this@GestureSettingsActivity,
            "Thêm ô vào cài đặt nhanh",
            prominent = true
        ) { QuickSettingsTiles.requestAddQuickAction(this@GestureSettingsActivity) })
        addView(hint(
            "Android không cho ô cài đặt nhanh nhận nhấn giữ trực tiếp; " +
                "nhấn giữ ô sẽ mở màn hình ẩn chạy hành động 2 (một số ROM có thể mở cài đặt ô thay thế)."
        ))
    }

    private fun shortcutCard(): LinearLayout = collapsibleCard("star", "Lối tắt màn hình chính") {
        addView(hint(
            "Chọn một tính năng như khi gán thao tác bóng nổi, sau đó ghim lối tắt ra màn " +
                "hình chính — launcher sẽ hỏi xác nhận trước khi thêm. Nhấn giữ icon ứng " +
                "dụng trên launcher để thấy sẵn lối tắt Bật/tắt bóng nổi."
        ))
        addView(GlassUi.actionButton(
            this@GestureSettingsActivity,
            "Tạo lối tắt tính năng",
            prominent = true
        ) { chooseShortcutAction() })
    }

    private fun chooseShortcutAction() {
        val actions = ActionDispatcher.selectableActions(this)
            .filter { it.id != ActionDispatcher.NONE }
        val items = actions.map { choice ->
            GlassDialogs.Item(
                id = choice.id,
                label = choice.label,
                actionId = choice.id
            )
        }
        GlassDialogs.show(
            this,
            "Chọn tính năng cho lối tắt",
            items,
            "Tính năng chạy khi chạm lối tắt"
        ) { picked ->
            val choice = actions.firstOrNull { it.id == picked.id } ?: return@show
            if (choice.id == ActionDispatcher.ROTATION_360) {
                // The rotation entry is a group: finish choosing the direction
                // before the shortcut is pinned.
                ActionDispatcher.pickRotationMode(this, null) { mode ->
                    val id = ActionDispatcher.rotationId(mode)
                    pinShortcut(
                        ActionChoice(
                            id,
                            ActionDispatcher.rotationLabel(this, id) ?: choice.label
                        )
                    )
                }
            } else {
                pinShortcut(choice)
            }
        }
    }

    /** Dynamic launcher shortcut that runs one action, pinned on confirmation. */
    private fun pinShortcut(choice: ActionChoice) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) {
            Toast.makeText(this, "Lối tắt cần Android 8 trở lên.", Toast.LENGTH_SHORT).show()
            return
        }
        HideFromRecents.beginExternalResult()
        val manager = getSystemService(ShortcutManager::class.java)
        if (manager == null || !manager.isRequestPinShortcutSupported) {
            Toast.makeText(
                this,
                "Launcher này không hỗ trợ ghim lối tắt trực tiếp.",
                Toast.LENGTH_LONG
            ).show()
            return
        }
        val shortcut = ShortcutInfo.Builder(
            this,
            "action_" + choice.id + "_" + System.currentTimeMillis()
        )
            .setShortLabel(choice.label)
            .setLongLabel(choice.label)
            .setIcon(Icon.createWithBitmap(GlassUi.shortcutIcon(this, choice.id)))
            .setIntent(Intent(this, QuickTileActionsActivity::class.java).apply {
                action = Intent.ACTION_VIEW
                putExtra(MainActivity.EXTRA_SHORTCUT_ACTION, choice.id)
            })
            .build()
        val requested = runCatching {
            manager.requestPinShortcut(shortcut, null)
        }.getOrDefault(false)
        Toast.makeText(
            this,
            if (requested) "Xác nhận thêm lối tắt trên màn hình chính."
            else "Không tạo được lối tắt lúc này.",
            Toast.LENGTH_SHORT
        ).show()
    }

    private fun assistantCard(): LinearLayout = collapsibleCard("sparkles", getString(R.string.assistant_replacement_section)) {
        addView(hint(getString(R.string.assistant_replacement_description)))
        val held = isAssistantRoleHeld()
        val replacementEnabled = AppPrefs.assistantReplacementEnabled(this@GestureSettingsActivity)
        addView(label(
            getString(
                if (held) R.string.assistant_is_default
                else R.string.assistant_not_default
            ),
            12,
            GlassUi.ACCENT
        ).apply { setPadding(0, dp(4), 0, dp(2)) })
        if (replacementEnabled && !held) {
            addView(hint(
                "Hệ thống đang trả cử chỉ trợ lý về Google dù cài đặt vẫn hiện Panels. " +
                    "Thường gặp sau khi khởi động lại, cập nhật ứng dụng hoặc khi ROM tối ưu " +
                    "pin. Bấm Khôi phục để gán lại Panels làm trợ lý mặc định."
            ))
            addView(GlassUi.actionButton(
                this@GestureSettingsActivity,
                "Khôi phục trợ lý",
                prominent = true
            ) { requestAssistantRole() })
        }
        addView(GlassUi.actionButton(
            this@GestureSettingsActivity,
            getString(R.string.open_default_assistant_settings)
        ) { ActionDispatcher.openAssistantSettings(this@GestureSettingsActivity) })
        val assistantControls = LinearLayout(this@GestureSettingsActivity).apply {
            orientation = LinearLayout.VERTICAL
            visibility = if (replacementEnabled) View.VISIBLE else View.GONE
        }
        assistantControls.addView(label(getString(R.string.assistant_replacement_action), 14, GlassUi.TEXT_PRIMARY, true).apply {
            setPadding(0, dp(10), 0, dp(4))
        })
        assistantControls.addView(actionSpinner(
            AppPrefs.assistantReplacementAction(this@GestureSettingsActivity),
            includeAssistant = false,
            pickerTarget = WidgetPickerActivity.ACTION_PICKER_ASSISTANT
        ) { action ->
            AppPrefs.setAssistantReplacementAction(this@GestureSettingsActivity, action)
            if (action == ActionDispatcher.BACKGROUND_RECORDING) requestRecordingPermission()
        })
        addView(GlassUi.switch(
            this@GestureSettingsActivity,
            replacementEnabled
        ) { enabled ->
            AppPrefs.setAssistantReplacementEnabled(this@GestureSettingsActivity, enabled)
            assistantControls.visibility = if (enabled) View.VISIBLE else View.GONE
            if (enabled) requestAssistantRole()
        }.apply {
            text = getString(R.string.assistant_replacement_title)
            setTextColor(GlassUi.TEXT_PRIMARY)
        })
        addView(hint(getString(R.string.assistant_replacement_hint)))
        addView(assistantControls)
    }

    private fun actionSpinner(
        selectedAction: String,
        includeAssistant: Boolean = true,
        pickerTarget: String? = null,
        onSelected: (String) -> Unit
    ): View {
        val actions = actionChoices(includeAssistant)
        val selectedType = ActionDispatcher.selectedActionType(selectedAction)
        val selected = actions.firstOrNull { it.id == selectedType }
            ?: actions.firstOrNull {
                it.id == ActionDispatcher.NAV_GROUP && selectedType in ActionDispatcher.NAV_IDS
            }
            ?: actions.first()
        val selectedName = ActionDispatcher.selectedActionLabel(selectedAction)
            ?: ActionDispatcher.navLabel(this, selectedType)
            ?: ActionDispatcher.hideBallLabel(this, selectedAction)
            ?: ActionDispatcher.rotationLabel(this, selectedAction)
            ?: selected.label
        val selectedIcon = if (selectedType in ActionDispatcher.NAV_IDS) selectedType else selectedAction
        val selectedLabel = TextView(this).apply {
            text = selectedName
            textSize = 14f
            setTextColor(GlassUi.TEXT_PRIMARY)
            setPadding(dp(10), 0, 0, 0)
        }
        var currentSelection = selectedAction
        lateinit var button: LinearLayout
        button = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(12), dp(10), dp(12), dp(10))
            background = GlassUi.glassSurface(this@GestureSettingsActivity, 14)
            isClickable = true
            isFocusable = true
            addView(ActionGlyphView(this@GestureSettingsActivity, selectedIcon, GlassUi.ACCENT), LinearLayout.LayoutParams(dp(24), dp(24)))
            addView(selectedLabel, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
            setOnClickListener {
                showActionPicker(currentSelection, includeAssistant, pickerTarget) { choice ->
                    currentSelection = choice.id
                    onSelected(choice.id)
                    button.removeViewAt(0)
                    button.addView(
                        ActionGlyphView(this@GestureSettingsActivity, choice.id, GlassUi.ACCENT),
                        0,
                        LinearLayout.LayoutParams(dp(24), dp(24))
                    )
                    selectedLabel.text = choice.label
                }
            }
        }
        return button
    }

    /** Shared picker used by every action row, including custom tap gestures. */
    private fun showActionPicker(
        selectedAction: String,
        includeAssistant: Boolean,
        pickerTarget: String?,
        onCommit: (ActionChoice) -> Unit
    ) {
        val actions = actionChoices(includeAssistant)
        val currentId = ActionDispatcher.selectedActionType(selectedAction)
        fun commit(choice: ActionChoice) {
            when {
                choice.id == ActionDispatcher.OPEN_SELECTED_APP ||
                    choice.id == ActionDispatcher.OPEN_SELECTED_SHORTCUT -> {
                    val target = pickerTarget ?: return
                    startActivity(
                        Intent(this, WidgetPickerActivity::class.java)
                            .putExtra(
                                WidgetPickerActivity.EXTRA_ITEM_TYPE,
                                if (choice.id == ActionDispatcher.OPEN_SELECTED_APP) {
                                    PanelItemType.APP
                                } else {
                                    PanelItemType.SHORTCUT
                                }
                            )
                            .putExtra(WidgetPickerActivity.EXTRA_ACTION_PICKER_TARGET, target)
                    )
                }
                choice.requiresAccessibility &&
                    !AccessibilityActionService.isEnabled(this) -> {
                    AlertDialog.Builder(this)
                        .setTitle(R.string.accessibility_required_title)
                        .setMessage(R.string.accessibility_required_message)
                        .setNegativeButton(android.R.string.cancel, null)
                        .setPositiveButton(R.string.open_accessibility_settings) { _, _ ->
                            // Apply the choice automatically once the user returns
                            // from accessibility settings instead of asking again.
                            pendingAccessibilityCommit = { onCommit(choice) }
                            ActionDispatcher.openAccessibilitySettings(this)
                        }
                        .show()
                }
                else -> onCommit(choice)
            }
        }
        val items = actions.map { choice ->
            GlassDialogs.Item(
                id = choice.id,
                label = choice.label,
                actionId = choice.id.takeIf { it != ActionDispatcher.NONE },
                glyph = if (choice.id == ActionDispatcher.NONE) "ban" else null,
                selected = choice.id == currentId ||
                    (choice.id == ActionDispatcher.NAV_GROUP && currentId in ActionDispatcher.NAV_IDS) ||
                    (choice.id == ActionDispatcher.HIDE_FLOAT_BALL &&
                        currentId.startsWith("${ActionDispatcher.HIDE_FLOAT_BALL}:")) ||
                    (choice.id == ActionDispatcher.ROTATION_360 &&
                        ActionDispatcher.rotationMode(selectedAction) != null)
            )
        }
        GlassDialogs.show(
            this,
            getString(R.string.select_action),
            items,
            "Gán hành động cho thao tác này"
        ) { picked ->
            val choice = actions.firstOrNull { it.id == picked.id } ?: return@show
            if (choice.id == ActionDispatcher.HIDE_FLOAT_BALL) {
                ActionDispatcher.pickHideBallDuration(this) { minutes ->
                    commit(
                        ActionChoice(
                            ActionDispatcher.hideBallId(minutes),
                            ActionDispatcher.hideBallLabel(this, minutes)
                        )
                    )
                }
            } else if (choice.id == ActionDispatcher.NAV_GROUP) {
                val navs = ActionDispatcher.navChoices(this)
                GlassDialogs.show(
                    this,
                    choice.label,
                    navs.map {
                        GlassDialogs.Item(
                            id = it.id,
                            label = it.label,
                            actionId = it.id,
                            selected = it.id == currentId
                        )
                    },
                    "Chọn một nút điều hướng"
                ) { navPicked ->
                    navs.firstOrNull { it.id == navPicked.id }?.let { commit(it) }
                }
            } else if (choice.id == ActionDispatcher.ROTATION_360) {
                ActionDispatcher.pickRotationMode(
                    this,
                    ActionDispatcher.rotationMode(selectedAction)
                ) { mode ->
                    val id = ActionDispatcher.rotationId(mode)
                    commit(
                        ActionChoice(
                            id,
                            ActionDispatcher.rotationLabel(this, id) ?: choice.label
                        )
                    )
                }
            } else {
                commit(choice)
            }
        }
    }

    private fun actionChoices(includeAssistant: Boolean = true): List<ActionChoice> =
        ActionDispatcher.pickerActions(this@GestureSettingsActivity, includeAssistant)

    private fun requestRecordingPermission() {
        val missing = mutableListOf<String>()
        if (checkSelfPermission(android.Manifest.permission.RECORD_AUDIO) !=
            android.content.pm.PackageManager.PERMISSION_GRANTED
        ) {
            missing.add(android.Manifest.permission.RECORD_AUDIO)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) !=
            android.content.pm.PackageManager.PERMISSION_GRANTED
        ) {
            missing.add(android.Manifest.permission.POST_NOTIFICATIONS)
        }
        if (missing.isNotEmpty()) requestPermissions(missing.toTypedArray(), REQUEST_RECORDING_PERMISSION)
    }

    private fun requestAssistantRole() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val roleManager = getSystemService(RoleManager::class.java)
            if (roleManager?.isRoleAvailable(RoleManager.ROLE_ASSISTANT) == true) {
                try {
                    startActivityForResult(
                        roleManager.createRequestRoleIntent(RoleManager.ROLE_ASSISTANT),
                        REQUEST_ASSISTANT_ROLE
                    )
                    return
                } catch (error: android.content.ActivityNotFoundException) {
                    android.util.Log.w("GestureSettings", "Assistant role picker could not be opened", error)
                } catch (error: SecurityException) {
                    android.util.Log.w("GestureSettings", "Assistant role picker is not accessible", error)
                }
            }
        }
        ActionDispatcher.openAssistantSettings(this)
    }

    private fun isAssistantRoleHeld(): Boolean {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            return getSystemService(RoleManager::class.java)
                ?.isRoleHeld(RoleManager.ROLE_ASSISTANT) == true
        }
        val selectedService = Settings.Secure.getString(
            contentResolver,
            "voice_interaction_service"
        )
        return android.content.ComponentName.unflattenFromString(selectedService)
            ?.packageName == packageName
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
        private const val REQUEST_ASSISTANT_ROLE = 201
        private const val REQUEST_RECORDING_PERMISSION = 202
    }
}
