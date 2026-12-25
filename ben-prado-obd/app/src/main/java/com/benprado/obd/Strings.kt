package com.benprado.obd

/** نصوص الواجهة بالعربي والإنجليزي. */
object S {
    @Volatile var arabic: Boolean = true

    private fun t(ar: String, en: String) = if (arabic) ar else en

    val appTitle get() = t("بن برادو  |  Prado 2006 GX", "Ben Prado  |  Prado 2006 GX")
    val subtitle get() = t("٤ سلندر خليجي — فحص OBD2", "4-cylinder Gulf spec — OBD2 scanner")
    val bluetooth get() = t("بلوتوث", "Bluetooth")
    val wifi get() = t("واي فاي", "Wi-Fi")
    val mode get() = t("الوضع", "Mode")
    val dtcs get() = t("الأعطال", "Fault codes")
    val clearDtcs get() = t("مسح الأعطال", "Clear codes")
    val disconnect get() = t("قطع الاتصال", "Disconnect")
    val language get() = if (arabic) "English" else "العربية"
    val normalMode get() = t("عادي — ظلط", "Normal — Asphalt")
    val sportMode get() = t("رياضي", "Sport")
    val chooseMode get() = t("وضع العرض", "Display mode")
    val rpm get() = "RPM"
    val speed get() = t("السرعة", "Speed")
    val kmh get() = t("كم/س", "km/h")
    val coolant get() = t("حرارة الماء", "Coolant")
    val maf get() = "MAF g/s"
    val stft get() = "STFT %"
    val ltft get() = "LTFT %"
    val battery get() = t("البطارية", "Battery")
    val analysis get() = t("تحليل الأداء", "Performance analysis")
    val trimOk get() = t("خليط الوقود متوازن", "Fuel mixture balanced")
    val trimLean get() = t("خليط فقير — افحص MAF وتسريب الهواء", "Lean mixture — check MAF / air leaks")
    val trimRich get() = t("خليط غني — افحص حساس الهواء والبخاخات", "Rich mixture — check MAF / injectors")
    val noFaults get() = t("الأعطال: لا يوجد", "Faults: none")
    val faultsFound get() = t("الأعطال", "Faults")
    val notChecked get() = t("الأعطال: لم تُفحص بعد", "Faults: not checked yet")
    val liveGraph get() = t("RPM مباشر", "Live RPM")
    val hotWarning get() = t("⚠ حرارة عالية! أوقف السيارة بأمان", "⚠ Overheating! Stop safely")
    val voltWarning get() = t("⚠ جهد بطارية/شحن غير طبيعي", "⚠ Abnormal battery/charging voltage")
    val connectTitle get() = t("اتصل بقطعة ELM327", "Connect to ELM327 adapter")
    val connectHint get() = t(
        "ركّب القطعة في فيشة OBD تحت الدركسون، شغّل السويتش، ثم اختر بلوتوث أو واي فاي.",
        "Plug the adapter into the OBD port under the steering wheel, turn ignition on, then choose Bluetooth or Wi-Fi."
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
    val wifiTitle get() = t("اتصال واي فاي ELM327", "ELM327 Wi-Fi connection")
    val wifiMsg get() = t(
        "اتصل أولًا بشبكة واي فاي القطعة (مثل WiFi_OBDII). العنوان الافتراضي لأغلب القطع:",
        "First join the adapter's Wi-Fi network (e.g. WiFi_OBDII). Default address for most adapters:"
    )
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
        StatusCode.DISCONNECTED -> t("غير متصل — اختر بلوتوث أو واي فاي", "Disconnected — choose Bluetooth or Wi-Fi")
        StatusCode.CONNECTING_BT -> t("جاري الاتصال بلوتوث بـ ${st.detail} ...", "Connecting via Bluetooth to ${st.detail} ...")
        StatusCode.CONNECTING_WIFI -> t("جاري الاتصال واي فاي ${st.detail} ...", "Connecting via Wi-Fi ${st.detail} ...")
        StatusCode.CONNECTED -> t("متصل عبر ${st.detail} — Prado 2006 GX", "Connected via ${st.detail} — Prado 2006 GX")
        StatusCode.RECONNECTING -> t("انقطع الاتصال — إعادة محاولة تلقائية (${st.detail})", "Connection lost — auto-reconnecting (${st.detail})")
        StatusCode.FAILED -> t("فشل الاتصال: ${st.detail}", "Connection failed: ${st.detail}")
    }
}

enum class StatusCode { DISCONNECTED, CONNECTING_BT, CONNECTING_WIFI, CONNECTED, RECONNECTING, FAILED }
