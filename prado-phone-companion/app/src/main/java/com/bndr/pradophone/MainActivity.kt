package com.bndr.pradophone

import android.app.Activity
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

data class Pt(val lat: Double, val lon: Double, val speedKmh: Double, val time: Long)

/** رسم بسيط للمسار على Canvas — بدون خرائط جوجل ولا مكتبات خارجية. */
class RouteView(ctx: Context) : View(ctx) {
    var points: List<Pt> = emptyList()
        set(v) { field = v; invalidate() }

    private val bg = Paint().apply { color = Color.rgb(238, 243, 238) }
    private val grid = Paint().apply { color = Color.rgb(205, 215, 205); strokeWidth = 1f }
    private val line = Paint().apply {
        color = Color.rgb(21, 101, 192); strokeWidth = 6f
        style = Paint.Style.STROKE; strokeCap = Paint.Cap.ROUND; isAntiAlias = true
    }
    private val dot = Paint().apply { isAntiAlias = true }
    private val txt = Paint().apply {
        color = Color.rgb(90, 90, 90); textSize = 40f; isAntiAlias = true
        textAlign = Paint.Align.CENTER
    }

    override fun onDraw(c: Canvas) {
        super.onDraw(c)
        c.drawRect(0f, 0f, width.toFloat(), height.toFloat(), bg)
        var x = 0f
        while (x < width) { c.drawLine(x, 0f, x, height.toFloat(), grid); x += width / 6f }
        var y = 0f
        while (y < height) { c.drawLine(0f, y, width.toFloat(), y, grid); y += height / 6f }

        if (points.isEmpty()) {
            c.drawText("لا توجد نقاط بعد", width / 2f, height / 2f, txt)
            return
        }
        val pad = 50f
        var minLat = points.minOf { it.lat }; var maxLat = points.maxOf { it.lat }
        var minLon = points.minOf { it.lon }; var maxLon = points.maxOf { it.lon }
        // هامش صغير حتى لو كل النقاط في مكان واحد
        if (maxLat - minLat < 0.001) { maxLat += 0.0005; minLat -= 0.0005 }
        if (maxLon - minLon < 0.001) { maxLon += 0.0005; minLon -= 0.0005 }
        fun px(lon: Double) = pad + ((lon - minLon) / (maxLon - minLon)).toFloat() * (width - 2 * pad)
        fun py(lat: Double) = height - pad - ((lat - minLat) / (maxLat - minLat)).toFloat() * (height - 2 * pad)

        for (i in 1 until points.size) {
            c.drawLine(px(points[i - 1].lon), py(points[i - 1].lat),
                       px(points[i].lon), py(points[i].lat), line)
        }
        // البداية خضراء، وآخر موقع أحمر كبير
        dot.color = Color.rgb(46, 125, 50)
        c.drawCircle(px(points.first().lon), py(points.first().lat), 14f, dot)
        dot.color = Color.rgb(198, 40, 40)
        c.drawCircle(px(points.last().lon), py(points.last().lat), 20f, dot)
        dot.color = Color.WHITE
        c.drawCircle(px(points.last().lon), py(points.last().lat), 8f, dot)
    }
}

class MainActivity : Activity() {
    companion object { const val DEFAULT_SERVER_URL = "https://anwr.site/ben-prado/tracker" }
    private fun serverUrl() = prefs.getString("server_url", "")?.trim().orEmpty().ifEmpty { DEFAULT_SERVER_URL }

    private lateinit var prefs: SharedPreferences
    private lateinit var statusTv: TextView
    private lateinit var lastTv: TextView
    private lateinit var alertTv: TextView
    private lateinit var listTv: TextView
    private lateinit var routeView: RouteView
    private lateinit var urlEt: EditText
    private lateinit var codeEt: EditText
    private lateinit var phoneEt: EditText

