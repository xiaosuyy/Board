package com.board.ime.ui.panel

import android.content.res.Resources
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorMatrix
import android.graphics.ColorMatrixColorFilter
import android.graphics.Paint
import android.graphics.PorterDuff
import android.graphics.PorterDuffColorFilter
import android.graphics.RectF
import android.graphics.drawable.Drawable
import androidx.annotation.DrawableRes
import androidx.core.content.res.ResourcesCompat
import com.board.ime.R

/**
 * 顶部面板用到的图标。
 *
 * 全部是 `24×24` viewport 的 VectorDrawable（`res/drawable/ic_board_*.xml`），
 * 统一微信风格：细线（1.5–1.8）、圆头圆角、几何简洁，运行时按主题着色。
 */
enum class PanelIcon(@DrawableRes val res: Int, @DrawableRes val capsuleRes: Int) {
    MORE(R.drawable.ic_board_more, R.drawable.ic_board_capsule_more),
    MORE_VERTICAL(R.drawable.ic_board_more_vertical, R.drawable.ic_board_capsule_more_vertical),
    CLIPBOARD(R.drawable.ic_board_clipboard, R.drawable.ic_board_capsule_clipboard),
    EDIT(R.drawable.ic_board_edit, R.drawable.ic_board_capsule_edit),
    BACK(R.drawable.ic_board_back, R.drawable.ic_board_capsule_back),
    CHEVRON_UP(R.drawable.ic_board_chevron_up, R.drawable.ic_board_capsule_chevron_up),
    CHEVRON_DOWN(R.drawable.ic_board_chevron_down, R.drawable.ic_board_capsule_chevron_down),
    THEME(R.drawable.ic_board_theme, R.drawable.ic_board_capsule_theme),
    TRANSLATE(R.drawable.ic_board_translate, R.drawable.ic_board_capsule_translate),
    VOICE(R.drawable.ic_board_voice, R.drawable.ic_board_capsule_voice),
    SETTINGS(R.drawable.ic_board_settings, R.drawable.ic_board_capsule_settings),
    PHRASES(R.drawable.ic_board_phrases, R.drawable.ic_board_capsule_phrases),
    EMOJI(R.drawable.ic_board_emoji, R.drawable.ic_board_capsule_emoji),
    CHECK(R.drawable.ic_board_check, R.drawable.ic_board_capsule_check),
    CLOSE(R.drawable.ic_board_close, R.drawable.ic_board_capsule_close),
    SEARCH(R.drawable.ic_board_search, R.drawable.ic_board_capsule_search),
    PIN(R.drawable.ic_board_pin, R.drawable.ic_board_capsule_pin),
    STAR(R.drawable.ic_board_star, R.drawable.ic_board_capsule_star),
    TRASH(R.drawable.ic_board_trash, R.drawable.ic_board_capsule_trash),
    KEYBOARD_HIDE(R.drawable.ic_board_keyboard_hide, R.drawable.ic_board_capsule_keyboard_hide),
    SWITCH_KEYBOARD(R.drawable.ic_board_switch_keyboard, R.drawable.ic_board_capsule_switch_keyboard),
    SCRIPT(R.drawable.ic_board_script, R.drawable.ic_board_capsule_script),
    MINIMAL(R.drawable.ic_board_minimal, R.drawable.ic_board_capsule_minimal),
    CLOUD(R.drawable.ic_board_cloud, R.drawable.ic_board_capsule_cloud),
    DEVICE(R.drawable.ic_board_device, R.drawable.ic_board_capsule_device),
    DOWNLOAD(R.drawable.ic_board_download, R.drawable.ic_board_capsule_download),
    BACKSPACE(R.drawable.ic_board_backspace, R.drawable.ic_board_capsule_backspace),
    SYMBOLS(R.drawable.ic_board_symbols, R.drawable.ic_board_capsule_symbols),
}

/**
 * 统一的矢量图标渲染器。
 *
 * 所有图标共用同一套矢量资源、同一 viewport、同一线宽，
 * 因此不会出现「某个图标特别粗 / 特别大」的问题；
 * 颜色通过 `setTint` 运行时注入，自动跟随浅色 / 深色主题。
 */
class PanelIconPainter(private val resources: Resources) {

    /**
     * 粉白胶囊皮肤：改用加粗圆头圆角版图标（`ic_board_capsule_*`，线宽约 +35%），
     * 与胶囊键帽/手写字体同一套圆润语言；其它主题保持细线原版。
     * 由各视图 applyTheme 按 `theme.toolbarCapsuleBackground != null` 设置。
     */
    var roundedIcons: Boolean = false

    /** 「更多」专属形象（仅粉白胶囊）；白胶囊等其它皮肤用原图标。 */
    var kittyMoreIcon: Boolean = false

    /** 深色模式：「更多」形象加微光晕，白脸/红蝴蝶结在深底上不糊边；浅色不加。 */
    var darkMode: Boolean = false

    /** 「更多」入口形象（透明底位图，替代原矢量图标，不着色） */
    private val moreBitmap: Bitmap? by lazy {
        BitmapFactory.decodeResource(resources, R.drawable.ic_board_more_kitty)
    }

    /** 默认「更多」图标 B（透明底位图）；皮肤独有图标（如粉白 Kitty）优先，不被它替代。 */
    private val defaultMoreBitmap: Bitmap? by lazy {
        BitmapFactory.decodeResource(resources, R.drawable.ic_board_more_b)
    }

    /** 深色模式提亮深蓝 B：整体增益 + 抬升，避免在深底上糊成黑块。 */
    private val darkBrightenFilter = ColorMatrixColorFilter(
        ColorMatrix(
            floatArrayOf(
                1.9f, 0f, 0f, 0f, 40f,
                0f, 1.9f, 0f, 0f, 45f,
                0f, 0f, 1.9f, 0f, 70f,
                0f, 0f, 0f, 1f, 0f,
            ),
        ),
    )
    private val bitmapPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    private val drawRect = RectF()
    private val bitmapDst = RectF()
    private val haloRect = RectF()

