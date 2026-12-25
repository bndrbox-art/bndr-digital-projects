package com.benprado.obd

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.app.AlertDialog
import android.bluetooth.BluetoothAdapter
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

class MainActivity : Activity() {
    private lateinit var dashboard: DashboardView
    private lateinit var statusView: TextView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // أول شاشة يجب أن تظهر فورًا مهما حدث: أي استثناء يعرض واجهة بديلة
        // مرئية فيها سبب الخطأ بدل شاشة سوداء صامتة.
        try {
            buildUi()
        } catch (t: Throwable) {
            showFallback(t)
        }
    }

    private fun showFallback(t: Throwable) {
        runCatching {
            val tv = TextView(this).apply {
                text = "بن برادو\n\nحدث خطأ عند بدء التطبيق:\n${t.javaClass.simpleName}: ${t.message}\n\nصوّر هذه الشاشة وأرسلها للمطوّر."
                setTextColor(Color.WHITE)
                textSize = 18f
                gravity = Gravity.CENTER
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
            layoutDirection = View.LAYOUT_DIRECTION_RTL
        }

        // الترويسة
        val header = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(10), dp(16), dp(4))
        }
        header.addView(TextView(this).apply {
            text = "بن برادو  |  Prado 2006 GX ٤ سلندر خليجي"
            setTextColor(Color.WHITE)
            textSize = 19f
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
        })
        statusView = TextView(this).apply {
            text = ObdHub.state.status
            setTextColor(0xFF00D4FF.toInt())
            textSize = 13f
        }
        header.addView(statusView)
        root.addView(header)

        dashboard = DashboardView(this)
        root.addView(dashboard, LinearLayout.LayoutParams(-1, 0, 1f))

        // شريط الأزرار (قابل للتمرير أفقيًا — مناسب لشاشة السيارة)
        val bar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(dp(8), dp(8), dp(8), dp(10))
            gravity = Gravity.CENTER
        }
        bar.addView(actionButton("🔵 بلوتوث") { chooseBluetoothDevice() })
        bar.addView(actionButton("📶 واي فاي") { connectWifiDialog() })
        bar.addView(actionButton("▶ تجريبي") { ObdHub.startDemo() })
        bar.addView(actionButton("🎛 الوضع") { chooseMode() })
        bar.addView(actionButton("⚠ الأعطال") { showDtcs() })
        bar.addView(actionButton("🧹 مسح الأعطال") { confirmClear() })
        bar.addView(actionButton("⏹ قطع") { ObdHub.stop() })
        root.addView(HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            addView(bar)
        })

        // المحتوى أولًا، ثم الأذونات بعد ظهور الشاشة (طلبها قبل setContentView
        // كان يترك نافذة سوداء على بعض الأجهزة حتى يُحسم حوار الإذن).
        setContentView(root)

        ObdHub.listener = { s ->
            runOnUiThread {
                runCatching {
                    dashboard.state = s
                    statusView.text = s.status
                    statusView.setTextColor(
                        when {
                            s.demo -> 0xFFFBBF24.toInt()
                            s.connected -> 0xFF22C55E.toInt()
                            else -> 0xFF00D4FF.toInt()
                        }
                    )
                }
            }
        }

        root.post {
            runCatching { requestNeededPermissions() }
            // وضع تجريبي تلقائي عند الفتح: الشاشة حية فورًا للاستعراض،
            // وأي اتصال بلوتوث/واي فاي يوقفه تلقائيًا.
            runCatching { ObdHub.startDemo() }
        }
    }

    override fun onDestroy() {
        ObdHub.listener = null
        super.onDestroy()
    }

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    private fun actionButton(label: String, onClick: () -> Unit): Button =
        Button(this).apply {
            text = label
            setTextColor(Color.WHITE)
            textSize = 15f
            isAllCaps = false
            background = GradientDrawable().apply {
                cornerRadius = dp(12).toFloat()
                setColor(0xFF0B2A4A.toInt())
                setStroke(dp(1), 0xFF00D4FF.toInt())
            }
            val lp = LinearLayout.LayoutParams(-2, dp(52))
            lp.marginEnd = dp(8)
            layoutParams = lp
            setPadding(dp(18), 0, dp(18), 0)
            setOnClickListener { onClick() }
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
        if (adapter == null) { toast("هذا الجهاز لا يدعم البلوتوث"); return }
        if (!adapter.isEnabled) { toast("شغّل البلوتوث أولًا من إعدادات الجهاز"); return }
        val bonded = runCatching { adapter.bondedDevices?.toList() }.getOrNull().orEmpty()
        if (bonded.isEmpty()) {
            AlertDialog.Builder(this)
                .setTitle("لا توجد أجهزة مقترنة")
                .setMessage("اقترن بقطعة ELM327 أولًا من إعدادات البلوتوث في الهاتف/الشاشة (غالبًا اسمها OBDII أو ELM327 وكلمة السر 1234 أو 0000)، ثم ارجع هنا.")
                .setPositiveButton("فهمت", null)
                .show()
            return
        }
        val sorted = bonded.sortedByDescending {
            val n = ObdHub.safeName(it).uppercase()
            n.contains("OBD") || n.contains("ELM") || n.contains("V-LINK") || n.contains("KONNWEI")
        }
        val names = sorted.map { "${ObdHub.safeName(it)}\n${it.address}" }.toTypedArray()
        AlertDialog.Builder(this)
            .setTitle("اختر قطعة OBD (بلوتوث)")
            .setItems(names) { _, which -> ObdHub.connectBluetooth(sorted[which]) }
            .setNegativeButton("إلغاء", null)
            .show()
    }

    private fun connectWifiDialog() {
        val input = EditText(this).apply {
            setText("192.168.0.10:35000")
            hint = "IP:Port"
            setSingleLine(true)
        }
        AlertDialog.Builder(this)
            .setTitle("اتصال واي فاي ELM327")
            .setMessage("اتصل أولًا بشبكة واي فاي القطعة (مثل WiFi_OBDII)، ثم اضغط اتصال. العنوان الافتراضي لأغلب القطع:")
            .setView(input)
            .setPositiveButton("اتصال") { _, _ ->
                val parts = input.text.toString().trim().split(":")
                val host = parts.getOrNull(0)?.ifBlank { "192.168.0.10" } ?: "192.168.0.10"
                val port = parts.getOrNull(1)?.toIntOrNull() ?: 35000
                ObdHub.connectWifi(host, port)
            }
            .setNegativeButton("إلغاء", null)
            .show()
    }

    private fun chooseMode() {
        val modes = DriveMode.values()
        AlertDialog.Builder(this)
            .setTitle("وضع العرض (السيارة ثابتة والخلفية تتغير)")
            .setItems(modes.map { it.label }.toTypedArray()) { _, which ->
                dashboard.mode = modes[which]
            }
            .show()
    }

    private fun showDtcs() {
        ObdHub.refreshDtcs { dtcs ->
            runOnUiThread {
                val msg = when {
                    ObdHub.state.demo -> "أنت في الوضع التجريبي — لا توجد أعطال حقيقية."
                    !ObdHub.state.connected -> "غير متصل بقطعة OBD بعد."
                    dtcs.isEmpty() -> "لا توجد أكواد أعطال مخزنة ✓"
                    else -> dtcs.joinToString("\n\n") { "$it — ${dtcDescription(it)}" }
                }
                AlertDialog.Builder(this)
                    .setTitle("أكواد الأعطال DTC")
                    .setMessage(msg)
                    .setPositiveButton("تمام", null)
                    .show()
            }
        }
    }

    private fun confirmClear() {
        AlertDialog.Builder(this)
            .setTitle("مسح أكواد الأعطال؟")
            .setMessage("سيُرسل أمر Mode 04 لمسح الأكواد وإطفاء لمبة المكينة. المسح لا يصلح العطل نفسه، وقد تحتاج السيارة دورة قيادة لإعادة الفحص. متأكد؟")
            .setPositiveButton("نعم، امسح") { _, _ ->
                ObdHub.clearCodes { ok, msg ->
                    runOnUiThread {
                        toast(msg)
                        if (ok) dashboard.state = ObdHub.state
                    }
                }
            }
            .setNegativeButton("إلغاء", null)
            .show()
    }

    private fun toast(msg: String) = Toast.makeText(this, msg, Toast.LENGTH_LONG).show()
}