    private var points: List<Pt> = emptyList()
    private val handler = Handler(Looper.getMainLooper())
    private var autoRefresh: Runnable? = null
    private val fmt = SimpleDateFormat("yyyy/MM/dd HH:mm:ss", Locale.US)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        prefs = getSharedPreferences("prado_phone", MODE_PRIVATE)
        if (Build.VERSION.SDK_INT >= 33) {
            requestPermissions(arrayOf("android.permission.POST_NOTIFICATIONS"), 1)
        }
        buildUi()
        // اعرض آخر بيانات محفوظة فورًا، ثم حدّث من السيرفر
        val cached = prefs.getString("cache_json", null)
        if (cached != null) {
            try { applyJson(JSONObject(cached), fromCache = true) } catch (e: Exception) { }
        }
        refresh()
    }

    override fun onResume() {
        super.onResume()
        val r = object : Runnable {
            override fun run() { refresh(); handler.postDelayed(this, 30_000) }
        }
        autoRefresh = r
        handler.postDelayed(r, 30_000)
    }

    override fun onPause() {
        super.onPause()
        autoRefresh?.let { handler.removeCallbacks(it) }
    }

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    private fun label(text: String, size: Float = 17f, bold: Boolean = false): TextView =
        TextView(this).apply {
            this.text = text; textSize = size
            if (bold) setTypeface(typeface, android.graphics.Typeface.BOLD)
            setPadding(0, dp(10), 0, dp(4))
        }

    private fun bigButton(text: String, onClick: () -> Unit): Button =
        Button(this).apply {
            this.text = text; textSize = 18f
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(58)).apply {
                topMargin = dp(8)
            }
            setOnClickListener { onClick() }
        }

    private fun buildUi() {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(18), dp(18), dp(18), dp(24))
            layoutDirection = View.LAYOUT_DIRECTION_RTL
        }

        root.addView(TextView(this).apply {
            text = "وين البرادو 🚙"; textSize = 30f
            setTypeface(typeface, android.graphics.Typeface.BOLD)
            gravity = Gravity.CENTER
        })

        alertTv = TextView(this).apply {
            textSize = 19f; setTextColor(Color.rgb(198, 40, 40))
            gravity = Gravity.CENTER; visibility = View.GONE
            setPadding(0, dp(8), 0, 0)
        }
        root.addView(alertTv)

        lastTv = TextView(this).apply {
            textSize = 20f; gravity = Gravity.CENTER
            setPadding(0, dp(12), 0, dp(4))
            text = "لا يوجد موقع بعد.\nاملأ الإعدادات تحت واضغط تحديث."
        }
        root.addView(lastTv)

        statusTv = TextView(this).apply {
            textSize = 15f; gravity = Gravity.CENTER
            setTextColor(Color.rgb(100, 100, 100))
        }
        root.addView(statusTv)

        routeView = RouteView(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(280)).apply {
                topMargin = dp(12)
            }
        }
        root.addView(routeView)
        root.addView(TextView(this).apply {
            text = "المسار: الأخضر بداية، والأحمر آخر موقع (رسم تقريبي، ليس خريطة شوارع)"
            textSize = 13f; setTextColor(Color.rgb(120, 120, 120))
            gravity = Gravity.CENTER
        })

        root.addView(bigButton("🔄 تحديث الآن") { refresh() })
        root.addView(bigButton("🗺️ فتح آخر موقع في خرائط جوجل") { openInMaps() })

        root.addView(label("آخر النقاط:", 18f, true))
        listTv = TextView(this).apply { textSize = 15f; text = "—" }
        root.addView(listTv)

        root.addView(label("الإعدادات:", 20f, true))
        root.addView(label("رابط السيرفر (الافتراضي حق أنور شغال automatic — غيّره يدويًا لو عايز):"))
        urlEt = EditText(this).apply {
            hint = DEFAULT_SERVER_URL
            setText(serverUrl())
            textDirection = View.TEXT_DIRECTION_LTR
        }
        root.addView(urlEt)
        root.addView(label("رمز الربط (نفس الرمز في الشاشة):"))
        codeEt = EditText(this).apply {
            hint = "رمز من اختيارك"
            setText(prefs.getString("code", ""))
        }
        root.addView(codeEt)
        root.addView(label("رقم تلفونك (للعرض والمطابقة):"))
        phoneEt = EditText(this).apply {
            hint = "05xxxxxxxx"
            inputType = android.text.InputType.TYPE_CLASS_PHONE
            setText(prefs.getString("phone", ""))
            textDirection = View.TEXT_DIRECTION_LTR
        }
        root.addView(phoneEt)
        root.addView(bigButton("💾 حفظ الإعدادات") {
            prefs.edit()
                .putString("server_url", urlEt.text.toString().trim())
                .putString("code", codeEt.text.toString().trim())
                .putString("phone", phoneEt.text.toString().trim())
                .apply()
            Toast.makeText(this, "اتحفظت ✅", Toast.LENGTH_SHORT).show()
            refresh()
        })

        root.addView(TextView(this).apply {
            text = "ملاحظة: السيرفر الافتراضي حق أنور مضبوط automatic في التطبيقين، وتقدر تغيّره يدويًا فوق. الشاشة والتلفون ما بيتصلوا مباشرة — السيرفر الوسيط " +
                   "يستقبل من الشاشة ويرد على التلفون. لو الشاشة طافية أو بدون نت، " +
                   "ما حيصل موقع جديد وحيظهر آخر موقع محفوظ."
            textSize = 13f; setTextColor(Color.rgb(120, 120, 120))
            setPadding(0, dp(16), 0, 0)
        })

        setContentView(ScrollView(this).apply { addView(root) })
    }

    private fun openInMaps() {
        val last = points.lastOrNull()
        if (last == null) {
            Toast.makeText(this, "لا يوجد موقع بعد", Toast.LENGTH_SHORT).show(); return
        }
        val uri = Uri.parse("geo:${last.lat},${last.lon}?q=${last.lat},${last.lon}(البرادو)")
        try {
            startActivity(Intent(Intent.ACTION_VIEW, uri))
        } catch (e: Exception) {
            try {
                startActivity(Intent(Intent.ACTION_VIEW,
                    Uri.parse("https://maps.google.com/?q=${last.lat},${last.lon}")))
            } catch (e2: Exception) {
                Toast.makeText(this, "ما لقيت تطبيق خرائط", Toast.LENGTH_SHORT).show()
            }
        }
    }

    private fun refresh() {
        val base = serverUrl()
        val code = prefs.getString("code", "")?.trim().orEmpty()
        if (base.isEmpty() || code.isEmpty()) {
            statusTv.text = "⚠️ أدخل رمز الربط في الإعدادات تحت، واحفظ. السيرفر الافتراضي حق أنور جاهز."
            return
        }
        statusTv.text = "جاري التحديث…"
        Thread {
            try {
                val sep = if (base.contains("?")) "&" else "?"
                val url = base + sep + "device=Prado&code=" +
                        URLEncoder.encode(code, "UTF-8")
                val conn = URL(url).openConnection() as HttpURLConnection
                conn.connectTimeout = 10_000
                conn.readTimeout = 10_000
                conn.requestMethod = "GET"
                val body = conn.inputStream.bufferedReader().readText()
                val json = JSONObject(body)
                prefs.edit().putString("cache_json", body)
                    .putLong("cache_at", System.currentTimeMillis()).apply()
                runOnUiThread { applyJson(json, fromCache = false) }
            } catch (e: Exception) {
                runOnUiThread {
                    val cachedAt = prefs.getLong("cache_at", 0)
                    statusTv.text = if (cachedAt > 0)
                        "⚠️ السيرفر ما رد — دي آخر بيانات محفوظة (جُلبت ${fmt.format(Date(cachedAt))}). " +
                        "تأكد من الرابط والرمز والنت."
                    else
                        "⚠️ السيرفر ما رد، وما في بيانات محفوظة بعد. " +
                        "تأكد من رابط السيرفر ورمز الربط وإن الشاشة أرسلت موقعًا."
                }
            }
        }.start()
    }

    private fun applyJson(json: JSONObject, fromCache: Boolean) {
        val arr = json.optJSONArray("points")
        val pts = mutableListOf<Pt>()
        if (arr != null) {
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                pts.add(Pt(
                    o.optDouble("lat"), o.optDouble("lon"),
                    o.optDouble("speedKmh"), o.optLong("time")))
            }
        }
        pts.sortBy { it.time }
        points = pts
        routeView.points = pts

        val alert = if (json.isNull("alert")) null else json.optString("alert", null)
        val alertTime = json.optLong("alertTime", 0)
        if (alert == "movement") {
            alertTv.text = "🚨 تنبيه حركة" +
                    if (alertTime > 0) " — ${fmt.format(Date(alertTime))} (${ago(alertTime)})" else ""
            alertTv.visibility = View.VISIBLE
            if (!fromCache && alertTime > prefs.getLong("last_alert_notified", 0)) {
                prefs.edit().putLong("last_alert_notified", alertTime).apply()
                notifyUser(1, "🚨 البرادو اتحرك!",
                    "وصل تنبيه حركة من شاشة العربية ${fmt.format(Date(alertTime))}")
            }
        } else {
            alertTv.visibility = View.GONE
        }

        val last = pts.lastOrNull()
        if (last == null) {
            lastTv.text = "السيرفر رد، لكن ما في نقاط موقع بعد.\n" +
                    "تأكد إن الشاشة شغالة وبترسل بنفس رمز الربط."
            listTv.text = "—"
        } else {
            lastTv.text = "📍 آخر موقع\n${last.lat}, ${last.lon}\n" +
                    "🕐 ${fmt.format(Date(last.time))} (${ago(last.time)})\n" +
                    "🚗 السرعة: ${last.speedKmh.toInt()} كم/س"
            listTv.text = pts.takeLast(20).reversed().joinToString("\n") {
                "• ${fmt.format(Date(it.time))} — ${it.lat}, ${it.lon} — ${it.speedKmh.toInt()} كم/س"
            }
            // إشعار لو الموقع بقى قديم (أكتر من 30 دقيقة) — مرة واحدة لكل نقطة
            val ageMin = (System.currentTimeMillis() - last.time) / 60_000
            if (!fromCache && ageMin > 30 &&
                prefs.getLong("last_stale_notified", 0) != last.time) {
                prefs.edit().putLong("last_stale_notified", last.time).apply()
                notifyUser(2, "موقع البرادو قديم",
                    "آخر موقع من ${ago(last.time)} — يمكن الشاشة طافية أو بدون نت.")
            }
        }
        if (!fromCache) {
            statusTv.text = "✅ اتحدث ${fmt.format(Date())} — ${pts.size} نقطة. " +
                    "تحديث تلقائي كل 30 ثانية والتطبيق مفتوح."
        }
    }

    private fun ago(t: Long): String {
        val mins = (System.currentTimeMillis() - t) / 60_000
        return when {
            mins < 1 -> "الآن"
            mins < 60 -> "قبل $mins دقيقة"
            mins < 60 * 24 -> "قبل ${mins / 60} ساعة"
            else -> "قبل ${mins / (60 * 24)} يوم"
        }
    }

    private fun notifyUser(id: Int, title: String, text: String) {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (Build.VERSION.SDK_INT >= 26) {
            nm.createNotificationChannel(NotificationChannel(
                "prado_alerts", "تنبيهات البرادو", NotificationManager.IMPORTANCE_HIGH))
        }
        val builder = if (Build.VERSION.SDK_INT >= 26)
            Notification.Builder(this, "prado_alerts")
        else Notification.Builder(this)
        val n = builder
            .setSmallIcon(android.R.drawable.ic_dialog_alert)
            .setContentTitle(title)
            .setContentText(text)
            .setStyle(Notification.BigTextStyle().bigText(text))
            .setAutoCancel(true)
            .build()
        try { nm.notify(id, n) } catch (e: Exception) { }
    }
}
