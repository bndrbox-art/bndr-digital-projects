package com.benprado.obd

import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.ServerSocket
import java.net.Socket
import kotlin.concurrent.thread
import kotlin.math.abs

// بديل اختباري لمسجّل الرحلات (لا حاجة له في اختبار الاتصال/الفك)
object TripRecorder {
    @Volatile var samples = 0
    fun onSample(s: PradoState) { samples++ }
    fun onDisconnected() {}
    fun finalizeCurrent() {}
}

var passed = 0
var failed = 0
fun check(name: String, cond: Boolean, detail: String = "") {
    if (cond) { passed++; println("PASS  $name") }
    else { failed++; println("FAIL  $name  $detail") }
}
fun near(a: Double, b: Double, eps: Double = 0.01) = abs(a - b) <= eps
fun waitFor(name: String, timeoutMs: Long = 20000, cond: () -> Boolean): Boolean {
    val end = System.currentTimeMillis() + timeoutMs
    while (System.currentTimeMillis() < end) { if (cond()) return true; Thread.sleep(100) }
    println("TIMEOUT waiting: $name"); return false
}

/**
 * قطعة ELM327 وهمية عبر أنابيب داخل نفس العملية (شبكة localhost محجوبة على جافا
 * في بيئة البناء؛ منطق الاتصال/القراءة/إعادة الاتصال نفسه المُختبَر هنا).
 * الردود بقيم معروفة + ردود مشوهة مقصودة لبعض PIDs الإضافية.
 */
class FakeElm {
    val commands = mutableListOf<String>()
    @Volatile var alive = true
    private var elmIn: java.io.PipedInputStream? = null
    private var elmOut: java.io.PipedOutputStream? = null

    fun createTransport(): ElmTransport {
        alive = true
        val toElm = java.io.PipedOutputStream()
        val elmRead = java.io.PipedInputStream(toElm, 8192)
        val toClient = java.io.PipedOutputStream()
        val clientRead = java.io.PipedInputStream(toClient, 8192)
        elmIn = elmRead; elmOut = toClient
        thread(name = "fake-elm") {
            val reader = java.io.BufferedReader(java.io.InputStreamReader(elmRead, Charsets.US_ASCII))
            val sb = StringBuilder()
            try {
                while (alive) {
                    val ch = reader.read()
                    if (ch < 0) break
                    if (ch == 13 || ch == 10) {
                        val cmd = sb.toString().trim().uppercase(); sb.clear()
                        if (cmd.isEmpty()) continue
                        synchronized(commands) { commands.add(cmd) }
                        toClient.write((respond(cmd) + "\r>").toByteArray(Charsets.US_ASCII))
                        toClient.flush()
                    } else sb.append(ch.toChar())
                }
            } catch (_: Exception) { }
        }
        return StreamElmTransport("Fake ELM327", clientRead, toElm) {
            runCatching { toElm.close() }; runCatching { clientRead.close() }
        }
    }
    fun kill() {
        alive = false
        runCatching { elmOut?.close() }
        runCatching { elmIn?.close() }
    }
    fun commands(): List<String> = synchronized(commands) { commands.toList() }
    @Volatile var proto = ""
    private fun respond(cmd: String): String {
        if (cmd.startsWith("ATSP")) { proto = cmd.removePrefix("ATSP"); return "OK" }
        if (cmd == "ATDP") return "ISO 9141-2"
        // العربية لا ترد إلا على ISO 9141 (ATSP3) — اختبار تجربة البروتوكولات
        if (cmd == "0100" && proto != "3") return "UNABLE TO CONNECT"
        if (cmd == "0100") return "7E8064100BE1FA813\r7E9064100FFFFFFFF"
        when (cmd) {
            "010F" -> return "NO DATA"
            "0114" -> return "SEARCHING...\rNO DATA"
            "010B" -> return "??GARBAGE!!"
            "0116" -> return "41 16"
            "ATZ" -> return "ELM327 v1.5"
            "ATRV" -> return "14.1V"
            // قيم لقطة بندر الفعلية بصيغة رؤوس ISO 9141 مع checksum في الآخر
            "0103" -> return "486B1041030200A9"
            "0104" -> return "486B1041046DA9"
            "010E" -> return "486B10410EB1A9"
            "0115" -> return "486B1041159000A9"
            "011C" -> return "486B10411C06A9"
            "010C" -> return "41 0C 1A F8"
            "010D" -> return "41 0D 50"
            "0105" -> return "41 05 7B"
            "0110" -> return "41 10 02 58"
            "0106" -> return "41 06 82"
            "0107" -> return "41 07 7E"
            "0111" -> return "41 11 66"
            "03" -> return "43 02 01 71 03 00"
            "04" -> return "44"
            "21D9" -> return "61 D9 82"
        }
        if (cmd.startsWith("AT")) return "OK"
        if (cmd in listOf("0120", "0140", "0160", "0180", "01A0", "01C0"))
            return "7E80641${cmd.substring(2)}FFFFFFFF\r7E90641${cmd.substring(2)}00000001"
        if (cmd.startsWith("01")) return "41 ${cmd.substring(2)} 80 00"
        return "NO DATA"
    }
}

