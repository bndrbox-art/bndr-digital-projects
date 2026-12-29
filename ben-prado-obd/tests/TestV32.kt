package com.benprado.obd

import java.util.Calendar
import java.util.TimeZone
import kotlin.concurrent.thread
import kotlin.math.abs

class MainActivity : android.app.Activity()
// بدائل اختبارية خفيفة (التشخيص/الرحلات ما هي موضوع المحاكاة)
object TripRecorder {
    @Volatile var samples = 0
    fun onSample(s: PradoState) { samples++ }
    fun onDisconnected() {}
    fun finalizeCurrent() {}
}
object ConnDiag {
    @Volatile var transportType = ""
    @Volatile var savedProtocol = ""
    fun beginSession(c: android.content.Context, t: String) { transportType = t }
    fun setDevice(n: String, a: String, t: String, b: String) {}
    fun setBleSelection(a: String, b: String, c: String, d: String, e: String) {}
    fun setMtu(r: Int, a: Int) {}
    fun disconnect(s: Int, st: String, r: String) {}
    fun attemptStart(t: String, d: String) {}
    fun attemptEnd(ok: Boolean, d: String, backoffMs: Long = 0) {}
    fun attemptStage(s: String, d: String) {}
    fun attemptEcuConnected(p: String) {}
    fun at(cmd: String, r: String, ms: Long, e: String = "") {}
    fun event(k: String, v: String) {}
    fun protocolTrial(p: String, a: String, pr: String, ok: Boolean, ms: Long) {}
    fun setProtocol(a: String, b: String) {}
    fun saveSuccessfulProtocol(p: String) { savedProtocol = p }
}

var passed = 0; var failed = 0
fun check(name: String, cond: Boolean, detail: String = "") {
    if (cond) { passed++; println("PASS  $name") }
    else { failed++; println("FAIL  $name  $detail") }
}
fun waitFor(name: String, timeoutMs: Long = 25000, cond: () -> Boolean): Boolean {
    val end = System.currentTimeMillis() + timeoutMs
    while (System.currentTimeMillis() < end) { if (cond()) return true; Thread.sleep(80) }
    println("TIMEOUT: $name"); return false
}

/**
 * قطعة ELM327 افتراضية (CAN بروتوكول 6 زي برادو 2006):
 * قيم معروفة، تأخير رد 250ms (أطول من مهلات v30 القتلت القرايات)،
 * ووضع سكوت «سويتش بس» يرد NO DATA على PIDs ويبقي ATRV شغال.
 */
class FakeElm32 {
    val commands = mutableListOf<String>()
    @Volatile var alive = true
    @Volatile var engineOn = true
    @Volatile var delayMs = 250L
    private var elmIn: java.io.PipedInputStream? = null
    private var elmOut: java.io.PipedOutputStream? = null
    @Volatile var proto = ""

    fun createTransport(): ElmTransport {
        alive = true
        val toElm = java.io.PipedOutputStream()
        val elmRead = java.io.PipedInputStream(toElm, 16384)
        val toClient = java.io.PipedOutputStream()
        val clientRead = java.io.PipedInputStream(toClient, 16384)
        elmIn = elmRead; elmOut = toClient
        thread(name = "fake-elm32") {
            val reader = java.io.BufferedReader(
                java.io.InputStreamReader(elmRead, Charsets.US_ASCII))
            val sb = StringBuilder()
            try {
                while (alive) {
                    val ch = reader.read()
                    if (ch < 0) break
                    if (ch == 13 || ch == 10) {
                        val cmd = sb.toString().trim().uppercase(); sb.clear()
                        if (cmd.isEmpty()) continue
                        synchronized(commands) { commands.add(cmd) }
                        if (delayMs > 0) Thread.sleep(delayMs)
                        toClient.write((respond(cmd) + "\r>").toByteArray(Charsets.US_ASCII))
                        toClient.flush()
                    } else sb.append(ch.toChar())
                }
            } catch (_: Exception) { }
        }
        return StreamElmTransport("Fake ELM327 v2.1", clientRead, toElm) {
            runCatching { toElm.close() }; runCatching { clientRead.close() }
        }
    }
    fun kill() { alive = false; runCatching { elmOut?.close() }; runCatching { elmIn?.close() } }
    fun cmds(): List<String> = synchronized(commands) { commands.toList() }

