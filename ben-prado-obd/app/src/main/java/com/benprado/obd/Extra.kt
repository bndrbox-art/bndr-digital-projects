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
    val pidByte get() = code.substring(2).toInt(16)
}

/** كل PIDs القياسية المفيدة الممكنة من OBD2 Mode 01. */
object ExtraPids {
    val all: List<PidDef> = listOf(
        PidDef("0104", "حمل المحرك", "Engine load", "%") { it[0] * 100.0 / 255 },
        PidDef("0105", "حرارة ماء المحرك", "Coolant temp", "°C") { it[0] - 40.0 },
        PidDef("0106", "تصحيح وقود قصير B1", "STFT Bank1", "%") { (it[0] - 128) * 100.0 / 128 },
        PidDef("0107", "تصحيح وقود طويل B1", "LTFT Bank1", "%") { (it[0] - 128) * 100.0 / 128 },
        PidDef("0108", "تصحيح وقود قصير B2", "STFT Bank2", "%") { (it[0] - 128) * 100.0 / 128 },
        PidDef("0109", "تصحيح وقود طويل B2", "LTFT Bank2", "%") { (it[0] - 128) * 100.0 / 128 },
        PidDef("010A", "ضغط البنزين", "Fuel pressure", "kPa") { it[0] * 3.0 },
        PidDef("010B", "ضغط المانيفولد MAP", "Intake MAP", "kPa") { it[0].toDouble() },
        PidDef("010C", "دورات المحرك", "Engine RPM", "rpm") { (it[0] * 256 + it[1]) / 4.0 },
        PidDef("010D", "السرعة", "Vehicle speed", "km/h") { it[0].toDouble() },
        PidDef("010E", "توقيت الإشعال", "Ignition timing", "°") { it[0] / 2.0 - 64 },
        PidDef("010F", "حرارة هواء الدخول", "Intake air temp", "°C") { it[0] - 40.0 },
        PidDef("0110", "تدفق الهواء MAF", "MAF air flow", "g/s") { (it[0] * 256 + it[1]) / 100.0 },
        PidDef("0111", "دعس البنزين Throttle", "Throttle position", "%") { it[0] * 100.0 / 255 },
        PidDef("0114", "حساس أكسجين B1S1", "O2 B1S1", "V") { it[0] / 200.0 },
        PidDef("0115", "حساس أكسجين B1S2", "O2 B1S2", "V") { it[0] / 200.0 },
        PidDef("0116", "حساس أكسجين B2S1", "O2 B2S1", "V") { it[0] / 200.0 },
        PidDef("0117", "حساس أكسجين B2S2", "O2 B2S2", "V") { it[0] / 200.0 },
        PidDef("011F", "زمن تشغيل المحرك", "Engine run time", "s") { (it[0] * 256 + it[1]).toDouble() },
        PidDef("0121", "مسافة ولمبة المكينة شغالة", "Distance with MIL on", "km") { (it[0] * 256 + it[1]).toDouble() },
        PidDef("012F", "مستوى البنزين", "Fuel level", "%") { it[0] * 100.0 / 255 },
        PidDef("0130", "عدد مرات التسخين من مسح الأعطال", "Warm-ups since clear", "") { it[0].toDouble() },
        PidDef("0131", "مسافة من مسح الأعطال", "Distance since clear", "km") { (it[0] * 256 + it[1]).toDouble() },
        PidDef("0133", "الضغط الجوي", "Barometric pressure", "kPa") { it[0].toDouble() },
        PidDef("0142", "جهد وحدة التحكم", "Control module voltage", "V") { (it[0] * 256 + it[1]) / 1000.0 },
        PidDef("0143", "حمل مطلق", "Absolute load", "%") { (it[0] * 256 + it[1]) * 100.0 / 255 },
        PidDef("0144", "نسبة الهواء/الوقود المطلوبة", "Commanded equivalence ratio", "") { (it[0] * 256 + it[1]) / 32768.0 },
        PidDef("0145", "دعس نسبي", "Relative throttle", "%") { it[0] * 100.0 / 255 },
        PidDef("0146", "حرارة الجو الخارجي", "Ambient air temp", "°C") { it[0] - 40.0 },
        PidDef("0147", "دعس مطلق B", "Absolute throttle B", "%") { it[0] * 100.0 / 255 },
        PidDef("0149", "دواسة بنزين D", "Accelerator pedal D", "%") { it[0] * 100.0 / 255 },
        PidDef("014A", "دواسة بنزين E", "Accelerator pedal E", "%") { it[0] * 100.0 / 255 },
        PidDef("015C", "حرارة زيت المحرك", "Engine oil temp", "°C") { it[0] - 40.0 },
        PidDef("015E", "استهلاك البنزين", "Fuel rate", "L/h") { (it[0] * 256 + it[1]) / 20.0 },
        PidDef("0162", "عزم المحرك الفعلي", "Actual engine torque", "%") { it[0] - 125.0 },
        PidDef("0163", "عزم مرجعي", "Reference torque", "Nm") { (it[0] * 256 + it[1]).toDouble() }
    )

    fun byCode(code: String): PidDef? = all.firstOrNull { it.code == code }
}

/** قيم إضافية حية + المدعوم فعليًا في هذه العربية. */
object ExtraData {
    @Volatile var values: Map<String, Double> = emptyMap()
    @Volatile var supported: Set<Int>? = null   // null = لم يُكتشف بعد
    @Volatile var atfTempC: Double? = null       // تجريبي غير مؤكد
    @Volatile var atfRaw: String = ""

    fun isSupported(def: PidDef): Boolean? = supported?.contains(def.pidByte)

    fun displayValue(def: PidDef): String {
        val sup = isSupported(def)
        if (sup == false) return if (S.arabic) "غير مدعوم في عربيتك" else "Not supported on your car"
        val v = values[def.code] ?: return if (S.arabic) "بانتظار القراءة…" else "Waiting…"
        val num = if (v == v.toLong().toDouble() && kotlin.math.abs(v) >= 10) v.toLong().toString()
                  else "%.1f".format(v)
        return if (def.unit.isEmpty()) num else "$num ${def.unit}"
    }
}
