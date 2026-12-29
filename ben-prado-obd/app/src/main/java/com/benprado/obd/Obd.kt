package com.benprado.obd

import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothProfile
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanFilter
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.Context
import android.os.Build
import android.os.Handler
import android.os.Looper
import java.io.InputStream
import java.io.OutputStream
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

/** مراحل الاتصال اللحظية المعروضة في النافذة المنبثقة (مثل Car Scanner). */
enum class ConnPhase {
    IDLE, SCANNING, FOUND, CONNECTING_ADAPTER, ADAPTER_CONNECTED,
    CONNECTING_ECU, ECU_CONNECTED, WAITING_IGNITION, FAILED, DISCONNECTED, RECONNECTING
}
data class ConnEvent(val phase: ConnPhase, val detail: String, val atMs: Long = System.currentTimeMillis())

interface ElmTransport {
    val name: String
    val dead: Boolean get() = false
    fun send(cmd: String, timeoutMs: Long = 2500): String
    fun close()
}

class StreamElmTransport(
    override val name: String,
    private val input: InputStream,
    private val output: OutputStream,
    private val closer: () -> Unit
) : ElmTransport {
    @Synchronized
    override fun send(cmd: String, timeoutMs: Long): String {
        // تفريغ أي بقايا رد سابق حتى لا تختلط القراءات
        runCatching { while (input.available() > 0) input.read(ByteArray(512)) }
        output.write((cmd + "\r").toByteArray(Charsets.US_ASCII))
        output.flush()
        val sb = StringBuilder()
        val buf = ByteArray(512)
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            if (input.available() > 0) {
                val n = input.read(buf)
                if (n > 0) {
                    val s = String(buf, 0, n, Charsets.US_ASCII)
                    sb.append(s)
                    if (s.contains(">")) break
                }
            } else Thread.sleep(2)
        }
        return sb.toString().replace(">", "").trim()
    }

    override fun close() = runCatching { closer() }.let { }
}


/**
 * نقل ELM327 عبر BLE GATT: اكتشاف خدمات ELM الشائعة
 * (FFF0/FFE0/18F0/Nordic UART) أو أي خاصية كتابة+إشعار.
 */
