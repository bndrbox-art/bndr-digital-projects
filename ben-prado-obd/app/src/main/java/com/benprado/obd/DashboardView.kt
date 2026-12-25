package com.benprado.obd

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
import android.graphics.Typeface
import android.view.MotionEvent
import android.view.View
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.min
import kotlin.math.sin

enum class DriveMode { NORMAL, SPORT }

/**
 * لوحة القيادة: صورة برادو الحقيقية (PNG بدون خلفية) على وضعين فقط —
 * عادي (ظلط/أسفلت) ورياضي — عدادات دائرية، بلاطات، منحنى RPM حي، تنبيهات.
 */
class DashboardView(context: Context) : View(context) {

    var state: PradoState = PradoState()
        set(value) { field = value; postInvalidate() }

    var mode: DriveMode = DriveMode.NORMAL
        set(value) { field = value; postInvalidate() }

    private fun loadAsset(name: String): Bitmap? = runCatching {
        context.assets.open(name).use { BitmapFactory.decodeStream(it) }
    }.getOrNull()
    private val carFront = loadAsset("prado.png")
    private val carSide = loadAsset("prado-side.png")
    private val carRear = loadAsset("prado-rear.png")
    private val carDoors = loadAsset("prado-doors.png")

    // حالات بصرية يدوية (الأبواب/الهزرد الحقيقية غير مضمونة عبر OBD قياسي في برادو 2006)
    var doorsOpen = false
        set(v) { field = v; postInvalidate() }
    var hazard = false
        set(v) { field = v; postInvalidate() }
    var lights = false
        set(v) { field = v; postInvalidate() }

