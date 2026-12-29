package com.benprado.obd

import android.app.UiModeManager
import android.bluetooth.BluetoothAdapter
import android.content.Context
import android.content.res.Configuration
import android.os.Build
import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * تشخيص اتصال كامل يُحفظ ويظهر في التقرير (نص + JSON)، عشان نعرف فعليًا
 * الشغل ربط بشنو: نقل BLE/كلاسيك، جهاز، UUID، MTU، كل محاولة وسبب فشلها،
 * أوامر AT وردودها، تجارب ATSP بالترتيب، والبروتوكول الفعلي ATDP/ATDPN،
 * والمضيف (شاشة العربية براها ولا تلفون/كبري).
 */
object ConnDiag {
    private var prefs: android.content.SharedPreferences? = null
    private val lock = Object()

    @Volatile var transportType: String = "none yet"
    @Volatile var deviceName: String = ""
    @Volatile var deviceAddress: String = ""
    @Volatile var deviceType: String = ""
    @Volatile var bondState: String = ""
    @Volatile var hostClassification: String = ""
    @Volatile var hostBasis: String = ""
    @Volatile var hostModel: String = ""
    @Volatile var bluetoothAdapterName: String = ""
    @Volatile var mtuRequested: Int = 0
    @Volatile var mtuActual: Int = 23
    @Volatile var writeServiceUuid: String = ""
    @Volatile var writeCharUuid: String = ""
    @Volatile var notifyServiceUuid: String = ""
    @Volatile var notifyCharUuid: String = ""
    @Volatile var servicesSummary: String = ""
    @Volatile var elmReply: String = ""
    @Volatile var protocolAtDp: String = ""
    @Volatile var protocolAtDpn: String = ""
    @Volatile var negotiatedViaAtsp: String = ""
    @Volatile var savedProtocol: String = ""  // آخر ATSP نجح، محفوظ ويُستعمل أولًا
    @Volatile var sessionStartedMs: Long = 0
    @Volatile var lastDisconnectStatus: Int = -1
    @Volatile var lastDisconnectStage: String = ""
    @Volatile var lastDisconnectReason: String = ""

    private val attempts = mutableListOf<JSONObject>()
    private val atLog = mutableListOf<JSONObject>()
    private val protocolTrials = mutableListOf<JSONObject>()
    private val events = mutableListOf<JSONObject>()
    private var currentAttempt: JSONObject? = null
    private var attemptSeq = 0

    fun init(context: Context) {
        if (prefs != null) return
        prefs = context.applicationContext.getSharedPreferences("benprado_conn_diag", Context.MODE_PRIVATE)
        savedProtocol = prefs?.getString("saved_protocol_atsp", "") ?: ""
        // استرجاع آخر تشخيص محفوظ لو التطبيق اتقفل قبل إرسال التقرير
        val saved = prefs?.getString("last_diag_json", null) ?: return
        runCatching {
            val o = JSONObject(saved)
            transportType = o.optString("transportType", transportType)
            deviceName = o.optString("deviceName"); deviceAddress = o.optString("deviceAddress")
            deviceType = o.optString("deviceType"); bondState = o.optString("bondState")
            hostClassification = o.optString("hostClassification"); hostBasis = o.optString("hostBasis")
            hostModel = o.optString("hostModel"); bluetoothAdapterName = o.optString("bluetoothAdapterName")
            mtuRequested = o.optInt("mtuRequested"); mtuActual = o.optInt("mtuActual", 23)
            writeServiceUuid = o.optString("writeServiceUuid"); writeCharUuid = o.optString("writeCharUuid")
            notifyServiceUuid = o.optString("notifyServiceUuid"); notifyCharUuid = o.optString("notifyCharUuid")
            servicesSummary = o.optString("servicesSummary"); elmReply = o.optString("elmReply")
            protocolAtDp = o.optString("protocolAtDp_ATDP"); protocolAtDpn = o.optString("protocolAtDpn_ATDPN")
            negotiatedViaAtsp = o.optString("negotiatedViaAtsp"); sessionStartedMs = o.optLong("sessionStartedMs")
            fun load(key: String, into: MutableList<JSONObject>) {
                val a = o.optJSONArray(key) ?: return
                for (i in 0 until a.length()) a.optJSONObject(i)?.let { into.add(it) }
            }
            synchronized(lock) {
                load("attempts", attempts); load("atLog", atLog)
                load("protocolTrials_ATSP_in_order", protocolTrials); load("events", events)
                attemptSeq = attempts.size
            }
        }
    }

