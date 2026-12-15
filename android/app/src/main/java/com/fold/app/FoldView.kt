package com.fold.app

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.os.Bundle
import android.util.AttributeSet
import android.view.MotionEvent
import android.view.View
import kotlin.math.abs

data class FPick(val trace: Double, val time: Double)
data class FProfile(
    val x0: Double, val y0: Double, val x1: Double, val y1: Double,
    val picks: MutableList<FPick> = mutableListOf()
)

private const val MAP_X_M = 8000.0
private const val MAP_Y_M = 4000.0
private const val SECTION_W = 800
private const val SECTION_H = 201
// 0x468780 / desktop GUI: пики и клик по Image2 используют 11 условных трасс,
// независимо от числа отсчётов, нарисованных в Image2.
private const val SECTION_PICK_TRACES = 11.0
// 0x46cc68/0x46cd64: original хранит не больше 15 профилей.
private const val MAX_PROFILES = 15

class FoldView @JvmOverloads constructor(
    context: Context, attrs: AttributeSet? = null
) : View(context, attrs) {

    var velocity = 1500f
    var quality = 3f
    var angle = 0f
    var theme = 0
    var onStatus: ((String) -> Unit)? = null
    var onProfileChanged: ((FProfile?) -> Unit)? = null

    var profiles = mutableListOf(
        FProfile(100.0, 100.0, 3100.0, 100.0, mutableListOf(
            FPick(1.0, 3.465), FPick(3.0, 3.474), FPick(5.0, 3.290),
            FPick(7.0, 3.524), FPick(10.0, 3.520)
        ))
    )
    var selected = 0

    private var mapBitmap: Bitmap? = null
    private var sectionBitmap: Bitmap? = null
    private var sectionTMin = 0f
    private var sectionTMax = 1f
    private var sectionTraces = 0
    private var seedDefaultPicks = true
    private var dragStart: Pair<Float, Float>? = null
    private var dragCur: Pair<Float, Float>? = null

    companion object {
        val THEME_NAMES = arrayOf("Классика", "Океан", "Пламя", "Лайм", "Графит")
    }

    private val density = resources.displayMetrics.density
    private fun dp(value: Float): Float = value * density

    private val bitmapPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { isFilterBitmap = false }
    private val line = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.rgb(30, 90, 210); strokeWidth = dp(2f)
    }
    private val selectedLine = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.rgb(230, 50, 40); strokeWidth = dp(3f)
    }
    private val grid = Paint().apply { color = Color.rgb(200, 200, 200); strokeWidth = dp(0.7f) }
    private val border = Paint().apply {
        color = Color.rgb(140, 140, 140)
        style = Paint.Style.STROKE
        strokeWidth = dp(1f)
    }
    private val label = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.rgb(40, 45, 50); textSize = dp(13f)
    }
    private val small = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.rgb(70, 75, 80); textSize = dp(11f)
    }
    private val pickPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.RED; style = Paint.Style.FILL
    }

    fun updateVelocity(value: Float) {
        velocity = value.coerceIn(1000f, 7000f)
        // 0x466980: V влияет только на времена разреза, карта от него не зависит.
        rebuildSection()
    }

    fun updateQuality(value: Float) {
        quality = value.coerceIn(0.1f, 9.99f)
        // 0x46641C: качество задаёт только сетку/растеризацию карты.
        rebuildMap()
    }

    fun updateAngle(value: Float) {
        angle = value.coerceIn(0f, 360f)
        rebuildAll()
    }

    fun updateTheme(value: Int) {
        theme = value.coerceIn(0, THEME_NAMES.size - 1)
        rebuildMap()
    }

    fun setCoordinate(index: Int, value: Double) {
        val p = profiles.getOrNull(selected) ?: return
        val v = when (index) {
            0, 2 -> value.coerceIn(0.0, MAP_X_M)
            else -> value.coerceIn(0.0, MAP_Y_M)
        }
        profiles[selected] = when (index) {
            0 -> p.copy(x0 = v)
            1 -> p.copy(y0 = v)
            2 -> p.copy(x1 = v)
            else -> p.copy(y1 = v)
        }
        rebuildSection()
        onProfileChanged?.invoke(profiles[selected])
    }

    /** Полный пересчёт: кнопка «Построить», смена угла и первый запуск. */
    fun rebuildAll() {
        if (!rebuildMap()) return
        rebuildSection()
    }

    /** Совместимый вход для старых вызовов. */
    fun rebuild() = rebuildAll()

    private fun rebuildMap(): Boolean {
        val map = FoldNative.buildMapPixels(velocity, quality, angle, theme)
        if (map == null || map.size < 2) {
            onStatus?.invoke("Не удалось построить карту")
            return false
        }
        val mw = map[0]
        val mh = map[1]
        if (mw <= 0 || mh <= 0 || map.size < 2 + mw * mh) {
            onStatus?.invoke("Некорректный буфер карты")
            return false
        }
        // Заголовок [w,h] пропускается прямо в setPixels: без copyOfRange.
        mapBitmap = updateBitmap(mapBitmap, mw, mh, map, 2)
        invalidate()
        return true
    }

    private fun rebuildSection() {
        val p = profiles.getOrNull(selected)
        if (p == null) {
            clearSection()
            invalidate()
            return
        }
        val sec = FoldNative.buildSectionPixels(
            p.x0.toFloat(), p.y0.toFloat(), p.x1.toFloat(), p.y1.toFloat(),
            velocity, quality, angle
        )
        if (sec == null || sec.size < 5) {
            clearSection()
            onStatus?.invoke("Не удалось построить разрез")
            invalidate()
            return
        }
        val w = sec[0]
        val h = sec[1]
        if (w <= 0 || h <= 0 || sec.size < 5 + w * h) {
            clearSection()
            onStatus?.invoke("Некорректный буфер разреза")
            invalidate()
            return
        }
        sectionTMin = Float.fromBits(sec[2])
        sectionTMax = Float.fromBits(sec[3])
        sectionTraces = sec[4]
        if (seedDefaultPicks && profiles.size == 1 && selected == 0) {
            // Как desktop GUI: демо-пики стоят на 20/35/50/65/80% диапазона.
            seedDefaultPicks = false
            val span = (sectionTMax - sectionTMin).toDouble()
            val demos = arrayOf(1.0 to 0.20, 3.0 to 0.35, 5.0 to 0.50, 7.0 to 0.65, 10.0 to 0.80)
            profiles[0].picks.clear()
            for ((trace, k) in demos) {
                profiles[0].picks.add(FPick(trace, sectionTMin.toDouble() + k * span))
            }
            onProfileChanged?.invoke(profiles[0])
        }
        sectionBitmap = updateBitmap(sectionBitmap, w, h, sec, 5)
        invalidate()
    }

    private fun clearSection() {
        recycleBitmap(sectionBitmap)
        sectionBitmap = null
        sectionTraces = 0
    }

    private fun recycleBitmap(b: Bitmap?) {
        if (b != null && !b.isRecycled) {
            b.recycle()
        }
    }

    private fun updateBitmap(
        old: Bitmap?, w: Int, h: Int, px: IntArray, offset: Int
    ): Bitmap {
        val bmp = if (old != null && old.width == w && old.height == h) {
            old
        } else {
            // Сначала выделяем новый буфер, чтобы не терять старый при OOM.
            val fresh = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
            recycleBitmap(old)
            fresh
        }
        bmp.setPixels(px, offset, w, 0, 0, w, h)
        return bmp
    }

    fun clearTable() {
        profiles.getOrNull(selected)?.picks?.clear()
        // Пики не входят в буфер Image2 — достаточно убрать маркеры.
        invalidate()
        onProfileChanged?.invoke(profiles.getOrNull(selected))
        onStatus?.invoke("Таблица корреляции очищена")
    }

    fun clearAll() {
        profiles.clear()
        selected = 0
        clearSection()
        invalidate()
        onProfileChanged?.invoke(null)
        onStatus?.invoke("Все профили удалены")
    }

    /** Состояние переживает поворот экрана и пересоздание Activity. */
    fun saveState(out: Bundle) {
        out.putFloat("fold.velocity", velocity)
        out.putFloat("fold.quality", quality)
        out.putFloat("fold.angle", angle)
        out.putInt("fold.theme", theme)
        out.putInt("fold.selected", selected)
        val size = profiles.sumOf { 5 + it.picks.size * 2 }
        val data = DoubleArray(size)
        var pos = 0
        for (p in profiles) {
            data[pos++] = p.x0
            data[pos++] = p.y0
            data[pos++] = p.x1
            data[pos++] = p.y1
            data[pos++] = p.picks.size.toDouble()
            for (pick in p.picks) {
                data[pos++] = pick.trace
                data[pos++] = pick.time
            }
        }
        out.putDoubleArray("fold.profiles", data)
    }

    fun restoreState(saved: Bundle) {
        velocity = saved.getFloat("fold.velocity", velocity).coerceIn(1000f, 7000f)
        quality = saved.getFloat("fold.quality", quality).coerceIn(0.1f, 9.99f)
        angle = saved.getFloat("fold.angle", angle).coerceIn(0f, 360f)
        theme = saved.getInt("fold.theme", theme).coerceIn(0, THEME_NAMES.size - 1)
        val data = saved.getDoubleArray("fold.profiles")
        if (data != null) {
            val restored = mutableListOf<FProfile>()
            var pos = 0
            while (pos + 4 < data.size) {
                val x0 = data[pos++]
                val y0 = data[pos++]
                val x1 = data[pos++]
                val y1 = data[pos++]
                val n = data[pos++].toInt()
                    .coerceIn(0, (data.size - pos) / 2)
                val picks = mutableListOf<FPick>()
                repeat(n) {
                    val trace = data[pos++]
                    val time = data[pos++]
                    picks.add(FPick(trace, time))
                }
                restored.add(FProfile(x0, y0, x1, y1, picks))
            }
            while (restored.size > MAX_PROFILES) {
                restored.removeAt(restored.size - 1)
            }
            profiles = restored
        }
        seedDefaultPicks = false
        selected = saved.getInt("fold.selected", 0)
            .coerceIn(0, (profiles.size - 1).coerceAtLeast(0))
        onProfileChanged?.invoke(profiles.getOrNull(selected))
    }

    fun nextProfile() {
        if (selected + 1 < profiles.size) {
            selected++
            rebuildSection()
            onProfileChanged?.invoke(profiles[selected])
        }
    }

    fun prevProfile() {
        if (selected > 0) {
            selected--
            rebuildSection()
            onProfileChanged?.invoke(profiles[selected])
        }
    }

    private fun fitRect(l: Float, t: Float, r: Float, b: Float, aspect: Float): RectF {
        val aw = (r - l).coerceAtLeast(1f)
        val ah = (b - t).coerceAtLeast(1f)
        var w = aw
        var h = w / aspect
        if (h > ah) {
            h = ah
            w = h * aspect
        }
        return RectF(l + (aw - w) / 2f, t + (ah - h) / 2f,
            l + (aw + w) / 2f, t + (ah + h) / 2f)
    }

    private fun mapRect() = fitRect(width * 0.03f, height * 0.17f,
        width * 0.97f, height * 0.63f, 2f)

    private fun sectionRect() = fitRect(width * 0.03f, height * 0.70f,
        width * 0.97f, height * 0.94f, SECTION_W.toFloat() / SECTION_H)

    private fun mapPoint(x: Double, y: Double): Pair<Float, Float> {
        val r = mapRect()
        return (r.left + (x / MAP_X_M).toFloat() * r.width()) to
                (r.bottom - (y / MAP_Y_M).toFloat() * r.height())
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val w = View.MeasureSpec.getSize(widthMeasureSpec)
        // Высота следует за шириной: карта 2:1 и разрез 4:1 не растягиваются,
        // а на узком телефоне остаётся достаточно места для подписей.
        val desired = (w * 0.86f + dp(140f)).toInt().coerceAtLeast(dp(380f).toInt())
        setMeasuredDimension(w, resolveSize(desired, heightMeasureSpec))
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        // Размер влияет только на масштабирование готовых bitmap, не на расчёт.
        invalidate()
    }

    override fun onDraw(c: Canvas) {
        super.onDraw(c)
        c.drawColor(Color.rgb(250, 250, 250))

        label.textSize = dp(13f)
        c.drawText("Структурная карта отражающего горизонта", dp(10f), dp(20f), label)
        small.textSize = dp(11f)
        c.drawText("V ср ${velocity.toInt()}   Качество ${quality.toInt()}   Угол ${angle.toInt()}°",
            dp(10f), dp(42f), small)
        c.drawText("Координаты профиля / Профиль ${selected + 1}", dp(10f), dp(60f), small)

        val mr = mapRect()
        val bmp = mapBitmap
        if (bmp != null) {
            c.drawBitmap(bmp, null, mr, bitmapPaint)
        } else {
            c.drawRect(mr, Paint().apply { color = Color.rgb(230, 238, 242) })
        }
        for (i in 0..8) {
            val x = mr.left + mr.width() * i / 8f
            c.drawLine(x, mr.top, x, mr.bottom, grid)
        }
        for (i in 0..10) {
            val y = mr.top + mr.height() * i / 10f
            c.drawLine(mr.left, y, mr.right, y, grid)
        }
        val xLabel = "X, м"
        c.drawText(xLabel, mr.right - small.measureText(xLabel), mr.top - dp(5f), small)

        for ((i, p) in profiles.withIndex()) {
            val a = mapPoint(p.x0, p.y0)
            val b = mapPoint(p.x1, p.y1)
            val pn = if (i == selected) selectedLine else line
            c.drawLine(a.first, a.second, b.first, b.second, pn)
            c.drawCircle(a.first, a.second, dp(4f), pn)
            c.drawCircle(b.first, b.second, dp(4f), pn)
        }
        val ds = dragStart
        val dc = dragCur
        if (ds != null && dc != null) {
            c.drawLine(ds.first, ds.second, dc.first, dc.second, selectedLine)
        }

        val sr = sectionRect()
        val sb = sectionBitmap
        if (sb != null) {
            c.drawBitmap(sb, null, sr, bitmapPaint)
        } else {
            c.drawRect(sr, Paint().apply { color = Color.WHITE })
        }
        c.drawRect(sr, border)
        small.textSize = dp(11f)
        c.drawText("Временной разрез", sr.left, sr.top - dp(6f), small)
        val traces = "трассы · $sectionTraces"
        c.drawText(traces, sr.right - small.measureText(traces), sr.top - dp(6f), small)

        // 0x468780: HACHA — горизонтальная красная черточка 12×4 в pix Image2.
        val span = (sectionTMax - sectionTMin).coerceAtLeast(1e-6f)
        for (pk in profiles.getOrNull(selected)?.picks.orEmpty()) {
            val px = (pk.trace / SECTION_PICK_TRACES * SECTION_W).toFloat()
            val py = (((pk.time - sectionTMin) / span) * SECTION_H)
                .coerceIn(0.0, SECTION_H.toDouble()).toFloat()
            if (px < -6f || px > SECTION_W + 6f) continue
            c.drawRect(RectF(
                sr.left + (px - 6f) / SECTION_W * sr.width(),
                sr.top + (py - 2f) / SECTION_H * sr.height(),
                sr.left + (px + 6f) / SECTION_W * sr.width(),
                sr.top + (py + 2f) / SECTION_H * sr.height()
            ), pickPaint)
        }

        small.textSize = dp(10f)
        c.drawText("Rust version Fold by Lion 2026", dp(10f), height - dp(6f), small)
    }

    override fun onTouchEvent(e: MotionEvent): Boolean {
        val x = e.x
        val y = e.y
        val mr = mapRect()
        val sr = sectionRect()
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                if (mr.contains(x, y)) {
                    dragStart = x to y
                    dragCur = x to y
                    // Родительский ScrollView не должен перехватывать рисование профиля.
                    parent.requestDisallowInterceptTouchEvent(true)
                } else if (sr.contains(x, y)) {
                    val trace = ((x - sr.left) / sr.width() * SECTION_PICK_TRACES)
                        .coerceIn(0.0, SECTION_PICK_TRACES - 1.0)
                    val py = ((y - sr.top) / sr.height() * SECTION_H)
                        .coerceIn(0f, SECTION_H.toFloat())
                    val time = sectionTMin + (py / SECTION_H) * (sectionTMax - sectionTMin)
                    if (profiles.isEmpty()) {
                        profiles.add(FProfile(100.0, 2000.0, 3100.0, 2000.0))
                        onProfileChanged?.invoke(profiles[selected])
                    }
                    profiles[selected].picks.add(FPick(trace, time.toDouble()))
                    profiles[selected].picks.sortBy { it.trace }
                    // Пик — это только маркер поверх готового Image2.
                    invalidate()
                    onProfileChanged?.invoke(profiles[selected])
                    onStatus?.invoke("Пик: трасса %.1f, t %.3f с".format(trace, time))
                }
                invalidate()
                return true
            }
            MotionEvent.ACTION_MOVE -> {
                if (dragStart != null) {
                    dragCur = x to y
                    invalidate()
                }
                return true
            }
            MotionEvent.ACTION_UP -> {
                val a = dragStart
                val b = dragCur
                if (a != null && b != null &&
                    abs(a.first - b.first) + abs(a.second - b.second) > 20f
                ) {
                    val x0 = ((a.first - mr.left) / mr.width() * MAP_X_M)
                        .coerceIn(0.0, MAP_X_M)
                    val y0 = (MAP_Y_M - (a.second - mr.top) / mr.height() * MAP_Y_M)
                        .coerceIn(0.0, MAP_Y_M)
                    val x1 = ((b.first - mr.left) / mr.width() * MAP_X_M)
                        .coerceIn(0.0, MAP_X_M)
                    val y1 = (MAP_Y_M - (b.second - mr.top) / mr.height() * MAP_Y_M)
                        .coerceIn(0.0, MAP_Y_M)
                    if (profiles.size >= MAX_PROFILES) {
                        onStatus?.invoke("Максимум $MAX_PROFILES профилей")
                    } else {
                        selected = profiles.size
                        profiles.add(FProfile(x0, y0, x1, y1))
                        // Карта от профилей не зависит, пересчитываем только разрез.
                        rebuildSection()
                        onProfileChanged?.invoke(profiles[selected])
                        onStatus?.invoke("Профиль ${selected + 1} добавлен")
                    }
                }
                dragStart = null
                dragCur = null
                parent.requestDisallowInterceptTouchEvent(false)
                invalidate()
                return true
            }
            MotionEvent.ACTION_CANCEL -> {
                dragStart = null
                dragCur = null
                parent.requestDisallowInterceptTouchEvent(false)
                invalidate()
                return true
            }
        }
        return super.onTouchEvent(e)
    }
}
