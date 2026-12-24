package com.puhboo.mipayhce.xposed.common.tsm.render

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.drawable.Drawable
import android.graphics.drawable.Icon
import android.os.ParcelFileDescriptor
import android.util.Log
import android.util.LruCache
import android.view.View
import android.widget.ImageView
import android.widget.TextView
import androidx.core.graphics.ColorUtils
import androidx.core.graphics.drawable.RoundedBitmapDrawableFactory
import com.puhboo.mipayhce.data.constants.SharedConstants
import com.puhboo.mipayhce.data.model.InjectedHceCard
import com.puhboo.mipayhce.enhance.EnhanceServiceClient
import com.puhboo.mipayhce.enhance.ResolvedEnhancedCard
import com.puhboo.mipayhce.xposed.MiPayHceModule
import com.puhboo.mipayhce.xposed.common.ReflectUtils
import com.puhboo.mipayhce.xposed.common.tsm.store.TsmCardStore
import io.github.libxposed.api.XposedModule

internal class TsmSlideViewRenderer(private val module: XposedModule) {

    private val coverCache = object : LruCache<String, Bitmap>(16) {}

    fun evictAll() {
        coverCache.evictAll()
    }

    fun renderInjectedSlideView(view: View, card: InjectedHceCard) {
        renderSlideViewInternal(view, card.cardName, loadCoverBitmap(card))
    }

    fun renderEnhancedSlideView(view: View, resolved: ResolvedEnhancedCard) {
        renderSlideViewInternal(
            view,
            resolved.card.displayName,
            loadEnhancedCoverBitmap(view.context, resolved)
        )
    }

    fun createSettingsIconDrawable(context: Context, aid: String, cardStore: TsmCardStore): Drawable? {
        val rawBitmap = cardStore.findCardByAid(aid)?.let { loadCoverBitmap(it) }
            ?: cardStore.findEnhancedCardByAid(aid)?.let { loadEnhancedCoverBitmap(context, it) }
            ?: return null
        val res = context.resources
        val pkg = context.packageName
        val wId = res.getIdentifier("set_swiping_card_bg_width", "dimen", pkg)
        val hId = res.getIdentifier("set_swiping_card_bg_height", "dimen", pkg)
        val density = res.displayMetrics.density
        val targetW = if (wId != 0) res.getDimensionPixelSize(wId) else (density * 52f).toInt()
        val targetH = if (hId != 0) res.getDimensionPixelSize(hId) else (density * 33f).toInt()
        val scaled = if (targetW > 0 && targetH > 0) {
            Bitmap.createScaledBitmap(rawBitmap, targetW, targetH, true)
        } else {
            rawBitmap
        }
        return RoundedBitmapDrawableFactory.create(res, scaled).apply {
            cornerRadius = density * 4f
            setAntiAlias(true)
        }
    }