    private var lastSaveAt = 0L
    private val saveExecutor = java.util.concurrent.Executors.newSingleThreadExecutor { r ->
        Thread(r, "benprado-diag-save").apply { isDaemon = true }
    }
    private fun save() {
        // v37: تسلسل JSON التشخيص في خيط خلفي، مرة كل 15 ثانية كفاية —
        // ما يحجب خيط الاتصال ولا الواجهة وقت فصل البلوتوث/قفل السويتش.
        val now = System.currentTimeMillis()
        if (now - lastSaveAt < 15_000) return
        lastSaveAt = now
        saveExecutor.execute {
            runCatching { prefs?.edit()?.putString("last_diag_json", toJson().toString())?.apply() }
        }
    }

    private fun clean(s: String): String =
        s.replace(Regex("[\\r\\n]+"), " | ").replace(Regex("\\s+"), " ").trim().take(400)

    fun beginSession(context: Context, transport: String) {
        init(context)
        synchronized(lock) {
            attempts.clear(); atLog.clear(); protocolTrials.clear(); events.clear()
            currentAttempt = null; attemptSeq = 0
        }
        transportType = transport
        sessionStartedMs = System.currentTimeMillis()
        protocolAtDp = ""; protocolAtDpn = ""; negotiatedViaAtsp = ""; elmReply = ""
        servicesSummary = ""; writeServiceUuid = ""; writeCharUuid = ""
        notifyServiceUuid = ""; notifyCharUuid = ""; mtuRequested = 0; mtuActual = 23
        hostModel = "${Build.MANUFACTURER} ${Build.MODEL} (device=${Build.DEVICE}, product=${Build.PRODUCT}, Android ${Build.VERSION.RELEASE}/SDK ${Build.VERSION.SDK_INT})"
        bluetoothAdapterName = runCatching {
            @Suppress("MissingPermission") BluetoothAdapter.getDefaultAdapter()?.name ?: ""
        }.getOrDefault("")
        val uiMode = runCatching {
            (context.getSystemService(Context.UI_MODE_SERVICE) as? UiModeManager)?.currentModeType
        }.getOrNull()
        val hay = "$hostModel $bluetoothAdapterName".lowercase()
        when {
            uiMode == Configuration.UI_MODE_TYPE_CAR -> {
                hostClassification = "CAR_HEAD_UNIT (شاشة العربية براها)"
                hostBasis = "UiModeManager currentModeType=CAR; app is running on the head unit itself, not via phone bridge"
            }
            listOf("prado", "head unit", "headunit", "carplay", "android auto", "t3", "uis7862", "sc7731")
                .any { hay.contains(it) } -> {
                hostClassification = "LIKELY_CAR_HEAD_UNIT (غالبًا شاشة العربية براها)"
                hostBasis = "host model/Bluetooth name looks like a car head unit: $hostModel / BT name=$bluetoothAdapterName"
            }
            else -> {
                hostClassification = "PHONE_OR_OTHER_HOST (تلفون/مضيف آخر — كبري تلفون لو الشاشة عارضة منه)"
                hostBasis = "app process is running on this host ($hostModel); if the car screen only mirrors/projects it, Bluetooth actually goes through this phone"
            }
        }
        event("session_begin", "transport=$transport host=$hostClassification model=$hostModel btAdapter=$bluetoothAdapterName")
        save()
    }

    fun setDevice(name: String, address: String, type: String, bond: String) {
        deviceName = name; deviceAddress = address; deviceType = type; bondState = bond
        save()
    }

    fun attemptStart(transport: String, detail: String) {
        synchronized(lock) {
            attemptSeq++
            currentAttempt = JSONObject()
                .put("attempt", attemptSeq)
                .put("startedAtMs", System.currentTimeMillis())
                .put("startedAt", fmt(System.currentTimeMillis()))
                .put("transport", transport)
                .put("detail", clean(detail))
                .put("result", "in_progress")
            attempts.add(currentAttempt!!)
            while (attempts.size > 100) attempts.removeAt(0)
        }
        event("attempt_start", "#$attemptSeq $transport $detail")
        save()
    }

