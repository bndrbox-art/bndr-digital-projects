package com.benprado.obd

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.location.Location
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Build
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.Executors

/**
 * تتبع العربية من GPS الشاشة نفسها — خفيف عمدًا:
 * ما في خدمة إضافية ولا فتح تلقائي؛ بيشتغل وبرادو بن مفتوح على الشاشة،
 * وبيستعمل نفس نقاط GPS البتتسجل للرحلات أصلًا.
 * النقاط بتتخزن محليًا وتترسل للسيرفر البيدخله المستخدم أول ما يلقى نت.
 * حدود صريحة: الشاشة طافية أو بدون نت أو البطارية مفصولة = ما في موقع جديد.
 */
object CarTracker {
    /** سيرفر أنور الافتراضي — automatic بدون إدخال يدوي، ويتغير من الإعدادات. */
    const val DEFAULT_SERVER_URL = "https://anwr.site/ben-prado/tracker"
    fun serverUrl(ctx: Context): String =
        (prefs(ctx).getString("track_server_url", "") ?: "").trim().ifEmpty { DEFAULT_SERVER_URL }
    private val io = Executors.newSingleThreadExecutor { r ->
        Thread(r, "benprado-tracker").apply { isDaemon = true }
    }
    private var lastQueuedAt = 0L
    private var lastQueuedLoc: Location? = null
    private var alertSent = false
    @Volatile private var uploading = false

    private fun prefs(ctx: Context) = ctx.getSharedPreferences("benprado", Context.MODE_PRIVATE)
    fun enabled(ctx: Context) = prefs(ctx).getBoolean("track_enabled", false)
    private fun queueFile(ctx: Context) = File(ctx.filesDir, "track_queue.jsonl")

    /** تُستدعى من مستمع GPS الموجود أصلًا في الواجهة — بدون أي مستمع إضافي. */
    private var lastFixSavedAt = 0L
    fun onLocation(ctx: Context, loc: Location) {
        // v37: حفظ آخر موقع كل 10 ثوانٍ بس، ما كل نقطة GPS على خيط الواجهة
        val nowMs = System.currentTimeMillis()
        if (nowMs - lastFixSavedAt >= 10_000) {
            lastFixSavedAt = nowMs
            prefs(ctx).edit()
                .putString("track_last_lat", loc.latitude.toString())
                .putString("track_last_lon", loc.longitude.toString())
                .putLong("track_last_fix", loc.time)
                .apply()
        }
        checkMovement(ctx, loc)
        if (!enabled(ctx)) return
        val now = System.currentTimeMillis()
        val prev = lastQueuedLoc
        // نقطة كل 15 ثانية أو 50 متر — أخف على المعالج والنت
        if (prev != null && now - lastQueuedAt < 15_000 && loc.distanceTo(prev) < 50f) return
        lastQueuedAt = now; lastQueuedLoc = Location(loc)
        val point = JSONObject()
            .put("lat", loc.latitude).put("lon", loc.longitude)
            .put("speedKmh", if (loc.hasSpeed()) (loc.speed * 3.6).toInt() else 0)
            .put("accuracyM", if (loc.hasAccuracy()) loc.accuracy.toInt() else 999)
            .put("time", loc.time)
        io.execute {
            runCatching { queueFile(ctx).appendText(point.toString() + "\n") }
            uploadPending(ctx)
        }
    }

    private fun checkMovement(ctx: Context, loc: Location) {
        val p = prefs(ctx)
        if (!p.getBoolean("track_parked", false)) { alertSent = false; return }
        val aLat = p.getString("track_anchor_lat", null)?.toDoubleOrNull() ?: return
        val aLon = p.getString("track_anchor_lon", null)?.toDoubleOrNull() ?: return
        val anchor = Location("anchor").apply { latitude = aLat; longitude = aLon }
        val dist = loc.distanceTo(anchor)
        if (dist > 150f && !alertSent) {
            alertSent = true
            val point = JSONObject()
                .put("lat", loc.latitude).put("lon", loc.longitude)
                .put("time", loc.time).put("distanceFromParkedM", dist.toInt())
            io.execute { sendAlert(ctx, "movement", point) }
            notifyMovement(ctx, dist.toInt())
        } else if (dist <= 100f) alertSent = false
    }

    fun hasInternet(ctx: Context): Boolean {
        val cm = ctx.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return false
        if (Build.VERSION.SDK_INT >= 23) {
            val net = cm.activeNetwork ?: return false
            val caps = cm.getNetworkCapabilities(net) ?: return false
            return caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
        }
        @Suppress("DEPRECATION") return cm.activeNetworkInfo?.isConnected == true
    }

