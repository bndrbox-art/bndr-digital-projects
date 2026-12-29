package com.benprado.obd

import android.app.AlarmManager
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.media.RingtoneManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import java.util.Calendar
import java.util.Locale
import java.util.TimeZone
import kotlin.math.*

/**
 * مواقيت الصلاة وتنبيه قبل الأذان (v32).
 *
 * الحساب محلي بالكامل على الجهاز (لا خدمة خارجية): فلك الشمس
 * (ميل الشمس + معادلة الزمن + زاوية الساعة) بطريقة قطر:
 * الفجر عند 18° تحت الأفق، العشاء بعد المغرب بـ90 دقيقة،
 * العصر بمثل الظل (الجمهور). الافتراضي الدوحة، ويتحدث من GPS.
 * المواقيت تقريبية وقد تختلف دقيقة أو دقيقتين عن جدول الأوقاف.
 *
 * الصوت: «الله أكبر» مرة واحدة بصوت عربي من محرك نطق الجهاز.
 * ما في تسجيل أذان مكي/حرمي مضمّن، لأن ترخيص أي تسجيل جاهز
 * غير واضح؛ لو بندر عنده ملف مرخّص يضيفه لاحقًا.
 */
data class PrayerDay(
    val fajr: Long, val sunrise: Long, val dhuhr: Long,
    val asr: Long, val maghrib: Long, val isha: Long
) {
    fun list(): List<Pair<String, Long>> = listOf(
        "الفجر" to fajr, "الشروق" to sunrise, "الظهر" to dhuhr,
        "العصر" to asr, "المغرب" to maghrib, "العشاء" to isha
    )
    /** الصلوات الخمس فقط (الشروق ما عنده أذان). */
    fun prayers(): List<Pair<String, Long>> = listOf(
        "الفجر" to fajr, "الظهر" to dhuhr, "العصر" to asr,
        "المغرب" to maghrib, "العشاء" to isha
    )
}

object PrayerCalc {
    private fun rad(d: Double) = d * PI / 180.0
    private fun deg(r: Double) = r * 180.0 / PI
    private fun fix360(a: Double): Double { var x = a % 360.0; if (x < 0) x += 360.0; return x }
    private fun fix24(a: Double): Double { var x = a % 24.0; if (x < 0) x += 24.0; return x }

    /** مواقيت يوم (بتوقيت الجهاز) لإحداثيات معينة، كـ epoch millis. */
    fun day(lat: Double, lon: Double, cal: Calendar): PrayerDay {
        val tzHours = TimeZone.getDefault().getOffset(cal.timeInMillis) / 3600000.0
        val y = cal.get(Calendar.YEAR); val m = cal.get(Calendar.MONTH) + 1
        val d = cal.get(Calendar.DAY_OF_MONTH)
        // اليوم اليولياني عند الظهر المحلي تقريبًا
        val jd = julian(y, m, d) - lon / (15.0 * 24.0)
        val (decl, eqt) = sunPosition(jd)
        val noon = fix24(12.0 - eqt) // الظهر الشمسي بالتوقيت الشمسي المحلي

        fun hourAngleTime(angleDeg: Double, morning: Boolean): Double {
            val cosH = (-sin(rad(angleDeg)) - sin(rad(decl)) * sin(rad(lat))) /
                (cos(rad(decl)) * cos(rad(lat)))
            val h = deg(acos(cosH.coerceIn(-1.0, 1.0))) / 15.0
            return if (morning) noon - h else noon + h
        }
        fun asrTime(factor: Double): Double {
            val angle = -deg(atan(1.0 / (factor + tan(rad(abs(lat - decl))))))
            return hourAngleTime(angle, false)
        }
        // من التوقيت الشمسي المحلي إلى توقيت الساعة
        val shift = tzHours - lon / 15.0
        fun toMs(hours: Double): Long {
            val c = cal.clone() as Calendar
            c.set(Calendar.HOUR_OF_DAY, 0); c.set(Calendar.MINUTE, 0)
            c.set(Calendar.SECOND, 0); c.set(Calendar.MILLISECOND, 0)
            return c.timeInMillis + ((hours + shift) * 3600000.0).roundToLong()
        }
        val maghrib = hourAngleTime(0.833, false)
        return PrayerDay(
            fajr = toMs(hourAngleTime(18.0, true)),
            sunrise = toMs(hourAngleTime(0.833, true)),
            dhuhr = toMs(noon),
            asr = toMs(asrTime(1.0)),
            maghrib = toMs(maghrib),
            isha = toMs(maghrib + 1.5) // قطر: العشاء بعد المغرب بـ90 دقيقة
        )
    }

