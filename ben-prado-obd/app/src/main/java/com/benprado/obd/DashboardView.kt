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
import android.view.GestureDetector
import android.view.MotionEvent
import android.view.View
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.min
import kotlin.math.sin

enum class DriveMode { NORMAL, SPORT }

/**
 * لوحة قيادة فاخرة بمستوى معارض السيارات الحديثة:
 * خلفية معرض داكنة، مشهدا سواق بالخوذة/شايلها بدون انعكاس أرضي،
 * عدادات أقواس رقمية متوهجة متدرجة، بطاقات زجاجية.
 * وضعان فقط: عادي ورياضي.
 */
class DashboardView(context: Context) : View(context) {

    var state: PradoState = PradoState()
        set(value) { field = value; postInvalidate() }

    // v24 تنعيم العدادات: القيمة المعروضة تلحق القراية الحقيقية بسلاسة
    // (ثابت زمني ~45ms) بدل القفز طق طق، بدون تجاوز الهدف أبدًا —
    // فما في قيمة وهمية بعيدة عن الحقيقية ولا تأخير محسوس.
    private var dispSpeed = -1f
    private var dispRpm = -1f
    private var lastFrameAt = 0L
    private fun advanceSmoothing(): Boolean {
        val now = System.currentTimeMillis()
        val tSpeed = state.speed.toFloat(); val tRpm = state.rpm.toFloat()
        if (dispSpeed < 0f || lastFrameAt == 0L) {
            dispSpeed = tSpeed; dispRpm = tRpm; lastFrameAt = now; return false
        }
        val dt = (now - lastFrameAt).coerceIn(0L, 250L).toFloat()
        lastFrameAt = now
        if (dt > 0f) {
            val k = 1f - kotlin.math.exp(-dt / 45f)
            dispSpeed += (tSpeed - dispSpeed) * k
            dispRpm += (tRpm - dispRpm) * k
            if (abs(tSpeed - dispSpeed) < 0.05f) dispSpeed = tSpeed
            if (abs(tRpm - dispRpm) < 2f) dispRpm = tRpm
        }
        return dispSpeed != tSpeed || dispRpm != tRpm
    }

    var mode: DriveMode = DriveMode.NORMAL
        set(value) {
            if (field != value) { prevMode = field; modeChangeAt = System.currentTimeMillis() }
            field = value; postInvalidate()
        }
    private var prevMode: DriveMode = DriveMode.NORMAL
    private var modeChangeAt = 0L
    var dayMode: Boolean = false
        set(value) { field = value; postInvalidate() }
    // ملخص الشريط التحت (بديل المنحنى) — يعبّيه MainActivity
    var summaryTitle: String = ""
    var summaryLine: String = ""
    var rangeLine: String = ""
    var fillLine: String = ""
    // بلاطات وملخص قابلان للتخصيص من MainActivity (عنوان، قيمة، تنبيه/لون)
    var tilesData: List<Triple<String, String, Int>> = emptyList()
    var summaryData: List<Triple<String, String, Int>> = emptyList()
    // مشغل الموسيقى/القرآن
    var musicTitle: String = ""
    var musicArtist: String = ""
    var musicPlaying: Boolean = false
    var musicArt: Bitmap? = null
    var onZone: ((String) -> Unit)? = null
    private var musicRect = RectF()
    private val tileRects = mutableListOf<RectF>()
    private var summaryRect = RectF()
    private val gesture = GestureDetector(context, object : GestureDetector.SimpleOnGestureListener() {
        override fun onDown(e: MotionEvent) = true
        override fun onSingleTapUp(e: MotionEvent): Boolean { zoneAt(e.x, e.y)?.let { onZone?.invoke(it) }; return true }
        override fun onLongPress(e: MotionEvent) {
            val z = zoneAt(e.x, e.y) ?: return
            if (z.startsWith("tile") || z.startsWith("summary")) onZone?.invoke("long_$z")
        }
    })
    override fun onTouchEvent(event: MotionEvent): Boolean = gesture.onTouchEvent(event)
    private fun zoneAt(x: Float, y: Float): String? {
        if (musicRect.contains(x, y)) {
            val third = musicRect.width() / 3f
            return when {
                x < musicRect.left + third -> { // التحكم شمال: سابق/تشغيل/تالي
                    val sub = third / 3f
                    when { x < musicRect.left + sub -> "music_prev"; x < musicRect.left + sub * 2 -> "music_play"; else -> "music_next" }
                }
                x > musicRect.right - third -> "music_list"
                else -> "music_art"
            }
        }
        tileRects.forEachIndexed { i, r -> if (r.contains(x, y)) return "tile$i" }
        if (summaryRect.contains(x, y)) {
            val i = ((x - summaryRect.left) / (summaryRect.width() / 3f)).toInt().coerceIn(0, 2)
            return "summary$i"
        }
        return null
    }

