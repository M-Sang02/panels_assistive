package com.manh.panelsassistive

import android.Manifest
import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.content.res.Configuration
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.wifi.SupplicantState
import android.net.wifi.WifiManager
import android.os.BatteryManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.provider.Settings
import android.telephony.PhoneStateListener
import android.telephony.SignalStrength
import android.telephony.SubscriptionManager
import android.telephony.TelephonyManager
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import androidx.core.content.ContextCompat
import kotlin.math.min

/**
 * O.status-style status bar indicator.
 *
 * A full width, non touchable overlay window sits in the status bar band and
 * draws Wi-Fi, mobile signal (with the network type) and the battery level
 * using the Lucide glyph font. It never receives touches, so pulling down the
 * shade and tapping the real status bar still work normally.
 *
 * Everything is event driven: the sticky battery broadcast, the Wi-Fi
 * broadcasts, a [PhoneStateListener] for signal strength and a default network
 * callback. There is no polling, no wakelock and nothing runs while the screen
 * is off.
 */
class StatusBarService : Service() {

    private val handler = Handler(Looper.getMainLooper())
    private var windowManager: WindowManager? = null
    private var chip: StatusChipView? = null
    private var chipParams: WindowManager.LayoutParams? = null
    private var snapshot = StatusSnapshot()
    private var config = ChipConfig()
    private var screenOn = true

    private var dataTelephony: TelephonyManager? = null
    private var signalListener: PhoneStateListener? = null
    private var connectivity: ConnectivityManager? = null
    private var networkCallback: ConnectivityManager.NetworkCallback? = null
    private var receiverRegistered = false

    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            val event = intent ?: return
            when (event.action) {
                Intent.ACTION_BATTERY_CHANGED -> {
                    readBattery(event)
                    updateChip()
                }

                Intent.ACTION_SCREEN_ON -> {
                    screenOn = true
                    chip?.visibility = View.VISIBLE
                    refreshSnapshot()
                }

                Intent.ACTION_SCREEN_OFF -> {
                    screenOn = false
                    chip?.visibility = View.GONE
                }

                WifiManager.RSSI_CHANGED_ACTION,
                WifiManager.NETWORK_STATE_CHANGED_ACTION -> {
                    readWifi()
                    readNetworkType()
                    updateChip()
                }
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        running = true
        // Enter the foreground before anything else so a startForegroundService
        // request always finds its notification, even if we stop right after.
        createNotificationChannel()
        startInForeground()
        if (!Settings.canDrawOverlays(this)) {
            stopSelf()
            return
        }
        setupTelephony()
        registerNetworkCallback()
        registerReceiver()
        attachChip()
        refreshPrefs()
        refreshSnapshot()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (!Settings.canDrawOverlays(this)) {
            AppPrefs.setStatusBarEnabled(this, false)
            stopSelf()
            return START_NOT_STICKY
        }
        when (intent?.action) {
            ACTION_STOP -> {
                stopSelf()
                return START_NOT_STICKY
            }

            ACTION_REFRESH -> {
                if (chip == null) attachChip()
                refreshPrefs()
                refreshSnapshot()
                return START_STICKY
            }
        }
        AppPrefs.setStatusBarEnabled(this, true)
        return START_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        val view = chip ?: return
        val params = chipParams ?: return
        params.height = statusBarHeightPx()
        runCatching { windowManager?.updateViewLayout(view, params) }
        refreshPrefs()
        updateChip()
    }

    override fun onDestroy() {
        running = false
        if (receiverRegistered) {
            runCatching { unregisterReceiver(receiver) }
            receiverRegistered = false
        }
        stopTelephony()
        unregisterNetworkCallback()
        chip?.let { view -> runCatching { windowManager?.removeView(view) } }
        chip = null
        chipParams = null
        windowManager = null
        super.onDestroy()
    }

    // ---- window ----

