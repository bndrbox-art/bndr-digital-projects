package com.benprado.obd

import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import java.io.InputStream
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.util.UUID
import kotlin.concurrent.thread
import kotlin.math.sin

data class PradoState(
    val status: String = "غير متصل — اختر بلوتوث أو واي فاي أو الوضع التجريبي",
    val connected: Boolean = false,
    val demo: Boolean = false,
    val rpm: Int = 0,
    val speed: Int = 0,
    val coolant: Int = 0,
    val maf: Double = 0.0,
    val stft: Double = 0.0,
    val ltft: Double = 0.0,
    val voltage: String = "--",
    val dtcs: List<String> = emptyList(),
    val dtcChecked: Boolean = false
)

interface ElmTransport {
    val name: String
    fun send(cmd: String): String
    fun close()
}

class StreamElmTransport(
    override val name: String,
    private val input: InputStream,
    private val output: OutputStream,
    private val closer: () -> Unit
) : ElmTransport {
    @Synchronized
    override fun send(cmd: String): String {
        output.write((cmd + "\r").toByteArray(Charsets.US_ASCII))
        output.flush()
        val sb = StringBuilder()
        val buf = ByteArray(512)
        val deadline = System.currentTimeMillis() + 2500
        while (System.currentTimeMillis() < deadline) {
            if (input.available() > 0) {
                val n = input.read(buf)
                if (n > 0) {
                    val s = String(buf, 0, n, Charsets.US_ASCII)
                    sb.append(s)
                    if (s.contains(">")) break
                }
            } else Thread.sleep(12)
        }
        return sb.toString().replace(">", "").trim()
    }

    override fun close() = runCatching { closer() }.let { }
}

/** محرك الاتصال بقطعة ELM327: بلوتوث كلاسيك أو واي فاي، أو وضع تجريبي. */
object ObdHub {
    @Volatile var state = PradoState(); private set
    @Volatile private var transport: ElmTransport? = null
    @Volatile private var running = false
    @Volatile private var demoMode = false
    private var worker: Thread? = null
    var listener: ((PradoState) -> Unit)? = null

    private fun publish(s: PradoState) {
        state = s
        listener?.invoke(s)
    }

    fun stop() {
        running = false
        demoMode = false
        transport?.close(); transport = null
        worker?.interrupt(); worker = null
        publish(PradoState())
    }

    fun startDemo() {
        stop()
        demoMode = true
        running = true
        worker = thread(name = "benprado-demo") {
            var t = 0.0
            while (running && demoMode) {
                t += 0.12
                val rpm = (900 + 1600 * (0.5 + 0.5 * sin(t)) + 250 * sin(t * 3.1)).toInt().coerceIn(650, 4200)
                val speed = ((rpm - 650) / 38).coerceIn(0, 120)
                publish(
                    PradoState(
                        status = "وضع تجريبي — بيانات وهمية للاستعراض (بدون قطعة)",
                        connected = true, demo = true,
                        rpm = rpm, speed = speed,
                        coolant = (86 + 5 * sin(t / 6)).toInt(),
                        maf = 3.0 + rpm / 420.0,
                        stft = 2.5 * sin(t * 1.7), ltft = 3.0 + 1.5 * sin(t / 4),
                        voltage = "14.1V",
                        dtcs = emptyList(), dtcChecked = true
                    )
                )
                try { Thread.sleep(220) } catch (_: InterruptedException) { break }
            }
        }
    }

    fun connectWifi(host: String = "192.168.0.10", port: Int = 35000) {
        stop()
        running = true
        publish(state.copy(status = "جاري الاتصال واي فاي $host:$port ..."))
        worker = thread(name = "benprado-wifi") {
            try {
                val s = Socket()
                s.connect(InetSocketAddress(host, port), 5000)
                s.soTimeout = 3000
                s.tcpNoDelay = true
                startPolling(StreamElmTransport("Wi-Fi ELM327", s.inputStream, s.outputStream) { s.close() })
            } catch (e: Exception) {
                publish(PradoState(status = "فشل اتصال الواي فاي: ${e.message ?: "تأكد أنك متصل بشبكة القطعة"}"))
            }
        }
    }

