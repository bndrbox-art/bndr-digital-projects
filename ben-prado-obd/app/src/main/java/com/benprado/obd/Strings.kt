package com.benprado.obd

/** نصوص الواجهة بالعربي والإنجليزي. */
object S {
    @Volatile var arabic: Boolean = true

    private fun t(ar: String, en: String) = if (arabic) ar else en

    val appTitle get() = t("برادو بن", "Prado Ben")
    val subtitle get() = t("4 و6 سلندر — فحص OBD2", "4 & 6-cylinder — OBD2 scanner")
    val bluetooth get() = t("بلوتوث", "Bluetooth")
    val dtcs get() = t("الأعطال", "Fault codes")
    val clearDtcs get() = t("مسح الأعطال", "Clear codes")
    val disconnect get() = t("قطع الاتصال", "Disconnect")
    val language get() = if (arabic) "English" else "العربية"
    val normalMode get() = t("عادي", "Normal")
    val sportMode get() = t("رياضي", "Sport")
    val options get() = t("الخيارات", "Options")
    val throttle get() = t("دعسة البنزين %", "Throttle pedal %")
    val rpm get() = t("دورات المحرك", "Engine RPM")
    val speed get() = t("السرعة", "Speed")
    val kmh get() = t("كم/س", "km/h")
    val coolant get() = t("حرارة ماء المحرك", "Coolant temp")
    val maf get() = t("حساس الهواء (MAF)", "Air sensor (MAF)")
    val stft get() = t("تصحيح الوقود الفوري %", "Instant fuel trim %")
    val ltft get() = t("تصحيح الوقود الطويل %", "Long-term fuel trim %")
    val battery get() = t("جهد البطارية", "Battery voltage")
    val analysis get() = t("تحليل الأداء", "Performance analysis")
    val trimOk get() = t("خليط الوقود متوازن", "Fuel mixture balanced")
    val trimLean get() = t("خليط فقير — افحص حساس الهواء وتسريب الهواء", "Lean mixture — check air sensor / leaks")
    val trimRich get() = t("خليط غني — افحص حساس الهواء والبخاخات", "Rich mixture — check air sensor / injectors")
    val noFaults get() = t("الأعطال: لا يوجد", "Faults: none")
    val faultsFound get() = t("الأعطال", "Faults")
    val notChecked get() = t("الأعطال: لم تُفحص بعد", "Faults: not checked yet")
    val hotWarning get() = t("⚠ حرارة عالية! أوقف السيارة بأمان", "⚠ Overheating! Stop safely")
    val voltWarning get() = t("⚠ جهد بطارية/شحن غير طبيعي", "⚠ Abnormal battery/charging voltage")
    val connectTitle get() = t("اتصل بقطعة ELM327", "Connect to ELM327 adapter")
    val connectHint get() = t(
        "ركّب القطعة في فيشة OBD تحت الدركسون، شغّل السويتش، ثم اختر بلوتوث.",
        "Plug the adapter into the OBD port under the steering wheel, turn ignition on, then choose Bluetooth."
    )
    val ok get() = t("تمام", "OK")
    val cancel get() = t("إلغاء", "Cancel")
    val connect get() = t("اتصال", "Connect")
    val chooseBt get() = t("اختر قطعة OBD (بلوتوث)", "Choose OBD adapter (Bluetooth)")
    val noBondedTitle get() = t("لا توجد أجهزة مقترنة", "No paired devices")
    val noBondedMsg get() = t(
        "اقترن بقطعة ELM327 أولًا من إعدادات البلوتوث (غالبًا OBDII أو ELM327، كلمة السر 1234 أو 0000)، ثم ارجع هنا.",
        "Pair the ELM327 adapter first in Bluetooth settings (usually OBDII or ELM327, PIN 1234 or 0000), then come back."
    )
    val btOff get() = t("شغّل البلوتوث أولًا من إعدادات الجهاز", "Turn Bluetooth on first in device settings")
    val noBt get() = t("هذا الجهاز لا يدعم البلوتوث", "This device has no Bluetooth")
    val clearTitle get() = t("مسح أكواد الأعطال؟", "Clear fault codes?")
    val clearMsg get() = t(
        "سيُرسل أمر Mode 04 لمسح الأكواد وإطفاء لمبة المكينة. المسح لا يصلح العطل نفسه. متأكد؟",
        "This sends Mode 04 to clear codes and turn off the check-engine light. Clearing does not fix the fault itself. Sure?"
    )
    val clearYes get() = t("نعم، امسح", "Yes, clear")
    val notConnectedMsg get() = t("غير متصل بقطعة OBD بعد.", "Not connected to an OBD adapter yet.")
    val noStoredCodes get() = t("لا توجد أكواد أعطال مخزنة ✓", "No stored fault codes ✓")
    val dtcTitle get() = t("أكواد الأعطال DTC", "Fault codes (DTC)")

    fun statusText(st: PradoState): String = when (st.statusCode) {
        StatusCode.DISCONNECTED -> t("غير متصل — اختر بلوتوث", "Disconnected — choose Bluetooth")
        StatusCode.CONNECTING_BT -> t("جاري الاتصال بالبلوتوث: ${st.detail}", "Connecting Bluetooth: ${st.detail}")
        StatusCode.CONNECTING_WIFI -> t("جاري الاتصال بـ ${st.detail} ...", "Connecting to ${st.detail} ...")
        StatusCode.CONNECTED -> t("متصل — ${st.detail}", "Connected — ${st.detail}")
        StatusCode.WAITING_IGNITION -> t("منتظر تدوير المحرك…", "Waiting for engine start…")
        StatusCode.RECONNECTING -> t("انقطع الاتصال — إعادة محاولة تلقائية (${st.detail})", "Connection lost — auto-reconnecting (${st.detail})")
        StatusCode.FAILED -> t("فشل الاتصال: ${st.detail}", "Connection failed: ${st.detail}")
    }
}

enum class StatusCode { DISCONNECTED, CONNECTING_BT, CONNECTING_WIFI, CONNECTED, WAITING_IGNITION, RECONNECTING, FAILED }
