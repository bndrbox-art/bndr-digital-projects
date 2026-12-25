package com.benprado.obd

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.abs

/** عيّنة واحدة في منحنيات الرحلة. */
data class Sample(
    val tSec: Long, val rpm: Int, val speed: Int, val coolant: Int,
    val maf: Double, val stft: Double, val ltft: Double, val throttle: Double, val volt: Double
)

data class Trip(
    val id: Long,
    val startMs: Long,
    var endMs: Long = 0,
    var starts: Int = 0,               // عدد مرات تدوير المحرك داخل الرحلة
    var distanceKm: Double = 0.0,
    var maxSpeed: Int = 0,
    var maxRpm: Int = 0,
    var maxCoolant: Int = 0,
    var heavyThrottleSec: Long = 0,    // ثواني دعس فوق 70%
    var highRpmSec: Long = 0,          // ثواني RPM فوق 3500
    val samples: MutableList<Sample> = mutableListOf(),
    val dtcs: MutableSet<String> = mutableSetOf()
) {
    val durationSec: Long get() = ((if (endMs > 0) endMs else System.currentTimeMillis()) - startMs) / 1000
    val avgSpeed: Double get() = if (durationSec > 0) distanceKm / (durationSec / 3600.0) else 0.0
}

/**
 * تسجيل الرحلات محليًا مثل Car Scanner: منحنيات عبر الزمن، مدة، مسافة،
 * مرات تدوير، دعس بنزين. تُحفظ JSON في تخزين التطبيق الداخلي (بدون سيرفر).
 */
object TripRecorder {
    private var appContext: Context? = null
    @Volatile var current: Trip? = null; private set
    private var lastSampleMs = 0L
    private var lastSpeed = 0
    private var engineWasOn = false
    private var lastSaveMs = 0L

    fun init(ctx: Context) { appContext = ctx.applicationContext }

    private fun tripsDir(): File? {
        val ctx = appContext ?: return null
        return File(ctx.filesDir, "trips").apply { mkdirs() }
    }

    @Synchronized
    fun onSample(st: PradoState) {
        val now = System.currentTimeMillis()
        val engineOn = st.rpm > 400
        if (current == null) {
            current = Trip(id = now, startMs = now)
            engineWasOn = false
            lastSpeed = 0
        }
        val trip = current!!
        if (engineOn && !engineWasOn) trip.starts++
        engineWasOn = engineOn

        val dtSec = if (lastSampleMs > 0) (now - lastSampleMs) / 1000.0 else 0.0
        if (dtSec in 0.0..10.0) {
            // مسافة بتكامل السرعة (متوسط السرعتين)
            trip.distanceKm += (st.speed + lastSpeed) / 2.0 * dtSec / 3600.0
            if (st.throttle >= 70.0) trip.heavyThrottleSec += dtSec.toLong().coerceAtLeast(0)
            if (st.rpm >= 3500) trip.highRpmSec += dtSec.toLong().coerceAtLeast(0)
        }
        lastSpeed = st.speed
        lastSampleMs = now
        trip.maxSpeed = maxOf(trip.maxSpeed, st.speed)
        trip.maxRpm = maxOf(trip.maxRpm, st.rpm)
        trip.maxCoolant = maxOf(trip.maxCoolant, st.coolant)
        trip.dtcs.addAll(st.dtcs)

        // عيّنة منحنى كل ثانية تقريبًا
        val tSec = (now - trip.startMs) / 1000
        if (trip.samples.isEmpty() || tSec > trip.samples.last().tSec) {
            trip.samples.add(
                Sample(
                    tSec, st.rpm, st.speed, st.coolant, st.maf, st.stft, st.ltft,
                    st.throttle, st.voltage.replace("V", "").toDoubleOrNull() ?: 0.0
                )
            )
        }
        // حفظ دوري كل 30 ثانية حتى لا تضيع الرحلة لو أُغلق التطبيق
        if (now - lastSaveMs > 30_000) { lastSaveMs = now; save(trip) }
    }

    @Synchronized
    fun onDisconnected() {
        val trip = current ?: return
        trip.endMs = System.currentTimeMillis()
        if (trip.durationSec >= 20) save(trip) else deleteFile(trip)
        current = null
        lastSampleMs = 0
        engineWasOn = false
    }

    private fun fileFor(trip: Trip): File? = tripsDir()?.let { File(it, "trip-${trip.id}.json") }

    private fun deleteFile(trip: Trip) { runCatching { fileFor(trip)?.delete() } }

    @Synchronized
    fun save(trip: Trip) {
        runCatching { fileFor(trip)?.writeText(toJson(trip).toString()) }
    }

    fun listTrips(): List<Trip> {
        val dir = tripsDir() ?: return emptyList()
        val files = dir.listFiles { f -> f.name.startsWith("trip-") } ?: return emptyList()
        return files.mapNotNull { f ->
            runCatching { fromJson(JSONObject(f.readText())) }.getOrNull()
        }.sortedByDescending { it.startMs }
    }