    @SuppressLint("MissingPermission")
    fun connectBluetooth(device: BluetoothDevice) {
        stop()
        running = true
        publish(state.copy(status = "جاري الاتصال بلوتوث بـ ${safeName(device)} ..."))
        worker = thread(name = "benprado-bt") {
            try {
                val uuid = UUID.fromString("00001101-0000-1000-8000-00805F9B34FB")
                val sock = try {
                    device.createRfcommSocketToServiceRecord(uuid)
                } catch (_: Exception) {
                    device.createInsecureRfcommSocketToServiceRecord(uuid)
                }
                BluetoothAdapter.getDefaultAdapter()?.cancelDiscovery()
                sock.connect()
                startPolling(
                    StreamElmTransport("Bluetooth (${safeName(device)})", sock.inputStream, sock.outputStream) { sock.close() }
                )
            } catch (e: Exception) {
                publish(PradoState(status = "فشل اتصال البلوتوث: ${e.message ?: "اقترن بالقطعة أولًا من إعدادات الهاتف"}"))
            }
        }
    }

    @SuppressLint("MissingPermission")
    fun safeName(d: BluetoothDevice): String = runCatching { d.name }.getOrNull() ?: d.address

    private fun startPolling(t: ElmTransport) {
        transport = t
        try {
            // تهيئة ELM327
            t.send("ATZ"); Thread.sleep(350)
            listOf("ATE0", "ATL0", "ATS0", "ATH0", "ATSP0").forEach { t.send(it); Thread.sleep(120) }
            publish(state.copy(status = "متصل عبر ${t.name} — Prado 2006 GX", connected = true))
            var cycle = 0
            while (running && transport === t) {
                val rpm = readPid(t, "010C") { b -> (b[0] * 256 + b[1]) / 4 } ?: state.rpm
                val speed = readPid(t, "010D") { b -> b[0] } ?: state.speed
                val coolant = readPid(t, "0105") { b -> b[0] - 40 } ?: state.coolant
                val maf = readPid(t, "0110") { b -> (b[0] * 256.0 + b[1]) / 100.0 } ?: state.maf
                val stft = readPid(t, "0106") { b -> (b[0] - 128) * 100.0 / 128.0 } ?: state.stft
                val ltft = readPid(t, "0107") { b -> (b[0] - 128) * 100.0 / 128.0 } ?: state.ltft
                val volt = runCatching {
                    t.send("ATRV").replace(Regex("[^0-9.]"), "").takeIf { it.isNotEmpty() }?.plus("V")
                }.getOrNull() ?: state.voltage
                // أكواد الأعطال كل ~5 ثوانٍ حتى لا نبطئ القراءة الحية
                val dtcs = if (cycle % 12 == 0) readDtcs(t) else state.dtcs
                publish(
                    state.copy(
                        status = "متصل عبر ${t.name} — Prado 2006 GX",
                        connected = true, demo = false,
                        rpm = rpm, speed = speed, coolant = coolant, maf = maf,
                        stft = stft, ltft = ltft, voltage = volt,
                        dtcs = dtcs, dtcChecked = true
                    )
                )
                cycle++
                Thread.sleep(120)
            }
        } catch (e: Exception) {
            if (running) publish(PradoState(status = "انقطع الاتصال: ${e.message ?: ""} — حاول مرة أخرى"))
        } finally {
            t.close()
            if (transport === t) transport = null
        }
    }

    /** مسح أكواد الأعطال (Mode 04). يُستدعى بعد تأكيد المستخدم فقط. */
    fun clearCodes(onDone: (Boolean, String) -> Unit) {
        val t = transport
        if (demoMode) { onDone(true, "في الوضع التجريبي لا توجد أعطال حقيقية لمسحها."); return }
        if (t == null) { onDone(false, "غير متصل بقطعة OBD."); return }
        thread(name = "benprado-clear") {
            val ok = runCatching {
                val r = t.send("04")
                !r.contains("ERROR", true) && !r.contains("NO DATA", true)
            }.getOrDefault(false)
            if (ok) publish(state.copy(dtcs = emptyList()))
            onDone(ok, if (ok) "تم إرسال أمر مسح الأعطال. أعد تشغيل السيارة وتحقق." else "فشل المسح — تأكد أن السويتش مفتوح والمحرك مطفأ أو يعمل حسب السيارة.")
        }
    }

