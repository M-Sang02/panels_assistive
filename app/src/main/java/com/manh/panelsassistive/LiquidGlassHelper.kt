package com.manh.panelsassistive

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorFilter
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.drawable.Drawable
import android.os.Build
import android.os.PowerManager
import android.view.MotionEvent
import android.view.View
import androidx.dynamicanimation.animation.DynamicAnimation
import androidx.dynamicanimation.animation.SpringAnimation
import androidx.dynamicanimation.animation.SpringForce

/**
 * Shared frosted/liquid-glass toolkit for the home screen.
 *
 * The wallpaper is decoded once, downscaled to 1/8 and box-blurred while it is
 * still tiny, then cached until the system wallpaper changes. Panels themselves
 * are plain rounded rects with a diagonal white border gradient, so Android 12
 * and older devices never pay for real-time blur. When the blur preference is
 * off (or battery saver is on) every surface falls back to a static translucent
 * fill, keeping the draw cost flat on low-RAM phones.
 */
object LiquidGlass {
    private const val CACHE_DIVISOR = 8

    @Volatile
    private var backdrop: Bitmap? = null
    private var cachedWallpaperId = Int.MIN_VALUE
    private var cachedWidth = 0
    private var cachedHeight = 0

    fun isEnabled(context: Context): Boolean {
        if (!AppPrefs.glassBlurEnabled(context)) return false
        val power = context.getSystemService(Context.POWER_SERVICE) as? PowerManager
        return power?.isPowerSaveMode != true
    }

    /** Cached blurred wallpaper at 1/8 resolution, or null when unavailable. */
    fun blurredBackdrop(context: Context, width: Int = 0, height: Int = 0): Bitmap? {
        if (!isEnabled(context)) return null
        val metrics = context.resources.displayMetrics
        val targetWidth = if (width > 0) width else metrics.widthPixels
        val targetHeight = if (height > 0) height else metrics.heightPixels
        if (targetWidth <= 0 || targetHeight <= 0) return null
        val wallpaperId = currentWallpaperId(context)
        val cached = backdrop
        if (cached != null &&
            !cached.isRecycled &&
            wallpaperId == cachedWallpaperId &&
            targetWidth == cachedWidth &&
            targetHeight == cachedHeight
        ) {
            return cached
        }
        val rebuilt = runCatching { buildBackdrop(context, targetWidth, targetHeight) }.getOrNull()
        backdrop = rebuilt
        cachedWallpaperId = wallpaperId
        cachedWidth = targetWidth
        cachedHeight = targetHeight
        return rebuilt
    }

    fun invalidate() {
        val cached = backdrop
        backdrop = null
        cachedWallpaperId = Int.MIN_VALUE
        if (cached != null && !cached.isRecycled) cached.recycle()
    }

    /** Liquid glass surface: dark translucent fill under a 1dp gradient rim. */
    fun panel(context: Context, radiusDp: Int, alpha: Float = 0.24f): Drawable =
        GlassPanelDrawable(
            radiusPx = GlassUi.dp(context, radiusDp).toFloat(),
            borderPx = GlassUi.dp(context, 1).coerceAtLeast(1).toFloat(),
            fillAlpha = alpha.coerceIn(0.10f, 0.70f),
            blurred = isEnabled(context)
        )