    fun toJson(trip: Trip): JSONObject {
        val o = JSONObject()
        o.put("id", trip.id); o.put("startMs", trip.startMs); o.put("endMs", trip.endMs)
        o.put("starts", trip.starts); o.put("distanceKm", trip.distanceKm)
        o.put("maxSpeed", trip.maxSpeed); o.put("maxRpm", trip.maxRpm); o.put("maxCoolant", trip.maxCoolant)
        o.put("heavyThrottleSec", trip.heavyThrottleSec); o.put("highRpmSec", trip.highRpmSec)
        o.put("dtcs", JSONArray(trip.dtcs.toList()))
        val arr = JSONArray()
        for (s in trip.samples) {
            arr.put(JSONArray().put(s.tSec).put(s.rpm).put(s.speed).put(s.coolant)
                .put(s.maf).put(s.stft).put(s.ltft).put(s.throttle).put(s.volt))
        }
        o.put("samples", arr)
        return o
    }

    private fun fromJson(o: JSONObject): Trip {
        val trip = Trip(
            id = o.optLong("id"), startMs = o.optLong("startMs"), endMs = o.optLong("endMs"),
            starts = o.optInt("starts"), distanceKm = o.optDouble("distanceKm"),
            maxSpeed = o.optInt("maxSpeed"), maxRpm = o.optInt("maxRpm"), maxCoolant = o.optInt("maxCoolant"),
            heavyThrottleSec = o.optLong("heavyThrottleSec"), highRpmSec = o.optLong("highRpmSec")
        )
        val d = o.optJSONArray("dtcs")
        if (d != null) for (i in 0 until d.length()) trip.dtcs.add(d.optString(i))
        val arr = o.optJSONArray("samples")
        if (arr != null) for (i in 0 until arr.length()) {
            val a = arr.optJSONArray(i) ?: continue
            trip.samples.add(
                Sample(a.optLong(0), a.optInt(1), a.optInt(2), a.optInt(3),
                    a.optDouble(4), a.optDouble(5), a.optDouble(6), a.optDouble(7), a.optDouble(8))
            )
        }
        return trip
    }
}

/** تحليل محلي فوري بقواعد + تجهيز تقرير المشاركة للذكاء الاصطناعي. */
object TripAnalysis {

    fun localFindings(trip: Trip): List<String> {
        val ar = S.arabic
        val out = mutableListOf<String>()
        fun add(a: String, e: String) { out.add(if (ar) a else e) }

        if (trip.dtcs.isNotEmpty()) add(
            "أكواد أعطال مسجلة: ${trip.dtcs.joinToString()} — راجع وصفها في شاشة الأعطال.",
            "Stored fault codes: ${trip.dtcs.joinToString()} — see descriptions on the faults screen."
        ) else add("لا أكواد أعطال مسجلة في هذه الرحلة.", "No fault codes recorded on this trip.")

        when {
            trip.maxCoolant >= 105 -> add(
                "الحرارة وصلت ${trip.maxCoolant}° — خطر! افحص ماء الرديتر والمراوح والثرموستات والطلمبة.",
                "Coolant hit ${trip.maxCoolant}°C — danger! Check coolant, fans, thermostat, water pump."
            )
            trip.maxCoolant >= 98 -> add(
                "الحرارة وصلت ${trip.maxCoolant}° — أعلى من الطبيعي، راقب الرديتر والمراوح.",
                "Coolant hit ${trip.maxCoolant}°C — above normal, watch radiator and fans."
            )
            trip.maxCoolant in 80..97 -> add("الحرارة القصوى ${trip.maxCoolant}° ضمن الطبيعي.", "Peak coolant ${trip.maxCoolant}°C is normal.")
            trip.maxCoolant in 1..79 -> add(
                "الحرارة لم تتجاوز ${trip.maxCoolant}° — قد يكون الثرموستات فاتحًا دائمًا.",
                "Coolant never passed ${trip.maxCoolant}°C — thermostat may be stuck open."
            )
        }

        val trims = trip.samples.map { it.stft + it.ltft }
        if (trims.isNotEmpty()) {
            val avgTrim = trims.average()
            when {
                avgTrim >= 10 -> add(
                    "متوسط تصحيح الوقود +${"%.1f".format(avgTrim)}% — خليط فقير: تسريب هواء أو MAF متسخ أو ضغط بنزين ضعيف.",
                    "Average fuel trim +${"%.1f".format(avgTrim)}% — lean: air leak, dirty MAF, or weak fuel pressure."
                )
                avgTrim <= -10 -> add(
                    "متوسط تصحيح الوقود ${"%.1f".format(avgTrim)}% — خليط غني: بخاخات أو منظم ضغط أو MAF.",
                    "Average fuel trim ${"%.1f".format(avgTrim)}% — rich: injectors, regulator, or MAF."
                )
                abs(avgTrim) < 5 -> add("تصحيح الوقود متوازن (متوسط ${"%.1f".format(avgTrim)}%).", "Fuel trim balanced (avg ${"%.1f".format(avgTrim)}%).")
            }
        }

        val volts = trip.samples.map { it.volt }.filter { it > 0 }
        if (volts.isNotEmpty()) {
            val minV = volts.min(); val maxV = volts.max()
            when {
                maxV > 15.0 -> add("جهد الشحن وصل ${"%.1f".format(maxV)}V — عالٍ، افحص منظم الدينمو.", "Charging voltage hit ${"%.1f".format(maxV)}V — high, check alternator regulator.")
                minV < 12.4 && trip.samples.any { it.rpm > 600 } -> add(
                    "الجهد نزل إلى ${"%.1f".format(minV)}V والمحرك شغال — افحص الدينمو والبطارية والأسلاك.",
                    "Voltage dropped to ${"%.1f".format(minV)}V with engine running — check alternator, battery, wiring."
                )
                else -> add("جهد الشحن طبيعي (${"%.1f".format(minV)}–${"%.1f".format(maxV)}V).", "Charging voltage normal (${"%.1f".format(minV)}–${"%.1f".format(maxV)}V).")
            }
        }

        val driveMin = trip.durationSec / 60.0
        if (trip.heavyThrottleSec > 0) {
            val pct = if (trip.durationSec > 0) trip.heavyThrottleSec * 100.0 / trip.durationSec else 0.0
            if (pct > 8) add(
                "دعس بنزين قوي (>70%) لمدة ${trip.heavyThrottleSec} ثانية (${"%.0f".format(pct)}% من الرحلة) — استهلاك وقود عالٍ وتعب للمحرك.",
                "Heavy throttle (>70%) for ${trip.heavyThrottleSec}s (${"%.0f".format(pct)}% of trip) — high fuel use and engine strain."
            ) else add(
                "دعس قوي ${trip.heavyThrottleSec} ثانية فقط — قيادة هادئة عمومًا.",
                "Heavy throttle only ${trip.heavyThrottleSec}s — generally calm driving."
            )
        }
        if (trip.highRpmSec > 60) add(
            "RPM فوق 3500 لمدة ${trip.highRpmSec} ثانية — راجع أسلوب القيادة أو نسب القير.",
            "RPM above 3500 for ${trip.highRpmSec}s — check driving style or gearing."
        )
        if (trip.starts >= 4 && driveMin < 60) add(
            "تدوير المحرك ${trip.starts} مرات في رحلة قصيرة — التدوير المتكرر يتعب البطارية والسلف.",
            "Engine started ${trip.starts} times on a short trip — frequent starts strain battery and starter."
        )
        return out
    }