    private fun julian(y0: Int, m0: Int, d: Int): Double {
        var y = y0; var m = m0
        if (m <= 2) { y -= 1; m += 12 }
        val a = floor(y / 100.0); val b = 2 - a + floor(a / 4.0)
        return floor(365.25 * (y + 4716)) + floor(30.6001 * (m + 1)) + d + b - 1524.5
    }

    /** ميل الشمس (درجات) ومعادلة الزمن (ساعات). */
    private fun sunPosition(jd: Double): Pair<Double, Double> {
        val d = jd - 2451545.0
        val g = fix360(357.529 + 0.98560028 * d)
        val q = fix360(280.459 + 0.98564736 * d)
        val l = fix360(q + 1.915 * sin(rad(g)) + 0.020 * sin(rad(2 * g)))
        val e = 23.439 - 0.00000036 * d
        val ra = fix24(deg(atan2(cos(rad(e)) * sin(rad(l)), cos(rad(l)))) / 15.0)
        val decl = deg(asin(sin(rad(e)) * sin(rad(l))))
        val eqt = q / 15.0 - ra
        return decl to eqt
    }
}

object PrayerAlert {
    // الافتراضي الريان، قطر (بندر في جهة الريان/الشحانية)
    const val DOHA_LAT = 25.2919
    const val DOHA_LON = 51.4244
    private const val REQ = 3201
    private const val CHANNEL = "benprado_prayer"

    private fun prefs(ctx: Context) =
        ctx.getSharedPreferences("benprado", Context.MODE_PRIVATE)

    fun enabled(ctx: Context) = prefs(ctx).getBoolean("prayer_enabled", true)
    fun setEnabled(ctx: Context, on: Boolean) {
        prefs(ctx).edit().putBoolean("prayer_enabled", on).apply()
        if (on) schedule(ctx) else cancel(ctx)
    }
    /** tts = «الله أكبر» بصوت الجهاز، tone = نغمة، silent = إشعار بس. */
    fun sound(ctx: Context) = prefs(ctx).getString("prayer_sound", "tts") ?: "tts"
    fun setSound(ctx: Context, v: String) =
        prefs(ctx).edit().putString("prayer_sound", v).apply()

    fun lat(ctx: Context) = prefs(ctx).getFloat("prayer_lat", DOHA_LAT.toFloat()).toDouble()
    fun lon(ctx: Context) = prefs(ctx).getFloat("prayer_lon", DOHA_LON.toFloat()).toDouble()
    fun locName(ctx: Context) = prefs(ctx).getString("prayer_loc", null)
        ?: if (S.arabic) "الريان، قطر (افتراضي)" else "Al Rayyan, Qatar (default)"

    fun saveLocation(ctx: Context, lat: Double, lon: Double, name: String) {
        prefs(ctx).edit().putFloat("prayer_lat", lat.toFloat())
            .putFloat("prayer_lon", lon.toFloat()).putString("prayer_loc", name).apply()
        ensureYear(ctx, force = true) // مواقيت السنة للموقع الجديد
        schedule(ctx)
    }