    /** ColorOS-style press squash that keeps click and long-click working. */
    fun pressFeedback(view: View) {
        val scaleX = SpringAnimation(view, DynamicAnimation.SCALE_X)
        scaleX.spring = SpringForce(1f).setDampingRatio(0.55f).setStiffness(520f)
        val scaleY = SpringAnimation(view, DynamicAnimation.SCALE_Y)
        scaleY.spring = SpringForce(1f).setDampingRatio(0.55f).setStiffness(520f)
        view.setOnTouchListener { _, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    scaleX.animateToFinalPosition(0.90f)
                    scaleY.animateToFinalPosition(0.90f)
                }
                MotionEvent.ACTION_UP,
                MotionEvent.ACTION_CANCEL -> {
                    scaleX.animateToFinalPosition(1f)
                    scaleY.animateToFinalPosition(1f)
                }
            }
            false
        }
    }

    /** iOS-style pop-in used by folder windows. */
    fun springScaleIn(view: View, from: Float = 0.86f) {
        view.scaleX = from
        view.scaleY = from
        val scaleX = SpringAnimation(view, DynamicAnimation.SCALE_X, 1f)
        scaleX.spring = SpringForce(1f).setDampingRatio(0.72f).setStiffness(300f)
        scaleX.start()
        val scaleY = SpringAnimation(view, DynamicAnimation.SCALE_Y, 1f)
        scaleY.spring = SpringForce(1f).setDampingRatio(0.72f).setStiffness(300f)
        scaleY.start()
    }

    /** Bottom-sheet lift used by the app drawer. */
    fun springFromTranslation(view: View, from: Float) {
        view.translationY = from
        val slide = SpringAnimation(view, DynamicAnimation.TRANSLATION_Y, 0f)
        slide.spring = SpringForce(0f).setDampingRatio(0.82f).setStiffness(300f)
        slide.start()
    }

    private fun currentWallpaperId(context: Context): Int {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.N) return 0
        return runCatching {
            android.app.WallpaperManager.getInstance(context)
                .getWallpaperId(android.app.WallpaperManager.FLAG_SYSTEM)
        }.getOrDefault(0)
    }

    private fun buildBackdrop(context: Context, width: Int, height: Int): Bitmap? {
        val drawable = runCatching {
            android.app.WallpaperManager.getInstance(context).drawable
        }.getOrNull() ?: return null
        val smallWidth = (width / CACHE_DIVISOR).coerceIn(48, 320)
        val smallHeight = (height / CACHE_DIVISOR).coerceIn(48, 640)
        val bitmap = Bitmap.createBitmap(smallWidth, smallHeight, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        // Center-crop the wallpaper into the small canvas so the blur lines up
        // with what the user sees behind the panels.
        val sourceWidth = drawable.intrinsicWidth.coerceAtLeast(1).toFloat()
        val sourceHeight = drawable.intrinsicHeight.coerceAtLeast(1).toFloat()
        val scale = maxOf(smallWidth / sourceWidth, smallHeight / sourceHeight)
        val drawWidth = sourceWidth * scale
        val drawHeight = sourceHeight * scale
        val left = (smallWidth - drawWidth) / 2f
        val top = (smallHeight - drawHeight) / 2f
        drawable.setBounds(
            left.toInt(),
            top.toInt(),
            (left + drawWidth).toInt(),
            (top + drawHeight).toInt()
        )
        drawable.draw(canvas)
        return boxBlur(bitmap, 2)
    }

    /** Separable box blur; the bitmap is tiny so this stays a one-off cost. */
    private fun boxBlur(source: Bitmap, radius: Int): Bitmap {
        val width = source.width
        val height = source.height
        val pixels = IntArray(width * height)
        source.getPixels(pixels, 0, width, 0, 0, width, height)
        val horizontal = IntArray(width * height)
        for (y in 0 until height) {
            val row = y * width
            for (x in 0 until width) {
                var alpha = 0
                var red = 0
                var green = 0
                var blue = 0
                var count = 0
                for (offset in -radius..radius) {
                    val sampleX = (x + offset).coerceIn(0, width - 1)
                    val color = pixels[row + sampleX]
                    alpha += Color.alpha(color)
                    red += Color.red(color)
                    green += Color.green(color)
                    blue += Color.blue(color)
                    count++
                }
                horizontal[row + x] = Color.argb(
                    alpha / count,
                    red / count,
                    green / count,
                    blue / count
                )
            }
        }
        for (x in 0 until width) {
            for (y in 0 until height) {
                var alpha = 0
                var red = 0
                var green = 0
                var blue = 0
                var count = 0
                for (offset in -radius..radius) {
                    val sampleY = (y + offset).coerceIn(0, height - 1)
                    val color = horizontal[sampleY * width + x]
                    alpha += Color.alpha(color)
                    red += Color.red(color)
                    green += Color.green(color)
                    blue += Color.blue(color)
                    count++
                }
                pixels[y * width + x] = Color.argb(
                    alpha / count,
                    red / count,
                    green / count,
                    blue / count
                )
            }
        }
        source.setPixels(pixels, 0, width, 0, 0, width, height)
        return source
    }

    private class GlassPanelDrawable(
        private val radiusPx: Float,
        private val borderPx: Float,
        private val fillAlpha: Float,
        private val blurred: Boolean
    ) : Drawable() {
        private val boundsRect = RectF()
        private val drawRect = RectF()
        private val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
        }
        private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG)

        override fun onBoundsChange(bounds: Rect) {
            super.onBoundsChange(bounds)
            boundsRect.set(bounds)
            borderPaint.shader = LinearGradient(
                bounds.left.toFloat(),
                bounds.top.toFloat(),
                bounds.right.toFloat(),
                bounds.bottom.toFloat(),
                intArrayOf(0x85FFFFFF.toInt(), 0x42FFFFFF, 0x15FFFFFF),
                floatArrayOf(0f, 0.55f, 1f),
                Shader.TileMode.CLAMP
            )
            // Battery saver (or the preference) gets a flat fill: cheaper and
            // still readable over any wallpaper.
            fillPaint.color = if (blurred) {
                Color.argb(
                    (fillAlpha * 255f).toInt().coerceIn(0, 255),
                    12,
                    18,
                    30
                )
            } else {
                Color.argb(228, 11, 17, 28)
            }
        }

        override fun draw(canvas: Canvas) {
            if (boundsRect.isEmpty) return
            drawRect.set(boundsRect)
            canvas.drawRoundRect(drawRect, radiusPx, radiusPx, borderPaint)
            drawRect.inset(borderPx, borderPx)
            val innerRadius = (radiusPx - borderPx).coerceAtLeast(0f)
            canvas.drawRoundRect(drawRect, innerRadius, innerRadius, fillPaint)
        }

        override fun setAlpha(alpha: Int) = Unit

        override fun setColorFilter(colorFilter: ColorFilter?) = Unit

        @Suppress("DEPRECATION")
        override fun getOpacity(): Int = PixelFormat.TRANSLUCENT
    }
}
