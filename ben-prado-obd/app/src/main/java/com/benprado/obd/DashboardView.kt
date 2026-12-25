package com.benprado.obd

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.view.View
import kotlin.math.abs
import kotlin.math.min
import kotlin.math.sin

enum class DriveMode(val label: String, val accent: Int, val top: Int, val bottom: Int) {
    NORMAL("عادي", 0xFF00D4FF.toInt(), 0xFF072B52.toInt(), 0xFF010711.toInt()),
    SPORT("رياضي", 0xFFFF3B30.toInt(), 0xFF2B0A12.toInt(), 0xFF0D0207.toInt()),
    DESERT("صحراء", 0xFFFFB340.toInt(), 0xFF3A2408.toInt(), 0xFF140B02.toInt()),
    ROCK("حجر", 0xFFB8C4CE.toInt(), 0xFF232A30.toInt(), 0xFF07090B.toInt()),
    WATER("ماء", 0xFF2EE6C8.toInt(), 0xFF04343A.toInt(), 0xFF01161A.toInt())
}

/**
 * لوحة القيادة: برادو أبيض مرسوم بالكامل (بدون خلفية، بدون صدام خلفي إضافي،
 * بدون سلة عفش، إطارات عادية) والخلفية تتغير حسب الوضع والسيارة ثابتة.
 */
class DashboardView(context: Context) : View(context) {
    var state: PradoState = PradoState()
        set(v) { field = v; postInvalidate() }
    var mode: DriveMode = DriveMode.NORMAL
        set(v) { field = v; invalidate() }

    private val p = Paint(Paint.ANTI_ALIAS_FLAG)
    private var phase = 0f
    private var drawFailed = false

    init {
        // رسم برمجي: بعض الشاشات الصينية والهواتف الضعيفة تعطي لوحة سوداء
        // مع التسريع العتادي والتدرجات/المسارات المعقدة.
        setLayerType(LAYER_TYPE_SOFTWARE, null)
        // خلفية كحلية مرئية حتى لو فشل الرسم كليًا — لا سواد صامت.
        setBackgroundColor(0xFF072B52.toInt())
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        try {
            drawAll(canvas)
        } catch (t: Throwable) {
            // لا نعيد جدولة الرسم بعد فشل حتى لا ندخل حلقة أخطاء.
            drawFailed = true
            runCatching {
                p.shader = null
                p.style = Paint.Style.FILL
                p.color = Color.WHITE
                p.textAlign = Paint.Align.CENTER
                p.typeface = Typeface.DEFAULT
                p.textSize = 42f
                canvas.drawText("بن برادو", width / 2f, height / 2f - 30f, p)
                p.textSize = 26f
                canvas.drawText("خطأ رسم: ${t.javaClass.simpleName}", width / 2f, height / 2f + 30f, p)
            }
        }
    }

    private fun drawAll(canvas: Canvas) {
        val w = width.toFloat(); val h = height.toFloat()
        if (w <= 0 || h <= 0) return
        phase += 0.016f
        drawBackground(canvas, w, h)

        val landscape = w > h
        // منطقة السيارة
        val carRect = if (landscape) RectF(w * 0.02f, h * 0.16f, w * 0.52f, h * 0.88f)
                      else RectF(w * 0.04f, h * 0.05f, w * 0.96f, h * 0.44f)
        drawPrado(canvas, carRect)

        // بطاقات القياس
        val tiles = listOf(
            Tile("RPM", "${state.rpm}", "دورة/دقيقة"),
            Tile("السرعة", "${state.speed}", "كم/ساعة"),
            Tile("حرارة الماء", "${state.coolant}°", "مئوية", alert = state.connected && state.coolant >= 100),
            Tile("MAF", fmt(state.maf, 1), "غ/ثانية"),
            Tile("STFT", fmt(state.stft, 1) + "%", "تصحيح قصير"),
            Tile("LTFT", fmt(state.ltft, 1) + "%", "تصحيح طويل")
        )
        val area = if (landscape) RectF(w * 0.54f, h * 0.06f, w * 0.985f, h * 0.66f)
                   else RectF(w * 0.03f, h * 0.46f, w * 0.97f, h * 0.76f)
        drawTiles(canvas, area, tiles, cols = 3)

        // شريط التحليل أسفل البطاقات
        val bar = if (landscape) RectF(w * 0.54f, h * 0.69f, w * 0.985f, h * 0.94f)
                  else RectF(w * 0.03f, h * 0.78f, w * 0.97f, h * 0.97f)
        drawAnalysis(canvas, bar)

        if (state.connected && state.coolant >= 105) drawHeatWarning(canvas, w, h)
        // 4 إطارات/ثانية تكفي للحركة ولا تخنق معالج الشاشات الضعيفة
        // (كانت 20 إطارًا رسمًا كاملًا بالتدرجات).
        if (!drawFailed) postInvalidateDelayed(250)
    }

