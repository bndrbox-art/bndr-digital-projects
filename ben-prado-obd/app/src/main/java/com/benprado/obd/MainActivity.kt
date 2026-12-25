package com.benprado.obd

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.app.AlertDialog
import android.bluetooth.BluetoothAdapter
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.EditText
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class MainActivity : Activity() {
    private lateinit var dashboard: DashboardView
    private lateinit var statusView: TextView
    private lateinit var titleView: TextView
    private lateinit var subtitleView: TextView
    private lateinit var favoritesView: TextView
    private val buttons = mutableListOf<Pair<Button, () -> String>>()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        try {
            val prefs = getSharedPreferences("benprado", MODE_PRIVATE)
            S.arabic = prefs.getBoolean("arabic", true)
            TripRecorder.init(this)
            buildUi()
            dashboard.mode = if (prefs.getBoolean("sport", false)) DriveMode.SPORT else DriveMode.NORMAL
        } catch (t: Throwable) {
            showFallback(t)
        }
    }

    private fun showFallback(t: Throwable) {
        runCatching {
            val tv = TextView(this).apply {
                text = "بن برادو / Ben Prado\n\n${t.javaClass.simpleName}: ${t.message}"
                setTextColor(Color.WHITE); textSize = 18f; gravity = Gravity.CENTER
                setPadding(dp(24), dp(24), dp(24), dp(24))
                setBackgroundColor(0xFF072B52.toInt())
            }
            setContentView(tv)
        }
    }

    private fun buildUi() {
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(0xFF010711.toInt())
        }
        val header = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(10), dp(16), dp(4))
        }
        titleView = TextView(this).apply {
            setTextColor(Color.WHITE); textSize = 20f
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
        }
        subtitleView = TextView(this).apply { setTextColor(0xFF93C5FD.toInt()); textSize = 12f }
        statusView = TextView(this).apply { setTextColor(0xFF00D4FF.toInt()); textSize = 14f }
        favoritesView = TextView(this).apply { setTextColor(0xFFFACC15.toInt()); textSize = 14f }
        header.addView(titleView); header.addView(subtitleView); header.addView(statusView); header.addView(favoritesView)
        root.addView(header)

        dashboard = DashboardView(this)
        root.addView(dashboard, LinearLayout.LayoutParams(-1, 0, 1f))

        val bar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(dp(8), dp(8), dp(8), dp(10))
            gravity = Gravity.CENTER
        }
        fun addBtn(label: () -> String, onClick: () -> Unit) {
            val b = actionButton(onClick)
            buttons.add(b to label)
            bar.addView(b)
        }
        addBtn({ "🔵 " + S.bluetooth }) { chooseBluetoothDevice() }
        addBtn({ "📶 " + S.wifi }) { connectWifiDialog() }
        addBtn({ "🎛 " + S.mode }) { chooseMode() }
        addBtn({ "🧭 " + if (S.arabic) "الرحلات" else "Trips" }) { showTrips() }
        addBtn({ "🤖 " + if (S.arabic) "حلّل بالذكاء الاصطناعي" else "AI analysis" }) { shareLatestTrip() }
        addBtn({ "📊 " + if (S.arabic) "كل البيانات" else "All data" }) { showAllData() }
        addBtn({ "⚠ " + S.dtcs }) { showDtcs() }
        addBtn({ "🧹 " + S.clearDtcs }) { confirmClear() }
        addBtn({ "🚪 " + if (S.arabic) "الأبواب" else "Doors" }) { dashboard.doorsOpen = !dashboard.doorsOpen }
        addBtn({ "⚠ " + if (S.arabic) "هزرد" else "Hazard" }) { dashboard.hazard = !dashboard.hazard }
        addBtn({ "💡 " + if (S.arabic) "الأنوار" else "Lights" }) { dashboard.lights = !dashboard.lights }
        addBtn({ "🌐 " + S.language }) { toggleLanguage(root) }
        addBtn({ "⏹ " + S.disconnect }) { ObdHub.stop() }
        root.addView(HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            addView(bar)
        })

        setContentView(root)
        applyLanguage(root)

        ObdHub.listener = { s ->
            runOnUiThread {
                runCatching {
                    dashboard.state = s
                    statusView.text = S.statusText(s)
                    statusView.setTextColor(if (s.connected) 0xFF22C55E.toInt() else 0xFF00D4FF.toInt())
                    updateFavorites()
                }
            }
        }
        root.post { runCatching { requestNeededPermissions() } }
    }

    override fun onDestroy() {
        ObdHub.listener = null
        super.onDestroy()
    }

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    private fun actionButton(onClick: () -> Unit): Button = Button(this).apply {
        setTextColor(Color.WHITE); textSize = 15f; isAllCaps = false
        background = GradientDrawable().apply {
            cornerRadius = dp(12).toFloat()
            setColor(0xFF0B2A4A.toInt())
            setStroke(dp(1), 0xFF00D4FF.toInt())
        }
        val lp = LinearLayout.LayoutParams(-2, dp(54))
        lp.marginEnd = dp(8)
        layoutParams = lp
        setPadding(dp(16), 0, dp(16), 0)
        setOnClickListener { onClick() }
    }

    private fun applyLanguage(root: View) {
        root.layoutDirection = if (S.arabic) View.LAYOUT_DIRECTION_RTL else View.LAYOUT_DIRECTION_LTR
        titleView.text = S.appTitle
        subtitleView.text = S.subtitle + "  •  " + S.connectHint
        statusView.text = S.statusText(ObdHub.state)
        buttons.forEach { (b, label) -> b.text = label() }
        dashboard.invalidate()
    }

    private fun toggleLanguage(root: View) {
        S.arabic = !S.arabic
        getSharedPreferences("benprado", MODE_PRIVATE).edit().putBoolean("arabic", S.arabic).apply()
        applyLanguage(root)
    }

    private fun requestNeededPermissions() {
        val perms = mutableListOf<String>()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            perms += Manifest.permission.BLUETOOTH_CONNECT
            perms += Manifest.permission.BLUETOOTH_SCAN
        } else {
            perms += Manifest.permission.ACCESS_FINE_LOCATION
        }
        val missing = perms.filter { checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED }
        if (missing.isNotEmpty()) requestPermissions(missing.toTypedArray(), 1)
    }

    @SuppressLint("MissingPermission")
    private fun chooseBluetoothDevice() {
        requestNeededPermissions()
        val adapter = BluetoothAdapter.getDefaultAdapter()
        if (adapter == null) { toast(S.noBt); return }
        if (!adapter.isEnabled) { toast(S.btOff); return }
        val bonded = runCatching { adapter.bondedDevices?.toList() }.getOrNull().orEmpty()
        if (bonded.isEmpty()) {
            AlertDialog.Builder(this).setTitle(S.noBondedTitle).setMessage(S.noBondedMsg)
                .setPositiveButton(S.ok, null).show()
            return
        }
        val sorted = bonded.sortedByDescending {
            val n = ObdHub.safeName(it).uppercase()
            n.contains("OBD") || n.contains("ELM") || n.contains("V-LINK") || n.contains("KONNWEI")
        }
        val names = sorted.map { "${ObdHub.safeName(it)}\n${it.address}" }.toTypedArray()
        AlertDialog.Builder(this).setTitle(S.chooseBt)
            .setItems(names) { _, which -> ObdHub.connectBluetooth(sorted[which]) }
            .setNegativeButton(S.cancel, null).show()
    }

    private fun connectWifiDialog() {
        val input = EditText(this).apply {
            setText("192.168.0.10:35000"); hint = "IP:Port"; setSingleLine(true)
        }
        AlertDialog.Builder(this).setTitle(S.wifiTitle).setMessage(S.wifiMsg).setView(input)
            .setPositiveButton(S.connect) { _, _ ->
                val parts = input.text.toString().trim().split(":")
                val host = parts.getOrNull(0)?.ifBlank { "192.168.0.10" } ?: "192.168.0.10"
                val port = parts.getOrNull(1)?.toIntOrNull() ?: 35000
                ObdHub.connectWifi(host, port)
            }
            .setNegativeButton(S.cancel, null).show()
    }

    private fun chooseMode() {
        val labels = arrayOf(S.normalMode, S.sportMode)
        AlertDialog.Builder(this).setTitle(S.chooseMode)
            .setItems(labels) { _, which ->
                dashboard.mode = if (which == 1) DriveMode.SPORT else DriveMode.NORMAL
                getSharedPreferences("benprado", MODE_PRIVATE).edit()
                    .putBoolean("sport", which == 1).apply()
            }.show()
    }

    // ---------- الرحلات والتحليل ----------

    private fun tripSummaryLine(trip: Trip): String {
        val fmt = SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.US)
        val dur = "${trip.durationSec / 3600}h ${(trip.durationSec % 3600) / 60}m"
        return if (S.arabic)
            "${fmt.format(Date(trip.startMs))} • $dur • ${"%.1f".format(trip.distanceKm)} كم • قصوى ${trip.maxSpeed} • تدوير ${trip.starts}"
        else
            "${fmt.format(Date(trip.startMs))} • $dur • ${"%.1f".format(trip.distanceKm)} km • max ${trip.maxSpeed} • starts ${trip.starts}"
    }

    private fun showTrips() {
        val trips = TripRecorder.listTrips().toMutableList()
        TripRecorder.current?.let { if (trips.none { t -> t.id == it.id }) trips.add(0, it) }
        if (trips.isEmpty()) {
            AlertDialog.Builder(this)
                .setTitle(if (S.arabic) "سجل الرحلات" else "Trip log")
                .setMessage(if (S.arabic)
                    "لا رحلات مسجلة بعد. اتصل بالقطعة وسُق، وسيُسجَّل كل شيء تلقائيًا: منحنيات، مدة، مسافة، مرات تدوير، دعس بنزين."
                else
                    "No trips yet. Connect the adapter and drive — curves, duration, distance, starts and throttle are recorded automatically.")
                .setPositiveButton(S.ok, null).show()
            return
        }
        AlertDialog.Builder(this)
            .setTitle(if (S.arabic) "سجل الرحلات" else "Trip log")
            .setItems(trips.map { tripSummaryLine(it) }.toTypedArray()) { _, which -> showTripDetail(trips[which]) }
            .setNegativeButton(S.cancel, null).show()
    }

    private fun showTripDetail(trip: Trip) {
        val ar = S.arabic
        val msg = StringBuilder()
        msg.appendLine(tripSummaryLine(trip))
        msg.appendLine(if (ar) "سرعة متوسطة ${"%.0f".format(trip.avgSpeed)} كم/س • RPM أقصى ${trip.maxRpm} • حرارة قصوى ${trip.maxCoolant}°"
            else "Avg speed ${"%.0f".format(trip.avgSpeed)} km/h • Max RPM ${trip.maxRpm} • Max coolant ${trip.maxCoolant}°C")
        msg.appendLine(if (ar) "دعس قوي ${trip.heavyThrottleSec} ث • RPM عالٍ ${trip.highRpmSec} ث • عيّنات منحنى ${trip.samples.size}"
            else "Heavy throttle ${trip.heavyThrottleSec}s • High RPM ${trip.highRpmSec}s • Curve samples ${trip.samples.size}")
        msg.appendLine()
        msg.appendLine(if (ar) "التحليل المحلي:" else "Local analysis:")
        TripAnalysis.localFindings(trip).forEach { msg.appendLine("• $it") }
        AlertDialog.Builder(this)
            .setTitle(if (ar) "تفاصيل الرحلة" else "Trip details")
            .setMessage(msg.toString())
            .setPositiveButton(if (ar) "🤖 حلّل بالذكاء الاصطناعي (مشاركة)" else "🤖 AI analysis (share)") { _, _ -> shareTrip(trip) }
            .setNegativeButton(S.cancel, null).show()
    }

    private fun shareLatestTrip() {
        val trip = TripRecorder.current ?: TripRecorder.listTrips().firstOrNull()
        if (trip == null) {
            toast(if (S.arabic) "لا رحلة بعد — اتصل بالقطعة وسُق أولًا" else "No trip yet — connect and drive first")
            return
        }
        shareTrip(trip)
    }

    private fun shareTrip(trip: Trip) {
        val report = TripAnalysis.shareReport(trip)
        val intent = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_SUBJECT, if (S.arabic) "تقرير رحلة بن برادو" else "Ben Prado trip report")
            putExtra(Intent.EXTRA_TEXT, report)
        }
        startActivity(Intent.createChooser(intent,
            if (S.arabic) "ابعت التقرير لـ Muse يحلله" else "Send the report to Muse for analysis"))
    }

    // ---------- كل البيانات والمفضلة ----------

    private fun favoriteCodes(): MutableSet<String> =
        getSharedPreferences("benprado", MODE_PRIVATE).getStringSet("favorites", emptySet())!!.toMutableSet()

    private fun updateFavorites() {
        val favs = favoriteCodes().mapNotNull { ExtraPids.byCode(it) }
        favoritesView.text = if (favs.isEmpty()) "" else
            "⭐ " + favs.joinToString("   •   ") { "${it.label}: ${ExtraData.displayValue(it)}" }
    }

    private fun showAllData() {
        val ar = S.arabic
        val favs = favoriteCodes()
        val items = ExtraPids.all.map { def ->
            val star = if (def.code in favs) "⭐ " else ""
            "$star${def.label} (${def.code})\n${ExtraData.displayValue(def)}"
        }.toMutableList()
        val atf = ExtraData.atfTempC
        items.add(
            (if (ar) "حرارة زيت الجير ATF (تجريبي غير مؤكد) (21D9)\n" else "ATF temp (experimental, unconfirmed) (21D9)\n") +
                if (atf != null) "%.0f °C".format(atf)
                else if (ar) "غير مدعوم في عربيتك" else "Not supported on your car"
        )
        AlertDialog.Builder(this)
            .setTitle(if (ar) "كل البيانات — اضغط لتثبيت/إلغاء المفضلة ⭐" else "All data — tap to pin/unpin favorite ⭐")
            .setItems(items.toTypedArray()) { _, which ->
                if (which < ExtraPids.all.size) {
                    val code = ExtraPids.all[which].code
                    val set = favoriteCodes()
                    if (code in set) set.remove(code) else set.add(code)
                    getSharedPreferences("benprado", MODE_PRIVATE).edit().putStringSet("favorites", set).apply()
                    updateFavorites()
                    showAllData()
                }
            }
            .setNegativeButton(S.cancel, null).show()
    }

    // ---------- الأعطال ----------

    private fun showDtcs() {
        ObdHub.refreshDtcs { dtcs ->
            runOnUiThread {
                val msg = when {
                    !ObdHub.state.connected -> S.notConnectedMsg
                    dtcs.isEmpty() -> S.noStoredCodes
                    else -> dtcs.joinToString("\n\n") { "$it — ${dtcDescription(it)}" }
                }
                AlertDialog.Builder(this).setTitle(S.dtcTitle).setMessage(msg)
                    .setPositiveButton(S.ok, null).show()
            }
        }
    }

    private fun confirmClear() {
        AlertDialog.Builder(this).setTitle(S.clearTitle).setMessage(S.clearMsg)
            .setPositiveButton(S.clearYes) { _, _ ->
                ObdHub.clearCodes { ok ->
                    runOnUiThread {
                        toast(if (ok) (if (S.arabic) "تم إرسال أمر المسح" else "Clear command sent")
                              else S.notConnectedMsg)
                    }
                }
            }
            .setNegativeButton(S.cancel, null).show()
    }

    private fun toast(msg: String) = Toast.makeText(this, msg, Toast.LENGTH_LONG).show()
}