    /** key = 资源 id * 31 + 颜色，避免每次绘制都 setTint / mutate */
    private val cache = HashMap<Long, Drawable>()

    fun draw(canvas: Canvas, centerX: Float, centerY: Float, size: Float, icon: PanelIcon, color: Int) {
        val half = size / 2f
        drawRect.set(centerX - half, centerY - half, centerX + half, centerY + half)
        draw(canvas, drawRect, icon, color)
    }

    fun draw(canvas: Canvas, rect: RectF, icon: PanelIcon, color: Int) {
        // 优先级：头像开关（ToolbarView 先行）> 皮肤独有形象（粉白 Kitty）> 默认 B 图标
        if (icon == PanelIcon.MORE && kittyMoreIcon && drawMoreBitmap(canvas, rect, color)) return
        if (icon == PanelIcon.MORE && drawDefaultMoreBitmap(canvas, rect, color)) return
        val drawable = obtain(icon, color) ?: return
        drawable.setBounds(
            rect.left.toInt(),
            rect.top.toInt(),
            rect.right.toInt(),
            rect.bottom.toInt(),
        )
        drawable.draw(canvas)
    }

    /**
     * 「更多」形象：按原比例绘制，高度为图标边长的 1.3 倍与其它图标视觉等高
     * （宽约 1.63 倍边长，仍在 44dp 热区与胶囊条内）。
     * 低 alpha 的 color 视为投影层：画同色剪影，与其它图标浮起投影一致；
     * 正常绘制不着色，深色模式先垫一层放大淡粉剪影作微光晕。
     */
    private fun drawMoreBitmap(canvas: Canvas, rect: RectF, color: Int): Boolean {
        val bitmap = moreBitmap ?: return false
        val height = rect.height() * 1.3f
        val width = height * bitmap.width / bitmap.height
        val cx = rect.centerX()
        val cy = rect.centerY()
        val dst = bitmapDst.apply { set(cx - width / 2f, cy - height / 2f, cx + width / 2f, cy + height / 2f) }
        bitmapPaint.alpha = 255
        if (Color.alpha(color) < 200) {
            bitmapPaint.colorFilter = PorterDuffColorFilter(color, PorterDuff.Mode.SRC_IN)
            canvas.drawBitmap(bitmap, null, dst, bitmapPaint)
            bitmapPaint.colorFilter = null
            return true
        }
        if (darkMode) {
            val grow = 1.5f * resources.displayMetrics.density
            val halo = haloRect.apply { set(dst.left - grow, dst.top - grow, dst.right + grow, dst.bottom + grow) }
            bitmapPaint.colorFilter = PorterDuffColorFilter(
                Color.argb(70, 255, 205, 220), PorterDuff.Mode.SRC_IN,
            )
            canvas.drawBitmap(bitmap, null, halo, bitmapPaint)
            bitmapPaint.colorFilter = null
        }
        canvas.drawBitmap(bitmap, null, dst, bitmapPaint)
        return true
    }

    /**
     * 默认「更多」B 图标：宽幅标志，按宽适配（宽约图标边长 1.55 倍、高随比例约 0.89 倍），
     * 与其它图标视觉等高且不溢出热区。浅色原图直出；深色提亮 + 淡蓝微光晕。
     * 低 alpha 的 color 视为投影层：画同色剪影，与浮起投影一致。
     */
    private fun drawDefaultMoreBitmap(canvas: Canvas, rect: RectF, color: Int): Boolean {
        val bitmap = defaultMoreBitmap ?: return false
        val width = rect.width() * 1.55f
        val height = width * bitmap.height / bitmap.width
        val cx = rect.centerX()
        val cy = rect.centerY()
        val dst = bitmapDst.apply { set(cx - width / 2f, cy - height / 2f, cx + width / 2f, cy + height / 2f) }
        bitmapPaint.alpha = 255
        if (Color.alpha(color) < 200) {
            bitmapPaint.colorFilter = PorterDuffColorFilter(color, PorterDuff.Mode.SRC_IN)
            canvas.drawBitmap(bitmap, null, dst, bitmapPaint)
            bitmapPaint.colorFilter = null
            return true
        }
        if (darkMode) {
            val grow = 1.5f * resources.displayMetrics.density
            val halo = haloRect.apply { set(dst.left - grow, dst.top - grow, dst.right + grow, dst.bottom + grow) }
            bitmapPaint.colorFilter = PorterDuffColorFilter(
                Color.argb(60, 140, 175, 255), PorterDuff.Mode.SRC_IN,
            )
            canvas.drawBitmap(bitmap, null, halo, bitmapPaint)
            bitmapPaint.colorFilter = darkBrightenFilter
            canvas.drawBitmap(bitmap, null, dst, bitmapPaint)
            bitmapPaint.colorFilter = null
            return true
        }
        canvas.drawBitmap(bitmap, null, dst, bitmapPaint)
        return true
    }

    private fun obtain(icon: PanelIcon, color: Int): Drawable? {
        val res = if (roundedIcons) icon.capsuleRes else icon.res
        // 高 32 位资源 id、低 32 位颜色：不同图标/颜色绝不撞键串套
        val key = (res.toLong() shl 32) or (color.toLong() and 0xFFFFFFFFL)
        cache[key]?.let { return it }
        val drawable = ResourcesCompat.getDrawable(resources, res, null)?.mutate() ?: return null
        drawable.setTint(color)
        cache[key] = drawable
        return drawable
    }
}