    private data class Tile(val title: String, val value: String, val unit: String, val alert: Boolean = false)

    private fun fmt(v: Double, d: Int) = String.format(java.util.Locale.US, "%.${d}f", v)

    private fun drawBackground(canvas: Canvas, w: Float, h: Float) {
        p.style = Paint.Style.FILL
        p.shader = LinearGradient(0f, 0f, 0f, h, mode.top, mode.bottom, Shader.TileMode.CLAMP)
        canvas.drawRect(0f, 0f, w, h, p)
        p.shader = null

        when (mode) {
            DriveMode.NORMAL -> {
                p.color = withAlpha(mode.accent, 26); p.strokeWidth = 1f; p.style = Paint.Style.STROKE
                var x = 0f; while (x <= w) { canvas.drawLine(x, 0f, x, h, p); x += 56f }
                var y = 0f; while (y <= h) { canvas.drawLine(0f, y, w, y, p); y += 56f }
                val beamY = h * ((phase * 0.22f) % 1f)
                p.color = withAlpha(mode.accent, 140); p.strokeWidth = 3f
                canvas.drawLine(0f, beamY, w, beamY, p)
            }
            DriveMode.SPORT -> {
                p.style = Paint.Style.FILL
                for (i in 0..7) {
                    p.color = withAlpha(mode.accent, 20 + i * 8)
                    val y = h * (0.55f + i * 0.06f)
                    val path = Path().apply {
                        moveTo(0f, y); lineTo(w, y - h * 0.18f); lineTo(w, y - h * 0.18f + 10f); lineTo(0f, y + 10f); close()
                    }
                    canvas.drawPath(path, p)
                }
            }
            DriveMode.DESERT -> {
                p.style = Paint.Style.FILL
                p.color = withAlpha(0xFFFFD27A.toInt(), 220)
                canvas.drawCircle(w * 0.86f, h * 0.16f, min(w, h) * 0.07f, p)
                for ((i, yy) in listOf(0.72f, 0.82f, 0.92f).withIndex()) {
                    p.color = withAlpha(0xFFC98A3D.toInt(), 90 + i * 50)
                    val path = Path().apply {
                        moveTo(0f, h * yy)
                        cubicTo(w * 0.3f, h * (yy - 0.10f), w * 0.6f, h * (yy + 0.06f), w, h * (yy - 0.04f))
                        lineTo(w, h); lineTo(0f, h); close()
                    }
                    canvas.drawPath(path, p)
                }
            }
            DriveMode.ROCK -> {
                p.style = Paint.Style.FILL
                val rocks = listOf(
                    floatArrayOf(0.02f, 1f, 0.18f, 0.62f, 0.34f, 1f),
                    floatArrayOf(0.30f, 1f, 0.48f, 0.55f, 0.64f, 1f),
                    floatArrayOf(0.62f, 1f, 0.80f, 0.66f, 0.98f, 1f)
                )
                for ((i, r) in rocks.withIndex()) {
                    p.color = withAlpha(0xFF8A97A3.toInt(), 70 + i * 35)
                    val path = Path().apply {
                        moveTo(w * r[0], h * r[1]); lineTo(w * r[2], h * r[3]); lineTo(w * r[4], h * r[5]); close()
                    }
                    canvas.drawPath(path, p)
                }
            }
            DriveMode.WATER -> {
                p.style = Paint.Style.STROKE; p.strokeWidth = 3f
                for (i in 0..5) {
                    p.color = withAlpha(mode.accent, 60 + i * 25)
                    val baseY = h * (0.62f + i * 0.065f)
                    val path = Path()
                    var x = 0f
                    while (x <= w) {
                        val y = baseY + 10f * sin((x / 90f) + phase * 2.4f + i).toFloat()
                        if (x == 0f) path.moveTo(x, y) else path.lineTo(x, y)
                        x += 14f
                    }
                    canvas.drawPath(path, p)
                }
            }
        }
        p.style = Paint.Style.FILL
    }