@SuppressLint("MissingPermission")
class BleElmTransport(
    context: Context, device: BluetoothDevice,
    private val onPhase: (String) -> Unit = {}
) : ElmTransport {
    override val name: String = "BLE (${runCatching { device.name }.getOrNull() ?: device.address})"
    init {
        val typeTxt = when (runCatching { device.type }.getOrDefault(0)) {
            BluetoothDevice.DEVICE_TYPE_LE -> "LE only (2)"
            BluetoothDevice.DEVICE_TYPE_CLASSIC -> "CLASSIC only (1)"
            BluetoothDevice.DEVICE_TYPE_DUAL -> "DUAL classic+LE (3)"
            else -> "unknown (0)"
        }
        val bondTxt = when (runCatching { device.bondState }.getOrDefault(0)) {
            BluetoothDevice.BOND_BONDED -> "BONDED (paired)"
            BluetoothDevice.BOND_BONDING -> "BONDING"
            else -> "NONE (no pairing)"
        }
        ConnDiag.setDevice(runCatching { device.name }.getOrNull() ?: "", device.address, typeTxt, bondTxt)
        ConnDiag.event("ble_connect_gatt", "TRANSPORT_LE direct, no pairing/createBond, device=${device.address} type=$typeTxt bond=$bondTxt")
    }
    private val lock = Object()
    private val buffer = StringBuilder()
    @Volatile private var ready = false
    @Volatile private var failed: String? = null
    @Volatile private var discoveredAt = 0L
    @Volatile private var mtu = 23
    @Volatile private var discoverStarted = false
    @Volatile private var needsDrain = false
    @Volatile private var gattStage = "CONNECTING_GATT"
    private val mainHandler = Handler(Looper.getMainLooper())
    private val notifyQueue = java.util.ArrayDeque<BluetoothGattCharacteristic>()
    @Volatile private var descriptorToken = 0
    override val dead: Boolean get() = failed != null
    private var writeChar: BluetoothGattCharacteristic? = null
    private var notifyChar: BluetoothGattCharacteristic? = null

    private fun fail(msg: String) { synchronized(lock) { if (failed == null) failed = msg; lock.notifyAll() } }
    private fun markReady() { gattStage = "BLE_READY"; synchronized(lock) { ready = true; lock.notifyAll() } }

    private val callback = object : BluetoothGattCallback() {
        override fun onConnectionStateChange(gatt: BluetoothGatt, status: Int, newState: Int) {
            when {
                newState == BluetoothProfile.STATE_CONNECTED -> { // زي الفحص الناجح حرفيًا: أي CONNECTED يكمل مهما كان status
                    ConnDiag.attemptStage("GATT_CONNECTED", "status=$status")
                    ConnDiag.event("gatt_connected", "status=$status newState=$newState")
                    onPhase(if (S.arabic) "وصلنا للقطعة — جاري تجهيز الاتصال…" else "Adapter reached — preparing connection…")
                    // مسار برنامج الفحص الناجح على الشاشة الحقيقية حرفيًا:
                    // MTU 512، بدون requestConnectionPriority (الأولوية العالية
                    // مع MTU في v23/v24 مشتبه فيها مع الشاشة الصينية/الكلون)،
                    // اكتشاف بعد رد MTU أو بعد 1.5 ثانية.
                    gattStage = "CONNECTED_MTU"
                    val asked = runCatching { gatt.requestMtu(512) }.getOrDefault(false)
                    ConnDiag.setMtu(512, mtu); ConnDiag.event("mtu_request", "requestMtu(512) accepted=$asked")
                    // زي الفحص: Handler الرئيسي، اكتشاف بعد 1.5ث لو ما جاء رد MTU
                    mainHandler.postDelayed({ startDiscover(gatt) }, if (asked) 1500L else 300L)
                }
                newState == BluetoothProfile.STATE_DISCONNECTED -> {
                    ConnDiag.disconnect(status, gattStage, "STATE_DISCONNECTED before/at stage $gattStage")
                    fail("BLE disconnected (GATT status $status stage=$gattStage" +
                        if (status == 133) " — خطأ 133 الشائع، إعادة محاولة" else ")")
                }
                status != BluetoothGatt.GATT_SUCCESS -> {
                    ConnDiag.disconnect(status, gattStage, "GATT error newState=$newState stage=$gattStage")
                    fail("BLE connection error (GATT status $status stage=$gattStage)")
                }
            }
        }
        override fun onMtuChanged(gatt: BluetoothGatt, mtuValue: Int, status: Int) {
            if (status == BluetoothGatt.GATT_SUCCESS && mtuValue > 23) mtu = mtuValue
            ConnDiag.setMtu(512, mtu); ConnDiag.event("mtu_changed", "mtu=$mtuValue status=$status actual=$mtu")
            onPhase(if (S.arabic) "جاري تجهيز الاتصال بالقطعة…" else "Preparing adapter connection…")
            startDiscover(gatt)
        }
        private fun startDiscover(gatt: BluetoothGatt) {
            gattStage = "DISCOVERING_SERVICES"
            synchronized(lock) { if (discoverStarted) return; discoverStarted = true }
            if (!runCatching { gatt.discoverServices() }.getOrDefault(false)) {
                synchronized(lock) { discoverStarted = false }
                thread(name = "ble-disc-retry") {
                    Thread.sleep(600)
                    synchronized(lock) { if (discoverStarted) return@thread; discoverStarted = true }
                    if (!runCatching { gatt.discoverServices() }.getOrDefault(false))
                        fail("BLE discoverServices refused by phone")
                }
            }
        }
        override fun onServicesDiscovered(gatt: BluetoothGatt, status: Int) {
            gattStage = "SERVICES_DISCOVERED"
            ConnDiag.event("services_discovered", "status=$status count=${gatt.services.size}")
            if (status != BluetoothGatt.GATT_SUCCESS) { fail("BLE services failed (status $status)"); return }
            // أزواج ELM327 BLE المعروفة أولًا (كتابة/إشعار من نفس الخدمة)
            // نفس أزواج برنامج الفحص الناجح حرفيًا وبنفس الترتيب
            val knownPairs = listOf(
                "fff2" to "fff1", "ffe1" to "ffe1", "2af1" to "2af0",
                "6e400002" to "6e400003", "ae01" to "ae02", "ae02" to "ae01", "fff1" to "fff1"
            )
            val all = gatt.services.flatMap { it.characteristics }
            fun find(short: String) = all.firstOrNull { it.uuid.toString().lowercase().contains(short) }
            for ((w, n) in knownPairs) {
                val wc = find(w); val nc = find(n)
                if (wc != null && nc != null &&
                    (wc.properties and (BluetoothGattCharacteristic.PROPERTY_WRITE or
                        BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE)) != 0 &&
                    (nc.properties and (BluetoothGattCharacteristic.PROPERTY_NOTIFY or
                        BluetoothGattCharacteristic.PROPERTY_INDICATE)) != 0) {
                    writeChar = wc; notifyChar = nc; break
                }
            }
            if (writeChar == null || notifyChar == null) {
                // أي خدمة فيها كتابة+إشعار معًا (لا نخلط خدمتين)
                val preferred = listOf("fff0", "ffe0", "18f0", "6e400001", "fff5", "ae00")
                val services = gatt.services.sortedBy { svc ->
                    val u = svc.uuid.toString().lowercase()
                    val i = preferred.indexOfFirst { u.contains(it) }
                    if (i < 0) 99 else i
                }
                for (svc in services) {
                    val w = svc.characteristics.firstOrNull {
                        (it.properties and (BluetoothGattCharacteristic.PROPERTY_WRITE or
                            BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE)) != 0 }
                    val n = svc.characteristics.firstOrNull {
                        (it.properties and (BluetoothGattCharacteristic.PROPERTY_NOTIFY or
                            BluetoothGattCharacteristic.PROPERTY_INDICATE)) != 0 }
                    if (w != null && n != null) { writeChar = w; notifyChar = n; break }
                }
            }
            val nc = notifyChar
            val svcSummary = gatt.services.joinToString(" ; ") { svc ->
                svc.uuid.toString() + "[" + svc.characteristics.joinToString(",") { ch ->
                    ch.uuid.toString() + "(props=0x" + ch.properties.toString(16) + ")"
                } + "]"
            }
            if (writeChar != null && nc != null) ConnDiag.setBleSelection(
                svcSummary, writeChar!!.service.uuid.toString(), writeChar!!.uuid.toString(),
                nc.service.uuid.toString(), nc.uuid.toString())
            else ConnDiag.event("ble_no_pair", "services=$svcSummary")
            if (writeChar == null || nc == null) {
                fail("BLE: no write/notify characteristic in ${gatt.services.size} services"); return
            }
            onPhase(if (S.arabic) "القطعة جاهزة — جاري التهيئة…" else "Adapter ready — initializing…")
            discoveredAt = System.currentTimeMillis()
            // زي برنامج الفحص الناجح: تفعيل كل قنوات الإشعار في خدمة الكتابة
            // بالتسلسل واحد واحد (المختارة أولًا)، لا قناة واحدة بس — بعض
            // القطع الكلون ترد على قناة إشعار غير المتوقعة.
            val wc = writeChar!!
            val toEnable = mutableListOf(nc)
            all.filter { ch ->
                ch != nc && ch.service.uuid == wc.service.uuid &&
                    (ch.properties and (BluetoothGattCharacteristic.PROPERTY_NOTIFY or
                        BluetoothGattCharacteristic.PROPERTY_INDICATE)) != 0
            }.forEach { toEnable.add(it) }
            gattStage = "ENABLING_CCCD"
            synchronized(lock) { notifyQueue.clear(); notifyQueue.addAll(toEnable) }
            enableNextNotify(gatt)
        }
        private fun enableNextNotify(gatt: BluetoothGatt) {
            val ch = synchronized(lock) { notifyQueue.poll() }
            if (ch == null) {
                onPhase(if (S.arabic) "القطعة جاهزة — جاري التهيئة…" else "Adapter ready — initializing…")
                markReady(); return
            }
            runCatching { gatt.setCharacteristicNotification(ch, true) }
            val cccd = ch.getDescriptor(UUID.fromString("00002902-0000-1000-8000-00805f9b34fb"))
            if (cccd == null) { enableNextNotify(gatt); return }
            val indicate = (ch.properties and BluetoothGattCharacteristic.PROPERTY_INDICATE) != 0 &&
                (ch.properties and BluetoothGattCharacteristic.PROPERTY_NOTIFY) == 0
            val value = if (indicate) BluetoothGattDescriptor.ENABLE_INDICATION_VALUE
                        else BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
            val ok = runCatching {
                if (Build.VERSION.SDK_INT >= 33) gatt.writeDescriptor(cccd, value) == BluetoothGatt.GATT_SUCCESS
                else {
                    @Suppress("DEPRECATION") cccd.value = value
                    @Suppress("DEPRECATION") gatt.writeDescriptor(cccd)
                }
            }.getOrDefault(false)
            if (!ok) {
                thread(name = "ble-cccd-next") { Thread.sleep(300); enableNextNotify(gatt) }
            } else {
                // قاطع أمان: CCCD علّق بدون رد 3 ثوانٍ = كمّل للتالي زي الفحص
                val token = ++descriptorToken
                thread(name = "ble-cccd-watch") {
                    Thread.sleep(3000)
                    if (!ready && token == descriptorToken) enableNextNotify(gatt)
                }
            }
        }
        override fun onDescriptorWrite(gatt: BluetoothGatt, descriptor: BluetoothGattDescriptor, status: Int) {
            ConnDiag.event("cccd_write", "char=${descriptor.characteristic.uuid} status=$status")
            descriptorToken++ // إلغاء قاطع الأمان
            enableNextNotify(gatt)
        }
        @Deprecated("deprecated in API 33")
        override fun onCharacteristicChanged(gatt: BluetoothGatt, ch: BluetoothGattCharacteristic) {
            @Suppress("DEPRECATION") onData(ch.value)
        }
        override fun onCharacteristicChanged(gatt: BluetoothGatt, ch: BluetoothGattCharacteristic, value: ByteArray) {
            onData(value)
        }
        private fun onData(bytes: ByteArray?) {
            if (bytes == null) return
            synchronized(lock) {
                buffer.append(String(bytes, Charsets.US_ASCII))
                lock.notifyAll()
            }
        }
    }

    // TRANSPORT_LE صريح: بدونها قد يحاول أندرويد GATT فوق الكلاسيك فيفشل/يعلّق
    // زي الفحص الناجح حرفيًا: connectGatt(this=النشاط نفسه, false, callback, TRANSPORT_LE)
    // لا applicationContext — بعض شاشات MTK تتصرف مختلف مع سياق التطبيق.
    private val gatt: BluetoothGatt =
        if (Build.VERSION.SDK_INT >= 23)
            device.connectGatt(context, false, callback, BluetoothDevice.TRANSPORT_LE)
        else device.connectGatt(context, false, callback)

    fun awaitReady(timeoutMs: Long) {
        val deadline = System.currentTimeMillis() + timeoutMs
        synchronized(lock) {
            while (!ready && failed == null && System.currentTimeMillis() < deadline) {
                // CCCDs لم تخلص خلال 8 ثوانٍ بعد اكتشاف الخدمات: جرّب رغم ذلك
                if (discoveredAt > 0 && writeChar != null &&
                    System.currentTimeMillis() - discoveredAt > 8000) ready = true
                else lock.wait(200)
            }
        }
        ConnDiag.event("ble_await_ready", "ready=$ready failed=$failed mtu=$mtu")
        if (!ready) { close(); throw java.io.IOException(failed ?: "BLE timeout — القطعة لم ترد") }
        ConnDiag.attemptStage("BLE_READY", "mtu=$mtu write=${writeChar?.uuid} notify=${notifyChar?.uuid}")
    }

    @Synchronized
    override fun send(cmd: String, timeoutMs: Long): String {
        val wc = writeChar ?: throw java.io.IOException("BLE not ready")
        if (failed != null) throw java.io.IOException(failed)
        // طلب سابق خلص بدون علامة الجاهزية: ردّه المتأخر ممكن يوصل هسي
        // ويتلخبط مع الطلب ده. صرّفه الأول: استنى العلامة أو هدوء قصير.
        if (needsDrain) {
            val drainDeadline = System.currentTimeMillis() + 250
            synchronized(lock) {
                while (!buffer.contains(">") && failed == null &&
                    System.currentTimeMillis() < drainDeadline) lock.wait(8)
            }
            needsDrain = false
        }
        synchronized(lock) { buffer.setLength(0) }
        val bytes = (cmd + "\r").toByteArray(Charsets.US_ASCII)
        val chunkSize = maxOf(20, mtu - 3)
        var off = 0
        while (off < bytes.size) {
            val chunk = bytes.copyOfRange(off, minOf(bytes.size, off + chunkSize))
            var ok = false
            for (tryNo in 0 until 6) {          // GATT busy: أعد المحاولة بدل الفشل الفوري
                ok = runCatching {
                    if (Build.VERSION.SDK_INT >= 33) {
                        val type = if ((wc.properties and BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE) != 0)
                            BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE
                        else BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
                        gatt.writeCharacteristic(wc, chunk, type) == BluetoothGatt.GATT_SUCCESS
                    } else {
                        @Suppress("DEPRECATION") wc.value = chunk
                        wc.writeType = if ((wc.properties and BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE) != 0)
                            BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE
                        else BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
                        @Suppress("DEPRECATION") gatt.writeCharacteristic(wc)
                    }
                }.getOrDefault(false)
                if (ok) break
                Thread.sleep(25)
            }
            if (!ok) { ConnDiag.event("ble_write_failed", "cmd=$cmd"); throw java.io.IOException("BLE write failed ($cmd)") }
            off += chunk.size
            if (off < bytes.size) Thread.sleep(30)
        }
        val deadline = System.currentTimeMillis() + timeoutMs
        synchronized(lock) {
            while (!buffer.contains(">") && failed == null && System.currentTimeMillis() < deadline) {
                lock.wait(8)
            }
            if (failed != null && buffer.isEmpty()) throw java.io.IOException(failed)
            if (!buffer.contains(">")) needsDrain = true
            return buffer.toString().replace(">", "").trim()
        }
    }

    override fun close() {
        // نفس ترتيب الفحص الناجح حرفيًا: disconnect ثم refresh ثم close
        runCatching { gatt.disconnect() }
        runCatching { gatt.javaClass.getMethod("refresh").invoke(gatt) }
        runCatching { gatt.close() }
    }
}

