package com.manh.panelsassistive

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.drawable.BitmapDrawable
import android.os.Build
import android.view.Gravity
import android.view.WindowManager
import android.widget.ImageView

/**
 * Full-screen blurred still shown *under* a floating panel.
 *
 * In the Trợ năng mode there is no FLAG_BLUR_BEHIND pass, so the window
 * background trick only covers the panel rectangle. The "toàn màn hình"
 * scope needs a screen-sized layer instead: one accessibility screenshot of
 * the display (taken before the panel appears), blurred once and painted as
 * a still image. The window is neither touchable nor focusable, so the panel
 * keeps its drag/close behaviour and taps still reach the app underneath.
 */
class ScreenBlurBackdrop(private val context: Context) {
    private val windowManager =
        context.getSystemService(Context.WINDOW_SERVICE) as? WindowManager
    private var image: ImageView? = null

    /** Adds the layer; call before the panel window is shown so it sits below. */
    fun attach(): Boolean {
        if (image != null) return true
        val manager = windowManager ?: return false
        val view = ImageView(context).apply {
            scaleType = ImageView.ScaleType.FIT_XY
            alpha = 0f
            // The panel dialog dims this layer itself; keep only a light scrim
            // so the still is not darker than the default blur mode.
            setBackgroundColor(Color.argb(20, 0, 0, 0))
            isClickable = false
            isFocusable = false
        }
        val type = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        } else {
            @Suppress("DEPRECATION")
            WindowManager.LayoutParams.TYPE_PHONE
        }
        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.MATCH_PARENT,
            type,
            WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = 0
            y = 0
        }
        return try {
            manager.addView(view, params)
            image = view
            true
        } catch (error: Exception) {
            false
        }
    }

    /** Paints the blurred frame; the image stays frozen afterwards. */
    fun setFrame(bitmap: Bitmap) {
        val view = image ?: return
        val drawable = BitmapDrawable(context.resources, bitmap).apply {
            setFilterBitmap(true)
        }
        view.setImageDrawable(drawable)
        view.animate().alpha(1f).setDuration(160L).start()
    }

    fun detach() {
        val view = image ?: return
        image = null
        view.animate().cancel()
        runCatching { windowManager?.removeView(view) }
    }
}