    /** برادو 120 (2003-2009) من الجانب: أبيض، عادي، بدون إضافات. */
    private fun drawPrado(canvas: Canvas, r: RectF) {
        val w = r.width(); val h = r.height()
        fun X(f: Float) = r.left + w * f
        fun Y(f: Float) = r.top + h * f

        // توهج أرضي
        p.color = withAlpha(if (state.connected) 0xFF22C55E.toInt() else mode.accent, 70)
        canvas.drawOval(RectF(X(0.04f), Y(0.86f), X(0.97f), Y(0.97f)), p)

        // جسم السيارة
        val body = Path().apply {
            moveTo(X(0.035f), Y(0.78f))                       // مؤخرة سفلى
            lineTo(X(0.030f), Y(0.46f))                       // باب خلفي/عمود
            quadTo(X(0.032f), Y(0.38f), X(0.075f), Y(0.365f))
            lineTo(X(0.16f), Y(0.345f))                       // بداية السقف
            quadTo(X(0.30f), Y(0.315f), X(0.46f), Y(0.315f)) // سقف
            quadTo(X(0.60f), Y(0.32f), X(0.665f), Y(0.40f))  // زجاج أمامي مائل
            quadTo(X(0.72f), Y(0.465f), X(0.80f), Y(0.475f)) // كبوت
            quadTo(X(0.93f), Y(0.49f), X(0.965f), Y(0.545f)) // مقدمة
            quadTo(X(0.98f), Y(0.62f), X(0.97f), Y(0.72f))
            lineTo(X(0.955f), Y(0.80f))
            lineTo(X(0.845f), Y(0.80f))
            // قوس العجلة الأمامية
            arcTo(RectF(X(0.665f), Y(0.62f), X(0.845f), Y(0.92f)), 0f, -180f)
            lineTo(X(0.335f), Y(0.80f))
            // قوس العجلة الخلفية
            arcTo(RectF(X(0.155f), Y(0.62f), X(0.335f), Y(0.92f)), 0f, -180f)
            close()
        }
        p.shader = LinearGradient(0f, Y(0.3f), 0f, Y(0.85f),
            0xFFFFFFFF.toInt(), 0xFFC9D4DE.toInt(), Shader.TileMode.CLAMP)
        p.style = Paint.Style.FILL
        canvas.drawPath(body, p)
        p.shader = null
        p.style = Paint.Style.STROKE; p.strokeWidth = maxOf(2f, w * 0.004f)
        p.color = withAlpha(mode.accent, 200)
        canvas.drawPath(body, p)
        p.style = Paint.Style.FILL

        // النوافذ
        p.color = 0xFF10222E.toInt()
        val winRear = Path().apply {
            moveTo(X(0.075f), Y(0.40f)); lineTo(X(0.165f), Y(0.38f)); lineTo(X(0.24f), Y(0.375f))
            lineTo(X(0.24f), Y(0.50f)); lineTo(X(0.075f), Y(0.50f)); close()
        }
        val winMid = Path().apply {
            moveTo(X(0.265f), Y(0.375f)); lineTo(X(0.43f), Y(0.365f)); lineTo(X(0.43f), Y(0.50f))
            lineTo(X(0.265f), Y(0.50f)); close()
        }
        val winFront = Path().apply {
            moveTo(X(0.455f), Y(0.365f)); lineTo(X(0.585f), Y(0.375f))
            quadTo(X(0.645f), Y(0.425f), X(0.675f), Y(0.50f))
            lineTo(X(0.455f), Y(0.50f)); close()
        }
        listOf(winRear, winMid, winFront).forEach { canvas.drawPath(it, p) }
        // لمعة زجاج
        p.color = withAlpha(0xFF9ADFFF.toInt(), 70)
        val shine = Path().apply {
            moveTo(X(0.30f), Y(0.50f)); lineTo(X(0.42f), Y(0.37f)); lineTo(X(0.47f), Y(0.37f)); lineTo(X(0.35f), Y(0.50f)); close()
        }
        canvas.drawPath(shine, p)

        // خطوط الأبواب والمقابض
        p.style = Paint.Style.STROKE; p.strokeWidth = maxOf(1.5f, w * 0.003f)
        p.color = 0xFF8FA3B3.toInt()
        canvas.drawLine(X(0.255f), Y(0.51f), X(0.255f), Y(0.78f), p)
        canvas.drawLine(X(0.445f), Y(0.51f), X(0.445f), Y(0.78f), p)
        canvas.drawLine(X(0.05f), Y(0.60f), X(0.95f), Y(0.60f), p)
        p.strokeWidth = maxOf(3f, w * 0.006f); p.color = 0xFF5B6B78.toInt()
        canvas.drawLine(X(0.36f), Y(0.545f), X(0.415f), Y(0.545f), p)
        canvas.drawLine(X(0.545f), Y(0.545f), X(0.60f), Y(0.545f), p)
        p.style = Paint.Style.FILL

        // مرآة جانبية
        p.color = 0xFFE8EEF3.toInt()
        canvas.drawRoundRect(RectF(X(0.645f), Y(0.455f), X(0.695f), Y(0.52f)), 8f, 8f, p)
        // فانوس أمامي وخلفي
        p.color = 0xFFFFE9A8.toInt()
        val head = Path().apply {
            moveTo(X(0.905f), Y(0.545f)); lineTo(X(0.962f), Y(0.565f)); lineTo(X(0.958f), Y(0.635f))
            lineTo(X(0.90f), Y(0.625f)); close()
        }
        canvas.drawPath(head, p)
        p.color = 0xFFE23B3B.toInt()
        canvas.drawRoundRect(RectF(X(0.032f), Y(0.50f), X(0.062f), Y(0.66f)), 6f, 6f, p)
        // شبك أمامي
        p.color = 0xFF33414E.toInt()
        canvas.drawRoundRect(RectF(X(0.945f), Y(0.65f), X(0.972f), Y(0.76f)), 6f, 6f, p)

        // العجلات (إطارات عادية)
        drawWheel(canvas, X(0.245f), Y(0.80f), w * 0.082f)
        drawWheel(canvas, X(0.755f), Y(0.80f), w * 0.082f)

        // اسم الوضع تحت السيارة
        p.color = mode.accent
        p.textAlign = Paint.Align.CENTER
        p.typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
        p.textSize = min(w, h) * 0.055f
        canvas.drawText("وضع ${mode.label}", X(0.5f), Y(0.995f), p)
    }