    private fun basePayload(ctx: Context): JSONObject {
        val p = prefs(ctx)
        return JSONObject()
            .put("device", "Prado")
            .put("code", p.getString("track_code", "") ?: "")
            .put("phone", p.getString("user_phone", "") ?: "")
    }

    /** يرسل النقاط المعلقة؛ لو ما في نت أو سيرفر، بتفضل محفوظة لحدي ما يرجع النت. */
    fun uploadPending(ctx: Context): Int {
        if (uploading) return 0
        val url = serverUrl(ctx)
        if (url.isEmpty() || !hasInternet(ctx)) return 0
        uploading = true
        try {
            val f = queueFile(ctx)
            if (!f.exists()) return 0
            val lines = f.readLines().filter { it.isNotBlank() }
            if (lines.isEmpty()) return 0
            var sentTotal = 0
            var idx = 0
            while (idx < lines.size) {
                val batch = lines.subList(idx, minOf(idx + 200, lines.size))
                val points = JSONArray()
                batch.forEach { line -> runCatching { points.put(JSONObject(line)) } }
                val payload = basePayload(ctx).put("points", points)
                if (!post(url, payload.toString())) break
                idx += batch.size; sentTotal += batch.size
            }
            if (sentTotal > 0) {
                val rest = lines.drop(sentTotal)
                if (rest.isEmpty()) f.delete() else f.writeText(rest.joinToString("\n") + "\n")
                prefs(ctx).edit().putLong("track_last_upload", System.currentTimeMillis()).apply()
            }
            return sentTotal
        } catch (e: Exception) {
            return 0
        } finally { uploading = false }
    }

    fun sendAlert(ctx: Context, type: String, point: JSONObject?): Boolean {
        val url = serverUrl(ctx)
        if (url.isEmpty() || !hasInternet(ctx)) return false
        val payload = basePayload(ctx).put("alert", type).put("time", System.currentTimeMillis())
        if (point != null) payload.put("point", point)
        return post(url, payload.toString())
    }

    fun testSend(ctx: Context, done: (Boolean, Int) -> Unit) {
        io.execute {
            val sent = uploadPending(ctx)
            val last = lastPoint(ctx)
            val ok = sendAlert(ctx, "test", last)
            done(ok, sent)
        }
    }

    fun lastPoint(ctx: Context): JSONObject? {
        val p = prefs(ctx)
        val lat = p.getString("track_last_lat", null)?.toDoubleOrNull() ?: return null
        val lon = p.getString("track_last_lon", null)?.toDoubleOrNull() ?: return null
        return JSONObject().put("lat", lat).put("lon", lon)
            .put("time", p.getLong("track_last_fix", 0))
    }

    fun queuedCount(ctx: Context): Int {
        val f = queueFile(ctx)
        if (!f.exists()) return 0
        return runCatching { f.useLines { it.count { l -> l.isNotBlank() } } }.getOrDefault(0)
    }

    private fun post(url: String, body: String): Boolean = try {
        val conn = URL(url).openConnection() as HttpURLConnection
        conn.requestMethod = "POST"
        conn.connectTimeout = 10000; conn.readTimeout = 10000
        conn.doOutput = true
        conn.setRequestProperty("Content-Type", "application/json; charset=utf-8")
        conn.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
        val code = conn.responseCode
        conn.disconnect()
        code in 200..299
    } catch (e: Exception) { false }

    private fun notifyMovement(ctx: Context, distM: Int) {
        runCatching {
            val nm = ctx.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            if (Build.VERSION.SDK_INT >= 26 && nm.getNotificationChannel("tracker_alerts") == null) {
                nm.createNotificationChannel(NotificationChannel(
                    "tracker_alerts", "تنبيهات حركة العربية", NotificationManager.IMPORTANCE_HIGH))
            }
            val b = if (Build.VERSION.SDK_INT >= 26)
                Notification.Builder(ctx, "tracker_alerts")
            else @Suppress("DEPRECATION") Notification.Builder(ctx)
            nm.notify(77, b.setContentTitle("⚠️ العربية اتحركت")
                .setContentText("بعدت $distM متر من مكان وقوفها")
                .setSmallIcon(android.R.drawable.ic_dialog_alert)
                .setAutoCancel(true).build())
        }
    }
}