    fun refreshDtcs(onDone: (List<String>) -> Unit) {
        val t = transport
        if (demoMode || t == null) { onDone(state.dtcs); return }
        thread(name = "benprado-dtc") {
            val d = runCatching { readDtcs(t) }.getOrDefault(state.dtcs)
            publish(state.copy(dtcs = d, dtcChecked = true))
            onDone(d)
        }
    }

    private fun <T> readPid(t: ElmTransport, pid: String, decode: (List<Int>) -> T): T? {
        val raw = runCatching { t.send(pid) }.getOrNull() ?: return null
        if (raw.contains("NO DATA", true) || raw.contains("ERROR", true) || raw.contains("UNABLE", true)) return null
        val hex = raw.uppercase().replace(Regex("[^0-9A-F]"), "")
        val marker = "41" + pid.removePrefix("01")
        val idx = hex.indexOf(marker)
        if (idx < 0) return null
        val bytes = hex.substring(idx + marker.length).chunked(2)
            .mapNotNull { if (it.length == 2) it.toIntOrNull(16) else null }
        if (bytes.isEmpty()) return null
        return runCatching { decode(bytes) }.getOrNull()
    }

    private fun readDtcs(t: ElmTransport): List<String> {
        val raw = t.send("03")
        if (raw.contains("NO DATA", true)) return emptyList()
        val hex = raw.uppercase().replace(Regex("[^0-9A-F]"), "")
        val idx = hex.indexOf("43")
        if (idx < 0) return emptyList()
        var payload = hex.substring(idx + 2)
        // بعض القطع ترجع عدد الأكواد بعد 43 مباشرة
        val out = mutableListOf<String>()
        var i = 0
        while (i + 4 <= payload.length) {
            val p = payload.substring(i, i + 4)
            i += 4
            if (p == "0000") continue
            val first = p[0].digitToIntOrNull(16) ?: continue
            val prefix = when (first shr 2) { 0 -> "P"; 1 -> "C"; 2 -> "B"; else -> "U" }
            out.add("$prefix${first and 0x3}${p.substring(1)}")
        }
        return out.distinct()
    }
}

/** وصف عربي مختصر لأشهر أكواد الأعطال في برادو/تويوتا. */
fun dtcDescription(code: String): String = when (code.uppercase()) {
    "P0100", "P0101", "P0102", "P0103" -> "حساس تدفق الهواء MAF — نظّف الحساس وافحص الفيشة"
    "P0110", "P0112", "P0113" -> "حساس حرارة هواء الدخول IAT"
    "P0115", "P0117", "P0118" -> "حساس حرارة ماء المحرك ECT"
    "P0120", "P0121", "P0122", "P0123" -> "حساس وضع الخانق TPS"
    "P0125" -> "حرارة الماء لا تصل لحرارة التشغيل — غالبًا الثرموستات"
    "P0130", "P0131", "P0132", "P0133", "P0134", "P0135" -> "حساس أكسجين أمامي (Bank 1 Sensor 1)"
    "P0136", "P0137", "P0138", "P0141" -> "حساس أكسجين خلفي (Bank 1 Sensor 2)"
    "P0171" -> "خليط فقير — تسريب هواء، MAF متسخ، أو ضغط بنزين ضعيف"
    "P0172" -> "خليط غني — بخاخات، منظم ضغط، أو MAF"
    "P0300" -> "احتراق ناقص عشوائي في عدة سلندرات"
    "P0301", "P0302", "P0303", "P0304" -> "احتراق ناقص في سلندر ${code.last()} — بواجي/كويل/بخاخ"
    "P0325", "P0330" -> "حساس الطرق Knock Sensor"
    "P0335", "P0336" -> "حساس الكرنك"
    "P0340", "P0341" -> "حساس الكام شافت"
    "P0401", "P0402" -> "نظام EGR"
    "P0420" -> "كفاءة دبة التلوث منخفضة (Catalyst)"
    "P0440", "P0441", "P0442", "P0446" -> "نظام تبخير البنزين EVAP — غطاء التانكي أولًا"
    "P0500" -> "حساس سرعة السيارة"
    "P0505" -> "نظام التحكم في الخمول Idle"
    "P0705" -> "حساس وضع ناقل الحركة"
    else -> "راجع كتيب الصيانة أو فني مختص لهذا الكود"
}