    private fun drawWheel(canvas: Canvas, cx: Float, cy: Float, radius: Float) {
        p.style = Paint.Style.FILL
        p.color = 0xFF14181C.toInt(); canvas.drawCircle(cx, cy, radius, p)
        p.color = 0xFF2A3138.toInt(); canvas.drawCircle(cx, cy, radius * 0.72f, p)
        p.color = 0xFFD7DEE6.toInt(); canvas.drawCircle(cx, cy, radius * 0.52f, p)
        p.color = 0xFF39434D.toInt()
        for (i in 0 until 5) {
            val a = Math.toRadians((i * 72 - 90).toDouble())
            canvas.drawCircle(
                cx + (radius * 0.32f * kotlin.math.cos(a)).toFloat(),
                cy + (radius * 0.32f * kotlin.math.sin(a)).toFloat(),
                radius * 0.13f, p
            )
        }
        p.color = 0xFF14181C.toInt(); canvas.drawCircle(cx, cy, radius * 0.16f, p)
    }

    private fun drawTiles(canvas: Canvas, area: RectF, tiles: List<Tile>, cols: Int) {
        val rows = (tiles.size + cols - 1) / cols
        val gap = 10f
        val tw = (area.width() - gap * (cols - 1)) / cols
        val th = (area.height() - gap * (rows - 1)) / rows
        tiles.forEachIndexed { i, tile ->
            val col = i % cols; val row = i / cols
            val rect = RectF(
                area.left + col * (tw + gap), area.top + row * (th + gap),
                area.left + col * (tw + gap) + tw, area.top + row * (th + gap) + th
            )
            p.style = Paint.Style.FILL
            p.color = if (tile.alert) 0xCC5C1118.toInt() else 0x99061A33.toInt()
            canvas.drawRoundRect(rect, 18f, 18f, p)
            p.style = Paint.Style.STROKE; p.strokeWidth = 2f
            p.color = if (tile.alert) 0xFFEF4444.toInt() else withAlpha(mode.accent, 110)
            canvas.drawRoundRect(rect, 18f, 18f, p)
            p.style = Paint.Style.FILL

            p.textAlign = Paint.Align.CENTER
            p.typeface = Typeface.DEFAULT
            p.color = withAlpha(0xFFBFE9FF.toInt(), 230)
            p.textSize = min(tw, th) * 0.20f
            canvas.drawText(tile.title, rect.centerX(), rect.top + th * 0.30f, p)
            p.typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
            p.color = Color.WHITE
            p.textSize = min(tw, th) * 0.42f
            canvas.drawText(tile.value, rect.centerX(), rect.top + th * 0.72f, p)
            p.typeface = Typeface.DEFAULT
            p.color = withAlpha(0xFFBFE9FF.toInt(), 180)
            p.textSize = min(tw, th) * 0.17f
            canvas.drawText(tile.unit, rect.centerX(), rect.top + th * 0.92f, p)
        }
    }