    // ===== مواقيت سنة كاملة محفوظة داخل التطبيق (بدون تحديث يومي/نت) =====
    private fun yearFile(ctx: Context, year: Int) =
        java.io.File(ctx.filesDir, "prayer_year_$year.txt")

    /** توليد/تجديد مواقيت السنة الحالية كاملة للموقع الحالي وحفظها محليًا. */
    fun ensureYear(ctx: Context, force: Boolean = false): Int {
        val year = Calendar.getInstance().get(Calendar.YEAR)
        val f = yearFile(ctx, year)
        val metaLat = prefs(ctx).getFloat("prayer_year_lat", 0f)
        val metaLon = prefs(ctx).getFloat("prayer_year_lon", 0f)
        if (!force && f.exists() && f.length() > 1000 &&
            kotlin.math.abs(metaLat - lat(ctx).toFloat()) < 0.001f &&
            kotlin.math.abs(metaLon - lon(ctx).toFloat()) < 0.001f) {
            return prefs(ctx).getInt("prayer_year_days", 0)
        }
        val cal = Calendar.getInstance().apply {
            set(Calendar.YEAR, year); set(Calendar.MONTH, 0); set(Calendar.DAY_OF_MONTH, 1)
        }
        val sb = StringBuilder()
        var days = 0
        while (cal.get(Calendar.YEAR) == year) {
            val d = PrayerCalc.day(lat(ctx), lon(ctx), cal)
            sb.append(cal.get(Calendar.DAY_OF_YEAR)).append(',')
                .append(d.fajr).append(',').append(d.sunrise).append(',')
                .append(d.dhuhr).append(',').append(d.asr).append(',')
                .append(d.maghrib).append(',').append(d.isha).append('\n')
            days++; cal.add(Calendar.DAY_OF_YEAR, 1)
        }
        runCatching { f.writeText(sb.toString()) }
        prefs(ctx).edit().putInt("prayer_year", year).putInt("prayer_year_days", days)
            .putFloat("prayer_year_lat", lat(ctx).toFloat())
            .putFloat("prayer_year_lon", lon(ctx).toFloat()).apply()
        return days
    }

    fun yearInfo(ctx: Context): Pair<Int, Int> {
        val days = ensureYear(ctx)
        return Calendar.getInstance().get(Calendar.YEAR) to days
    }

    /** يوم من جدول السنة المحفوظ، أو حساب مباشر لو ما لقيناه. */
    fun cachedDay(ctx: Context, cal: Calendar): PrayerDay {
        ensureYear(ctx)
        val f = yearFile(ctx, cal.get(Calendar.YEAR))
        val doy = cal.get(Calendar.DAY_OF_YEAR)
        runCatching {
            f.bufferedReader().useLines { lines ->
                for (line in lines) {
                    val parts = line.split(',')
                    if (parts.size == 7 && parts[0].toIntOrNull() == doy) {
                        return PrayerDay(parts[1].toLong(), parts[2].toLong(),
                            parts[3].toLong(), parts[4].toLong(),
                            parts[5].toLong(), parts[6].toLong())
                    }
                }
            }
        }
        return PrayerCalc.day(lat(ctx), lon(ctx), cal)
    }

    fun today(ctx: Context): PrayerDay = cachedDay(ctx, Calendar.getInstance())

    /** الصلاة الجاية (الاسم، وقت الأذان) — اليوم أو فجر بكرة. */
    fun nextPrayer(ctx: Context, now: Long = System.currentTimeMillis()): Pair<String, Long> {
        for ((name, t) in today(ctx).prayers()) if (t > now) return name to t
        val tomorrow = Calendar.getInstance().apply { add(Calendar.DAY_OF_YEAR, 1) }
        return "الفجر" to cachedDay(ctx, tomorrow).fajr
    }