/**
 * محرك الاتصال بقطعة ELM327 (بلوتوث كلاسيك أو واي فاي) مع إعادة اتصال تلقائية.
 * كل قراءة تُمرَّر لمسجّل الرحلات TripRecorder.
 */
object ObdHub {
    @Volatile var state = PradoState(); private set
    @Volatile private var transport: ElmTransport? = null
    @Volatile private var running = false
    @Volatile private var generation = 0
    private var worker: Thread? = null
    var listener: ((PradoState) -> Unit)? = null
    @Volatile var connPhase: ConnPhase = ConnPhase.IDLE; private set
    @Volatile var connDetail: String = ""; private set
    @Volatile var connLog: List<ConnEvent> = emptyList(); private set
    var connListener: ((ConnPhase, String) -> Unit)? = null

    fun publishConn(phase: ConnPhase, detail: String = "") {
        // لا رسائل تقنية للمستخدم أبدًا (socket/read failed/GATT…)
        val clean = if (detail.contains("socket", true) || detail.contains("read failed", true) ||
                detail.contains("read ret", true) || detail.contains("rfcomm", true) ||
                detail.contains("classic", true) || detail.contains("GATT", true))
            if (S.arabic) "انقطع الاتصال — إعادة اتصال تلقائية…" else "Connection lost — reconnecting…"
        else detail
        // v32: حالة واحدة صادقة. فشل بحث قديم/متأخر لا يطغى أبدًا على
        // اتصال جارٍ أو ناجح أو انتظار تدوير؛ فشل الاتصال الحقيقي يمر
        // بـ RECONNECTING/DISCONNECTED، وFAILED للبحث/الصلاحيات فقط.
        if (phase == ConnPhase.FAILED && connPhase in setOf(
                ConnPhase.CONNECTING_ADAPTER, ConnPhase.ADAPTER_CONNECTED,
                ConnPhase.CONNECTING_ECU, ConnPhase.ECU_CONNECTED,
                ConnPhase.WAITING_IGNITION, ConnPhase.RECONNECTING)) return
        if (phase == connPhase && clean == connDetail) return
        val prev = connPhase
        connPhase = phase; connDetail = clean
        // أي تقدم/نجاح يمسح رسائل الفشل القديمة من السجل فورًا،
        // وبداية محاولة جديدة لا تحمل فشل المحاولة القبلها.
        connLog = when {
            phase == ConnPhase.ECU_CONNECTED || phase == ConnPhase.WAITING_IGNITION ->
                emptyList()
            phase == ConnPhase.SCANNING && prev != ConnPhase.SCANNING -> emptyList()
            phase == ConnPhase.CONNECTING_ADAPTER && prev == ConnPhase.FAILED -> emptyList()
            phase != ConnPhase.FAILED -> connLog.filter { it.phase != ConnPhase.FAILED }
            else -> connLog
        }
        if (clean.isNotBlank() && connLog.lastOrNull()?.detail != clean)
            connLog = (connLog + ConnEvent(phase, clean)).takeLast(30)
        connListener?.invoke(phase, clean)
    }
    fun clearConnLog() { connLog = emptyList() }