    fun createNotificationIcon(context: Context, aid: String, cardStore: TsmCardStore): Icon? {
        val rawBitmap = cardStore.findCardByAid(aid)?.let { loadCoverBitmap(it) }
            ?: cardStore.findEnhancedCardByAid(aid)?.let { loadEnhancedCoverBitmap(context, it) }
            ?: return null
        val density = context.resources.displayMetrics.density
        val targetW = (density * 64f).toInt().coerceAtLeast(1)
        val targetH = (density * 40f).toInt().coerceAtLeast(1)
        val scaled = Bitmap.createScaledBitmap(rawBitmap, targetW, targetH, true)
        val rounded = Bitmap.createBitmap(targetW, targetH, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(rounded)
        val radius = density * 6f
        val path = Path().apply {
            addRoundRect(RectF(0f, 0f, targetW.toFloat(), targetH.toFloat()), radius, radius, Path.Direction.CW)
        }
        canvas.clipPath(path)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
        canvas.drawBitmap(scaled, 0f, 0f, paint)
        return Icon.createWithBitmap(rounded)
    }

    private fun renderSlideViewInternal(view: View, cardName: String, bitmap: Bitmap) {
        val ctx = view.context
        val res = ctx.resources
        val pkg = ctx.packageName

        fun findByName(name: String): View? {
            val id = res.getIdentifier(name, "id", pkg)
            return if (id != 0) view.findViewById(id) else null
        }

        view.background = RoundedBitmapDrawableFactory.create(res, bitmap).apply {
            cornerRadius = res.displayMetrics.density * 14f
            setAntiAlias(true)
        }
        view.foreground = null

        findByName("card_title_group")?.visibility = View.VISIBLE
        val titleView = (findByName("card_title") as? TextView)
            ?: (ReflectUtils.getField(view, "m") as? TextView)
            ?: (ReflectUtils.getField(view, "f14840m") as? TextView)
            ?: (ReflectUtils.getField(view, "f14998m") as? TextView)
        titleView?.apply {
            text = cardName
            setTextColor(Color.WHITE)
            setShadowLayer(4f, 0f, 2f, Color.argb(140, 0, 0, 0))
            visibility = View.VISIBLE
        }

        val numView = (findByName("card_num") as? TextView)
            ?: (ReflectUtils.getField(view, "o") as? TextView)
            ?: (ReflectUtils.getField(view, "f14842o") as? TextView)
            ?: (ReflectUtils.getField(view, "f15000o") as? TextView)
        numView?.visibility = View.GONE
        (findByName("card_num_right") as? TextView)?.visibility = View.GONE
        (findByName("card_model_name") as? TextView)?.visibility = View.GONE
        (findByName("card_logo") as? ImageView)?.visibility = View.GONE
    }

    private fun loadCoverBitmap(card: InjectedHceCard): Bitmap {
        val cacheKey = "${card.id}_${card.coverFileName}_${card.accentColor}"
        coverCache.get(cacheKey)?.let { if (!it.isRecycled) return it }

        val fileName = card.coverFileName
        if (!fileName.isNullOrBlank()) {
            try {
                val pfd: ParcelFileDescriptor = module.openRemoteFile(fileName)
                val decoded = pfd.use { descriptor ->
                    ParcelFileDescriptor.AutoCloseInputStream(descriptor).use { stream ->
                        BitmapFactory.decodeStream(stream)
                    }
                }
                if (decoded != null) {
                    coverCache.put(cacheKey, decoded)
                    return decoded
                }
            } catch (t: Throwable) {
                module.log(Log.WARN, MiPayHceModule.TAG, "Could not load remote cover $fileName", t)
            }
        }

        val fallback = createGradientCover(card.accentColor)
        coverCache.put(cacheKey, fallback)
        return fallback
    }

    private fun loadEnhancedCoverBitmap(context: Context, resolved: ResolvedEnhancedCard): Bitmap {
        val cacheKey = "enh_${resolved.syntheticAid}_${resolved.card.coverUri}_${resolved.effectiveAccentColor}"
        coverCache.get(cacheKey)?.let { if (!it.isRecycled) return it }

        val coverUri = resolved.card.coverUri
        if (!coverUri.isNullOrBlank()) {
            val decoded = EnhanceServiceClient.decodeCoverFromUri(context, coverUri)
            if (decoded != null) {
                coverCache.put(cacheKey, decoded)
                return decoded
            }
        }

        val fallback = createGradientCover(resolved.effectiveAccentColor)
        coverCache.put(cacheKey, fallback)
        return fallback
    }

    private fun createGradientCover(accentColor: Int): Bitmap {
        val w = SharedConstants.COVER_WIDTH
        val h = SharedConstants.COVER_HEIGHT
        val bitmap = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        val start = ColorUtils.blendARGB(accentColor, Color.WHITE, 0.14f)
        val end = ColorUtils.blendARGB(accentColor, Color.BLACK, 0.35f)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            shader = LinearGradient(0f, 0f, w.toFloat(), h.toFloat(), start, end, Shader.TileMode.CLAMP)
        }
        canvas.drawRect(0f, 0f, w.toFloat(), h.toFloat(), paint)
        return bitmap
    }
}
