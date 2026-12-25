package com.puhboo.mipayhce.xposed.wallethush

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
import android.graphics.PorterDuff
import android.graphics.PorterDuffXfermode
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.SweepGradient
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
    private val checkPath = Path()
    private val iconClipPath = Path()
    private val shieldPath = Path()
    private val checkMeasure = PathMeasure()
    private val ambientHsv = FloatArray(3)
    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        textAlign = Paint.Align.CENTER
        color = Color.argb(235, 235, 246, 255)
        setShadowLayer(5f * density, 0f, 1.5f * density, Color.argb(110, 0, 0, 0))
    }
    private val amountPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        typeface = Typeface.create("sans-serif", Typeface.BOLD)
        textAlign = Paint.Align.CENTER
        color = Color.argb(255, 250, 253, 255)
        setShadowLayer(5f * density, 0f, 1.5f * density, Color.argb(110, 0, 0, 0))
    }
    private val detailPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        typeface = Typeface.create("sans-serif", Typeface.NORMAL)
        textAlign = Paint.Align.CENTER
        color = Color.argb(255, 255, 200, 188)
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
    private val sweepMatrix = Matrix()
    private val layerBounds = RectF()
    private val maskPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        xfermode = PorterDuffXfermode(PorterDuff.Mode.DST_IN)
    }
    private var ambientGlowGradient: SweepGradient? = null
    private var ambientCoreGradient: SweepGradient? = null
    private var ambientTrailMask: SweepGradient? = null
    private var ambientHeadMask: SweepGradient? = null
    private var connectingTrailMask: SweepGradient? = null
    private var readingTrailMask: SweepGradient? = null
    private var processingTrailMask: SweepGradient? = null
    private var authorizingTrailMask: SweepGradient? = null
    private var orbitGradient: SweepGradient? = null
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
    private var idleStartMs = 0L
    private var payingStartMs = 0L
    private var payingStage = STAGE_CONNECTING
    private var maxStageReached = STAGE_CONNECTING
    private var stageStartMs = 0L
    private var orbitProgress = 0f
    private var orbitLastUpdateMs = 0L
    private var orbitLapMs = 0f
    private var successStartMs = 0L
    private var successAmount: String? = null
    private var successBeatStage = 0
    private var successBeatStartMs = 0L
    private var failureStartMs = 0L
    private var failureTitle: String = ""
    private var failureDetail: String? = null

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
        rebuildSweepGradients()
    }

    private fun rebuildSweepGradients() {
        val n = EDGE_SAMPLE_COUNT
        // Success outline: full card perimeter rendered from the card's edge ambilight colors.
        val glowColors = IntArray(n + 1) { i ->
            withAlpha(boostAmbilight(edgeColors[i % n], 0.02f), 255)
        }
        val coreColors = IntArray(n + 1) { i ->
            withAlpha(boostAmbilight(edgeColors[i % n], 0.18f), 255)
        }
        ambientGlowGradient = SweepGradient(0f, 0f, glowColors, null)
        ambientCoreGradient = SweepGradient(0f, 0f, coreColors, null)
        // Rotating masks: a long colour trail behind the head, plus a short white-hot head.
        fun alphaMask(stops: FloatArray, alphas: IntArray): SweepGradient {
            val colors = IntArray(alphas.size) { i -> Color.argb(alphas[i].coerceIn(0, 255), 255, 255, 255) }
            return SweepGradient(0f, 0f, colors, stops)
        }
        ambientTrailMask = alphaMask(
            floatArrayOf(0f, 0.26f, 0.50f, 0.70f, HEAD_POSITION, 0.86f, 1f),
            intArrayOf(0, 0, 56, 180, 255, 0, 0)
        )
        fun stageTrailMask(length: Float): SweepGradient {
            val start = (HEAD_POSITION - length).coerceAtLeast(0f)
            return alphaMask(
                floatArrayOf(
                    0f,
                    start,
                    start + length * 0.35f,
                    start + length * 0.75f,
                    HEAD_POSITION,
                    HEAD_POSITION + 0.06f,
                    1f
                ),
                intArrayOf(0, 0, 60, 170, 255, 0, 0)
            )
        }
        connectingTrailMask = stageTrailMask(0.18f)
        readingTrailMask = stageTrailMask(0.30f)
        processingTrailMask = stageTrailMask(0.52f)
        authorizingTrailMask = stageTrailMask(0.74f)
        ambientHeadMask = alphaMask(
            floatArrayOf(0f, 0.60f, 0.72f, HEAD_POSITION, 0.86f, 1f),
            intArrayOf(0, 0, 96, 255, 0, 0)
        )
        val accent = accentColor
        val orbitColors = intArrayOf(
            withAlpha(accent, 0),
            withAlpha(accent, 0),
            withAlpha(accent, 190),
            Color.argb(255, 250, 253, 255),
            withAlpha(accent, 190),
            withAlpha(accent, 0)
        )
        orbitGradient = SweepGradient(0f, 0f, orbitColors, ORBIT_POSITIONS)
    }

    private fun blend(a: Int, b: Int): Int {
        return Color.rgb(
            (Color.red(a) + Color.red(b)) / 2,
            (Color.green(a) + Color.green(b)) / 2,
            (Color.blue(a) + Color.blue(b)) / 2
        )
    }

    private fun mixColor(a: Int, b: Int, t: Float): Int {
        val f = t.coerceIn(0f, 1f)
        return Color.rgb(
            (Color.red(a) + (Color.red(b) - Color.red(a)) * f).toInt(),
            (Color.green(a) + (Color.green(b) - Color.green(a)) * f).toInt(),
            (Color.blue(a) + (Color.blue(b) - Color.blue(a)) * f).toInt()
        )
    }

    private fun withAlpha(color: Int, alpha: Int): Int {
        return Color.argb(alpha.coerceIn(0, 255), Color.red(color), Color.green(color), Color.blue(color))
    }

    fun isIdle(): Boolean = mode == MODE_IDLE

    fun isPaying(): Boolean = mode == MODE_PAYING

    fun showIdle() {
        mode = MODE_IDLE
        idleStartMs = SystemClock.uptimeMillis()
        resetOrbit(idleStartMs)
        payingStartMs = 0L
        payingStage = STAGE_CONNECTING
        maxStageReached = STAGE_CONNECTING
        successStartMs = 0L
        successAmount = null
        successBeatStage = 0
        successBeatStartMs = 0L
        failureStartMs = 0L
        failureTitle = ""
        failureDetail = null
        if (animator?.isRunning != true) startAnimator()
        invalidate()
    }

    fun showStage(stageName: String) {
        val stage = when (stageName.lowercase()) {
            "reading" -> STAGE_READING
            "processing" -> STAGE_PROCESSING
            "authorizing" -> STAGE_AUTHORIZING
            else -> STAGE_CONNECTING
        }
        if (mode == MODE_PAYING && payingStage == stage && stageStartMs != 0L) return
        val wasPaying = mode == MODE_PAYING && payingStartMs != 0L && stageStartMs != 0L
        val now = SystemClock.uptimeMillis()
        mode = MODE_PAYING
        payingStage = stage
        if (stage > maxStageReached) maxStageReached = stage
        stageStartMs = now
        if (payingStartMs == 0L) payingStartMs = now
        if (!wasPaying) resetOrbit(now)
        idleStartMs = 0L
        successStartMs = 0L
        successAmount = null
        successBeatStage = 0
        successBeatStartMs = 0L
        failureStartMs = 0L
        failureTitle = ""
        failureDetail = null
        if (animator?.isRunning != true) startAnimator()
        invalidate()
    }

    fun start() {
        val now = SystemClock.uptimeMillis()
        mode = MODE_PAYING
        payingStartMs = now
        payingStage = STAGE_CONNECTING
        maxStageReached = STAGE_CONNECTING
        stageStartMs = now
        resetOrbit(now)
        idleStartMs = 0L
        successStartMs = 0L
        successAmount = null
        successBeatStage = 0
        successBeatStartMs = 0L
        failureStartMs = 0L
        failureTitle = ""
        failureDetail = null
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
        idleStartMs = 0L
        successStartMs = SystemClock.uptimeMillis()
        successAmount = amountText?.trim()?.takeIf { it.isNotEmpty() }
        successBeatStage = 0
        successBeatStartMs = 0L
        maxStageReached = STAGE_CONNECTING
        failureStartMs = 0L
        failureTitle = ""
        failureDetail = null
        if (animator?.isRunning != true) startAnimator()
        invalidate()
    }

    fun showSuccessStageBeat(stageName: String) {
        if (mode != MODE_SUCCESS) return
        val stage = when (stageName.lowercase()) {
            "reading" -> STAGE_READING
            "processing" -> STAGE_PROCESSING
            "authorizing" -> STAGE_AUTHORIZING
            else -> return
        }
        successBeatStage = stage
        successBeatStartMs = SystemClock.uptimeMillis()
        if (animator?.isRunning != true) startAnimator()
        invalidate()
    }

    fun showFailure(title: String, detail: String?) {
        mode = MODE_FAILURE
        idleStartMs = 0L
        failureStartMs = SystemClock.uptimeMillis()
        failureTitle = title
        failureDetail = detail?.trim()?.takeIf { it.isNotEmpty() }
        successStartMs = 0L
        successAmount = null
        successBeatStage = 0
        successBeatStartMs = 0L
        maxStageReached = STAGE_CONNECTING
        if (animator?.isRunning != true) startAnimator()
        invalidate()
    }

    fun stop() {
        try {
            animator?.cancel()
        } catch (_: Throwable) {
        }
        animator = null
        phase = 0f
        mode = MODE_PAYING
        idleStartMs = 0L
        payingStartMs = 0L
        payingStage = STAGE_CONNECTING
        maxStageReached = STAGE_CONNECTING
        stageStartMs = 0L
        orbitProgress = 0f
        orbitLastUpdateMs = 0L
        orbitLapMs = 0f
        successStartMs = 0L
        successAmount = null
        successBeatStage = 0
        successBeatStartMs = 0L
        failureStartMs = 0L
        failureTitle = ""
        failureDetail = null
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
        if (mode == MODE_IDLE) {
            drawIdleState(canvas, rect)
        } else if (mode == MODE_SUCCESS) {
            drawSuccessState(canvas, w, h, rect)
        } else if (mode == MODE_FAILURE) {
            drawFailureState(canvas, w, h, rect)
        } else if (rect != null && rect.width() > 1f && rect.height() > 1f) {
            drawPayingState(canvas, w, h, rect)
        }
    }

    private fun drawPayingState(canvas: Canvas, w: Float, h: Float, rect: RectF) {
        val elapsed = if (stageStartMs == 0L) {
            0L
        } else {
            (SystemClock.uptimeMillis() - stageStartMs).coerceAtLeast(0L)
        }
        drawCumulativePaying(canvas, rect)
        drawStageTransitionFlash(canvas, rect, elapsed)
        drawHintArea(canvas, w, h, rect, stageLabel(payingStage), elapsed)
    }

    private fun stageLabel(stage: Int): String = when (stage) {
        STAGE_READING -> "Reading card"
        STAGE_PROCESSING -> "Processing payment"
        STAGE_AUTHORIZING -> "Authorizing payment"
        else -> "Connecting"
    }

    private fun resetOrbit(nowMs: Long) {
        orbitProgress = 0f
        orbitLastUpdateMs = nowMs
        orbitLapMs = ORBIT_CYCLE_MS.toFloat()
    }

    // Integrates the head position across stage changes so the line never jumps
    // when the lap speed changes; each stage only alters the speed/trail.
    private fun orbitHeadFraction(lapMs: Long): Float {
        val now = SystemClock.uptimeMillis()
        val last = orbitLastUpdateMs
        if (last == 0L) {
            orbitLastUpdateMs = now
            orbitLapMs = lapMs.toFloat().coerceAtLeast(1f)
            return orbitProgress
        }
        val dt = (now - last).coerceIn(0L, MAX_ORBIT_FRAME_DT_MS)
        if (dt > 0L && orbitLapMs > 0f) {
            orbitProgress = (orbitProgress + dt / orbitLapMs) % 1f
        }
        orbitLastUpdateMs = now
        orbitLapMs = lapMs.toFloat().coerceAtLeast(1f)
        return orbitProgress
    }

    private fun lapMsForLevel(level: Int): Long = when (level) {
        STAGE_READING -> READING_LAP_MS
        STAGE_PROCESSING -> PROCESSING_LAP_MS
        STAGE_AUTHORIZING -> AUTHORIZING_LAP_MS
        else -> ORBIT_CYCLE_MS
    }

    private fun drawPayingBloom(canvas: Canvas, rect: RectF, radius: Float, strength: Float) {
        drawPerimeter(canvas, rect, radius, 0f, 20f * density, (14f * strength).toInt().coerceIn(0, 255))
        drawPerimeter(canvas, rect, radius, 0f, 8f * density, (34f * strength).toInt().coerceIn(0, 255))
        drawPerimeter(canvas, rect, radius, 0f, 3f * density, (80f * strength).toInt().coerceIn(0, 255))
    }

    // Each stage leaves a layer behind instead of replacing the previous look:
    // bloom grows, the ambilight trail gets longer, and another ripple ring appears.
    // Authorizing adds a white-hot rim before the success flash takes over.
    private fun drawCumulativePaying(canvas: Canvas, rect: RectF) {
        val level = maxStageReached.coerceIn(STAGE_CONNECTING, STAGE_AUTHORIZING)
        val radius = cardCornerRadius
        val birth = waveBirthGlow()

        drawPayingBloom(canvas, rect, radius, 0.88f + 0.09f * level + 0.16f * birth)

        val trailMask = when (level) {
            STAGE_CONNECTING -> connectingTrailMask
            STAGE_READING -> readingTrailMask
            STAGE_PROCESSING -> processingTrailMask
            else -> authorizingTrailMask
        }
        val trailIntensity = when (level) {
            STAGE_CONNECTING -> 0.62f
            STAGE_READING -> 0.70f
            STAGE_PROCESSING -> 0.78f
            else -> 0.88f
        }
        drawSuccessTrail(
            canvas,
            rect,
            radius,
            colorOffset = orbitHeadFraction(lapMsForLevel(level)),
            intensity = trailIntensity,
            fadeOut = 1f,
            trailMask = trailMask
        )

        val ringCount = level
        for (i in 0 until ringCount) {
            val raw = (phase + i.toFloat() / ringCount) % 1f
            val t = easeOutQuint(raw)
            val expand = 2f * density + t * CARD_MAX_EXPAND_DP * density
            val alpha = ((1f - raw) * (1f - raw) * (108f + 14f * level)).toInt().coerceIn(0, 255)
            drawPerimeter(canvas, rect, radius, expand, (2.5f - 0.5f * raw) * density, alpha)
        }

        drawPerimeter(
            canvas, rect, radius,
            0f,
            (2.0f + 0.12f * level) * density,
            (118 + 18 * level + 42 * birth).toInt().coerceIn(0, 255)
        )
        if (level >= STAGE_AUTHORIZING) {
            drawWhitePerimeter(
                canvas, rect, radius,
                0f,
                (1.5f + 0.35f * birth) * density,
                (54 + 46 * birth).toInt().coerceIn(0, 255)
            )
        }
    }

    private fun drawStageTransitionFlash(canvas: Canvas, rect: RectF, elapsedMs: Long) {
        if (elapsedMs >= STAGE_FLASH_MS) return
        val t = (elapsedMs.toFloat() / STAGE_FLASH_MS.toFloat()).coerceIn(0f, 1f)
        val e = easeOutCubic(t)
        drawWhitePerimeter(
            canvas, rect, cardCornerRadius,
            2f * density + e * 8f * density,
            (2.6f - 0.7f * t) * density,
            ((1f - t) * (1f - t) * 120f).toInt().coerceIn(0, 255)
        )
    }

    private fun drawIdleState(canvas: Canvas, rect: RectF?) {
        if (rect == null || rect.width() <= 1f || rect.height() <= 1f) return
        val radius = cardCornerRadius
        val elapsed = if (idleStartMs == 0L) {
            0L
        } else {
            (SystemClock.uptimeMillis() - idleStartMs).coerceAtLeast(0L)
        }
        val breathPhase = (elapsed % IDLE_BREATH_MS).toFloat() / IDLE_BREATH_MS
        val breath = 0.5f + 0.5f * sin(breathPhase * 2f * Math.PI.toFloat())

        // Calm ambilight bloom hugging the card edge; no white, no expanding rings.
        drawPerimeter(canvas, rect, radius, 0f, 24f * density, (12f + 8f * breath).toInt())
        drawPerimeter(canvas, rect, radius, 0f, 10f * density, (24f + 14f * breath).toInt())
        drawPerimeter(canvas, rect, radius, 0f, 4f * density, (52f + 24f * breath).toInt())
        drawPerimeter(canvas, rect, radius, 0f, 1.6f * density, (95f + 35f * breath).toInt())

        // Slow ambilight highlight travelling around the card; no white-hot head.
        val sweepPhase = (elapsed % IDLE_SWEEP_LAP_MS).toFloat() / IDLE_SWEEP_LAP_MS
        drawIdleAmbilightSweep(canvas, rect, radius, sweepPhase, 0.72f + 0.28f * breath)
    }

    private fun drawIdleAmbilightSweep(
        canvas: Canvas,
        rect: RectF,
        radius: Float,
        colorOffset: Float,
        strength: Float
    ) {
        val r = radius.coerceAtMost(min(rect.right - rect.left, rect.bottom - rect.top) / 2f)
        cometPath.reset()
        cometPath.addRoundRect(rect, r, r, Path.Direction.CW)
        val cx = (rect.left + rect.right) / 2f
        val cy = (rect.top + rect.bottom) / 2f
        val pad = 16f * density
        layerBounds.set(rect.left - pad, rect.top - pad, rect.right + pad, rect.bottom + pad)
        val trailRotation = -135f + colorOffset * 360f - HEAD_POSITION * 360f

        val layer = canvas.saveLayer(layerBounds, null)
        sweepMatrix.reset()
        sweepMatrix.setRotate(-135f)
        sweepMatrix.postTranslate(cx, cy)
        ambientGlowGradient?.let { gradient ->
            gradient.setLocalMatrix(sweepMatrix)
            ambientGlowPaint.shader = gradient
            ambientGlowPaint.strokeWidth = 12f * density
            ambientGlowPaint.alpha = (90f * strength).toInt().coerceIn(0, 255)
            canvas.drawPath(cometPath, ambientGlowPaint)
            ambientGlowPaint.shader = null
        }
        ambientCoreGradient?.let { gradient ->
            gradient.setLocalMatrix(sweepMatrix)
            ambientPaint.shader = gradient
            ambientPaint.strokeWidth = 2.6f * density
            ambientPaint.alpha = (185f * strength).toInt().coerceIn(0, 255)
            canvas.drawPath(cometPath, ambientPaint)
            ambientPaint.shader = null
        }
        ambientTrailMask?.let { mask ->
            sweepMatrix.reset()
            sweepMatrix.setRotate(trailRotation)
            sweepMatrix.postTranslate(cx, cy)
            mask.setLocalMatrix(sweepMatrix)
            maskPaint.shader = mask
            maskPaint.alpha = 255
            canvas.drawRect(layerBounds, maskPaint)
            maskPaint.shader = null
        }
        canvas.restoreToCount(layer)
    }

    private fun easeOutCubic(t: Float): Float {
        val c = 1f - t.coerceIn(0f, 1f)
        return 1f - c * c * c
    }

    private fun easeOutQuint(t: Float): Float {
        val c = 1f - t.coerceIn(0f, 1f)
        return 1f - c * c * c * c * c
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
        // Smooth bell-shaped pulse that cross-fades the halo into the rotating ambilight band.
        val flashPulse = if (elapsedMs >= FLASH_MS) {
            sin(Math.PI.toFloat() * flashT).coerceIn(0f, 1f)
        } else {
            0f
        }

        if (rect != null && rect.width() > 1f && rect.height() > 1f) {
            val radius = cardCornerRadius
            // A line travels around the card: white-hot at the front, rolling off into the
            // card's ambilight colours along its trailing tail. One lap completes at the flash.
            val spinOffset = orbitHeadFraction(SUCCESS_SPIN_LAP_MS.toLong())
            val beatElapsed = if (successBeatStage != 0 && successBeatStartMs != 0L) {
                (SystemClock.uptimeMillis() - successBeatStartMs).coerceAtLeast(0L).toFloat()
            } else {
                Float.MAX_VALUE
            }
            val beatT = (beatElapsed / SUCCESS_BEAT_MS).coerceIn(0f, 1f)
            val beatActive = successBeatStage != 0 && beatT < 1f && elapsedMs < FLASH_MS
            val beatPulse = if (beatActive) {
                sin(Math.PI.toFloat() * beatT).coerceIn(0f, 1f)
            } else {
                0f
            }
            val trailIntensity = (0.78f * inhale + 0.45f * flashPulse + 0.20f * beatPulse).coerceAtMost(1f)
            drawSuccessTrail(canvas, rect, radius, spinOffset, trailIntensity, fadeOut)

            if (beatActive) {
                val e = easeOutCubic(beatT)
                val strength = when (successBeatStage) {
                    STAGE_READING -> 85f
                    STAGE_PROCESSING -> 120f
                    STAGE_AUTHORIZING -> 155f
                    else -> 0f
                }
                drawWhitePerimeter(
                    canvas, rect, radius,
                    2f * density + e * 8f * density,
                    (2.2f - 0.6f * beatT) * density,
                    ((1f - beatT) * (1f - beatT) * strength * fadeOut).toInt().coerceIn(0, 255)
                )
            }

            if (elapsedMs >= FLASH_MS) {
                val t1 = ((elapsedMs - FLASH_MS) / 420f).coerceIn(0f, 1f)
                val e1 = easeOutCubic(t1)
                drawWhitePerimeter(
                    canvas, rect, radius,
                    2f * density + e1 * 14f * density,
                    (3.0f - 0.8f * t1) * density,
                    ((1f - t1) * (1f - t1) * 210f * fadeOut).toInt().coerceIn(0, 255)
                )
                if (elapsedMs >= FLASH_MS + 60f) {
                    val t2 = ((elapsedMs - FLASH_MS - 60f) / 420f).coerceIn(0f, 1f)
                    val e2 = easeOutCubic(t2)
                    drawWhitePerimeter(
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
            val slide = (1f - textT) * 8f * density
            val baselineY = iconCy + 48f * density + slide
            val amount = successAmount?.trim()?.takeIf { it.isNotEmpty() }
            val scaled = resources.displayMetrics.scaledDensity
            val paidSize = (if (amount == null) 19f else 16f) * scaled
            val amountSize = 19f * scaled
            textPaint.textSize = paidSize
            textPaint.letterSpacing = 0.01f
            textPaint.color = Color.rgb(235, 246, 255)
            textPaint.alpha = (225f * textT * fadeOut).toInt().coerceIn(0, 255)
            amountPaint.textSize = amountSize
            amountPaint.letterSpacing = 0f
            amountPaint.color = Color.rgb(250, 253, 255)
            amountPaint.alpha = (255f * textT * fadeOut).toInt().coerceIn(0, 255)
            val gap = if (amount == null) 0f else 5f * density
            val paidW = textPaint.measureText(SUCCESS_TEXT)
            val amountW = if (amount == null) 0f else amountPaint.measureText(amount)
            val totalW = paidW + gap + amountW
            val startX = cx - totalW / 2f
            if (amount == null) {
                amountPaint.textSize = paidSize
                canvas.drawText(SUCCESS_TEXT, cx, baselineY, amountPaint)
            } else {
                canvas.drawText(SUCCESS_TEXT, startX + paidW / 2f, baselineY, textPaint)
                canvas.drawText(amount, startX + paidW + gap + amountW / 2f, baselineY, amountPaint)
            }
        }
    }


    private fun drawFailureState(canvas: Canvas, w: Float, h: Float, rect: RectF?) {
        val elapsedMs = (SystemClock.uptimeMillis() - failureStartMs).coerceAtLeast(0L).toFloat()
        val fadeOut = if (elapsedMs > FAILURE_FADE_START_MS) {
            1f - ((elapsedMs - FAILURE_FADE_START_MS) / FAILURE_FADE_MS).coerceIn(0f, 1f)
        } else {
            1f
        }
        if (fadeOut <= 0f) return
        val intro = easeOutCubic(elapsedMs / FAILURE_INTO_MS)
        val breathe = 0.5f + 0.5f * sin((elapsedMs / FAILURE_BREATHE_MS) * 2f * Math.PI.toFloat())
        val outlineIntensity = (0.55f + 0.22f * breathe) * intro * fadeOut

        if (rect != null && rect.width() > 1f && rect.height() > 1f) {
            drawFailureOutline(canvas, rect, cardCornerRadius, outlineIntensity)
        } else {
            ringPaint.strokeWidth = 3f * density
            ringPaint.color = withAlpha(FAILURE_ACCENT, (200f * intro * fadeOut).toInt().coerceIn(0, 255))
            canvas.drawCircle(w / 2f, h * 0.46f, min(w, h) * 0.22f, ringPaint)
        }

        val cx = if (rect != null) (rect.left + rect.right) / 2f else w / 2f
        val iconCy = if (rect != null) rect.bottom + 46f * density else h * 0.58f
        drawFailureIcon(canvas, cx, iconCy, elapsedMs, fadeOut)

        val textT = easeOutCubic((elapsedMs - FAILURE_TEXT_MS) / 220f)
        if (textT > 0f) {
            val slide = (1f - textT) * 8f * density
            val baselineY = iconCy + 48f * density + slide
            val scaled = resources.displayMetrics.scaledDensity
            textPaint.textSize = 17f * scaled
            textPaint.letterSpacing = 0.01f
            textPaint.color = Color.rgb(255, 238, 232)
            textPaint.alpha = (235f * textT * fadeOut).toInt().coerceIn(0, 255)
            canvas.drawText(failureTitle, cx, baselineY, textPaint)
            val detail = failureDetail
            if (!detail.isNullOrBlank()) {
                detailPaint.textSize = 14f * scaled
                detailPaint.letterSpacing = 0.01f
                detailPaint.alpha = (215f * textT * fadeOut).toInt().coerceIn(0, 255)
                canvas.drawText(detail, cx, baselineY + 24f * density, detailPaint)
            }
        }
    }

    private fun drawFailureOutline(canvas: Canvas, rect: RectF, radius: Float, intensity: Float) {
        if (intensity <= 0.01f) return
        val r = radius.coerceAtMost(min(rect.right - rect.left, rect.bottom - rect.top) / 2f)
        tmpRect.set(rect)
        edgePaint.shader = null
        edgePaint.strokeCap = Paint.Cap.BUTT
        edgePaint.strokeWidth = 12f * density
        edgePaint.color = withAlpha(FAILURE_ACCENT, (48f * intensity).toInt().coerceIn(0, 255))
        canvas.drawRoundRect(tmpRect, r, r, edgePaint)
        edgePaint.strokeWidth = 2.8f * density
        edgePaint.color = withAlpha(FAILURE_ACCENT, (215f * intensity).toInt().coerceIn(0, 255))
        canvas.drawRoundRect(tmpRect, r, r, edgePaint)
    }

    private fun drawFailureIcon(canvas: Canvas, cx: Float, cy: Float, elapsedMs: Float, fadeOut: Float) {
        if (elapsedMs < FAILURE_ICON_START_MS) return
        val circleT = easeOutCubic((elapsedMs - FAILURE_ICON_START_MS) / 200f)
        val popT = ((elapsedMs - FAILURE_ICON_START_MS - 140f) / 280f).coerceIn(0f, 1f)
        val pop = 1f + 0.05f * sin(Math.PI.toFloat() * popT) * (1f - popT * 0.35f)
        val radius = 18f * density * (0.78f + 0.22f * circleT) * pop
        val alpha = (255f * circleT * fadeOut).toInt().coerceIn(0, 255)
        if (alpha <= 0) return

        glowPaint.color = withAlpha(FAILURE_ACCENT, (22f * circleT * fadeOut).toInt().coerceIn(0, 255))
        canvas.drawCircle(cx, cy, radius * 2.05f, glowPaint)
        glowPaint.color = withAlpha(FAILURE_ACCENT, (16f * circleT * fadeOut).toInt().coerceIn(0, 255))
        canvas.drawCircle(cx, cy, radius * 1.35f, glowPaint)

        checkPaint.shader = null
        checkPaint.strokeCap = Paint.Cap.ROUND
        checkPaint.color = Color.argb(alpha, 255, 232, 226)
        checkPaint.strokeWidth = 2.6f * density
        canvas.drawCircle(cx, cy, radius, checkPaint)

        val xProgress = easeOutCubic((elapsedMs - FAILURE_X_START_MS) / 190f)
        if (xProgress > 0f) {
            val half = 6.2f * density
            val first = (xProgress * 2f).coerceIn(0f, 1f)
            val second = ((xProgress - 0.5f) * 2f).coerceIn(0f, 1f)
            checkPaint.color = Color.argb((255f * fadeOut).toInt().coerceIn(0, 255), 255, 238, 232)
            checkPaint.strokeWidth = 3.4f * density
            if (first > 0f) {
                canvas.drawLine(
                    cx - half, cy - half,
                    cx - half + 2f * half * first, cy - half + 2f * half * first,
                    checkPaint
                )
            }
            if (second > 0f) {
                canvas.drawLine(
                    cx + half, cy - half,
                    cx + half - 2f * half * second, cy - half + 2f * half * second,
                    checkPaint
                )
            }
        }
        checkPaint.shader = null
    }

    private fun drawSuccessTrail(
        canvas: Canvas,
        rect: RectF,
        radius: Float,
        colorOffset: Float,
        intensity: Float,
        fadeOut: Float,
        trailMask: SweepGradient? = null,
        headMask: SweepGradient? = null
    ) {
        if (intensity <= 0.01f || fadeOut <= 0.01f) return
        val r = radius.coerceAtMost(min(rect.right - rect.left, rect.bottom - rect.top) / 2f)
        cometPath.reset()
        cometPath.addRoundRect(rect, r, r, Path.Direction.CW)
        val cx = (rect.left + rect.right) / 2f
        val cy = (rect.top + rect.bottom) / 2f
        val pad = 18f * density
        layerBounds.set(rect.left - pad, rect.top - pad, rect.right + pad, rect.bottom + pad)
        val trailRotation = -135f + colorOffset * 360f - HEAD_POSITION * 360f
        val activeTrailMask = trailMask ?: ambientTrailMask
        val activeHeadMask = headMask ?: ambientHeadMask

        // 1. Ambilight trail: edge colours fixed to their card positions, revealed by a moving tail.
        val trailLayer = canvas.saveLayer(layerBounds, null)
        sweepMatrix.reset()
        sweepMatrix.setRotate(-135f)
        sweepMatrix.postTranslate(cx, cy)
        ambientGlowGradient?.let { gradient ->
            gradient.setLocalMatrix(sweepMatrix)
            ambientGlowPaint.shader = gradient
            ambientGlowPaint.strokeWidth = 14f * density
            ambientGlowPaint.alpha = (150f * intensity * fadeOut).toInt().coerceIn(0, 255)
            canvas.drawPath(cometPath, ambientGlowPaint)
            ambientGlowPaint.shader = null
        }
        ambientCoreGradient?.let { gradient ->
            gradient.setLocalMatrix(sweepMatrix)
            ambientPaint.shader = gradient
            ambientPaint.strokeWidth = 3f * density
            ambientPaint.alpha = (245f * intensity * fadeOut).toInt().coerceIn(0, 255)
            canvas.drawPath(cometPath, ambientPaint)
            ambientPaint.shader = null
        }
        activeTrailMask?.let { mask ->
            sweepMatrix.reset()
            sweepMatrix.setRotate(trailRotation)
            sweepMatrix.postTranslate(cx, cy)
            mask.setLocalMatrix(sweepMatrix)
            maskPaint.shader = mask
            maskPaint.alpha = 255
            canvas.drawRect(layerBounds, maskPaint)
            maskPaint.shader = null
        }
        canvas.restoreToCount(trailLayer)

        // 2. White-hot head that rolls off into the ambilight colour behind it.
        val headLayer = canvas.saveLayer(layerBounds, null)
        val white = Color.rgb(250, 253, 255)
        ambientGlowPaint.shader = null
        ambientGlowPaint.color = withAlpha(white, (110f * intensity * fadeOut).toInt().coerceIn(0, 255))
        ambientGlowPaint.strokeWidth = 12f * density
        canvas.drawPath(cometPath, ambientGlowPaint)
        ambientPaint.shader = null
        ambientPaint.color = withAlpha(white, (250f * intensity * fadeOut).toInt().coerceIn(0, 255))
        ambientPaint.strokeWidth = 3.2f * density
        canvas.drawPath(cometPath, ambientPaint)
        activeHeadMask?.let { mask ->
            sweepMatrix.reset()
            sweepMatrix.setRotate(trailRotation)
            sweepMatrix.postTranslate(cx, cy)
            mask.setLocalMatrix(sweepMatrix)
            maskPaint.shader = mask
            maskPaint.alpha = 255
            canvas.drawRect(layerBounds, maskPaint)
            maskPaint.shader = null
        }
        canvas.restoreToCount(headLayer)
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


    private fun drawSuccessIcons(
        canvas: Canvas,
        cx: Float,
        cy: Float,
        elapsedMs: Float,
        fadeOut: Float
    ) {
        if (elapsedMs < SUCCESS_G_MS) return

        val circleT = easeOutCubic((elapsedMs - SUCCESS_G_MS) / 200f)
        val popT = ((elapsedMs - SUCCESS_E_MS) / 280f).coerceIn(0f, 1f)
        val pop = if (elapsedMs >= SUCCESS_E_MS) {
            1f + 0.07f * sin(Math.PI.toFloat() * popT) * (1f - popT * 0.35f)
        } else {
            1f
        }
        val radius = 18f * density * (0.78f + 0.22f * circleT) * pop
        val alpha = (255f * circleT * fadeOut).toInt().coerceIn(0, 255)
        if (alpha <= 0) return

        // Soft glass halo behind the badge.
        glowPaint.color = withAlpha(accentColor, (20f * circleT * fadeOut).toInt().coerceIn(0, 255))
        canvas.drawCircle(cx, cy, radius * 2.05f, glowPaint)
        glowPaint.color = withAlpha(accentColor, (15f * circleT * fadeOut).toInt().coerceIn(0, 255))
        canvas.drawCircle(cx, cy, radius * 1.35f, glowPaint)

        if (elapsedMs >= SUCCESS_E_MS) {
            val ringT = ((elapsedMs - SUCCESS_E_MS) / 480f).coerceIn(0f, 1f)
            val haloR = radius + (4f + easeOutCubic(ringT) * 15f) * density
            ringPaint.strokeWidth = 1.4f * density
            ringPaint.color = withAlpha(
                accentColor,
                ((1f - ringT).coerceAtLeast(0f) * 95f * fadeOut).toInt().coerceIn(0, 255)
            )
            canvas.drawCircle(cx, cy, haloR, ringPaint)
        }

        // White circle + single rounded checkmark drawn as one continuous path.
        checkPaint.shader = null
        checkPaint.color = Color.argb(alpha, 245, 250, 255)
        checkPaint.strokeWidth = 2.6f * density
        canvas.drawCircle(cx, cy, radius, checkPaint)

        val checkProgress = easeOutCubic((elapsedMs - SUCCESS_C_MS) / 170f)
        if (checkProgress > 0f) {
            val ax = cx - 8.5f * density
            val ay = cy + 0.5f * density
            val bx = cx - 2.5f * density
            val by = cy + 6.5f * density
            val dx = cx + 9.5f * density
            val dy = cy - 6.5f * density
            checkPath.reset()
            checkPath.moveTo(ax, ay)
            checkPath.lineTo(bx, by)
            checkPath.lineTo(dx, dy)
            checkMeasure.setPath(checkPath, false)
            val len = checkMeasure.length
            if (len > 1f) {
                cometSegPath.reset()
                checkMeasure.getSegment(0f, (checkProgress * len).coerceIn(0f, len), cometSegPath, true)
                checkPaint.color = Color.argb(
                    (255f * fadeOut).toInt().coerceIn(0, 255),
                    250,
                    253,
                    255
                )
                checkPaint.strokeWidth = 3.6f * density
                canvas.drawPath(cometSegPath, checkPaint)
            }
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

    private fun drawHintArea(
        canvas: Canvas,
        w: Float,
        h: Float,
        rect: RectF?,
        label: String,
        elapsedMs: Long
    ) {
        val cx = if (rect != null) (rect.left + rect.right) / 2f else w / 2f
        val iconCy = if (rect != null) rect.bottom + 46f * density else h * 0.58f
        val intro = easeOutCubic((elapsedMs / STAGE_ICON_INTO_MS).coerceIn(0f, 1f))
        canvas.save()
        val iconScale = 0.82f + 0.18f * intro
        val iconLift = (1f - intro) * 6f * density
        canvas.translate(cx, iconCy + iconLift)
        canvas.scale(iconScale, iconScale)
        canvas.translate(-cx, -iconCy)
        drawStageIcon(canvas, cx, iconCy, elapsedMs)
        canvas.restore()

        // Stage label breathes gently as each contactless wave reaches the reader.
        val arrival = waveArrivalGlow()
        textPaint.textSize = 16f * resources.displayMetrics.scaledDensity
        textPaint.letterSpacing = 0.01f
        textPaint.alpha = ((182f + 48f * arrival) * intro).toInt().coerceIn(0, 255)
        canvas.drawText(label, cx, iconCy + 46f * density + (1f - intro) * 4f * density, textPaint)
    }

    private fun drawStageIcon(canvas: Canvas, cx: Float, cy: Float, elapsedMs: Long) {
        when (payingStage) {
            STAGE_READING -> drawReadingIcon(canvas, cx, cy, elapsedMs)
            STAGE_PROCESSING -> drawProcessingIcon(canvas, cx, cy, elapsedMs)
            STAGE_AUTHORIZING -> drawAuthorizingIcon(canvas, cx, cy, elapsedMs)
            else -> drawTapIcons(canvas, cx, cy)
        }
    }

    private fun drawReadingIcon(canvas: Canvas, cx: Float, cy: Float, elapsedMs: Long) {
        val floatY = sin(phase * 2f * Math.PI.toFloat()) * 0.9f * density
        val cardW = 34f * density
        val cardH = 23f * density
        val cardCx = cx - 6f * density
        val cardCy = cy + floatY
        val left = cardCx - cardW / 2f
        val top = cardCy - cardH / 2f
        val right = left + cardW
        val bottom = top + cardH
        val radius = 4.5f * density

        ringPaint.strokeWidth = 2.2f * density
        ringPaint.color = Color.argb(235, 225, 242, 255)
        tmpRect.set(left, top, right, bottom)
        canvas.drawRoundRect(tmpRect, radius, radius, ringPaint)

        // Chip
        ringPaint.strokeWidth = 1.5f * density
        ringPaint.color = Color.argb(185, 225, 242, 255)
        tmpRect.set(
            left + 5f * density,
            cardCy - 2.5f * density,
            left + 12f * density,
            cardCy + 3.5f * density
        )
        canvas.drawRoundRect(tmpRect, 1.8f * density, 1.8f * density, ringPaint)

        // Card number dots
        glowPaint.color = Color.argb(200, 225, 242, 255)
        for (i in 0 until 3) {
            canvas.drawCircle(
                right - 12f * density - i * 4.5f * density,
                cardCy + 5.5f * density,
                1.0f * density,
                glowPaint
            )
        }

        // Contactless waves leaving the card
        val waveOriginX = right + 1f * density
        for (i in 0 until 3) {
            val raw = (phase + i / 3f) % 1f
            val waveR = (4f + easedOut(raw) * 11f) * density
            val alpha = ((1f - raw) * (1f - raw) * 200f).toInt().coerceIn(0, 255)
            if (alpha <= 0) continue
            ringPaint.strokeWidth = (2.1f - 0.5f * raw) * density
            ringPaint.color = withAlpha(accentColor, alpha)
            tmpRect.set(waveOriginX - waveR, cardCy - waveR, waveOriginX + waveR, cardCy + waveR)
            canvas.drawArc(tmpRect, -36f, 72f, false, ringPaint)
        }

        // Scan beam sweeping across the card while the reader pulls the card data
        val scanCycleMs = 1300L
        val scanRaw = (elapsedMs % scanCycleMs).toFloat() / scanCycleMs
        val scanT = if (scanRaw < 0.72f) scanRaw / 0.72f else 1f
        val scanX = left + 4f * density + scanT * (cardW - 8f * density)
        val scanAlpha = sin(Math.PI.toFloat() * scanT).coerceIn(0f, 1f)
        if (scanAlpha > 0.01f) {
            tmpRect.set(left, top, right, bottom)
            iconClipPath.reset()
            iconClipPath.addRoundRect(tmpRect, radius, radius, Path.Direction.CW)
            val save = canvas.save()
            canvas.clipPath(iconClipPath)
            ringPaint.strokeWidth = 5f * density
            ringPaint.color = withAlpha(accentColor, (90f * scanAlpha).toInt().coerceIn(0, 255))
            canvas.drawLine(scanX, top, scanX, bottom, ringPaint)
            ringPaint.strokeWidth = 1.4f * density
            ringPaint.color = withAlpha(Color.WHITE, (225f * scanAlpha).toInt().coerceIn(0, 255))
            canvas.drawLine(scanX, top, scanX, bottom, ringPaint)
            canvas.restoreToCount(save)
        }
    }

    private fun drawProcessingIcon(canvas: Canvas, cx: Float, cy: Float, elapsedMs: Long) {
        val radius = 15f * density
        val birth = waveBirthGlow()

        ringPaint.strokeWidth = 1.8f * density
        ringPaint.color = Color.argb(46, 225, 242, 255)
        canvas.drawCircle(cx, cy, radius, ringPaint)

        glowPaint.color = withAlpha(haloColor, (20f + 30f * birth).toInt().coerceIn(0, 255))
        canvas.drawCircle(cx, cy, radius * 1.55f, glowPaint)

        // Rotating comet arc: white-hot head rolling off into the card ambilight
        val lapMs = 980L
        val lap = (elapsedMs % lapMs).toFloat() / lapMs
        val headAngle = -90f + 360f * lap
        val tailDeg = 250f
        val segments = 12
        val white = Color.rgb(250, 253, 255)
        for (i in 0 until segments) {
            val frac = i / (segments - 1f)
            val span = tailDeg / segments * 1.45f
            val endAngle = headAngle - frac * tailDeg
            val alpha = ((1f - frac) * (1f - frac) * 235f).toInt().coerceIn(0, 255)
            if (alpha <= 0) continue
            ringPaint.strokeWidth = (2.8f - 1.3f * frac) * density
            ringPaint.color = withAlpha(mixColor(accentColor, white, 1f - frac), alpha)
            canvas.drawArc(
                cx - radius, cy - radius, cx + radius, cy + radius,
                endAngle - span, span, false, ringPaint
            )
        }

        // Three processing dots pulsing on the pulse-bed cadence (180ms per step)
        val dotCycleMs = 540L
        val dotPos = ((elapsedMs % dotCycleMs).toFloat() / dotCycleMs) * 3f
        for (i in 0 until 3) {
            val diff = if (dotPos >= i) dotPos - i else i - dotPos
            val d = if (diff > 1.5f) 3f - diff else diff
            val active = (1f - d).coerceIn(0f, 1f)
            val dotR = (1.7f + 1.0f * active) * density
            glowPaint.color = Color.argb(
                (110f + 145f * active).toInt().coerceIn(0, 255),
                235, 246, 255
            )
            canvas.drawCircle(cx + (i - 1) * 7f * density, cy, dotR, glowPaint)
        }
    }

    private fun drawAuthorizingIcon(canvas: Canvas, cx: Float, cy: Float, elapsedMs: Long) {
        val halfW = 13.5f * density
        val topY = cy - 16f * density
        val shoulderY = topY + 4f * density
        val sideY = cy + 1f * density
        val tipY = cy + 17f * density
        val breath = waveBirthGlow()

        shieldPath.reset()
        shieldPath.moveTo(cx, topY)
        shieldPath.lineTo(cx + halfW, shoulderY)
        shieldPath.lineTo(cx + halfW, sideY)
        shieldPath.quadTo(cx + halfW, cy + 12f * density, cx, tipY)
        shieldPath.quadTo(cx - halfW, cy + 12f * density, cx - halfW, sideY)
        shieldPath.lineTo(cx - halfW, shoulderY)
        shieldPath.close()

        // Ambilight halo behind the shield
        ringPaint.strokeWidth = (8f + 2f * breath) * density
        ringPaint.color = withAlpha(haloColor, (28f + 26f * breath).toInt().coerceIn(0, 255))
        canvas.drawPath(shieldPath, ringPaint)
        ringPaint.strokeWidth = 4.2f * density
        ringPaint.color = withAlpha(accentColor, (54f + 34f * breath).toInt().coerceIn(0, 255))
        canvas.drawPath(shieldPath, ringPaint)

        ringPaint.strokeWidth = 2.2f * density
        ringPaint.color = Color.argb(235, 225, 242, 255)
        canvas.drawPath(shieldPath, ringPaint)

        // Traveling highlight along the shield edge
        checkMeasure.setPath(shieldPath, true)
        val edgeLen = checkMeasure.length
        if (edgeLen > 1f) {
            val edgeT = (elapsedMs % 1400L).toFloat() / 1400f
            val segLen = edgeLen * 0.22f
            val start = edgeT * (edgeLen - segLen)
            cometSegPath.reset()
            checkMeasure.getSegment(start, start + segLen, cometSegPath, true)
            ringPaint.strokeWidth = 2.6f * density
            ringPaint.color = withAlpha(Color.WHITE, 175)
            canvas.drawPath(cometSegPath, ringPaint)
        }

        // Check mark draws in with the authorization stage
        val checkT = easeOutCubic(((elapsedMs - 100f) / 420f).coerceIn(0f, 1f))
        if (checkT > 0f) {
            checkPath.reset()
            checkPath.moveTo(cx - 6.5f * density, cy - 0.5f * density)
            checkPath.lineTo(cx - 1.5f * density, cy + 4.5f * density)
            checkPath.lineTo(cx + 7.5f * density, cy - 5.5f * density)
            checkMeasure.setPath(checkPath, false)
            val len = checkMeasure.length
            if (len > 1f) {
                cometSegPath.reset()
                checkMeasure.getSegment(0f, (checkT * len).coerceIn(0f, len), cometSegPath, true)
                checkPaint.shader = null
                checkPaint.strokeCap = Paint.Cap.ROUND
                checkPaint.color = Color.argb(
                    (225f + 30f * breath).toInt().coerceIn(0, 255),
                    245, 250, 255
                )
                checkPaint.strokeWidth = 3.0f * density
                canvas.drawPath(cometSegPath, checkPaint)
            }
        }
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

        // Wide, low-alpha ambilight bloom hugging the card border.
        drawPerimeter(canvas, rect, radius, 0f, 18f * density, (16 + 12 * birth).toInt())
        drawPerimeter(canvas, rect, radius, 0f, 6f * density, (40 + 18 * birth).toInt())

        // Only two slow, soft expanding outlines keep the motion calm.
        for (i in 0 until CARD_OUTLINE_COUNT) {
            val raw = wavePhase(i)
            val t = easeOutQuint(raw)
            val expand = 2f * density + t * maxExpand
            val alpha = ((1f - raw) * (1f - raw) * 135f).toInt()
            drawPerimeter(canvas, rect, radius, expand, (2.6f - 0.6f * raw) * density, alpha)
        }

        // Single orbiting highlight travels around the card perimeter.
        val orbitPhase = if (payingStartMs == 0L) {
            0f
        } else {
            ((SystemClock.uptimeMillis() - payingStartMs) % ORBIT_CYCLE_MS).toFloat() / ORBIT_CYCLE_MS
        }
        drawOrbitingHighlight(canvas, rect, radius, orbitPhase)

        // Bright hairline right on the card edge; pulses with wave births.
        drawPerimeter(canvas, rect, radius, 0f, 2.2f * density, (150 + 55 * birth).toInt())
    }

    private fun drawOrbitingHighlight(canvas: Canvas, rect: RectF, radius: Float, headFraction: Float) {
        val gradient = orbitGradient ?: return
        val r = radius.coerceAtMost(min(rect.right - rect.left, rect.bottom - rect.top) / 2f)
        cometPath.reset()
        cometPath.addRoundRect(rect, r, r, Path.Direction.CW)
        val cx = (rect.left + rect.right) / 2f
        val cy = (rect.top + rect.bottom) / 2f
        val rotation = -135f + headFraction * 360f - HEAD_POSITION * 360f
        sweepMatrix.reset()
        sweepMatrix.setRotate(rotation)
        sweepMatrix.postTranslate(cx, cy)
        gradient.setLocalMatrix(sweepMatrix)
        ambientGlowPaint.shader = gradient
        ambientGlowPaint.strokeWidth = 14f * density
        ambientGlowPaint.alpha = 95
        canvas.drawPath(cometPath, ambientGlowPaint)
        ambientPaint.shader = gradient
        ambientPaint.strokeWidth = 2.6f * density
        ambientPaint.alpha = 240
        canvas.drawPath(cometPath, ambientPaint)
        ambientGlowPaint.shader = null
        ambientPaint.shader = null
    }

    private fun drawWhitePerimeter(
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
        tmpRect.set(left, top, right, bottom)
        edgePaint.shader = null
        edgePaint.strokeWidth = strokeWidth
        edgePaint.strokeCap = Paint.Cap.BUTT
        edgePaint.color = Color.argb(alpha.coerceIn(0, 255), 246, 250, 255)
        canvas.drawRoundRect(tmpRect, r, r, edgePaint)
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

    companion object {
        private const val RING_CYCLE_MS = 1500L
        private const val RING_COUNT = 3
        private const val CARD_OUTLINE_COUNT = 2
        private const val CARD_CORNER_RADIUS_DP = 20f
        private const val CARD_MAX_EXPAND_DP = 12f
        private const val ORBIT_CYCLE_MS = 2600L
        private const val IDLE_BREATH_MS = 3200L
        private const val IDLE_SWEEP_LAP_MS = 5600L
        private const val READING_LAP_MS = 2600L
        private const val PROCESSING_LAP_MS = 1900L
        private const val AUTHORIZING_LAP_MS = 1100L
        private const val STAGE_FLASH_MS = 300L
        private const val STAGE_ICON_INTO_MS = 260f
        private const val MAX_ORBIT_FRAME_DT_MS = 100L
        private const val HEAD_POSITION = 0.80f
        private val ORBIT_POSITIONS = floatArrayOf(0f, 0.56f, 0.76f, HEAD_POSITION, 0.86f, 1f)
        private const val ARRIVAL_PHASE = 0.72f
        private const val PALETTE_SAMPLE_SIZE = 64
        private const val EDGE_SAMPLES_PER_SIDE = 24
        private const val EDGE_SAMPLE_COUNT = EDGE_SAMPLES_PER_SIDE * 4
        private const val MODE_PAYING = 0
        private const val MODE_SUCCESS = 1
        private const val MODE_FAILURE = 2
        private const val MODE_IDLE = 3
        private const val STAGE_CONNECTING = 0
        private const val STAGE_READING = 1
        private const val STAGE_PROCESSING = 2
        private const val STAGE_AUTHORIZING = 3
        private const val SUCCESS_TEXT = "Paid"
        private const val SUCCESS_G_MS = 70f
        private const val SUCCESS_C_MS = 140f
        private const val SUCCESS_E_MS = 210f
        private const val SUCCESS_SPARKLE_MS = 215f
        private const val SUCCESS_INHALE_MS = 210f
        private const val SUCCESS_BEAT_MS = 190f
        private const val FLASH_MS = 630f
        private const val SUCCESS_SPIN_LAP_MS = 630f
        private const val FLASH_DURATION_MS = 380f
        private const val SUCCESS_FADE_START_MS = 1080f
        private const val SUCCESS_FADE_MS = 240f
        private const val FAILURE_INTO_MS = 240f
        private const val FAILURE_ICON_START_MS = 70f
        private const val FAILURE_X_START_MS = 140f
        private const val FAILURE_TEXT_MS = 150f
        private const val FAILURE_BREATHE_MS = 1100f
        private const val FAILURE_HOLD_MS = 4500f
        private const val FAILURE_FADE_MS = 320f
        private const val FAILURE_FADE_START_MS = FAILURE_HOLD_MS - FAILURE_FADE_MS
        private val FAILURE_ACCENT = Color.rgb(255, 112, 88)
        private val SPARKLE_DX = floatArrayOf(-1.0f, 1.1f, 0.9f)
        private val SPARKLE_DY = floatArrayOf(-0.9f, -0.8f, 1.0f)
        private const val LOG_TAG = "WalletHush"
    }
}