    private fun attachChip() {
        val manager = getSystemService(WINDOW_SERVICE) as? WindowManager ?: return
        windowManager = manager
        val view = StatusChipView(this)
        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            statusBarHeightPx(),
            overlayWindowType(),
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = 0
            y = 0
            if (Build.VERSION.SDK_INT >= 28) {
                layoutInDisplayCutoutMode =
                    WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            }
        }
        val added = runCatching { manager.addView(view, params) }.isSuccess
        if (!added) {
            AppPrefs.setStatusBarEnabled(this, false)
            stopSelf()
            return
        }
        chip = view
        chipParams = params
    }

    private fun overlayWindowType(): Int =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        } else {
            @Suppress("DEPRECATION")
            WindowManager.LayoutParams.TYPE_PHONE
        }

    private fun statusBarHeightPx(): Int {
        val id = resources.getIdentifier("status_bar_height", "dimen", "android")
        val px = if (id > 0) runCatching { resources.getDimensionPixelSize(id) }.getOrDefault(0) else 0
        return if (px > 0) px else dp(24)
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

    // ---- state ----

    private fun refreshPrefs() {
        config = ChipConfig(
            showWifi = AppPrefs.statusBarShowWifi(this),
            showMobile = AppPrefs.statusBarShowMobile(this),
            showBattery = AppPrefs.statusBarShowBattery(this),
            showPercent = AppPrefs.statusBarShowPercent(this),
            showNetworkType = AppPrefs.statusBarShowNetworkType(this),
            right = AppPrefs.statusBarPositionRight(this),
            colorMode = AppPrefs.statusBarColorMode(this),
            scale = AppPrefs.statusBarScale(this) / 100f,
            marginPx = dp(AppPrefs.statusBarMarginDp(this))
        )
    }

    private fun refreshSnapshot() {
        readWifi()
        readNetworkType()
        updateChip()
    }

    private fun updateChip() {
        if (!screenOn) return
        chip?.update(snapshot, config)
    }

    // ---- battery ----

    private fun readBattery(intent: Intent) {
        val level = intent.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
        val scale = intent.getIntExtra(BatteryManager.EXTRA_SCALE, 100).coerceAtLeast(1)
        val percent = if (level >= 0) min(100, level * 100 / scale) else -1
        val status = intent.getIntExtra(BatteryManager.EXTRA_STATUS, -1)
        snapshot = snapshot.copy(
            batteryPercent = percent,
            charging = status == BatteryManager.BATTERY_STATUS_CHARGING ||
                status == BatteryManager.BATTERY_STATUS_FULL
        )
    }

    // ---- Wi-Fi ----

    @SuppressLint("MissingPermission")
    private fun readWifi() {
        val manager = getSystemService(WIFI_SERVICE) as? WifiManager
        if (manager == null) {
            snapshot = snapshot.copy(wifiLevel = -1)
            return
        }
        val enabled = runCatching { manager.isWifiEnabled }.getOrDefault(false)
        if (!enabled) {
            snapshot = snapshot.copy(wifiLevel = -1)
            return
        }
        @Suppress("DEPRECATION")
        val info = runCatching { manager.connectionInfo }.getOrNull()
        val level = when {
            info == null -> -1
            info.networkId == -1 -> -1
            info.supplicantState != SupplicantState.COMPLETED -> -1
            else -> WifiManager.calculateSignalLevel(info.rssi, 5).coerceIn(0, 4)
        }
        snapshot = snapshot.copy(wifiLevel = level)
    }

    // ---- mobile ----

    private fun hasPhonePermission(): Boolean =
        ContextCompat.checkSelfPermission(this, Manifest.permission.READ_PHONE_STATE) ==
            PackageManager.PERMISSION_GRANTED

    private fun setupTelephony() {
        val manager = getSystemService(TELEPHONY_SERVICE) as? TelephonyManager ?: return
        val active = if (Build.VERSION.SDK_INT >= 24) {
            runCatching {
                manager.createForSubscriptionId(SubscriptionManager.getDefaultDataSubscriptionId())
            }.getOrDefault(manager)
        } else {
            manager
        }
        dataTelephony = active
        // The Looper constructor is hidden from newer SDK stubs; the no-arg
        // constructor binds to the current (main) thread's looper instead.
        val listener = object : PhoneStateListener() {
            override fun onSignalStrengthsChanged(signalStrength: SignalStrength?) {
                val level = signalStrength?.level ?: -1
                snapshot = snapshot.copy(mobileLevel = level.coerceIn(-1, 4))
                updateChip()
            }
        }
        signalListener = listener
        if (hasPhonePermission()) {
            runCatching { snapshot = snapshot.copy(mobileLevel = active.signalStrength?.level ?: -1) }
        }
        runCatching { active.listen(listener, PhoneStateListener.LISTEN_SIGNAL_STRENGTHS) }
    }

    private fun stopTelephony() {
        val listener = signalListener ?: return
        runCatching { dataTelephony?.listen(listener, PhoneStateListener.LISTEN_NONE) }
        signalListener = null
        dataTelephony = null
    }

    @Suppress("DEPRECATION")
    private fun readNetworkType() {
        val type = if (!hasPhonePermission()) {
            TelephonyManager.NETWORK_TYPE_UNKNOWN
        } else {
            runCatching {
                if (Build.VERSION.SDK_INT >= 24) {
                    dataTelephony?.dataNetworkType ?: TelephonyManager.NETWORK_TYPE_UNKNOWN
                } else {
                    dataTelephony?.networkType ?: TelephonyManager.NETWORK_TYPE_UNKNOWN
                }
            }.getOrDefault(TelephonyManager.NETWORK_TYPE_UNKNOWN)
        }
        snapshot = snapshot.copy(networkType = networkTypeLabel(type))
    }

    private fun networkTypeLabel(type: Int): String = when (type) {
        TelephonyManager.NETWORK_TYPE_NR -> "5G"
        TelephonyManager.NETWORK_TYPE_LTE,
        TelephonyManager.NETWORK_TYPE_IWLAN,
        19 -> "4G" // NETWORK_TYPE_LTE_CA (hidden constant)

        TelephonyManager.NETWORK_TYPE_HSPAP,
        TelephonyManager.NETWORK_TYPE_HSDPA,
        TelephonyManager.NETWORK_TYPE_HSUPA,
        TelephonyManager.NETWORK_TYPE_UMTS,
        TelephonyManager.NETWORK_TYPE_TD_SCDMA,
        TelephonyManager.NETWORK_TYPE_EVDO_0,
        TelephonyManager.NETWORK_TYPE_EVDO_A,
        TelephonyManager.NETWORK_TYPE_EVDO_B,
        TelephonyManager.NETWORK_TYPE_EHRPD -> "3G"

        TelephonyManager.NETWORK_TYPE_EDGE,
        TelephonyManager.NETWORK_TYPE_GPRS,
        TelephonyManager.NETWORK_TYPE_CDMA,
        TelephonyManager.NETWORK_TYPE_GSM,
        TelephonyManager.NETWORK_TYPE_1xRTT -> "2G"

        else -> ""
    }

    // ---- connectivity ----

    private fun registerNetworkCallback() {
        if (Build.VERSION.SDK_INT < 24) return
        val manager = getSystemService(CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return
        connectivity = manager
        val callback = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) = postRefresh()

            override fun onLost(network: Network) = postRefresh()

            override fun onCapabilitiesChanged(
                network: Network,
                networkCapabilities: NetworkCapabilities
            ) = postRefresh()
        }
        networkCallback = callback
        runCatching { manager.registerDefaultNetworkCallback(callback) }
    }

    private fun postRefresh() {
        handler.post { refreshSnapshot() }
    }

    private fun unregisterNetworkCallback() {
        if (Build.VERSION.SDK_INT < 24) return
        val callback = networkCallback ?: return
        runCatching { connectivity?.unregisterNetworkCallback(callback) }
        networkCallback = null
        connectivity = null
    }

    // ---- broadcasts ----

    private fun registerReceiver() {
        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_BATTERY_CHANGED)
            addAction(Intent.ACTION_SCREEN_ON)
            addAction(Intent.ACTION_SCREEN_OFF)
            addAction(WifiManager.RSSI_CHANGED_ACTION)
            addAction(WifiManager.NETWORK_STATE_CHANGED_ACTION)
        }
        if (Build.VERSION.SDK_INT >= 33) {
            registerReceiver(receiver, filter, Context.RECEIVER_NOT_EXPORTED)
        } else {
            registerReceiver(receiver, filter)
        }
        receiverRegistered = true
    }

    // ---- foreground notification ----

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

    private fun buildNotification(): Notification {
        val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Notification.Builder(this, NOTIFICATION_CHANNEL)
        } else {
            @Suppress("DEPRECATION")
            Notification.Builder(this).apply {
                @Suppress("DEPRECATION")
                setPriority(Notification.PRIORITY_LOW)
            }
        }
        return builder
            .setSmallIcon(R.drawable.ic_battery_optimization)
            .setContentTitle(getString(R.string.status_bar_notification_title))
            .setContentText(getString(R.string.status_bar_notification_text))
            .setOngoing(true)
            .setCategory(Notification.CATEGORY_SERVICE)
            .setShowWhen(false)
            .setContentIntent(
                PendingIntent.getActivity(
                    this,
                    0,
                    Intent(this, StatusBarSettingsActivity::class.java),
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
                )
            )
            .build()
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val manager = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
        val channel = NotificationChannel(
            NOTIFICATION_CHANNEL,
            getString(R.string.status_bar_notification_channel),
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            setShowBadge(false)
            setSound(null, null)
            enableVibration(false)
            lockscreenVisibility = Notification.VISIBILITY_PUBLIC
        }
        manager.createNotificationChannel(channel)
    }

    companion object {
        private const val ACTION_REFRESH = "com.manh.panelsassistive.action.REFRESH_STATUS_BAR"
        private const val ACTION_STOP = "com.manh.panelsassistive.action.STOP_STATUS_BAR"
        private const val NOTIFICATION_ID = 42
        private const val NOTIFICATION_CHANNEL = "status_bar"
        const val EXTRA_REQUEST_OVERLAY = "status_bar_request_overlay"

        @Volatile
        var running: Boolean = false
            private set

        fun start(context: Context) {
            if (!Settings.canDrawOverlays(context)) {
                context.startActivity(
                    Intent(context, StatusBarSettingsActivity::class.java).apply {
                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                        putExtra(EXTRA_REQUEST_OVERLAY, true)
                    }
                )
                return
            }
            val intent = Intent(context, StatusBarService::class.java)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(intent)
            } else {
                context.startService(intent)
            }
        }

        fun stop(context: Context) {
            context.stopService(Intent(context, StatusBarService::class.java))
        }

        /** Re-applies prefs on a running service (no-op when it is stopped). */
        fun refresh(context: Context) {
            if (!running) return
            context.startService(
                Intent(context, StatusBarService::class.java).apply { action = ACTION_REFRESH }
            )
        }
    }
}