    fun disconnect(status: Int, stage: String, reason: String) {
        lastDisconnectStatus = status; lastDisconnectStage = stage; lastDisconnectReason = clean(reason)
        synchronized(lock) {
            currentAttempt?.put("disconnectStatus", status)
                ?.put("disconnectStage", stage)
                ?.put("disconnectReason", clean(reason))
                ?.put("disconnectAt", fmt(System.currentTimeMillis()))
        }
        event("gatt_disconnected", "status=$status stage=$stage reason=$reason")
        save()
    }

    fun attemptStage(stage: String, detail: String = "") {
        // v39: حدث المرحلة مرة واحدة عند الدخول فيها بس. حلقة انتظار
        // قفل المحرك كانت بتسجل WAITING_IGNITION كل ~1.6 ثانية للأبد
        // وتزحم الأحداث وتطرد أحداث الرحلة الحقيقية.
        var duplicate = false
        synchronized(lock) {
            duplicate = currentAttempt?.optString("lastStage") == stage
            currentAttempt?.put("lastStage", stage)
            if (detail.isNotBlank()) currentAttempt?.put("lastStageDetail", clean(detail))
        }
        if (duplicate) return
        event("attempt_stage", "#$attemptSeq $stage $detail")
        save()
    }

    fun attemptEcuConnected(protocol: String) {
        synchronized(lock) {
            currentAttempt?.put("result", "SUCCESS_ECU_CONNECTED")
                ?.put("ecuConnectedAtMs", System.currentTimeMillis())
                ?.put("ecuConnectedAt", fmt(System.currentTimeMillis()))
                ?.put("protocol", protocol)
        }
        event("ecu_connected", "#$attemptSeq protocol=$protocol")
        save()
    }

    fun attemptEnd(success: Boolean, reason: String, backoffMs: Long = 0) {
        synchronized(lock) {
            val a = currentAttempt ?: return
            val start = a.optLong("startedAtMs")
            // نجاح ECU ثم فصل لاحقًا ما يتحول لفشل دخول
            if (a.optString("result") != "SUCCESS_ECU_CONNECTED" || !success)
                a.put("result", if (success) "SUCCESS" else "FAILED")
            a.put("endedAtMs", System.currentTimeMillis())
                .put("endedAt", fmt(System.currentTimeMillis()))
                .put("durationMs", if (start > 0) System.currentTimeMillis() - start else 0)
                .put("endReason", clean(reason))
            if (backoffMs > 0) a.put("nextRetryBackoffMs", backoffMs)
            currentAttempt = null
        }
        event("attempt_end", "#$attemptSeq success=$success reason=$reason backoffMs=$backoffMs")
        save()
    }

    fun event(kind: String, detail: String) {
        synchronized(lock) {
            events.add(JSONObject()
                .put("atMs", System.currentTimeMillis())
                .put("at", fmt(System.currentTimeMillis()))
                .put("kind", kind).put("detail", clean(detail)))
            while (events.size > 300) events.removeAt(0)
        }
    }

    fun at(cmd: String, response: String, durationMs: Long, error: String = "") {
        synchronized(lock) {
            atLog.add(JSONObject()
                .put("atMs", System.currentTimeMillis())
                .put("at", fmt(System.currentTimeMillis()))
                .put("attempt", attemptSeq)
                .put("cmd", cmd)
                .put("response", clean(response))
                .put("durationMs", durationMs)
                .put("error", clean(error)))
            while (atLog.size > 300) atLog.removeAt(0)
        }
        if (cmd == "ATZ" && response.isNotBlank()) elmReply = clean(response)
        save()
    }

    fun protocolTrial(atsp: String, atspResponse: String, probe0100Response: String,
                      success: Boolean, durationMs: Long) {
        synchronized(lock) {
            protocolTrials.add(JSONObject()
                .put("order", protocolTrials.size + 1)
                .put("attempt", attemptSeq)
                .put("atMs", System.currentTimeMillis())
                .put("at", fmt(System.currentTimeMillis()))
                .put("tried", "ATSP$atsp")
                .put("atspResponse", clean(atspResponse))
                .put("probe", "0100")
                .put("probe0100Response", clean(probe0100Response))
                .put("ecuReplied", success)
                .put("durationMs", durationMs))
            while (protocolTrials.size > 100) protocolTrials.removeAt(0)
        }
        if (success) negotiatedViaAtsp = "ATSP$atsp"
        save()
    }