    private fun respond(cmd: String): String {
        if (cmd.startsWith("ATSP")) { proto = cmd.removePrefix("ATSP"); return "OK" }
        if (cmd == "ATZ") return "ELM327 v2.1"
        if (cmd == "ATDP") return "ISO 15765-4 (CAN 11/500)"
        if (cmd == "ATDPN") return "6"
        if (cmd == "ATRV") return if (engineOn) "13.9V" else "12.5V"
        if (cmd.startsWith("AT")) return "OK"
        if (!engineOn) return "NO DATA" // سويتش بس: ECU ساكت
        if (cmd == "0100" && proto != "6") return "UNABLE TO CONNECT"
        return when (cmd) {
            "0100" -> "7E8064100BE1FA813"
            "010C" -> "7E804410C0D48"          // 850 rpm
            "010D" -> "7E803410D3C"            // 60 km/h
            "0105" -> "7E80341057B"            // 83°C
            "0110" -> "7E804411001F4"          // 5.00 g/s
            "0111" -> "7E803411126"            // ~15%
            "0106" -> "7E803410682"
            "0107" -> "7E80341077E"
            "012F" -> "7E803412F80"            // ~50%
            "03" -> "7E806430201710300"
            else -> if (cmd.startsWith("01")) "7E80441${cmd.substring(2)}8000" else "NO DATA"
        }
    }
}