private data class StatusSnapshot(
    val batteryPercent: Int = -1,
    val charging: Boolean = false,
    val wifiLevel: Int = -1,
    val mobileLevel: Int = -1,
    val networkType: String = ""
)

private data class ChipConfig(
    val showWifi: Boolean = true,
    val showMobile: Boolean = true,
    val showBattery: Boolean = true,
    val showPercent: Boolean = true,
    val showNetworkType: Boolean = true,
    val right: Boolean = true,
    val colorMode: String = AppPrefs.STATUS_BAR_COLOR_AUTO,
    val scale: Float = 1f,
    val marginPx: Int = 0
)

/**
 * Draws the chip content directly with the Lucide icon font: glyphs and text
 * are measured and laid out on the CPU, so there is no view tree and no
 * per-frame allocation beyond the small parts list.
 */
private class StatusChipView(context: Context) : View(context) {

    private data class Part(val glyph: String, val text: String, val color: Int)

    private val glyphPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        typeface = LucideGlyphs.typeface(context)
        textAlign = Paint.Align.LEFT
    }
    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        textAlign = Paint.Align.LEFT
    }
    private var snapshot = StatusSnapshot()
    private var config = ChipConfig()

    init {
        isClickable = false
        isFocusable = false
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
    }

    fun update(snapshot: StatusSnapshot, config: ChipConfig) {
        this.snapshot = snapshot
        this.config = config
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        val snap = snapshot
        val cfg = config
        val scale = cfg.scale.coerceIn(0.8f, 1.3f)
        glyphPaint.textSize = dp(12f) * scale
        textPaint.textSize = dp(10.5f) * scale
        val gap = dp(3f) * scale
        val inner = dp(2f) * scale
        val night = (resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) ==
            Configuration.UI_MODE_NIGHT_YES
        val baseColor = when (cfg.colorMode) {
            AppPrefs.STATUS_BAR_COLOR_WHITE -> Color.WHITE
            AppPrefs.STATUS_BAR_COLOR_BLACK -> Color.BLACK
            else -> if (night) Color.WHITE else Color.BLACK
        }

        val parts = ArrayList<Part>(3)
        if (cfg.showWifi && snap.wifiLevel >= 0) {
            parts += Part(wifiGlyph(snap.wifiLevel), "", baseColor)
        }
        if (cfg.showMobile && snap.mobileLevel >= 0) {
            val label = if (cfg.showNetworkType) snap.networkType else ""
            parts += Part(signalGlyph(snap.mobileLevel), label, baseColor)
        }
        if (cfg.showBattery && snap.batteryPercent >= 0) {
            val color = when {
                snap.charging -> CHARGING_COLOR
                snap.batteryPercent <= 15 -> LOW_COLOR
                else -> baseColor
            }
            val label = if (cfg.showPercent) "${snap.batteryPercent}%" else ""
            parts += Part(batteryGlyph(snap), label, color)
        }
        if (parts.isEmpty()) return

        var width = 0f
        parts.forEachIndexed { index, part ->
            if (index > 0) width += gap
            if (part.glyph.isNotEmpty()) width += glyphPaint.measureText(part.glyph)
            if (part.text.isNotEmpty()) {
                if (part.glyph.isNotEmpty()) width += inner
                width += textPaint.measureText(part.text)
            }
        }
        var x = if (cfg.right) getWidth() - cfg.marginPx - width else cfg.marginPx.toFloat()
        if (x < 0f) x = 0f
        val glyphMetrics = glyphPaint.fontMetrics
        val glyphBaseline = getHeight() / 2f - (glyphMetrics.ascent + glyphMetrics.descent) / 2f
        val textMetrics = textPaint.fontMetrics
        val textBaseline = getHeight() / 2f - (textMetrics.ascent + textMetrics.descent) / 2f

        parts.forEachIndexed { index, part ->
            if (index > 0) x += gap
            if (part.glyph.isNotEmpty()) {
                glyphPaint.color = part.color
                applyShadow(glyphPaint, part.color)
                canvas.drawText(part.glyph, x, glyphBaseline, glyphPaint)
                x += glyphPaint.measureText(part.glyph)
            }
            if (part.text.isNotEmpty()) {
                if (part.glyph.isNotEmpty()) x += inner
                textPaint.color = part.color
                applyShadow(textPaint, part.color)
                canvas.drawText(part.text, x, textBaseline, textPaint)
                x += textPaint.measureText(part.text)
            }
        }
    }

    private fun applyShadow(paint: Paint, color: Int) {
        if (color == Color.WHITE) {
            paint.setShadowLayer(dp(2f), 0f, dp(0.5f), 0x66000000)
        } else {
            paint.clearShadowLayer()
        }
    }

    private fun dp(value: Float): Float = value * resources.displayMetrics.density

    private fun wifiGlyph(level: Int): String = when {
        level >= 3 -> "wifi-high"
        level >= 1 -> "wifi-low"
        else -> "wifi-zero"
    }

    private fun signalGlyph(level: Int): String = when {
        level >= 3 -> "signal-high"
        level >= 2 -> "signal-medium"
        level >= 1 -> "signal-low"
        else -> "signal-zero"
    }

    private fun batteryGlyph(snap: StatusSnapshot): String = when {
        snap.charging -> "battery-charging"
        snap.batteryPercent >= 80 -> "battery-full"
        snap.batteryPercent >= 40 -> "battery-medium"
        else -> "battery-low"
    }

    private companion object {
        val CHARGING_COLOR = 0xFF8CE0A1.toInt()
        val LOW_COLOR = 0xFFFF9A8A.toInt()
    }
}

