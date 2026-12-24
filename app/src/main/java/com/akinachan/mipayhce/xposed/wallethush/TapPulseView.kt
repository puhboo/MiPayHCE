package com.akinachan.mipayhce.xposed.wallethush

import android.animation.ValueAnimator
import android.app.Activity
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PathMeasure
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.os.SystemClock
import android.util.Log
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.view.animation.LinearInterpolator
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.min
import kotlin.math.max
import kotlin.math.sin

/**
 * Full-screen, non-interactive overlay that draws soft expanding rings
 * while an HCE tap is in progress. When a card view is supplied, the pulse
 * follows the card's rounded outline instead of drawing circles.
 */
internal class TapPulseView(context: Context) : View(context) {

    private val density = resources.displayMetrics.density
    private val ringPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 3f * density
    }
    private val glowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }
    private val checkPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    private val sparklePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
    }
    private val cometPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
    }
    private val ambientPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
    }
    private val ambientGlowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
    }
    private val cometPath = Path()
    private val cometSegPath = Path()
    private val cometMeasure = PathMeasure()
    private val ambientMeasure = PathMeasure()
    private val ambientPos = FloatArray(2)
    private val ambientHsv = FloatArray(3)
    private val ambientPoints = FloatArray((AMBIENT_SEGMENTS + 1) * 2)
    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        textAlign = Paint.Align.CENTER
        color = Color.argb(235, 235, 246, 255)
        setShadowLayer(5f * density, 0f, 1.5f * density, Color.argb(110, 0, 0, 0))
    }
    private val tmpRect = RectF()
    private var animator: ValueAnimator? = null
    private var phase = 0f
    private var cardRect: RectF? = null
    private var cardView: View? = null
    private var paletteSource: ImageView? = null
    private var accentColor: Int = Color.rgb(170, 220, 255)
    private var borderColor: Int = Color.rgb(150, 215, 255)
    private var haloColor: Int = Color.rgb(110, 198, 255)
    private val edgeColors = IntArray(EDGE_SAMPLE_COUNT) { accentColor }
    private val edgePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.BUTT
    }
    private val shaderMatrix = Matrix()
    private var topShader: LinearGradient? = null
    private var rightShader: LinearGradient? = null
    private var bottomShader: LinearGradient? = null
    private var leftShader: LinearGradient? = null
    private var cornerTR: Int = accentColor
    private var cornerBR: Int = accentColor
    private var cornerBL: Int = accentColor
    private var cornerTL: Int = accentColor
    private var cardCornerRadius: Float = CARD_CORNER_RADIUS_DP * density
    private var mode = MODE_PAYING
    private var successStartMs = 0L
    private var successAmount: String? = null

    init {
        isClickable = false
        isFocusable = false
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
        setWillNotDraw(false)
        rebuildEdgeShaders()
    }

    fun setCardCornerRadius(radiusPx: Float) {
        if (radiusPx > 0f) {
            cardCornerRadius = radiusPx
            invalidate()
        }
    }

    fun setCardView(card: View?) {
        cardView = card
        if (card == null) {
            cardRect = null
            paletteSource = null
            return
        }
        paletteSource = findImageView(card)
        sampleCardPalette()
        invalidate()
    }

    private fun resolveCardView(): View? {
        val current = cardView
        if (current != null && current.isAttachedToWindow) return current
        val activity = context as? Activity ?: return current
        try {
            val id = activity.resources.getIdentifier(
                "card_view_container",
                "id",
                "com.miui.tsmclient"
            )
            if (id == 0) return current
            val found = activity.findViewById<View>(id)
            if (found != null && found !== current && found.width > 0 && found.height > 0) {
                cardView = found
                paletteSource = findImageView(found)
                sampleCardPalette()
                Log.i(LOG_TAG, "Re-resolved Mi Wallet card view for overlay")
                return found
            }
        } catch (_: Throwable) {
        }
        return current
    }

    private fun updateCardRect(): RectF? {
        val card = resolveCardView() ?: return null
        try {
            if (!card.isAttachedToWindow || !card.isShown || card.windowVisibility != View.VISIBLE ||
                card.width <= 0 || card.height <= 0
            ) {
                return null
            }
            val cardLoc = IntArray(2)
            card.getLocationInWindow(cardLoc)
            val selfLoc = IntArray(2)
            getLocationInWindow(selfLoc)
            val left = (cardLoc[0] - selfLoc[0]).toFloat()
            val top = (cardLoc[1] - selfLoc[1]).toFloat()
            val w = card.width * card.scaleX
            val h = card.height * card.scaleY
            val rect = cardRect
            if (rect == null) {
                cardRect = RectF(left, top, left + w, top + h)
            } else {
                rect.set(left, top, left + w, top + h)
            }
            return cardRect
        } catch (_: Throwable) {
            return null
        }
    }

    fun captureCardIcon(): Bitmap? {
        return try {
            val drawable = paletteSource?.drawable ?: return null
            val iw = drawable.intrinsicWidth
            val ih = drawable.intrinsicHeight
            val w = 160
            val h = if (iw > 0 && ih > 0) (160f * ih / iw).toInt().coerceIn(48, 160) else 100
            val bitmap = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
            val canvas = Canvas(bitmap)
            val oldBounds = Rect()
            drawable.copyBounds(oldBounds)
            try {
                drawable.setBounds(0, 0, w, h)
                drawable.draw(canvas)
            } finally {
                drawable.bounds = oldBounds
            }
            bitmap
        } catch (_: Throwable) {
            null
        }
    }

    private fun findImageView(view: View?): ImageView? {
        if (view == null) return null
        if (view is ImageView) return view
        if (view is ViewGroup) {
            for (i in 0 until view.childCount) {
                findImageView(view.getChildAt(i))?.let { return it }
            }
        }
        return null
    }

    private fun sampleCardPalette() {
        try {
            val drawable = paletteSource?.drawable ?: return
            val size = PALETTE_SAMPLE_SIZE
            val bitmap = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
            val canvas = Canvas(bitmap)
            val oldBounds = Rect()
            drawable.copyBounds(oldBounds)
            try {
                drawable.setBounds(0, 0, size, size)
                drawable.draw(canvas)
            } finally {
                drawable.bounds = oldBounds
            }

            val hueBins = 24
            val weights = FloatArray(hueBins)
            val sumR = FloatArray(hueBins)
            val sumG = FloatArray(hueBins)
            val sumB = FloatArray(hueBins)
            val hsv = FloatArray(3)
            for (y in 0 until size) {
                for (x in 0 until size) {
                    val px = bitmap.getPixel(x, y)
                    if (Color.alpha(px) < 200) continue
                    val r = Color.red(px)
                    val g = Color.green(px)
                    val b = Color.blue(px)
                    Color.RGBToHSV(r, g, b, hsv)
                    val sat = hsv[1]
                    val value = hsv[2]
                    if (sat < 0.16f || value < 0.10f) continue
                    val w = sat * (0.35f + value)
                    val bin = ((hsv[0] / 360f) * hueBins).toInt().coerceIn(0, hueBins - 1)
                    weights[bin] += w
                    sumR[bin] += r * w
                    sumG[bin] += g * w
                    sumB[bin] += b * w
                }
            }
            sampleEdgePalette(bitmap, size, hsv)
            bitmap.recycle()

            var best = -1
            var bestWeight = 0f
            for (i in 0 until hueBins) {
                if (weights[i] > bestWeight) {
                    bestWeight = weights[i]
                    best = i
                }
            }
            if (best < 0 || bestWeight < 1f) return
            val r = (sumR[best] / bestWeight).toInt().coerceIn(0, 255)
            val g = (sumG[best] / bestWeight).toInt().coerceIn(0, 255)
            val b = (sumB[best] / bestWeight).toInt().coerceIn(0, 255)
            Color.RGBToHSV(r, g, b, hsv)
            val hue = hsv[0]
            accentColor = Color.HSVToColor(floatArrayOf(hue, 0.35f, 1.0f))
            borderColor = Color.HSVToColor(floatArrayOf(hue, 0.42f, 1.0f))
            haloColor = Color.HSVToColor(floatArrayOf(hue, 0.58f, 1.0f))
            Log.i(LOG_TAG, "Sampled card accent hue=${hue.toInt()} accent=#${Integer.toHexString(accentColor and 0xFFFFFF)}")
        } catch (_: Throwable) {
        }
    }

    private fun sampleEdgePalette(bitmap: Bitmap, size: Int, hsv: FloatArray) {
        val perSide = EDGE_SAMPLES_PER_SIDE
        val total = EDGE_SAMPLE_COUNT
        val raw = IntArray(total) { -1 }
        val inset = 0.10f
        val margin = 0.04f
        for (i in 0 until perSide) {
            val f = i.toFloat() / (perSide - 1)
            val along = margin + f * (1f - 2f * margin)
            raw[i] = samplePatch(bitmap, size, along, inset)
            raw[perSide + i] = samplePatch(bitmap, size, 1f - inset, along)
            raw[2 * perSide + i] = samplePatch(bitmap, size, 1f - along, 1f - inset)
            raw[3 * perSide + i] = samplePatch(bitmap, size, inset, 1f - along)
        }

        var firstValid = -1
        for (c in raw) {
            if (c != -1) {
                firstValid = c
                break
            }
        }
        if (firstValid == -1) return

        var last = firstValid
        for (i in 0 until total) {
            if (raw[i] == -1) raw[i] = last else last = raw[i]
        }
        for (i in 0 until total) {
            if (raw[i] == -1) raw[i] = firstValid else break
        }

        var current = IntArray(total)
        for (i in 0 until total) {
            val px = raw[i]
            Color.RGBToHSV(Color.red(px), Color.green(px), Color.blue(px), hsv)
            val hue = hsv[0]
            val sat = hsv[1]
            val value = hsv[2]
            val outSat = if (sat < 0.10f) 0.04f else sat.coerceIn(0.35f, 0.68f)
            val outVal = max(value, 0.88f).coerceAtMost(1f)
            current[i] = Color.HSVToColor(floatArrayOf(hue, outSat, outVal))
        }

        for (pass in 0 until 2) {
            val next = IntArray(total)
            for (i in 0 until total) {
                val a = current[(i - 1 + total) % total]
                val b = current[i]
                val c = current[(i + 1) % total]
                next[i] = Color.rgb(
                    (Color.red(a) + 2 * Color.red(b) + Color.red(c)) / 4,
                    (Color.green(a) + 2 * Color.green(b) + Color.green(c)) / 4,
                    (Color.blue(a) + 2 * Color.blue(b) + Color.blue(c)) / 4
                )
            }
            current = next
        }
        System.arraycopy(current, 0, edgeColors, 0, total)
        rebuildEdgeShaders()
        Log.i(
            LOG_TAG,
            "Sampled ambilight edges: start=#${Integer.toHexString(edgeColors[0] and 0xFFFFFF)} " +
                "mid=#${Integer.toHexString(edgeColors[total / 2] and 0xFFFFFF)}"
        )
    }

    private fun samplePatch(bitmap: Bitmap, size: Int, fx: Float, fy: Float): Int {
        val cx = (fx * (size - 1)).toInt().coerceIn(0, size - 1)
        val cy = (fy * (size - 1)).toInt().coerceIn(0, size - 1)
        var rSum = 0f
        var gSum = 0f
        var bSum = 0f
        var aSum = 0f
        for (dy in -1..1) {
            val y = (cy + dy).coerceIn(0, size - 1)
            for (dx in -1..1) {
                val x = (cx + dx).coerceIn(0, size - 1)
                val px = bitmap.getPixel(x, y)
                val a = Color.alpha(px) / 255f
                if (a <= 0.1f) continue
                rSum += Color.red(px) * a
                gSum += Color.green(px) * a
                bSum += Color.blue(px) * a
                aSum += a
            }
        }
        if (aSum < 0.5f) return -1
        return Color.rgb(
            (rSum / aSum).toInt().coerceIn(0, 255),
            (gSum / aSum).toInt().coerceIn(0, 255),
            (bSum / aSum).toInt().coerceIn(0, 255)
        )
    }

    private fun rebuildEdgeShaders() {
        val per = EDGE_SAMPLES_PER_SIDE
        fun slice(start: Int): IntArray = edgeColors.copyOfRange(start, start + per)
        topShader = LinearGradient(0f, 0f, 1f, 0f, slice(0), null, Shader.TileMode.CLAMP)
        rightShader = LinearGradient(0f, 0f, 1f, 0f, slice(per), null, Shader.TileMode.CLAMP)
        bottomShader = LinearGradient(0f, 0f, 1f, 0f, slice(2 * per), null, Shader.TileMode.CLAMP)
        leftShader = LinearGradient(0f, 0f, 1f, 0f, slice(3 * per), null, Shader.TileMode.CLAMP)
        cornerTR = blend(edgeColors[per - 1], edgeColors[per])
        cornerBR = blend(edgeColors[2 * per - 1], edgeColors[2 * per])
        cornerBL = blend(edgeColors[3 * per - 1], edgeColors[3 * per])
        cornerTL = blend(edgeColors[4 * per - 1], edgeColors[0])
    }

    private fun blend(a: Int, b: Int): Int {
        return Color.rgb(
            (Color.red(a) + Color.red(b)) / 2,
            (Color.green(a) + Color.green(b)) / 2,
            (Color.blue(a) + Color.blue(b)) / 2
        )
    }

    private fun withAlpha(color: Int, alpha: Int): Int {
        return Color.argb(alpha.coerceIn(0, 255), Color.red(color), Color.green(color), Color.blue(color))
    }

    fun start() {
        mode = MODE_PAYING
        successStartMs = 0L
        successAmount = null
        sampleCardPalette()
        if (animator?.isRunning == true) return
        startAnimator()
    }

    private fun startAnimator() {
        animator = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = RING_CYCLE_MS
            repeatCount = ValueAnimator.INFINITE
            interpolator = LinearInterpolator()
            addUpdateListener {
                phase = it.animatedValue as Float
                invalidate()
            }
            start()
        }
    }

    fun showSuccess(amountText: String?) {
        mode = MODE_SUCCESS
        successStartMs = SystemClock.uptimeMillis()
        successAmount = amountText?.trim()?.takeIf { it.isNotEmpty() }
        if (animator?.isRunning != true) startAnimator()
        invalidate()
    }

    fun isSuccessMode(): Boolean = mode == MODE_SUCCESS

    fun stop() {
        try {
            animator?.cancel()
        } catch (_: Throwable) {
        }
        animator = null
        phase = 0f
        mode = MODE_PAYING
        successStartMs = 0L
        successAmount = null
    }

    override fun onDetachedFromWindow() {
        super.onDetachedFromWindow()
        stop()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return
        val rect = updateCardRect()
        if (mode == MODE_SUCCESS) {
            drawSuccessState(canvas, w, h, rect)
        } else if (rect != null && rect.width() > 1f && rect.height() > 1f) {
            drawCardPulse(canvas, rect)
            drawHintArea(canvas, w, h, rect)
        }
    }

    private fun easeOutCubic(t: Float): Float {
        val c = 1f - t.coerceIn(0f, 1f)
        return 1f - c * c * c
    }

    private fun easeInOutSine(t: Float): Float {
        val x = t.coerceIn(0f, 1f)
        return 0.5f - 0.5f * cos(x * Math.PI.toFloat())
    }

    private fun drawSuccessState(canvas: Canvas, w: Float, h: Float, rect: RectF?) {
        val elapsedMs = (SystemClock.uptimeMillis() - successStartMs).coerceAtLeast(0L).toFloat()
        val fadeOut = if (elapsedMs > SUCCESS_FADE_START_MS) {
            1f - ((elapsedMs - SUCCESS_FADE_START_MS) / SUCCESS_FADE_MS).coerceIn(0f, 1f)
        } else {
            1f
        }
        if (fadeOut <= 0f) return

        val inhale = easeOutCubic(elapsedMs / SUCCESS_INHALE_MS)
        val flashT = if (elapsedMs >= FLASH_MS) {
            ((elapsedMs - FLASH_MS) / FLASH_DURATION_MS).coerceIn(0f, 1f)
        } else {
            0f
        }
        val flash = if (elapsedMs >= FLASH_MS) 1f - easeOutCubic(flashT) else 0f

        if (rect != null && rect.width() > 1f && rect.height() > 1f) {
            val radius = cardCornerRadius

            val haloAlpha = ((28f + 55f * inhale + 70f * flash) * fadeOut).toInt().coerceIn(0, 255)
            drawPerimeter(canvas, rect, radius, 0f, 10.5f * density, haloAlpha)

            val borderAlpha = ((185f + 45f * inhale + 55f * flash) * fadeOut).toInt().coerceIn(0, 255)
            drawPerimeter(canvas, rect, radius, 0f, 2.8f * density, borderAlpha)

            if (elapsedMs >= SWEEP_START_MS && elapsedMs < FLASH_MS) {
                val sweepT = ((elapsedMs - SWEEP_START_MS) / SWEEP_DURATION_MS).coerceIn(0f, 1f)
                drawSweepComet(canvas, rect, radius, 1.5f * density, easeInOutSine(sweepT), fadeOut)
            }

            if (elapsedMs >= FLASH_MS) {
                val rotT = ((elapsedMs - FLASH_MS) / FLASH_DURATION_MS).coerceIn(0f, 1f)
                val colorOffset = easeOutCubic(rotT) * AMBIENT_ROTATIONS
                drawRotatingAmbientBand(canvas, rect, radius, colorOffset, flash, fadeOut)

                val t1 = ((elapsedMs - FLASH_MS) / 420f).coerceIn(0f, 1f)
                val e1 = easeOutCubic(t1)
                drawPerimeter(
                    canvas, rect, radius,
                    2f * density + e1 * 14f * density,
                    (3.0f - 0.8f * t1) * density,
                    ((1f - t1) * (1f - t1) * 210f * fadeOut).toInt().coerceIn(0, 255)
                )
                if (elapsedMs >= FLASH_MS + 60f) {
                    val t2 = ((elapsedMs - FLASH_MS - 60f) / 420f).coerceIn(0f, 1f)
                    val e2 = easeOutCubic(t2)
                    drawPerimeter(
                        canvas, rect, radius,
                        2f * density + e2 * 18f * density,
                        (2.6f - 0.7f * t2) * density,
                        ((1f - t2) * (1f - t2) * 140f * fadeOut).toInt().coerceIn(0, 255)
                    )
                }
            }
        } else {
            ringPaint.strokeWidth = 3f * density
            ringPaint.color = withAlpha(accentColor, (200f * fadeOut).toInt().coerceIn(0, 255))
            canvas.drawCircle(w / 2f, h * 0.46f, min(w, h) * 0.22f, ringPaint)
        }

        val cx = if (rect != null) (rect.left + rect.right) / 2f else w / 2f
        val iconCy = if (rect != null) rect.bottom + 46f * density else h * 0.58f
        drawSuccessIcons(canvas, cx, iconCy, elapsedMs, fadeOut)

        val textT = easeOutCubic((elapsedMs - FLASH_MS) / 220f)
        if (textT > 0f) {
            textPaint.textSize = 17f * resources.displayMetrics.scaledDensity
            textPaint.alpha = (235f * textT * fadeOut).toInt().coerceIn(0, 255)
            val amount = successAmount
            val label = if (amount.isNullOrBlank()) SUCCESS_TEXT else "$SUCCESS_TEXT $amount"
            val slide = (1f - textT) * 6f * density
            canvas.drawText(label, cx, iconCy + 46f * density + slide, textPaint)
        }
    }

    private fun drawRotatingAmbientBand(
        canvas: Canvas,
        rect: RectF,
        radius: Float,
        colorOffset: Float,
        intensity: Float,
        fadeOut: Float
    ) {
        if (intensity <= 0.01f || fadeOut <= 0.01f) return
        val left = rect.left
        val top = rect.top
        val right = rect.right
        val bottom = rect.bottom
        val r = radius.coerceAtMost(min(right - left, bottom - top) / 2f)
        cometPath.reset()
        cometPath.addRoundRect(left, top, right, bottom, r, r, Path.Direction.CW)
        ambientMeasure.setPath(cometPath, false)
        val len = ambientMeasure.length
        if (len <= 1f) return
        val n = AMBIENT_SEGMENTS
        for (i in 0..n) {
            val dist = (i.toFloat() / n) * len
            ambientMeasure.getPosTan(dist.coerceAtMost(len - 0.01f), ambientPos, null)
            ambientPoints[i * 2] = ambientPos[0]
            ambientPoints[i * 2 + 1] = ambientPos[1]
        }
        val glowAlpha = (115f * intensity * fadeOut).toInt().coerceIn(0, 255)
        val coreAlpha = (245f * intensity * fadeOut).toInt().coerceIn(0, 255)
        ambientGlowPaint.strokeWidth = (11f * density)
        ambientPaint.strokeWidth = (2.6f * density)
        for (layer in 0..1) {
            val paint = if (layer == 0) ambientGlowPaint else ambientPaint
            val alpha = if (layer == 0) glowAlpha else coreAlpha
            if (alpha <= 0) continue
            for (i in 0 until n) {
                val p0 = i.toFloat() / n
                val p1 = (i + 1).toFloat() / n
                val mid = (p0 + p1) * 0.5f
                val base = sampleAmbilight(mid - colorOffset)
                val color = if (layer == 0) boostAmbilight(base, 0.05f) else boostAmbilight(base, 0.32f)
                paint.color = withAlpha(color, alpha)
                val i0 = i * 2
                val i1 = (i + 1) * 2
                canvas.drawLine(
                    ambientPoints[i0], ambientPoints[i0 + 1],
                    ambientPoints[i1], ambientPoints[i1 + 1],
                    paint
                )
            }
        }
    }

    private fun sampleAmbilight(fraction: Float): Int {
        val size = edgeColors.size
        val f = ((fraction % 1f) + 1f) % 1f * size
        val i0 = f.toInt().coerceIn(0, size - 1)
        val i1 = (i0 + 1) % size
        val t = f - i0
        val a = edgeColors[i0]
        val b = edgeColors[i1]
        return Color.rgb(
            (Color.red(a) + (Color.red(b) - Color.red(a)) * t).toInt().coerceIn(0, 255),
            (Color.green(a) + (Color.green(b) - Color.green(a)) * t).toInt().coerceIn(0, 255),
            (Color.blue(a) + (Color.blue(b) - Color.blue(a)) * t).toInt().coerceIn(0, 255)
        )
    }

    private fun boostAmbilight(color: Int, whiteMix: Float): Int {
        Color.colorToHSV(color, ambientHsv)
        ambientHsv[1] = (ambientHsv[1] * 1.12f).coerceIn(0f, 1f)
        ambientHsv[2] = 1f
        val boosted = Color.HSVToColor(ambientHsv)
        if (whiteMix <= 0f) return boosted
        val r = (Color.red(boosted) * (1f - whiteMix) + 255f * whiteMix).toInt().coerceIn(0, 255)
        val g = (Color.green(boosted) * (1f - whiteMix) + 255f * whiteMix).toInt().coerceIn(0, 255)
        val b = (Color.blue(boosted) * (1f - whiteMix) + 255f * whiteMix).toInt().coerceIn(0, 255)
        return Color.rgb(r, g, b)
    }

    private fun drawSweepComet(
        canvas: Canvas,
        rect: RectF,
        radius: Float,
        expand: Float,
        progress: Float,
        fadeOut: Float
    ) {
        val left = rect.left - expand
        val top = rect.top - expand
        val right = rect.right + expand
        val bottom = rect.bottom + expand
        val r = radius + expand
        cometPath.reset()
        cometPath.addRoundRect(left, top, right, bottom, r, r, Path.Direction.CW)
        cometMeasure.setPath(cometPath, false)
        val len = cometMeasure.length
        if (len <= 1f) return
        val head = (progress * len).coerceIn(0f, len)
        val tail = (head - len * COMET_TAIL_FRACTION).coerceAtLeast(0f)
        if (head - tail < 1f) return
        cometSegPath.reset()
        cometMeasure.getSegment(tail, head, cometSegPath, true)

        val idx = ((progress % 1f + 1f) % 1f * edgeColors.size).toInt().coerceIn(0, edgeColors.size - 1)
        val local = edgeColors[idx]
        cometPaint.strokeWidth = 9f * density
        cometPaint.color = withAlpha(local, (90f * fadeOut).toInt().coerceIn(0, 255))
        canvas.drawPath(cometSegPath, cometPaint)
        cometPaint.strokeWidth = 3.2f * density
        cometPaint.color = Color.argb((235f * fadeOut).toInt().coerceIn(0, 255), 250, 253, 255)
        canvas.drawPath(cometSegPath, cometPaint)

        val pos = FloatArray(2)
        cometMeasure.getPosTan(head.coerceAtMost(len - 0.01f), pos, null)
        glowPaint.color = Color.argb((245f * fadeOut).toInt().coerceIn(0, 255), 250, 253, 255)
        canvas.drawCircle(pos[0], pos[1], 2.1f * density, glowPaint)
    }

    private fun drawSuccessIcons(
        canvas: Canvas,
        cx: Float,
        cy: Float,
        elapsedMs: Float,
        fadeOut: Float
    ) {
        if (elapsedMs < SUCCESS_G_MS) return

        val circleT = easeOutCubic((elapsedMs - SUCCESS_G_MS) / 180f)
        val popT = ((elapsedMs - SUCCESS_E_MS) / 240f).coerceIn(0f, 1f)
        val pop = if (elapsedMs >= SUCCESS_E_MS) 1f + 0.06f * sin(Math.PI.toFloat() * popT) else 1f
        val radius = 18f * density * (0.72f + 0.28f * circleT) * pop
        val alpha = (255f * circleT * fadeOut).toInt().coerceIn(0, 255)
        if (alpha <= 0) return

        glowPaint.color = withAlpha(accentColor, (18f * circleT * fadeOut).toInt().coerceIn(0, 255))
        canvas.drawCircle(cx, cy, radius, glowPaint)

        if (elapsedMs >= SUCCESS_E_MS) {
            val ringT = ((elapsedMs - SUCCESS_E_MS) / 420f).coerceIn(0f, 1f)
            val haloR = radius + (4f + easeOutCubic(ringT) * 14f) * density
            ringPaint.strokeWidth = 2f * density
            ringPaint.color = withAlpha(
                accentColor,
                ((1f - ringT) * (1f - ringT) * 150f * fadeOut).toInt().coerceIn(0, 255)
            )
            canvas.drawCircle(cx, cy, haloR, ringPaint)
        }

        // White circle + white checkmark for contrast.
        checkPaint.shader = null
        checkPaint.color = Color.argb(alpha, 245, 250, 255)
        checkPaint.strokeWidth = 2.6f * density
        canvas.drawCircle(cx, cy, radius, checkPaint)

        val ax = cx - 8.5f * density
        val ay = cy + 0.5f * density
        val bx = cx - 2.5f * density
        val by = cy + 6.5f * density
        val dx = cx + 9.5f * density
        val dy = cy - 6.5f * density
        val f1 = easeOutCubic((elapsedMs - SUCCESS_C_MS) / 90f)
        val f2 = easeOutCubic((elapsedMs - SUCCESS_E_MS) / 120f)
        checkPaint.color = Color.argb(
            (255f * fadeOut).toInt().coerceIn(0, 255),
            248,
            251,
            255
        )
        checkPaint.strokeWidth = 3.7f * density
        if (f1 > 0f) {
            canvas.drawLine(ax, ay, ax + (bx - ax) * f1, ay + (by - ay) * f1, checkPaint)
        }
        if (f2 > 0f) {
            canvas.drawLine(bx, by, bx + (dx - bx) * f2, by + (dy - by) * f2, checkPaint)
        }

        drawSuccessSparkles(canvas, cx, cy, elapsedMs, fadeOut)
        checkPaint.shader = null
    }

    private fun drawSuccessSparkles(
        canvas: Canvas,
        cx: Float,
        cy: Float,
        elapsedMs: Float,
        fadeOut: Float
    ) {
        val palette = intArrayOf(accentColor, borderColor, haloColor)
        for (i in 0 until SPARKLE_DX.size) {
            val t = ((elapsedMs - (SUCCESS_SPARKLE_MS + i * 45f)) / 300f).coerceIn(0f, 1f)
            if (t <= 0f || t >= 1f) continue
            val appear = easeOutCubic((t / 0.25f).coerceIn(0f, 1f))
            val fade = (1f - t) * (1f - t)
            val alpha = (230f * appear * fade * fadeOut).toInt().coerceIn(0, 255)
            if (alpha <= 0) continue
            val px = cx + SPARKLE_DX[i] * 26f * density
            val py = cy + SPARKLE_DY[i] * 20f * density
            val size = (2.0f + 2.6f * appear) * density
            val color = palette[i % palette.size]
            sparklePaint.strokeWidth = 1.6f * density
            sparklePaint.color = withAlpha(color, alpha)
            canvas.drawLine(px - size, py, px + size, py, sparklePaint)
            canvas.drawLine(px, py - size, px, py + size, sparklePaint)
            glowPaint.color = withAlpha(color, alpha)
            canvas.drawCircle(px, py, 1.1f * density, glowPaint)
        }
    }

    private fun drawHintArea(canvas: Canvas, w: Float, h: Float, rect: RectF?) {
        val cx = if (rect != null) (rect.left + rect.right) / 2f else w / 2f
        val iconCy = if (rect != null) rect.bottom + 46f * density else h * 0.58f
        drawTapIcons(canvas, cx, iconCy)

        // Static label under the animated icon.
        textPaint.textSize = 17f * resources.displayMetrics.scaledDensity
        textPaint.alpha = 235
        canvas.drawText(HINT_TEXT, cx, iconCy + 46f * density, textPaint)
    }

    private fun drawTapIcons(canvas: Canvas, cx: Float, cy: Float) {
        val pulsePhase = phase * 2f * Math.PI.toFloat()
        val pulse = sin(pulsePhase)
        val birth = waveBirthGlow()
        val phoneCx = cx - 26f * density + pulse * 1.5f * density
        val phoneW = 20f * density
        val phoneH = 34f * density
        val phoneR = 5f * density

        // Phone glyph.
        ringPaint.strokeWidth = 2.2f * density
        ringPaint.color = Color.argb(235, 225, 242, 255)
        tmpRect.set(phoneCx - phoneW / 2f, cy - phoneH / 2f, phoneCx + phoneW / 2f, cy + phoneH / 2f)
        canvas.drawRoundRect(tmpRect, phoneR, phoneR, ringPaint)

        ringPaint.strokeWidth = 1.8f * density
        ringPaint.color = Color.argb(205, 225, 242, 255)
        canvas.drawLine(
            phoneCx - 3f * density,
            cy - phoneH / 2f + 4.5f * density,
            phoneCx + 3f * density,
            cy - phoneH / 2f + 4.5f * density,
            ringPaint
        )
        glowPaint.color = Color.argb(230, 225, 242, 255)
        canvas.drawCircle(phoneCx, cy + phoneH / 2f - 4.5f * density, 1.4f * density, glowPaint)

        // Contactless waves radiating from the phone toward the reader,
        // using the exact same birth/easing/fade curve as the card rings.
        for (i in 0 until RING_COUNT) {
            val raw = wavePhase(i)
            val t = easedOut(raw)
            val radius = (14f + t * 17f) * density
            val alpha = ((1f - raw) * (1f - raw) * 230f).toInt()
            ringPaint.strokeWidth = (2.6f - 0.6f * raw) * density
            ringPaint.color = withAlpha(accentColor, alpha)
            tmpRect.set(phoneCx - radius, cy - radius, phoneCx + radius, cy + radius)
            canvas.drawArc(tmpRect, -40f, 80f, false, ringPaint)
        }

        // Reader lights up when a wave arrives at it, and softly breathes otherwise.
        val arrival = waveArrivalGlow()
        val readerAlpha = (165f + 35f * birth + 70f * arrival).toInt().coerceIn(0, 255)
        val readerCx = cx + 34f * density
        val readerW = 20f * density
        val readerH = 26f * density
        val readerR = 4f * density
        if (arrival > 0.01f) {
            ringPaint.strokeWidth = (7f + 2f * arrival) * density
            ringPaint.color = withAlpha(haloColor, (70f * arrival).toInt().coerceIn(0, 255))
            tmpRect.set(
                readerCx - readerW / 2f,
                cy - readerH / 2f,
                readerCx + readerW / 2f,
                cy + readerH / 2f
            )
            canvas.drawRoundRect(tmpRect, readerR, readerR, ringPaint)
        }
        ringPaint.strokeWidth = (2.2f + 0.6f * arrival) * density
        ringPaint.color = Color.argb(readerAlpha, 225, 242, 255)
        tmpRect.set(
            readerCx - readerW / 2f,
            cy - readerH / 2f,
            readerCx + readerW / 2f,
            cy + readerH / 2f
        )
        canvas.drawRoundRect(tmpRect, readerR, readerR, ringPaint)

        ringPaint.strokeWidth = 1.8f * density
        ringPaint.color = Color.argb(170, 225, 242, 255)
        tmpRect.set(
            readerCx - readerW / 2f + 4f * density,
            cy - readerH / 2f + 4f * density,
            readerCx + readerW / 2f - 4f * density,
            cy - readerH / 2f + 9f * density
        )
        canvas.drawRoundRect(tmpRect, 2f * density, 2f * density, ringPaint)
    }

    private fun waveArrivalGlow(): Float {
        var result = 0f
        for (i in 0 until RING_COUNT) {
            val raw = wavePhase(i)
            val d = (raw - ARRIVAL_PHASE) / 0.14f
            val g = exp(-(d * d))
            result = max(result, g)
        }
        return result
    }

    // Shared wave timing so card rings and phone arcs are born/fade together.
    private fun wavePhase(index: Int): Float = (phase + index.toFloat() / RING_COUNT) % 1f

    private fun easedOut(t: Float): Float = 1f - (1f - t) * (1f - t)

    private fun waveBirthGlow(): Float = 0.5f + 0.5f * cos(phase * 2f * Math.PI.toFloat() * RING_COUNT)

    private fun drawCardPulse(canvas: Canvas, rect: RectF) {
        val radius = cardCornerRadius
        val maxExpand = CARD_MAX_EXPAND_DP * density
        val birth = waveBirthGlow()

        // Soft ambilight halo hugging the card border; brightens as each wave is born.
        drawPerimeter(canvas, rect, radius, 0f, 10f * density, (18 + 22 * birth).toInt())

        // Expanding rounded outlines echoing the card shape.
        for (i in 0 until RING_COUNT) {
            val raw = wavePhase(i)
            val t = easedOut(raw)
            val expand = 2f * density + t * maxExpand
            val alpha = ((1f - raw) * (1f - raw) * 220f).toInt()
            drawPerimeter(canvas, rect, radius, expand, (3.2f - 0.8f * raw) * density, alpha)
        }

        // Steady bright outline right on the card edge; flashes on wave births.
        drawPerimeter(canvas, rect, radius, 0f, 2.5f * density, (130 + 90 * birth).toInt())
    }

    private fun drawPerimeter(
        canvas: Canvas,
        rect: RectF,
        radius: Float,
        expand: Float,
        strokeWidth: Float,
        alpha: Int
    ) {
        if (alpha <= 2) return
        val left = rect.left - expand
        val top = rect.top - expand
        val right = rect.right + expand
        val bottom = rect.bottom + expand
        val w = right - left
        val h = bottom - top
        val r = (radius + expand).coerceAtMost(min(w, h) / 2f)
        val straightW = (w - 2f * r).coerceAtLeast(0f)
        val straightH = (h - 2f * r).coerceAtLeast(0f)
        val arcLen = (Math.PI.toFloat() / 2f) * r
        val totalLen = 2f * straightW + 2f * straightH + 4f * arcLen
        if (totalLen <= 0f) return

        edgePaint.strokeWidth = strokeWidth
        edgePaint.strokeCap = Paint.Cap.BUTT

        // Top edge: left -> right.
        drawGradientLine(canvas, topShader, left + r, top, right - r, top, alpha)
        drawCornerArc(canvas, right - 2f * r, top, right, top + 2f * r, -90f, cornerTR, alpha)

        // Right edge: top -> bottom.
        drawGradientLine(canvas, rightShader, right, top + r, right, bottom - r, alpha)
        drawCornerArc(canvas, right - 2f * r, bottom - 2f * r, right, bottom, 0f, cornerBR, alpha)

        // Bottom edge: right -> left.
        drawGradientLine(canvas, bottomShader, right - r, bottom, left + r, bottom, alpha)
        drawCornerArc(canvas, left, bottom - 2f * r, left + 2f * r, bottom, 90f, cornerBL, alpha)

        // Left edge: bottom -> top.
        drawGradientLine(canvas, leftShader, left, bottom - r, left, top + r, alpha)
        drawCornerArc(canvas, left, top, left + 2f * r, top + 2f * r, 180f, cornerTL, alpha)
    }

    private fun drawGradientLine(
        canvas: Canvas,
        shader: LinearGradient?,
        x0: Float,
        y0: Float,
        x1: Float,
        y1: Float,
        alpha: Int
    ) {
        if (shader == null) return
        if (!applySpanMatrix(shader, x0, y0, x1, y1)) return
        edgePaint.shader = shader
        edgePaint.alpha = alpha.coerceIn(0, 255)
        canvas.drawLine(x0, y0, x1, y1, edgePaint)
    }

    private fun applySpanMatrix(shader: LinearGradient, x0: Float, y0: Float, x1: Float, y1: Float): Boolean {
        val dx = x1 - x0
        val dy = y1 - y0
        val len = Math.hypot(dx.toDouble(), dy.toDouble()).toFloat()
        if (len < 0.01f) return false
        shaderMatrix.reset()
        shaderMatrix.setScale(len, 1f)
        shaderMatrix.postRotate(Math.toDegrees(Math.atan2(dy.toDouble(), dx.toDouble())).toFloat())
        shaderMatrix.postTranslate(x0, y0)
        shader.setLocalMatrix(shaderMatrix)
        return true
    }

    private fun drawCornerArc(
        canvas: Canvas,
        l: Float,
        t: Float,
        r: Float,
        b: Float,
        startAngle: Float,
        color: Int,
        alpha: Int
    ) {
        tmpRect.set(l, t, r, b)
        edgePaint.shader = null
        edgePaint.color = withAlpha(color, alpha)
        canvas.drawArc(tmpRect, startAngle, 90f, false, edgePaint)
    }

    private fun drawCirclePulse(canvas: Canvas, w: Float, h: Float) {
        val cx = w / 2f
        val cy = h * 0.46f
        val minDim = min(w, h)
        val inner = minDim * 0.13f
        val outer = minDim * 0.48f

        val pulse = 0.5f + 0.5f * sin(phase * 2f * Math.PI.toFloat())
        glowPaint.color = withAlpha(haloColor, (26 + 34 * pulse).toInt())
        canvas.drawCircle(cx, cy, inner * 1.15f, glowPaint)

        for (i in 0 until RING_COUNT) {
            val t = (phase + i.toFloat() / RING_COUNT) % 1f
            val radius = inner + t * (outer - inner)
            val alpha = ((1f - t) * (1f - t) * 190f).toInt()
            ringPaint.strokeWidth = 3f * density
            ringPaint.color = withAlpha(accentColor, alpha)
            canvas.drawCircle(cx, cy, radius, ringPaint)
        }
    }

    companion object {
        private const val RING_CYCLE_MS = 1500L
        private const val RING_COUNT = 3
        private const val CARD_CORNER_RADIUS_DP = 20f
        private const val CARD_MAX_EXPAND_DP = 10f
        private const val HINT_TEXT = "Bring your phone closer"
        private const val ARRIVAL_PHASE = 0.72f
        private const val PALETTE_SAMPLE_SIZE = 64
        private const val EDGE_SAMPLES_PER_SIDE = 24
        private const val EDGE_SAMPLE_COUNT = EDGE_SAMPLES_PER_SIDE * 4
        private const val MODE_PAYING = 0
        private const val MODE_SUCCESS = 1
        private const val SUCCESS_TEXT = "Paid"
        private const val SUCCESS_G_MS = 70f
        private const val SUCCESS_C_MS = 140f
        private const val SUCCESS_E_MS = 210f
        private const val SUCCESS_SPARKLE_MS = 215f
        private const val SUCCESS_INHALE_MS = 210f
        private const val SWEEP_START_MS = 210f
        private const val SWEEP_DURATION_MS = 520f
        private const val FLASH_MS = 730f
        private const val FLASH_DURATION_MS = 420f
        private const val SUCCESS_FADE_START_MS = 1180f
        private const val SUCCESS_FADE_MS = 260f
        private const val COMET_TAIL_FRACTION = 0.16f
        private const val AMBIENT_SEGMENTS = 72
        private const val AMBIENT_ROTATIONS = 1.25f
        private val SPARKLE_DX = floatArrayOf(-1.0f, 1.1f, 0.9f)
        private val SPARKLE_DY = floatArrayOf(-0.9f, -0.8f, 1.0f)
        private const val LOG_TAG = "WalletHush"
    }
}