    // لفّ السيارة: دخلة 360 عند الفتح + سحب بالإصبع بين الزوايا
    private var angle = 0f
    private val introStart = System.currentTimeMillis()
    private var introDone = false
    private var stageRect = RectF()
    private var lastTouchX = 0f

    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (!stageRect.contains(event.x, event.y)) return super.onTouchEvent(event)
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> { lastTouchX = event.x; introDone = true; return true }
            MotionEvent.ACTION_MOVE -> {
                angle = (angle + (event.x - lastTouchX) * 0.45f) % 360f
                if (angle < 0) angle += 360f
                lastTouchX = event.x
                postInvalidate()
                return true
            }
        }
        return true
    }

    private val fill = Paint(Paint.ANTI_ALIAS_FLAG)
    private val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val text = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
        textAlign = Paint.Align.CENTER
    }
    private val textLeft = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        typeface = Typeface.DEFAULT
        textAlign = Paint.Align.LEFT
    }

    private fun accent() = if (mode == DriveMode.SPORT) 0xFFFF3B30.toInt() else 0xFF00D4FF.toInt()

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        try {
            drawAll(canvas)
        } catch (t: Throwable) {
            canvas.drawColor(0xFF072B52.toInt())
            text.color = Color.WHITE; text.textSize = 42f
            canvas.drawText("Ben Prado", width / 2f, height / 2f, text)
        }
    }

    private fun drawAll(c: Canvas) {
        val w = width.toFloat(); val h = height.toFloat()
        if (!introDone) {
            val t = (System.currentTimeMillis() - introStart) / 2600f
            if (t >= 1f) { angle = 0f; introDone = true } else {
                val e = 1f - (1f - t) * (1f - t)
                angle = 360f * e
                postInvalidateDelayed(16)
            }
        }
        drawBackground(c, w, h)
        if (w > h) {
            val stageW = w * 0.46f
            drawCarStage(c, 12f, 12f, stageW - 12f, h - 24f)
            val rx = stageW + 8f; val rw = w - rx - 12f
            val gaugeH = h * 0.52f
            drawGauge(c, rx + rw * 0.25f, gaugeH / 2 + 8f, min(rw * 0.23f, gaugeH * 0.46f),
                state.rpm / 6000f, "${state.rpm}", S.rpm, state.rpm > 4500)
            drawGauge(c, rx + rw * 0.75f, gaugeH / 2 + 8f, min(rw * 0.23f, gaugeH * 0.46f),
                state.speed / 200f, "${state.speed}", "${S.speed} ${S.kmh}", state.speed > 140)
            drawTiles(c, rx, gaugeH + 16f, rw, h * 0.20f)
            drawGraph(c, rx, h * 0.78f, rw, h * 0.19f)
        } else {
            val stageH = h * 0.34f
            drawCarStage(c, 12f, 12f, w - 24f, stageH)
            val gy = stageH + h * 0.17f
            drawGauge(c, w * 0.26f, gy, min(w * 0.22f, h * 0.15f),
                state.rpm / 6000f, "${state.rpm}", S.rpm, state.rpm > 4500)
            drawGauge(c, w * 0.74f, gy, min(w * 0.22f, h * 0.15f),
                state.speed / 200f, "${state.speed}", "${S.speed} ${S.kmh}", state.speed > 140)
            drawTiles(c, 12f, stageH + h * 0.33f, w - 24f, h * 0.17f)
            drawGraph(c, 12f, h * 0.845f, w - 24f, h * 0.135f)
        }
        drawWarnings(c, w)
    }

    private fun drawBackground(c: Canvas, w: Float, h: Float) {
        val colors = if (mode == DriveMode.SPORT)
            intArrayOf(0xFF2B0605.toInt(), 0xFF12060A.toInt(), 0xFF050208.toInt())
        else
            intArrayOf(0xFF072B52.toInt(), 0xFF031124.toInt(), 0xFF010711.toInt())
        fill.shader = LinearGradient(0f, 0f, 0f, h, colors, null, Shader.TileMode.CLAMP)
        c.drawRect(0f, 0f, w, h, fill)
        fill.shader = null
        stroke.color = accent(); stroke.alpha = 22; stroke.strokeWidth = 1f
        var x = 0f
        while (x < w) { c.drawLine(x, 0f, x, h, stroke); x += 56f }
        var y = 0f
        while (y < h) { c.drawLine(0f, y, w, y, stroke); y += 56f }
        stroke.alpha = 255
    }

    private fun drawCarStage(c: Canvas, x: Float, y: Float, w: Float, h: Float) {
        val rect = RectF(x, y, x + w, y + h)
        stageRect = rect
        val sky = if (mode == DriveMode.SPORT)
            intArrayOf(0xFF450A0A.toInt(), 0xFF1F0A12.toInt())
        else
            intArrayOf(0xFF0B3B6E.toInt(), 0xFF07203D.toInt())
        fill.shader = LinearGradient(0f, y, 0f, y + h, sky, null, Shader.TileMode.CLAMP)
        c.drawRoundRect(rect, 22f, 22f, fill)
        fill.shader = null

        val roadY = y + h * 0.78f
        c.save()
        c.clipPath(Path().apply { addRoundRect(rect, 22f, 22f, Path.Direction.CW) })
        fill.color = if (mode == DriveMode.SPORT) 0xFF1A1A1E.toInt() else 0xFF23272E.toInt()
        val road = Path().apply {
            moveTo(x, y + h); lineTo(x + w * 0.08f, roadY); lineTo(x + w * 0.92f, roadY); lineTo(x + w, y + h); close()
        }
        c.drawPath(road, fill)
        fill.color = if (mode == DriveMode.SPORT) 0xFFFF3B30.toInt() else 0xFFFACC15.toInt()
        val dashW = w * 0.09f
        var dx = x + w * 0.06f
        while (dx < x + w * 0.94f) {
            c.drawRect(dx, y + h * 0.90f, dx + dashW, y + h * 0.925f, fill)
            dx += dashW * 1.8f
        }
        fill.color = accent(); fill.alpha = if (state.connected) 70 else 40
        c.drawOval(RectF(x + w * 0.14f, roadY + h * 0.02f, x + w * 0.86f, roadY + h * 0.13f), fill)
        fill.alpha = 255
        drawCar(c, x, y, w, h, roadY)
        c.restore()
        stroke.color = accent(); stroke.alpha = 160; stroke.strokeWidth = 2f
        c.drawRoundRect(rect, 22f, 22f, stroke)
        stroke.alpha = 255
        text.color = Color.WHITE; text.textSize = min(30f, h * 0.055f)
        c.drawText(if (mode == DriveMode.SPORT) S.sportMode else S.normalMode, x + w / 2f, y + h - 14f, text)
    }

    /** السيارة تلف بين الزوايا بانتقال ناعم (crossfade) + أبواب/أنوار/هزرد. */
    private fun drawCar(c: Canvas, x: Float, y: Float, w: Float, h: Float, roadY: Float) {
        fun place(bmp: Bitmap?, alpha: Int, flip: Boolean = false) {
            if (bmp == null || alpha <= 0) return
            val scale = min(w * 0.94f / bmp.width, h * 0.72f / bmp.height)
            val dw = bmp.width * scale; val dh = bmp.height * scale
            val left = x + (w - dw) / 2f
            val top = roadY + h * 0.055f - dh
            fill.alpha = alpha
            if (flip) {
                c.save(); c.scale(-1f, 1f, x + w / 2f, 0f)
                c.drawBitmap(bmp, null, RectF(left, top, left + dw, top + dh), fill)
                c.restore()
            } else {
                c.drawBitmap(bmp, null, RectF(left, top, left + dw, top + dh), fill)
            }
            fill.alpha = 255
            drawLamps(c, left, top, dw, dh)
        }
        if (doorsOpen) { place(carDoors, 255); return }
        // زوايا: 0 أمامي، 90 جانبي، 180 خلفي، 270 جانبي معكوس
        val views = listOf(
            Triple(carFront, false, 0f), Triple(carSide, false, 90f),
            Triple(carRear, false, 180f), Triple(carSide, true, 270f)
        )
        val a = ((angle % 360f) + 360f) % 360f
        val idx = (a / 90f).toInt() % 4
        val frac = (a % 90f) / 90f
        val cur = views[idx]; val next = views[(idx + 1) % 4]
        // ضغط أفقي خفيف أثناء اللف يعطي إحساس الدوران
        val squeeze = 1f - 0.18f * kotlin.math.sin(frac * Math.PI).toFloat()
        c.save(); c.scale(squeeze, 1f, x + w / 2f, 0f)
        place(cur.first, (255 * (1f - frac)).toInt(), cur.second)
        place(next.first, (255 * frac).toInt(), next.second)
        c.restore()
    }

    /** وميض الهزرد وتوهج الأنوار فوق الصورة. */
    private fun drawLamps(c: Canvas, left: Float, top: Float, dw: Float, dh: Float) {
        val blinkOn = (System.currentTimeMillis() / 450) % 2 == 0L
        if (hazard) postInvalidateDelayed(470)
        fun glow(fx: Float, fy: Float, r: Float, color: Int, alpha: Int) {
            fill.color = color; fill.alpha = alpha
            c.drawCircle(left + dw * fx, top + dh * fy, r, fill)
            fill.alpha = alpha / 3
            c.drawCircle(left + dw * fx, top + dh * fy, r * 2.2f, fill)
            fill.alpha = 255
        }
        val a = ((angle % 360f) + 360f) % 360f
        val frontish = a < 60f || a > 300f || doorsOpen
        val rearish = a in 120f..240f
        if (lights && frontish) {
            glow(0.10f, 0.52f, dw * 0.022f, 0xFFFFF2B0.toInt(), 230)
            glow(0.34f, 0.50f, dw * 0.026f, 0xFFFFF2B0.toInt(), 230)
        }
        if (lights && rearish) {
            glow(0.08f, 0.48f, dw * 0.02f, 0xFFFF2222.toInt(), 220)
            glow(0.92f, 0.48f, dw * 0.02f, 0xFFFF2222.toInt(), 220)
        }
        if (hazard && blinkOn) {
            val amber = 0xFFFF9500.toInt()
            when {
                frontish -> { glow(0.06f, 0.55f, dw * 0.018f, amber, 255); glow(0.38f, 0.53f, dw * 0.018f, amber, 255) }
                rearish -> { glow(0.06f, 0.52f, dw * 0.018f, amber, 255); glow(0.94f, 0.52f, dw * 0.018f, amber, 255) }
                else -> { glow(0.05f, 0.55f, dw * 0.016f, amber, 255); glow(0.95f, 0.55f, dw * 0.016f, amber, 255) }
            }
        }
    }

    private fun drawGauge(c: Canvas, cx: Float, cy: Float, r: Float, fracRaw: Float, value: String, label: String, alert: Boolean) {
        val frac = fracRaw.coerceIn(0f, 1f)
        val arc = RectF(cx - r, cy - r, cx + r, cy + r)
        stroke.strokeWidth = r * 0.13f; stroke.strokeCap = Paint.Cap.ROUND
        stroke.color = 0xFF1E3A56.toInt()
        c.drawArc(arc, 135f, 270f, false, stroke)
        stroke.color = if (alert) 0xFFEF4444.toInt() else accent()
        c.drawArc(arc, 135f, 270f * frac, false, stroke)
        stroke.strokeWidth = 2f; stroke.color = 0xFF93C5FD.toInt()
        for (i in 0..10) {
            val ang = Math.toRadians((135 + i * 27).toDouble())
            val r1 = r * 0.80f; val r2 = r * 0.88f
            c.drawLine(cx + (r1 * cos(ang)).toFloat(), cy + (r1 * sin(ang)).toFloat(),
                cx + (r2 * cos(ang)).toFloat(), cy + (r2 * sin(ang)).toFloat(), stroke)
        }
        text.color = Color.WHITE; text.textSize = r * 0.42f
        c.drawText(value, cx, cy + r * 0.14f, text)
        text.color = 0xFF93C5FD.toInt(); text.textSize = r * 0.17f
        c.drawText(label, cx, cy + r * 0.45f, text)
    }

    private fun drawTiles(c: Canvas, x: Float, y: Float, w: Float, h: Float) {
        val throttleTxt = if (state.throttle >= 0) "${"%.0f".format(state.throttle)}%" else "--"
        val tiles = listOf(
            Triple(S.coolant, "${state.coolant}°C", state.coolant >= 98),
            Triple(S.maf, "%.1f".format(state.maf), false),
            Triple(S.stft, "%.1f".format(state.stft), abs(state.stft) > 10),
            Triple(S.ltft, "%.1f".format(state.ltft), abs(state.ltft) > 10),
            Triple(if (S.arabic) "الدعس" else "Throttle", throttleTxt, state.throttle >= 70),
            Triple(S.battery, state.voltage, false)
        )
        val cols = 3; val gap = 8f
        val tw = (w - gap * (cols - 1)) / cols; val th = (h - gap) / 2f
        tiles.forEachIndexed { i, (label, value, alert) ->
            val tx = x + (i % cols) * (tw + gap)
            val ty = y + (i / cols) * (th + gap)
            val rect = RectF(tx, ty, tx + tw, ty + th)
            fill.color = if (alert) 0x885C1118.toInt() else 0x99061A33.toInt()
            c.drawRoundRect(rect, 14f, 14f, fill)
            stroke.color = if (alert) 0xFFEF4444.toInt() else accent()
            stroke.alpha = 110; stroke.strokeWidth = 1.5f
            c.drawRoundRect(rect, 14f, 14f, stroke); stroke.alpha = 255
            text.color = 0xFF93C5FD.toInt(); text.textSize = min(24f, th * 0.26f)
            c.drawText(label, tx + tw / 2f, ty + th * 0.36f, text)
            text.color = Color.WHITE; text.textSize = min(38f, th * 0.42f)
            c.drawText(value, tx + tw / 2f, ty + th * 0.82f, text)
        }
    }

    private fun drawGraph(c: Canvas, x: Float, y: Float, w: Float, h: Float) {
        val rect = RectF(x, y, x + w, y + h)
        fill.color = 0x99061A33.toInt()
        c.drawRoundRect(rect, 14f, 14f, fill)
        stroke.color = accent(); stroke.alpha = 110; stroke.strokeWidth = 1.5f
        c.drawRoundRect(rect, 14f, 14f, stroke); stroke.alpha = 255
        textLeft.color = 0xFF93C5FD.toInt(); textLeft.textSize = min(24f, h * 0.22f)
        val trip = TripRecorder.current
        val info = if (trip != null) " • ${"%.1f".format(trip.distanceKm)} km • ${trip.durationSec / 60}m" else ""
        c.drawText(S.liveGraph + info, x + 14f, y + h * 0.26f, textLeft)
        val samples = trip?.samples?.takeLast(180).orEmpty()
        if (samples.size < 2) {
            text.color = 0xFF64748B.toInt(); text.textSize = min(26f, h * 0.24f)
            c.drawText(if (S.arabic) "المنحنى يظهر بعد الاتصال وبدء السواقة" else "Curve appears after connecting & driving",
                x + w / 2f, y + h * 0.68f, text)
            return
        }
        val top = y + h * 0.34f; val bottom = y + h - 10f
        val path = Path()
        samples.forEachIndexed { i, s ->
            val px = x + 12f + (w - 24f) * i / (samples.size - 1)
            val py = bottom - (bottom - top) * (s.rpm / 6000f).coerceIn(0f, 1f)
            if (i == 0) path.moveTo(px, py) else path.lineTo(px, py)
        }
        stroke.color = accent(); stroke.strokeWidth = 3f; stroke.strokeJoin = Paint.Join.ROUND
        c.drawPath(path, stroke)
    }

    private fun drawWarnings(c: Canvas, w: Float) {
        val msgs = mutableListOf<String>()
        if (state.connected && state.coolant >= 105) msgs.add(S.hotWarning)
        val volt = state.voltage.replace("V", "").toDoubleOrNull()
        if (state.connected && volt != null && (volt > 15.0 || (volt < 12.4 && state.rpm > 600))) msgs.add(S.voltWarning)
        if (msgs.isEmpty()) return
        val blink = (System.currentTimeMillis() / 500) % 2 == 0L
        fill.color = if (blink) 0xCC991B1B.toInt() else 0xCC7F1D1D.toInt()
        val bh = 52f * msgs.size
        c.drawRoundRect(RectF(w * 0.08f, 10f, w * 0.92f, 10f + bh), 14f, 14f, fill)
        text.color = Color.WHITE; text.textSize = 28f
        msgs.forEachIndexed { i, m -> c.drawText(m, w / 2f, 44f + i * 52f, text) }
        postInvalidateDelayed(520)
    }
}