    private fun publish(s: PradoState) {
        state = s
        listener?.invoke(s)
    }

    fun stop(userInitiated: Boolean = false) {
        val wasActive = running || transport != null
        generation++   // أي عامل قديم يموت ولا ينافس اتصالًا جديدًا
        running = false
        transport?.close(); transport = null
        worker?.interrupt(); worker = null
        if (userInitiated) TripRecorder.finalizeCurrent() else TripRecorder.onDisconnected()
        publish(if (userInitiated) PradoState()
                else state.copy(statusCode = StatusCode.DISCONNECTED, connected = false))
        if (userInitiated || wasActive)
            publishConn(ConnPhase.DISCONNECTED, if (userInitiated) "قطع الاتصال يدويًا" else "")
    }

    /**
     * حلقة اتصال عامة فوق أي وسيلة نقل (واي فاي/بلوتوث/اختبار).
     * create يُستدعى عند كل محاولة، فإعادة الاتصال التلقائية تعمل بنفس المنطق.
     */
    fun connectWithTransport(label: String, create: () -> ElmTransport) {
        ConnDiag.transportType = label
        stop()
        running = true
        val gen = ++generation
        publish(state.copy(statusCode = StatusCode.CONNECTING_WIFI, connected = false, detail = label)); publishConn(ConnPhase.CONNECTING_ADAPTER, label)
        worker = thread(name = "benprado-conn") {
            var attempt = 0
            while (running && gen == generation) {
                ConnDiag.attemptStart(label, "generic transport")
                try {
                    val t = create()
                    attempt = 0
                    startPolling(t, gen)
                    ConnDiag.attemptEnd(true, "polling ended cleanly")
                } catch (e: Exception) {
                    ConnDiag.attemptEnd(false, e.message ?: e.javaClass.simpleName)
                    if (!running || gen != generation) break
                    attempt++
                    publish(state.copy(statusCode = StatusCode.RECONNECTING, connected = false, detail = label))
                    publishConn(ConnPhase.RECONNECTING,
                        if (S.arabic) "انقطع الاتصال — إعادة اتصال تلقائية…" else "Connection lost — reconnecting…")
                    if (!sleepQuiet(minOf(30000L, 3000L shl minOf(attempt - 1, 3)))) break
                }
            }
        }
    }

    /**
     * اتصال BLE GATT فقط — لا كلاسيك ولا اقتران أبدًا. مسار برنامج الفحص
     * الناجح على شاشة PRADO: اتصال مباشر بجهاز جديد من العنوان، بدون شرط
     * مسح قبل الاتصال (المسح المفلتر قبل كل محاولة في v22-v24 ممكن يمنع
     * الدخول نهائيًا لو القطعة ما أعلنت أو الشاشة رفضت الفلتر).
     * المسح مساعد بس بعد فشل مباشر، وما يمنع محاولة اتصال أبدًا.
     * إعادة محاولة سريعة أولًا 1.5/3/6 ثوانٍ زي الفحص، ثم تراجع أهدأ.
     */
    @SuppressLint("MissingPermission")
    fun connectBle(context: Context, device: BluetoothDevice) {
        ConnDiag.beginSession(context, "BLE GATT (TRANSPORT_LE, no classic, no pairing)")
        ConnDiag.setDevice(safeName(device), device.address, "", "")
        stop()
        running = true
        val gen = ++generation
        publish(state.copy(statusCode = StatusCode.CONNECTING_BT, connected = false,
            detail = "BLE ${safeName(device)}"))
        publishConn(ConnPhase.CONNECTING_ADAPTER,
            if (S.arabic) "جاري الاتصال بالقطعة…" else "Connecting to adapter…")
        val appCtx = context // النشاط نفسه زي الفحص الناجح، لا applicationContext
        val address = device.address
        worker = thread(name = "benprado-ble") {
            var failures = 0
            while (running && gen == generation) {
                val attemptStart = System.currentTimeMillis()
                ConnDiag.attemptStart("BLE GATT", "device=${safeName(device)} $address failuresBefore=$failures")
                try {
                    runCatching { BluetoothAdapter.getDefaultAdapter()?.cancelDiscovery() }
                    // بعد أول فشل: مسح قصير غير مفلتر يصحّي الشاشة/القطعة،
                    // لكن نتصل مباشرة سواء ظهرت في المسح أو ما ظهرت.
                    if (failures > 0) {
                        val scanned = scanForAdapter(address, 4000)
                        ConnDiag.event("ble_scan_assist", "found=${scanned != null} (scan never blocks direct connect)")
                        // تهدئة زي الفحص: وقف المسح/الاكتشاف ثم 800ms قبل GATT
                        runCatching { BluetoothAdapter.getDefaultAdapter()?.cancelDiscovery() }
                        Thread.sleep(800)
                    }
                    if (!running || gen != generation) break
                    val fresh = runCatching {
                        BluetoothAdapter.getDefaultAdapter()?.getRemoteDevice(address)
                    }.getOrNull() ?: device
                    publishConn(ConnPhase.CONNECTING_ADAPTER,
                        if (S.arabic) "جاري الاتصال بالقطعة…" else "Connecting to adapter…")
                    val t = BleElmTransport(appCtx, fresh) { detail ->
                        if (gen == generation) publishConn(ConnPhase.CONNECTING_ADAPTER, detail)
                    }
                    t.awaitReady(22000) // مهلة الفحص الناجح للمحاولة الواحدة
                    startPolling(t, gen)
                    ConnDiag.attemptEnd(true, "polling ended cleanly")
                } catch (e: Exception) {
                    val backoffPreview = when (if (System.currentTimeMillis() - attemptStart > 20000) 1 else failures + 1) {
                        1 -> 1500L; 2 -> 3000L; 3 -> 6000L; 4 -> 12000L; 5 -> 20000L; else -> 30000L
                    }
                    ConnDiag.attemptEnd(false, e.message ?: e.javaClass.simpleName, backoffPreview)
                    if (!running || gen != generation) break
                    // اتصال عاش 20 ثانية+ ثم فصل: نبدأ التراجع من الأول
                    failures = if (System.currentTimeMillis() - attemptStart > 20000) 1
                               else failures + 1
                    publish(state.copy(statusCode = StatusCode.RECONNECTING, connected = false,
                        detail = "BLE ${safeName(device)}"))
                    publishConn(ConnPhase.RECONNECTING,
                        if (S.arabic) "انقطع الاتصال — إعادة اتصال تلقائية…"
                        else "Connection lost — reconnecting…")
                    val backoff = when (failures) {
                        1 -> 1500L; 2 -> 3000L; 3 -> 6000L; 4 -> 12000L; 5 -> 20000L; else -> 30000L
                    }
                    if (!sleepQuiet(backoff)) break
                }
            }
        }
    }

