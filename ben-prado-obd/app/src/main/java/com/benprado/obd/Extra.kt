package com.benprado.obd

/** تعريف PID قياسي إضافي لشاشة «كل البيانات». */
data class PidDef(
    val code: String,          // مثل 010F
    val labelAr: String,
    val labelEn: String,
    val unit: String,
    val decode: (List<Int>) -> Double
) {
    val label get() = if (S.arabic) labelAr else labelEn
    val unitLabel get() = if (S.arabic && unit == "g/s") "غ/ث" else unit
    val pidByte get() = code.substring(2).toInt(16)
}

/** كل PIDs القياسية المفيدة الممكنة من OBD2 Mode 01. */
object ExtraPids {
    val all: List<PidDef> = listOf(
        PidDef("0103", "حالة نظام الوقود", "Fuel system status", "") { it[0].toDouble() },
        PidDef("0104", "حمل المحرك", "Engine load", "%") { it[0] * 100.0 / 255 },
        PidDef("0105", "حرارة ماء المحرك", "Coolant temp", "°C") { it[0] - 40.0 },
        PidDef("0106", "تصحيح الوقود الفوري (جهة 1)", "Instant fuel trim (Bank 1)", "%") { (it[0] - 128) * 100.0 / 128 },
        PidDef("0107", "تصحيح الوقود الطويل (جهة 1)", "Long-term fuel trim (Bank 1)", "%") { (it[0] - 128) * 100.0 / 128 },
        PidDef("0108", "تصحيح الوقود الفوري (جهة 2)", "Instant fuel trim (Bank 2)", "%") { (it[0] - 128) * 100.0 / 128 },
        PidDef("0109", "تصحيح الوقود الطويل (جهة 2)", "Long-term fuel trim (Bank 2)", "%") { (it[0] - 128) * 100.0 / 128 },
        PidDef("010A", "ضغط البنزين", "Fuel pressure", "kPa") { it[0] * 3.0 },
        PidDef("010B", "ضغط هواء المانيفولد", "Intake manifold pressure", "kPa") { it[0].toDouble() },
        PidDef("010C", "دورات المحرك", "Engine RPM", "rpm") { (it[0] * 256 + it[1]) / 4.0 },
        PidDef("010D", "السرعة", "Vehicle speed", "km/h") { it[0].toDouble() },
        PidDef("010E", "توقيت الإشعال", "Ignition timing", "°") { it[0] / 2.0 - 64 },
        PidDef("010F", "حرارة هواء الدخول", "Intake air temp", "°C") { it[0] - 40.0 },
        PidDef("0110", "حساس الهواء — كمية الهواء الداخل", "Air sensor — intake air flow", "g/s") { (it[0] * 256 + it[1]) / 100.0 },
        PidDef("0111", "دعسة البنزين", "Throttle pedal", "%") { it[0] * 100.0 / 255 },
        PidDef("0114", "حساس الأكسجين (جهة 1، قبل الكتلايزر)", "Oxygen sensor (Bank 1, before catalyst)", "V") { it[0] / 200.0 },
        PidDef("0115", "حساس الأكسجين (جهة 1، بعد الكتلايزر)", "Oxygen sensor (Bank 1, after catalyst)", "V") { it[0] / 200.0 },
        PidDef("0116", "حساس الأكسجين (جهة 2، قبل الكتلايزر)", "Oxygen sensor (Bank 2, before catalyst)", "V") { it[0] / 200.0 },
        PidDef("0117", "حساس الأكسجين (جهة 2، بعد الكتلايزر)", "Oxygen sensor (Bank 2, after catalyst)", "V") { it[0] / 200.0 },
        PidDef("011C", "معيار OBD", "OBD standard", "") { it[0].toDouble() },
        PidDef("011F", "زمن تشغيل المحرك", "Engine run time", "s") { (it[0] * 256 + it[1]).toDouble() },
        PidDef("0121", "مسافة ولمبة المكينة شغالة", "Distance with MIL on", "km") { (it[0] * 256 + it[1]).toDouble() },
        PidDef("012F", "مستوى البنزين", "Fuel level", "%") { it[0] * 100.0 / 255 },
        PidDef("0130", "عدد مرات التسخين من مسح الأعطال", "Warm-ups since clear", "") { it[0].toDouble() },
        PidDef("0131", "مسافة من مسح الأعطال", "Distance since clear", "km") { (it[0] * 256 + it[1]).toDouble() },
        PidDef("0133", "الضغط الجوي", "Barometric pressure", "kPa") { it[0].toDouble() },
        PidDef("0142", "جهد وحدة التحكم", "Control module voltage", "V") { (it[0] * 256 + it[1]) / 1000.0 },
        PidDef("0143", "حمل مطلق", "Absolute load", "%") { (it[0] * 256 + it[1]) * 100.0 / 255 },
        PidDef("0144", "نسبة الهواء/الوقود المطلوبة", "Commanded equivalence ratio", "") { (it[0] * 256 + it[1]) / 32768.0 },
        PidDef("0145", "دعسة بنزين نسبية", "Relative throttle pedal", "%") { it[0] * 100.0 / 255 },
        PidDef("0146", "حرارة الجو الخارجي", "Ambient air temp", "°C") { it[0] - 40.0 },
        PidDef("0147", "دعسة بنزين مطلقة B", "Absolute throttle pedal B", "%") { it[0] * 100.0 / 255 },
        PidDef("0149", "دواسة بنزين D", "Accelerator pedal D", "%") { it[0] * 100.0 / 255 },
        PidDef("014A", "دواسة بنزين E", "Accelerator pedal E", "%") { it[0] * 100.0 / 255 },
        PidDef("015C", "حرارة زيت المحرك", "Engine oil temp", "°C") { it[0] - 40.0 },
        PidDef("0162", "عزم المحرك الفعلي", "Actual engine torque", "%") { it[0] - 125.0 },
        PidDef("0163", "عزم مرجعي", "Reference torque", "Nm") { (it[0] * 256 + it[1]).toDouble() },
        // عداد قياسي SAE J1979 (سيارات أحدث غالبًا؛ برادو 2006 قد لا يرد — قراية فقط)
        PidDef("01A6", "عداد الكيلومترات (من الكمبيوتر)", "Odometer (from ECU)", "km") {
            if (it.size >= 4) (it[0] * 16777216.0 + it[1] * 65536.0 + it[2] * 256.0 + it[3]) / 10.0
            else Double.NaN
        }
    )

