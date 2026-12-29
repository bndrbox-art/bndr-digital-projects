package com.benprado.obd

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.*

/** عيّنة واحدة في منحنيات الرحلة. */
data class Sample(
    val tSec: Long, val rpm: Int, val speed: Int, val coolant: Int,
    val maf: Double, val stft: Double, val ltft: Double, val throttle: Double, val volt: Double
)

data class GpsPoint(val ts: Long, val lat: Double, val lon: Double,
                    val alt: Double, val speedKmh: Double, val accuracy: Double)

/** جزء مسافة بمصدر واحد: ECU والبلوتوث متصل، أو GPS والبلوتوث فاصل. بدون ازدواج. */
data class DistanceSegment(
    val source: String,                // "ECU" أو "GPS"
    val startMs: Long,
    var endMs: Long = 0,
    var km: Double = 0.0
)

/** فترة فصل بلوتوث داخل الرحلة: زمنها ومسافة GPS المقطوعة خلالها. */
data class DisconnectPeriod(
    val startMs: Long,
    var endMs: Long = 0,               // 0 = لسه فاصل وقت كتابة التقرير
    val gpsKmAtStart: Double = 0.0,
    var gpsKmDuring: Double = 0.0,
    val reason: String = "bluetooth"   // bluetooth | ecu_silent (BLE رابط لكن ECU ساكت)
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
    var fuelLiters: Double = 0.0,      // وقود مستهلك تقديري من MAF
    var heavyThrottleSec: Long = 0,    // ثواني دعس فوق 70%
    var highRpmSec: Long = 0,          // ثواني RPM فوق 3500
    val samples: MutableList<Sample> = mutableListOf(),
    val dtcs: MutableSet<String> = mutableSetOf(),
    var dtcChecked: Boolean = false,
    val gpsPoints: MutableList<GpsPoint> = mutableListOf(),
    var gpsDistanceKm: Double = 0.0,
    var gpsMaxSpeed: Double = 0.0,
    val disconnects: MutableList<DisconnectPeriod> = mutableListOf(),
    // v38: المسافة الأساسية الحقيقية الظاهرة في كل شي هي GPS.
    // mergedDistanceKm يبقى اسم الحقل القديم للتوافق، وقيمته = GPS بس.
    // مسافة كمبيوتر العربية (distanceKm) داعمة للمقارنة فقط، ما بتحرك
    // آخر رحلة/Trip A/B/العداد الداخلي/مدى البنزين.
    // @Volatile: الواجهة تقرأها حية كل ثانية أثناء المشي بدون قفل
    @Volatile var mergedDistanceKm: Double = 0.0,
    var ecuSegmentKm: Double = 0.0,
    var gpsSegmentKm: Double = 0.0,
    val distanceSegments: MutableList<DistanceSegment> = mutableListOf()
) {
    val durationSec: Long get() = ((if (endMs > 0) endMs else System.currentTimeMillis()) - startMs) / 1000
    /** الأساسية: GPS. الاحتياط الوحيد رحلة قديمة/بدون أي نقطة GPS. */
    val primaryKm: Double get() = if (gpsDistanceKm > 0) gpsDistanceKm else mergedDistanceKm
    val avgSpeed: Double get() = if (durationSec > 0) primaryKm / (durationSec / 3600.0) else 0.0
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
    @Volatile var ecuConnected = false; private set
    // نقاط GPS قبل ما تتأكد رحلة حقيقية: حركة ركن/انجراف قصيرة ما تعمل رحلة
    private val pendingGps = mutableListOf<GpsPoint>()

    /** إضافة جزء مسافة لمصدره ودمجه بدون ازدواج، مع تجميع الأجزاء المتتالية. */
    private fun addSegmentKm(trip: Trip, source: String, km: Double, nowMs: Long) {
        if (!km.isFinite() || km <= 0) return
        trip.mergedDistanceKm += km
        if (source == "ECU") trip.ecuSegmentKm += km else trip.gpsSegmentKm += km
        val last = trip.distanceSegments.lastOrNull()
        if (last != null && last.source == source && nowMs - last.endMs < 120_000) {
            last.endMs = nowMs; last.km += km
        } else trip.distanceSegments.add(DistanceSegment(source, nowMs, nowMs, km))
    }

    fun init(ctx: Context) { appContext = ctx.applicationContext }

    private fun tripsDir(): File? {
        val ctx = appContext ?: return null
        return File(ctx.filesDir, "trips").apply { mkdirs() }
    }

    @Synchronized
    fun onSample(st: PradoState) {
        val now = System.currentTimeMillis()
        ecuConnected = true
        // رجع البلوتوث: اقفل فترة الفصل المفتوحة وسجّل مسافة GPS خلالها
        current?.disconnects?.lastOrNull()?.takeIf { it.endMs == 0L }?.let { p ->
            p.endMs = now
            p.gpsKmDuring = (current!!.gpsDistanceKm - p.gpsKmAtStart).coerceAtLeast(0.0)
        }
        val engineOn = st.rpm > 400
        // فجوة طويلة بعد فصل = رحلة جديدة، والقديمة محفوظة كاملة
        current?.let { if (lastSampleMs > 0 && now - lastSampleMs > 30 * 60_000L) finalizeCurrent() }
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
            // مسافة بتكامل السرعة (متوسط السرعتين) — مصدر ECU والبلوتوث متصل
            val dKm = (st.speed + lastSpeed) / 2.0 * dtSec / 3600.0
            trip.distanceKm += dKm
            trip.ecuSegmentKm = trip.distanceKm // مقارنة بس، ما أساسية
            trip.fuelLiters += FuelCalc.litersPerHour(st.maf) * dtSec / 3600.0
            if (st.throttle >= 70.0) trip.heavyThrottleSec += dtSec.toLong().coerceAtLeast(0)
            if (st.rpm >= 3500) trip.highRpmSec += dtSec.toLong().coerceAtLeast(0)
        }
        lastSpeed = st.speed
        lastSampleMs = now
        trip.maxSpeed = maxOf(trip.maxSpeed, st.speed)
        trip.maxRpm = maxOf(trip.maxRpm, st.rpm)
        trip.maxCoolant = maxOf(trip.maxCoolant, st.coolant)
        trip.dtcs.addAll(st.dtcs)
        if (st.dtcChecked) trip.dtcChecked = true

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
        // ملف الرحلة يتكتب مرة بعد قفل السويتش/الفصل، ما كل 10 ثواني
    }

    /** فصل مؤقت: الرحلة تبقى مفتوحة ومحفوظة، وتكمل عند إعادة الربط.
     *  GPS يستمر مستقلًا أثناء الفصل؛ مسافة ECU تتوقف لحدي ما يرجع البلوتوث. */
    @Synchronized
    fun onDisconnected() {
        ecuConnected = false
        current?.let { trip ->
            if (trip.disconnects.lastOrNull()?.endMs != 0L)
                trip.disconnects.add(DisconnectPeriod(System.currentTimeMillis(),
                    gpsKmAtStart = trip.gpsDistanceKm))
            save(trip)
        }
        lastSampleMs = 0
        engineWasOn = false
    }

    /**
     * ECU ساكت والBLE لسه رابط (قفل سويتش/محرك طافي): ما نسجل عينات من
     * قيم قديمة، وما نعمل رحلة جديدة. GPS يكمل المسافة المدمجة لو العربية
     * اتحركت فعلًا، والفترة تتسجل بمصدرها عشان التقرير ما يخلط.
     */
    @Synchronized
    fun onReadingsSilent() {
        ecuConnected = false
        val trip = current ?: return
        val hadActivity = trip.maxRpm > 400 || trip.mergedDistanceKm > 0.05
        if (hadActivity && trip.disconnects.lastOrNull()?.endMs != 0L)
            trip.disconnects.add(DisconnectPeriod(System.currentTimeMillis(),
                gpsKmAtStart = trip.gpsDistanceKm, reason = "ecu_silent"))
    }

    @Synchronized
    fun finalizeCurrent() {
        val trip = current ?: return
        trip.endMs = System.currentTimeMillis()
        trip.disconnects.lastOrNull()?.takeIf { it.endMs == 0L }?.let { p ->
            p.endMs = trip.endMs
            p.gpsKmDuring = (trip.gpsDistanceKm - p.gpsKmAtStart).coerceAtLeast(0.0)
        }
        if (trip.samples.size >= 3 || trip.gpsPoints.size >= 3) save(trip) else deleteFile(trip)
        current = null
        lastSampleMs = 0
        engineWasOn = false
        pendingGps.clear()
    }

    fun haversineKm(a: GpsPoint, b: GpsPoint): Double {
        val r = 6371.0
        val dLat = Math.toRadians(b.lat - a.lat)
        val dLon = Math.toRadians(b.lon - a.lon)
        val h = sin(dLat / 2).pow(2) +
            cos(Math.toRadians(a.lat)) * cos(Math.toRadians(b.lat)) * sin(dLon / 2).pow(2)
        return 2 * r * asin(sqrt(h))
    }

    /** نقطة GPS: تُسجَّل في الرحلة الحالية، أو تبدأ رحلة لو العربية ماشة. */
    @Synchronized
    fun onGps(pt: GpsPoint) {
        if (pt.accuracy > 60.0) return
        if (current == null) {
            if (pt.speedKmh < 5.0) { pendingGps.clear(); return }
            // حركة قصيرة (ركن/مناورة/انجراف GPS) ما تعمل رحلة وهمية تبقى
            // هي «الأخيرة» في التصدير بدل الرحلة الحقيقية. ننتظر مشيًا
            // مؤكدًا: 150 مترًا على الأقل قبل إنشاء رحلة GPS فقط.
            val lastPending = pendingGps.lastOrNull()
            if (lastPending != null && pt.ts - lastPending.ts > 120_000) pendingGps.clear()
            pendingGps.add(pt)
            var bufferedKm = 0.0
            for (i in 1 until pendingGps.size)
                bufferedKm += haversineKm(pendingGps[i - 1], pendingGps[i])
            if (bufferedKm < 0.15) return
            current = Trip(id = pendingGps.first().ts, startMs = pendingGps.first().ts)
            val replay = pendingGps.toList(); pendingGps.clear()
            replay.dropLast(1).forEach { onGps(it) }
        }
        val trip = current!!
        val last = trip.gpsPoints.lastOrNull()
        if (last != null) {
            if (pt.ts - last.ts < 900) return
            val d = haversineKm(last, pt)
            val dtH = (pt.ts - last.ts) / 3_600_000.0
            // تجاهل قفزات GPS الوهمية
            if (dtH > 0 && d / dtH < 220.0 && d > 0.002) {
                trip.gpsDistanceKm += d
                // GPS هي الأساسية دائمًا، متصل البلوتوث أو فاصل.
                addSegmentKm(trip, "GPS", d, pt.ts)
            }
        }
        trip.gpsPoints.add(pt)
        trip.gpsMaxSpeed = maxOf(trip.gpsMaxSpeed, pt.speedKmh)
        // GPS شغال والبلوتوث فاصل: حدّث مسافة فترة الفصل المفتوحة أول بأول
        trip.disconnects.lastOrNull()?.takeIf { it.endMs == 0L }?.let { p ->
            p.gpsKmDuring = (trip.gpsDistanceKm - p.gpsKmAtStart).coerceAtLeast(0.0)
        }
        // لا حفظ دوري — مرة واحدة عند قفل السويتش
    }

    private fun fileFor(trip: Trip): File? = tripsDir()?.let { File(it, "trip-${trip.id}.json") }

    private fun deleteFile(trip: Trip) { runCatching { fileFor(trip)?.delete() } }

    private val saveExecutor = java.util.concurrent.Executors.newSingleThreadExecutor { r ->
        Thread(r, "benprado-trip-save").apply { isDaemon = true }
    }
    @Synchronized
    fun save(trip: Trip) {
        // v37: لقطة سريعة بس تحت القفل، وتحويل JSON وكتابة القرص في خيط
        // خلفي. قبل كده toJson كله (عينات+نقاط GPS الرحلة كلها) كان بيتنفذ
        // على خيط الواجهة عند قفل السويتش وتحت قفل TripRecorder، فيجمد
        // الشاشة ويحجب GPS والقرايات لحدي ما يخلص.
        val file = fileFor(trip) ?: return
        val snap = trip.copy(
            samples = ArrayList(trip.samples),
            dtcs = HashSet(trip.dtcs),
            gpsPoints = ArrayList(trip.gpsPoints),
            disconnects = trip.disconnects.map { it.copy() }.toMutableList(),
            distanceSegments = trip.distanceSegments.map { it.copy() }.toMutableList()
        )
        saveExecutor.execute {
            runCatching { file.writeText(toJson(snap).toString()) }
        }
    }

    // v33 خفيف: كاش للرحلات المقروءة — قبل كده كل تحديث ملخص (5 ثوانٍ)
    // كان يقرأ ويحلل كل ملفات الرحلات JSON من القرص على خيط الواجهة،
    // وده بيجمد الزر. هسي إعادة قراية بس لو ملف اتغير حجمه/زمنه.
    private val tripCache = HashMap<String, Triple<Long, Long, Trip>>()
    private val cacheLock = Object()
    // v37: بدون قفل TripRecorder العام. قبل كده قراية وتحليل ملفات الرحلات
    // كانت تحت نفس قفل onSample/onGps، فتجمّد الواجهة (GPS على خيطها)
    // وتحجب القرايات. هسي قفل صغير للكاش بس، والقراية والتحليل براه.
    fun listTrips(): List<Trip> {
        val dir = tripsDir() ?: return emptyList()
        val files = dir.listFiles { f -> f.name.startsWith("trip-") } ?: return emptyList()
        val seen = HashSet<String>()
        val out = ArrayList<Trip>(files.size)
        for (f in files) {
            seen.add(f.name)
            val cached = synchronized(cacheLock) { tripCache[f.name] }
            if (cached != null && cached.first == f.lastModified() && cached.second == f.length()) {
                out.add(cached.third)
            } else {
                val t = runCatching { fromJson(JSONObject(f.readText())) }.getOrNull() ?: continue
                synchronized(cacheLock) {
                    tripCache[f.name] = Triple(f.lastModified(), f.length(), t)
                }
                out.add(t)
            }
        }
        synchronized(cacheLock) { tripCache.keys.retainAll(seen) }
        return out.sortedByDescending { it.startMs }
    }

    /** مقارنة شهرية GPS (أساسية) مقابل ECU (داعمة): تجميع عند التقرير/الحفظ بس، من الكاش. */
    fun monthlyComparison(refMs: Long = System.currentTimeMillis()): JSONObject {
        val cal = java.util.Calendar.getInstance().apply { timeInMillis = refMs }
        val y = cal.get(java.util.Calendar.YEAR); val m = cal.get(java.util.Calendar.MONTH)
        val all = LinkedHashMap<Long, Trip>()
        listTrips().forEach { all[it.id] = it }
        current?.let { all[it.id] = it }
        var gps = 0.0; var ecu = 0.0; var n = 0
        for (tr in all.values) {
            cal.timeInMillis = tr.startMs
            if (cal.get(java.util.Calendar.YEAR) == y && cal.get(java.util.Calendar.MONTH) == m) {
                gps += tr.primaryKm; ecu += tr.distanceKm; n++
            }
        }
        return JSONObject().put("month", "%04d-%02d".format(y, m + 1)).put("trips", n)
            .put("primaryGpsKm", gps).put("supportingEcuKm", ecu)
            .put("diffKm", gps - ecu)
            .put("diffPctVsEcu", if (ecu > 0.5) (gps - ecu) / ecu * 100 else JSONObject.NULL)
            .put("note", "GPS is the primary distance shown everywhere; ECU km is supporting comparison only and stops during Bluetooth disconnects, so a monthly gap can simply be disconnect time, not a faulty car odometer.")
    }

    fun toJson(trip: Trip): JSONObject {
        val o = JSONObject()
        o.put("id", trip.id); o.put("startMs", trip.startMs); o.put("endMs", trip.endMs)
        o.put("starts", trip.starts); o.put("distanceKm", trip.distanceKm).put("fuelLiters", trip.fuelLiters)
        o.put("maxSpeed", trip.maxSpeed); o.put("maxRpm", trip.maxRpm); o.put("maxCoolant", trip.maxCoolant)
        o.put("heavyThrottleSec", trip.heavyThrottleSec); o.put("highRpmSec", trip.highRpmSec)
        o.put("dtcs", JSONArray(trip.dtcs.toList())); o.put("dtcChecked", trip.dtcChecked)
        val arr = JSONArray()
        for (s in trip.samples) {
            arr.put(JSONArray().put(s.tSec).put(s.rpm).put(s.speed).put(s.coolant)
                .put(s.maf).put(s.stft).put(s.ltft).put(s.throttle).put(s.volt))
        }
        o.put("samples", arr)
        o.put("gpsDistanceKm", trip.gpsDistanceKm); o.put("gpsMaxSpeed", trip.gpsMaxSpeed)
        // وحدات صريحة: 0.023 km يعني 23 مترًا، ما 23 كم
        o.put("gpsDistanceMeters", trip.gpsDistanceKm * 1000.0)
        o.put("distanceUnits", "all *Km fields are kilometres; gpsDistanceMeters is metres")
        o.put("tripWindow", JSONObject()
            .put("startMs", trip.startMs).put("endMs", trip.endMs)
            .put("startLocal", SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(Date(trip.startMs)))
            .put("endLocal", if (trip.endMs > 0)
                SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(Date(trip.endMs))
                else "still open / لسه مفتوحة")
            .put("scope", "THIS trip window only. Internal accumulated odometer in the text report is cumulative across all trips since install/reset, NOT this trip."))
        o.put("samplesNote", "samples are recorded only on fresh ECU speed/RPM replies; ECU-silent periods record no stale samples")
        val disc = JSONArray()
        for (p in trip.disconnects) disc.put(JSONObject()
            .put("startMs", p.startMs).put("endMs", p.endMs)
            .put("durationSec", if (p.endMs > 0) (p.endMs - p.startMs) / 1000 else 0)
            .put("gpsKmDuringDisconnect", p.gpsKmDuring).put("reason", p.reason)
            .put("label", if (p.reason == "ecu_silent")
                "سكوت كمبيوتر/ECU silent (BLE stayed connected, NOT a Bluetooth disconnect)"
                else "فصل بلوتوث/Bluetooth disconnect")
            .put("note", if (p.reason == "ecu_silent")
                "ECU silent (engine off / switch only) while BLE stayed connected: this is NOT a Bluetooth disconnect. ECU distance stopped, GPS kept counting independently. This does NOT mean the car speedometer/odometer is faulty."
                else "Bluetooth disconnected: ECU distance stopped, GPS distance kept counting independently. This does NOT mean the car speedometer/odometer is faulty."))
        o.put("bluetoothDisconnects", disc) // اسم قديم للتوافق؛ جواه فترات reason=ecu_silent دي سكوت كمبيوتر ما فصل بلوتوث
        o.put("ecuSilentPeriods", trip.disconnects.count { it.reason == "ecu_silent" })
        o.put("bluetoothDisconnectPeriods", trip.disconnects.count { it.reason != "ecu_silent" })
        o.put("primaryDistanceKm", trip.primaryKm).put("primarySource", "GPS")
        o.put("mergedDistanceKm", trip.mergedDistanceKm) // توافق قديم = GPS الأساسية
        o.put("monthlyComparison", monthlyComparison(trip.startMs))
        o.put("ecuSegmentKm", trip.ecuSegmentKm).put("gpsSegmentKm", trip.gpsSegmentKm)
        val segs = JSONArray()
        for (s in trip.distanceSegments) segs.put(JSONObject()
            .put("source", s.source).put("startMs", s.startMs).put("endMs", s.endMs)
            .put("km", s.km))
        o.put("distanceSegments", segs)
        o.put("howToReadDistances", JSONObject()
            .put("ecuDistanceKm", "Supporting comparison only. Integrated from ECU speed ONLY while Bluetooth was connected; stops during disconnects; never drives the displayed distance.")
            .put("gpsDistanceKm", "Independent GPS (phone/head unit). It keeps counting while Bluetooth is disconnected, as long as the app and GPS run.")
            .put("primaryDistanceKm", "GPS distance. This is THE distance shown everywhere: last trip, Trip A/B, internal odometer, fuel range and consumption. ECU km (distanceKm) is supporting comparison only.")
            .put("gpsCaveat", "GPS is practically reliable outdoors, but can weaken or drop in tunnels, basements/underground parking, and dense covered areas; GPS km during such places may undercount.")
            .put("warning", "ECU km lower than GPS km after a Bluetooth disconnect is EXPECTED and is NOT evidence of a faulty car speedometer or odometer. Only compare ECU vs GPS over periods with no disconnect."))
        val g = JSONArray()
        for (pt in trip.gpsPoints) g.put(JSONArray().put(pt.ts).put(pt.lat).put(pt.lon)
            .put(pt.alt).put(pt.speedKmh).put(pt.accuracy))
        o.put("gps", g)
        return o
    }

    private fun fromJson(o: JSONObject): Trip {
        val trip = Trip(
            id = o.optLong("id"), startMs = o.optLong("startMs"), endMs = o.optLong("endMs"),
            starts = o.optInt("starts"), distanceKm = o.optDouble("distanceKm"), fuelLiters = o.optDouble("fuelLiters"),
            maxSpeed = o.optInt("maxSpeed"), maxRpm = o.optInt("maxRpm"), maxCoolant = o.optInt("maxCoolant"),
            heavyThrottleSec = o.optLong("heavyThrottleSec"), highRpmSec = o.optLong("highRpmSec")
        )
        val d = o.optJSONArray("dtcs")
        if (d != null) for (i in 0 until d.length()) trip.dtcs.add(d.optString(i))
        trip.dtcChecked = o.optBoolean("dtcChecked", trip.dtcs.isNotEmpty())
        val arr = o.optJSONArray("samples")
        if (arr != null) for (i in 0 until arr.length()) {
            val a = arr.optJSONArray(i) ?: continue
            trip.samples.add(
                Sample(a.optLong(0), a.optInt(1), a.optInt(2), a.optInt(3),
                    a.optDouble(4), a.optDouble(5), a.optDouble(6), a.optDouble(7), a.optDouble(8))
            )
        }
        trip.gpsDistanceKm = o.optDouble("gpsDistanceKm"); trip.gpsMaxSpeed = o.optDouble("gpsMaxSpeed")
        val disc = o.optJSONArray("bluetoothDisconnects")
        if (disc != null) for (i in 0 until disc.length()) {
            val p = disc.optJSONObject(i) ?: continue
            trip.disconnects.add(DisconnectPeriod(p.optLong("startMs"), p.optLong("endMs"),
                gpsKmDuring = p.optDouble("gpsKmDuringDisconnect"),
                reason = p.optString("reason", "bluetooth")))
        }
        val g = o.optJSONArray("gps")
        if (g != null) for (i in 0 until g.length()) {
            val a = g.optJSONArray(i) ?: continue
            trip.gpsPoints.add(GpsPoint(a.optLong(0), a.optDouble(1), a.optDouble(2),
                a.optDouble(3), a.optDouble(4), a.optDouble(5)))
        }
        val segs = o.optJSONArray("distanceSegments")
        if (segs != null) for (i in 0 until segs.length()) {
            val s = segs.optJSONObject(i) ?: continue
            trip.distanceSegments.add(DistanceSegment(s.optString("source"),
                s.optLong("startMs"), s.optLong("endMs"), s.optDouble("km")))
        }
        trip.ecuSegmentKm = o.optDouble("ecuSegmentKm", trip.distanceKm)
        trip.gpsSegmentKm = o.optDouble("gpsSegmentKm",
            trip.disconnects.sumOf { it.gpsKmDuring })
        trip.mergedDistanceKm = o.optDouble("mergedDistanceKm",
            trip.ecuSegmentKm + trip.gpsSegmentKm)
        return trip
    }

    /** مسار GPX يفتحه أي تطبيق خرائط. */
    fun toGpx(trip: Trip): String {
        val fmt = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.US)
        fmt.timeZone = java.util.TimeZone.getTimeZone("UTC")
        val sb = StringBuilder()
        sb.appendLine("""<?xml version="1.0" encoding="UTF-8"?>""")
        sb.appendLine("""<gpx version="1.1" creator="Ben Prado" xmlns="http://www.topografix.com/GPX/1/1">""")
        sb.appendLine("<trk><name>Ben Prado ${fmt.format(Date(trip.startMs))}</name><trkseg>")
        for (pt in trip.gpsPoints) {
            sb.appendLine("""<trkpt lat="${pt.lat}" lon="${pt.lon}"><ele>${"%.1f".format(pt.alt)}</ele><time>${fmt.format(Date(pt.ts))}</time><speed>${"%.2f".format(pt.speedKmh / 3.6)}</speed></trkpt>""")
        }
        sb.appendLine("</trkseg></trk></gpx>")
        return sb.toString()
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
        ) else if (trip.dtcChecked) add(
            "فحص الأعطال اليدوي لم يجد أكوادًا.",
            "Manual fault scan found no codes."
        ) else add(
            "الأعطال لم تُفحص في هذه الرحلة (الفحص يدوي عند الدوس فقط)، فلا نستنتج غيابها.",
            "Faults were not scanned on this trip (manual tap only), so absence is not concluded."
        )
        val rpmSamples = trip.samples.count { it.rpm > 400 }
        if (trip.samples.isNotEmpty() && rpmSamples == 0) add(
            "كل عينات الدورات صفر رغم قيم أخرى ثابتة: قراءات السرعة/الدورات لم تصل أو كانت قديمة، فلا يُحكم على الاستهلاك كم/لتر في السلنسي؛ يظهر -- حتى تتحرك العربية.",
            "All RPM samples are zero while other values are constant: speed/RPM did not arrive or were stale, so idle km/L is not judged; it shows -- until moving."
        )
        if (trip.gpsMaxSpeed >= 5 && trip.maxSpeed == 0) add(
            "GPS رأى حركة (${"%.0f".format(trip.gpsMaxSpeed)} كم/س) وسرعة الكمبيوتر صفر: المسافة الأساسية GPS شغالة، وECU للمقارنة بس؛ ده خلل قراية لا دليل عطل عداد العربية.",
            "GPS saw movement (${"%.0f".format(trip.gpsMaxSpeed)} km/h) while ECU speed was zero: primary GPS distance still counts, ECU is comparison only; a reading gap, not proof of a faulty car speedometer."
        )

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
        sb.appendLine("تقرير رحلة — برادو بن (Toyota Prado)")
        sb.appendLine("Trip report — Ben Prado OBD")
        val fmtSec = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US)
        sb.appendLine("نافذة هذه الرحلة فقط/THIS trip window only: ${fmtSec.format(Date(trip.startMs))} → " +
            if (trip.endMs > 0) fmtSec.format(Date(trip.endMs)) else "لسه مفتوحة/still open")
        sb.appendLine("البداية/Start: ${fmt.format(Date(trip.startMs))}")
        sb.appendLine("المدة/Duration: ${trip.durationSec / 3600}h ${(trip.durationSec % 3600) / 60}m ${trip.durationSec % 60}s")
        // ===== كيف تقرأ المسافات — مهم لأي محلل (إنسان أو ذكاء اصطناعي) =====
        sb.appendLine("⚠ كيف تقرأ المسافات / HOW TO READ THE DISTANCES:")
        sb.appendLine("- مسافة الكمبيوتر ECU km: محسوبة من سرعة كمبيوتر العربية، وتتوقف تمامًا لما البلوتوث يفصل، وترجع تكمل لما يربط.")
        sb.appendLine("  ECU km is integrated from ECU speed ONLY while Bluetooth is connected; it stops during disconnects.")
        sb.appendLine("- مسافة GPS km هي الأساسية الحقيقية الظاهرة في كل شي (آخر رحلة/Trip A/B/العداد/المدى/الاستهلاك)، وتستمر تعدّ حتى والبلوتوث فاصل.")
        sb.appendLine("  GPS km is THE primary distance shown everywhere and keeps counting while Bluetooth is disconnected (app + GPS running). ECU km is supporting comparison only.")
        sb.appendLine("- عشان كده ECU أقل من GPS بعد فصل بلوتوث ده متوقع وطبيعي، وما معناه أبدًا إن عداد سرعة/كيلومترات العربية خربان.")
        sb.appendLine("  ECU km < GPS km after a Bluetooth disconnect is EXPECTED and is NOT evidence of a faulty car speedometer/odometer.")
        sb.appendLine("- المقارنة بين ECU وGPS كنسبة فرق صحيحة بس في فترات ما فيها فصل بلوتوث.")
        sb.appendLine("  Only compare ECU vs GPS as a % difference over periods with NO Bluetooth disconnect.")
        if (trip.samples.isEmpty() && trip.gpsPoints.isNotEmpty())
            sb.appendLine("- الرحلة دي GPS فقط: البلوتوث ما كان مربوط أصلًا، فمسافة ECU صفر لأن ما في قراية كمبيوتر، لا لأن العربية ما مشت.")
        sb.appendLine("المسافة ECU في هذه الرحلة (أثناء ربط البلوتوث بس)/Distance ECU this trip (Bluetooth-connected time only): ${"%.2f".format(trip.distanceKm)} km")
        if (trip.gpsPoints.isNotEmpty()) {
            val comparable = trip.disconnects.isEmpty() && trip.distanceKm > 0.5
            val diff = if (comparable)
                " (فرق/diff ${"%+.1f".format((trip.gpsDistanceKm - trip.distanceKm) / trip.distanceKm * 100)}% — ما في فصل بلوتوث، المقارنة صحيحة/no disconnect, comparison valid)"
            else if (trip.disconnects.isNotEmpty())
                " (في فصل بلوتوث في الرحلة: الفرق متوقع وما يتحسب نسبة عطل/disconnect present: difference expected, do NOT treat as a fault %)"
            else ""
            sb.appendLine("المسافة GPS في هذه الرحلة (مستقلة، تستمر مع فصل البلوتوث)/Distance GPS this trip (independent, continues during Bluetooth disconnect): ${"%.3f".format(trip.gpsDistanceKm)} km (= ${"%.0f".format(trip.gpsDistanceKm * 1000)} m/متر)$diff — نقاط مسار/trackpoints: ${trip.gpsPoints.size}")
            sb.appendLine("سرعة قصوى GPS/Max GPS speed: ${"%.0f".format(trip.gpsMaxSpeed)} km/h — قصوى ECU: ${trip.maxSpeed} km/h")
        } else sb.appendLine("GPS: لا نقاط مسار في هذه الرحلة/No GPS trackpoints")
        sb.appendLine("المسافة الأساسية GPS/Primary GPS distance: ${"%.2f".format(trip.primaryKm)} km — كمبيوتر/ECU للمقارنة بس/supporting only: ${"%.2f".format(trip.distanceKm)} km")
        val mc = TripRecorder.monthlyComparison(trip.startMs)
        sb.appendLine("مقارنة شهرية/Monthly comparison ${mc.optString("month")}: GPS أساسية/primary ${"%.1f".format(mc.optDouble("primaryGpsKm"))} km مقابل ECU داعمة/supporting ${"%.1f".format(mc.optDouble("supportingEcuKm"))} km — فرق/diff ${"%+.1f".format(mc.optDouble("diffKm"))} km (${mc.optInt("trips")} رحلة/trips؛ فرق الشهر ممكن يكون زمن فصل بلوتوث بس)")
        sb.appendLine("مدى الوقود وTrip A/B والعداد الداخلي بيتحركوا بمسافة GPS الأساسية دي بس.")
        sb.appendLine("Fuel range, Trip A/B and the internal odometer move by this primary GPS distance only.")
        sb.appendLine("تنبيه GPS: برا في الهواء الطلق مضمون عمليًا، لكن في نفق/قبو/مواقف تحت الأرض ممكن يضعف أو يقطع ومسافته تنقص عن الحقيقي.")
        sb.appendLine("GPS caveat: practically reliable outdoors, but may weaken/drop in tunnels, basements or underground parking and undercount there.")
        if (trip.distanceSegments.isNotEmpty()) {
            val tf2 = SimpleDateFormat("HH:mm:ss", Locale.US)
            sb.appendLine("أجزاء المسافة بمصدرها/Distance segments by source:")
            trip.distanceSegments.forEach { s ->
                sb.appendLine("  ${s.source}: ${tf2.format(Date(s.startMs))} → ${tf2.format(Date(s.endMs))} — ${"%.2f".format(s.km)} km")
            }
        }
        // فترات فصل البلوتوث بزمنها ومسافة GPS خلالها
        if (trip.disconnects.isNotEmpty()) {
            val tf = SimpleDateFormat("HH:mm:ss", Locale.US)
            val silentN = trip.disconnects.count { it.reason == "ecu_silent" }
            val btN = trip.disconnects.size - silentN
            sb.appendLine("فترات سكوت كمبيوتر/ECU-silent periods: $silentN — فترات فصل بلوتوث/Bluetooth disconnect periods: $btN")
            trip.disconnects.forEachIndexed { i, p ->
                val endTxt = if (p.endMs > 0) tf.format(Date(p.endMs)) else "لسه فاصل/still disconnected"
                val durSec = ((if (p.endMs > 0) p.endMs else System.currentTimeMillis()) - p.startMs) / 1000
                val label = if (p.reason == "ecu_silent") "سكوت كمبيوتر (البلوتوث رابط)/ECU silent (BLE connected)"
                    else "فصل بلوتوث/Bluetooth disconnect"
                sb.appendLine("  ${i + 1}) $label: ${tf.format(Date(p.startMs))} → $endTxt (${durSec}s) — GPS خلالها/GPS during: ${"%.2f".format(p.gpsKmDuring)} km — ECU خلالها: 0 km (متوقفة، لا عطل عداد)")
            }
        } else sb.appendLine("فترات سكوت كمبيوتر/فصل بلوتوث/ECU-silent or Bluetooth disconnect periods: لا يوجد/none")
        // عدادات العربية والعداد الداخلي والفجوات
        sb.appendLine("عداد الكيلومترات من الكمبيوتر 01A6/Odometer from ECU (PID 01A6): " +
            (ExtraData.odometerKm?.let { "%.1f km".format(it) }
                ?: if (ExtraData.odoProbed) "العربية ما ردت عليه (برادو 2006 غالبًا ما بيعرضه)/ECU did not reply (2006 Prado usually does not expose it)"
                else "لسه ما اتجرب/not probed yet"))
        sb.appendLine("مسافة من مسح الأعطال 0131/Distance since codes cleared (PID 0131): " +
            (ExtraData.distSinceClearKm?.let { "%.0f km (يتصفر عند مسح الأعطال، ما هو العداد الكلي/resets on code clear, NOT total odometer)".format(it) } ?: "--"))
        sb.appendLine("مسافة ولمبة المكينة شغالة 0121/Distance with MIL on (PID 0121): " +
            (ExtraData.distMilKm?.let { "%.0f km".format(it) } ?: "--"))
        sb.appendLine("العداد الداخلي المتراكم عبر كل الرحلات منذ التثبيت/التصفير — ما هو مسافة هذه الرحلة/Internal accumulated odometer across ALL trips since install/reset — NOT this trip distance: ${"%.1f".format(ExtraData.internalOdoKm)} km")
        if (ExtraData.untrackedKmTotal > 0)
            sb.appendLine("مسافة غير متتبعة مكتشفة من فرق عداد العربية (مشي والتطبيق مقفول/فاصل)/Untracked distance detected from car counter delta (driven with app closed/disconnected): مجموع/total ${"%.1f".format(ExtraData.untrackedKmTotal)} km، آخر فجوة/last gap ${"%.1f".format(ExtraData.lastGapKm)} km")
        val avgL100 = if (trip.primaryKm > 0.5) trip.fuelLiters / trip.primaryKm * 100 else 0.0
        sb.appendLine("وقود تقديري من MAF/Fuel est. from MAF: ${"%.2f".format(trip.fuelLiters)} L — ${"%.1f".format(avgL100)} L/100km — ${if (avgL100 > 0) "%.1f".format(100 / avgL100) else "--"} km/L")
        sb.appendLine("سرعة قصوى/Max speed: ${trip.maxSpeed} km/h — متوسط/Avg: ${"%.0f".format(trip.avgSpeed)} km/h")
        sb.appendLine("RPM أقصى/Max RPM: ${trip.maxRpm} — حرارة قصوى/Max coolant: ${trip.maxCoolant}°C")
        sb.appendLine("مرات التدوير/Engine starts: ${trip.starts}")
        sb.appendLine("دعس قوي >70%/Heavy throttle: ${trip.heavyThrottleSec}s — RPM>3500: ${trip.highRpmSec}s")
        sb.appendLine("أكواد الأعطال/DTCs: ${when {
            trip.dtcs.isNotEmpty() -> trip.dtcs.joinToString()
            trip.dtcChecked -> "none (manual scan)"
            else -> "not scanned (manual tap only)"
        }}")
        sb.appendLine()
        sb.appendLine("تحليل محلي/Local analysis:")
        localFindings(trip).forEach { sb.appendLine("- $it") }
        sb.appendLine()
        sb.appendLine()
        sb.append(ConnDiag.toText())
        sb.appendLine("يا Muse حلّل البيانات دي وقول لي المشكلة وين وأعمل شنو بالترتيب.")
        sb.appendLine("المنحنيات والمسار والبيانات الخام كلها في نفس هذا الملف (CSV/GPX/JSON) — بدون نسخ ولصق.")
        return sb.toString()
    }
}