fun main() {
    println("=== 1) فك كل PIDs الإضافية (${ExtraPids.all.size}) بقيم معروفة ===")
    // قيم مرجعية من صيغ مواصفة SAE J1979
    val known = mapOf(
        "0104" to (listOf(0xFF) to 100.0),
        "0105" to (listOf(0x7B) to 83.0),
        "0106" to (listOf(0x82) to 1.5625),
        "0107" to (listOf(0x7E) to -1.5625),
        "010A" to (listOf(0x64) to 300.0),
        "010B" to (listOf(0x65) to 101.0),
        "010C" to (listOf(0x1A, 0xF8) to 1726.0),
        "010D" to (listOf(0x50) to 80.0),
        "010E" to (listOf(0x80) to 0.0),
        "010F" to (listOf(0x5A) to 50.0),
        "0110" to (listOf(0x02, 0x58) to 6.0),
        "0111" to (listOf(0x66) to 40.0),
        "0114" to (listOf(0x5A) to 0.45),
        "012F" to (listOf(0x80) to 50.196),
        "0133" to (listOf(0x65) to 101.0),
        "0142" to (listOf(0x37, 0x1A) to 14.106),
        "0146" to (listOf(0x5F) to 55.0),
        "015C" to (listOf(0x78) to 80.0),
        "015E" to (listOf(0x01, 0xF4) to 25.0),
        "0162" to (listOf(0x8C) to 15.0)
    )
    for ((code, pair) in known) {
        val def = ExtraPids.byCode(code)!!
        val v = def.decode(pair.first)
        check("PID $code = ${pair.second}", near(v, pair.second, 0.01), "got $v")
    }
    var allFinite = true
    for (def in ExtraPids.all) {
        val v = runCatching { def.decode(listOf(0x80, 0x00, 0x00, 0x00)) }.getOrNull()
        if (v == null || v.isNaN() || v.isInfinite()) allFinite = false
    }
    check("كل ${ExtraPids.all.size} PID تُفك بدون استثناء/NaN", allFinite)

    println("=== 2) دورة اتصال كاملة مع ELM327 وهمي ===")
    val elm = FakeElm()
    ObdHub.connectWithTransport("Fake ELM327") { elm.createTransport() }
    check("اتصال ناجح", waitFor("connected") { ObdHub.state.connected })
    check("مرحلة ECU متصل في النافذة", waitFor("ecu phase") { ObdHub.connPhase == ConnPhase.ECU_CONNECTED },
        "${ObdHub.connPhase} ${ObdHub.connDetail}")
    check("سجل المراحل: قطعة ثم ECU", ObdHub.connLog.any { it.phase == ConnPhase.ADAPTER_CONNECTED } &&
        ObdHub.connLog.any { it.phase == ConnPhase.CONNECTING_ECU },
        ObdHub.connLog.map { it.phase }.toString())
    check("قراءات حية وصلت", waitFor("values") { ObdHub.state.rpm == 1726 })
    val s = ObdHub.state
    check("RPM=1726", s.rpm == 1726, "${s.rpm}")
    check("سرعة=80", s.speed == 80, "${s.speed}")
    check("حرارة ماء=83", s.coolant == 83, "${s.coolant}")
    check("حساس هواء=6.0", near(s.maf, 6.0), "${s.maf}")
    check("تصحيح فوري=+1.5625", near(s.stft, 1.5625), "${s.stft}")
    check("تصحيح طويل=-1.5625", near(s.ltft, -1.5625), "${s.ltft}")
    check("دعسة بنزين=40%", waitFor("throttle") { near(ObdHub.state.throttle, 40.0) }, "${ObdHub.state.throttle}")
    check("جهد=14.1V", waitFor("voltage") { ObdHub.state.voltage == "14.1V" }, ObdHub.state.voltage)
    check("اكتشاف المدعوم", waitFor("supported") { (ExtraData.supported?.size ?: 0) > 100 },
        "${ExtraData.supported?.size}")
    check("قيم إضافية تُقرأ", waitFor("extra values") { ExtraData.values.isNotEmpty() })
    check("DTC ببايت عدد CAN: P0171+P0300", waitFor("dtcs") { ObdHub.state.dtcs == listOf("P0171", "P0300") },
        "${ObdHub.state.dtcs}")
    check("تهيئة ELM أُرسلت", elm.commands().containsAll(listOf("ATZ", "ATE0", "ATH1")))
    check("تجربة بروتوكولات حتى ISO9141", elm.commands().containsAll(listOf("ATSP0", "ATSP6", "ATSP3")),
        elm.commands().filter { it.startsWith("ATSP") }.toString())
    check("البروتوكول مسجل", ExtraData.protocol.contains("9141"), ExtraData.protocol)
    check("فحص فعلي: حساس يرد دخل responded", waitFor("probed") { ExtraData.probed && "012F" in ExtraData.responded },
        ExtraData.responded.toString())
    check("سبب NO DATA دقيق", ExtraData.reasons["010F"] == "NO_DATA", "${ExtraData.reasons["010F"]}")
    check("قيم لقطة بندر: حمل 42.7%", near(ExtraData.values["0104"] ?: -1.0, 42.75, 0.1), "${ExtraData.values["0104"]}")
    check("قيم لقطة بندر: توقيت 24.5", near(ExtraData.values["010E"] ?: -99.0, 24.5), "${ExtraData.values["010E"]}")
    check("قيم لقطة بندر: أكسجين B1S2 0.72V", near(ExtraData.values["0115"] ?: -1.0, 0.72), "${ExtraData.values["0115"]}")
    check("حالة وقود Closed loop", ExtraData.displayValue(ExtraPids.byCode("0103")!!).contains("Closed"),
        ExtraData.displayValue(ExtraPids.byCode("0103")!!))
    check("معيار EOBD", ExtraData.displayValue(ExtraPids.byCode("011C")!!) == "EOBD",
        ExtraData.displayValue(ExtraPids.byCode("011C")!!))
    check("عرض سبب بدل غير مدعوم", ExtraPids.byCode("010F")!!.let { ExtraData.displayValue(it).contains("NO DATA") },
        ExtraData.displayValue(ExtraPids.byCode("010F")!!))

    println("=== 3) ردود مشوهة / NO DATA / SEARCHING ===")
    // الردود المشوهة مدمجة في الخادم الوهمي لبعض PIDs الإضافية
    Thread.sleep(4000)
    check("لا انهيار والقراءات الأساسية سليمة", ObdHub.state.connected && ObdHub.state.rpm == 1726,
        "connected=${ObdHub.state.connected} rpm=${ObdHub.state.rpm}")

    println("=== 4) مسح الأعطال Mode 04 ===")
    var clearOk: Boolean? = null
    ObdHub.clearCodes { clearOk = it }
    check("مسح ناجح", waitFor("clear") { clearOk == true })
    check("أمر 04 وصل للقطعة", elm.commands().contains("04"))

    println("=== 5) قطع الاتصال وإعادة الاتصال التلقائية ===")
    elm.kill()
    Thread.sleep(1500)
    // إعادة الاتصال: الحلقة تستدعي create من جديد تلقائيًا
    check("إعادة اتصال تلقائية وقراءة من جديد",
        waitFor("reconnect", 30000) { ObdHub.state.connected && ObdHub.state.rpm == 1726 },
        "connected=${ObdHub.state.connected} rpm=${ObdHub.state.rpm}")
    ObdHub.stop(true)
    check("قطع الاتصال ظاهر كمرحلة", ObdHub.connPhase == ConnPhase.DISCONNECTED, "${ObdHub.connPhase}")
    elm.kill()

    println("=== النتيجة: $passed ناجح، $failed فاشل ===")
    if (failed > 0) kotlin.system.exitProcess(1)
}