    private fun pendingIntent(ctx: Context, name: String, at: Long): PendingIntent {
        val intent = Intent(ctx, PrayerReceiver::class.java)
            .putExtra("prayer_name", name).putExtra("prayer_at", at)
        return PendingIntent.getBroadcast(ctx, REQ, intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
    }

    fun cancel(ctx: Context) {
        val am = ctx.getSystemService(Context.ALARM_SERVICE) as? AlarmManager ?: return
        runCatching { am.cancel(pendingIntent(ctx, "", 0)) }
    }

    /**
     * جدولة تنبيه قبل الأذان الجاي بخمس دقائق.
     * v39 إصلاح المغرب: (١) لو التطبيق اتفتح جوه الخمس دقائق ذاتها
     * التنبيه بيطلع طوالي مرة واحدة بدل ما يتخطى للصلاة البعدها؛
     * (٢) المنبه من نوع منبه الساعة (setAlarmClock) عشان ما يتأجل
     * بقيود المنبهات الدقيقة/توفير الطاقة في الشاشة الصينية؛
     * (٣) الجدولة بتتجدد مع كل فتح/رجوع للتطبيق (onResume).
     */
    fun schedule(ctx: Context) {
        if (!enabled(ctx)) { cancel(ctx); return }
        val am = ctx.getSystemService(Context.ALARM_SERVICE) as? AlarmManager ?: return
        val now = System.currentTimeMillis()
        var (name, at) = nextPrayer(ctx, now)
        if (at - now in 1..(5 * 60_000L)) {
            // جوه نافذة الخمس دقائق: نبّه هسي مرة واحدة، وبعدين جدوِل البعدها
            if (prefs(ctx).getLong("prayer_last_alert_at", 0) != at) {
                prefs(ctx).edit().putLong("prayer_last_alert_at", at).apply()
                notify(ctx, name, at)
                playSound(ctx)
            }
            val n = nextPrayer(ctx, at + 60_000L); name = n.first; at = n.second
        }
        val alertAt = at - 5 * 60_000L
        prefs(ctx).edit().putLong("prayer_next_alert_at", alertAt)
            .putString("prayer_next_alert_name", name).apply()
        val pi = pendingIntent(ctx, name, at)
        val show = PendingIntent.getActivity(ctx, REQ + 2,
            Intent(ctx, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        runCatching {
            am.setAlarmClock(AlarmManager.AlarmClockInfo(alertAt, show), pi)
        }.onFailure {
            runCatching {
                val exact = Build.VERSION.SDK_INT < 31 || am.canScheduleExactAlarms()
                if (exact) am.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, alertAt, pi)
                else am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, alertAt, pi)
            }.onFailure {
                runCatching { am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, alertAt, pi) }
            }
        }
    }

    /** وقت التنبيه الجاي المحفوظ عند آخر جدولة (للعرض في الإعدادات). */
    fun nextAlertAt(ctx: Context) = prefs(ctx).getLong("prayer_next_alert_at", 0)

    private fun playTone(ctx: Context) {
        runCatching {
            val uri = RingtoneManager.getDefaultUri(RingtoneManager.TYPE_NOTIFICATION)
            RingtoneManager.getRingtone(ctx, uri)?.play()
        }
    }