    fun byCode(code: String): PidDef? = all.firstOrNull { it.code == code }
}

/** قيم إضافية حية + المدعوم فعليًا في هذه العربية. */
object ExtraData {
    @Volatile var values: Map<String, Double> = emptyMap()
    @Volatile var supported: Set<Int>? = null   // null = لم يُكتشف بعد
    @Volatile var atfTempC: Double? = null       // تجريبي غير مؤكد
    @Volatile var atfRaw: String = ""
    @Volatile var responded: Set<String> = emptySet()  // ردّ فعليًا عند الفحص
    @Volatile var reasons: Map<String, String> = emptyMap() // سبب عدم الرد بدقة
    @Volatile var protocol: String = ""          // البروتوكول الذي ردّت عليه العربية
    @Volatile var probed: Boolean = false
    // عدادات المسافة (v25): قراية فقط، null = العربية ما ردت عليها
    @Volatile var odometerKm: Double? = null        // 01A6 قياسي إن وُجد
    @Volatile var distSinceClearKm: Double? = null  // 0131: يتصفر عند مسح الأعطال
    @Volatile var distMilKm: Double? = null         // 0121: مسافة ولمبة المكينة شغالة
    @Volatile var odoProbed: Boolean = false        // جرّبنا القراية فعلًا
    @Volatile var internalOdoKm: Double = 0.0       // عداد داخلي متراكم (سرعة/GPS) محفوظ دائمًا
    @Volatile var untrackedKmTotal: Double = 0.0    // مسافة مكتشفة من فرق عداد العربية والتطبيق مقفول/فاصل
    @Volatile var lastGapKm: Double = 0.0
    @Volatile var lastGapAtMs: Long = 0L

    fun isSupported(def: PidDef): Boolean? = supported?.contains(def.pidByte)

