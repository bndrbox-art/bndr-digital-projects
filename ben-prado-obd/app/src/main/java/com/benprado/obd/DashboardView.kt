package com.benprado.obd

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PorterDuff
import android.graphics.PorterDuffXfermode
import android.graphics.RadialGradient
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.SweepGradient
import android.graphics.Typeface
import android.view.MotionEvent
import android.view.View
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.min
import kotlin.math.sin

enum class DriveMode { NORMAL, SPORT }

/**
 * لوحة قيادة فاخرة بمستوى معارض السيارات الحديثة:
 * خلفية معرض داكنة، سيارة حقيقية بظل أرضي ناعم وانعكاس خفيف،
 * عدادات أقواس رقمية متوهجة متدرجة، بطاقات زجاجية.
 * وضعان فقط: عادي ورياضي.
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

    var doorsOpen = false
        set(v) { field = v; postInvalidate() }

    // لفّ السيارة: دخلة ناعمة عند الفتح + سحب بالإصبع بين الزوايا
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

    // لوحة ألوان فاخرة: عادي سماوي/ذهبي، رياضي ناري راقٍ
    private fun accentA() = if (mode == DriveMode.SPORT) 0xFFFF7A18.toInt() else 0xFF38E1FF.toInt()
    private fun accentB() = if (mode == DriveMode.SPORT) 0xFFFF2D55.toInt() else 0xFFD8B36A.toInt()
    private val ivory = 0xFFF4F1EA.toInt()
    private val muted = 0xFF9AA7B4.toInt()

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        try {
            drawAll(canvas)
        } catch (t: Throwable) {
            canvas.drawColor(0xFF0A0D11.toInt())
            text.color = ivory; text.textSize = 42f
            canvas.drawText("Ben Prado", width / 2f, height / 2f, text)
        }
    }

    private fun drawAll(c: Canvas) {
        val w = width.toFloat(); val h = height.toFloat()
        if (!introDone) {
            val t = (System.currentTimeMillis() - introStart) / 2400f
            if (t >= 1f) { angle = 0f; introDone = true } else {
                val e = 1f - (1f - t) * (1f - t) * (1f - t)
                angle = 360f * e
                postInvalidateDelayed(16)
            }
        }
        drawShowroom(c, w, h)
        if (w > h) {
            val stageW = w * 0.50f
            drawCarStage(c, 0f, 0f, stageW, h)
            val rx = stageW + 6f; val rw = w - rx - 14f
            val gaugeH = h * 0.54f
            drawGauge(c, rx + rw * 0.25f, gaugeH / 2 + 10f, min(rw * 0.235f, gaugeH * 0.47f),
                state.rpm / 6000f, "${state.rpm}", S.rpm, state.rpm > 4500)
            drawGauge(c, rx + rw * 0.75f, gaugeH / 2 + 10f, min(rw * 0.235f, gaugeH * 0.47f),
                state.speed / 240f, "${state.speed}", "${S.speed} ${S.kmh}", state.speed > 140)
            drawTiles(c, rx, gaugeH + 18f, rw, h * 0.19f)
            drawGraph(c, rx, h * 0.79f, rw, h * 0.185f)
        } else {
            val stageH = h * 0.33f
            drawCarStage(c, 0f, 0f, w, stageH)
            val gy = stageH + h * 0.165f
            drawGauge(c, w * 0.26f, gy, min(w * 0.225f, h * 0.145f),
                state.rpm / 6000f, "${state.rpm}", S.rpm, state.rpm > 4500)
            drawGauge(c, w * 0.74f, gy, min(w * 0.225f, h * 0.145f),
                state.speed / 240f, "${state.speed}", "${S.speed} ${S.kmh}", state.speed > 140)
            drawTiles(c, 14f, stageH + h * 0.325f, w - 28f, h * 0.165f)
            drawGraph(c, 14f, h * 0.845f, w - 28f, h * 0.13f)
        }
        drawWarnings(c, w)
    }

    /** خلفية معرض داكنة: فحمي متدرج، إضاءة علوية ناعمة، أرضية عاكسة هادئة. */
    private fun drawShowroom(c: Canvas, w: Float, h: Float) {
        val top = if (mode == DriveMode.SPORT) 0xFF17100E.toInt() else 0xFF10151C.toInt()
        val mid = if (mode == DriveMode.SPORT) 0xFF0D0A0B.toInt() else 0xFF0A0E14.toInt()
        val bot = 0xFF05070A.toInt()
        fill.shader = LinearGradient(0f, 0f, 0f, h, intArrayOf(top, mid, bot),
            floatArrayOf(0f, 0.62f, 1f), Shader.TileMode.CLAMP)
        c.drawRect(0f, 0f, w, h, fill)
        fill.shader = null
        // بقعة إضاءة معرض خلف السيارة
        val glowCx = if (w > h) w * 0.24f else w * 0.5f
        val glowCy = if (w > h) h * 0.42f else h * 0.20f
        val glowR = maxOf(w, h) * 0.55f
        val glowColor = if (mode == DriveMode.SPORT) 0x33FF6A2A else 0x2E7FD4FF
        fill.shader = RadialGradient(glowCx, glowCy, glowR,
            intArrayOf(glowColor.toInt(), 0x00000000), floatArrayOf(0f, 1f), Shader.TileMode.CLAMP)
        c.drawRect(0f, 0f, w, h, fill)
        fill.shader = null
        // خط ذهبي شعري أعلى الشاشة
        fill.shader = LinearGradient(0f, 0f, w, 0f,
            intArrayOf(0x00D8B36A, 0x99D8B36A.toInt(), 0x00D8B36A), null, Shader.TileMode.CLAMP)
        c.drawRect(0f, 0f, w, 2f, fill)
        fill.shader = null
    }

    private fun glass(c: Canvas, rect: RectF, radius: Float = 26f) {
        fill.color = 0x14FFFFFF
        c.drawRoundRect(rect, radius, radius, fill)
        // لمعة زجاج علوية
        fill.shader = LinearGradient(0f, rect.top, 0f, rect.top + rect.height() * 0.5f,
            intArrayOf(0x1AFFFFFF, 0x00FFFFFF), null, Shader.TileMode.CLAMP)
        c.drawRoundRect(rect, radius, radius, fill)
        fill.shader = null
        stroke.color = 0x33FFFFFF; stroke.strokeWidth = 1.2f
        c.drawRoundRect(rect, radius, radius, stroke)
    }

    private fun drawCarStage(c: Canvas, x: Float, y: Float, w: Float, h: Float) {
        // بدون أي مستطيل أو إطار: السيارة على مشهد المعرض ملء المساحة
        stageRect = RectF(x, y, x + w, y + h)
        val floorY = y + h * 0.82f
        // أرضية عاكسة هادئة تذوب في الخلفية، بلا حدود مرئية
        fill.shader = LinearGradient(0f, floorY, 0f, y + h,
            intArrayOf(0x1FFFFFFF, 0x00000000), null, Shader.TileMode.CLAMP)
        c.drawRect(x, floorY, x + w, y + h, fill)
        fill.shader = null
        drawCar(c, x, y, w, h, floorY)
        // اسم الوضع عائم بهدوء أسفل المشهد
        text.color = muted; text.textSize = min(26f, h * 0.045f)
        text.typeface = Typeface.DEFAULT
        c.drawText(if (mode == DriveMode.SPORT) S.sportMode else S.normalMode,
            x + w / 2f, y + h - 16f, text)
        text.typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
    }

    /** السيارة بظل أرضي واقعي ناعم وانعكاس خفيف، تلف بين الزوايا بالسحب. */
    private fun drawCar(c: Canvas, x: Float, y: Float, w: Float, h: Float, floorY: Float) {
        fun place(bmp: Bitmap?, alpha: Int, flip: Boolean = false) {
            if (bmp == null || alpha <= 0) return
            val scale = min(w * 0.96f / bmp.width, h * 0.70f / bmp.height)
            val dw = bmp.width * scale; val dh = bmp.height * scale
            val left = x + (w - dw) / 2f
            val top = floorY - dh + h * 0.015f
            // ظل أرضي أسود ناعم متعدد الطبقات (لا دائرة بيضاء)
            for (i in 5 downTo 1) {
                fill.color = Color.BLACK
                fill.alpha = (alpha * 0.10f).toInt()
                val sw = dw * (0.78f + i * 0.035f)
                val sh = dh * (0.05f + i * 0.012f)
                c.drawOval(RectF(x + (w - sw) / 2f, floorY - sh * 0.35f,
                    x + (w + sw) / 2f, floorY + sh), fill)
            }
            fill.alpha = 255
            // انعكاس أرضي خفيف يتلاشى
            val layer = c.saveLayer(RectF(left, floorY, left + dw, floorY + dh * 0.42f), null)
            val m = Matrix()
            m.setScale(if (flip) -1f else 1f, -1f, x + w / 2f, floorY)
            fill.alpha = (alpha * 0.20f).toInt()
            c.drawBitmap(bmp, m, fill)
            fill.alpha = 255
            fill.shader = LinearGradient(0f, floorY, 0f, floorY + dh * 0.42f,
                intArrayOf(0xB3FFFFFF.toInt(), 0x00FFFFFF), null, Shader.TileMode.CLAMP)
            fill.xfermode = PorterDuffXfermode(PorterDuff.Mode.DST_IN)
            c.drawRect(left, floorY, left + dw, floorY + dh * 0.42f, fill)
            fill.xfermode = null; fill.shader = null
            c.restoreToCount(layer)
            // السيارة نفسها
            fill.alpha = alpha
            if (flip) {
                c.save(); c.scale(-1f, 1f, x + w / 2f, 0f)
                c.drawBitmap(bmp, null, RectF(left, top, left + dw, top + dh), fill)
                c.restore()
            } else {
                c.drawBitmap(bmp, null, RectF(left, top, left + dw, top + dh), fill)
            }
            fill.alpha = 255
        }
        if (doorsOpen) { place(carDoors, 255); return }
        val views = listOf(
            Triple(carFront, false, 0f), Triple(carSide, false, 90f),
            Triple(carRear, false, 180f), Triple(carSide, true, 270f)
        )
        val a = ((angle % 360f) + 360f) % 360f
        val idx = (a / 90f).toInt() % 4
        val frac = (a % 90f) / 90f
        val cur = views[idx]; val next = views[(idx + 1) % 4]
        val squeeze = 1f - 0.16f * sin(frac * Math.PI).toFloat()
        c.save(); c.scale(squeeze, 1f, x + w / 2f, 0f)
        place(cur.first, (255 * (1f - frac)).toInt(), cur.second)
        place(next.first, (255 * frac).toInt(), next.second)
        c.restore()
    }

    /** عدّاد أكشن سباق: أقواس مقسّمة حادة، إبرة مضيئة، منطقة حمراء، إحساس سرعة. */
    private fun drawGauge(c: Canvas, cx: Float, cy: Float, r: Float, fracRaw: Float,
                          value: String, label: String, alert: Boolean) {
        val frac = fracRaw.coerceIn(0f, 1f)
        val sport = mode == DriveMode.SPORT
        // قرص داكن حاد الحواف مع حلقة خارجية رفيعة
        fill.shader = RadialGradient(cx, cy - r * 0.25f, r * 1.25f,
            intArrayOf(0xFF1A212B.toInt(), 0xFF070A0F.toInt()), null, Shader.TileMode.CLAMP)
        c.drawCircle(cx, cy, r * 1.02f, fill)
        fill.shader = null
        stroke.color = 0x40FFFFFF; stroke.strokeWidth = 1.4f
        c.drawCircle(cx, cy, r * 1.02f, stroke)
        // شقوق أكشن مائلة أعلى القرص
        stroke.strokeCap = Paint.Cap.BUTT
        for (i in 0..2) {
            stroke.color = if (sport) 0xFFFF5A1F.toInt() else accentA()
            stroke.strokeWidth = r * 0.035f
            val sx = cx - r * 0.34f + i * r * 0.30f
            c.drawLine(sx, cy - r * 0.94f, sx + r * 0.16f, cy - r * 0.80f, stroke)
        }
        // أقواس مقسّمة (segments) حادة: 30 قطعة، المضاء منها حتى القيمة
        val segs = 30
        val arc = RectF(cx - r * 0.86f, cy - r * 0.86f, cx + r * 0.86f, cy + r * 0.86f)
        val lit = (frac * segs).toInt()
        for (i in 0 until segs) {
            val t = i / (segs - 1f)
            val start = 135f + t * 270f
            val sweep = 270f / segs - 2.2f
            stroke.strokeWidth = r * (0.10f + t * 0.05f)
            stroke.strokeCap = Paint.Cap.BUTT
            if (i < lit || (i == lit && frac > 0f)) {
                // تدرج أكشن: سماوي/أخضر ثم أصفر ثم أحمر في المنطقة الخطرة
                stroke.color = when {
                    alert || t > 0.82f -> 0xFFFF2D2D.toInt()
                    t > 0.62f -> 0xFFFFB300.toInt()
                    sport -> if (t > 0.35f) 0xFFFF7A18.toInt() else 0xFFFFC400.toInt()
                    t > 0.35f -> 0xFF00E5A0.toInt()
                    else -> 0xFF00CFFF.toInt()
                }
                stroke.setShadowLayer(r * 0.07f, 0f, 0f, stroke.color)
            } else {
                stroke.color = if (t > 0.82f) 0x33FF2D2D else 0x1FFFFFFF
                stroke.clearShadowLayer()
            }
            c.drawArc(arc, start, sweep, false, stroke)
        }
        stroke.clearShadowLayer()
        // تدريج رقمي حول القوس
        text.color = 0xFF8B98A5.toInt(); text.textSize = r * 0.13f
        text.typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
        for (i in 0..6) {
            val ang = Math.toRadians((135 + i * 45).toDouble())
            val num = if (label.contains("km") || label.contains("السرعة")) "${i * 40}" else "${i}"
            c.drawText(num, cx + (r * 0.66f * cos(ang)).toFloat(),
                cy + (r * 0.66f * sin(ang)).toFloat() + r * 0.045f, text)
        }
        // إبرة مضيئة حادة من المركز لرأس القوس
        val needleAng = Math.toRadians((135f + 270f * frac).toDouble())
        val nx = cx + (r * 0.80f * cos(needleAng)).toFloat()
        val ny = cy + (r * 0.80f * sin(needleAng)).toFloat()
        val needleColor = if (alert) 0xFFFF2D2D.toInt() else if (sport) 0xFFFF7A18.toInt() else 0xFF00E5FF.toInt()
        stroke.color = needleColor; stroke.strokeWidth = r * 0.035f
        stroke.strokeCap = Paint.Cap.ROUND
        stroke.setShadowLayer(r * 0.10f, 0f, 0f, needleColor)
        c.drawLine(cx, cy, nx, ny, stroke)
        stroke.clearShadowLayer()
        fill.color = 0xFF11161D.toInt()
        c.drawCircle(cx, cy, r * 0.085f, fill)
        stroke.color = needleColor; stroke.strokeWidth = r * 0.025f
        c.drawCircle(cx, cy, r * 0.085f, stroke)
        // الرقم والعنوان تحت المركز، داخل القرص تمامًا
        text.color = ivory; text.textSize = r * 0.36f
        c.drawText(value, cx, cy + r * 0.50f, text)
        text.color = muted; text.textSize = r * 0.145f
        text.typeface = Typeface.DEFAULT
        c.drawText(label, cx, cy + r * 0.72f, text)
        text.typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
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
        val cols = 3; val gap = 10f
        val tw = (w - gap * (cols - 1)) / cols; val th = (h - gap) / 2f
        tiles.forEachIndexed { i, (label, value, alert) ->
            val tx = x + (i % cols) * (tw + gap)
            val ty = y + (i / cols) * (th + gap)
            val rect = RectF(tx, ty, tx + tw, ty + th)
            glass(c, rect, 18f)
            if (alert) {
                stroke.color = 0x99FF5A5A.toInt(); stroke.strokeWidth = 1.6f
                c.drawRoundRect(rect, 18f, 18f, stroke)
            }
            val cxTile = tx + tw / 2f
            // العنوان: يُصغَّر حتى يدخل عرض البلاطة، ومتمركز عموديًا بمقاييس الخط
            text.typeface = Typeface.DEFAULT
            text.color = muted
            text.textSize = min(24f, th * 0.27f)
            while (text.measureText(label) > tw - 18f && text.textSize > 11f) text.textSize -= 1f
            val lm = text.fontMetrics
            c.drawText(label, cxTile, ty + th * 0.30f - (lm.ascent + lm.descent) / 2f, text)
            // القيمة: داخل البلاطة حتمًا، متمركزة أفقيًا وعموديًا
            text.typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
            text.color = if (alert) 0xFFFF8A8A.toInt() else ivory
            text.textSize = min(42f, th * 0.46f)
            while (text.measureText(value) > tw - 16f && text.textSize > 13f) text.textSize -= 1f
            val vm = text.fontMetrics
            c.drawText(value, cxTile, ty + th * 0.72f - (vm.ascent + vm.descent) / 2f, text)
        }
    }

    private fun drawGraph(c: Canvas, x: Float, y: Float, w: Float, h: Float) {
        val rect = RectF(x, y, x + w, y + h)
        glass(c, rect, 20f)
        textLeft.color = muted; textLeft.textSize = min(23f, h * 0.21f)
        val trip = TripRecorder.current
        val info = if (trip != null) "  •  ${"%.1f".format(trip.distanceKm)} km  •  ${trip.durationSec / 60}m" else ""
        c.drawText(S.liveGraph + info, x + 16f, y + h * 0.27f, textLeft)
        val samples = trip?.samples?.takeLast(180).orEmpty()
        if (samples.size < 2) {
            text.color = 0xFF6B7885.toInt(); text.textSize = min(25f, h * 0.23f)
            text.typeface = Typeface.DEFAULT
            c.drawText(if (S.arabic) "المنحنى يظهر بعد الاتصال وبدء السواقة" else "Curve appears after connecting & driving",
                x + w / 2f, y + h * 0.70f, text)
            text.typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
            return
        }
        val top = y + h * 0.36f; val bottom = y + h - 12f
        val line = Path(); val area = Path()
        samples.forEachIndexed { i, s ->
            val px = x + 14f + (w - 28f) * i / (samples.size - 1)
            val py = bottom - (bottom - top) * (s.rpm / 6000f).coerceIn(0f, 1f)
            if (i == 0) { line.moveTo(px, py); area.moveTo(px, bottom); area.lineTo(px, py) }
            else { line.lineTo(px, py); area.lineTo(px, py) }
        }
        area.lineTo(x + w - 14f, bottom); area.close()
        fill.shader = LinearGradient(0f, top, 0f, bottom,
            intArrayOf((accentA() and 0x00FFFFFF) or 0x55000000, 0x00000000), null, Shader.TileMode.CLAMP)
        c.drawPath(area, fill); fill.shader = null
        stroke.color = accentA(); stroke.strokeWidth = 3f; stroke.strokeJoin = Paint.Join.ROUND
        stroke.strokeCap = Paint.Cap.ROUND
        stroke.setShadowLayer(8f, 0f, 0f, accentA())
        c.drawPath(line, stroke)
        stroke.clearShadowLayer()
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
        c.drawRoundRect(RectF(w * 0.08f, 10f, w * 0.92f, 10f + bh), 16f, 16f, fill)
        text.color = Color.WHITE; text.textSize = 28f
        msgs.forEachIndexed { i, m -> c.drawText(m, w / 2f, 44f + i * 52f, text) }
        postInvalidateDelayed(520)
    }
}