    fun notify(ctx: Context, name: String, at: Long = 0) {
        val nm = ctx.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
            ?: return
        if (Build.VERSION.SDK_INT >= 26) {
            nm.createNotificationChannel(NotificationChannel(
                CHANNEL, if (S.arabic) "تنبيه الصلاة" else "Prayer alert",
                NotificationManager.IMPORTANCE_HIGH))
        }
        val open = PendingIntent.getActivity(ctx, REQ + 1,
            Intent(ctx, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        val mins = if (at > 0) ((at - System.currentTimeMillis()) / 60000L).toInt() else 5
        val text = when {
            mins <= 0 -> if (S.arabic) "حان وقت أذان $name" else "$name adhan time"
            mins == 1 -> if (S.arabic) "باقي دقيقة على أذان $name" else "1 minute to $name adhan"
            else -> if (S.arabic) "باقي $mins دقائق على أذان $name" else "$mins minutes to $name adhan"
        }
        val b = if (Build.VERSION.SDK_INT >= 26)
            android.app.Notification.Builder(ctx, CHANNEL)
        else @Suppress("DEPRECATION") android.app.Notification.Builder(ctx)
        val n = b.setSmallIcon(android.R.drawable.ic_dialog_info)
            .setContentTitle(if (S.arabic) "🕌 الصلاة" else "🕌 Prayer")
            .setContentText(text).setContentIntent(open).setAutoCancel(true).build()
        runCatching { nm.notify(REQ, n) }
    }

    /** «الله أكبر» مرة واحدة بصوت عربي من الجهاز، أو نغمة، حسب الإعداد. */
    fun playSound(ctx: Context, done: () -> Unit = {}) {
        when (sound(ctx)) {
            "silent" -> done()
            "tone" -> { playTone(ctx); done() }
            else -> speakAllahuAkbar(ctx, done)
        }
    }

    fun speakAllahuAkbar(ctx: Context, done: () -> Unit = {}) {
        var finished = false
        fun finish(tts: TextToSpeech?) {
            if (finished) return; finished = true
            runCatching { tts?.stop(); tts?.shutdown() }
            done()
        }
        var tts: TextToSpeech? = null
        // لو تهيئة TTS ما رجعت أصلًا، ما نعلّق المستقبِل للأبد
        Handler(Looper.getMainLooper()).postDelayed({ finish(tts) }, 20000)
        tts = TextToSpeech(ctx.applicationContext) { status ->
            val t = tts
            if (status != TextToSpeech.SUCCESS || t == null) {
                // ما في محرك نطق في الشاشة: نغمة بدل صمت (ده كان بيخلي
                // تنبيه المغرب يعدي بدون أي صوت)
                finish(t); playTone(ctx); return@TextToSpeech
            }
            val ar = Locale("ar")
            if (t.isLanguageAvailable(ar) < TextToSpeech.LANG_AVAILABLE) {
                // ما في صوت عربي: نغمة بدل صوت مشوّه/صامت
                finish(t); playTone(ctx); return@TextToSpeech
            }
            t.language = ar
            t.setSpeechRate(0.85f)
            t.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                override fun onStart(id: String?) {}
                override fun onDone(id: String?) { Handler(Looper.getMainLooper()).post { finish(t) } }
                @Deprecated("deprecated") override fun onError(id: String?) {
                    Handler(Looper.getMainLooper()).post { finish(t) }
                }
            })
            val r = t.speak("الله أكبر", TextToSpeech.QUEUE_FLUSH, null, "prayer_alert")
            if (r == TextToSpeech.ERROR) { finish(t); playTone(ctx) }
            else Handler(Looper.getMainLooper()).postDelayed({ finish(t) }, 15000)
        }
    }
}

class PrayerReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (!PrayerAlert.enabled(context)) return
        val name = intent.getStringExtra("prayer_name") ?: ""
        val at = intent.getLongExtra("prayer_at", 0)
        val prefs = context.getSharedPreferences("benprado", Context.MODE_PRIVATE)
        if (at > 0 && prefs.getLong("prayer_last_alert_at", 0) == at) {
            PrayerAlert.schedule(context); return // اتنبّه خلاص، ما نكرر
        }
        if (at > 0) prefs.edit().putLong("prayer_last_alert_at", at).apply()
        PrayerAlert.notify(context, name, at)
        val pending = goAsync()
        PrayerAlert.playSound(context) {
            PrayerAlert.schedule(context) // تنبيه الصلاة البعدها
            runCatching { pending.finish() }
        }
        // شبكة أمان: جدولة تالية حتى لو الصوت علّق
        Handler(Looper.getMainLooper()).postDelayed({
            PrayerAlert.schedule(context)
        }, 20000)
    }
}
