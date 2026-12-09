package com.manh.panelsassistive

import android.Manifest
import android.app.Dialog
import android.app.AlertDialog
import android.app.Notification
import android.app.PendingIntent
import android.app.Service
import android.appwidget.AppWidgetHost
import android.appwidget.AppWidgetManager
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Movie
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.PointF
import android.graphics.RectF
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.Drawable
import android.graphics.drawable.LayerDrawable
import android.graphics.drawable.AnimatedImageDrawable
import android.graphics.ImageDecoder
import android.hardware.camera2.CameraAccessException
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.util.Log
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.GridLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import java.util.function.Consumer
import kotlin.math.ceil

class FloatBallService : Service() {
    private lateinit var windowManager: WindowManager
    private lateinit var widgetHost: AppWidgetHost
    private val handler = Handler(Looper.getMainLooper())
    private val environmentListener: () -> Unit = { handler.post { applyEnvironment() } }
    private val idleDimRunnable = Runnable {
        val view = floatBall ?: return@Runnable
        if (!AppPrefs.dimWhenIdle(this)) return@Runnable
        view.animate().cancel()
        view.animate()
            .alpha(AppPrefs.floatBallOpacity(this) / 100f * AppPrefs.idleOpacity(this) / 100f)
            .setDuration(250)
            .start()
    }
    private var floatBall: FloatBallIconView? = null
    private var floatBallParams: WindowManager.LayoutParams? = null
    private var popup: View? = null
    private var popupDialog: Dialog? = null
    private var popupList: GridLayout? = null
    private var popupAddButton: View? = null
    private var popupTemporarilyHidden = false
    private var hideRestore: Runnable? = null
    private var popupEditMode = false
    private var popupScroller: android.widget.HorizontalScrollView? = null
    private var popupViewport: ScrollView? = null
    /** Full-screen still for the screen blur scope in the Trợ năng mode. */
    private var screenBlurBackdrop: ScreenBlurBackdrop? = null
    /** Panel dialog the backdrop belongs to, so a late dismissal cannot remove a newer one. */
    private var screenBlurBackdropPanel: Dialog? = null
    /** No dim while the Trợ năng still is being captured, so it is not baked in. */
    private var backdropCaptureInFlight = false
    /** True between hiding the overlays and the scan taking its screenshot. */
    private var screenSearchActive = false
    private var widgetHostListening = false
    private var crossWindowBlurListener: Consumer<Boolean>? = null
    private var brightnessPermissionPrompted = false
    /** The blur-mode hint is asked at most once per service session. */
    private var blurModePrompted = false
    private var longPressTriggered = false
    private var tapCount = 0
    private var downRawX = 0f
    private var downRawY = 0f
    private var downWindowX = 0
    private var downWindowY = 0
    private var torchCameraId: String? = null
    private var torchOn = false
    private var torchCallbackRegistered = false
    private var overlaySurface = OverlaySurface.NONE

    private enum class OverlaySurface { NONE, WIDGETS, EXPANSION, BRIGHTNESS }

    private val torchCallback = object : CameraManager.TorchCallback() {
        override fun onTorchModeChanged(cameraId: String, enabled: Boolean) {
            if (cameraId != torchCameraId) return
            torchOn = enabled
            AppPrefs.setFlashlightEnabled(this@FloatBallService, enabled)
        }

        override fun onTorchModeUnavailable(cameraId: String) {
            if (cameraId != torchCameraId) return
            torchOn = false
            AppPrefs.setFlashlightEnabled(this@FloatBallService, false)
        }
    }