    private fun drawAnalysis(canvas: Canvas, rect: RectF) {
        p.style = Paint.Style.FILL; p.color = 0x99061A33.toInt()
        canvas.drawRoundRect(rect, 18f, 18f, p)
        p.style = Paint.Style.STROKE; p.strokeWidth = 2f
        p.color = withAlpha(mode.accent, 110)
        canvas.drawRoundRect(rect, 18f, 18f, p)
        p.style = Paint.Style.FILL

        val trim = state.stft + state.ltft
        val trimText = when {
            !state.connected -> "خليط الوقود: بانتظار الاتصال"
            abs(trim) < 5 -> "خليط الوقود متوازن ✓ (STFT+LTFT = ${fmt(trim, 1)}%)"
            trim >= 5 -> "خليط فقير (${fmt(trim, 1)}%) — افحص MAF وتسريب الهواء وضغط البنزين"
            else -> "خليط غني (${fmt(trim, 1)}%) — افحص MAF والبخاخات وحساس الأكسجين"
        }
        val dtcText = when {
            !state.dtcChecked -> "الأعطال: لم تُفحص بعد"
            state.dtcs.isEmpty() -> "الأعطال: لا يوجد ✓"
            else -> "الأعطال: ${state.dtcs.joinToString("  ")}"
        }
        val lines = listOf(
            "البطارية: ${state.voltage}" to Color.WHITE,
            trimText to if (state.connected && abs(trim) >= 10) 0xFFFBBF24.toInt() else 0xFFE2E8F0.toInt(),
            dtcText to if (state.dtcs.isEmpty()) 0xFF38BDF8.toInt() else 0xFFEF4444.toInt()
        )
        p.textAlign = Paint.Align.RIGHT
        val size = min(rect.height() / 4.2f, rect.width() / 22f).coerceAtLeast(13f)
        p.textSize = size
        lines.forEachIndexed { i, (text, color) ->
            p.color = color
            p.typeface = if (i == 0) Typeface.create(Typeface.DEFAULT, Typeface.BOLD) else Typeface.DEFAULT
            canvas.drawText(text, rect.right - 18f, rect.top + rect.height() * (0.30f + i * 0.27f), p)
        }
    }

    private fun drawHeatWarning(canvas: Canvas, w: Float, h: Float) {
        if ((phase * 2).toInt() % 2 == 0) return
        p.style = Paint.Style.FILL; p.color = 0xDD7F1D1D.toInt()
        val rect = RectF(w * 0.22f, h * 0.02f, w * 0.78f, h * 0.11f)
        canvas.drawRoundRect(rect, 16f, 16f, p)
        p.color = Color.WHITE; p.textAlign = Paint.Align.CENTER
        p.typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
        p.textSize = min(w, h) * 0.045f
        canvas.drawText("⚠ حرارة الماء عالية: ${state.coolant}° — أوقف السيارة بأمان", rect.centerX(), rect.centerY() + p.textSize * 0.35f, p)
    }

    private fun withAlpha(color: Int, alpha: Int): Int =
        Color.argb(alpha.coerceIn(0, 255), Color.red(color), Color.green(color), Color.blue(color))
}