fun main() {
    TimeZone.setDefault(TimeZone.getTimeZone("Asia/Qatar"))

    println("=== مواقيت الريان (حساب محلي، طريقة قطر) ===")
    val cal = Calendar.getInstance().apply {
        set(2026, 11, 23, 12, 0, 0); set(Calendar.MILLISECOND, 0)
    }
    val fmt = java.text.SimpleDateFormat("HH:mm")
    val day = PrayerCalc.day(25.2919, 51.4244, cal)
    val got = day.list().map { fmt.format(java.util.Date(it.second)) }
    println("Rayyan 2026-12-23: $got")
    check("فجر الريان 04:54±1", got[0] in listOf("04:53", "04:54", "04:55"), got[0])
    check("شروق 06:16±1", got[1] in listOf("06:15", "06:16", "06:17"), got[1])
    check("ظهر 11:33±1", got[2] in listOf("11:32", "11:33", "11:34"), got[2])
    check("عصر 14:30±1", got[3] in listOf("14:29", "14:30", "14:31"), got[3])
    check("مغرب 16:50±1", got[4] in listOf("16:49", "16:50", "16:51"), got[4])
    check("عشاء = مغرب+90د", day.isha - day.maghrib == 90 * 60_000L)
    // سنة كاملة: كل الأيام تُحسب وترتيبها سليم
    var yearOk = true; var days = 0
    val yc = Calendar.getInstance().apply { set(2027, 0, 1, 12, 0, 0) }
    while (yc.get(Calendar.YEAR) == 2027) {
        val d = PrayerCalc.day(25.2919, 51.4244, yc)
        if (!(d.fajr < d.sunrise && d.sunrise < d.dhuhr && d.dhuhr < d.asr &&
              d.asr < d.maghrib && d.maghrib < d.isha)) yearOk = false
        days++; yc.add(Calendar.DAY_OF_YEAR, 1)
    }
    check("سنة 2027 كاملة مرتبة ($days يوم)", yearOk && days == 365)

    println("=== حالة واحدة صادقة (بدون اتصال) ===")
    ObdHub.publishConn(ConnPhase.SCANNING, "جاري البحث")
    ObdHub.publishConn(ConnPhase.FAILED, "ما لقينا قطعة OBDII")
    check("فشل البحث يظهر وهو الحالة", ObdHub.connPhase == ConnPhase.FAILED)
    ObdHub.publishConn(ConnPhase.SCANNING, "جاري البحث")
    check("محاولة جديدة تمسح فشل القديمة من السجل",
        ObdHub.connLog.none { it.phase == ConnPhase.FAILED }, ObdHub.connLog.toString())
    ObdHub.publishConn(ConnPhase.ECU_CONNECTED, "متصل بكمبيوتر السيارة")
    ObdHub.publishConn(ConnPhase.FAILED, "ما لقينا قطعة OBDII")
    check("فشل قديم/متأخر ما يطغى على متصل", ObdHub.connPhase == ConnPhase.ECU_CONNECTED)
    ObdHub.publishConn(ConnPhase.WAITING_IGNITION, "منتظر تدوير المحرك…")
    ObdHub.publishConn(ConnPhase.FAILED, "ما لقينا قطعة OBDII")
    check("فشل ما يطغى على منتظر التدوير", ObdHub.connPhase == ConnPhase.WAITING_IGNITION)
    check("سجل الانتظار بدون فشل قديم",
        ObdHub.connLog.none { it.detail.contains("ما لقينا") }, ObdHub.connLog.toString())

    println("=== محاكاة ELM327: اتصال وقرايات بتأخير 250ms ===")
    val elm = FakeElm32()
    ObdHub.connectWithTransport("Fake ELM327 v2.1") { elm.createTransport() }
    check("اتصال ECU", waitFor("ecu") { ObdHub.connPhase == ConnPhase.ECU_CONNECTED },
        "${ObdHub.connPhase} ${ObdHub.connDetail}")
    check("RPM=850", waitFor("rpm") { ObdHub.state.rpm == 850 }, "${ObdHub.state.rpm}")
    check("سرعة ECU=60", waitFor("speed") { ObdHub.state.speed == 60 }, "${ObdHub.state.speed}")
    check("حرارة=83", waitFor("coolant") { ObdHub.state.coolant == 83 }, "${ObdHub.state.coolant}")
    check("MAF=5.0", waitFor("maf") { abs(ObdHub.state.maf - 5.0) < 0.01 }, "${ObdHub.state.maf}")
    check("جهد 13.9V", waitFor("volt") { ObdHub.state.voltage == "13.9V" }, ObdHub.state.voltage)
    check("بنزين ~50% في القيم الإضافية",
        waitFor("fuel") { abs((ExtraData.values["012F"] ?: -1.0) - 50.2) < 0.5 },
        "${ExtraData.values["012F"]}")
    check("ما في طلب مجمّع أبدًا", elm.cmds().none { it.length > 4 && it.startsWith("01") && it != "0100" && it.length > 6 },
        elm.cmds().filter { it.startsWith("01") }.distinct().toString())
    check("بروتوكول 6 أولًا ونجح", elm.cmds().firstOrNull { it.startsWith("ATSP") } == "ATSP6",
        elm.cmds().filter { it.startsWith("ATSP") }.toString())
    check("حالة رئيسية متصل", ObdHub.state.connected &&
        ObdHub.state.statusCode == StatusCode.CONNECTED)

    println("=== سويتش بس: ECU ساكت، حالة انتظار واحدة ===")
    elm.engineOn = false
    check("ينتقل لمنتظر التدوير", waitFor("waiting", 30000) {
        ObdHub.connPhase == ConnPhase.WAITING_IGNITION }, "${ObdHub.connPhase}")
    check("الحالة الرئيسية انتظار ما متصل",
        ObdHub.state.statusCode == StatusCode.WAITING_IGNITION && !ObdHub.state.connected,
        "${ObdHub.state.statusCode} connected=${ObdHub.state.connected}")
    ObdHub.publishConn(ConnPhase.FAILED, "ما لقينا قطعة OBDII")
    check("فشل بحث متأخر ما يظهر أثناء الانتظار",
        ObdHub.connPhase == ConnPhase.WAITING_IGNITION)

    println("=== تدوير المحرك: رجوع القرايات ===")
    elm.engineOn = true
    check("يرجع متصل", waitFor("back", 30000) {
        ObdHub.connPhase == ConnPhase.ECU_CONNECTED && ObdHub.state.rpm == 850 },
        "${ObdHub.connPhase} rpm=${ObdHub.state.rpm}")
    check("الحالة الرئيسية متصل تاني", ObdHub.state.connected)

    println("=== فصل القطعة وإعادة اتصال ===")
    elm.kill()
    check("إعادة اتصال تلقائية", waitFor("reconnect", 40000) {
        ObdHub.state.connected && ObdHub.state.rpm == 850 },
        "${ObdHub.connPhase} rpm=${ObdHub.state.rpm}")
    ObdHub.stop(true); elm.kill()
    check("قطع يدوي = غير متصل", ObdHub.connPhase == ConnPhase.DISCONNECTED)

    println("=== النتيجة: $passed ناجح، $failed فاشل ===")
    if (failed > 0) kotlin.system.exitProcess(1)
}