    fun saveSuccessfulProtocol(atsp: String) {
        savedProtocol = atsp
        runCatching { prefs?.edit()?.putString("saved_protocol_atsp", atsp)?.apply() }
        event("protocol_saved", "ATSP$atsp saved; next connections try it first directly")
        save()
    }

    fun setProtocol(atdp: String, atdpn: String) {
        protocolAtDp = clean(atdp); protocolAtDpn = clean(atdpn); save()
    }

    fun setMtu(requested: Int, actual: Int) {
        if (requested > 0) mtuRequested = requested
        if (actual > 0) mtuActual = actual
        event("mtu", "requested=$mtuRequested actual=$mtuActual")
        save()
    }

    fun setBleSelection(services: String, wSvc: String, wChar: String, nSvc: String, nChar: String) {
        servicesSummary = services.take(2000)
        writeServiceUuid = wSvc; writeCharUuid = wChar
        notifyServiceUuid = nSvc; notifyCharUuid = nChar
        event("ble_selection", "write=$wSvc/$wChar notify=$nSvc/$nChar services=$services")
        save()
    }

    private fun fmt(ms: Long): String =
        SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.US).format(Date(ms))

    fun toJson(): JSONObject {
        val (att, atl, trials, ev) = synchronized(lock) {
            listOf(JSONArray(attempts.map { JSONObject(it.toString()) }),
                JSONArray(atLog.map { JSONObject(it.toString()) }),
                JSONArray(protocolTrials.map { JSONObject(it.toString()) }),
                JSONArray(events.map { JSONObject(it.toString()) }))
        }
        return JSONObject()
            .put("purpose", "Full connection diagnostics: what exactly connected, how, and what was tried in order. Compare phone-bridge runs vs head-unit-only runs by hostClassification + transportType + protocol fields.")
            .put("sessionStartedMs", sessionStartedMs)
            .put("sessionStartedAt", if (sessionStartedMs > 0) fmt(sessionStartedMs) else "")
            .put("transportType", transportType)
            .put("classicBluetoothUsed", transportType.contains("classic", true) && !transportType.contains("no classic", true))
            .put("deviceName", deviceName).put("deviceAddress", deviceAddress)
            .put("deviceType", deviceType).put("bondState", bondState)
            .put("hostClassification", hostClassification).put("hostBasis", hostBasis)
            .put("hostModel", hostModel).put("bluetoothAdapterName", bluetoothAdapterName)
            .put("mtuRequested", mtuRequested).put("mtuActual", mtuActual)
            .put("writeServiceUuid", writeServiceUuid).put("writeCharUuid", writeCharUuid)
            .put("notifyServiceUuid", notifyServiceUuid).put("notifyCharUuid", notifyCharUuid)
            .put("servicesDiscovered", servicesSummary)
            .put("elmReply_ATZ", elmReply)
            .put("negotiatedViaAtsp", negotiatedViaAtsp)
            .put("savedSuccessfulProtocol_ATSP", savedProtocol)
            .put("protocolAtDp_ATDP", protocolAtDp)
            .put("protocolAtDpn_ATDPN", protocolAtDpn)
            .put("lastDisconnectStatus", lastDisconnectStatus).put("lastDisconnectStage", lastDisconnectStage).put("lastDisconnectReason", lastDisconnectReason)
            .put("attempts", att)
            .put("protocolTrials_ATSP_in_order", trials)
            .put("atLog", atl)
            .put("events", ev)
    }

    fun toText(): String = buildString {
        appendLine("===== تشخيص الاتصال الكامل / FULL CONNECTION DIAGNOSTICS =====")
        appendLine("الهدف: نعرف فعليًا الشغل ربط بشنو، ونقارن كبري التلفون بالشاشة براها.")
        appendLine("Purpose: exactly what connected and how; compare phone-bridge vs head-unit-only runs.")
        if (sessionStartedMs > 0) appendLine("بداية جلسة الاتصال/Session start: ${fmt(sessionStartedMs)}")
        appendLine("نوع النقل/Transport: $transportType (كلاسيك مستعمل؟/classic used: ${transportType.contains("classic", true) && !transportType.contains("no classic", true)})")
        appendLine("الجهاز/Device: $deviceName — العنوان/Address: $deviceAddress — النوع/Type: $deviceType — الاقتران/Bond: $bondState")
        appendLine("المضيف/Host: $hostClassification")
        appendLine("أساس تصنيف المضيف/Host basis: $hostBasis")
        appendLine("موديل المضيف/Host model: $hostModel — اسم بلوتوث المضيف/Host BT name: $bluetoothAdapterName")
        appendLine("MTU: مطلوب/requested=$mtuRequested فعلي/actual=$mtuActual")
        appendLine("خدمة/خاصية الكتابة/Write service/char UUID: $writeServiceUuid / $writeCharUuid")
        appendLine("خدمة/خاصية الإشعار/Notify service/char UUID: $notifyServiceUuid / $notifyCharUuid")
        if (servicesSummary.isNotBlank()) appendLine("الخدمات المكتشفة/Services discovered: $servicesSummary")
        appendLine("رد القطعة على ATZ/ELM reply: ${elmReply.ifBlank { "--" }}")
        appendLine("اتفق على البروتوكول عبر/Negotiated via: ${negotiatedViaAtsp.ifBlank { "--" }}")
        appendLine("البروتوكول المحفوظ الناجح (يُجرَّب أولًا مباشرة)/Saved successful protocol (tried first): ${if (savedProtocol.isBlank()) "لا يوجد بعد/none yet" else "ATSP$savedProtocol"}")
        appendLine("البروتوكول الفعلي ATDP: ${protocolAtDp.ifBlank { "--" }}")
        appendLine("رقم البروتوكول ATDPN: ${protocolAtDpn.ifBlank { "--" }}")
        val (att, atl, trials, ev) = synchronized(lock) {
            listOf(attempts.toList(), atLog.toList(), protocolTrials.toList(), events.toList())
        }
        appendLine("--- محاولات الاتصال/Connection attempts (${att.size}) ---")
        if (att.isEmpty()) appendLine("لا محاولات مسجلة بعد/no attempts recorded yet")
        att.forEach { a ->
            appendLine("  #${a.optInt("attempt")} ${a.optString("startedAt")} نقل/transport=${a.optString("transport")} نتيجة/result=${a.optString("result")} مرحلة/stage=${a.optString("lastStage")} مدة/durationMs=${a.optLong("durationMs")} سبب الانتهاء/endReason=${a.optString("endReason")} تراجع/backoffMs=${a.optLong("nextRetryBackoffMs")} تفصيل/detail=${a.optString("detail")} فصل/disconnectStatus=${a.optInt("disconnectStatus", -1)} disconnectStage=${a.optString("disconnectStage")} disconnectReason=${a.optString("disconnectReason")}")
        }
        appendLine("--- تجارب البروتوكول بالترتيب/Protocol trials ATSP in order (${trials.size}) ---")
        if (trials.isEmpty()) appendLine("لا تجارب مسجلة بعد/no trials recorded yet")
        trials.forEach { t ->
            appendLine("  ${t.optInt("order")}) ${t.optString("tried")} رد ATSP=[${t.optString("atspResponse")}] فحص 0100=[${t.optString("probe0100Response")}] ECU رد؟/replied=${t.optBoolean("ecuReplied")} مدة/durationMs=${t.optLong("durationMs")}")
        }
        appendLine("--- أوامر التهيئة AT وردودها/AT init commands & replies (${atl.size}) ---")
        atl.forEach { e ->
            appendLine("  [محاولة/attempt ${e.optInt("attempt")}] ${e.optString("cmd")} -> [${e.optString("response")}] (${e.optLong("durationMs")}ms)${if (e.optString("error").isNotBlank()) " ERROR=" + e.optString("error") else ""}")
        }
        appendLine("--- أحداث الاتصال/Connection events (${ev.size}) ---")
        ev.forEach { e -> appendLine("  ${e.optString("at")} ${e.optString("kind")}: ${e.optString("detail")}") }
        appendLine("===== نهاية تشخيص الاتصال / END CONNECTION DIAGNOSTICS =====")
    }
}