    private fun loadAsset(name: String): Bitmap? = runCatching {
        context.assets.open(name).use { BitmapFactory.decodeStream(it) }
    }.getOrNull()
    // الخلفية علامة مائية صورة البرادو بس (لا راجل ولا خوذة)
    private val pradoBmp = loadAsset("prado.png")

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
    private val ivory get() = if (dayMode) 0xFF14202B.toInt() else 0xFFF4F1EA.toInt()
    private val muted get() = if (dayMode) 0xFF54626E.toInt() else 0xFF9AA7B4.toInt()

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
        drawShowroom(c, w, h)
        // البرادو علامة مائية باهتة في الخلفية ملء الشاشة، في الاتجاهين
        drawWatermark(c, w, h)
        // السرعة يسار وRPM يمين: خطوط رأسية مدرجة بالجنبات،
        // والبطاقات مفروشة في النص عشان خلفية البرادو تظهر
        val barW = maxOf(w * 0.068f, 56f)
        val top = h * 0.13f
        val barH = h * 0.66f
        val animating = advanceSmoothing()
        drawVerticalGauge(c, w * 0.022f, top, barW, barH,
            speedFrac(dispSpeed), "${FuelCalc.speedDisplay(kotlin.math.round(dispSpeed).toInt())}",
            "${S.speed} ${FuelCalc.speedUnit()}", false, true)
        drawVerticalGauge(c, w - w * 0.022f - barW, top, barW, barH,
            dispRpm / 6000f, "${kotlin.math.round(dispRpm).toInt()}", S.rpm, state.rpm > 4500, false)
        // إطارات تنعيم ~30fps لمنطقتي الشريطين فقط (أخف على الشاشة)،
        // وتقف أول ما القيمة المعروضة توصل القراية الحقيقية.
        if (animating) {
            val barRight = (w * 0.022f + barW + 8f).toInt()
            postInvalidateDelayed(33, 0, 0, barRight, height)
            postInvalidateDelayed(33, width - barRight, 0, width, height)
        }
        val cx0 = barW + w * 0.04f; val cw = w - 2 * cx0
        if (w > h) {
            drawMusic(c, cx0, h * 0.15f, cw, h * 0.13f)
            drawTiles(c, cx0, h * 0.315f, cw, h * 0.40f)
            drawSummary(c, cx0, h * 0.75f, cw, h * 0.21f)
        } else {
            drawMusic(c, cx0, h * 0.14f, cw, h * 0.10f)
            drawTiles(c, cx0, h * 0.27f, cw, h * 0.44f)
            drawSummary(c, cx0, h * 0.74f, cw, h * 0.22f)
        }
        if (mode == DriveMode.SPORT) drawSparks(c, w, h)
        drawWarnings(c, w)
    }


    /** خلفية معرض داكنة: فحمي متدرج، إضاءة علوية ناعمة، أرضية عاكسة هادئة. */
    private fun drawShowroom(c: Canvas, w: Float, h: Float) {
        val top = when { dayMode -> 0xFFE8EEF3.toInt(); mode == DriveMode.SPORT -> 0xFF17100E.toInt(); else -> 0xFF10151C.toInt() }
        val mid = when { dayMode -> 0xFFDCE5EC.toInt(); mode == DriveMode.SPORT -> 0xFF0D0A0B.toInt(); else -> 0xFF0A0E14.toInt() }
        val bot = if (dayMode) 0xFFCBD6DF.toInt() else 0xFF05070A.toInt()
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
        fill.color = if (dayMode) 0x66FFFFFF else 0x14FFFFFF
        c.drawRoundRect(rect, radius, radius, fill)
        // لمعة زجاج علوية
        fill.shader = LinearGradient(0f, rect.top, 0f, rect.top + rect.height() * 0.5f,
            intArrayOf(0x1AFFFFFF, 0x00FFFFFF), null, Shader.TileMode.CLAMP)
        c.drawRoundRect(rect, radius, radius, fill)
        fill.shader = null
        stroke.color = if (dayMode) 0x33000000 else 0x33FFFFFF; stroke.strokeWidth = 1.2f
        c.drawRoundRect(rect, radius, radius, stroke)
    }

    /** البرادو علامة مائية باهتة ورا كل شيء. */
    private fun drawWatermark(c: Canvas, w: Float, h: Float) {
        val bmp = pradoBmp ?: return
        drawSceneFit(c, bmp, 0f, 0f, w, h, if (dayMode) 70 else 118)
        fill.shader = LinearGradient(0f, 0f, 0f, h,
            if (dayMode) intArrayOf(0x33E8EEF3, 0x66E8EEF3)
            else intArrayOf(0x3305070A, 0x6605070A), null, Shader.TileMode.CLAMP)
        c.drawRect(0f, 0f, w, h, fill)
        fill.shader = null
    }

    /** رسم الصورة كاملة fit بدون قص جنبات أو فوق. */
    private fun drawSceneFit(c: Canvas, bmp: Bitmap, x: Float, y: Float, w: Float, h: Float, alpha: Int) {
        val scale = minOf(w / bmp.width, h / bmp.height) * 0.96f
        val dw = bmp.width * scale; val dh = bmp.height * scale
        val left = x + (w - dw) / 2f; val top = y + (h - dh) / 2f
        c.save(); c.clipRect(x, y, x + w, y + h)
        fill.alpha = alpha
        c.drawBitmap(bmp, null, RectF(left, top, left + dw, top + dh), fill)
        fill.alpha = 255
        c.restore()
    }

    /** أفضل صرفية (cruise/economy): سرعة ثابتة معتدلة + دورات هادئة + دعس خفيف + كم/لتر عالٍ. */
    private fun ecoNow(): Boolean {
        if (!state.connected) return false
        val kml = FuelCalc.kmPerLiter(state.maf, state.speed) ?: return false
        return state.speed in 40..115 && state.rpm in 1100..2700 &&
            (state.throttle < 0 || state.throttle <= 38.0) && kml >= 7.5
    }


    /**
     * تحويل سرعة البرادو لمقياس غير خطي ينتهي 200 كم/س:
     * التحت واسع ومفرود للسرعات اليومية لحدي 80، والفوق مضغوط لحدي 200.
     * نفس التحويل يحكم ارتفاع التعبئة ومواضع الأرقام داخل الشريط.
     */
    private fun speedFrac(kmh: Float): Float {
        val pts = arrayOf(
            0f to 0f, 20f to 0.18f, 40f to 0.36f, 60f to 0.52f,
            80f to 0.66f, 120f to 0.82f, 160f to 0.92f, 200f to 1f
        )
        val v = kmh.coerceIn(0f, 200f)
        for (i in 1 until pts.size) {
            if (v <= pts[i].first) {
                val (x0, y0) = pts[i - 1]; val (x1, y1) = pts[i]
                return y0 + (v - x0) / (x1 - x0) * (y1 - y0)
            }
        }
        return 1f
    }

    /** عدّاد رأسي مدرج زي الشبكة: يبدأ رفيع تحت ويمشي تخين لفوق، ويتلون. */
    private fun drawVerticalGauge(c: Canvas, x: Float, y: Float, w: Float, h: Float,
                                  fracRaw: Float, value: String, label: String,
                                  alert: Boolean, isSpeed: Boolean) {
        val frac = fracRaw.coerceIn(0f, 1f)
        val sport = mode == DriveMode.SPORT
        val segs = 28
        // أوزان متزايدة: القطعة التحت رفيعة والفوق تخينة (طول وعرض)
        val weights = FloatArray(segs) { 0.55f + it * 0.045f }
        val totalW = weights.sum()
        // هندسة القطع أولًا: مركز كل قطعة كنسبة من ارتفاع الشريط،
        // عشان الإضاءة والأرقام تتبع المقياس (غير الخطي للسرعة) بدقة.
        val rects = ArrayList<RectF>(segs)
        val centerFracs = FloatArray(segs)
        val bottomFracs = FloatArray(segs)
        var cumW = 0f
        var gy = y + h
        for (i in 0 until segs) {
            val t = i / (segs - 1f)
            val segH = h * weights[i] / totalW
            val gap = segH * 0.22f
            val segW = w * (0.58f + 0.42f * t)
            // الجنبة الخارجية عمودية 90° من الصفر: صفر السرعة ملصق الشمال
            // وصفر الدورات ملصق اليمين، والداخلية مائلة مع اتساع القطع لفوق
            val sx = if (isSpeed) x else x + w - segW
            val rect = RectF(sx, gy - segH + gap / 2f, sx + segW, gy - gap / 2f)
            rects.add(rect)
            centerFracs[i] = ((y + h) - rect.centerY()) / h
            bottomFracs[i] = cumW / totalW; cumW += weights[i]
            gy -= segH
        }
        // أرقام التدريج: السرعة 0..200 بمسافات متناقصة فوق، وRPM ‏0..6
        val marks: List<Pair<Float, String>> = if (isSpeed)
            listOf(0, 20, 40, 60, 80, 120, 160, 200).map { speedFrac(it.toFloat()) to "$it" }
        else (0..6).map { it / 6f to "$it" }
        val markBySeg = HashMap<Int, String>()
        for ((mf, txt) in marks) {
            var best = 0; var bestD = Float.MAX_VALUE
            for (i in 0 until segs) {
                val d = abs(centerFracs[i] - mf)
                if (d < bestD) { bestD = d; best = i }
            }
            markBySeg[best] = txt
        }
        for (i in 0 until segs) {
            val t = centerFracs[i]
            val rect = rects[i]
            val segW = rect.width()
            val litSeg = frac > 0f && bottomFracs[i] < frac
            if (litSeg) {
                fill.color = when {
                    alert || t > 0.82f -> 0xFFFF2D2D.toInt()
                    t > 0.62f -> 0xFFFFB300.toInt()
                    sport -> if (t > 0.35f) 0xFFFF7A18.toInt() else 0xFFFFC400.toInt()
                    t > 0.35f -> 0xFF00E5A0.toInt()
                    else -> 0xFF00CFFF.toInt()
                }
                fill.setShadowLayer(12f, 0f, 0f, fill.color)
            } else {
                fill.color = if (t > 0.82f) 0x33FF2D2D else if (dayMode) 0x26000000 else 0x22FFFFFF
                fill.clearShadowLayer()
            }
            c.drawRoundRect(rect, 4f, 4f, fill)
            // رقم التدريج داخل المربع المقابل بالنص، لا خارجه
            val mark = markBySeg[i]
            if (mark != null) {
                text.color = if (litSeg) 0xFF10151C.toInt() else muted
                text.textSize = min(26f, segW * 0.34f)
                while (text.measureText(mark) > segW - 4f && text.textSize > 10f) text.textSize -= 1f
                text.typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
                text.textAlign = Paint.Align.CENTER
                c.drawText(mark,
                    rect.centerX(), rect.centerY() + text.textSize * 0.35f, text)
            }
        }
        fill.clearShadowLayer()
        text.textAlign = Paint.Align.CENTER
        // الرقم كبير تحت الخط واسم العداد تحته
        text.color = ivory; text.textSize = min(72f, w * 0.62f)
        text.typeface = Typeface.create("sans-serif-condensed", Typeface.BOLD)
        while (text.measureText(value) > w * 1.35f && text.textSize > 18f) text.textSize -= 2f
        c.drawText(value, x + w / 2f, y + h + text.textSize * 0.95f, text)
        text.color = muted; text.textSize = min(30f, w * 0.28f)
        text.typeface = Typeface.DEFAULT
        while (text.measureText(label) > w * 1.5f && text.textSize > 11f) text.textSize -= 1f
        c.drawText(label, x + w / 2f, y + h + min(72f, w * 0.62f) * 0.95f + text.textSize * 1.25f, text)
        text.typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
    }



    /** Sport: شرار صغير ناعم، حركة عشوائية طبيعية في كل الاتجاهات. */
    private fun drawSparks(c: Canvas, w: Float, h: Float) {
        val now = System.currentTimeMillis()
        val intensity = maxOf(state.rpm / 6000f, speedFrac(state.speed.toFloat())).coerceIn(0f, 1f)
        for (i in 0 until 70) {
            val seed = i * 2654435761L
            val cycle = 1400L + (seed % 1800L)
            val ph = ((now + seed % 7000L) % cycle).toFloat() / cycle
            val ox = w * (0.03f + ((seed shr 8) % 940L) / 1000f)
            val oy = h * (0.15f + ((seed shr 20) % 800L) / 1000f)
            val ang = ((seed shr 32) % 628L) / 100.0
            val drift = (18f + (seed % 40L)) * (0.5f + intensity)
            val sx = ox + (cos(ang) * drift * ph).toFloat() + sin(now / 700.0 + i * 2.3).toFloat() * 6f
            val sy = oy + (sin(ang) * drift * ph).toFloat() - ph * h * 0.06f * intensity +
                cos(now / 900.0 + i * 1.9).toFloat() * 5f
            val fade = sin(ph * Math.PI).toFloat()
            val a = (fade * 150).toInt().coerceIn(0, 255)
            fill.color = if (i % 4 == 0) 0xFFFFE0B2.toInt() else 0xFFFFB74D.toInt()
            fill.alpha = a
            fill.clearShadowLayer()
            c.drawCircle(sx, sy, 1.1f + (i % 3) * 0.6f, fill)
        }
        fill.alpha = 255
        postInvalidateDelayed(50)
    }

    /** عدّاد أكشن: قطع مضيئة، ألوانها حسب الصرفية (أخضر ECO) لا السرعة الممنوعة. */
    private fun drawGauge(c: Canvas, cx: Float, cy: Float, r: Float, fracRaw: Float,
                          value: String, label: String, alert: Boolean,
                          eco: Boolean = false, showEcoLamp: Boolean = false) {
        val frac = fracRaw.coerceIn(0f, 1f)
        val sport = mode == DriveMode.SPORT
        // قرص داكن حاد الحواف مع حلقة خارجية رفيعة
        fill.shader = RadialGradient(cx, cy - r * 0.25f, r * 1.25f,
            if (dayMode) intArrayOf(0xFFFFFFFF.toInt(), 0xFFD7E0E8.toInt())
            else intArrayOf(0xFF1A212B.toInt(), 0xFF070A0F.toInt()), null, Shader.TileMode.CLAMP)
        c.drawCircle(cx, cy, r * 1.02f, fill)
        fill.shader = null
        stroke.color = if (dayMode) 0x40000000 else 0x40FFFFFF; stroke.strokeWidth = 1.4f
        c.drawCircle(cx, cy, r * 1.02f, stroke)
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
                    alert || t > 0.82f -> 0xFFFF2D2D.toInt()   // منطقة حمراء عالمية ثابتة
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
        text.color = muted; text.textSize = r * 0.13f
        text.typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
        for (i in 0..6) {
            val ang = Math.toRadians((135 + i * 45).toDouble())
            val num = if (label.contains("km") || label.contains("السرعة")) "${i * 40}" else "${i}"
            c.drawText(num, cx + (r * 0.66f * cos(ang)).toFloat(),
                cy + (r * 0.66f * sin(ang)).toFloat() + r * 0.045f, text)
        }
        // الرقم في نص العداد تمامًا بخط أرقام احترافي عريض
        text.color = ivory; text.textSize = r * 0.42f
        text.typeface = Typeface.create("sans-serif-condensed", Typeface.BOLD)
        val vm = text.fontMetrics
        c.drawText(value, cx, cy - (vm.ascent + vm.descent) / 2f, text)
        text.color = muted; text.textSize = r * 0.15f
        text.typeface = Typeface.DEFAULT
        c.drawText(label, cx, cy + r * 0.42f, text)
        text.typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
    }

    /** مشغل موسيقى/قرآن في المستطيل الطويل: تحكم شمال، صورة واسم في النص، قائمة يمين. */
    private fun drawMusic(c: Canvas, x: Float, y: Float, w: Float, h: Float) {
        val rect = RectF(x, y, x + w, y + h)
        musicRect = rect
        glass(c, rect, 20f)
        val third = w / 3f
        // التحكم شمال
        text.typeface = Typeface.DEFAULT; text.color = ivory
        text.textSize = min(54f, h * 0.52f); text.textAlign = Paint.Align.CENTER
        val cy = y + h * 0.62f
        c.drawText("⏮", x + third / 6f, cy, text)
        c.drawText(if (musicPlaying) "⏸" else "▶", x + third / 2f, cy, text)
        c.drawText("⏭", x + third * 5f / 6f, cy, text)
        // الصورة في النص + الاسم والمؤلف
        val artSize = h * 0.78f
        val artRect = RectF(x + third + 14f, y + (h - artSize) / 2f, x + third + 14f + artSize, y + (h + artSize) / 2f)
        val bmp = musicArt
        if (bmp != null) {
            c.save(); val clip = Path().apply { addRoundRect(artRect, 14f, 14f, Path.Direction.CW) }
            c.clipPath(clip); c.drawBitmap(bmp, null, artRect, fill); c.restore()
        } else {
            fill.color = if (dayMode) 0x22000000 else 0x22FFFFFF
            c.drawRoundRect(artRect, 14f, 14f, fill)
            text.color = muted; text.textSize = min(44f, h * 0.44f)
            c.drawText("🎵", artRect.centerX(), artRect.centerY() + text.textSize * 0.36f, text)
        }
        val tx = artRect.right + 16f; val tw = x + third * 2f - tx - 8f
        text.textAlign = Paint.Align.LEFT
        text.typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD); text.color = ivory
        text.textSize = min(40f, h * 0.36f)
        var title = musicTitle.ifBlank { if (S.arabic) "مشغل الموسيقى" else "Music player" }
        while (text.measureText(title) > tw && title.length > 3) title = title.dropLast(1)
        c.drawText(title, tx, y + h * 0.44f, text)
        text.typeface = Typeface.DEFAULT; text.color = muted; text.textSize = min(30f, h * 0.28f)
        var artist = musicArtist.ifBlank { if (S.arabic) "اضغط القائمة لاختيار ملف صوتي" else "Tap the list to pick audio" }
        while (text.measureText(artist) > tw && artist.length > 3) artist = artist.dropLast(1)
        c.drawText(artist, tx, y + h * 0.78f, text)
        // قائمة التشغيل يمين
        text.textAlign = Paint.Align.CENTER; text.color = ivory
        text.textSize = min(50f, h * 0.48f)
        c.drawText("☰", x + third * 2.5f, cy, text)
        text.typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
    }

    private fun drawTiles(c: Canvas, x: Float, y: Float, w: Float, h: Float) {
        val throttleTxt = if (state.throttle >= 0) "${"%.0f".format(state.throttle)}%" else "--"
        val tiles = tilesData.ifEmpty { listOf(
            Triple(S.coolant, FuelCalc.tempDisplay(state.coolant), if (state.coolant >= 98) 0xFFFF5252.toInt() else 0),
            Triple(S.maf, "%.1f ".format(state.maf) + if (S.arabic) "غ/ث" else "g/s", 0),
            Triple(S.stft, "%.1f%%".format(state.stft), if (abs(state.stft) > 10) 0xFFFF5252.toInt() else 0),
            Triple(S.ltft, "%.1f%%".format(state.ltft), if (abs(state.ltft) > 10) 0xFFFF5252.toInt() else 0),
            Triple(S.throttle, throttleTxt, if (state.throttle >= 70) 0xFFFF5252.toInt() else 0),
            Triple(S.battery, state.voltage, 0)
        ) }
        tileRects.clear()
        val cols = 3; val gap = 10f
        val tw = (w - gap * (cols - 1)) / cols; val th = (h - gap) / 2f
        tiles.forEachIndexed { i, (label, value, color) ->
            val tx = x + (i % cols) * (tw + gap)
            val ty = y + (i / cols) * (th + gap)
            val rect = RectF(tx, ty, tx + tw, ty + th)
            tileRects.add(rect)
            glass(c, rect, 18f)
            if (color != 0) {
                // بطاقة منورة بلون القيمة (أخضر/أصفر/أحمر) زي زمان
                fill.color = (color and 0x00FFFFFF) or 0x33000000; c.drawRoundRect(rect, 18f, 18f, fill)
                stroke.color = color; stroke.strokeWidth = 2.2f
                c.drawRoundRect(rect, 18f, 18f, stroke)
            }
            val cxTile = tx + tw / 2f
            // العنوان: يُصغَّر حتى يدخل عرض البلاطة، ومتمركز عموديًا بمقاييس الخط
            text.typeface = Typeface.DEFAULT
            text.color = muted
            text.textSize = min(46f, th * 0.32f)
            while (text.measureText(label) > tw - 18f && text.textSize > 11f) text.textSize -= 1f
            val lm = text.fontMetrics
            c.drawText(label, cxTile, ty + th * 0.30f - (lm.ascent + lm.descent) / 2f, text)
            // القيمة: داخل البلاطة حتمًا، متمركزة أفقيًا وعموديًا
            text.typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
            text.color = if (color != 0) color else ivory
            text.textSize = min(84f, th * 0.54f)
            while (text.measureText(value) > tw - 16f && text.textSize > 13f) text.textSize -= 1f
            val vm = text.fontMetrics
            c.drawText(value, cxTile, ty + th * 0.72f - (vm.ascent + vm.descent) / 2f, text)
        }
    }

    /** بديل المنحنى: ملخص آخر رحلة + مدى الوقود + صرفية آخر تفويلة. */
    private fun drawSummary(c: Canvas, x: Float, y: Float, w: Float, h: Float) {
        val rect = RectF(x, y, x + w, y + h)
        glass(c, rect, 20f)
        summaryRect = rect
        val cols = summaryData.ifEmpty { listOf(
            Triple(summaryTitle, summaryLine, 0),
            Triple(if (S.arabic) "مدى الوقود" else "Fuel range", rangeLine, 0),
            Triple(if (S.arabic) "آخر تفويلة" else "Last fill", fillLine, 0)
        ) }
        val cw = w / 3f
        cols.forEachIndexed { i, (title, value, color) ->
            val cx = x + cw * i + cw / 2f
            if (i > 0) {
                stroke.color = if (dayMode) 0x22000000 else 0x22FFFFFF; stroke.strokeWidth = 1.2f
                c.drawLine(x + cw * i, y + h * 0.16f, x + cw * i, y + h * 0.84f, stroke)
            }
            text.typeface = Typeface.DEFAULT; text.color = muted
            text.textSize = min(34f, h * 0.26f)
            while (text.measureText(title) > cw - 16f && text.textSize > 11f) text.textSize -= 1f
            c.drawText(title, cx, y + h * 0.34f, text)
            text.typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
            text.color = if (color != 0) color else ivory
            text.textSize = min(52f, h * 0.40f)
            val v = value.ifBlank { "--" }
            while (text.measureText(v) > cw - 14f && text.textSize > 12f) text.textSize -= 1f
            c.drawText(v, cx, y + h * 0.78f, text)
        }
        text.typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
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