    /** مسح BLE محدد بعنوان القطعة؛ يرجع الجهاز الحي أو null عند المهلة. */
    @SuppressLint("MissingPermission")
    private fun scanForAdapter(address: String, timeoutMs: Long): BluetoothDevice? {
        val scanner = runCatching {
            BluetoothAdapter.getDefaultAdapter()?.bluetoothLeScanner
        }.getOrNull() ?: return runCatching {
            BluetoothAdapter.getDefaultAdapter()?.getRemoteDevice(address)
        }.getOrNull()
        val latch = java.util.concurrent.CountDownLatch(1)
        val found = arrayOfNulls<BluetoothDevice>(1)
        val cb = object : ScanCallback() {
            override fun onScanResult(callbackType: Int, result: ScanResult) {
                if (result.device.address == address) {
                    found[0] = result.device; latch.countDown()
                }
            }
            override fun onScanFailed(errorCode: Int) { latch.countDown() }
        }
        val settings = ScanSettings.Builder()
            .setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY).build()
        // بدون فلتر عنوان: بعض الشاشات الصينية ترفض/تتجاهل المسح المفلتر
        val started = runCatching { scanner.startScan(null, settings, cb) }.isSuccess
        if (!started) return null
        try {
            latch.await(timeoutMs, java.util.concurrent.TimeUnit.MILLISECONDS)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        } finally {
            runCatching { scanner.stopScan(cb) }
        }
        return found[0]
    }

    private fun sleepQuiet(ms: Long): Boolean =
        try { Thread.sleep(ms); true } catch (_: InterruptedException) { false }

    @SuppressLint("MissingPermission")
    fun safeName(d: BluetoothDevice): String = runCatching { d.name }.getOrNull() ?: d.address

    /** إرسال مع تسجيل تشخيصي (تهيئة/بروتوكول فقط، لا قراءات المشي). */
    private fun diagSend(t: ElmTransport, cmd: String, timeoutMs: Long): String {
        val t0 = System.currentTimeMillis()
        return try {
            val r = t.send(cmd, timeoutMs)
            ConnDiag.at(cmd, r, System.currentTimeMillis() - t0)
            r
        } catch (e: Exception) {
            ConnDiag.at(cmd, "", System.currentTimeMillis() - t0, e.message ?: e.javaClass.simpleName)
            throw e
        }
    }

    private fun startPolling(t: ElmTransport, gen: Int) {
        transport = t
        try {
            publishConn(ConnPhase.CONNECTING_ADAPTER, "${t.name} — تهيئة ELM327 (ATZ)")
            // ATZ بصبر زي برنامج الفحص الناجح: إعادة إرسال بفواصل لحدي ~15 ثانية،
            // القطعة الكلون ممكن تتأخر أول مرة. الاتصال الناجح أهم من السرعة.
            var elmReply = ""
            for (delayMs in listOf(400L, 2100L, 2500L, 4000L, 5000L)) {
                if (!running || gen != generation) throw java.io.IOException("stopped")
                Thread.sleep(delayMs)
                elmReply = runCatching { diagSend(t, "ATZ", 2500) }.getOrDefault("")
                if (elmReply.contains("ELM", true) || elmReply.isNotBlank()) break
            }
            // معلومة بندر الحاسمة: بالسويتش بس بدون تدوير القطعة/الكمبيوتر
            // ساكتين، وبعد التدوير بيصل عادي. سكوت ECU ما سبب فصل BLE:
            // نبقى منتظرين بهدوء ونفحص ATZ كل 3 ثوانٍ لحدي ما يدور.
            while (elmReply.isBlank()) {
                if (!running || gen != generation) throw java.io.IOException("stopped")
                if (t.dead) throw java.io.IOException("BLE disconnected while waiting ignition")
                publish(state.copy(statusCode = StatusCode.WAITING_IGNITION, connected = false, detail = ""))
                publishConn(ConnPhase.WAITING_IGNITION,
                    if (S.arabic) "منتظر تدوير المحرك…" else "Waiting for engine start…")
                ConnDiag.attemptStage("WAITING_IGNITION", "adapter silent (switch only?), BLE kept open")
                Thread.sleep(3000)
                elmReply = runCatching { diagSend(t, "ATZ", 2500) }.getOrDefault("")
            }
            publishConn(ConnPhase.ADAPTER_CONNECTED,
                "${t.name}: " + elmReply.replace(Regex("\\s+"), " ").take(40))
            // إعدادات آمنة مجربة (v22/الفحص): ATH1 رؤوس شغالة، ATAT1 توقيت
            // تكيفي عادي، ATST32 انتظار 200ms. إعدادات v23 العدوانية
            // (ATH0/ATAT2/ATST0C=48ms) مشتبه فيها: انتظار 48ms ممكن يقتل
            // تفاوض البروتوكول (SEARCHING) مع الكلون قبل ما ECU يرد،
            // فما بيخش نهائيًا. السرعة بعد الاتصال بالتنعيم وجدولة خفيفة.
            listOf("ATE0", "ATL0", "ATS0", "ATH1", "ATAT1", "ATST32").forEach {
                runCatching { diagSend(t, it, 800) }
            }
            ConnDiag.attemptStage("ELM_INITIALIZED", elmReply.replace(Regex("\\s+"), " ").take(80))
            publishConn(ConnPhase.CONNECTING_ECU, "جاري الاتصال بكمبيوتر السيارة ECU…")
            var ecuOk = negotiateProtocol(t)
            var waitProbes = 0
            while (!ecuOk) {
                if (!running || gen != generation) throw java.io.IOException("stopped")
                if (t.dead) throw java.io.IOException("BLE disconnected while waiting ignition")
                publish(state.copy(statusCode = StatusCode.WAITING_IGNITION, connected = false, detail = ""))
                publishConn(ConnPhase.WAITING_IGNITION,
                    if (S.arabic) "منتظر تدوير المحرك…" else "Waiting for engine start…")
                ConnDiag.attemptStage("WAITING_IGNITION", "ECU silent (switch only?), BLE kept open, re-probing")
                Thread.sleep(1500)
                waitProbes++
                // v40: برادو بندر بروتوكوله ATSP3 = KWP 5-baud، وتهيئته
                // البطيئة بتاخد أكثر من مهلة الفحص القديمة 3.5 ثانية،
                // والقطعة بعد محاولات فاشلة والمحرك طافي ممكن تعلّق في
                // حالة بحث فاشلة فما ترد حتى بعد التدوير. العلاج: فحص
                // المحفوظ بمهلة صبورة 8 ثوانٍ، وكل 3 فحوصات فاشلة إعادة
                // تهيئة كاملة ATZ + الإعدادات + تفاوض كامل من جديد.
                if (waitProbes % 3 == 0) {
                    ConnDiag.event("waiting_reinit", "ATZ + settings + full negotiate after $waitProbes failed probes")
                    runCatching { diagSend(t, "ATZ", 2500) }
                    Thread.sleep(600)
                    listOf("ATE0", "ATL0", "ATS0", "ATH1", "ATAT1", "ATST32").forEach {
                        runCatching { diagSend(t, it, 800) }
                    }
                    ecuOk = negotiateProtocol(t)
                } else {
                    val probeProto = ConnDiag.savedProtocol.ifBlank { "6" }
                    runCatching { diagSend(t, "ATSP$probeProto", 1200) }
                    val probe = runCatching { diagSend(t, "0100", 8000) }.getOrDefault("")
                    if (parsePidLines(probe, "0100").isNotEmpty()) ecuOk = negotiateProtocol(t)
                }
            }
            publish(state.copy(statusCode = StatusCode.CONNECTED, detail = t.name, connected = true))
            ConnDiag.attemptEcuConnected(ExtraData.protocol)
            publishConn(ConnPhase.ECU_CONNECTED, "متصل بكمبيوتر السيارة — ${ExtraData.protocol}")
            // v23: لا اكتشاف/فحص شامل قبل العدادات (كان يحجب البداية ثواني).
            // الحساسات الإضافية تُكتشف تدريجيًا من الجدولة النادرة أثناء المشي.
            // ===== حلقة لحظية v31: قراية مفردة مثبتة فقط، بدون أي طلب مجمّع =====
            // تشخيص v30 على شاشة بندر (بلوتوث رابط، جهد 13.9 بس، والباقي صفر):
            // 1) الطلب المجمّع بخمسة PIDs: رد CAN المجمّع بيجي بصيغة
            //    41 0C .. 0D .. 05 .. 10 .. 11 .. بدون تكرار 41 قبل كل PID،
            //    ففكّاك parsePidLines البيدوّر على 410D/4105/4110/4111 ما بيلقى
            //    غير 410C، وكتير من الكلونات أصلا بترد NO DATA على خمسة PIDs.
            // 2) والأقتل: مهلات v30 (مجمّع 220ms، مفرد 180ms، ثانوي 150ms)
            //    أقصر من انتظار القطعة نفسه ATST32=200ms. التطبيق بيستسلم قبل
            //    علامة الجاهزية، والرد المتأخر بيتصرف/يتمسح في الطلب البعده،
            //    فكل رد بيضيع في دورة التصريف البعدها: انحراف دائم. ATRV محلي
            //    فوري من القطعة نفسها فهو الوحيد الاشتغل (13.9V في الصورة).
            // العلاج: PID واحد في كل طلب (المسار المثبت قبل v30)، ومهلة سقف
            // أرحم بكتير من ATST. المهلة ما بتأخر القراية الناجحة لأن send
            // بيرجع أول ما توصل علامة الجاهزية، هي بس بتمنع الاستسلام المبكر.
            var cycle = 0
            var extraIdx = 0
            var secondaryIdx = 0
            var lastSecondaryAt = 0L
            var lastExtraAt = 0L
            var lastOdoAt = System.currentTimeMillis() - 15000
            var odoIdx = 0
            val odoCodes = listOf("01A6", "0131", "0121")
            var deadCycles = 0
            var firstReadLogged = false
            var failStreak = 0
            val sup0 = ExtraData.supported
            val pool = ExtraPids.all.filter {
                it.code in ExtraData.responded || sup0 == null || sup0.contains(it.pidByte)
            }
            // MAF أولا (الاستهلاك)، ثم حرارة/دعسة/بنزين/تصحيح/جهد بالتناوب
            val secondary = listOf("0110", "0105", "0111", "012F", "0106", "0107", "ATRV")
            var altRpm = false
            ConnDiag.event("polling_mode",
                "v32 single-PID only, no grouped request; primary timeout 600ms, secondary 500ms (ceilings, prompt returns early)")
            while (running && gen == generation && transport === t) {
                if (t.dead) throw java.io.IOException("BLE disconnected")
                val cycleStartAt = System.currentTimeMillis()
                // --- أولوية قصوى: طلب مفرد واحد متناوب سرعة/دورات، نشر فوري ---
                var rpmRaw: Int? = null
                var speedRaw: Int? = null
                if (altRpm) {
                    rpmRaw = readPid(t, "010C", 600) { b -> (b[0] * 256 + b[1]) / 4 }
                } else {
                    speedRaw = readPid(t, "010D", 600) { b -> b[0] }
                }
                altRpm = !altRpm
                if (rpmRaw != null || speedRaw != null) {
                    failStreak = 0
                    if (!firstReadLogged) {
                        firstReadLogged = true
                        ConnDiag.event("first_single_read_ok",
                            "rpm=$rpmRaw speed=$speedRaw after ${System.currentTimeMillis() - cycleStartAt}ms")
                    }
                } else if (++failStreak == 10 || failStreak == 50) {
                    ConnDiag.event("single_read_fail_streak",
                        "streak=$failStreak (ECU silent or adapter busy; BLE kept open)")
                }
                if (rpmRaw == null && speedRaw == null) {
                    // محرك طفي/سويتش بس: ECU ساكت ما يعني فصل BLE.
                    // ننتظر بهدوء ونكمل أول ما يرد، بدون حلقة فصل/إعادة ربط.
                    if (++deadCycles >= 8) {
                        // الحالة الرئيسية والنافذة يتبدلوا في نفس اللحظة
                        publish(state.copy(statusCode = StatusCode.WAITING_IGNITION,
                            connected = false, detail = ""))
                        publishConn(ConnPhase.WAITING_IGNITION,
                            if (S.arabic) "منتظر تدوير المحرك…" else "Waiting for engine start…")
                        ConnDiag.attemptStage("WAITING_IGNITION", "readings silent, BLE kept open")
                        // v40: سكوت طويل جدًا ممكن يعني القطعة علّقت في
                        // حالة KWP فاشلة وما حترد حتى بعد التدوير. بعد
                        // ~دقيقة سكوت نعيد الاتصال من الصفر (ATZ + تفاوض)
                        // بدل الانتظار للأبد.
                        if (deadCycles >= 60) throw java.io.IOException(
                            "ECU silent too long — full reconnect to re-init adapter")
                        Thread.sleep(1000)
                    }
                } else {
                    if (deadCycles >= 8) publishConn(ConnPhase.ECU_CONNECTED,
                        if (S.arabic) "متصل بكمبيوتر السيارة" else "ECU connected")
                    deadCycles = 0
                }
                val waiting = deadCycles >= 8
                var next = state.copy(
                    statusCode = if (waiting) StatusCode.WAITING_IGNITION else StatusCode.CONNECTED,
                    detail = if (waiting) "" else t.name, connected = !waiting,
                    rpm = rpmRaw ?: state.rpm, speed = speedRaw ?: state.speed
                )
                publish(next)                 // رسم فوري بأحدث قيمة، بدون تكديس
                // التسجيل من الردود الطازجة فقط: شريط السرعة ممكن يتحرك
                // بالعرض، لكن عينة بقيم قديمة وقت سكوت ECU كانت بتعمل
                // رحلة وهمية صفرية بعد قفل السويتش وتخفي الرحلة الحقيقية.
                if (rpmRaw != null || speedRaw != null) TripRecorder.onSample(next)
                else TripRecorder.onReadingsSilent()

                // --- قيمة ثانوية واحدة كل ثانية فقط، وبينها دورات سرعة كثيرة ---
                if (System.currentTimeMillis() - lastSecondaryAt >= 700) {
                    lastSecondaryAt = System.currentTimeMillis()
                    when (val code = secondary[secondaryIdx++ % secondary.size]) {
                    "0105" -> readPid(t, code, 500) { b -> b[0] - 40 }?.let { next = next.copy(coolant = it) }
                    "0110" -> readPid(t, code, 500) { b -> (b[0] * 256.0 + b[1]) / 100.0 }?.let { next = next.copy(maf = it) }
                    "0106" -> readPid(t, code, 500) { b -> (b[0] - 128) * 100.0 / 128.0 }?.let { next = next.copy(stft = it) }
                    "0107" -> readPid(t, code, 500) { b -> (b[0] - 128) * 100.0 / 128.0 }?.let { next = next.copy(ltft = it) }
                    "0111" -> readPid(t, code, 500) { b -> b[0] * 100.0 / 255.0 }?.let { next = next.copy(throttle = it) }
                    "012F" -> readPid(t, code, 500) { b -> b[0] * 100.0 / 255.0 }?.let { v -> ExtraData.values = ExtraData.values + ("012F" to v); if ("012F" !in ExtraData.responded) ExtraData.responded = ExtraData.responded + "012F" }
                    "ATRV" -> runCatching {
                        t.send("ATRV", 400).replace(Regex("[^0-9.]"), "").takeIf { it.isNotEmpty() }?.plus("V")
                    }.getOrNull()?.let { next = next.copy(voltage = it) }
                    }
                    if (next != state) publish(next)
                }

                // --- حساس إضافي واحد كل 3 ثوانٍ (لا يحجب العدادات) ---
                if (pool.isNotEmpty() && System.currentTimeMillis() - lastExtraAt >= 6000) {
                    lastExtraAt = System.currentTimeMillis()
                    val def = pool[extraIdx % pool.size]; extraIdx++
                    val v = readPid(t, def.code, 500) { b -> def.decode(b) }
                    if (v != null && v.isFinite()) {
                        ExtraData.values = ExtraData.values + (def.code to v)
                        if (def.code !in ExtraData.responded) ExtraData.responded = ExtraData.responded + def.code
                    }
                }
                // عدادات مسافة قراية فقط، واحد كل 20 ثانية بالتناوب:
                // 01A6 عداد قياسي (أحدث)، 0131 من مسح الأعطال، 0121 لمبة شغالة.
                // ما في PID تويوتا معروف موثوق لعداد/Trip A/B في برادو 2006،
                // فما نخترع DID؛ دول + العداد الداخلي وكشف الفجوة البديل.
                if (System.currentTimeMillis() - lastOdoAt >= 10000) {
                    lastOdoAt = System.currentTimeMillis()
                    val code = odoCodes[odoIdx++ % odoCodes.size]
                    ExtraData.odoProbed = true
                    val v = readPid(t, code, 700) { b ->
                        when (code) {
                            "01A6" -> if (b.size >= 4)
                                (b[0] * 16777216.0 + b[1] * 65536.0 + b[2] * 256.0 + b[3]) / 10.0
                                else Double.NaN
                            else -> if (b.size >= 2) (b[0] * 256 + b[1]).toDouble() else Double.NaN
                        }
                    }
                    if (v != null && v.isFinite() && v >= 0) {
                        when (code) {
                            "01A6" -> if (v > 0 && v < 2_000_000) ExtraData.odometerKm = v
                            "0131" -> ExtraData.distSinceClearKm = v
                            "0121" -> ExtraData.distMilKm = v
                        }
                        ExtraData.values = ExtraData.values + (code to v)
                        if (code !in ExtraData.responded)
                            ExtraData.responded = ExtraData.responded + code
                    }
                }
                // فحص الأعطال DTC يدوي فقط لما بندر يدوس فحص في الضبط
                // (refreshDtcs) — ما في أي فحص دوري/تلقائي في الخلفية.
                // لا فحص ATF دوري أثناء المشي (كان يحجب ثواني بتغيير الهيدر)
                cycle++
                // بندر: رجّع السرعات القديمة السمحه ~90ms للسرعة والدورات،
                // طالما الاتصال ثابت وانتظار السويتش ما بيتكسر. لو الطلب
                // نفسه أخد أطول، ما في نوم إضافي فوقه.
                val remainMs = 60L - (System.currentTimeMillis() - cycleStartAt)
                if (remainMs > 0) Thread.sleep(remainMs)
            }
        } catch (e: Exception) {
            // فصل أثناء المشوار: الرحلة محفوظة ومفتوحة وتكمل بعد إعادة الربط
            TripRecorder.onDisconnected()
            if (running && gen == generation) {
                publish(state.copy(statusCode = StatusCode.RECONNECTING, connected = false, detail = t.name))
                publishConn(ConnPhase.RECONNECTING,
                    if (S.arabic) "انقطع الاتصال — إعادة اتصال تلقائية…"
                    else "Connection lost — reconnecting…")
            }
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

    /**
     * تجربة البروتوكولات بالترتيب حتى يرد كمبيوتر العربية على 0100:
     * تلقائي، ثم CAN بأنواعه، ثم ISO 9141 / KWP (شائعة في برادو 2006 الخليجي)،
     * ثم J1850. Car Scanner يجربها كلها — وهذا سبب أنه يجيب حساسات أكثر.
     */
    private fun negotiateProtocol(t: ElmTransport): Boolean {
        // ملف Toyota OBD-II/EOBD 2006-2009: CAN 11/500 افتراضيًا ثم البدائل
        // كل تجربة تتسجل بالترتيب في التقرير: ATSP ورده + فحص 0100 ورده.
        // برادو 2006 غالبًا CAN 11/500 = بروتوكول 6. الترتيب: المحفوظ الناجح
        // أولًا مباشرة، وإلا 6 ثم 7،8،9،3،4،5، والباقي (0 تلقائي،1،2,A,B,C) أخيرًا.
        val saved = ConnDiag.savedProtocol
        val protos = (listOf(saved, "6", "7", "8", "9", "3", "4", "5", "0", "1", "2", "A", "B", "C")
            .filter { it.isNotBlank() }).distinct()
        ConnDiag.event("protocol_order",
            "saved=${if (saved.isBlank()) "none" else "ATSP$saved"} order=" +
            protos.joinToString(",") { "ATSP$it" })
        for (proto in protos) {
            if (!running) return false
            val trialStart = System.currentTimeMillis()
            publishConn(ConnPhase.CONNECTING_ECU, "تجربة بروتوكول ATSP$proto…")
            ConnDiag.attemptStage("TRYING_PROTOCOL", "ATSP$proto")
            val atspReply = runCatching { diagSend(t, "ATSP$proto", 1500) }.getOrDefault("")
            Thread.sleep(150)
            // SEARCHING البروتوكول بياخد ثواني مع الكلون — مهلة صبورة
            val timeout = if (proto in listOf("0", "3", "4", "5")) 6000L else 3500L
            val probeRaw = runCatching { diagSend(t, "0100", timeout) }.getOrDefault("")
            val bytes = if (probeRaw.contains("UNABLE", true) || probeRaw.contains("ERROR", true))
                emptyList() else parsePidLines(probeRaw, "0100")
            ConnDiag.protocolTrial(proto, atspReply, probeRaw, bytes.isNotEmpty(),
                System.currentTimeMillis() - trialStart)
            if (bytes.isNotEmpty()) {
                val atdp = runCatching {
                    diagSend(t, "ATDP", 1000).replace(Regex("\\s+"), " ").trim()
                }.getOrDefault("ATSP$proto")
                val atdpn = runCatching {
                    diagSend(t, "ATDPN", 1000).replace(Regex("\\s+"), " ").trim()
                }.getOrDefault("")
                ExtraData.protocol = atdp
                ConnDiag.setProtocol(atdp, atdpn)
                ConnDiag.saveSuccessfulProtocol(proto)
                ConnDiag.event("protocol_negotiated", "via=ATSP$proto ATDP=$atdp ATDPN=$atdpn")
                return true
            }
        }
        runCatching { diagSend(t, "ATSP0", 1500) }
        val atdp = runCatching { diagSend(t, "ATDP", 1000).trim() }.getOrDefault("")
        val atdpn = runCatching { diagSend(t, "ATDPN", 1000).trim() }.getOrDefault("")
        ConnDiag.setProtocol(atdp, atdpn)
        ExtraData.protocol = "AUTO (no ECU reply yet)"
        return false
    }

    /**
     * اكتشاف PIDs المدعومة من كل ECUs (رؤوس متعددة ATH1) وكل النطاقات
     * 0100..01C0 بدون توقف مبكر — وحدة قد تعلن ما لا تعلنه أخرى.
     */
    private fun discoverSupported(t: ElmTransport) {
        val found = mutableSetOf<Int>()
        var base = 0x00
        while (base <= 0xC0) {
            if (!running) return
            val code = "01%02X".format(base)
            for (bytes in readPidRawAll(t, code, 1000)) {
                if (bytes.size < 4) continue
                for (i in 0 until 32) {
                    if (bytes[i / 8] and (0x80 shr (i % 8)) != 0) found.add(base + i + 1)
                }
            }
            base += 0x20
        }
        ExtraData.supported = if (found.isEmpty()) null else found
    }

    /**
     * فحص فعلي: جرّب قراءة كل حساس مهم مرة واحدة واعرض ما يرد،
     * حتى لو لم يُعلن في بتات الدعم (كثير من تويوتا ترد بدون إعلان).
     * سبب عدم الرد يُحفظ بدقة لعرضه بدل «غير مدعوم» العامة.
     */
    private fun probeAllPids(t: ElmTransport) {
        val vals = ExtraData.values.toMutableMap()
        val resp = mutableSetOf<String>()
        val reasons = mutableMapOf<String, String>()
        for (def in ExtraPids.all) {
            if (!running) return
            val raw = runCatching { t.send(def.code, 260) }.getOrNull().orEmpty()
            val bytes = parsePidLines(raw, def.code).firstOrNull()
            val v = bytes?.let { runCatching { def.decode(it) }.getOrNull() }
            if (v != null) { vals[def.code] = v; resp.add(def.code) }
            else reasons[def.code] = when {
                raw.contains("NO DATA", true) -> "NO_DATA"
                raw.contains("UNABLE", true) -> "UNABLE"
                raw.contains("ERROR", true) || raw.contains("STOPPED", true) -> "ERROR"
                raw.isBlank() -> "NO_RESPONSE"
                else -> "NO_VALID_REPLY"
            }
        }
        ExtraData.values = vals; ExtraData.responded = resp
        ExtraData.reasons = reasons; ExtraData.probed = true
    }

    /** فك كل سطور الرد (ECU لكل سطر مع ATH1) وإرجاع بايتات كل رد صالح. */
    private fun parsePidLines(raw: String, pid: String): List<List<Int>> {
        if (raw.contains("NO DATA", true) && !raw.contains("41", true)) return emptyList()
        val marker = "41" + pid.removePrefix("01")
        val out = mutableListOf<List<Int>>()
        for (line in raw.lines()) {
            val hex = line.uppercase().replace(Regex("[^0-9A-F]"), "")
            val idx = hex.indexOf(marker)
            if (idx < 0) continue
            val bytes = hex.substring(idx + marker.length).chunked(2)
                .mapNotNull { if (it.length == 2) it.toIntOrNull(16) else null }
            if (bytes.isNotEmpty()) out.add(bytes)
        }
        return out
    }

    private fun readPidRawAll(t: ElmTransport, pid: String, timeoutMs: Long = 2500): List<List<Int>> {
        val raw = runCatching { t.send(pid, timeoutMs) }.getOrNull() ?: return emptyList()
        if (raw.contains("UNABLE", true) || raw.contains("ERROR", true)) return emptyList()
        return parsePidLines(raw, pid)
    }

    /**
     * حرارة زيت الجير ATF — تجريبي غير مؤكد في برادو 2006.
     * مصادر تويوتا/Torque تذكر Mode 21 PID D9 عبر هيدر 7E1 (وحدة الجير).
     * إن لم ترد العربية ببيانات معقولة نعرض «غير مدعوم» ولا نخترع رقمًا.
     */
    private fun readToyotaAtf(t: ElmTransport) {
        // محاولات تويوتا المعروفة: 21D9 و2182 على رؤوس الجير/المحرك 7E1/7E0/7E2
        val attempts = listOf(
            "7E1" to "21D9", "7E0" to "21D9", "7E2" to "21D9",
            "7E1" to "2182", "7E0" to "2182"
        )
        try {
            for ((header, cmd) in attempts) {
                t.send("ATSH$header", 800); Thread.sleep(60)
                val raw = t.send(cmd, 900)
                ExtraData.atfRaw = "$header $cmd: " + raw.replace(Regex("\\s+"), " ").take(60)
                val hex = raw.uppercase().replace(Regex("[^0-9A-F]"), "")
                val marker = "61" + cmd.substring(2)
                val idx = hex.indexOf(marker)
                if (idx < 0) continue
                val bytes = hex.substring(idx + marker.length).chunked(2)
                    .mapNotNull { if (it.length == 2) it.toIntOrNull(16) else null }
                val est = bytes.firstOrNull()?.minus(40)?.toDouble()
                if (est != null && est in -20.0..160.0) { ExtraData.atfTempC = est; return }
            }
            ExtraData.atfTempC = null
        } finally {
            runCatching { t.send("ATSH7DF", 800) }
            Thread.sleep(60)
        }
    }

    private fun <T> readPid(t: ElmTransport, pid: String, timeoutMs: Long = 2500, decode: (List<Int>) -> T): T? {
        val raw = runCatching { t.send(pid, timeoutMs) }.getOrNull() ?: return null
        if (raw.contains("UNABLE", true) || raw.contains("ERROR", true)) return null
        val bytes = parsePidLines(raw, pid).firstOrNull() ?: return null
        return runCatching { decode(bytes) }.getOrNull()
    }

    private fun readDtcs(t: ElmTransport): List<String> {
        val raw = t.send("03")
        if (raw.contains("NO DATA", true)) return emptyList()
        val hex = raw.uppercase().replace(Regex("[^0-9A-F]"), "")
        val idx = hex.indexOf("43")
        if (idx < 0) return emptyList()
        var payload = hex.substring(idx + 2)
        // بروتوكول CAN (ISO 15765): بعد 43 يأتي بايت عدد الأكواد ثم الأكواد.
        // إن طابق العدد طول الباقي تمامًا نتخطاه، وإلا فهو أول كود (K-line).
        if (payload.length >= 2) {
            val count = payload.substring(0, 2).toIntOrNull(16)
            if (count != null && count in 1..20 && payload.length - 2 == count * 4) {
                payload = payload.substring(2)
            }
        }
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