    /** تقرير كامل نصي + JSON مضغوط للمنحنيات، يُشارك عبر Share Intent. */
    fun shareReport(trip: Trip): String {
        val fmt = SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.US)
        val sb = StringBuilder()
        sb.appendLine("تقرير رحلة — بن برادو (Toyota Prado 2006 GX, 4-cylinder Gulf)")
        sb.appendLine("Trip report — Ben Prado OBD")
        sb.appendLine("البداية/Start: ${fmt.format(Date(trip.startMs))}")
        sb.appendLine("المدة/Duration: ${trip.durationSec / 3600}h ${(trip.durationSec % 3600) / 60}m ${trip.durationSec % 60}s")
        sb.appendLine("المسافة/Distance: ${"%.1f".format(trip.distanceKm)} km")
        sb.appendLine("سرعة قصوى/Max speed: ${trip.maxSpeed} km/h — متوسط/Avg: ${"%.0f".format(trip.avgSpeed)} km/h")
        sb.appendLine("RPM أقصى/Max RPM: ${trip.maxRpm} — حرارة قصوى/Max coolant: ${trip.maxCoolant}°C")
        sb.appendLine("مرات التدوير/Engine starts: ${trip.starts}")
        sb.appendLine("دعس قوي >70%/Heavy throttle: ${trip.heavyThrottleSec}s — RPM>3500: ${trip.highRpmSec}s")
        sb.appendLine("أكواد الأعطال/DTCs: ${if (trip.dtcs.isEmpty()) "none" else trip.dtcs.joinToString()}")
        sb.appendLine()
        sb.appendLine("تحليل محلي/Local analysis:")
        localFindings(trip).forEach { sb.appendLine("- $it") }
        sb.appendLine()
        sb.appendLine("يا Muse حلّل البيانات دي وقول لي المشكلة وين وأعمل شنو بالترتيب.")
        sb.appendLine("المنحنيات JSON: كل عيّنة [tSec, rpm, speedKmh, coolantC, mafGs, stft%, ltft%, throttle%, volt]")
        // تقليل العيّنات للمشاركة: كل 5 ثوانٍ كحد أقصى ~720 عيّنة/ساعة
        val step = maxOf(1, trip.samples.size / 720)
        val arr = JSONArray()
        trip.samples.filterIndexed { i, _ -> i % step == 0 }.forEach { s ->
            arr.put(JSONArray().put(s.tSec).put(s.rpm).put(s.speed).put(s.coolant)
                .put(Math.round(s.maf * 100) / 100.0).put(Math.round(s.stft * 10) / 10.0)
                .put(Math.round(s.ltft * 10) / 10.0).put(Math.round(s.throttle * 10) / 10.0)
                .put(s.volt))
        }
        sb.append(arr.toString())
        return sb.toString()
    }
}