    private val configurationReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            when (intent?.action) {
                Intent.ACTION_CONFIGURATION_CHANGED -> {
                    repositionFloatBall()
                    if (popup != null) {
                        startWidgetUpdates()
                        populateWidgetList()
                    }
                }
                Intent.ACTION_SCREEN_OFF -> {
                    floatBall?.onScreenOff()
                    // Nothing in the widget panel is visible while the screen is off.
                    if (popupList != null) stopWidgetUpdates()
                }
                Intent.ACTION_SCREEN_ON -> {
                    floatBall?.onScreenOn()
                    if (popupList != null) {
                        startWidgetUpdates()
                        populateWidgetList()
                    }
                }
            }
        }
    }

    private val longPressRunnable = Runnable {
        longPressTriggered = true
        handler.removeCallbacks(tapSequenceRunnable)
        tapCount = 0
        if (popupList != null && popupDialog?.isShowing == true) {
            popupEditMode = !popupEditMode
            populateWidgetList()
            Toast.makeText(
                this,
                if (popupEditMode) R.string.panel_edit_mode_enabled else R.string.panel_edit_mode_disabled,
                Toast.LENGTH_SHORT
            ).show()
            bringFloatBallToFront()
        } else {
            ActionDispatcher.dispatch(
                this,
                AppPrefs.action(this, Gesture.LONG_PRESS, ActionDispatcher.TOGGLE_FLOAT_BALL)
            )
        }
    }

    private val tapSequenceRunnable = Runnable {
        val taps = tapCount
        tapCount = 0
        if (taps > 0) dispatchTaps(taps)
    }

    /** Highest tap count the current sequence waits for before firing. */
    private fun tapLimit(): Int =
        maxOf(3, AppPrefs.tapGestures(this).maxOfOrNull { it.count } ?: 0)

    private fun dispatchTaps(taps: Int) {
        if (popupDialog?.isShowing == true) {
            when (taps) {
                1 -> removePopup()
                2 -> switchToNextPanel()
                3 -> showPanelOrderDialog()
            }
            return
        }
        val action = when (taps) {
            1 -> AppPrefs.action(this, Gesture.SINGLE_TAP, ActionDispatcher.WIDGET_POPUP)
            2 -> AppPrefs.action(this, Gesture.DOUBLE_TAP, ActionDispatcher.FLASHLIGHT)
            3 -> AppPrefs.action(this, Gesture.TRIPLE_TAP, ActionDispatcher.EXPANSION_PANEL)
            else -> AppPrefs.tapGestures(this).firstOrNull { it.count == taps }?.action
        } ?: return
        ActionDispatcher.dispatch(this, action)
    }

    override fun onCreate() {
        super.onCreate()
        running = true
        // Keep the level observers alive while the service runs so the volume
        // and brightness cards follow the hardware keys even after the launcher
        // stops refreshing them.
        WidgetLevelObserver.ensure(this)
        windowManager = getSystemService(WINDOW_SERVICE) as WindowManager
        torchOn = AppPrefs.flashlightEnabled(this)
        getSystemService(CameraManager::class.java)?.let { cameraManager ->
            if (checkSelfPermission(Manifest.permission.CAMERA) ==
                PackageManager.PERMISSION_GRANTED
            ) {
                torchCameraId = findTorchCameraId(cameraManager)
            }
            try {
                cameraManager.registerTorchCallback(torchCallback, handler)
                torchCallbackRegistered = true
            } catch (error: Exception) {
                Log.w(TAG, "Unable to observe flashlight state", error)
            }
        }
        widgetHost = AppWidgetHost(applicationContext, WIDGET_HOST_ID)
        NotificationChannels.ensure(this)
        startInForeground()
        PanelsAccessibilityEnvironment.addListener(environmentListener)
        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_CONFIGURATION_CHANGED)
            addAction(Intent.ACTION_SCREEN_OFF)
            addAction(Intent.ACTION_SCREEN_ON)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            registerReceiver(configurationReceiver, filter, android.content.Context.RECEIVER_NOT_EXPORTED)
        } else {
            @Suppress("DEPRECATION")
            registerReceiver(configurationReceiver, filter)
        }
    }

    /**
     * The widget host only listens while the widget panel is open, so widgets do
     * not keep receiving/applying updates in the background and drain the battery.
     */
    private fun startWidgetUpdates() {
        if (widgetHostListening) return
        try {
            widgetHost.startListening()
            widgetHostListening = true
        } catch (error: Exception) {
            Log.e(TAG, "Unable to start widget host", error)
            Toast.makeText(this, R.string.widget_host_unavailable, Toast.LENGTH_LONG).show()
        }
    }

    private fun stopWidgetUpdates() {
        if (!widgetHostListening) return
        try {
            widgetHost.stopListening()
        } catch (error: Exception) {
            Log.w(TAG, "Unable to pause widget host", error)
        }
        widgetHostListening = false
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action != ACTION_STOP &&
            intent?.action != ACTION_TOGGLE_FLASHLIGHT &&
            !Settings.canDrawOverlays(this)
        ) {
            AppPrefs.setFloatBallEnabled(this, false)
            stopSelf()
            return START_NOT_STICKY
        }
        when (intent?.action) {
            ACTION_STOP -> {
                AppPrefs.setFloatBallEnabled(this, false)
                stopSelf()
                return START_NOT_STICKY
            }
            ACTION_SHOW_POPUP -> {
                if (!AppPrefs.widgetPopupEnabled(this)) {
                    stopSelf(startId)
                    return START_NOT_STICKY
                }
                intent.getStringExtra(EXTRA_PANEL_ID)?.let {
                    AppPrefs.setCurrentPanel(this, usesLandscapeLayout(), it)
                }
                if (AppPrefs.floatBallEnabled(this)) showFloatBall()
                showPopup()
                return START_STICKY
            }
            ACTION_HIDE_POPUP -> {
                removePopup()
                return START_STICKY
            }
            ACTION_SHOW_EXPANSION_PANEL -> {
                showExpansionPanel()
                return START_STICKY
            }
            ACTION_SHOW_BRIGHTNESS_SLIDER -> {
                showBrightnessSlider()
                return START_STICKY
            }
            ACTION_SCREEN_SEARCH -> {
                showScreenSearch()
                return START_STICKY
            }
            ACTION_RECORDING_STARTED -> {
                removeFloatBall()
                return START_STICKY
            }
            ACTION_RECORDING_STOPPED -> {
                if (AppPrefs.floatBallEnabled(this)) {
                    showFloatBall()
                } else if (popup == null) {
                    stopSelf(startId)
                    return START_NOT_STICKY
                }
                return START_STICKY
            }
            ACTION_HIDE_BALL -> {
                hideFloatBall(intent.getIntExtra(EXTRA_HIDE_MINUTES, 0))
                return START_STICKY
            }
            ACTION_TOGGLE_FLASHLIGHT -> {
                if (AppPrefs.floatBallEnabled(this)) showFloatBall()
                performFlashlightToggle()
                if (floatBall == null && popup == null) {
                    stopSelf(startId)
                    return START_NOT_STICKY
                }
                return START_STICKY
            }
            ACTION_REFRESH_PANEL_LAYOUT -> {
                if (popupDialog?.isShowing == true) {
                    removePopup(stopIfEmpty = false)
                    showPopup()
                }
                return START_STICKY
            }
            ACTION_REFRESH_WIDGETS -> {
                if (popup != null && popupList == null) {
                    if (popupTemporarilyHidden) {
                        popupTemporarilyHidden = false
                        popupDialog?.show()
                    }
                    if (floatBall == null && AppPrefs.floatBallEnabled(this)) showFloatBall()
                    bringFloatBallToFront()
                    return START_STICKY
                }
                if (popup != null) {
                    startWidgetUpdates()
                    populateWidgetList()
                }
                if (popupTemporarilyHidden) {
                    popupTemporarilyHidden = false
                    popupDialog?.show()
                }
                if (floatBall == null && AppPrefs.floatBallEnabled(this)) showFloatBall()
                bringFloatBallToFront()
                return START_STICKY
            }
            ACTION_UPDATE_FLOAT_BALL -> {
                applyEnvironment()
                return START_STICKY
            }
            ACTION_UPDATE_POPUP_APPEARANCE -> {
                popupDialog?.window?.let { window -> applyPopupBlur(window, overlaySurface) }
                if (popupDialog?.isShowing == true) {
                    when (overlaySurface) {
                        OverlaySurface.WIDGETS -> popupDialog?.window?.let { window ->
                            window.setBackgroundDrawable(popupPanelBackground())
                            window.decorView.setPadding(0, 0, 0, 0)
                            // Re-apply so the background blur survives the drawable swap.
                            applyPopupBlur(window, OverlaySurface.WIDGETS)
                        }
                        OverlaySurface.EXPANSION -> showExpansionPanel()
                        OverlaySurface.BRIGHTNESS -> showBrightnessSlider()
                        OverlaySurface.NONE -> Unit
                    }
                }
                return START_STICKY
            }
        }

        if (!Settings.canDrawOverlays(this)) {
            AppPrefs.setFloatBallEnabled(this, false)
            stopSelf()
            return START_NOT_STICKY
        }
        // A plain start means the user turned the ball back on, which ends any
        // temporary hide; a null restart keeps the remaining hide time.
        if (intent != null) {
            hideRestore?.let { handler.removeCallbacks(it) }
            hideRestore = null
            AppPrefs.setFloatBallHiddenUntil(this, 0L)
        }
        scheduleFloatBallRestore()
        AppPrefs.setFloatBallEnabled(this, true)
        showFloatBall()
        QuickSettingsTiles.updateListeningServices(this)
        return START_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        running = false
        PanelsAccessibilityEnvironment.removeListener(environmentListener)
        if (torchCallbackRegistered) {
            torchCallbackRegistered = false
            try {
                getSystemService(CameraManager::class.java)
                    ?.unregisterTorchCallback(torchCallback)
            } catch (error: Exception) {
                Log.w(TAG, "Unable to stop observing flashlight state", error)
            }
        }
        handler.removeCallbacksAndMessages(null)
        crossWindowBlurListener?.let { listener ->
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                windowManager.removeCrossWindowBlurEnabledListener(listener)
            }
        }
        crossWindowBlurListener = null
        try {
            unregisterReceiver(configurationReceiver)
        } catch (error: IllegalArgumentException) {
            Log.w(TAG, "Configuration receiver was already unregistered", error)
        }
        removePopup()
        removeFloatBall()
        stopWidgetUpdates()
        QuickSettingsTiles.updateListeningServices(this)
        super.onDestroy()
    }

    private fun startInForeground() {
        val notification = buildNotification()
        if (Build.VERSION.SDK_INT >= 34) {
            startForeground(
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
            )
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    /**
     * Plain system-style ongoing card: monochrome small icon, no colorized
     * background and no oversized artwork, so it reads like the stock
     * "running in background" notification instead of a custom blue banner.
     */
    private fun buildNotification(): Notification {
        val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            // The channel already has sound and vibration disabled.
            Notification.Builder(this, NotificationChannels.BACKGROUND)
        } else {
            @Suppress("DEPRECATION")
            Notification.Builder(this).apply {
                @Suppress("DEPRECATION")
                setPriority(Notification.PRIORITY_LOW)
            }
        }
        return builder
            .setSmallIcon(android.graphics.drawable.Icon.createWithBitmap(ballNotificationBitmap(96, true)))
            .setContentTitle(getString(R.string.float_ball_notification_title))
            .setContentText(getString(R.string.float_ball_notification_text))
            .setOngoing(true)
            .setCategory(Notification.CATEGORY_SERVICE)
            .setShowWhen(false)
            .setContentIntent(
                PendingIntent.getActivity(
                    this,
                    0,
                    Intent(this, MainActivity::class.java),
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
                )
            )
            .build()
    }

    private fun ballNotificationBitmap(sizePx: Int, silhouette: Boolean): Bitmap {
        val bitmap = Bitmap.createBitmap(sizePx, sizePx, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        val drawable = getDrawable(R.drawable.panels_assistive_ball)?.mutate()
        if (silhouette) drawable?.setTint(Color.WHITE)
        drawable?.setBounds(0, 0, sizePx, sizePx)
        drawable?.draw(canvas)
        return bitmap
    }

    private fun showFloatBall() {
        if (floatBall != null || BackgroundRecordingService.isActive ||
            floatBallSuppressed() || floatBallHidden()
        ) return
        val size = dp(AppPrefs.floatBallSize(this))
        val view = FloatBallIconView(this).apply {
            setIconSources(this@FloatBallService)
            setCornerPercent(AppPrefs.floatBallCorner(this@FloatBallService))
            alpha = AppPrefs.floatBallOpacity(this@FloatBallService) / 100f
            elevation = dp(8).toFloat()
            setOnTouchListener(floatBallTouchListener)
        }
        val params = WindowManager.LayoutParams(
            size,
            size,
            overlayWindowType(),
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            val position = AppPrefs.position(this@FloatBallService) ?: Pair(1f, 0.5f)
            x = (position.first * maxX(size)).toInt()
            y = safeTop() + (position.second * maxY(size)).toInt()
            if (AppPrefs.floatBallEdgeHideEnabled(this@FloatBallService)) {
                applyEdgeHide(this, size)
            }
        }
        try {
            windowManager.addView(view, params)
            floatBall = view
            floatBallParams = params
            scheduleIdleDim()
        } catch (error: WindowManager.BadTokenException) {
            Log.e(TAG, "Unable to display floating shortcut", error)
            Toast.makeText(this, R.string.overlay_permission_required, Toast.LENGTH_LONG).show()
            stopSelf()
        } catch (error: SecurityException) {
            Log.e(TAG, "Overlay permission was revoked before the floating shortcut appeared", error)
            AppPrefs.setFloatBallEnabled(this, false)
            stopSelf()
        }
    }

    /** True while the blacklist asks for no ball. */
    private fun floatBallSuppressed(): Boolean =
        PanelsAccessibilityEnvironment.isBlocked(this)

    /** True while the user asked the ball to stay away for a while. */
    private fun floatBallHidden(): Boolean =
        System.currentTimeMillis() < AppPrefs.floatBallHiddenUntil(this)

    private fun hideFloatBall(minutes: Int) {
        if (minutes <= 0) return
        AppPrefs.setFloatBallHiddenUntil(
            this,
            System.currentTimeMillis() + minutes * 60_000L
        )
        removeFloatBall()
        scheduleFloatBallRestore()
    }

    /** Keeps the hide across service restarts; fires once the deadline passes. */
    private fun scheduleFloatBallRestore() {
        hideRestore?.let { handler.removeCallbacks(it) }
        hideRestore = null
        val delay = AppPrefs.floatBallHiddenUntil(this) - System.currentTimeMillis()
        if (delay <= 0) {
            AppPrefs.setFloatBallHiddenUntil(this, 0L)
            return
        }
        val runnable = Runnable {
            hideRestore = null
            AppPrefs.setFloatBallHiddenUntil(this, 0L)
            applyEnvironment()
        }
        hideRestore = runnable
        handler.postDelayed(runnable, delay)
    }

    private fun applyEnvironment() {
        if (!AppPrefs.floatBallEnabled(this)) return
        if (floatBall != null && floatBallParams?.type != overlayWindowType()) {
            removeFloatBall()
        }
        if (floatBallSuppressed() || floatBallHidden()) {
            removeFloatBall()
            return
        }
        if (floatBall == null) {
            if (Settings.canDrawOverlays(this)) showFloatBall()
        } else {
            repositionFloatBall()
        }
    }

    private val floatBallTouchListener = View.OnTouchListener { _, event ->
        val view = floatBall ?: return@OnTouchListener false
        val params = floatBallParams ?: return@OnTouchListener false
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                view.onUserInteraction()
                scheduleIdleDim()
                downRawX = event.rawX
                downRawY = event.rawY
                downWindowX = params.x
                downWindowY = params.y
                longPressTriggered = false
                handler.postDelayed(longPressRunnable, ViewConfiguration.getLongPressTimeout().toLong())
                true
            }
            MotionEvent.ACTION_MOVE -> {
                scheduleIdleDim()
                val distance = kotlin.math.hypot(
                    (event.rawX - downRawX).toDouble(),
                    (event.rawY - downRawY).toDouble()
                )
                if (distance > ViewConfiguration.get(this).scaledTouchSlop) {
                    handler.removeCallbacks(longPressRunnable)
                    params.x = (downWindowX + event.rawX - downRawX).toInt()
                    params.y = (downWindowY + event.rawY - downRawY).toInt()
                    clampPosition(params, view.width.takeIf { it > 0 } ?: dp(AppPrefs.floatBallSize(this)))
                    try {
                        windowManager.updateViewLayout(view, params)
                    } catch (error: IllegalArgumentException) {
                        Log.w(TAG, "Floating shortcut disappeared while moving", error)
                    }
                }
                true
            }
            MotionEvent.ACTION_UP -> {
                handler.removeCallbacks(longPressRunnable)
                if (longPressTriggered) {
                    scheduleIdleDim()
                    true
                } else {
                    val moved = kotlin.math.hypot(
                        (event.rawX - downRawX).toDouble(),
                        (event.rawY - downRawY).toDouble()
                    ) > ViewConfiguration.get(this).scaledTouchSlop
                    if (moved) {
                        if (AppPrefs.snapToEdge(this)) {
                            val sizePx = view.width.takeIf { it > 0 } ?: dp(AppPrefs.floatBallSize(this))
                            params.x = if (params.x + sizePx / 2 < resources.displayMetrics.widthPixels / 2) {
                                0
                            } else {
                                maxX(sizePx)
                            }
                            try {
                                windowManager.updateViewLayout(view, params)
                            } catch (error: IllegalArgumentException) {
                                Log.w(TAG, "Floating shortcut disappeared after drag", error)
                            }
                        }
                        persistPosition(params, view.width.takeIf { it > 0 } ?: dp(AppPrefs.floatBallSize(this)))
                        if (AppPrefs.floatBallEdgeHideEnabled(this)) {
                            applyEdgeHide(params, view.width.takeIf { it > 0 } ?: dp(AppPrefs.floatBallSize(this)))
                            try {
                                windowManager.updateViewLayout(view, params)
                            } catch (error: IllegalArgumentException) {
                                Log.w(TAG, "Unable to apply edge hide after drag", error)
                            }
                        }
                    } else {
                        handleTap()
                    }
                    scheduleIdleDim()
                    true
                }
            }
            MotionEvent.ACTION_CANCEL -> {
                handler.removeCallbacks(longPressRunnable)
                scheduleIdleDim()
                true
            }
            else -> false
        }
    }

    private fun handleTap() {
        if (popupDialog?.isShowing == true) {
            tapCount++
            handler.removeCallbacks(tapSequenceRunnable)
            if (tapCount >= 3) {
                val taps = tapCount
                tapCount = 0
                if (taps == 3) showPanelOrderDialog()
            } else {
                handler.postDelayed(
                    tapSequenceRunnable,
                    ViewConfiguration.getDoubleTapTimeout().toLong()
                )
            }
            return
        }
        if (popup != null) {
            removePopup()
            return
        }
        tapCount++
        handler.removeCallbacks(tapSequenceRunnable)
        if (tapCount >= tapLimit()) {
            val taps = tapCount
            tapCount = 0
            dispatchTaps(taps)
        } else {
            handler.postDelayed(tapSequenceRunnable, ViewConfiguration.getDoubleTapTimeout().toLong())
        }
    }

    private fun switchToNextPanel() {
        val landscape = usesLandscapeLayout()
        val pages = AppPrefs.panelPages(this, landscape)
        if (pages.size < 2) return
        val currentIndex = pages.indexOfFirst { it.id == AppPrefs.currentPanelId(this, landscape) }
        val nextPage = pages[(currentIndex.coerceAtLeast(0) + 1) % pages.size]
        AppPrefs.setCurrentPanel(this, landscape, nextPage.id)
        removePopup()
        showPopup()
    }

    private fun showPanelOrderDialog() {
        val landscape = usesLandscapeLayout()
        if (popupDialog?.isShowing != true || AppPrefs.panelPages(this, landscape).size < 2) return

        val dialog = Dialog(this)
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(12), dp(16), dp(14))
            background = frostedPanelBackground(24, Color.rgb(11, 24, 40), 97)
        }
        val rows = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        var refreshPopupAfterDismiss = false
        val removedWidgetIds = mutableSetOf<Int>()
        lateinit var renderRows: () -> Unit

        fun removePanelContents(page: WidgetPanelPage) {
            page.items.filter { it.type == PanelItemType.WIDGET }.forEach { item ->
                item.value.toIntOrNull()?.let(removedWidgetIds::add)
            }
            AppPrefs.removePanel(this, landscape, page.id)
            refreshPopupAfterDismiss = true
            renderRows()
            if (AppPrefs.panelPages(this, landscape).size < 2) dialog.dismiss()
        }

        fun confirmDeletePanel(page: WidgetPanelPage) {
            val sheet = GlassDialogs.sheetOverlay(
                this,
                getString(R.string.delete_panel),
                getString(R.string.panel_order_delete_confirmation, page.name),
                cancelLabel = null
            )
            sheet.content.addView(LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(0, dp(12), 0, dp(10))
                addView(
                    GlassDialogs.roundButton(this@FloatBallService, "x", prominent = false) {
                        sheet.dismiss()
                    },
                    LinearLayout.LayoutParams(0, dp(52), 1f)
                )
                addView(
                    GlassDialogs.roundButton(this@FloatBallService, "check", prominent = true) {
                        sheet.dismiss()
                        removePanelContents(page)
                    },
                    LinearLayout.LayoutParams(0, dp(52), 1f).apply {
                        marginStart = dp(10)
                    }
                )
            })
            sheet.show(overlayWindowType())
        }

        fun renamePanel(page: WidgetPanelPage) {
            val sheet = GlassDialogs.sheetOverlay(
                this,
                getString(R.string.rename_panel),
                "Đặt tên mới cho bảng."
            )
            val input = EditText(this).apply {
                setText(page.name)
                setSelection(page.name.length)
                setSingleLine(true)
                hint = getString(R.string.panel_name_hint)
                setHintTextColor(GlassUi.TEXT_MUTED)
                setTextColor(GlassUi.TEXT_PRIMARY)
                textSize = 15f
                background = GlassUi.fieldBackground(this@FloatBallService, 14)
                setPadding(dp(14), 0, dp(14), 0)
            }
            sheet.content.addView(input, LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                dp(50)
            ))
            sheet.content.addView(GlassUi.actionButton(this, "Lưu", prominent = true) {
                val name = input.text.toString().trim()
                if (name.isBlank()) {
                    input.error = getString(R.string.panel_name_required)
                    return@actionButton
                }
                sheet.dismiss()
                AppPrefs.updatePanel(this, landscape, page.copy(name = name))
                refreshPopupAfterDismiss = true
                renderRows()
            })
            sheet.show(overlayWindowType())
        }

        fun duplicatePanel(page: WidgetPanelPage) {
            val existing = AppPrefs.panelPages(this, landscape).map { it.name }.toSet()
            var candidate = "${page.name} (bản sao)"
            var index = 2
            while (candidate in existing) {
                candidate = "${page.name} (bản sao $index)"
                index++
            }
            AppPrefs.duplicatePanel(this, landscape, page.id, candidate) ?: return
            refreshPopupAfterDismiss = true
            renderRows()
        }

        fun showRowActions(page: WidgetPanelPage) {
            val actions = listOf(
                GlassDialogs.Item(
                    "rename",
                    getString(R.string.rename_panel),
                    "Đổi tên bảng",
                    glyph = "pencil"
                ),
                GlassDialogs.Item(
                    "duplicate",
                    getString(R.string.duplicate_panel),
                    "Tạo một bản sao y hệt",
                    glyph = "copy"
                ),
                GlassDialogs.Item(
                    "delete",
                    getString(R.string.delete_panel),
                    "Xoá bảng và các mục bên trong",
                    glyph = "trash"
                )
            )
            GlassDialogs.showOverlay(
                this,
                page.name,
                actions,
                windowType = overlayWindowType()
            ) { item ->
                when (item.id) {
                    "rename" -> renamePanel(page)
                    "duplicate" -> duplicatePanel(page)
                    "delete" -> confirmDeletePanel(page)
                }
            }
        }

        renderRows = {
            rows.removeAllViews()
            val pages = AppPrefs.panelPages(this, landscape)
            val selectedId = AppPrefs.currentPanelId(this, landscape)
            pages.forEachIndexed { index, page ->
                val row = LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    setPadding(dp(10), dp(6), dp(6), dp(6))
                    background = frostedPanelBackground(
                        16,
                        if (page.id == selectedId) Color.rgb(42, 87, 128) else Color.rgb(29, 42, 58),
                        82
                    )
                }
                row.addView(TextView(this).apply {
                    text = page.name
                    textSize = 14f
                    setTextColor(Color.WHITE)
                    maxLines = 1
                    ellipsize = android.text.TextUtils.TruncateAt.END
                    gravity = Gravity.CENTER_VERTICAL
                }, LinearLayout.LayoutParams(0, dp(42), 1f))
                fun orderIcon(
                    glyph: String,
                    tint: Int,
                    description: Int,
                    enabled: Boolean,
                    action: () -> Unit
                ) = FrameLayout(this).apply {
                    contentDescription = getString(description)
                    background = roundedControlBackground()
                    isEnabled = enabled
                    alpha = if (enabled) 1f else 0.4f
                    addView(
                        LucideGlyphView(this@FloatBallService, glyph, tint),
                        FrameLayout.LayoutParams(dp(18), dp(18), Gravity.CENTER)
                    )
                    setOnClickListener { if (enabled) action() }
                }
                row.addView(orderIcon("chevron-up", GlassUi.ICON_COLOR, R.string.move_panel_up, index > 0) {
                    AppPrefs.movePanel(this, landscape, index, index - 1)
                    Toast.makeText(this, R.string.panel_order_changed, Toast.LENGTH_SHORT).show()
                    renderRows()
                }, LinearLayout.LayoutParams(dp(40), dp(40)).apply {
                    marginStart = dp(6)
                })
                row.addView(orderIcon("chevron-down", GlassUi.ICON_COLOR, R.string.move_panel_down, index < pages.lastIndex) {
                    AppPrefs.movePanel(this, landscape, index, index + 1)
                    Toast.makeText(this, R.string.panel_order_changed, Toast.LENGTH_SHORT).show()
                    renderRows()
                }, LinearLayout.LayoutParams(dp(40), dp(40)).apply {
                    marginStart = dp(4)
                })
                row.addView(orderIcon("more-vertical", GlassUi.ICON_COLOR, R.string.panel_actions, true) {
                    showRowActions(page)
                }, LinearLayout.LayoutParams(dp(40), dp(40)).apply {
                    marginStart = dp(4)
                })
                rows.addView(row, LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { bottomMargin = dp(8) })
            }
        }

        root.addView(LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            addView(TextView(this@FloatBallService).apply {
                text = getString(R.string.manage_panels)
                textSize = 17f
                setTextColor(Color.WHITE)
                setTypeface(typeface, android.graphics.Typeface.BOLD)
            }, LinearLayout.LayoutParams(0, dp(44), 1f))
            addView(TextView(this@FloatBallService).apply {
                text = "×"
                textSize = 24f
                gravity = Gravity.CENTER
                setTextColor(Color.WHITE)
                contentDescription = getString(R.string.close)
                background = roundedControlBackground()
                setOnClickListener { dialog.dismiss() }
            }, LinearLayout.LayoutParams(dp(42), dp(42)))
        })
        val scroll = ScrollView(this).apply {
            isFillViewport = false
            addView(rows)
        }
        root.addView(scroll, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            0,
            1f
        ).apply { topMargin = dp(8) })
        renderRows()
        dialog.setContentView(root)
        dialog.setCancelable(true)
        dialog.setCanceledOnTouchOutside(true)
        dialog.window?.apply {
            setType(overlayWindowType())
            setBackgroundDrawable(android.graphics.drawable.ColorDrawable(Color.TRANSPARENT))
            addFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND)
            setDimAmount(0.42f)
        }
        dialog.setOnDismissListener {
            if (refreshPopupAfterDismiss && popupDialog?.isShowing == true) {
                removePopup()
                val usedWidgetIds = AppPrefs.widgetIds(this, false) + AppPrefs.widgetIds(this, true)
                removedWidgetIds.filterNot { it.toString() in usedWidgetIds }
                    .forEach(widgetHost::deleteAppWidgetId)
                showPopup()
            }
        }
        dialog.show()
        dialog.window?.setLayout(
            minOf(dp(390), resources.displayMetrics.widthPixels - dp(32)).coerceAtLeast(dp(1)),
            minOf(dp(520), resources.displayMetrics.heightPixels - dp(80)).coerceAtLeast(dp(1))
        )
    }

    private fun repositionFloatBall() {
        val view = floatBall ?: return
        val params = floatBallParams ?: return
        val size = dp(AppPrefs.floatBallSize(this))
        val position = AppPrefs.position(this) ?: Pair(1f, 0.5f)
        params.width = size
        params.height = size
        view.alpha = AppPrefs.floatBallOpacity(this) / 100f
        view.setIconSources(this)
        view.setCornerPercent(AppPrefs.floatBallCorner(this))
        params.x = (position.first * maxX(size)).toInt()
        params.y = safeTop() + (position.second * maxY(size)).toInt()
        if (AppPrefs.floatBallEdgeHideEnabled(this)) {
            applyEdgeHide(params, size)
        }
        try {
            windowManager.updateViewLayout(view, params)
            scheduleIdleDim()
        } catch (error: IllegalArgumentException) {
            Log.w(TAG, "Unable to reposition floating shortcut", error)
        }
    }

    private fun showPopup() {
        if (popup != null) {
            removePopup()
            return
        }
        popupEditMode = false
        startWidgetUpdates()
        val landscape = usesLandscapeLayout()
        val pages = AppPrefs.panelPages(this, landscape)
        val page = pages.firstOrNull { it.id == AppPrefs.currentPanelId(this, landscape) } ?: pages.first()
        val popupBackground = popupPanelBackground(page)
        val root = FrameLayout(this).apply {
            elevation = dp(18).toFloat()
        }
        val columns = page.columns.coerceIn(2, 20)
        val rows = maxOf(
            page.rows.coerceIn(1, 30),
            page.items.maxOfOrNull {
                (it.position.coerceAtLeast(0) / columns) +
                    ceil(it.offsetY.coerceIn(0f, 0.95f) + it.spanY).toInt() +
                    AppPrefs.labelRows(this, it.type)
            } ?: 1
        ).coerceIn(1, 30)
        val viewportWidthDp = PanelViewportMetrics.widthDp(page.areaColumns, page.cellWidthDp)
        val viewportHeightDp = PanelViewportMetrics.heightDp(page.areaRows, page.rowHeightDp)
        val surfaceWidth = dp(maxOf(
            viewportWidthDp,
            PanelViewportMetrics.widthDp(columns, page.cellWidthDp)
        ))
        val grid = GridLayout(this).apply {
            columnCount = columns
            rowCount = rows
            setPadding(dp(2), dp(2), dp(2), dp(2))
            clipChildren = false
            clipToPadding = false
        }
        popupList = grid
        val surface = FrameLayout(this).apply {
            addView(grid, FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.TOP or Gravity.CENTER_HORIZONTAL
            ))
        }
        // Content is pinned to the top so row 0 hugs the panel edge; extra space
        // stays below the grid instead of pushing it down, exactly like the preview.
        val vertical = ScrollView(this).apply {
            isFillViewport = false
            isVerticalScrollBarEnabled = false
            addView(surface, FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.WRAP_CONTENT
            ))
        }
        val horizontal = android.widget.HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            isFillViewport = false
            addView(vertical, FrameLayout.LayoutParams(surfaceWidth, dp(viewportHeightDp)))
        }
        root.addView(horizontal, FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT,
            FrameLayout.LayoutParams.MATCH_PARENT
        ).apply {
            val inset = dp(page.areaPaddingDp.coerceIn(0, 100))
            setMargins(inset, inset, inset, inset)
        })
        grid.setOnTouchListener(panelSwipeListener)
        root.setOnTouchListener(panelSwipeListener)
        popupViewport = vertical
        popupScroller = horizontal
        showOverlayPanel(
            root,
            dp(PanelViewportMetrics.panelWidthDp(page)),
            dp(PanelViewportMetrics.panelHeightDp(page)),
            windowBackground = popupBackground,
            surface = OverlaySurface.WIDGETS,
            cornerDp = page.cornerDp
        )
        // Widget views are inflated only after the panel window is up, during the
        // open fade, so RemoteViews loading does not stall the first frame.
        root.postDelayed({
            populateWidgetList(root)
            horizontal.scrollTo(
                ((vertical.width - horizontal.width) / 2).coerceAtLeast(0),
                0
            )
        }, 32L)
    }

    private fun populateWidgetList(root: View? = popup) {
        if (root !is FrameLayout || popupList == null) return
        val grid = popupList ?: return
        popupAddButton?.let { button ->
            (button.parent as? ViewGroup)?.removeView(button)
            popupAddButton = null
        }
        grid.removeAllViews()
        val pages = AppPrefs.panelPages(this, usesLandscapeLayout())
        val page = pages.firstOrNull { it.id == AppPrefs.currentPanelId(this, usesLandscapeLayout()) }
            ?: pages.first()
        grid.background = if (popupEditMode) {
            PanelEditDialogs.guideBackground(
                this,
                page.columns,
                page.cellWidthDp,
                page.rowHeightDp
            )
        } else {
            null
        }
        val columns = page.columns.coerceIn(2, 20)
        val maxRowExclusive = page.items.maxOfOrNull { item ->
            (item.position.coerceAtLeast(0) / columns) +
                ceil(item.offsetY.coerceIn(0f, 0.95f) + item.spanY).toInt() +
                AppPrefs.labelRows(this, item.type)
        } ?: 1
        val rows = maxOf(page.rows.coerceIn(1, 30), maxRowExclusive).coerceIn(1, 30)
        grid.rowCount = rows
        val occupied = mutableSetOf<Int>()
        val showLabels = AppPrefs.showPanelLabels(this)
        page.items.forEach { item ->
            val position = item.position.coerceAtLeast(0)
            val row = position / columns
            val column = position % columns
            if (row >= rows) return@forEach
            val offsetX = item.offsetX.coerceIn(0f, 0.95f)
            val offsetY = item.offsetY.coerceIn(0f, 0.95f)
            val labelRows = AppPrefs.labelRows(this, item.type)
            // Fractional spans and offsets draw at their exact size but reserve
            // whole cells (ceil), so neighbours keep clear of the half cell and
            // of the name row below the icon. Free mode skips collisions.
            val spanX = item.spanX.coerceIn(
                1f,
                (columns - column - offsetX).coerceAtLeast(1f)
            )
            val spanY = item.spanY.coerceIn(
                1f,
                (rows - row - offsetY - labelRows).coerceAtLeast(1f)
            )
            val occupiedX = ceil(offsetX + spanX).toInt().coerceAtLeast(1)
                .coerceAtMost(columns - column)
            val occupiedY = (ceil(offsetY + spanY).toInt().coerceAtLeast(1) + labelRows)
                .coerceAtMost(rows - row)
            for (dy in 0 until occupiedY) for (dx in 0 until occupiedX) {
                occupied.add((row + dy) * columns + column + dx)
            }
            val child = createPopupItem(item, page.cellWidthDp, page.rowHeightDp, spanX, spanY)
            // The holder takes the whole reserved (ceil) slot so GridLayout keeps
            // exact whole-cell rows/columns; the item itself is drawn at the
            // fractional size at the top-start, leaving the half cell empty.
            val holder = FrameLayout(this).apply {
                clipChildren = false
                clipToPadding = false
                addView(child, FrameLayout.LayoutParams(
                    PanelViewportMetrics.spanPx(this@FloatBallService, page.cellWidthDp, spanX),
                    PanelViewportMetrics.spanPx(this@FloatBallService, page.rowHeightDp, spanY),
                    Gravity.TOP or Gravity.START
                ).apply {
                    leftMargin = PanelViewportMetrics.shiftPx(
                        this@FloatBallService, page.cellWidthDp, offsetX
                    )
                    topMargin = PanelViewportMetrics.shiftPx(
                        this@FloatBallService, page.rowHeightDp, offsetY
                    )
                })
                if (labelRows > 0 && showLabels) {
                    val labelView = PanelEditDialogs.panelLabelView(
                        this@FloatBallService,
                        item.label
                    )
                    if (!popupEditMode) {
                        labelView.setOnClickListener {
                            launchPanelItem(item)
                            scheduleCloseAfterTap()
                        }
                    }
                    addView(
                        labelView,
                        FrameLayout.LayoutParams(
                            PanelViewportMetrics.spanPx(
                                this@FloatBallService, page.cellWidthDp, spanX
                            ),
                            PanelViewportMetrics.sizePx(
                                this@FloatBallService, page.rowHeightDp / 2
                            ),
                            Gravity.TOP or Gravity.START
                        ).apply {
                            leftMargin = PanelViewportMetrics.shiftPx(
                                this@FloatBallService, page.cellWidthDp, offsetX
                            )
                            topMargin = PanelViewportMetrics.shiftPx(
                                this@FloatBallService, page.rowHeightDp, offsetY
                            ) + PanelViewportMetrics.spanPx(
                                this@FloatBallService, page.rowHeightDp, spanY
                            )
                        }
                    )
                }
            }
            val params = GridLayout.LayoutParams(
                GridLayout.spec(row, occupiedY),
                GridLayout.spec(column, occupiedX)
            ).apply {
                // Exact slot span: n cells plus the (n - 1) inner gaps. Using
                // dp(cell * span) made spanned widgets narrower than the slots
                // they covered, which is what made them drift from the grid.
                width = PanelViewportMetrics.spanPx(this@FloatBallService, page.cellWidthDp, occupiedX)
                height = PanelViewportMetrics.spanPx(this@FloatBallService, page.rowHeightDp, occupiedY)
                setMargins(dp(3), dp(3), dp(3), dp(3))
            }
            grid.addView(holder, params)
        }
        val slotCount = maxOf(rows, page.rows.coerceIn(1, 30)) * columns
        for (position in 0 until slotCount) {
            if (position in occupied) continue
            val row = position / columns
            val column = position % columns
            var pressX = 0f
            var pressY = 0f
            val blank = FrameLayout(this).apply {
                isLongClickable = true
                setOnTouchListener { _, event ->
                    panelSwipeListener.onTouch(this, event)
                    if (event.actionMasked == MotionEvent.ACTION_DOWN ||
                        event.actionMasked == MotionEvent.ACTION_MOVE
                    ) {
                        pressX = event.x
                        pressY = event.y
                    }
                    false
                }
                setOnLongClickListener {
                    showInlineAddButton(root, this, position, pressX, pressY)
                    true
                }
            }
            grid.addView(blank, GridLayout.LayoutParams(
                GridLayout.spec(row),
                GridLayout.spec(column)
            ).apply {
                width = PanelViewportMetrics.sizePx(this@FloatBallService, page.cellWidthDp)
                height = PanelViewportMetrics.sizePx(this@FloatBallService, page.rowHeightDp)
                setMargins(dp(3), dp(3), dp(3), dp(3))
            })
        }
    }

    private fun createPopupItem(
        item: PanelItem,
        cellWidthDp: Int,
        rowHeightDp: Int,
        spanX: Float = item.spanX,
        spanY: Float = item.spanY
    ): View {
        val wrapper = FrameLayout(this).apply {
            clipChildren = false
            clipToPadding = false
        }
        val content = if (item.type == PanelItemType.WIDGET) {
            val id = item.value.toIntOrNull() ?: return View(this)
            val info = AppWidgetManager.getInstance(this).getAppWidgetInfo(id)
            if (info == null) {
                AppPrefs.removeWidget(this, id)
                widgetHost.deleteAppWidgetId(id)
                return View(this)
            }
            try {
                widgetHost.createView(this, id, info).apply {
                    // Report the exact pixel slot converted to dp (see spanDp):
                    // the old dp arithmetic rounded up at large spans, so a
                    // widget filling 100% of the cells was laid out wider than
                    // its view and got cropped.
                    val widthDp = PanelViewportMetrics.spanDp(this@FloatBallService, cellWidthDp, spanX)
                    val heightDp = PanelViewportMetrics.spanDp(this@FloatBallService, rowHeightDp, spanY)
                    updateAppWidgetSize(null, widthDp, heightDp, widthDp, heightDp)
                    setOnTouchListener { _, event ->
                        if (popupEditMode) return@setOnTouchListener true
                        panelSwipeListener.onTouch(this, event)
                        false
                    }
                }
            } catch (error: RuntimeException) {
                Log.e(TAG, "Unable to create widget view for $id", error)
                View(this)
            }
        } else {
            createPanelShortcut(
                item,
                tileWidthDp = PanelViewportMetrics.spanDp(this, cellWidthDp, spanX),
                tileHeightDp = PanelViewportMetrics.spanDp(this, rowHeightDp, spanY)
            )
        }
        wrapper.addView(content, FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT,
            FrameLayout.LayoutParams.MATCH_PARENT
        ))
        if (popupEditMode) {
            blockWidgetTouches(content)
            showPopupItemControls(wrapper, item)
        }
        return wrapper
    }

    private fun blockWidgetTouches(view: View) {
        view.setOnTouchListener { _, _ -> true }
        if (view is ViewGroup) {
            for (index in 0 until view.childCount) {
                blockWidgetTouches(view.getChildAt(index))
            }
        }
    }



    /** Vertical bars ordered by Cài đặt → Bảng mở rộng, with optional shortcuts below. */
    private fun showExpansionPanel() {
        if (popup != null) removePopup(stopIfEmpty = false)
        val panel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14), dp(14), dp(14), dp(12))
        }
        val audio = getSystemService(android.media.AudioManager::class.java)
        val sliderKeys = AppPrefs.expansionSliders(this)
        val ringerChoices = AppPrefs.expansionRingerModes(this).filter { it.enabled }
        val showRinger = audio != null && ringerChoices.isNotEmpty()
        val quickToggles = AppPrefs.expansionQuickToggles(this)
        val showModeRow = showRinger || quickToggles.any { it != null }
        val widthDp = (28 + 50 * sliderKeys.size).coerceIn(200, 390)
        // Icon row + 172dp bars + panel padding, plus the mode row when shown.
        val baseHeightDp = 229 + if (showModeRow) 48 else 0

        // Bar order and visibility come from Cài đặt → Bảng mở rộng; media is last
        // by default so it sits at the far right edge of the panel.
        val volumeRows = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            setPadding(0, dp(2), 0, dp(2))
        }
        val brightnessValue = try {
            Settings.System.getInt(contentResolver, Settings.System.SCREEN_BRIGHTNESS, 128).coerceIn(1, 255)
        } catch (_: Exception) { 128 }
        sliderKeys.forEach { key ->
            if (key == "brightness") {
                addVerticalLevelSlider(
                    volumeRows, PopupIcon.BRIGHTNESS, "Sáng", 255, brightnessValue,
                    onChanged = { updateBrightness(it) }
                )
                return@forEach
            }
            if (audio == null) return@forEach
            val stream = when (key) {
                "media" -> android.media.AudioManager.STREAM_MUSIC
                "ring" -> android.media.AudioManager.STREAM_RING
                "notification" -> android.media.AudioManager.STREAM_NOTIFICATION
                else -> android.media.AudioManager.STREAM_ALARM
            }
            val icon = when (key) {
                "media" -> PopupIcon.MEDIA
                "ring" -> PopupIcon.RING
                "notification" -> PopupIcon.NOTIFICATION
                else -> PopupIcon.ALARM
            }
            val label = when (key) {
                "media" -> "Media"
                "ring" -> "Chuông"
                "notification" -> "Thông báo"
                else -> "Báo thức"
            }
            val maximum = audio.getStreamMaxVolume(stream).coerceAtLeast(1)
            val current = audio.getStreamVolume(stream).coerceIn(0, maximum)
            addVerticalLevelSlider(
                volumeRows,
                icon,
                label,
                maximum,
                current,
                { applyStreamVolume(audio, stream, it) },
                { finishStreamVolume(audio, stream, it) }
            )
        }
        panel.addView(volumeRows)
        // Ringer pill flanked by the two optional quick buttons
        // (Cài đặt → Bảng mở rộng → Lối tắt cạnh nút chuông).
        if (showModeRow) {
            val leftKey = quickToggles.getOrNull(0)
            val rightKey = quickToggles.getOrNull(1)
            val modeRow = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
            if (leftKey != null) {
                modeRow.addView(
                    quickToggleButton(leftKey),
                    LinearLayout.LayoutParams(dp(36), dp(36)).apply { marginEnd = dp(8) }
                )
            }
            if (showRinger && audio != null) {
                modeRow.addView(
                    ringerModePill(audio, ringerChoices),
                    LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, dp(36)).apply {
                        if (rightKey != null) marginEnd = dp(8)
                    }
                )
            }
            if (rightKey != null) {
                modeRow.addView(quickToggleButton(rightKey), LinearLayout.LayoutParams(dp(36), dp(36)))
            }
            panel.addView(
                modeRow,
                LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, dp(36)).apply {
                    topMargin = dp(12)
                    gravity = Gravity.CENTER_HORIZONTAL
                }
            )
        }

        // Shortcuts are managed in Cài đặt → Bảng mở rộng, so the panel shows
        // only filled slots and shrinks to the bars when there are none.
        val shortcutEntries = AppPrefs.expansionShortcuts(this)
            .mapIndexedNotNull { index, shortcut -> shortcut?.let { index to it } }
        val shortcutRows = shortcutEntries.chunked(4)
        // Toggle row (30dp + 3dp) + area padding, then 44dp rows with 3dp gaps.
        val shortcutHeightDp = if (shortcutRows.isEmpty()) 0 else {
            38 + shortcutRows.size * 44 + (shortcutRows.size - 1) * 3
        }
        val maxHeightPx = resources.displayMetrics.heightPixels - dp(80)
        val expandedHeightPx = minOf(dp(baseHeightDp + shortcutHeightDp), maxHeightPx)
        val collapsedHeightPx = minOf(dp(baseHeightDp + 38), maxHeightPx)
        if (shortcutRows.isNotEmpty()) {
            val shortcutArea = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(0, dp(5), 0, 0)
            }
            shortcutRows.forEachIndexed { rowIndex, rowShortcuts ->
                val shortcutRow = LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER
                    if (rowIndex > 0) setPadding(0, dp(3), 0, 0)
                }
                rowShortcuts.forEach { (_, shortcut) ->
                    val cell = FrameLayout(this).apply {
                        background = sliderTileBackground()
                        val panelItem = PanelItem(shortcut.type, shortcut.value, shortcut.label)
                        val shortcutView = createPanelShortcut(
                            panelItem,
                            tileWidthDp = 44,
                            tileHeightDp = 44
                        )
                        addView(shortcutView, FrameLayout.LayoutParams(
                            FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT
                        ))
                        contentDescription = shortcut.label
                        // Expansion taps follow the auto-close preference; the
                        // block below replaces the panel-shortcut default tap.
                        shortcutView.setOnClickListener {
                            launchExpansionShortcut(panelItem)
                        }
                        // Long press forces a freeform window; removing shortcuts
                        // stays in Cài đặt → Bảng mở rộng.
                        shortcutView.setOnLongClickListener {
                            if (shortcut.type == PanelItemType.APP) {
                                val component = ComponentName.unflattenFromString(shortcut.value)
                                val opened = component != null && FloatingApps.openFreeform(
                                    this@FloatBallService,
                                    component,
                                    launchTriggerPoint()
                                )
                                if (opened) {
                                    // Always close: the float window lives behind
                                    // the panel, not inside it.
                                    handler.postDelayed({ removePopup() }, 180)
                                } else {
                                    Toast.makeText(
                                        this@FloatBallService,
                                        R.string.expansion_freeform_disabled,
                                        Toast.LENGTH_SHORT
                                    ).show()
                                }
                            } else {
                                Toast.makeText(
                                    this@FloatBallService,
                                    R.string.expansion_freeform_apps_only,
                                    Toast.LENGTH_SHORT
                                ).show()
                            }
                            true
                        }
                    }
                    shortcutRow.addView(cell, LinearLayout.LayoutParams(0, dp(44), 1f).apply {
                        setMargins(dp(3), 0, dp(3), 0)
                    })
                }
                shortcutArea.addView(shortcutRow)
            }

            var shortcutsExpanded = true
            val shortcutToggle = FrameLayout(this).apply {
                isClickable = true
                isFocusable = true
                contentDescription = "Thu gọn hoặc mở rộng lối tắt"
                addView(PopupIconView(this@FloatBallService, PopupIcon.CHEVRON_UP).apply {
                    setIconColor(Color.WHITE)
                }, FrameLayout.LayoutParams(dp(22), dp(22), Gravity.CENTER))
                setOnClickListener {
                    shortcutsExpanded = !shortcutsExpanded
                    shortcutArea.visibility = if (shortcutsExpanded) View.VISIBLE else View.GONE
                    (getChildAt(0) as? PopupIconView)?.setIcon(shortcutsExpanded)
                    // The window background is the panel: resize it with the content,
                    // otherwise the collapsed panel leaves a tall empty sheet.
                    popupDialog?.window?.setLayout(
                        dp(widthDp),
                        if (shortcutsExpanded) expandedHeightPx else collapsedHeightPx
                    )
                }
            }
            panel.addView(shortcutToggle, LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(30)
            ).apply { topMargin = dp(3) })
            panel.addView(shortcutArea)
        }

        val scroll = android.widget.ScrollView(this).apply {
            isFillViewport = true
            clipToPadding = false
            addView(panel, ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ))
        }
        // Slider columns + mode pill + panel padding, then the optional
        // shortcut block (toggle + 44dp rows).
        showOverlayPanel(
            scroll,
            dp(widthDp),
            expandedHeightPx,
            windowBackground = sharedPanelBackground(),
            surface = OverlaySurface.EXPANSION,
            cornerDp = AppPrefs.sharedPanelCorner(this)
        )
    }

    /** Compact bell / vibrate / silent chips; order and visibility come from Cài đặt → Bảng mở rộng. */
    private fun ringerModePill(
        audio: android.media.AudioManager,
        choices: List<RingerModeChoice>
    ): LinearLayout {
        val cells = mutableListOf<Triple<FrameLayout, LucideGlyphView, Int>>()
        val pill = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(dp(3), dp(3), dp(3), dp(3))
            background = GradientDrawable().apply {
                setColor(Color.argb(42, 235, 244, 255))
                cornerRadius = dp(18).toFloat()
                setStroke(dp(1), Color.argb(46, 235, 244, 255))
            }
        }
        fun refresh() {
            val current = runCatching { audio.ringerMode }
                .getOrDefault(android.media.AudioManager.RINGER_MODE_NORMAL)
            cells.forEach { (cell, icon, mode) ->
                val active = mode == current
                cell.background = if (active) GradientDrawable().apply {
                    setColor(GlassUi.SLIDER_COLOR)
                    cornerRadius = dp(15).toFloat()
                } else null
                icon.setIconColor(if (active) Color.rgb(10, 20, 30) else Color.argb(190, 245, 248, 252))
            }
        }
        choices.forEach { choice ->
            val (mode, glyph, label) = when (choice.key) {
                "vibrate" -> Triple(android.media.AudioManager.RINGER_MODE_VIBRATE, "vibrate", "Rung")
                "silent" -> Triple(android.media.AudioManager.RINGER_MODE_SILENT, "bell-off", "Im lặng")
                else -> Triple(android.media.AudioManager.RINGER_MODE_NORMAL, "bell", "Chuông")
            }
            val icon = LucideGlyphView(this, glyph, Color.WHITE)
            val cell = FrameLayout(this).apply {
                contentDescription = label
                isClickable = true
                isFocusable = true
                addView(icon, FrameLayout.LayoutParams(dp(16), dp(16), Gravity.CENTER))
                setOnClickListener {
                    runCatching { audio.ringerMode = mode }
                    refresh()
                }
                // The panel has no settings gear any more: long press opens
                // the ringer-chip editor in Cài đặt → Bảng mở rộng.
                setOnLongClickListener {
                    removePopup(stopIfEmpty = false)
                    runCatching {
                        startActivity(
                            Intent(this@FloatBallService, ExpansionSettingsActivity::class.java)
                                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                        )
                    }
                    true
                }
            }
            cells.add(Triple(cell, icon, mode))
            pill.addView(cell, LinearLayout.LayoutParams(dp(40), dp(30)))
        }
        refresh()
        return pill
    }

    /** One circular glass button beside the ringer pill; accent fill marks the ON state. */
    private fun quickToggleButton(key: String): FrameLayout {
        val icon = LucideGlyphView(this, quickToggleGlyph(key), GlassUi.ICON_COLOR)
        val button = FrameLayout(this).apply {
            contentDescription = quickToggleLabel(key)
            isClickable = true
            isFocusable = true
            addView(icon, FrameLayout.LayoutParams(dp(18), dp(18), Gravity.CENTER))
        }
        fun refresh() {
            val on = quickToggleActive(key)
            button.background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(if (on) GlassUi.SLIDER_COLOR else Color.argb(42, 235, 244, 255))
                setStroke(dp(1), if (on) Color.TRANSPARENT else Color.argb(46, 235, 244, 255))
            }
            icon.setIconName(quickToggleGlyph(key))
            icon.setIconColor(if (on) Color.rgb(10, 20, 30) else GlassUi.ICON_COLOR)
        }
        button.setOnClickListener {
            runQuickToggle(key)
            refresh()
            // Night Light is written through Shizuku on a worker thread, so the
            // secure setting needs a moment before it reads back as ON.
            handler.postDelayed({ refresh() }, 420)
        }
        // Live state while the panel is open: hardware keys (torch, headset
        // play/pause) or another app can flip these without our knowledge.
        val poll = object : Runnable {
            override fun run() {
                refresh()
                handler.postDelayed(this, 700)
            }
        }
        button.addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
            override fun onViewAttachedToWindow(v: View) {
                handler.removeCallbacks(poll)
                handler.post(poll)
            }

            override fun onViewDetachedFromWindow(v: View) {
                handler.removeCallbacks(poll)
            }
        })
        refresh()
        return button
    }

    private fun quickToggleActive(key: String): Boolean = when (key) {
        "auto_brightness" -> isAutoBrightness()
        "media_play_pause" ->
            getSystemService(android.media.AudioManager::class.java)?.isMusicActive == true
        "torch" -> torchOn
        "auto_rotate" -> try {
            Settings.System.getInt(contentResolver, Settings.System.ACCELEROMETER_ROTATION, 0) == 1
        } catch (_: Exception) { false }
        "night_light" -> isNightLight()
        "keep_screen_on" -> AppPrefs.keepScreenOn(this)
        else -> false
    }

    private fun quickToggleGlyph(key: String): String = when (key) {
        "auto_brightness" -> if (quickToggleActive(key)) "sun-medium" else "sun"
        "media_play_pause" -> if (quickToggleActive(key)) "pause" else "play"
        "torch" -> "flashlight"
        "auto_rotate" -> "rotate-cw"
        "night_light" -> "moon"
        "keep_screen_on" -> "coffee"
        else -> "zap"
    }

    private fun quickToggleLabel(key: String): String = when (key) {
        "auto_brightness" -> "Sáng tự động"
        "media_play_pause" -> "Phát hoặc tạm dừng nhạc"
        "torch" -> "Đèn pin"
        "auto_rotate" -> "Xoay màn hình"
        "night_light" -> "Ánh sáng đêm"
        "keep_screen_on" -> "Giữ màn hình luôn sáng"
        else -> "Lối tắt nhanh"
    }

    private fun runQuickToggle(key: String) {
        when (key) {
            "auto_brightness" -> setAutoBrightness(!isAutoBrightness())
            "media_play_pause" ->
                WidgetMedia.dispatchKey(this, android.view.KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE)
            "torch" -> performFlashlightToggle()
            "auto_rotate" -> {
                if (!Settings.System.canWrite(this)) {
                    promptBrightnessPermission()
                    return
                }
                try {
                    val auto = Settings.System.getInt(
                        contentResolver, Settings.System.ACCELEROMETER_ROTATION, 0
                    ) == 1
                    Settings.System.putInt(
                        contentResolver,
                        Settings.System.ACCELEROMETER_ROTATION,
                        if (auto) 0 else 1
                    )
                } catch (error: Exception) {
                    Log.e(TAG, "Unable to toggle auto-rotate", error)
                }
            }
            "night_light" -> setNightLight(!isNightLight())
            "keep_screen_on" -> setKeepScreenOn(!AppPrefs.keepScreenOn(this))
        }
    }

    /** Raises SCREEN_OFF_TIMEOUT to the maximum and restores the saved value on OFF. */
    private fun setKeepScreenOn(enable: Boolean): Boolean {
        if (!Settings.System.canWrite(this)) {
            promptBrightnessPermission()
            return false
        }
        return try {
            if (enable) {
                val previous = Settings.System.getInt(
                    contentResolver, Settings.System.SCREEN_OFF_TIMEOUT, 60000
                ).takeIf { it in 15000..1800000 } ?: 60000
                AppPrefs.setKeepScreenOnTimeout(this, previous)
                Settings.System.putInt(
                    contentResolver, Settings.System.SCREEN_OFF_TIMEOUT, Int.MAX_VALUE
                )
            } else {
                Settings.System.putInt(
                    contentResolver,
                    Settings.System.SCREEN_OFF_TIMEOUT,
                    AppPrefs.keepScreenOnTimeout(this)
                )
            }
            AppPrefs.setKeepScreenOn(this, enable)
            true
        } catch (error: Exception) {
            Log.e(TAG, "Unable to toggle keep-screen-on", error)
            false
        }
    }

    /**
     * Circle to Search: every Panels overlay is removed first so the scan sees
     * a clean screen, then the system omni session is started. The ball comes
     * back once the scan has had time to take its screenshot.
     */
    private fun showScreenSearch() {
        screenSearchActive = true
        removePopup(stopIfEmpty = false)
        removeFloatBall()
        handler.postDelayed({
            CircleSearch.fire(this, AppPrefs.circleSearchDelay(this)) {
                if (AppPrefs.floatBallEnabled(this)) {
                    handler.postDelayed({
                        screenSearchActive = false
                        if (floatBall == null && popup == null) showFloatBall()
                    }, SCREEN_SEARCH_RESTORE_DELAY_MS)
                } else {
                    screenSearchActive = false
                    if (!BackgroundRecordingService.isActive) stopSelf()
                }
            }
        }, SCREEN_SEARCH_HIDE_DELAY_MS)
    }

    private fun showBrightnessSlider() {
        if (popup != null) removePopup(stopIfEmpty = false)
        val current = try {
            Settings.System.getInt(contentResolver, Settings.System.SCREEN_BRIGHTNESS, 128).coerceIn(1, 255)
        } catch (_: Exception) { 128 }
        val valueLabel = TextView(this).apply {
            text = "${current * 100 / 255}%"
            textSize = 14f
            setTextColor(Color.WHITE)
            setTypeface(typeface, android.graphics.Typeface.BOLD)
            includeFontPadding = false
        }
        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            addView(PopupIconView(this@FloatBallService, PopupIcon.BRIGHTNESS).apply {
                setIconColor(Color.WHITE)
            }, LinearLayout.LayoutParams(dp(20), dp(20)))
            addView(TextView(this@FloatBallService).apply {
                text = "Độ sáng"
                textSize = 14f
                setTextColor(Color.WHITE)
                setTypeface(typeface, android.graphics.Typeface.BOLD)
                includeFontPadding = false
            }, LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { marginStart = dp(8) })
            addView(valueLabel, LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { marginStart = dp(8) })
        }
        var autoOn = isAutoBrightness()
        var nightOn = isNightLight()
        val autoOption = BrightnessOption("Tự động sáng", "sun", autoOn).apply {
            root.setOnClickListener {
                val next = !autoOn
                if (setAutoBrightness(next)) {
                    autoOn = next
                    setOn(next)
                }
            }
        }
        val nightOption = BrightnessOption("Ánh sáng đêm", "moon", nightOn).apply {
            root.setOnClickListener {
                val next = !nightOn
                if (setNightLight(next)) {
                    nightOn = next
                    setOn(next)
                }
            }
        }
        val optionsRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            addView(autoOption.root, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
            addView(nightOption.root, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        }
        // Landscape turns the tall bar into a wide one so it stays comfortable.
        val panelLandscape = resources.configuration.orientation ==
            android.content.res.Configuration.ORIENTATION_LANDSCAPE
        val track = VerticalBrightnessTrackView(
            this@FloatBallService, 255, current,
            onValueChanged = {
                updateBrightness(it)
                valueLabel.text = "${it * 100 / 255}%"
            },
            onFinished = {
                autoOn = isAutoBrightness()
                autoOption.setOn(autoOn)
            },
            horizontal = panelLandscape
        )
        val panel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(dp(14), dp(16), dp(14), dp(16))
            addView(header, LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, dp(26)
            ))
            addView(
                track,
                if (panelLandscape) {
                    LinearLayout.LayoutParams(dp(360), dp(56))
                } else {
                    LinearLayout.LayoutParams(dp(92), dp(268))
                }.apply { topMargin = dp(10) }
            )
            addView(optionsRow, LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(14) })
        }
        showOverlayPanel(
            panel,
            dp(if (panelLandscape) 392 else 252),
            dp(if (panelLandscape) 232 else 436),
            windowBackground = sharedPanelBackground(),
            surface = OverlaySurface.BRIGHTNESS,
            cornerDp = AppPrefs.sharedPanelCorner(this)
        )
    }

    /** One of the three round switches under the brightness pill. */
    private inner class BrightnessOption(
        label: String,
        iconName: String,
        on: Boolean
    ) {
        val root: LinearLayout
        private val tile = FrameLayout(this@FloatBallService)
        private val icon = LucideGlyphView(this@FloatBallService, iconName)
        private val status = TextView(this@FloatBallService)

        init {
            tile.addView(icon, FrameLayout.LayoutParams(dp(22), dp(22), Gravity.CENTER))
            val title = TextView(this@FloatBallService).apply {
                text = label
                textSize = 11f
                setTextColor(Color.WHITE)
                gravity = Gravity.CENTER
                includeFontPadding = false
                setPadding(dp(2), dp(6), dp(2), 0)
            }
            status.apply {
                textSize = 10f
                gravity = Gravity.CENTER
                includeFontPadding = false
                setPadding(0, dp(2), 0, 0)
            }
            root = LinearLayout(this@FloatBallService).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER_HORIZONTAL
                addView(tile, LinearLayout.LayoutParams(dp(52), dp(52)))
                addView(title)
                addView(status)
            }
            setOn(on)
        }

        fun setOn(on: Boolean) {
            tile.background = GradientDrawable().apply {
                cornerRadius = dp(17).toFloat()
                setColor(if (on) GlassUi.ACCENT else Color.argb(48, 235, 240, 250))
            }
            icon.setIconColor(if (on) Color.argb(235, 22, 22, 24) else Color.WHITE)
            status.text = if (on) "Bật" else "Tắt"
            status.setTextColor(if (on) GlassUi.ACCENT else Color.argb(150, 220, 228, 238))
        }
    }

    private fun isAutoBrightness(): Boolean = try {
        Settings.System.getInt(
            contentResolver,
            Settings.System.SCREEN_BRIGHTNESS_MODE
        ) == Settings.System.SCREEN_BRIGHTNESS_MODE_AUTOMATIC
    } catch (_: Exception) { false }

    private fun setAutoBrightness(enable: Boolean): Boolean {
        if (!Settings.System.canWrite(this)) {
            promptBrightnessPermission()
            return false
        }
        return try {
            Settings.System.putInt(
                contentResolver,
                Settings.System.SCREEN_BRIGHTNESS_MODE,
                if (enable) {
                    Settings.System.SCREEN_BRIGHTNESS_MODE_AUTOMATIC
                } else {
                    Settings.System.SCREEN_BRIGHTNESS_MODE_MANUAL
                }
            )
        } catch (_: Exception) { false }
    }

    private fun isNightLight(): Boolean = try {
        Settings.Secure.getInt(contentResolver, "night_display_activated") == 1
    } catch (_: Exception) { false }

    /** Night Light needs shell access (Shizuku), otherwise open its settings. */
    private fun setNightLight(enable: Boolean): Boolean {
        if (!FloatingApps.shizukuReady()) {
            Toast.makeText(this, R.string.quick_toggle_needs_shizuku, Toast.LENGTH_SHORT).show()
            openSystemPage("android.settings.NIGHT_DISPLAY_SETTINGS")
            return false
        }
        FloatingApps.shizukuShell(
            "settings put secure night_display_activated " + if (enable) 1 else 0
        )
        return true
    }

    private fun openSystemPage(action: String) {
        try {
            val intent = Intent(action).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            if (intent.resolveActivity(packageManager) != null) {
                startActivity(intent)
                return
            }
        } catch (_: Exception) {
        }
        try {
            startActivity(
                Intent(Settings.ACTION_DISPLAY_SETTINGS)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            )
        } catch (_: Exception) {
        }
    }

    /**
     * Rounded two-tone pill: a translucent accent track with a solid accent
     * fill up to a thin white crossbar thumb. The crossbar is only as wide as
     * the pill at its height, so it never floats outside the rounded frame.
     * Drawn vertically, or horizontally when the panel sits in landscape.
     */
    private inner class VerticalBrightnessTrackView(
        context: Context,
        private val maximum: Int,
        initialProgress: Int,
        private val onValueChanged: (Int) -> Unit,
        private val onFinished: ((Int) -> Unit)? = null,
        private val horizontal: Boolean = false
    ) : View(context) {
        private val density = resources.displayMetrics.density
        private val margin = 6f * density
        private val handleHalf = 1.4f * density
        private val trackPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            // The empty tone fades together with the fill transparency.
            color = GlassUi.withAlpha(GlassUi.SLIDER_COLOR, 0.26f * GlassUi.SLIDER_OPACITY)
        }
        private val activePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = GlassUi.SLIDER_FILL }
        private val handlePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            // Soft translucent crossbar, closer to the misty top half tone.
            color = Color.argb(105, 255, 255, 255)
        }
        private var value = initialProgress.coerceIn(0, maximum)
        private var tracking = false
        private var changed = false
        init { isClickable = true; contentDescription = getString(R.string.brightness_slider) }

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            val fraction = value.toFloat() / maximum
            if (horizontal) drawHorizontal(canvas, fraction) else drawVertical(canvas, fraction)
        }

        private fun drawVertical(canvas: Canvas, fraction: Float) {
            val top = margin
            val bottom = height - margin
            if (bottom <= top) return
            val cx = width / 2f
            val half = (width / 2f - 3f * density).coerceAtLeast(5f * density)
            val radius = half
            val pill = Path().apply {
                addRoundRect(
                    RectF(cx - half, top, cx + half, bottom),
                    radius, radius, Path.Direction.CW
                )
            }
            canvas.drawPath(pill, trackPaint)
            val y = (bottom - (bottom - top) * fraction).coerceIn(top, bottom)
            // Fill is clipped to the pill, so its square top edge can never
            // poke through the rounded caps at either end of the travel.
            if (y < bottom - 0.5f) {
                canvas.save()
                canvas.clipPath(pill)
                canvas.drawRect(cx - half, y, cx + half, bottom, activePaint)
                canvas.restore()
            }
            // Crossbar hugs the silhouette: widest in the straight middle,
            // shortening smoothly over the caps without ever leaving the pill.
            val lineY = y.coerceIn(top + handleHalf, bottom - handleHalf)
            val dy = when {
                lineY < top + radius -> (top + radius) - lineY
                lineY > bottom - radius -> lineY - (bottom - radius)
                else -> 0f
            }
            val widthAtY = if (dy <= 0f) radius else
                kotlin.math.sqrt((radius * radius - dy * dy).coerceAtLeast(0f))
            val lineHalf = (widthAtY + 2f * density * (widthAtY / radius))
                .coerceAtMost(radius + 2f * density)
                .coerceAtLeast(2.5f * density)
            canvas.drawRoundRect(
                cx - lineHalf, lineY - handleHalf, cx + lineHalf, lineY + handleHalf,
                handleHalf, handleHalf, handlePaint
            )
        }

        private fun drawHorizontal(canvas: Canvas, fraction: Float) {
            val left = margin
            val right = width - margin
            if (right <= left) return
            val cy = height / 2f
            val half = (height / 2f - 3f * density).coerceAtLeast(5f * density)
            val radius = half
            val pill = Path().apply {
                addRoundRect(
                    RectF(left, cy - half, right, cy + half),
                    radius, radius, Path.Direction.CW
                )
            }
            canvas.drawPath(pill, trackPaint)
            val x = (left + (right - left) * fraction).coerceIn(left, right)
            if (x > left + 0.5f) {
                canvas.save()
                canvas.clipPath(pill)
                canvas.drawRect(left, cy - half, x, cy + half, activePaint)
                canvas.restore()
            }
            val lineX = x.coerceIn(left + handleHalf, right - handleHalf)
            val dx = when {
                lineX < left + radius -> (left + radius) - lineX
                lineX > right - radius -> lineX - (right - radius)
                else -> 0f
            }
            val heightAtX = if (dx <= 0f) radius else
                kotlin.math.sqrt((radius * radius - dx * dx).coerceAtLeast(0f))
            val lineHalf = (heightAtX + 2f * density * (heightAtX / radius))
                .coerceAtMost(radius + 2f * density)
                .coerceAtLeast(2.5f * density)
            canvas.drawRoundRect(
                lineX - handleHalf, cy - lineHalf, lineX + handleHalf, cy + lineHalf,
                handleHalf, handleHalf, handlePaint
            )
        }

        override fun onTouchEvent(event: MotionEvent): Boolean {
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> { tracking = true; changed = false; parent?.requestDisallowInterceptTouchEvent(true); updateValue(event); return true }
                MotionEvent.ACTION_MOVE -> { if (tracking) updateValue(event); return tracking }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    if (tracking) updateValue(event)
                    tracking = false
                    parent?.requestDisallowInterceptTouchEvent(false)
                    if (changed) onFinished?.invoke(value)
                    performClick()
                    return true
                }
            }
            return tracking
        }
        override fun performClick(): Boolean { super.performClick(); return true }

        private fun updateValue(event: MotionEvent) {
            val span = if (horizontal) width - margin * 2f else height - margin * 2f
            if (span <= 0f) return
            val ratio = if (horizontal) {
                (event.x - margin) / span
            } else {
                (margin + span - event.y) / span
            }
            val next = (ratio.coerceIn(0f, 1f) * maximum).toInt()
            if (next != value) { value = next; changed = true; invalidate(); onValueChanged(value) }
        }
    }

    private fun addVerticalLevelSlider(
        parent: LinearLayout,
        icon: PopupIcon,
        label: String,
        maximum: Int,
        progress: Int,
        onChanged: (Int) -> Unit,
        onFinished: ((Int) -> Unit)? = null
    ) {
        val column = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(dp(2), 0, dp(2), 0)
            addView(PopupIconView(this@FloatBallService, icon).apply {
                setIconColor(Color.WHITE)
                contentDescription = label
            }, LinearLayout.LayoutParams(dp(18), dp(18)).apply { bottomMargin = dp(6) })
            addView(VerticalBrightnessTrackView(this@FloatBallService, maximum.coerceAtLeast(1), progress, {
                onChanged(it)
            }, onFinished), LinearLayout.LayoutParams(dp(36), dp(172)))
        }
        parent.addView(column, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
    }

    private fun sharedPanelBackground() = panelBackground(
        AppPrefs.sharedPanelColor(this),
        AppPrefs.sharedPanelOpacity(this),
        AppPrefs.sharedPanelCorner(this)
    )

    private fun popupPanelBackground(page: WidgetPanelPage? = null): GradientDrawable {
        val target = page ?: selectedPanelPage()
        return panelBackground(
            target?.backgroundColor ?: AppPrefs.popupPanelColor(this),
            target?.backgroundOpacity ?: AppPrefs.popupPanelOpacity(this),
            target?.cornerDp ?: AppPrefs.popupPanelCorner(this),
            widgetPanel = true,
            page = target
        )
    }

    private fun selectedPanelPage(): WidgetPanelPage? {
        val landscape = usesLandscapeLayout()
        return AppPrefs.panelPages(this, landscape)
            .firstOrNull { it.id == AppPrefs.currentPanelId(this, landscape) }
    }

    private fun panelBackground(
        color: Int,
        opacity: Int,
        corner: Int,
        widgetPanel: Boolean = false,
        page: WidgetPanelPage? = null
    ) = GradientDrawable().apply {
        val alpha = opacity.coerceIn(0, 100) * 255 / 100
        setColor(Color.argb(alpha, Color.red(color), Color.green(color), Color.blue(color)))
        cornerRadius = dp(corner).toFloat()
        if (widgetPanel) {
            GlassUi.applyWidgetPanelBorder(
                this@FloatBallService,
                this,
                page?.borderEnabled ?: AppPrefs.widgetPanelBorderEnabled(this@FloatBallService),
                page?.borderAlpha ?: AppPrefs.widgetPanelBorderAlpha(this@FloatBallService),
                page?.borderWidthDp ?: AppPrefs.widgetPanelBorderWidth(this@FloatBallService)
            )
        } else {
            GlassUi.applyPanelBorder(this@FloatBallService, this)
        }
    }

    private fun sliderTileBackground() = GradientDrawable().apply {
        setColor(Color.argb(58, 220, 235, 250))
        cornerRadius = dp(18).toFloat()
        setStroke(dp(1), Color.argb(55, 220, 235, 250))
    }

    private fun promptBrightnessPermission() {
        if (brightnessPermissionPrompted) return
        brightnessPermissionPrompted = true
        showOverlayDialog(AlertDialog.Builder(this)
            .setMessage(R.string.brightness_permission_required)
            .setPositiveButton(R.string.grant_brightness_permission) { _, _ ->
                try {
                    startActivity(Intent(Settings.ACTION_MANAGE_WRITE_SETTINGS)
                        .setData(Uri.parse("package:$packageName"))
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                } catch (error: Exception) {
                    Log.e(TAG, "Unable to open brightness permission settings", error)
                }
            }
            .setNegativeButton(android.R.string.cancel, null))
    }

    private fun updateBrightness(progress: Int) {
        if (!Settings.System.canWrite(this)) {
            promptBrightnessPermission()
            return
        }
        brightnessPermissionPrompted = false
        try {
            Settings.System.putInt(
                contentResolver,
                Settings.System.SCREEN_BRIGHTNESS_MODE,
                Settings.System.SCREEN_BRIGHTNESS_MODE_MANUAL
            )
            val saved = Settings.System.putInt(
                contentResolver,
                Settings.System.SCREEN_BRIGHTNESS,
                progress.coerceIn(1, 255)
            )
            if (!saved) {
                Toast.makeText(this, R.string.brightness_update_failed, Toast.LENGTH_SHORT).show()
            }
        } catch (error: SecurityException) {
            Log.e(TAG, "Unable to update screen brightness", error)
            Toast.makeText(this, R.string.brightness_update_failed, Toast.LENGTH_SHORT).show()
        }
    }

    private fun performFlashlightToggle() {
        if (checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            startActivity(Intent(this, MainActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                putExtra(MainActivity.EXTRA_REQUEST_CAMERA_PERMISSION, true)
                putExtra(MainActivity.EXTRA_RUN_TORCH_AFTER_PERMISSION, true)
            })
            return
        }
        val cameraManager = getSystemService(CameraManager::class.java)
        if (cameraManager == null) {
            Toast.makeText(this, R.string.flashlight_unavailable, Toast.LENGTH_SHORT).show()
            return
        }
        try {
            val cameraId = torchCameraId ?: findTorchCameraId(cameraManager)?.also {
                torchCameraId = it
            }
            if (cameraId == null) {
                Toast.makeText(this, R.string.flashlight_unavailable, Toast.LENGTH_SHORT).show()
                return
            }
            val enabled = !torchOn
            cameraManager.setTorchMode(cameraId, enabled)
            torchOn = enabled
            AppPrefs.setFlashlightEnabled(this, enabled)
        } catch (error: CameraAccessException) {
            Log.e(TAG, "Flashlight is unavailable", error)
            Toast.makeText(this, R.string.flashlight_unavailable, Toast.LENGTH_SHORT).show()
        } catch (error: Exception) {
            Log.e(TAG, "Unable to toggle the flashlight", error)
            Toast.makeText(this, R.string.flashlight_unavailable, Toast.LENGTH_SHORT).show()
        }
    }

    private fun findTorchCameraId(cameraManager: CameraManager): String? {
        var fallback: String? = null
        for (cameraId in cameraManager.cameraIdList) {
            val characteristics = try {
                cameraManager.getCameraCharacteristics(cameraId)
            } catch (error: Exception) {
                Log.w(TAG, "Unable to read camera $cameraId", error)
                continue
            }
            if (characteristics.get(CameraCharacteristics.FLASH_INFO_AVAILABLE) != true) continue
            if (characteristics.get(CameraCharacteristics.LENS_FACING) ==
                CameraCharacteristics.LENS_FACING_BACK
            ) {
                return cameraId
            }
            if (fallback == null) fallback = cameraId
        }
        return fallback
    }

    /**
     * Applied on every drag frame without the system panel so the level follows
     * the finger. Some OEM ROMs ignore volume calls made by a background
     * service; [finishStreamVolume] detects and works around that.
     */
    private fun applyStreamVolume(
        audio: android.media.AudioManager,
        stream: Int,
        requested: Int
    ) {
        try {
            audio.setStreamVolume(
                stream,
                requested.coerceIn(0, audio.getStreamMaxVolume(stream).coerceAtLeast(1)),
                0
            )
        } catch (error: SecurityException) {
            Log.e(TAG, "Unable to update volume stream $stream", error)
        }
    }

    private fun finishStreamVolume(
        audio: android.media.AudioManager,
        stream: Int,
        requested: Int
    ) {
        val clamped = requested.coerceIn(0, audio.getStreamMaxVolume(stream).coerceAtLeast(1))
        try {
            audio.setStreamVolume(stream, clamped, android.media.AudioManager.FLAG_SHOW_UI)
            // OnePlus/Oppo/Realme and similar ROMs silently drop volume changes
            // from a background service; retry from a briefly visible activity.
            if (audio.getStreamVolume(stream) != clamped) {
                VolumeApplyActivity.request(this, stream, clamped)
            }
        } catch (error: SecurityException) {
            Log.e(TAG, "Unable to update volume stream $stream", error)
            Toast.makeText(this, R.string.volume_update_failed, Toast.LENGTH_SHORT).show()
        }
    }

    private fun dp(value: Int): Int =
        (value * resources.displayMetrics.density).toInt()

    private fun maxX(size: Int): Int =
        (resources.displayMetrics.widthPixels - size).coerceAtLeast(0)

    private fun safeTop(): Int {
        val resourceId = resources.getIdentifier("status_bar_height", "dimen", "android")
        return if (resourceId > 0) resources.getDimensionPixelSize(resourceId) else 0
    }

    private fun maxY(size: Int): Int =
        (resources.displayMetrics.heightPixels - safeTop() - size).coerceAtLeast(0)

    private fun clampPosition(params: WindowManager.LayoutParams, size: Int) {
        params.x = params.x.coerceIn(0, maxX(size))
        params.y = (params.y - safeTop()).coerceIn(0, maxY(size)) + safeTop()
    }

    private fun persistPosition(params: WindowManager.LayoutParams, size: Int) {
        val normalizedX = if (maxX(size) == 0) 0f else params.x.toFloat() / maxX(size)
        val normalizedY = if (maxY(size) == 0) 0f else (params.y - safeTop()).toFloat() / maxY(size)
        AppPrefs.setPosition(this, normalizedX, normalizedY)
    }

    private fun applyEdgeHide(params: WindowManager.LayoutParams, size: Int) {
        val landscape = resources.configuration.orientation ==
            android.content.res.Configuration.ORIENTATION_LANDSCAPE
        if (!AppPrefs.floatBallEdgeHideForOrientation(this, landscape)) return
        val value = AppPrefs.floatBallEdgeValue(this, landscape)
        if (value == 0) return
        val hideLeft = if (AppPrefs.floatBallAutoMirror(this)) {
            params.x + size / 2 < resources.displayMetrics.widthPixels / 2
        } else {
            value < 0
        }
        val hiddenAmount = (size * kotlin.math.abs(value) / 100f)
            .toInt()
            .coerceAtMost((size - dp(10)).coerceAtLeast(1))
        params.x = if (hideLeft) -hiddenAmount else maxX(size) + hiddenAmount
    }

    private fun roundedBackground(color: Int, radiusDp: Int): GradientDrawable =
        GradientDrawable().apply {
            setColor(color)
            cornerRadius = dp(radiusDp).toFloat()
        }

    private fun usesLandscapeLayout(): Boolean =
        AppPrefs.landscapeWidgetLayoutEnabled(this) &&
            resources.configuration.orientation == android.content.res.Configuration.ORIENTATION_LANDSCAPE

    private fun showOverlayDialog(builder: AlertDialog.Builder) {
        val overlayType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        } else {
            @Suppress("DEPRECATION")
            WindowManager.LayoutParams.TYPE_PHONE
        }
        val dialog = builder.create()
        dialog.window?.setType(overlayType)
        dialog.show()
    }

    private fun openWidgetPicker(type: String, position: Int) {
        val page = selectedPopupPage()
        // Overlay windows sit above activities, so the panel has to step aside
        // for the picker. ACTION_REFRESH_WIDGETS brings it back when the picker
        // closes, whether an item was added or not.
        if (popupDialog?.isShowing == true) {
            popupTemporarilyHidden = true
            screenBlurBackdrop?.detach()
            screenBlurBackdrop = null
            screenBlurBackdropPanel = null
            popupDialog?.hide()
        }
        try {
            startActivity(Intent(this, WidgetPickerActivity::class.java).apply {
                putExtra(WidgetPickerActivity.EXTRA_ITEM_TYPE, type)
                putExtra(WidgetPickerActivity.EXTRA_LANDSCAPE_LAYOUT, usesLandscapeLayout())
                putExtra(WidgetPickerActivity.EXTRA_PANEL_ID, page.id)
                putExtra(WidgetPickerActivity.EXTRA_POSITION, position)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            })
        } catch (error: Exception) {
            Log.e(TAG, "Unable to open the widget picker", error)
            // Nothing will refresh the panel if the picker never started.
            if (popupTemporarilyHidden) {
                popupTemporarilyHidden = false
                popupDialog?.show()
            }
            Toast.makeText(this, "Không mở được trình chọn", Toast.LENGTH_SHORT).show()
        }
    }

    private fun showPopupItemControls(itemView: FrameLayout, item: PanelItem) {
        itemView.findViewWithTag<View>("popup_remove")?.let { itemView.removeView(it) }
        itemView.findViewWithTag<View>("popup_resize")?.let { itemView.removeView(it) }
        itemView.findViewWithTag<View>("popup_move")?.let { itemView.removeView(it) }
        itemView.addView(popupItemControl(PopupIcon.CLOSE, R.string.remove_panel_item) {
            removePopupItem(item)
        }.apply { tag = "popup_remove" }, FrameLayout.LayoutParams(dp(30), dp(30), Gravity.TOP or Gravity.END))
        val handle = popupItemControl(PopupIcon.RESIZE, R.string.resize_panel_item) {
            showPopupItemSizeDialog(item)
        }.apply {
            tag = "popup_resize"
        }
        itemView.addView(handle, FrameLayout.LayoutParams(dp(34), dp(34), Gravity.BOTTOM or Gravity.END))
        val moveHandle = popupItemControl(PopupIcon.MOVE, R.string.move_panel_item) {
            PanelEditDialogs.showMove(this, item.label) { dx, dy ->
                movePopupItemBy(item, dx, dy)
            }
        }.apply {
            tag = "popup_move"
        }
        itemView.addView(
            moveHandle,
            FrameLayout.LayoutParams(dp(34), dp(34), Gravity.BOTTOM or Gravity.START)
        )
        itemView.foreground = GradientDrawable().apply {
            setColor(Color.TRANSPARENT)
            cornerRadius = dp(12).toFloat()
            setStroke(dp(2), Color.rgb(125, 188, 255))
        }
    }

    private fun popupItemControl(icon: PopupIcon, description: Int, action: () -> Unit): View =
        FrameLayout(this).apply {
            background = roundedBackground(Color.argb(210, 7, 18, 33), dp(10))
            elevation = dp(8).toFloat()
            isClickable = true
            isFocusable = true
            contentDescription = getString(description)
            addView(PopupIconView(this@FloatBallService, icon).apply {
                setIconColor(Color.WHITE)
            }, FrameLayout.LayoutParams(dp(16), dp(16), Gravity.CENTER))
            setOnClickListener { action() }
        }

    private fun removePopupItem(item: PanelItem) {
        val landscape = usesLandscapeLayout()
        val page = selectedPopupPage()
        AppPrefs.removePanelItem(this, landscape, page.id, item.id)
        populateWidgetList()
        val root = popup as? FrameLayout ?: return
        PanelEditDialogs.showUndoNotice(
            root,
            getString(R.string.panel_item_removed),
            onUndo = {
                AppPrefs.addPanelItem(this, landscape, page.id, item)
                populateWidgetList()
            },
            onExpire = {
                if (item.type == PanelItemType.WIDGET) {
                    val id = item.value.toIntOrNull()
                    val usedIds = AppPrefs.widgetIds(this, false) + AppPrefs.widgetIds(this, true)
                    if (id != null && id.toString() !in usedIds) widgetHost.deleteAppWidgetId(id)
                }
            }
        )
    }

    private fun showPopupItemSizeDialog(item: PanelItem) {
        val page = selectedPopupPage()
        val current = page.items.firstOrNull { it.id == item.id } ?: return
        val column = current.position.coerceAtLeast(0) % page.columns
        PanelEditDialogs.showSize(
            this,
            current.spanX,
            current.spanY,
            (page.columns - column).coerceAtLeast(1)
        ) { spanX, spanY ->
            val row = current.position.coerceAtLeast(0) / page.columns
            val targetLeft = kotlin.math.floor(column + current.offsetX).toInt()
            val targetRight = ceil(column + current.offsetX + spanX - 0.001f).toInt()
            val targetTop = kotlin.math.floor(row + current.offsetY).toInt()
            val targetBottom =
                ceil(row + current.offsetY + spanY - 0.001f).toInt() +
                    AppPrefs.labelRows(this, current.type)
            val overlaps = !AppPrefs.panelFreeMode(this) && page.items.any { other ->
                if (other.id == current.id) return@any false
                val otherPosition = other.position.coerceAtLeast(0)
                val otherColumn = otherPosition % page.columns
                val otherRow = otherPosition / page.columns
                val otherLeft = kotlin.math.floor(otherColumn + other.offsetX).toInt()
                val otherRight =
                    ceil(otherColumn + other.offsetX + other.spanX - 0.001f).toInt()
                val otherTop = kotlin.math.floor(otherRow + other.offsetY).toInt()
                val otherBottom =
                    ceil(otherRow + other.offsetY + other.spanY - 0.001f).toInt() +
                        AppPrefs.labelRows(this, other.type)
                targetLeft < otherRight &&
                    targetRight > otherLeft &&
                    targetTop < otherBottom &&
                    targetBottom > otherTop
            }
            if (overlaps) return@showSize false
            val items = page.items.map {
                if (it.id == current.id) it.copy(spanX = spanX, spanY = spanY) else it
            }
            AppPrefs.updatePanel(this, usesLandscapeLayout(), page.copy(items = items))
            populateWidgetList()
            true
        }
    }

    private fun movePopupItemBy(item: PanelItem, dx: Float, dy: Float) {
        when (AppPrefs.movePanelItem(
            this,
            usesLandscapeLayout(),
            selectedPopupPage().id,
            item.id,
            dx,
            dy
        )) {
            PanelMoveResult.MOVED -> populateWidgetList()
            PanelMoveResult.BLOCKED ->
                Toast.makeText(this, R.string.panel_move_blocked, Toast.LENGTH_SHORT).show()
            PanelMoveResult.UNCHANGED -> Unit
        }
    }

    private fun selectedPopupPage(): WidgetPanelPage {
        val landscape = usesLandscapeLayout()
        val pages = AppPrefs.panelPages(this, landscape)
        return pages.firstOrNull { it.id == AppPrefs.currentPanelId(this, landscape) } ?: pages.first()
    }

    private fun showInlineAddButton(root: FrameLayout, cell: View, position: Int, touchX: Float, touchY: Float) {
        popupAddButton?.let { (it.parent as? ViewGroup)?.removeView(it) }
        val rootLocation = IntArray(2)
        val cellLocation = IntArray(2)
        root.getLocationOnScreen(rootLocation)
        cell.getLocationOnScreen(cellLocation)
        val buttonSize = dp(40)
        val button = FrameLayout(this).apply {
            background = roundedBackground(Color.rgb(65, 155, 240), dp(20))
            elevation = dp(12).toFloat()
            isClickable = true
            isFocusable = true
            contentDescription = getString(R.string.add_panel_item)
            addView(PopupIconView(this@FloatBallService, PopupIcon.ADD).apply {
                setIconColor(Color.WHITE)
            }, FrameLayout.LayoutParams(dp(20), dp(20), Gravity.CENTER))
            setOnClickListener {
                popupAddButton = null
                root.removeView(this)
                showPopupAddOptions(position)
            }
        }
        popupAddButton = button
        root.addView(button, FrameLayout.LayoutParams(buttonSize, buttonSize).apply {
            leftMargin = (cellLocation[0] - rootLocation[0] + touchX.toInt() - buttonSize / 2)
                .coerceIn(0, (root.width - buttonSize).coerceAtLeast(0))
            topMargin = (cellLocation[1] - rootLocation[1] + touchY.toInt() - buttonSize / 2)
                .coerceIn(0, (root.height - buttonSize).coerceAtLeast(0))
        })
    }

    private fun showPopupAddOptions(position: Int) {
        val items = listOf(
            GlassDialogs.Item(
                PanelItemType.WIDGET,
                getString(R.string.choose_widget),
                "Tiện ích đặt trên lưới bảng",
                glyph = "layout-grid"
            ),
            GlassDialogs.Item(
                PanelItemType.ACTION,
                getString(R.string.choose_phone_shortcut),
                "Xoay màn hình, chuông, trợ lý, điều hướng…",
                glyph = "zap"
            ),
            GlassDialogs.Item(
                PanelItemType.APP,
                getString(R.string.choose_app),
                "Biểu tượng ứng dụng trong bảng",
                glyph = "app-window"
            ),
            GlassDialogs.Item(
                PanelItemType.SHORTCUT,
                getString(R.string.choose_shortcut),
                "Lối tắt mở nhanh hành động hoặc ứng dụng",
                glyph = "arrow-up-right"
            )
        )
        GlassDialogs.showOverlay(
            this,
            getString(R.string.add_panel_item),
            items,
            "Chọn loại mục để thêm vào bảng",
            overlayWindowType()
        ) { item -> openWidgetPicker(item.id, position) }
    }


    private fun createPanelShortcut(
        item: PanelItem,
        touchObserver: ((View, MotionEvent) -> Boolean)? = null,
        tileWidthDp: Int = selectedCellWidth() - 6,
        tileHeightDp: Int = selectedRowHeight() - 6
    ): View {
        // Shortcut artwork already ships its own card/background, so it gets
        // to fill the cell like a launcher shortcut; app icons keep their
        // breathing room.
        val pad = if (item.type == PanelItemType.SHORTCUT) 2 else 6
        val cell = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setPadding(dp(pad), dp(pad), dp(pad), dp(pad))
        }
        // The icon grows with the slot: a 2x3 slot gets a 2x2 icon, a 1x1 slot a 1x1 icon.
        val iconDp = (minOf(tileWidthDp, tileHeightDp) - pad * 2).coerceIn(18, 320)
        val iconSize = dp(iconDp)
        if (item.type == PanelItemType.ACTION) {
            cell.addView(ActionGlyphView(this, item.value, GlassUi.ACCENT), LinearLayout.LayoutParams(iconSize, iconSize))
        } else {
            cell.addView(ImageView(this).apply {
                layoutParams = LinearLayout.LayoutParams(iconSize, iconSize)
                scaleType = ImageView.ScaleType.FIT_CENTER
                try {
                    val icon = when (item.type) {
                        PanelItemType.APP -> ComponentName.unflattenFromString(item.value)
                            ?.let { packageManager.getActivityIcon(it) }
                        PanelItemType.SHORTCUT -> LauncherShortcut.shortcutIcon(
                            this@FloatBallService,
                            item.value
                        )
                        else -> null
                    }
                    val fallback = icon ?: packageManager.getDefaultActivityIcon()
                    setImageDrawable(IconPacks.resolve(this@FloatBallService, item.type, item.value, fallback, iconSize) ?: fallback)
                } catch (error: Exception) {
                    Log.w(TAG, "Unable to load panel item icon", error)
                    setImageResource(android.R.drawable.sym_def_app_icon)
                }
            })
        }
        cell.setOnClickListener {
            launchPanelItem(item)
            scheduleCloseAfterTap()
        }
        // Long press only matters to panels that ask for it: "…, long-press
        // freeform/fullscreen" launch policies.
        if (item.type == PanelItemType.APP && FloatingApps.longPressLaunchEnabled(this)) {
            cell.setOnLongClickListener {
                launchPanelItem(item, longPress = true)
                scheduleCloseAfterTap()
                true
            }
        }
        cell.setOnTouchListener { view, event ->
            if (touchObserver?.invoke(view, event) == true) return@setOnTouchListener true
            panelSwipeListener.onTouch(view, event)
            false
        }
        return cell
    }



    private fun launchPanelItem(item: PanelItem, longPress: Boolean = false) {
        try {
            if (item.type == PanelItemType.ACTION) {
                ActionDispatcher.dispatch(this, item.value)
                return
            }
            if (item.type == PanelItemType.APP) {
                val component = ComponentName.unflattenFromString(item.value)
                    ?: throw IllegalArgumentException("Invalid app component")
                FloatingApps.open(this, component, longPress, launchTriggerPoint())
                return
            }
            if (item.type == PanelItemType.SHORTCUT &&
                LauncherShortcut.isLauncherShortcut(item.value)
            ) {
                if (!LauncherShortcut.launch(this, item.value)) {
                    // Assistant/launcher role was revoked: open the owning app.
                    val packageName = LauncherShortcut.decode(item.value)?.first
                    val fallback = packageName?.let { packageManager.getLaunchIntentForPackage(it) }
                        ?: throw IllegalArgumentException("Shortcut host unavailable")
                    startActivity(fallback.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                    Toast.makeText(
                        this,
                        R.string.shortcut_launch_fallback_hint,
                        Toast.LENGTH_LONG
                    ).show()
                }
                return
            }
            val intent = when (item.type) {
                PanelItemType.SHORTCUT -> Intent.parseUri(item.value, 0).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                else -> return
            }
            startActivity(intent)
        } catch (error: Exception) {
            Log.e(TAG, "Unable to launch panel item", error)
            Toast.makeText(
                this,
                if (item.type == PanelItemType.SHORTCUT) {
                    R.string.shortcut_launch_fallback_hint
                } else {
                    R.string.panel_item_launch_failed
                },
                Toast.LENGTH_LONG
            ).show()
        }
    }



    /** Centre of the floating ball: the anchor for "follow trigger position". */
    private fun launchTriggerPoint(): PointF? {
        val params = floatBallParams ?: return null
        val size = dp(AppPrefs.floatBallSize(this))
        return PointF(params.x + size / 2f, params.y + size / 2f)
    }



    private fun scheduleCloseAfterTap() {
        if (AppPrefs.closePanelAfterTap(this)) {
            handler.postDelayed({ removePopup() }, 180)
        }
    }

    /**
     * Expansion shortcuts close the panel by default. Circle search, quick
     * recording, the ball toggles and the shortcuts that open another floating
     * panel always close first; the rest can keep the panel open when the
     * switch is off.
     */
    private fun launchExpansionShortcut(shortcut: PanelItem) {
        val closesBeforeLaunch = shortcut.type == PanelItemType.ACTION &&
            (shortcut.value == ActionDispatcher.CIRCLE_SEARCH ||
                shortcut.value == ActionDispatcher.BACKGROUND_RECORDING ||
                shortcut.value == ActionDispatcher.TOGGLE_FLOAT_BALL ||
                shortcut.value == ActionDispatcher.WIDGET_POPUP ||
                shortcut.value == ActionDispatcher.EXPANSION_PANEL ||
                shortcut.value == ActionDispatcher.BRIGHTNESS_SLIDER ||
                shortcut.value.startsWith(ActionDispatcher.HIDE_FLOAT_BALL) ||
                shortcut.value.startsWith(ActionDispatcher.ROTATION_360))
        if (closesBeforeLaunch) {
            removePopup()
            handler.postDelayed({ launchPanelItem(shortcut) }, 120)
            return
        }
        if (AppPrefs.expansionAutoCloseShortcut(this)) {
            launchPanelItem(shortcut)
            handler.postDelayed({ removePopup() }, 180)
        } else {
            launchPanelItem(shortcut)
        }
    }



    private val panelSwipeListener = View.OnTouchListener { _, event ->
        when (event.actionMasked) {
            MotionEvent.ACTION_OUTSIDE -> {
                removePopup()
                return@OnTouchListener true
            }
            MotionEvent.ACTION_DOWN -> {
                downRawX = event.rawX
                downRawY = event.rawY
            }
            MotionEvent.ACTION_UP -> {
                val dx = event.rawX - downRawX
                val dy = event.rawY - downRawY
                if (kotlin.math.abs(dx) > dp(60) && kotlin.math.abs(dx) > kotlin.math.abs(dy)) {
                    changePanel(if (dx < 0) 1 else -1)
                }
            }
        }
        false
    }



    private fun changePanel(direction: Int) {
        val landscape = usesLandscapeLayout()
        val pages = AppPrefs.panelPages(this, landscape)
        if (pages.size < 2) return
        val current = pages.indexOfFirst { it.id == AppPrefs.currentPanelId(this, landscape) }.coerceAtLeast(0)
        val next = (current + direction + pages.size) % pages.size
        AppPrefs.setCurrentPanel(this, landscape, pages[next].id)
        populateWidgetList()
        applyPanelSurface(pages[next])
        animatePanelChange(direction)
    }

    /**
     * Each panel owns its background (and may have its own geometry), so a
     * swipe repaints the window and resizes the viewport to the new page.
     */
    private fun applyPanelSurface(page: WidgetPanelPage) {
        val window = popupDialog?.window ?: return
        window.setBackgroundDrawable(popupPanelBackground(page))
        window.decorView.setPadding(0, 0, 0, 0)
        val width = minOf(
            dp(PanelViewportMetrics.panelWidthDp(page)),
            (resources.displayMetrics.widthPixels - dp(32)).coerceAtLeast(dp(1))
        )
        val height = minOf(
            dp(PanelViewportMetrics.panelHeightDp(page)),
            (resources.displayMetrics.heightPixels - dp(64)).coerceAtLeast(dp(1))
        )
        window.setLayout(width, height)
        applyPopupBlur(window, OverlaySurface.WIDGETS)
        val columns = page.columns.coerceIn(2, 20)
        val viewportWidthDp = PanelViewportMetrics.widthDp(page.areaColumns, page.cellWidthDp)
        val viewportHeightDp = PanelViewportMetrics.heightDp(page.areaRows, page.rowHeightDp)
        val surfaceWidth = dp(maxOf(
            viewportWidthDp,
            PanelViewportMetrics.widthDp(columns, page.cellWidthDp)
        ))
        popupViewport?.layoutParams = (popupViewport?.layoutParams as? FrameLayout.LayoutParams)?.apply {
            this.width = surfaceWidth
            this.height = dp(viewportHeightDp)
        }
        popupScroller?.layoutParams = (popupScroller?.layoutParams as? FrameLayout.LayoutParams)?.apply {
            val inset = dp(page.areaPaddingDp.coerceIn(0, 100))
            setMargins(inset, inset, inset, inset)
        }
        popupScroller?.post {
            val scroller = popupScroller ?: return@post
            val viewport = popupViewport ?: return@post
            scroller.scrollTo(((viewport.width - scroller.width) / 2).coerceAtLeast(0), 0)
        }
    }

    private fun animatePanelChange(direction: Int) {
        val target = popupList ?: return
        when (AppPrefs.tabTransition(this)) {
            "none" -> return
            "fade" -> {
                target.alpha = 0f
                target.animate().alpha(1f).setDuration(180L).start()
            }
            "slide" -> {
                target.translationX = dp(26) * direction.toFloat()
                target.alpha = 0.35f
                target.animate().translationX(0f).alpha(1f).setDuration(220L).start()
            }
            "flip" -> {
                target.cameraDistance = dp(8000).toFloat()
                target.rotationY = 65f * direction
                target.alpha = 0.4f
                target.animate().rotationY(0f).alpha(1f).setDuration(240L).start()
            }
        }
    }



    private fun popupIconButton(icon: PopupIcon, description: Int, action: () -> Unit) =
        FrameLayout(this).apply {
            background = roundedControlBackground()
            isClickable = true
            isFocusable = true
            contentDescription = getString(description)
            addView(PopupIconView(this@FloatBallService, icon).apply {
                setIconColor(Color.rgb(225, 232, 241))
            }, FrameLayout.LayoutParams(dp(20), dp(20), Gravity.CENTER))
            setOnClickListener { action() }
        }



    private fun popupActionButton(label: String, action: () -> Unit) =
        LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            setPadding(dp(14), 0, dp(16), 0)
            background = roundedBackground(Color.rgb(49, 87, 128), dp(14))
            isClickable = true
            isFocusable = true
            addView(
                PopupIconView(this@FloatBallService, PopupIcon.ADD).apply {
                    setIconColor(Color.WHITE)
                },
                LinearLayout.LayoutParams(dp(16), dp(16)).apply {
                    marginEnd = dp(8)
                }
            )
            addView(TextView(this@FloatBallService).apply {
                text = label
                textSize = 13f
                setTextColor(Color.WHITE)
                setTypeface(typeface, android.graphics.Typeface.BOLD)
            })
            setOnClickListener { action() }
        }



    private fun roundedControlBackground() = GradientDrawable().apply {
        setColor(Color.rgb(35, 39, 48))
        cornerRadius = dp(18).toFloat()
        setStroke(dp(1), Color.argb(100, 91, 174, 255))
    }



    private fun frostedPanelBackground(
        radius: Int,
        color: Int = Color.rgb(19, 24, 33),
        opacity: Int = 66
    ) = GradientDrawable().apply {
        val alpha = opacity.coerceIn(0, 100) * 255 / 100
        setColor((color and 0x00FFFFFF) or (alpha shl 24))
        cornerRadius = dp(radius).toFloat()
        if (alpha > 0) setStroke(1, Color.argb((alpha * 0.42f).toInt(), 225, 235, 248))
    }



    private fun selectedCellWidth(): Int =
        AppPrefs.panelPages(this, usesLandscapeLayout())
            .firstOrNull { it.id == AppPrefs.currentPanelId(this, usesLandscapeLayout()) }
            ?.cellWidthDp ?: 64

    private fun selectedRowHeight(): Int =
        AppPrefs.panelPages(this, usesLandscapeLayout())
            .firstOrNull { it.id == AppPrefs.currentPanelId(this, usesLandscapeLayout()) }
            ?.rowHeightDp ?: 64


    private fun showOverlayPanel(
        view: View,
        width: Int,
        height: Int,
        dragHandle: View? = null,
        windowBackground: Drawable? = null,
        surface: OverlaySurface = OverlaySurface.NONE,
        cornerDp: Int = 24
    ) {
        val panelWidth = minOf(width, (resources.displayMetrics.widthPixels - dp(32)).coerceAtLeast(dp(1)))
        val panelHeight = minOf(height, (resources.displayMetrics.heightPixels - dp(64)).coerceAtLeast(dp(1)))
        // One UI and similar ROMs drop the developer blur toggle on their own;
        // Shizuku re-arms it right before the panel so the native blur works.
        if (AppPrefs.popupBlurMode(this) == AppPrefs.BLUR_MODE_SHIZUKU) {
            FloatingApps.shizukuShell("wm disable-blur 0")
        }
        // GlassOverlayDialog is translucent: DecorView only enables background
        // blur when Window.isTranslucent(), so a normal dialog theme silently
        // clamps the panel-scope blur radius to 0.
        val dialog = Dialog(this, R.style.GlassOverlayDialog)
        val freeformContainer = FrameLayout(this)
        freeformContainer.addView(view, FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT,
            FrameLayout.LayoutParams.MATCH_PARENT
        ))
        // Fade the panel in so RemoteViews/widget inflation does not read as jank.
        val animateIn = Build.VERSION.SDK_INT < Build.VERSION_CODES.O ||
            android.animation.ValueAnimator.areAnimatorsEnabled()
        val scalePanel = surface != OverlaySurface.WIDGETS
        if (animateIn) {
            freeformContainer.alpha = 0f
            if (scalePanel) {
                freeformContainer.scaleX = 0.95f
                freeformContainer.scaleY = 0.95f
            }
        }
        // The Trợ năng backdrop is a screenshot taken after show(); the panel
        // has to stay invisible until that still is in place, otherwise the
        // panel is captured inside its own backdrop and shows up as a ghost.
        var contentRevealed = false
        val revealContent = { animated: Boolean ->
            if (!contentRevealed) {
                contentRevealed = true
                if (animated && animateIn) {
                    val animation = freeformContainer.animate()
                        .alpha(1f)
                        .setDuration(200L)
                        .setInterpolator(android.view.animation.DecelerateInterpolator())
                    if (scalePanel) animation.scaleX(1f).scaleY(1f)
                    animation.start()
                } else {
                    freeformContainer.alpha = 1f
                    if (scalePanel) {
                        freeformContainer.scaleX = 1f
                        freeformContainer.scaleY = 1f
                    }
                }
            }
        }
        dialog.setContentView(freeformContainer)
        dialog.setCanceledOnTouchOutside(true)
        val window = dialog.window
        try {
            if (window == null) {
                Toast.makeText(this, R.string.overlay_permission_required, Toast.LENGTH_LONG).show()
                return
            }
            window.setType(overlayWindowType())
            window.setFormat(PixelFormat.TRANSLUCENT)
            window.setBackgroundDrawable(windowBackground ?: GradientDrawable().apply {
                setColor(Color.TRANSPARENT)
            })
            // DecorView.drawableChanged() turns the window background's padding
            // into decor padding, which pushed the panel content down and made
            // the live top rim thicker than the in-settings preview.
            window.decorView.setPadding(0, 0, 0, 0)
            window.addFlags(
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                    WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                    WindowManager.LayoutParams.FLAG_WATCH_OUTSIDE_TOUCH or
                    WindowManager.LayoutParams.FLAG_DIM_BEHIND
            )
            window.attributes = window.attributes.apply { dimAmount = 0.18f }
            window.setLayout(panelWidth, panelHeight)
            window.attributes = window.attributes.apply { gravity = Gravity.CENTER }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                window.attributes = window.attributes.apply {
                    layoutInDisplayCutoutMode =
                        WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
                }
            }
            // The dialog decor may inherit status-bar/nav-bar insets as padding;
            // consume them in every API level so the content starts flush with
            // the panel edge (Android 12+ otherwise still dispatches them).
            window.decorView.setOnApplyWindowInsetsListener { _, insets ->
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    android.view.WindowInsets.CONSUMED
                } else {
                    @Suppress("DEPRECATION")
                    insets.consumeSystemWindowInsets()
                }
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                window.setDecorFitsSystemWindows(false)
            } else {
                @Suppress("DEPRECATION")
                window.decorView.systemUiVisibility =
                    window.decorView.systemUiVisibility or
                        View.SYSTEM_UI_FLAG_LAYOUT_STABLE or
                        View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN or
                        View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
            }
            // "Dùng Trợ năng" paints a real blurred backdrop. Panel scope keeps
            // it inside the window background; screen scope needs a full-screen
            // layer under the panel because there is no FLAG_BLUR_BEHIND pass.
            val fallbackRadius = requestedPopupBlurRadius(surface)
            val screenshotBackdrop = fallbackRadius > 0 && blurScreenshotFallbackNeeded()
            // While the still is being taken the window must not dim the
            // screen: otherwise the dim is baked into the capture and then
            // applied a second time on top of the backdrop (darker, muddier
            // than the default mode).
            backdropCaptureInFlight = screenshotBackdrop
            applyPopupBlur(window, surface)
            if (screenshotBackdrop) {
                freeformContainer.alpha = 0f
                if (scalePanel) {
                    freeformContainer.scaleX = 0.95f
                    freeformContainer.scaleY = 0.95f
                }
            }
            val settleBackdrop = {
                backdropCaptureInFlight = false
                dialog.window?.let { applyPopupBlur(it, surface) }
                revealContent(true)
            }
            if (screenshotBackdrop &&
                blurScopeOf(surface) == AppPrefs.BLUR_SCOPE_SCREEN
            ) {
                prepareScreenBlurBackdrop(surface, dialog, settleBackdrop)
            } else if (screenshotBackdrop) {
                startBlurredBackdrop(
                    dialog,
                    window,
                    windowBackground,
                    panelWidth,
                    panelHeight,
                    fallbackRadius,
                    cornerDp,
                    settleBackdrop
                )
            }
            if (screenshotBackdrop) {
                // A capture that never lands must not leave an invisible panel.
                handler.postDelayed({ settleBackdrop() }, 700L)
            }
            var panelDownRawX = 0f
            var panelDownRawY = 0f
            var panelStartX = 0
            var panelStartY = 0
            dragHandle?.setOnTouchListener { _, event ->
                when (event.actionMasked) {
                    MotionEvent.ACTION_DOWN -> {
                        panelDownRawX = event.rawX
                        panelDownRawY = event.rawY
                        panelStartX = (resources.displayMetrics.widthPixels - panelWidth).coerceAtLeast(0) / 2
                        panelStartY = (resources.displayMetrics.heightPixels - panelHeight).coerceAtLeast(0) / 2
                        true
                    }
                    MotionEvent.ACTION_MOVE -> {
                        val attributes = window.attributes
                        attributes.gravity = Gravity.TOP or Gravity.START
                        val currentWidth = attributes.width.takeIf { it > 0 } ?: panelWidth
                        val currentHeight = attributes.height.takeIf { it > 0 } ?: panelHeight
                        attributes.x = (panelStartX + (event.rawX - panelDownRawX).toInt())
                            .coerceIn(0, (resources.displayMetrics.widthPixels - currentWidth).coerceAtLeast(0))
                        attributes.y = (panelStartY + (event.rawY - panelDownRawY).toInt())
                            .coerceIn(0, (resources.displayMetrics.heightPixels - currentHeight).coerceAtLeast(0))
                        window.attributes = attributes
                        true
                    }
                    MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> true
                    else -> false
                }
            }
            dialog.setOnDismissListener {
                backdropCaptureInFlight = false
                if (screenBlurBackdropPanel === dialog) {
                    screenBlurBackdrop?.detach()
                    screenBlurBackdrop = null
                    screenBlurBackdropPanel = null
                }
                if (popupDialog === dialog) {
                    crossWindowBlurListener?.let { listener ->
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                            windowManager.removeCrossWindowBlurEnabledListener(listener)
                        }
                    }
                    crossWindowBlurListener = null
                    popupDialog = null
                    popup = null
                    popupList = null
                    popupAddButton = null
                    popupScroller = null
                    popupViewport = null
                    popupEditMode = false
                    overlaySurface = OverlaySurface.NONE
                    stopWidgetUpdates()
                    keepFloatBallAvailable()
                }
            }
            dialog.show()
            dialog.window?.let { shown ->
                shown.setLayout(panelWidth, panelHeight)
                shown.decorView.setPadding(0, 0, 0, 0)
                // Radius/layout only stick reliably once the window is attached.
                applyPopupBlur(shown, surface)
                // Some OEM compositors (One UI in particular) only start the
                // blur pass after the surface has drawn one frame, so the
                // radius is re-applied once the decor is laid out.
                shown.decorView.post {
                    if (dialog.isShowing && popupDialog === dialog) {
                        applyPopupBlur(shown, surface)
                    }
                }
                if (AppPrefs.popupBlurMode(this) == AppPrefs.BLUR_MODE_SHIZUKU) {
                    // The shell flip can land just after the first layout.
                    handler.postDelayed({
                        if (dialog.isShowing && popupDialog === dialog) {
                            applyPopupBlur(shown, surface)
                        }
                    }, 300L)
                }
            }
            if (!screenshotBackdrop) revealContent(true)
            popupDialog = dialog
            popup = view
            overlaySurface = surface
            // Default mode keeps the denser glass when the system blur is off
            // and asks once instead of swapping in screenshots on its own.
            if (fallbackRadius > 0 && !WindowBlur.enabled(this) &&
                AppPrefs.popupBlurMode(this) == AppPrefs.BLUR_MODE_AUTO
            ) {
                promptBlurModeFallback()
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                val listener = Consumer<Boolean> { applyPopupBlur(window, surface) }
                windowManager.addCrossWindowBlurEnabledListener(listener)
                crossWindowBlurListener = listener
            }
            bringFloatBallToFront()
        } catch (error: WindowManager.BadTokenException) {
            Log.e(TAG, "Unable to display assistive panel", error)
            backdropCaptureInFlight = false
            screenBlurBackdrop?.detach()
            screenBlurBackdrop = null
            Toast.makeText(this, R.string.overlay_permission_required, Toast.LENGTH_LONG).show()
        } catch (error: SecurityException) {
            Log.e(TAG, "Overlay permission was revoked before the panel appeared", error)
            backdropCaptureInFlight = false
            screenBlurBackdrop?.detach()
            screenBlurBackdrop = null
            AppPrefs.setFloatBallEnabled(this, false)
            stopSelf()
        }
    }



    /**
     * Radius the user asked for on this surface; 0 means blur is off. Widget
     * pages keep their own setting, everything else follows "Hiệu ứng".
     */
    private fun requestedPopupBlurRadius(surface: OverlaySurface): Int {
        val widgetSurface = surface == OverlaySurface.WIDGETS
        val widgetPage = if (widgetSurface) selectedPanelPage() else null
        val widgetBlurEnabled = widgetPage?.blurEnabled ?: AppPrefs.widgetPanelBlurEnabled(this)
        val widgetBlurRadius = widgetPage?.blurRadius ?: AppPrefs.widgetPanelBlurRadius(this)
        return when {
            widgetSurface && widgetBlurEnabled -> widgetBlurRadius.coerceIn(0, 80)
            !widgetSurface && AppPrefs.popupBlurEnabled(this) ->
                AppPrefs.popupBlurRadius(this).coerceIn(0, 80)
            else -> 0
        }
    }

    /**
     * Screenshot backdrop is used only when the user explicitly picked
     * "Dùng Trợ năng". The default mode never swaps backdrops on its own:
     * it asks first ([promptBlurModeFallback]) and stays on the denser glass
     * until the system blur is available again.
     */
    private fun blurScreenshotFallbackNeeded(): Boolean =
        AppPrefs.popupBlurMode(this) == AppPrefs.BLUR_MODE_ACCESSIBILITY &&
            AccessibilityActionService.isEnabled(this)

    /**
     * Default mode only uses the system's cross-window blur. When the system
     * has blur switched off (battery saver, animations off, developer switch
     * off) the panel keeps the denser glass and the user is asked once whether
     * the Trợ năng screenshot mode should be tried instead. Declining turns
     * the blur preference off rather than switching backdrops silently.
     */
    private fun promptBlurModeFallback() {
        if (blurModePrompted) return
        blurModePrompted = true
        val accessibilityOn = AccessibilityActionService.isEnabled(this)
        showOverlayDialog(AlertDialog.Builder(this)
            .setTitle("Chưa có nền mờ")
            .setMessage(
                if (accessibilityOn) {
                    "Hệ thống đang tắt làm mờ cửa sổ nên bảng chưa có nền mờ. Chuyển sang chế độ \"Dùng Trợ năng\" để bảng vẫn mờ bằng ảnh chụp nền tĩnh?"
                } else {
                    "Hệ thống đang tắt làm mờ cửa sổ nên bảng chưa có nền mờ. Chế độ \"Dùng Trợ năng\" cần bật Trợ năng cho Panels — mở cài đặt Trợ năng ngay?"
                }
            )
            .setPositiveButton(if (accessibilityOn) "Dùng Trợ năng" else "Mở Trợ năng") { _, _ ->
                AppPrefs.setPopupBlurMode(this, AppPrefs.BLUR_MODE_ACCESSIBILITY)
                if (accessibilityOn) {
                    refreshPopupAppearance(this)
                } else {
                    removePopup()
                    try {
                        startActivity(
                            Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)
                                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                        )
                    } catch (error: Exception) {
                        Log.w(TAG, "Unable to open accessibility settings", error)
                    }
                }
            }
            .setNegativeButton("Tắt làm mờ") { _, _ ->
                AppPrefs.setPopupBlurEnabled(this, false)
                Toast.makeText(
                    this,
                    "Đã tắt làm mờ. Bật lại trong Hiệu ứng khi cần.",
                    Toast.LENGTH_SHORT
                ).show()
            })
    }

    /**
     * Captures the screen once, before the panel is on top, and paints the
     * blurred crop under the glass. The accessibility API admits one capture
     * per 333 ms, and refreshing on that cadence made the backdrop visibly
     * flicker (blur/clear/blur again) instead of looking calm like XGesture's
     * Haze blur. A single stable snapshot avoids the blinking entirely; it is
     * refreshed the next time the panel opens.
     */
    private fun startBlurredBackdrop(
        dialog: Dialog,
        window: android.view.Window,
        background: Drawable?,
        width: Int,
        height: Int,
        radius: Int,
        cornerDp: Int,
        onSettled: () -> Unit
    ) {
        installBlurredBackdrop(
            dialog,
            window,
            background,
            width,
            height,
            radius,
            cornerDp,
            onSettled
        )
    }

    /** Blur scope for a surface: widget pages keep their own, panels share one. */
    private fun blurScopeOf(surface: OverlaySurface): String =
        if (surface == OverlaySurface.WIDGETS) {
            selectedPanelPage()?.blurScope ?: AppPrefs.widgetPanelBlurScope(this)
        } else {
            AppPrefs.popupBlurScope(this)
        }

    /**
     * Screen scope in the Trợ năng mode: one blurred still of the whole display
     * under the panel, so the blur reaches past the panel rectangle like the
     * system FLAG_BLUR_BEHIND pass does in the other modes. The capture starts
     * before the panel is shown, so the panel never ends up in its own
     * backdrop, and the image is frozen afterwards (no flicker).
     */
    private fun prepareScreenBlurBackdrop(
        surface: OverlaySurface,
        owner: Dialog?,
        onSettled: () -> Unit
    ) {
        screenBlurBackdrop?.detach()
        screenBlurBackdrop = null
        screenBlurBackdropPanel = null
        if (!blurScreenshotFallbackNeeded()) { onSettled(); return }
        val radius = requestedPopupBlurRadius(surface)
        if (radius <= 0) { onSettled(); return }
        if (blurScopeOf(surface) != AppPrefs.BLUR_SCOPE_SCREEN) { onSettled(); return }
        val backdrop = ScreenBlurBackdrop(this)
        val attached = backdrop.attach()
        if (!attached) { onSettled(); return }
        screenBlurBackdrop = backdrop
        screenBlurBackdropPanel = owner
        AccessibilityActionService.captureScreen { shot ->
            val blurred = shot?.let { frame ->
                runCatching { blurredScreen(frame, radius) }.getOrNull()
            }
            handler.post {
                if (blurred != null && screenBlurBackdrop === backdrop) {
                    backdrop.setFrame(blurred)
                }
                onSettled()
            }
        }
    }

    /**
     * Downscale the display, then two box passes; the view upscales smoothly.
     * One pass at 1/6 read as barely blurred next to the system blur at the
     * same radius, so the still is now smoothed twice at 1/9 to match the
     * frosted look of the default mode.
     */
    private fun blurredScreen(source: Bitmap, radiusDp: Int): Bitmap {
        val smallWidth = (source.width / 9).coerceIn(16, 480)
        val smallHeight = (source.height / 9).coerceIn(16, 1024)
        val small = Bitmap.createScaledBitmap(source, smallWidth, smallHeight, true)
        val pixels = IntArray(smallWidth * smallHeight)
        small.getPixels(pixels, 0, smallWidth, 0, 0, smallWidth, smallHeight)
        val blurRadius = (radiusDp / 3).coerceIn(1, 18)
        boxBlur(pixels, smallWidth, smallHeight, blurRadius)
        boxBlur(pixels, smallWidth, smallHeight, blurRadius)
        small.setPixels(pixels, 0, smallWidth, 0, 0, smallWidth, smallHeight)
        return small
    }


    /**
     * Paints one blurred crop of the area behind the panel: a single
     * accessibility screenshot taken while the panel is not yet on screen,
     * box-blurred and layered under the same glass. Repeating that capture a
     * few times per second made the backdrop blink (the API admits one frame
     * per 333 ms), so the backdrop is intentionally a stable snapshot; it
     * refreshes on the next panel open. A miss (service off, protected screen)
     * keeps the glass.
     */
    private fun installBlurredBackdrop(
        dialog: Dialog,
        window: android.view.Window,
        background: Drawable?,
        width: Int,
        height: Int,
        radius: Int,
        cornerDp: Int,
        onSettled: () -> Unit
    ) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) { onSettled(); return }
        if (!AccessibilityActionService.isEnabled(this)) { onSettled(); return }
        val metrics = resources.displayMetrics
        val left = ((metrics.widthPixels - width) / 2).coerceAtLeast(0)
        val top = ((metrics.heightPixels - height) / 2).coerceAtLeast(0)
        AccessibilityActionService.captureScreen { shot ->
            val backdrop = shot?.let { frame ->
                runCatching {
                    val originX = left.coerceIn(0, (frame.width - 1).coerceAtLeast(0))
                    val originY = top.coerceIn(0, (frame.height - 1).coerceAtLeast(0))
                    val cropWidth = minOf(width, frame.width - originX).coerceAtLeast(1)
                    val cropHeight = minOf(height, frame.height - originY).coerceAtLeast(1)
                    val crop = Bitmap.createBitmap(frame, originX, originY, cropWidth, cropHeight)
                    BitmapDrawable(resources, blurredBackdrop(crop, radius, cornerDp))
                }.getOrNull()
            }
            handler.post {
                if (backdrop != null && dialog.isShowing && popupDialog === dialog) {
                    val layers = if (background != null) arrayOf<Drawable>(backdrop, background)
                    else arrayOf<Drawable>(backdrop)
                    val backdropLayers = LayerDrawable(layers)
                    window.setBackgroundDrawable(backdropLayers)
                    // A new background re-applies its padding to the decor view.
                    window.decorView.setPadding(0, 0, 0, 0)
                    // One soft appearance; after that the snapshot stays put.
                    val fadeIn = android.animation.ValueAnimator.ofInt(0, 255)
                    fadeIn.duration = 180L
                    fadeIn.addUpdateListener { backdropLayers.alpha = it.animatedValue as Int }
                    fadeIn.start()
                }
                onSettled()
            }
        }
    }

    /** Downscale, two box-blur passes, then draw back with the panel's corner. */
    private fun blurredBackdrop(source: Bitmap, radiusDp: Int, cornerDp: Int): Bitmap {
        val smallWidth = (source.width / 6).coerceIn(8, 512)
        val smallHeight = (source.height / 6).coerceIn(8, 512)
        val small = Bitmap.createScaledBitmap(source, smallWidth, smallHeight, true)
        val pixels = IntArray(smallWidth * smallHeight)
        small.getPixels(pixels, 0, smallWidth, 0, 0, smallWidth, smallHeight)
        // The image is downscaled 6x, so a small box radius already blurs like
        // the system slider; scale it so the intensity setting still matters.
        boxBlur(pixels, smallWidth, smallHeight, (radiusDp / 3).coerceIn(1, 24))
        small.setPixels(pixels, 0, smallWidth, 0, 0, smallWidth, smallHeight)
        val result = Bitmap.createBitmap(source.width, source.height, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(result)
        val rect = RectF(0f, 0f, result.width.toFloat(), result.height.toFloat())
        canvas.clipPath(Path().apply {
            addRoundRect(rect, dp(cornerDp).toFloat(), dp(cornerDp).toFloat(), Path.Direction.CW)
        })
        canvas.drawBitmap(small, null, rect, Paint(Paint.FILTER_BITMAP_FLAG))
        // Slight scrim so the glass tint keeps text readable on bright pages.
        canvas.drawColor(Color.argb(46, 0, 0, 0))
        return result
    }

    private fun boxBlur(pixels: IntArray, width: Int, height: Int, radius: Int) {
        if (radius < 1 || width < 2 || height < 2) return
        val horizontal = IntArray(pixels.size)
        for (y in 0 until height) {
            val row = y * width
            for (x in 0 until width) {
                var a = 0
                var r = 0
                var g = 0
                var b = 0
                var count = 0
                for (offset in -radius..radius) {
                    val sample = pixels[row + (x + offset).coerceIn(0, width - 1)]
                    a += sample ushr 24 and 0xFF
                    r += sample shr 16 and 0xFF
                    g += sample shr 8 and 0xFF
                    b += sample and 0xFF
                    count++
                }
                horizontal[row + x] = ((a / count) shl 24) or ((r / count) shl 16) or
                    ((g / count) shl 8) or (b / count)
            }
        }
        for (y in 0 until height) {
            for (x in 0 until width) {
                var a = 0
                var r = 0
                var g = 0
                var b = 0
                var count = 0
                for (offset in -radius..radius) {
                    val sample = horizontal[(y + offset).coerceIn(0, height - 1) * width + x]
                    a += sample ushr 24 and 0xFF
                    r += sample shr 16 and 0xFF
                    g += sample shr 8 and 0xFF
                    b += sample and 0xFF
                    count++
                }
                pixels[y * width + x] = ((a / count) shl 24) or ((r / count) shl 16) or
                    ((g / count) shl 8) or (b / count)
            }
        }
    }

    private fun applyPopupBlur(window: android.view.Window, surface: OverlaySurface = overlaySurface) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) {
            // Window blur does not exist before Android 12: leave the window's
            // flags untouched and keep the denser glass below.
            return
        }
        val requestedRadius = requestedPopupBlurRadius(surface)
        // isCrossWindowBlurEnabled is false on ROMs without the OEM blur
        // pipeline (several Tecno/HiOS and Galaxy A/F builds) and whenever the
        // system switches blurs off at runtime (battery saver, animations
        // disabled, developer override). The user's choice is preserved: the
        // panel simply uses the denser glass until the system allows blur
        // again, which the cross-window blur listener below picks up live.
        // "Dùng Trợ năng" makes the screenshots the backdrop, so the native
        // radius stays at zero there: composited blur would sit under an
        // opaque-in-the-middle glass and the captured frames would be lost.
        val nativeBlur = AppPrefs.popupBlurMode(this) != AppPrefs.BLUR_MODE_ACCESSIBILITY
        val blurAvailable = nativeBlur && windowManager.isCrossWindowBlurEnabled
        val blurEnabled = requestedRadius > 0 && blurAvailable
        // Panel-scope blur still needs FLAG_BLUR_BEHIND; the flag alone opts the
        // window into the blur pipeline, the radii decide what actually blurs.
        val panelOnly = blurScopeOf(surface) == AppPrefs.BLUR_SCOPE_PANEL
        // Panel scope is the exact mechanism Gboard Patches uses on Android
        // 12+: a translucent window background plus setBackgroundBlurRadius.
        // Gboard clears FLAG_BLUR_BEHIND and relies on the background radius
        // alone, so do the same here; the flag is only needed for blur behind
        // (screen scope) and some OEM compositors mishandle it next to a zero
        // behind radius.
        if (blurEnabled && !panelOnly) {
            window.addFlags(WindowManager.LayoutParams.FLAG_BLUR_BEHIND)
        } else {
            window.clearFlags(WindowManager.LayoutParams.FLAG_BLUR_BEHIND)
        }
        window.setBackgroundBlurRadius(
            if (blurEnabled && panelOnly) requestedRadius else 0
        )
        val attributes = window.attributes
        attributes.setBlurBehindRadius(
            if (blurEnabled && !panelOnly) requestedRadius else 0
        )
        attributes.dimAmount = when {
            backdropCaptureInFlight -> 0f
            blurEnabled -> 0.14f
            else -> 0.18f
        }
        window.attributes = attributes
        // Cross-window blur is composited below the window surface, so the
        // window background (our glass) has to stay translucent for the blur to
        // be visible in both scopes; AOSP's window-blur guide lowers this alpha
        // when blur is on and restores it when blur is off. DecorView
        // getBackground() returns the original drawable, not the blur layer.
        window.decorView.background?.let { glass ->
            glass.alpha = if (blurEnabled) 168 else 255
        }
    }

    /**
     * Window blur is OEM-gated and can be switched off by the system at any
     * time. The panel adapts by raising the window background alpha and the
     * dim amount (AOSP's window-blur guidance) instead of overwriting the
     * user's preferences, so blur returns automatically once the device or
     * the system state allows it again.
     */
    private fun removePopup(stopIfEmpty: Boolean = true) {
        popupTemporarilyHidden = false
        popupEditMode = false
        val dialog = popupDialog
        popupDialog = null
        popup?.let { view ->
            if (dialog != null) {
                if (dialog.isShowing) dialog.dismiss()
                return@let
            }
            try {
                windowManager.removeView(view)
            } catch (error: IllegalArgumentException) {
                Log.w(TAG, "Widget popup was already removed", error)
            }
        }
        popup = null
        popupList = null
        overlaySurface = OverlaySurface.NONE
        stopWidgetUpdates()
        if (stopIfEmpty && floatBall == null) keepFloatBallAvailable()
    }



    private fun keepFloatBallAvailable() {
        // While the scan is about to start, nothing may reappear on screen.
        if (screenSearchActive) return
        if (AppPrefs.floatBallEnabled(this) && Settings.canDrawOverlays(this)) {
            showFloatBall()
        } else if (!BackgroundRecordingService.isActive) {
            stopSelf()
        }
    }



    private fun bringFloatBallToFront() {
        if (!AppPrefs.floatBallEnabled(this) || floatBall == null) return
        if (floatBallSuppressed()) return
        removeFloatBall()
        showFloatBall()
    }



    private fun removeFloatBall() {
        handler.removeCallbacks(idleDimRunnable)
        floatBall?.let { view ->
            try {
                windowManager.removeView(view)
            } catch (error: IllegalArgumentException) {
                Log.w(TAG, "Floating shortcut was already removed", error)
            }
        }
        floatBall = null
        floatBallParams = null
    }



    private fun scheduleIdleDim() {
        handler.removeCallbacks(idleDimRunnable)
        val view = floatBall ?: return
        view.animate().cancel()
        view.alpha = AppPrefs.floatBallOpacity(this) / 100f
        view.setAnimationFrozen(false)
        if (AppPrefs.dimWhenIdle(this)) {
            handler.postDelayed(
                idleDimRunnable,
                AppPrefs.idleDelaySeconds(this) * 1000L
            )
        }
    }



    private fun overlayWindowType(): Int =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        } else {
            @Suppress("DEPRECATION")
            WindowManager.LayoutParams.TYPE_PHONE
        }

    private class FloatBallIconView(context: Context) : View(context) {
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
        /**
         * Default ball face. Same artwork as the launcher icon, but full-bleed
         * so the corner slider can clip it into a circle or a squircle.
         */
        private val defaultIconBitmap: Bitmap? by lazy {
            BitmapFactory.decodeResource(resources, R.drawable.panels_assistive_ball)
        }
        private val iconHandler = Handler(Looper.getMainLooper())
        private var sourceMode = AppPrefs.FloatBallIconMode.STATIC
        private var cropScale = 1f
        private var cropOffsetX = 0f
        private var cropOffsetY = 0f
        private var cropCorner = 70
        private var sourceUris: List<String> = emptyList()
        private var currentIndex = 0
        private var bitmap: Bitmap? = null
        private var animatedDrawable: AnimatedImageDrawable? = null
        private var fallbackMovie: Movie? = null
        private var animationStart = SystemClock.uptimeMillis()
        private var playing = false
        private var screenOn = true
        private var cornerPercent = 100
        private var lastInteraction = SystemClock.uptimeMillis()

        private val animationTick = object : Runnable {
            override fun run() {
                if (!playing || !screenOn || sourceMode != AppPrefs.FloatBallIconMode.GIF) return
                invalidate()
                iconHandler.postDelayed(this, 100L)
            }
        }

        private val idleStopRunnable = Runnable {
            if (playing &&
                AppPrefs.floatBallGifPlayEnabled(context) &&
                AppPrefs.floatBallGifPauseWhenIdle(context) &&
                elapsedSinceInteraction() >= AppPrefs.floatBallGifIdleSeconds(context) * 1000L
            ) {
                stopGifToFirstFrame()
            }
        }

        private val slideshowRunnable = object : Runnable {
            override fun run() {
                if ((!screenOn && AppPrefs.floatBallSlideshowPauseWhenScreenOff(context)) ||
                    sourceMode != AppPrefs.FloatBallIconMode.STATIC ||
                    !AppPrefs.floatBallSlideshowEnabled(context) ||
                    sourceUris.size < 2
                ) return
                currentIndex = (currentIndex + 1) % sourceUris.size
                loadStaticBitmap()
                iconHandler.postDelayed(
                    this,
                    AppPrefs.floatBallSlideshowIntervalSeconds(context) * 1000L
                )
            }
        }

        fun setCornerPercent(percent: Int) {
            cornerPercent = percent.coerceIn(0, 100)
            invalidate()
        }

        fun setIconSources(context: Context) {
            stopAllPlayback()
            sourceMode = AppPrefs.floatBallIconMode(context)
            val crop = AppPrefs.floatBallCrop(context, sourceMode)
            cropScale = crop.scale
            cropOffsetX = crop.x
            cropOffsetY = crop.y
            cropCorner = crop.corner
            setCornerPercent(cropCorner)
            sourceUris = when (sourceMode) {
                AppPrefs.FloatBallIconMode.GIF -> listOfNotNull(AppPrefs.floatBallGifUri(context))
                AppPrefs.FloatBallIconMode.STATIC -> AppPrefs.floatBallStaticUris(context)
            }
            currentIndex = 0
            if (sourceMode == AppPrefs.FloatBallIconMode.GIF) {
                loadGifFirstFrame()
                if (AppPrefs.floatBallGifPlayEnabled(context)) startGifIfAllowed()
            } else {
                loadStaticBitmap()
                if (AppPrefs.floatBallSlideshowEnabled(context) && sourceUris.size >= 2) {
                    startSlideshowIfAllowed()
                }
            }
        }

        fun onUserInteraction() {
            lastInteraction = SystemClock.uptimeMillis()
            if (sourceMode == AppPrefs.FloatBallIconMode.GIF &&
                AppPrefs.floatBallGifPlayEnabled(context)
            ) {
                if (!playing) startGifIfAllowed()
                scheduleGifIdleStop()
            }
        }

        fun onScreenOff() {
            screenOn = false
            // GIF always stops on screen-off. Slideshow can be explicitly allowed
            // to continue by the user, although the battery-friendly default is ON.
            stopAnimationOnly()
            if (AppPrefs.floatBallSlideshowPauseWhenScreenOff(context)) {
                cancelSlideshow()
            } else if (sourceMode == AppPrefs.FloatBallIconMode.STATIC &&
                AppPrefs.floatBallSlideshowEnabled(context) &&
                sourceUris.size >= 2
            ) {
                startSlideshowIfAllowed()
            }
        }

        fun onScreenOn() {
            screenOn = true
            lastInteraction = SystemClock.uptimeMillis()
            if (sourceMode == AppPrefs.FloatBallIconMode.GIF &&
                AppPrefs.floatBallGifPlayEnabled(context)
            ) {
                loadGifFirstFrame()
            } else {
                loadStaticBitmap()
            }
            if (sourceMode == AppPrefs.FloatBallIconMode.STATIC &&
                AppPrefs.floatBallSlideshowEnabled(context) &&
                sourceUris.size >= 2
            ) {
                startSlideshowIfAllowed()
            }
        }

        fun setAnimationFrozen(frozen: Boolean) {
            if (frozen) {
                stopAnimationOnly()
            } else if (screenOn) {
                if (sourceMode == AppPrefs.FloatBallIconMode.GIF &&
                    AppPrefs.floatBallGifPlayEnabled(context)
                ) {
                    startGifIfAllowed()
                } else if (
                    sourceMode == AppPrefs.FloatBallIconMode.STATIC &&
                    AppPrefs.floatBallSlideshowEnabled(context) &&
                    sourceUris.size >= 2
                ) {
                    startSlideshowIfAllowed()
                }
            }
        }

        private fun elapsedSinceInteraction() =
            SystemClock.uptimeMillis() - lastInteraction

        private fun scheduleGifIdleStop() {
            iconHandler.removeCallbacks(idleStopRunnable)
            if (AppPrefs.floatBallGifPauseWhenIdle(context)) {
                iconHandler.postDelayed(
                    idleStopRunnable,
                    AppPrefs.floatBallGifIdleSeconds(context) * 1000L
                )
            }
        }

        private fun startGifIfAllowed() {
            if (!screenOn ||
                sourceMode != AppPrefs.FloatBallIconMode.GIF ||
                !AppPrefs.floatBallGifPlayEnabled(context) ||
                sourceUris.isEmpty()
            ) return

            if (animatedDrawable == null && fallbackMovie == null) loadGifAnimated()
            if (animatedDrawable != null) {
                animatedDrawable?.start()
                playing = true
            } else if (fallbackMovie != null) {
                animationStart = SystemClock.uptimeMillis()
                playing = true
            }
            if (!playing) return
            iconHandler.removeCallbacks(animationTick)
            iconHandler.post(animationTick)
            scheduleGifIdleStop()
            invalidate()
        }

        private fun stopGifToFirstFrame() {
            stopAnimationOnly()
            loadGifFirstFrame()
        }

        private fun stopAnimationOnly() {
            playing = false
            iconHandler.removeCallbacks(animationTick)
            iconHandler.removeCallbacks(idleStopRunnable)
            animatedDrawable?.stop()
            animatedDrawable?.callback = null
            animatedDrawable = null
            fallbackMovie = null
            invalidate()
        }

        private fun stopAllPlayback() {
            stopAnimationOnly()
            cancelSlideshow()
            bitmap?.recycle()
            bitmap = null
        }

        private fun startSlideshowIfAllowed() {
            if ((!screenOn && AppPrefs.floatBallSlideshowPauseWhenScreenOff(context)) ||
                sourceMode != AppPrefs.FloatBallIconMode.STATIC ||
                !AppPrefs.floatBallSlideshowEnabled(context) ||
                sourceUris.size < 2
            ) return
            cancelSlideshow()
            iconHandler.postDelayed(
                slideshowRunnable,
                AppPrefs.floatBallSlideshowIntervalSeconds(context) * 1000L
            )
        }

        private fun cancelSlideshow() {
            iconHandler.removeCallbacks(slideshowRunnable)
        }

        private fun loadStaticBitmap() {
            stopAnimationOnly()
            bitmap?.recycle()
            bitmap = null
            val uri = sourceUris.getOrNull(currentIndex) ?: return
            bitmap = decodeBitmapForView(Uri.parse(uri))
            invalidate()
        }

        private fun loadGifFirstFrame() {
            stopAnimationOnly()
            bitmap?.recycle()
            bitmap = null
            val uri = sourceUris.firstOrNull()?.let(Uri::parse) ?: return
            bitmap = decodeBitmapForView(uri)
            invalidate()
        }

        private fun loadGifAnimated() {
            val uri = sourceUris.firstOrNull()?.let(Uri::parse) ?: return
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                try {
                    val source = ImageDecoder.createSource(context.contentResolver, uri)
                    val drawable = ImageDecoder.decodeDrawable(source) { decoder, info, _ ->
                        val target = maxOf(width, height, dp(48))
                        val size = info.size
                        val scale = minOf(
                            target.toFloat() / size.width.coerceAtLeast(1),
                            target.toFloat() / size.height.coerceAtLeast(1)
                        )
                        decoder.setTargetSize(
                            (size.width * scale).toInt().coerceAtLeast(1),
                            (size.height * scale).toInt().coerceAtLeast(1)
                        )
                    }
                    if (drawable is AnimatedImageDrawable) {
                        drawable.setRepeatCount(AnimatedImageDrawable.REPEAT_INFINITE)
                        drawable.callback = this
                        animatedDrawable = drawable
                        bitmap?.recycle()
                        bitmap = null
                        return
                    }
                } catch (error: Exception) {
                    Log.w("FloatBallIcon", "Animated GIF decode failed; using legacy decoder", error)
                }
            }
            try {
                context.contentResolver.openInputStream(uri)?.use {
                    fallbackMovie = Movie.decodeStream(it)
                }
                bitmap?.recycle()
                bitmap = null
            } catch (error: Exception) {
                Log.e("FloatBallIcon", "Cannot decode GIF", error)
                fallbackMovie = null
            }
        }

        private fun decodeBitmapForView(uri: Uri): Bitmap? {
            return try {
                val target = maxOf(width, height, dp(48))
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                    val source = ImageDecoder.createSource(context.contentResolver, uri)
                    ImageDecoder.decodeBitmap(source) { decoder, info, _ ->
                        val size = info.size
                        val scale = minOf(
                            target.toFloat() / size.width.coerceAtLeast(1),
                            target.toFloat() / size.height.coerceAtLeast(1)
                        )
                        decoder.setTargetSize(
                            (size.width * scale).toInt().coerceAtLeast(1),
                            (size.height * scale).toInt().coerceAtLeast(1)
                        )
                        decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
                        decoder.memorySizePolicy = ImageDecoder.MEMORY_POLICY_LOW_RAM
                    }
                } else {
                    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                    context.contentResolver.openInputStream(uri)?.use {
                        BitmapFactory.decodeStream(it, null, bounds)
                    }
                    val longest = maxOf(bounds.outWidth, bounds.outHeight)
                    var sample = 1
                    while (longest > target * sample * 2 && sample < 32) sample *= 2
                    context.contentResolver.openInputStream(uri)?.use {
                        BitmapFactory.decodeStream(
                            it,
                            null,
                            BitmapFactory.Options().apply {
                                inSampleSize = sample
                                inPreferredConfig = Bitmap.Config.RGB_565
                            }
                        )
                    }
                }
            } catch (error: Exception) {
                Log.e("FloatBallIcon", "Cannot decode icon", error)
                null
            }
        }

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            val saveCount = canvas.save()
            val clipRadius = width * 0.5f * cornerPercent / 100f
            val clipPath = android.graphics.Path().apply {
                addRoundRect(
                    RectF(0f, 0f, width.toFloat(), height.toFloat()),
                    clipRadius,
                    clipRadius,
                    android.graphics.Path.Direction.CW
                )
            }
            canvas.clipPath(clipPath)

            val drawable = animatedDrawable
            if (drawable != null && playing) {
                val iw = drawable.intrinsicWidth.coerceAtLeast(1)
                val ih = drawable.intrinsicHeight.coerceAtLeast(1)
                val scale = maxOf(width.toFloat() / iw, height.toFloat() / ih) * cropScale
                val dw = iw * scale
                val dh = ih * scale
                val cx = width / 2f + cropOffsetX * width / 2f
                val cy = height / 2f + cropOffsetY * height / 2f
                canvas.save()
                canvas.translate(cx - dw / 2f, cy - dh / 2f)
                drawable.setBounds(0, 0, dw.toInt().coerceAtLeast(1), dh.toInt().coerceAtLeast(1))
                drawable.draw(canvas)
                canvas.restore()
                canvas.restoreToCount(saveCount)
                return
            }

            val movie = fallbackMovie
            if (movie != null && playing) {
                val duration = movie.duration().coerceAtLeast(1)
                val position =
                    ((SystemClock.uptimeMillis() - animationStart) % duration).toInt()
                movie.setTime(position)
                val scale = maxOf(
                    width.toFloat() / movie.width().coerceAtLeast(1),
                    height.toFloat() / movie.height().coerceAtLeast(1)
                ) * cropScale
                val drawWidth = movie.width() * scale
                val drawHeight = movie.height() * scale
                val cx = width / 2f + cropOffsetX * width / 2f
                val cy = height / 2f + cropOffsetY * height / 2f
                canvas.save()
                canvas.translate(cx - drawWidth / 2f, cy - drawHeight / 2f)
                canvas.scale(scale, scale)
                movie.draw(canvas, 0f, 0f, paint)
                canvas.restore()
                canvas.restoreToCount(saveCount)
                return
            }

            bitmap?.let { image ->
                val scale = maxOf(
                    width.toFloat() / image.width.coerceAtLeast(1),
                    height.toFloat() / image.height.coerceAtLeast(1)
                ) * cropScale
                val drawWidth = image.width * scale
                val drawHeight = image.height * scale
                val cx = width / 2f + cropOffsetX * width / 2f
                val cy = height / 2f + cropOffsetY * height / 2f
                canvas.drawBitmap(
                    image,
                    null,
                    RectF(
                        cx - drawWidth / 2f, cy - drawHeight / 2f,
                        cx + drawWidth / 2f, cy + drawHeight / 2f
                    ),
                    paint
                )
                canvas.restoreToCount(saveCount)
                return
            }

            // Default face: the app artwork, decoded from a real image so the
            // look can be swapped without touching code. The bitmap is
            // full-bleed, so the corner slider owns the silhouette: 100% is a
            // true circle (fresh install) and lower values round the corners
            // back into a squircle.
            val icon = defaultIconBitmap
            if (icon != null) {
                canvas.drawBitmap(
                    icon,
                    null,
                    RectF(0f, 0f, width.toFloat(), height.toFloat()),
                    paint
                )
                canvas.restoreToCount(saveCount)
                return
            }
            canvas.restoreToCount(saveCount)
        }

        override fun invalidateDrawable(drawable: Drawable) {
            super.invalidateDrawable(drawable)
            invalidate()
        }

        override fun onDetachedFromWindow() {
            stopAllPlayback()
            bitmap?.recycle()
            bitmap = null
            super.onDetachedFromWindow()
        }

        private fun dp(value: Int) =
            (value * resources.displayMetrics.density).toInt()
    }

    companion object {
        const val ACTION_STOP = "com.manh.panelsassistive.action.STOP_FLOAT_BALL"
        const val ACTION_SHOW_POPUP = "com.manh.panelsassistive.action.SHOW_WIDGET_POPUP"
        const val ACTION_HIDE_POPUP = "com.manh.panelsassistive.action.HIDE_WIDGET_POPUP"
        const val ACTION_REFRESH_WIDGETS = "com.manh.panelsassistive.action.REFRESH_WIDGETS"
        const val ACTION_REFRESH_PANEL_LAYOUT =
            "com.manh.panelsassistive.action.REFRESH_PANEL_LAYOUT"
        const val ACTION_UPDATE_FLOAT_BALL = "com.manh.panelsassistive.action.UPDATE_FLOAT_BALL"
        const val ACTION_UPDATE_POPUP_APPEARANCE =
            "com.manh.panelsassistive.action.UPDATE_POPUP_APPEARANCE"
        private const val MEDIA_VOLUME_RELEASE_DELAY_MS = 500L
        /** Small pause so the removed overlay windows are gone before the scan. */
        private const val SCREEN_SEARCH_HIDE_DELAY_MS = 120L
        /** The scan grabs its screenshot right after the trigger; restore afterwards. */
        private const val SCREEN_SEARCH_RESTORE_DELAY_MS = 2200L
        const val ACTION_SHOW_BRIGHTNESS_SLIDER = "com.manh.panelsassistive.action.SHOW_BRIGHTNESS_SLIDER"
        private const val ACTION_RECORDING_STARTED = "com.manh.panelsassistive.action.RECORDING_STARTED"
        private const val ACTION_RECORDING_STOPPED = "com.manh.panelsassistive.action.RECORDING_STOPPED"
        private const val ACTION_TOGGLE_FLASHLIGHT = "com.manh.panelsassistive.action.TOGGLE_FLASHLIGHT"
        const val WIDGET_HOST_ID = 0x5041
        private const val TAG = "FloatBallService"
        private const val NOTIFICATION_ID = 41
        @Volatile
        var running: Boolean = false
            private set

        const val ACTION_SHOW_EXPANSION_PANEL = "com.manh.panelsassistive.action.SHOW_EXPANSION_PANEL"
        const val ACTION_SCREEN_SEARCH = "com.manh.panelsassistive.action.SCREEN_SEARCH"
        const val EXTRA_PANEL_ID = "com.manh.panelsassistive.extra.PANEL_ID"
        const val EXTRA_HIDE_MINUTES = "com.manh.panelsassistive.extra.HIDE_MINUTES"
        private const val ACTION_HIDE_BALL = "com.manh.panelsassistive.action.HIDE_BALL"

        fun start(context: Context, action: String? = null, panelId: String? = null) {
            if (!Settings.canDrawOverlays(context)) {
                context.startActivity(
                    Intent(
                        Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                        Uri.parse("package:${context.packageName}")
                    ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                )
                return
            }
            val intent = Intent(context, FloatBallService::class.java).apply {
                this.action = action
                if (panelId != null) putExtra(EXTRA_PANEL_ID, panelId)
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(intent)
            } else {
                context.startService(intent)
            }
        }

        /** Hides the running ball for [minutes]; it returns when the time is up. */
        fun hideFor(context: Context, minutes: Int) {
            if (!running || minutes <= 0) return
            context.startService(
                Intent(context, FloatBallService::class.java).apply {
                    action = ACTION_HIDE_BALL
                    putExtra(EXTRA_HIDE_MINUTES, minutes)
                }
            )
        }

        private enum class PopupIcon {
            WIDGETS,
            APPS,
            SHORTCUTS,
            ADD,
            CLOSE,
            BRIGHTNESS,
            ALARM,
            NOTIFICATION,
            RING,
            MEDIA,
            RESIZE,
            MOVE,
            CHEVRON_UP
        }

        private class PopupIconView(
            context: Context,
            private val icon: PopupIcon
        ) : LucideGlyphView(context, iconName(icon), Color.WHITE) {
            fun setIcon(expanded: Boolean) {
                setIconName(if (expanded) "chevron-up" else "chevron-down")
            }
            companion object {
                private fun iconName(icon: PopupIcon): String = when (icon) {
                    PopupIcon.WIDGETS -> "panels-top-left"
                    PopupIcon.APPS -> "grid-2x2"
                    PopupIcon.SHORTCUTS -> "corner-up-right"
                    PopupIcon.ADD -> "plus"
                    PopupIcon.CLOSE -> "x"
                    PopupIcon.BRIGHTNESS -> "sun"
                    PopupIcon.ALARM -> "alarm-clock"
                    PopupIcon.NOTIFICATION -> "bell"
                    PopupIcon.RING -> "phone"
                    PopupIcon.MEDIA -> "music-2"
                    PopupIcon.RESIZE -> "expand"
                    PopupIcon.MOVE -> "move"
                    PopupIcon.CHEVRON_UP -> "chevron-up"
                }
            }
        }

        fun stop(context: Context) {
            AppPrefs.setFloatBallEnabled(context, false)
            context.stopService(Intent(context, FloatBallService::class.java))
        }

        fun setRecordingControlsVisible(context: Context, visible: Boolean) {
            if (!running) return
            val intent = Intent(context, FloatBallService::class.java).apply {
                action = if (visible) ACTION_RECORDING_STARTED else ACTION_RECORDING_STOPPED
            }
            context.startService(intent)
        }

        fun toggleFlashlight(context: Context) {
            val intent = Intent(context, FloatBallService::class.java).apply {
                action = ACTION_TOGGLE_FLASHLIGHT
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) context.startForegroundService(intent)
            else context.startService(intent)
        }

        fun refreshPopupAppearance(context: Context) {
            if (!running) return
            context.startService(
                Intent(context, FloatBallService::class.java).apply {
                    action = ACTION_UPDATE_POPUP_APPEARANCE
                }
            )
        }

        fun refreshPanelLayout(context: Context) {
            if (!running) return
            context.startService(
                Intent(context, FloatBallService::class.java).apply {
                    action = ACTION_REFRESH_PANEL_LAYOUT
                }
            )
        }
    }
}
