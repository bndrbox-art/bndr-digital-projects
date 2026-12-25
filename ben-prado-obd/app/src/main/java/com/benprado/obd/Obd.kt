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

data class PradoState(
    val statusCode: StatusCode = StatusCode.DISCONNECTED,
    val detail: String = "",
    val connected: Boolean = false,
    val rpm: Int = 0,
    val speed: Int = 0,
    val coolant: Int = 0,
    val maf: Double = 0.0,
    val stft: Double = 0.0,
    val ltft: Double = 0.0,
    val throttle: Double = -1.0, // -1 = غير متاح في هذه السيارة/القطعة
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

/**
 * محرك الاتصال بقطعة ELM327 (بلوتوث كلاسيك أو واي فاي) مع إعادة اتصال تلقائية.
 * كل قراءة تُمرَّر لمسجّل الرحلات TripRecorder.
 */
object ObdHub {
    @Volatile var state = PradoState(); private set
    @Volatile private var transport: ElmTransport? = null
    @Volatile private var running = false
    private var worker: Thread? = null
    var listener: ((PradoState) -> Unit)? = null

    private fun publish(s: PradoState) {
        state = s
        listener?.invoke(s)
    }

    fun stop() {
        running = false
        transport?.close(); transport = null
        worker?.interrupt(); worker = null
        TripRecorder.onDisconnected()
        publish(PradoState())
    }

    fun connectWifi(host: String = "192.168.0.10", port: Int = 35000) {
        stop()
        running = true
        publish(PradoState(StatusCode.CONNECTING_WIFI, "$host:$port"))
        worker = thread(name = "benprado-wifi") {
            var attempt = 0
            while (running) {
                try {
                    val s = Socket()
                    s.connect(InetSocketAddress(host, port), 5000)
                    s.soTimeout = 3000
                    s.tcpNoDelay = true
                    attempt = 0
                    startPolling(StreamElmTransport("Wi-Fi ELM327", s.inputStream, s.outputStream) { s.close() })
                } catch (e: Exception) {
                    if (!running) break
                    attempt++
                    publish(PradoState(StatusCode.RECONNECTING, "Wi-Fi #$attempt"))
                    if (!sleepQuiet(3000)) break
                }
            }
        }
    }

    @SuppressLint("MissingPermission")
    fun connectBluetooth(device: BluetoothDevice) {
        stop()
        running = true
        publish(PradoState(StatusCode.CONNECTING_BT, safeName(device)))
        worker = thread(name = "benprado-bt") {
            var attempt = 0
            while (running) {
                try {
                    val uuid = UUID.fromString("00001101-0000-1000-8000-00805F9B34FB")
                    val sock = try {
                        device.createRfcommSocketToServiceRecord(uuid)
                    } catch (_: Exception) {
                        device.createInsecureRfcommSocketToServiceRecord(uuid)
                    }
                    BluetoothAdapter.getDefaultAdapter()?.cancelDiscovery()
                    sock.connect()
                    attempt = 0
                    startPolling(
                        StreamElmTransport("Bluetooth (${safeName(device)})", sock.inputStream, sock.outputStream) { sock.close() }
                    )
                } catch (e: Exception) {
                    if (!running) break
                    attempt++
                    publish(PradoState(StatusCode.RECONNECTING, "Bluetooth #$attempt"))
                    if (!sleepQuiet(3000)) break
                }
            }
        }
    }

    private fun sleepQuiet(ms: Long): Boolean =
        try { Thread.sleep(ms); true } catch (_: InterruptedException) { false }

    @SuppressLint("MissingPermission")
    fun safeName(d: BluetoothDevice): String = runCatching { d.name }.getOrNull() ?: d.address

    private fun startPolling(t: ElmTransport) {
        transport = t
        try {
            t.send("ATZ"); Thread.sleep(350)
            listOf("ATE0", "ATL0", "ATS0", "ATH0", "ATSP0").forEach { t.send(it); Thread.sleep(120) }
            publish(state.copy(statusCode = StatusCode.CONNECTED, detail = t.name, connected = true))
            discoverSupported(t)
            var cycle = 0
            var extraIdx = 0
            while (running && transport === t) {
                val rpm = readPid(t, "010C") { b -> (b[0] * 256 + b[1]) / 4 } ?: state.rpm
                val speed = readPid(t, "010D") { b -> b[0] } ?: state.speed
                val coolant = readPid(t, "0105") { b -> b[0] - 40 } ?: state.coolant
                val maf = readPid(t, "0110") { b -> (b[0] * 256.0 + b[1]) / 100.0 } ?: state.maf
                val stft = readPid(t, "0106") { b -> (b[0] - 128) * 100.0 / 128.0 } ?: state.stft
                val ltft = readPid(t, "0107") { b -> (b[0] - 128) * 100.0 / 128.0 } ?: state.ltft
                val throttle = readPid(t, "0111") { b -> b[0] * 100.0 / 255.0 } ?: state.throttle
                val volt = runCatching {
                    t.send("ATRV").replace(Regex("[^0-9.]"), "").takeIf { it.isNotEmpty() }?.plus("V")
                }.getOrNull() ?: state.voltage
                val dtcs = if (cycle % 12 == 0) readDtcs(t) else state.dtcs
                val next = state.copy(
                    statusCode = StatusCode.CONNECTED, detail = t.name, connected = true,
                    rpm = rpm, speed = speed, coolant = coolant, maf = maf,
                    stft = stft, ltft = ltft, throttle = throttle, voltage = volt,
                    dtcs = dtcs, dtcChecked = true
                )
                publish(next)
                TripRecorder.onSample(next)
                // قراءة إضافية دوّارة: 4 PIDs كل دورة من المدعوم فعليًا فقط
                val sup = ExtraData.supported
                val pool = ExtraPids.all.filter { sup == null || sup.contains(it.pidByte) }
                if (pool.isNotEmpty()) {
                    val vals = ExtraData.values.toMutableMap()
                    repeat(4) {
                        val def = pool[extraIdx % pool.size]; extraIdx++
                        readPid(t, def.code) { b -> def.decode(b) }?.let { vals[def.code] = it }
                    }
                    ExtraData.values = vals
                }
                if (cycle % 40 == 20) runCatching { readToyotaAtf(t) }
                cycle++
                Thread.sleep(120)
            }
        } catch (e: Exception) {
            TripRecorder.onDisconnected()
            if (running) publish(PradoState(StatusCode.RECONNECTING, t.name))
            throw e
        } finally {
            t.close()
            if (transport === t) transport = null
        }
    }

    /** مسح أكواد الأعطال (Mode 04). يُستدعى بعد تأكيد المستخدم فقط. */
    fun clearCodes(onDone: (Boolean) -> Unit) {
        val t = transport
        if (t == null) { onDone(false); return }
        thread(name = "benprado-clear") {
            val ok = runCatching {
                val r = t.send("04")
                !r.contains("ERROR", true) && !r.contains("NO DATA", true)
            }.getOrDefault(false)
            if (ok) publish(state.copy(dtcs = emptyList()))
            onDone(ok)
        }
    }

    fun refreshDtcs(onDone: (List<String>) -> Unit) {
        val t = transport
        if (t == null) { onDone(state.dtcs); return }
        thread(name = "benprado-dtc") {
            val d = runCatching { readDtcs(t) }.getOrDefault(state.dtcs)
            publish(state.copy(dtcs = d, dtcChecked = true))
            onDone(d)
        }
    }

    /** اكتشاف PIDs المدعومة فعليًا عبر 0100/0120/0140/0160. */
    private fun discoverSupported(t: ElmTransport) {
        val found = mutableSetOf<Int>()
        var base = 0x00
        while (base <= 0x60) {
            val code = "01%02X".format(base)
            val bytes = readPidRaw(t, code) ?: break
            if (bytes.size < 4) break
            for (i in 0 until 32) {
                val byte = bytes[i / 8]
                if (byte and (0x80 shr (i % 8)) != 0) found.add(base + i + 1)
            }
            if (base + 0x20 !in found) break
            base += 0x20
        }
        ExtraData.supported = if (found.isEmpty()) null else found
    }

    private fun readPidRaw(t: ElmTransport, pid: String): List<Int>? {
        val raw = runCatching { t.send(pid) }.getOrNull() ?: return null
        if (raw.contains("NO DATA", true) || raw.contains("ERROR", true)) return null
        val hex = raw.uppercase().replace(Regex("[^0-9A-F]"), "")
        val marker = "41" + pid.removePrefix("01")
        val idx = hex.indexOf(marker)
        if (idx < 0) return null
        return hex.substring(idx + marker.length).chunked(2)
            .mapNotNull { if (it.length == 2) it.toIntOrNull(16) else null }
    }

    /**
     * حرارة زيت الجير ATF — تجريبي غير مؤكد في برادو 2006.
     * مصادر تويوتا/Torque تذكر Mode 21 PID D9 عبر هيدر 7E1 (وحدة الجير).
     * إن لم ترد العربية ببيانات معقولة نعرض «غير مدعوم» ولا نخترع رقمًا.
     */
    private fun readToyotaAtf(t: ElmTransport) {
        try {
            t.send("ATSH7E1"); Thread.sleep(80)
            val raw = t.send("21D9")
            ExtraData.atfRaw = raw.replace(Regex("\\s+"), " ").take(80)
            val hex = raw.uppercase().replace(Regex("[^0-9A-F]"), "")
            val idx = hex.indexOf("61D9")
            if (idx >= 0) {
                val bytes = hex.substring(idx + 4).chunked(2)
                    .mapNotNull { if (it.length == 2) it.toIntOrNull(16) else null }
                // صيغة شائعة في مصادر تويوتا: أول بايت ناقص 40
                val est = bytes.firstOrNull()?.minus(40)?.toDouble()
                ExtraData.atfTempC = if (est != null && est in -20.0..160.0) est else null
            } else {
                ExtraData.atfTempC = null
            }
        } finally {
            runCatching { t.send("ATSH7DF") }
            Thread.sleep(60)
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
        val payload = hex.substring(idx + 2)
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

/** وصف مختصر لأشهر أكواد الأعطال في برادو/تويوتا بالعربي والإنجليزي. */
fun dtcDescription(code: String): String {
    val c = code.uppercase()
    val (ar, en) = when (c) {
        "P0100", "P0101", "P0102", "P0103" -> "حساس تدفق الهواء MAF — نظّف الحساس وافحص الفيشة" to "MAF sensor — clean it and check the connector"
        "P0110", "P0112", "P0113" -> "حساس حرارة هواء الدخول IAT" to "Intake air temperature sensor (IAT)"
        "P0115", "P0117", "P0118" -> "حساس حرارة ماء المحرك ECT" to "Coolant temperature sensor (ECT)"
        "P0120", "P0121", "P0122", "P0123" -> "حساس وضع الخانق TPS" to "Throttle position sensor (TPS)"
        "P0125" -> "حرارة الماء لا تصل لحرارة التشغيل — غالبًا الثرموستات" to "Coolant not reaching operating temp — likely thermostat"
        "P0130", "P0131", "P0132", "P0133", "P0134", "P0135" -> "حساس أكسجين أمامي (Bank 1 Sensor 1)" to "Front oxygen sensor (Bank 1 Sensor 1)"
        "P0136", "P0137", "P0138", "P0141" -> "حساس أكسجين خلفي (Bank 1 Sensor 2)" to "Rear oxygen sensor (Bank 1 Sensor 2)"
        "P0171" -> "خليط فقير — تسريب هواء، MAF متسخ، أو ضغط بنزين ضعيف" to "Lean mixture — air leak, dirty MAF, or weak fuel pressure"
        "P0172" -> "خليط غني — بخاخات، منظم ضغط، أو MAF" to "Rich mixture — injectors, pressure regulator, or MAF"
        "P0300" -> "احتراق ناقص عشوائي في عدة سلندرات" to "Random misfire in multiple cylinders"
        "P0301", "P0302", "P0303", "P0304" -> "احتراق ناقص في سلندر ${c.last()} — بواجي/كويل/بخاخ" to "Misfire in cylinder ${c.last()} — plug/coil/injector"
        "P0325", "P0330" -> "حساس الطرق Knock Sensor" to "Knock sensor"
        "P0335", "P0336" -> "حساس الكرنك" to "Crankshaft position sensor"
        "P0340", "P0341" -> "حساس الكام شافت" to "Camshaft position sensor"
        "P0401", "P0402" -> "نظام EGR" to "EGR system"
        "P0420" -> "كفاءة دبة التلوث منخفضة (Catalyst)" to "Catalyst efficiency low"
        "P0440", "P0441", "P0442", "P0446" -> "نظام تبخير البنزين EVAP — غطاء التانكي أولًا" to "EVAP system — check fuel cap first"
        "P0500" -> "حساس سرعة السيارة" to "Vehicle speed sensor"
        "P0505" -> "نظام التحكم في الخمول Idle" to "Idle control system"
        "P0705" -> "حساس وضع ناقل الحركة" to "Transmission range sensor"
        else -> "راجع كتيب الصيانة أو فني مختص لهذا الكود" to "See the service manual or a specialist for this code"
    }
    return if (S.arabic) ar else en
}