    fun displayValue(def: PidDef): String {
        val v = values[def.code]
        if (v != null && def.code == "0103") return when (v.toInt()) {
            1 -> if (S.arabic) "حلقة مفتوحة (تسخين)" else "Open loop (warm-up)"
            2 -> if (S.arabic) "حلقة مغلقة Closed loop ✓" else "Closed loop ✓"
            4 -> if (S.arabic) "حلقة مفتوحة (حمل/قطع وقود)" else "Open loop (load/fuel cut)"
            8 -> if (S.arabic) "حلقة مفتوحة (عطل نظام)" else "Open loop (system fault)"
            16 -> if (S.arabic) "حلقة مغلقة (عطل حساس أكسجين)" else "Closed loop (O2 fault)"
            else -> v.toInt().toString()
        }
        if (v != null && def.code == "011C") return when (v.toInt()) {
            1 -> "OBD-II (CARB)"; 2 -> "OBD (EPA)"; 3 -> "OBD + OBD-II"
            4 -> "OBD-I"; 5 -> "Not OBD compliant"; 6 -> "EOBD"
            7 -> "EOBD + OBD-II"; 8 -> "EOBD + OBD"; 9 -> "EOBD + OBD + OBD-II"
            10 -> "JOBD"; else -> v.toInt().toString()
        }
        if (v != null) {
            val num = if (v == v.toLong().toDouble() && kotlin.math.abs(v) >= 10) v.toLong().toString()
                      else "%.1f".format(v)
            return if (def.unit.isEmpty()) num else "$num ${def.unitLabel}"
        }
        if (!probed) return if (S.arabic) "جارٍ فحص الحساسات…" else "Probing sensors…"
        val declared = supported?.contains(def.pidByte) == true
        return when (reasons[def.code]) {
            "NO_DATA" -> if (S.arabic)
                if (declared) "معلن مدعومًا لكن العربية ردت NO DATA الآن (جرّب والمحرك شغال)"
                else "جربناه فعليًا: العربية ردت NO DATA"
            else if (declared) "Declared supported but ECU replied NO DATA now (try engine running)"
                else "Tried it: ECU replied NO DATA"
            "UNABLE" -> if (S.arabic) "القطعة لم تستطع الاتصال بالوحدة (UNABLE)" else "Adapter could not reach the ECU (UNABLE)"
            "NO_RESPONSE" -> if (S.arabic) "لا رد من العربية على هذا الحساس" else "No reply from the car for this sensor"
            "ERROR" -> if (S.arabic) "خطأ من القطعة عند قراءته (ERROR)" else "Adapter error reading it (ERROR)"
            else -> if (S.arabic) "جربناه فعليًا ولم يرد ببيانات صالحة" else "Tried it; no valid data returned"
        }
    }
}

/**
 * حساب استهلاك الوقود من MAF — تقديري علميًا لا عشوائي:
 * وقود (غ/ث) = MAF (غ/ث) ÷ نسبة الهواء/الوقود (بنزين 14.7، ديزل 14.5)
 * لتر/ساعة = وقود غ/ث × 3600 ÷ كثافة الوقود (بنزين 737 غ/لتر، ديزل 835)
 * × معامل معايرة يضبطه بندر. تقديري لأن AFR الفعلية تتغير مع الحمل.
 */
object FuelCalc {
    @Volatile var engineLiters = 2.7
    @Volatile var diesel = false
    @Volatile var calibration = 1.0
    @Volatile var speedMph = false
    @Volatile var consumptionKmPerLiter = true
    @Volatile var tempFahrenheit = false

    fun litersPerHour(mafGs: Double): Double {
        if (mafGs <= 0) return 0.0
        val afr = if (diesel) 14.5 else 14.7
        val density = if (diesel) 835.0 else 737.0
        return mafGs * 3600.0 / (afr * density) * calibration
    }
    fun litersPer100km(mafGs: Double, speedKmh: Int): Double? =
        if (speedKmh >= 5) litersPerHour(mafGs) / speedKmh * 100.0 else null
    fun kmPerLiter(mafGs: Double, speedKmh: Int): Double? =
        litersPer100km(mafGs, speedKmh)?.takeIf { it > 0 }?.let { 100.0 / it }
    fun speedDisplay(kmh: Int): Int = if (speedMph) Math.round(kmh * 0.621371).toInt() else kmh
    fun speedUnit(): String = if (speedMph) "mph" else if (S.arabic) "كم/س" else "km/h"
    fun tempDisplay(c: Int): String =
        if (tempFahrenheit) "${Math.round(c * 9.0 / 5 + 32)}°F" else "$c°C"
}