/**
 * edu.wong-style status bar icon hiding. AOSP reads the comma separated
 * `icon_blacklist` secure setting, so the shortcut simply rewrites it through
 * Shizuku (shell). Battery is not part of the blacklist and some OEM ROMs
 * ignore the key, hence the experimental warning in the settings card.
 */
internal object StatusBarIconBlacklist {

    /** AOSP StatusBarIconController keys with their Vietnamese labels. */
    val options = listOf(
        "clock" to "Đồng hồ",
        "alarm_clock" to "Báo thức",
        "bluetooth" to "Bluetooth",
        "volume" to "Âm lượng",
        "headset" to "Tai nghe",
        "zen" to "Không làm phiền",
        "location" to "Vị trí",
        "nfc" to "NFC",
        "rotate" to "Xoay màn hình",
        "hotspot" to "Điểm phát sóng",
        "airplane" to "Máy bay",
        "wifi" to "Wi-Fi",
        "mobile" to "Sóng di động"
    )

    fun apply(context: Context) {
        if (!FloatingApps.shizukuReady()) return
        val hidden = AppPrefs.statusBarHiddenIcons(context)
        val command = if (hidden.isEmpty()) {
            "settings delete secure icon_blacklist"
        } else {
            "settings put secure icon_blacklist " + hidden.joinToString(",")
        }
        FloatingApps.shizukuShell(command)
    }
}
