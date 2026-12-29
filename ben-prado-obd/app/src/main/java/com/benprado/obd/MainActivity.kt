package com.benprado.obd

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.app.AlertDialog
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.Context
import android.content.Intent
import android.content.res.Configuration
import android.database.ContentObserver
import android.provider.Settings
import android.content.pm.PackageManager
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Shader
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.FrameLayout
import android.widget.EditText
import android.widget.ScrollView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import android.widget.ImageView
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.net.Uri
import android.media.MediaPlayer
import android.media.MediaMetadataRetriever
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.provider.MediaStore
import android.graphics.Bitmap
import java.io.File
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
    private lateinit var fuelLampBtn: TextView
    private lateinit var sportBtn: SportSView
    private lateinit var warnBtn: TextView
    private lateinit var settingsBtn: TextView
    private lateinit var dayBtn: TextView
    private lateinit var flagBtn: TextView
    private var connDialog: AlertDialog? = null
    private var connStepsView: TextView? = null
    private var connLogView: TextView? = null
    private var connDevicesCol: LinearLayout? = null
    private var pendingBtFlow = false
    private var bleScanCb: ScanCallback? = null
    private var scanFound = linkedMapOf<String, BluetoothDevice>()
    private var scanAutoConnected = false
    private var connAutoHideScheduled = false
    private var autoBtStarted = false
    private var summaryTick = 0
    private var uiPending = false
    private var lastUiAt = 0L
    private var lastSlowUiAt = 0L
    private var lastTilesAt = 0L
    private var lastSummaryAt = 0L
    private var lastCumKm = -1.0
    private var lastKml: Double? = null
    private var fuelLowCache: Pair<Boolean, String>? = null
    private var fuelLowCacheAt = 0L
    private var musicAutoStarted = false
    private val ackedWarnings = mutableSetOf<String>()
    // مشغل الموسيقى المحلي
    private data class Track(val uri: Uri, val title: String, val artist: String)
    private var tracks: List<Track> = emptyList()
    private var trackIdx = -1
    private var player: MediaPlayer? = null
    private val musicSaveHandler = android.os.Handler(android.os.Looper.getMainLooper())
    private val musicSaveTick = object : Runnable {
        override fun run() {
            saveMusicPosition()
            if (player != null) musicSaveHandler.postDelayed(this, 2000)
        }
    }
    private var netCallback: ConnectivityManager.NetworkCallback? = null
    private var engineWasRunning = false
    private var engineOffSince = 0L
    // v37: حساب الملخص (قراية ملفات رحلات/تفويلات) في خيط خلفي، والواجهة
    // تستلم النتيجة جاهزة — ما في شغل قرص على خيط الزر أبدًا.
    private val summaryExecutor = java.util.concurrent.Executors.newSingleThreadExecutor { r ->
        Thread(r, "benprado-summary").apply { isDaemon = true }
    }
    @Volatile private var summaryRunning = false
    @Volatile private var summaryQueued = false
    // أساس المسافة الحية: قيم آخر حساب كامل، والفرق الحي يزاد عليها كل ثانية
    private var summaryKeys: List<String> = emptyList()
    private var summaryBaseCumKm = -1.0
    private var summaryBaseValues = mapOf<String, Double>()
    private val uiTickHandler = android.os.Handler(android.os.Looper.getMainLooper())
    private val uiTick = object : Runnable {
        override fun run() {
            // نبضة مستقلة عن نشر القرايات: لو البلوتوث فصل وما عاد في نشر،
            // قفل السويتش يتعرف والمسافة الحية تتحدث برضو.
            runCatching { checkEngineOff(ObdHub.state) }
            runCatching { updateLiveSummary() }
            uiTickHandler.postDelayed(this, 1000)
        }
    }

    // ===== v39 تجربة سويتش النور: النهاري/الليلي مع خفت إضاءة الشاشة =====
    // الشاشة بتخفت لما سويتش النور يفتح (أول قلبة). بنراقب قيمة إضاءة
    // الشاشة في إعدادات النظام بمراقب أحداث بس — ما في فحص متكرر ولا
    // محاولات تتقل المعالج. نزول كبير = ليلي، طلوع كبير = نهاري.
    // ولو الشاشة بتبدل وضع ليلي نظامي (uiMode) بنسمعه برضو. دي تجربة:
    // كل تغيير بيتسجل في التقرير، ولو ما بدّل براه بندر بيقول ونمشي
    // لبديل الأذان بعد التجربة (ما اتعمل هسي).
    private var lastScreenBrightness = -1
    private var lastUiNight = -1
    private var brightnessObserver: ContentObserver? = null
    private val brightnessCheck = Runnable { checkBrightnessFlip() }

    private fun screenBrightness(): Int = runCatching {
        Settings.System.getInt(contentResolver, Settings.System.SCREEN_BRIGHTNESS)
    }.getOrDefault(-1)

    private fun startLightSwitchTrial() {
        lastScreenBrightness = screenBrightness()
        lastUiNight = resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK
        val obs = object : ContentObserver(uiTickHandler) {
            override fun onChange(selfChange: Boolean) {
                // تجميع أي دفعة تغييرات في فحص واحد بعد 350ms
                uiTickHandler.removeCallbacks(brightnessCheck)
                uiTickHandler.postDelayed(brightnessCheck, 350)
            }
        }
        brightnessObserver = obs
        runCatching {
            contentResolver.registerContentObserver(
                Settings.System.getUriFor(Settings.System.SCREEN_BRIGHTNESS), false, obs)
            contentResolver.registerContentObserver(
                Settings.System.getUriFor(Settings.System.SCREEN_BRIGHTNESS_MODE), false, obs)
        }
        ConnDiag.event("light_switch_trial_start",
            "brightness=$lastScreenBrightness uiNight=$lastUiNight dayMode=${dashboard.dayMode}")
    }

    private fun checkBrightnessFlip() {
        val nowB = screenBrightness()
        if (nowB < 0) return
        val prev = lastScreenBrightness
        lastScreenBrightness = nowB
        if (prev < 0 || nowB == prev) return
        val delta = nowB - prev
        when {
            delta <= -25 || (prev >= 40 && nowB <= prev * 0.7) ->
                applyLightSwitchMode(false, "brightness $prev->$nowB")
            delta >= 25 || (prev > 0 && delta >= 15 && nowB >= prev * 1.43) ->
                applyLightSwitchMode(true, "brightness $prev->$nowB")
            else -> ConnDiag.event("light_switch_brightness_small",
                "$prev->$nowB delta=$delta below threshold, no flip (trial data)")
        }
    }

    private fun applyLightSwitchMode(day: Boolean, source: String) {
        ConnDiag.event("light_switch_flip",
            "$source -> ${if (day) "DAY" else "NIGHT"} (was dayMode=${dashboard.dayMode})")
        if (dashboard.dayMode == day) return
        dashboard.dayMode = day
        prefs().edit().putBoolean("day_mode", day).apply()
        updateDayFlagBtns()
        Toast.makeText(this,
            if (S.arabic) (if (day) "☀ وضع نهاري — سويتش النور" else "🌙 وضع ليلي — سويتش النور")
            else (if (day) "☀ Day mode — light switch" else "🌙 Night mode — light switch"),
            Toast.LENGTH_SHORT).show()
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        val night = newConfig.uiMode and Configuration.UI_MODE_NIGHT_MASK
        if (night == lastUiNight) return
        val first = lastUiNight < 0
        lastUiNight = night
        if (first) return
        when (night) {
            Configuration.UI_MODE_NIGHT_YES -> applyLightSwitchMode(false, "uiMode night=yes")
            Configuration.UI_MODE_NIGHT_NO -> applyLightSwitchMode(true, "uiMode night=no")
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        try {
            val prefs = getSharedPreferences("benprado", MODE_PRIVATE)
            // Trip A بندر (181 كم منذ آخر تفويلة، 2026-12-26): تُحفظ مرة واحدة عند
            // التحديث فوق نسخة موجودة فقط؛ التثبيت الجديد (الأصدقاء) يبدأ صفرًا.
            if (!prefs.contains("trip_a_v19_seeded")) {
                val existingInstall = prefs.contains("fuel_log") ||
                    prefs.contains("last_bt_address") || prefs.contains("stat_opens")
                val ed = prefs.edit().putBoolean("trip_a_v19_seeded", true)
                if (existingInstall) ed.putFloat("trip_a_km", 181f)
                ed.apply()
            }
            S.arabic = prefs.getBoolean("arabic", true)
            FuelCalc.engineLiters = prefs.getFloat("engine_l", 2.7f).toDouble()
            FuelCalc.diesel = prefs.getBoolean("diesel", false)
            FuelCalc.calibration = prefs.getFloat("fuel_cal", 1.0f).toDouble()
            FuelCalc.speedMph = prefs.getBoolean("unit_mph", false)
            FuelCalc.consumptionKmPerLiter = prefs.getBoolean("unit_kml", true)
            FuelCalc.tempFahrenheit = prefs.getBoolean("unit_f", false)
            TripRecorder.init(this)
            ConnDiag.init(this)
            prefs.edit().putInt("stat_opens", prefs.getInt("stat_opens", 0) + 1).apply()
            buildUi()
            dashboard.mode = if (prefs.getBoolean("sport", false)) DriveMode.SPORT else DriveMode.NORMAL
            dashboard.dayMode = prefs.getBoolean("day_mode", false)
            updateSportBtn(); refreshSummary(); autoPlayMusic(); runCatching { PrayerAlert.schedule(this) }
            runCatching { startLightSwitchTrial() }
            // v42: برادو بن واجهة رئيسية (Home) بنفس واجهته الحالية بدون أي
            // تغيير فيها. مرة واحدة بس بعد التثبيت يطلب دور الـHome من
            // النظام، ولو رفض/ما نفع ما بيكرر ولا بيزعج.
            window.decorView.postDelayed({ runCatching { requestHomeRoleOnce() } }, 1200)
            // تحديث سعر 91 رسميًا عند وجود نت (صامت، لا يعطّل ولا يغيّر اليدوي)
            FuelPriceUpdater.maybeUpdate(this) { price ->
                runOnUiThread {
                    toast(if (S.arabic) "⛽ سعر 91 الرسمي: ${"%.2f".format(price)} ريال/لتر (قطر للطاقة عبر قنا)"
                          else "⛽ Official 91 price: ${"%.2f".format(price)} QAR/L (QatarEnergy via QNA)")
                }
            }
        } catch (t: Throwable) {
            showFallback(t)
        }
    }

    private fun showFallback(t: Throwable) {
        runCatching {
            val tv = TextView(this).apply {
                text = "برادو بن / Prado Ben\n\n${t.javaClass.simpleName}: ${t.message}"
                setTextColor(Color.WHITE); textSize = 18f; gravity = Gravity.CENTER
                setPadding(dp(24), dp(24), dp(24), dp(24))
                setBackgroundColor(0xFF0A0D11.toInt())
            }
            setContentView(tv)
        }
    }

    // ===== v42: HOME launcher بس — الواجهة الحالية زي ما هي =====
    private fun isDefaultHome(): Boolean = runCatching {
        val home = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME)
        packageManager.resolveActivity(home, PackageManager.MATCH_DEFAULT_ONLY)
            ?.activityInfo?.packageName == packageName
    }.getOrDefault(false)

    private fun requestHomeRoleOnce() {
        val prefs = getSharedPreferences("benprado", MODE_PRIVATE)
        if (isDefaultHome() || prefs.getBoolean("home_role_asked_v42", false)) return
        prefs.edit().putBoolean("home_role_asked_v42", true).apply()
        // Android 10+: طلب دور الواجهة الرئيسية مباشرة من النظام
        if (Build.VERSION.SDK_INT >= 29) {
            val roleManager = getSystemService(android.app.role.RoleManager::class.java)
            if (roleManager != null &&
                roleManager.isRoleAvailable(android.app.role.RoleManager.ROLE_HOME) &&
                !roleManager.isRoleHeld(android.app.role.RoleManager.ROLE_HOME)) {
                if (runCatching {
                        @Suppress("DEPRECATION")
                        startActivityForResult(
                            roleManager.createRequestRoleIntent(
                                android.app.role.RoleManager.ROLE_HOME), 4201)
                        true
                    }.getOrDefault(false)) return
            }
        }
        // شاشات ما فيها دور Home: إعدادات الواجهة الرئيسية، ولو ما في
        // بيضغط زر Home في الشاشة ويختار «برادو بن» + «دائمًا».
        runCatching { startActivity(Intent(Settings.ACTION_HOME_SETTINGS)) }
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        // لو برادو بن هو الواجهة الرئيسية، الرجوع يفضل في العدادات
        if (isDefaultHome()) return
        @Suppress("DEPRECATION") super.onBackPressed()
    }

    private lateinit var contentCol: LinearLayout

    private fun buildUi() {
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        val root = FrameLayout(this).apply {
            layoutDirection = View.LAYOUT_DIRECTION_LTR
            setBackgroundColor(0xFF05070A.toInt())
        }
        contentCol = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val header = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(58), dp(16), dp(4))
        }
        titleView = TextView(this).apply {
            setTextColor(Color.WHITE); textSize = 20f
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
        }
        subtitleView = TextView(this).apply { setTextColor(0xFF9AA7B4.toInt()); textSize = 12f }
        statusView = TextView(this).apply { setTextColor(0xFFD8B36A.toInt()); textSize = 14f }
        favoritesView = TextView(this).apply { setTextColor(0xFFD8B36A.toInt()); textSize = 14f }
        // لا شريط عنوان: العدادات تملأ الشاشة من فوق (الأزرار العائمة فقط)
        dashboard = DashboardView(this)
        contentCol.addView(dashboard, LinearLayout.LayoutParams(-1, 0, 1f))
        root.addView(contentCol, FrameLayout.LayoutParams(-1, -1))

        // شريط علوي: S عريض بلهب + لمبة بنزين — بدون دوائر، وزر إعدادات واحد مدمج
        val topBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL; layoutDirection = View.LAYOUT_DIRECTION_LTR
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(14), dp(8), dp(12), dp(4))
        }
        warnBtn = TextView(this).apply {
            text = "⚠"; textSize = 28f; gravity = Gravity.CENTER
            contentDescription = if (S.arabic) "تحذير" else "Warning"
            background = null
            layoutParams = LinearLayout.LayoutParams(dp(52), dp(52))
            setOnClickListener { showWarnings() }
        }
        topBar.addView(warnBtn)
        sportBtn = SportSView(this).apply {
            contentDescription = "Sport"
            layoutParams = LinearLayout.LayoutParams(dp(52), dp(52))
            setOnClickListener { toggleMode() }
        }
        topBar.addView(sportBtn)
        topBar.addView(View(this), LinearLayout.LayoutParams(0, 1, 1f))
        fuelLampBtn = TextView(this).apply {
            text = "⛽"; textSize = 28f; gravity = Gravity.CENTER
            contentDescription = if (S.arabic) "تفويل" else "Fuel"
            background = null
            layoutParams = LinearLayout.LayoutParams(dp(52), dp(52))
            setOnClickListener { showFuelEntry() }
        }
        topBar.addView(fuelLampBtn)
        // ترس: أخضر متصل بالبلوتوث، رمادي مقطوع — الربط من الإعدادات
        settingsBtn = TextView(this).apply {
            text = "⚙"; setTextColor(0xFF9AA7B4.toInt()); textSize = 28f
            gravity = Gravity.CENTER; background = null
            contentDescription = if (S.arabic) "الإعدادات" else "Settings"
            layoutParams = LinearLayout.LayoutParams(dp(52), dp(52))
            setPadding(0, 0, 0, 0)
            setOnClickListener { showOptions(root) }
        }
        topBar.addView(settingsBtn)
        // شمس/قمر وعلم اللغة في الطرف، أيقونات بس بدون كلام
        dayBtn = TextView(this).apply {
            textSize = 26f; gravity = Gravity.CENTER; background = null
            layoutParams = LinearLayout.LayoutParams(dp(52), dp(52))
            setOnClickListener {
                dashboard.dayMode = !dashboard.dayMode
                prefs().edit().putBoolean("day_mode", dashboard.dayMode).apply()
                updateDayFlagBtns()
            }
        }
        topBar.addView(dayBtn)
        flagBtn = TextView(this).apply {
            textSize = 26f; gravity = Gravity.CENTER; background = null
            layoutParams = LinearLayout.LayoutParams(dp(52), dp(52))
            setOnClickListener { toggleLanguage(root); updateDayFlagBtns(); refreshSummary() }
        }
        topBar.addView(flagBtn)
        root.addView(topBar, FrameLayout.LayoutParams(-1, -2, Gravity.TOP))
        // شريط حالة صغير تحت: الحالة الحالية دائمًا ظاهرة حتى لو النافذة مخفية
        val statusBar = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER
            setPadding(dp(12), dp(2), dp(12), dp(6))
        }
        statusView.gravity = Gravity.CENTER
        favoritesView.gravity = Gravity.CENTER
        statusBar.addView(statusView); statusBar.addView(favoritesView)
        root.addView(statusBar, FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM))
        updateFuelLamp(); updateWarnBtn(); updateGearBtn(); updateDayFlagBtns()

        setContentView(root)
        applyLanguage(root)

        // v34: عدادات 90ms وقت الاتصال والحركة فقط، و150ms في الوقوف/الانتظار.
        // البطاقات أبطأ (300ms) والحاجات الثقيلة كل ثانية/5 دقائق، فلا ثقل إضافي.
        // ملحوظة: 90ms إيقاع عرض؛ زمن رد ELM/KWP نفسه قد يكون أطول ولا يُختصر بالعرض.
        ObdHub.listener = { s ->
            val now = System.currentTimeMillis()
            val uiInterval = if (s.connected && (s.speed > 0 || s.rpm > 400)) 90L else 150L
            // v37: تحديث واحد معلّق بس. الشرط القديم كان بيكدّس مهام واجهة
            // كل ما مرّت 90ms والخيط مشغول، فالطابور يكبر والشاشة تعلّق.
            if (!uiPending) {
            uiPending = true
            val delay = maxOf(0L, uiInterval - (now - lastUiAt))
            android.os.Handler(mainLooper).postDelayed({
                uiPending = false; lastUiAt = System.currentTimeMillis()
                runCatching {
                    val cur = ObdHub.state
                    dashboard.state = cur
                    if (System.currentTimeMillis() - lastTilesAt >= 300) {
                        lastTilesAt = System.currentTimeMillis()
                        updateDashboardData(cur)
                    }
                    statusView.text = S.statusText(cur)
                    statusView.setTextColor(if (cur.connected) 0xFF22C55E.toInt() else 0xFFD8B36A.toInt())
                    if (System.currentTimeMillis() - lastSlowUiAt >= 1000) {
                        lastSlowUiAt = System.currentTimeMillis()
                        updateFavorites()
                        if (::fuelLampBtn.isInitialized) updateFuelLamp()
                        if (::warnBtn.isInitialized) updateWarnBtn()
                        if (::settingsBtn.isInitialized) updateGearBtn()
                    }
                    // الملخص/المدى/آخر رحلة: مرة بعد قفل السويتش (finalize) + أمان كل 5 دقائق،
                    // ما كل 5 ثواني — قراية ملفات الرحلات المتكررة كانت بتجمد الزر.
                    if (System.currentTimeMillis() - lastSummaryAt >= 300_000) {
                        lastSummaryAt = System.currentTimeMillis(); refreshSummary()
                    }
                    // checkEngineOff والمسافة الحية في نبضة الثانية المستقلة
                }
            }, delay)
            }
        }
        dashboard.onZone = { zone -> runOnUiThread { runCatching { onDashboardZone(zone) } } }
        ObdHub.connListener = { phase, _ -> runOnUiThread { runCatching { renderConnPopup() }; runCatching { if (::settingsBtn.isInitialized) updateGearBtn() }; if (phase == ConnPhase.ECU_CONNECTED) scheduleConnAutoHide() } }
        root.post { runCatching { requestNeededPermissions() } }
        root.postDelayed({ runCatching { startGps() }; runCatching { autoStartBluetooth() }; runCatching { registerAutoSheetSync() } }, 350)
        uiTickHandler.removeCallbacks(uiTick)
        uiTickHandler.postDelayed(uiTick, 1000)
    }

    /** اتجاه كامل حسب اللغة لكل نافذة: عربي RTL وإنجليزي LTR، كلام ورموز. */
    private fun styleDialog(dlg: AlertDialog) {
        val dir = if (S.arabic) View.LAYOUT_DIRECTION_RTL else View.LAYOUT_DIRECTION_LTR
        fun walk(v: View) {
            v.layoutDirection = dir
            if (v is TextView) {
                v.textDirection = if (S.arabic) View.TEXT_DIRECTION_RTL else View.TEXT_DIRECTION_LTR
                if (v.gravity and Gravity.HORIZONTAL_GRAVITY_MASK == Gravity.LEFT ||
                    v.gravity and Gravity.HORIZONTAL_GRAVITY_MASK == 0)
                    v.gravity = (v.gravity and Gravity.VERTICAL_GRAVITY_MASK) or Gravity.START
            }
            if (v is android.view.ViewGroup) for (i in 0 until v.childCount) walk(v.getChildAt(i))
        }
        dlg.window?.decorView?.let { walk(it) }
    }
    private fun AlertDialog.Builder.showRtl(): AlertDialog {
        val d = create(); d.showRtl(); styleDialog(d); return d
    }
    private fun AlertDialog.showRtl() { show(); styleDialog(this) }

    private fun updateDayFlagBtns() {
        if (::dayBtn.isInitialized) {
            dayBtn.text = if (dashboard.dayMode) "🌙" else "☀"
            dayBtn.contentDescription = if (S.arabic) "الوضع النهاري/الليلي" else "Day/night mode"
        }
        if (::flagBtn.isInitialized) {
            // العلم هو اللغة البتروح ليها: عربي الآن -> علم أمريكا، إنجليزي -> علم قطر
            flagBtn.text = if (S.arabic) "🇺🇸" else "🇶🇦"
            flagBtn.contentDescription = if (S.arabic) "English" else "العربية"
        }
    }

    /** زر الإعدادات المدمج: صفوف أيقونة ثابتة العرض + نص محاذي، بدون تداخل. */
    private fun showOptions(root: View) {
        val ar = S.arabic
        val connected = ObdHub.state.connected || ObdHub.connPhase == ConnPhase.RECONNECTING ||
            ObdHub.connPhase == ConnPhase.CONNECTING_ADAPTER || ObdHub.connPhase == ConnPhase.CONNECTING_ECU ||
            ObdHub.connPhase == ConnPhase.WAITING_IGNITION || ObdHub.connPhase == ConnPhase.ADAPTER_CONNECTED ||
            ObdHub.connPhase == ConnPhase.ECU_CONNECTED
        data class Row(val icon: String, val label: String, val action: () -> Unit)
        val sections = listOf(
            (if (ar) "الاتصال" else "Connection") to listOf(
                Row("ᛒ", if (connected) (if (ar) "قطع اتصال البلوتوث" else "Disconnect Bluetooth")
                    else (if (ar) "اتصال بلوتوث" else "Bluetooth connect")) {
                    if (connected) { stopBleScan(); ObdHub.stop(true); showConnPopup() }
                    else chooseBluetoothDevice()
                }
            ),
            (if (ar) "البيانات" else "Data") to listOf(
                Row("🧭", if (ar) "الرحلات" else "Trips") { showTrips() },
                Row("🔢", if (ar) "عدادات المسافة Trip A/B" else "Distance counters Trip A/B") { showOdometer() },
                Row("🗺", if (ar) "خريطة مسارات GPS" else "GPS track map") { showTrackMap() },
                Row("🤖", if (ar) "حلّل بالذكاء الاصطناعي" else "AI analysis") { shareLatestTrip() },
                Row("📊", if (ar) "كل البيانات" else "All data") { showAllData() },
                Row("⚠", S.dtcs) { showDtcs() },
                Row("🧹", S.clearDtcs) { confirmClear() },
                Row("📤", if (ar) "تصدير البيانات" else "Export data") { showExport() }
            ),
            (if (ar) "الإعدادات" else "Settings") to listOf(
                Row("⛽", if (ar) "الوقود" else "Fuel") { showFuelMenu() },
                Row("🎛", if (ar) "تخصيص الشاشة الرئيسية" else "Customize home screen") { showCustomizeMenu() },
                Row("👤", if (ar) "ملفي الشخصي" else "My profile") { showPhoneSetting() },
                Row("🕌", if (ar) "الصلاة والأذان" else "Prayer & adhan") { showPrayerSettings() },
                Row("📍", if (ar) "تتبع العربية GPS" else "Car GPS tracking") { showTrackingSettings() }
            ),
            (if (ar) "عن التطبيق" else "About") to listOf(
                Row("ℹ", if (ar) "عن التطبيق" else "About") { showAbout() },
                Row("🔒", if (ar) "سياسة الخصوصية" else "Privacy policy") { showPrivacy() },
                Row("🛠", if (ar) "الإدارة" else "Admin") { showAdmin() }
            )
        )
        lateinit var dlg: AlertDialog
        val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(8), dp(4), dp(8), dp(8)) }
        sections.forEach { (title, rows) ->
            col.addView(TextView(this).apply {
                text = title; textSize = 13f; setTextColor(0xFFD8B36A.toInt())
                typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
                setPadding(dp(12), dp(12), dp(12), dp(4))
            })
            rows.forEach { row ->
                val r = LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    layoutDirection = if (ar) View.LAYOUT_DIRECTION_RTL else View.LAYOUT_DIRECTION_LTR
                    setPadding(dp(6), dp(2), dp(6), dp(2))
                    setOnClickListener { dlg.dismiss(); row.action() }
                }
                val isBtRow = row.icon == "ᛒ"
                r.addView(TextView(this).apply {
                    text = row.icon; textSize = 19f; gravity = Gravity.CENTER
                    // اتصال البلوتوث منوّر أخضر وهو شغال/بيتصل، رمادي وهو مقطوع
                    setTextColor(when {
                        isBtRow && ObdHub.state.connected -> 0xFF00E676.toInt()
                        isBtRow && connected -> 0xFFFFB300.toInt()
                        isBtRow -> 0xFF9AA7B4.toInt()
                        else -> 0xFF7DD3FC.toInt()
                    })
                    if (isBtRow && connected) setShadowLayer(dp(8).toFloat(), 0f, 0f,
                        if (ObdHub.state.connected) 0xFF00E676.toInt() else 0xFFFFB300.toInt())
                    layoutParams = LinearLayout.LayoutParams(dp(46), dp(48))
                })
                r.addView(TextView(this).apply {
                    text = row.label; textSize = 17f
                    setTextColor(if (row.icon == "ᛒ" && ObdHub.state.connected) 0xFF00E676.toInt() else 0xFFF4F1EA.toInt())
                    gravity = Gravity.CENTER_VERTICAL or Gravity.START
                    layoutParams = LinearLayout.LayoutParams(0, dp(48), 1f)
                })
                col.addView(r)
                col.addView(View(this).apply {
                    setBackgroundColor(0x33FFFFFF)
                    layoutParams = LinearLayout.LayoutParams(-1, 1)
                })
            }
        }
        val scroll = ScrollView(this).apply { addView(col) }
        dlg = AlertDialog.Builder(this).setTitle(if (ar) "الإعدادات" else "Settings")
            .setView(scroll).setNegativeButton(S.cancel, null).create()
        dlg.showRtl()
    }


    // ---------- GPS + ربط تلقائي + ملخص الشريط التحت ----------
    private var locationManager: LocationManager? = null
    private val gpsListener = object : LocationListener {
        override fun onLocationChanged(loc: Location) {
            runCatching {
                val dLat = kotlin.math.abs(loc.latitude - PrayerAlert.lat(this@MainActivity))
                val dLon = kotlin.math.abs(loc.longitude - PrayerAlert.lon(this@MainActivity))
                if (dLat > 0.05 || dLon > 0.05)
                    PrayerAlert.saveLocation(this@MainActivity, loc.latitude, loc.longitude,
                        if (S.arabic) "موقع GPS الحالي" else "Current GPS location")
            }
            CarTracker.onLocation(this@MainActivity, loc)
            TripRecorder.onGps(GpsPoint(loc.time, loc.latitude, loc.longitude,
                if (loc.hasAltitude()) loc.altitude else 0.0,
                if (loc.hasSpeed()) loc.speed * 3.6 else 0.0,
                if (loc.hasAccuracy()) loc.accuracy.toDouble() else 999.0))
        }
        @Deprecated("deprecated") override fun onStatusChanged(p: String?, st: Int, e: android.os.Bundle?) {}
        override fun onProviderEnabled(p: String) {}
        override fun onProviderDisabled(p: String) {}
    }

    @SuppressLint("MissingPermission")
    private fun startGps() {
        if (checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) != PackageManager.PERMISSION_GRANTED) return
        val lm = getSystemService(Context.LOCATION_SERVICE) as? LocationManager ?: return
        locationManager = lm
        runCatching { lm.requestLocationUpdates(LocationManager.GPS_PROVIDER, 1000L, 2f, gpsListener) }
    }

    /**
     * أول ما يفتح التطبيق: يفتش بلوتوث طوالي ويختار OBD2 المحفوظة براه بدون دوس.
     * شاشة الاتصال ظاهرة أثناء البحث/الربط، وتختفي أوتوماتيك لما ECU يتصل.
     */
    private fun autoStartBluetooth() {
        if (ObdHub.state.connected || ObdHub.connPhase == ConnPhase.ECU_CONNECTED) return
        if (autoBtStarted && (ObdHub.connPhase == ConnPhase.SCANNING ||
            ObdHub.connPhase == ConnPhase.CONNECTING_ADAPTER ||
            ObdHub.connPhase == ConnPhase.CONNECTING_ECU ||
            ObdHub.connPhase == ConnPhase.WAITING_IGNITION ||
            ObdHub.connPhase == ConnPhase.RECONNECTING)) return
        autoBtStarted = true
        chooseBluetoothDevice()
    }

    /** كله اشتغل (ECU متصل): شاشة البلوتوث تختفي براها بعد لحظة يشوف فيها الصح الأخضر. */
    private fun scheduleConnAutoHide() {
        if (connAutoHideScheduled) return
        if (connDialog?.isShowing != true) return
        connAutoHideScheduled = true
        android.os.Handler(mainLooper).postDelayed({
            connAutoHideScheduled = false
            if (ObdHub.connPhase == ConnPhase.ECU_CONNECTED || ObdHub.state.connected) {
                runCatching { connDialog?.dismiss() }
                connDialog = null
            }
        }, 900)
    }

    /**
     * قفل السويتش: بعض الحساسات تموت وتبقى الحرارة/عدادات، أو الكل يموت مع سحب المفتاح.
     * لو الدورات صفر والسرعة صفر 15 ثانية بعد ما المحرك كان شغال: نقفل ملف الرحلة
     * مرة واحدة ونحدّث الملخص/المدى/آخر رحلة مرة واحدة، بدل الشغل كل 5 ثواني.
     */
    private fun checkEngineOff(cur: PradoState) {
        // سكوت ECU بعد ما المحرك كان شغال = قفل سويتش، حتى لو آخر دورات
        // معروضة قديمة فوق 400 (ما وصل رد طازج يصفّرها). v37: «شغال» بس
        // والاتصال حي فعلًا — لو البلوتوث فصل والقراية قديمة، ده ما محرك
        // شغال، وإلا قفل الرحلة ما بيحصل أبدًا والملخص يفضل صفر.
        if (cur.connected && cur.rpm > 400) {
            engineWasRunning = true; engineOffSince = 0L; return
        }
        if (!engineWasRunning) return
        if (cur.connected && cur.speed > 0) {
            engineOffSince = 0L; return
        }
        // بلوتوث فاصل والعربية لسه ماشية (GPS): ما نقفل الرحلة في النص
        val lastGps = TripRecorder.current?.gpsPoints?.lastOrNull()
        if (lastGps != null && System.currentTimeMillis() - lastGps.ts < 10_000 &&
            lastGps.speedKmh > 5.0) {
            engineOffSince = 0L; return
        }
        val now = System.currentTimeMillis()
        if (engineOffSince == 0L) { engineOffSince = now; return }
        if (now - engineOffSince >= 15_000) {
            engineWasRunning = false; engineOffSince = 0L
            TripRecorder.finalizeCurrent()
            lastSummaryAt = now
            refreshSummary()
        }
    }

    /** ملخص آخر رحلة + مدى وقود + صرفية آخر تفويلة للشريط التحت.
     *  v37: الحساب كله في خيط خلفي (قراية ملفات الرحلات والتفويلات كانت
     *  على خيط الواجهة وتجمّد الشاشة عند قفل السويتش)، والنتيجة بس
     *  بتتطبق على الواجهة. طلبات متكررة تتجمع في حساب واحد تالي. */
    private fun refreshSummary() {
        if (!::dashboard.isInitialized) return
        if (summaryRunning) { summaryQueued = true; return }
        summaryRunning = true
        summaryExecutor.execute {
            try { computeSummary() } catch (_: Throwable) { }
            summaryRunning = false
            if (summaryQueued) { summaryQueued = false; refreshSummary() }
        }
    }

    private fun computeSummary() {
        val ar = S.arabic
        // أثناء المشي «آخر رحلة» هي الرحلة الحالية الحية، ما المحفوظة القديمة
        val curTrip = TripRecorder.current
        val last = curTrip?.takeIf { it.primaryKm > 0.01 || it.maxRpm > 400 }
            ?: TripRecorder.listTrips().firstOrNull() ?: curTrip
        val title = if (ar) "آخر رحلة" else "Last trip"
        fun fin(v: Double) = if (v.isFinite() && v > 0) v else 0.0
        val line = if (last == null) "--" else
            "${"%.1f".format(fin(last.primaryKm))} ${if (ar) "كم" else "km"} • ${maxOf(0L, last.durationSec) / 60} ${if (ar) "د" else "min"}"
        // Trip A/B والعداد الداخلي يزيدوا بالمسافة المدمجة بدون ازدواج:
        // كمبيوتر العربية والبلوتوث متصل، وGPS يكمل بس وقت الفصل.
        // يتحدث قبل حساب المدى عشان المدى ينقص في نفس التحديث مع كل كيلومتر.
        val cum = cumulativeKm()
        if (lastCumKm < 0) lastCumKm = prefs().getFloat("last_merged_cum_km", cum.toFloat()).toDouble()
        if (cum > lastCumKm) {
            val add = (cum - lastCumKm).toFloat()
            if (add in 0f..50f) prefs().edit()
                .putFloat("trip_a_km", prefs().getFloat("trip_a_km", 0f) + add)
                .putFloat("trip_b_km", prefs().getFloat("trip_b_km", 0f) + add)
                .putFloat("internal_odo_km", prefs().getFloat("internal_odo_km", 0f) + add)
                .apply()
        }
        // تعريف المسافة بقى GPS: ما ننزّل الأساس أبدًا عشان ما نعيد عدّ قديم
        lastCumKm = maxOf(lastCumKm, cum)
        prefs().edit().putFloat("last_merged_cum_km", lastCumKm.toFloat()).apply()
        checkOdometerGap()
        ExtraData.internalOdoKm = prefs().getFloat("internal_odo_km", 0f).toDouble()
        ExtraData.untrackedKmTotal = prefs().getFloat("untracked_km_total", 0f).toDouble()
        ExtraData.lastGapKm = prefs().getFloat("last_gap_km", 0f).toDouble()
        ExtraData.lastGapAtMs = prefs().getLong("last_gap_at", 0L)
        // مدى الوقود (v25) حساب تقريبي حي، ما ثابت على التفويلة:
        // مدى ابتدائي = لترات آخر تفويلة × متوسط كم/لتر من سجل التفويلات،
        // ناقص الكيلومترات المقطوعة من وقت التفويلة (Trip A / عداد الرحلات)،
        // وينقص أثناء المشي، وما يبقى سالب، ويتجدد عند تفويلة جديدة.
        // ما في متوسط صرفية معروف من السجل = ما في اختراع رقم، يطلع --.
        val entries = fuelEntries()
        val kmls = entries.zipWithNext { a, b ->
            val km = when {
                b.kmSince > 1 -> b.kmSince
                a.cumKm >= 0 && b.cumKm >= 0 -> b.cumKm - a.cumKm
                else -> -1.0
            }
            if (km.isFinite() && km > 1 && b.liters.isFinite() && b.liters > 0) km / b.liters else null
        }.filterNotNull().filter { it.isFinite() && it > 0 }
        val tripKml = TripRecorder.current?.takeIf { it.fuelLiters > 0.05 && it.primaryKm > 0.5 }
            ?.let { it.primaryKm / it.fuelLiters }?.takeIf { it in 2.0..20.0 }
        val avgKml = if (kmls.isNotEmpty()) kmls.average() else tripKml ?: lastKml ?: 7.0
        val lastFill = entries.lastOrNull()
        val rangeKm = if (lastFill != null &&
            lastFill.liters.isFinite() && lastFill.liters > 0 && avgKml.isFinite() && avgKml > 0) {
            // كيلومترات منذ التفويلة بالأولوية لا بالأكبر: الأكبر كان بيخصم
            // Trip A قديم ما اتصفر عند التفويلة فيصفّر المدى ويعرض نقاطًا.
            // فرق التراكمي أدق، بعده رحلات ما بعد التفويلة، وTrip A أخيرًا.
            val tripAKm = prefs().getFloat("trip_a_km", 0f).toDouble()
                .takeIf { it.isFinite() && it >= 0 } ?: 0.0
            val cumDeltaKm = if (lastFill.cumKm > 0 && cum >= lastFill.cumKm)
                cum - lastFill.cumKm else -1.0
            val tripsKm = TripRecorder.listTrips().filter { it.startMs >= lastFill.ts }
                .sumOf { fin(it.primaryKm) } +
                (TripRecorder.current?.takeIf { it.startMs >= lastFill.ts }
                    ?.let { fin(it.primaryKm) } ?: 0.0)
            val kmSinceFill = when {
                cumDeltaKm >= 0 -> cumDeltaKm
                tripsKm > 0 -> tripsKm
                else -> tripAKm
            }
            // الباقي باللتر: لترات التفويلة ناقص المستهلك التقديري من MAF
            // في رحلات ما بعدها، أو المدى بالكيلومتر — الأكبر الموثوق منهما
            // عشان ما يطلع صفر وهمي والتنك فيه بنزين.
            val usedLiters = TripRecorder.listTrips().filter { it.startMs >= lastFill.ts }
                .sumOf { fin(it.fuelLiters) } +
                (TripRecorder.current?.takeIf { it.startMs >= lastFill.ts }
                    ?.let { fin(it.fuelLiters) } ?: 0.0)
            val byKm = lastFill.liters * avgKml - kmSinceFill
            val byLiters = (lastFill.liters - usedLiters) * avgKml
            maxOf(byKm, byLiters).coerceAtLeast(0.0)
        } else null
        // مستوى البنزين 012F: الحي، وإلا آخر محفوظ (أسبوع) — ما يختفي
        // المدى كل ما قفل التطبيق أو تأخر رد الحساس.
        val liveLevel = ExtraData.values["012F"]?.takeIf { it in 0.0..100.0 }
        if (liveLevel != null) prefs().edit()
            .putFloat("fuel_level_pct", liveLevel.toFloat())
            .putLong("fuel_level_at", System.currentTimeMillis()).apply()
        val savedLevel = prefs().getFloat("fuel_level_pct", -1f).toDouble()
            .takeIf { it in 0.0..100.0 &&
                System.currentTimeMillis() - prefs().getLong("fuel_level_at", 0L) < 7L * 24 * 3600_000 }
        // 62.5 لتر ثابتة بس أول استخدام/أول يومين تلاتة لو ما في تفويلة
        // مسجلة (لمبة البنزين بتولع عند ~62-63 لتر مستهلكة وبندر بيشتغل
        // من اللمبة). أول ما يفوّل، الحساب من التفويلة ذاتها وبس.
        val levelRange = if (lastFill == null)
            ((liveLevel ?: savedLevel)?.let { it / 100.0 * 62.5 * avgKml }
                ?: (62.5 * avgKml)) else null
        // المدى صفر محسوب يعرض 0 ما نقاط؛ والنقاط بس لو ما في أي مصدر
        // (لا تفويلة مسجلة ولا مستوى بنزين ردّ أبدًا).
        val shownRange = when {
            rangeKm != null && rangeKm.isFinite() -> rangeKm
            levelRange != null && levelRange.isFinite() -> levelRange
            else -> null
        }
        val rangeLine = shownRange?.takeIf { it.isFinite() }
            ?.let { "~${"%.0f".format(it)} ${if (ar) "كم" else "km"}" } ?: "--"
        val fillLine = if (kmls.isNotEmpty())
            "${"%.1f".format(kmls.last())} ${if (ar) "كم/لتر" else "km/L"}" else "--"
        // شريط تحت حسب اختيار بندر، والاستهلاك ملون حسب الصرفية
        val st = ObdHub.state
        // في السلنسي/الوقوف km/L غير معرّفة (سرعة صفر): لا قيمة قديمة ولا متوسط.
        val kmlRaw = if (st.connected && st.speed >= 5)
            FuelCalc.kmPerLiter(st.maf, st.speed)?.takeIf { it in 1.0..30.0 } else null
        if (kmlRaw != null) lastKml = if (lastKml == null) kmlRaw else lastKml!! * 0.7 + kmlRaw * 0.3
        val kmlNow = kmlRaw?.let { lastKml ?: it }
        val kmlColor = when {
            kmlNow == null -> 0xFF9AA7B4.toInt()
            kmlNow >= 7.0 -> 0xFF00E676.toInt()
            else -> 0xFFFF9800.toInt()
        }
        val keys = homeSummary()
        val data = keys.map { key ->
            when (key) {
                "range" -> Triple(summaryLabel(key), rangeLine, 0)
                "lastFill" -> Triple(summaryLabel(key),
                    entries.lastOrNull()?.let { "%.0f ".format(it.amount) + if (ar) "ريال • %.0f لتر".format(it.liters) else "QAR • %.0f L".format(it.liters) } ?: "--", 0)
                "kml" -> Triple(summaryLabel(key), kmlNow?.let { "%.1f".format(it) } ?: "--", kmlColor)
                "tripA" -> Triple("Trip A", "%.0f ".format(prefs().getFloat("trip_a_km", 0f)) + if (ar) "كم" else "km", 0)
                "tripB" -> Triple("Trip B", "%.0f ".format(prefs().getFloat("trip_b_km", 0f)) + if (ar) "كم" else "km", 0)
                "odometer" -> Triple(summaryLabel(key),
                    "%.0f ".format(ExtraData.odometerKm ?: prefs().getFloat("internal_odo_km", 0f).toDouble()) + if (ar) "كم" else "km", 0)
                "fillAmount" -> Triple(summaryLabel(key),
                    entries.lastOrNull()?.let { "%.0f ".format(it.amount) + if (ar) "ريال" else "QAR" } ?: "--", 0)
                else -> Triple(summaryLabel("lastTrip"), line, 0)
            }
        }
        val baseValues = mapOf(
            "range" to (shownRange ?: Double.NaN),
            "tripA" to prefs().getFloat("trip_a_km", 0f).toDouble(),
            "tripB" to prefs().getFloat("trip_b_km", 0f).toDouble(),
            "odometer" to (ExtraData.odometerKm
                ?: prefs().getFloat("internal_odo_km", 0f).toDouble()),
            "liveTripKm" to (curTrip?.primaryKm ?: 0.0)
        )
        runOnUiThread {
            dashboard.summaryTitle = title
            dashboard.summaryLine = line
            dashboard.rangeLine = rangeLine
            dashboard.fillLine = fillLine
            dashboard.summaryData = data
            summaryKeys = keys
            summaryBaseCumKm = cum
            summaryBaseValues = baseValues
            updateDashboardData(ObdHub.state)
            updateLiveSummary()
            dashboard.invalidate()
        }
    }

    /**
     * مسافة الرحلة الحية كل ثانية أثناء المشي (طلب بندر: زي زمان تتحدث
     * أثناء الرحلة، ما صفر لحدي قفل السويتش): قراية ذاكرة بس، بدون ملفات.
     * آخر رحلة = الرحلة الحالية، والمدى ينقص وTrip A/B والعداد يزيدوا
     * بنفس فرق المسافة من آخر حساب كامل.
     */
    private fun updateLiveSummary() {
        if (!::dashboard.isInitialized) return
        val cur = TripRecorder.current ?: return
        if (cur.primaryKm <= 0.001 && cur.maxRpm <= 400) return
        val ar = S.arabic
        val line = "${"%.1f".format(cur.primaryKm)} ${if (ar) "كم" else "km"} • " +
            "${maxOf(0L, cur.durationSec) / 60} ${if (ar) "د" else "min"}"
        dashboard.summaryTitle = if (ar) "آخر رحلة" else "Last trip"
        dashboard.summaryLine = line
        if (summaryKeys.isEmpty() || dashboard.summaryData.size != summaryKeys.size) {
            dashboard.invalidate(); return
        }
        // الفرق الحي: مسافة الرحلة الحالية فوق ما كان محسوبًا وقت الأساس
        val baseTripKm = summaryBaseValues["liveTripKm"] ?: cur.primaryKm
        val delta = (cur.primaryKm - baseTripKm).coerceAtLeast(0.0)
        dashboard.summaryData = dashboard.summaryData.mapIndexed { i, t ->
            when (summaryKeys[i]) {
                "lastTrip" -> Triple(t.first, line, t.third)
                "range" -> {
                    val base = summaryBaseValues["range"] ?: Double.NaN
                    if (base.isFinite()) Triple(t.first,
                        "~${"%.0f".format((base - delta).coerceAtLeast(0.0))} ${if (ar) "كم" else "km"}", t.third)
                    else t
                }
                "tripA", "tripB", "odometer" -> {
                    val base = summaryBaseValues[summaryKeys[i]] ?: Double.NaN
                    if (base.isFinite()) Triple(t.first,
                        "%.0f ".format(base + delta) + if (ar) "كم" else "km", t.third)
                    else t
                }
                else -> t
            }
        }
        dashboard.invalidate()
    }

    /**
     * كشف مسافة مشيها والتطبيق مقفول/البلوتوث فاصل، من فرق عداد العربية:
     * 01A6 لو رد، وإلا 0131 (من مسح الأعطال). لو عداد العربية زاد أكثر من
     * العداد الداخلي بفرق واضح، الزيادة مسافة غير متتبعة: تتسجل وتتخصم من
     * المدى عبر Trip A، بدون اختراع رقم. لو العداد نقص (مسح أعطال) نعيد
     * الأساس بس. الحد بصراحة: لو ما رد أي عداد، الفجوة ما بتتعرف.
     */
    private fun checkOdometerGap() {
        val counter = ExtraData.odometerKm ?: ExtraData.distSinceClearKm ?: return
        val src = if (ExtraData.odometerKm != null) "a6" else "31"
        val p = prefs()
        val internal = p.getFloat("internal_odo_km", 0f).toDouble()
        if (!p.contains("gap_base_counter_$src")) {
            p.edit().putFloat("gap_base_counter_$src", counter.toFloat())
                .putFloat("gap_base_internal_$src", internal.toFloat()).apply()
            return
        }
        val baseCounter = p.getFloat("gap_base_counter_$src", counter.toFloat()).toDouble()
        val baseInternal = p.getFloat("gap_base_internal_$src", internal.toFloat()).toDouble()
        if (counter < baseCounter - 0.5) {   // اتصفر/اتمسح: أساس جديد بس
            p.edit().putFloat("gap_base_counter_$src", counter.toFloat())
                .putFloat("gap_base_internal_$src", internal.toFloat()).apply()
            return
        }
        val counterDelta = counter - baseCounter
        val internalDelta = (internal - baseInternal).coerceAtLeast(0.0)
        val excess = counterDelta - internalDelta
        val tolerance = maxOf(1.5, counterDelta * 0.03)
        if (excess > tolerance) {
            val gap = excess.toFloat()
            p.edit()
                .putFloat("untracked_km_total", p.getFloat("untracked_km_total", 0f) + gap)
                .putFloat("last_gap_km", gap)
                .putLong("last_gap_at", System.currentTimeMillis())
                .putFloat("trip_a_km", p.getFloat("trip_a_km", 0f) + gap)
                .putFloat("trip_b_km", p.getFloat("trip_b_km", 0f) + gap)
                .putFloat("internal_odo_km", p.getFloat("internal_odo_km", 0f) + gap)
                .putFloat("gap_base_counter_$src", counter.toFloat())
                .putFloat("gap_base_internal_$src", p.getFloat("internal_odo_km", 0f) + gap)
                .apply()
            toast(if (S.arabic) "اتكشفت مسافة غير متتبعة ~${"%.0f".format(gap)} كم (مشي والتطبيق مقفول) واتخصمت من المدى"
                  else "Untracked distance ~${"%.0f".format(gap)} km detected and deducted from range")
        } else if (counterDelta > 50) {
            // إعادة أساس دورية عشان فرق معايرة صغير ما يتراكم كفجوة وهمية
            p.edit().putFloat("gap_base_counter_$src", counter.toFloat())
                .putFloat("gap_base_internal_$src", internal.toFloat()).apply()
        }
    }

    /** عدادات المسافة: من العربية إن ردت، والداخلي، والفجوات، وتصفير Trip B. */
    private fun showOdometer() {
        val ar = S.arabic
        val p = prefs()
        fun km(v: Double?) = v?.let { "%.1f km".format(it) } ?: "--"
        val msg = buildString {
            appendLine("Trip A: ${"%.1f".format(p.getFloat("trip_a_km", 0f))} km" +
                if (ar) " (من آخر تفويلة، يتصفر عند التفويل)" else " (since last fill)")
            appendLine("Trip B: ${"%.1f".format(p.getFloat("trip_b_km", 0f))} km")
            appendLine((if (ar) "العداد الداخلي المتراكم: " else "Internal accumulated: ") +
                "%.1f km".format(p.getFloat("internal_odo_km", 0f)))
            appendLine((if (ar) "عداد العربية 01A6: " else "ECU odometer 01A6: ") + km(ExtraData.odometerKm) +
                if (ExtraData.odometerKm == null && ExtraData.odoProbed)
                    if (ar) " (العربية ما ردت عليه)" else " (ECU did not reply)" else "")
            appendLine((if (ar) "من مسح الأعطال 0131: " else "Since codes cleared 0131: ") + km(ExtraData.distSinceClearKm))
            appendLine((if (ar) "ولمبة المكينة شغالة 0121: " else "MIL on 0121: ") + km(ExtraData.distMilKm))
            appendLine((if (ar) "مسافة غير متتبعة مكتشفة: " else "Untracked detected: ") +
                "%.1f km".format(p.getFloat("untracked_km_total", 0f)))
            appendLine()
            appendLine(if (ar) "المسافة مدمجة بدون ازدواج: كمبيوتر العربية والبلوتوث متصل، وGPS يكمل بس وقت الفصل. GPS برا مضمون عمليًا، في نفق/قبو ممكن يضعف. برادو 2006 غالبًا ما بيعرض عداد الكيلومترات ولا Trip A/B من الكمبيوتر، فالبديل العداد الداخلي + كشف الفجوة من 0131 لو رد؛ لو ما رد أي عداد، مشي والتطبيق مقفول ما بيتحسب."
                else "Merged distance, no double counting: ECU while Bluetooth connected, GPS only while disconnected. GPS is reliable outdoors, may weaken in tunnels/basements. A 2006 Prado usually does not expose odometer/Trip A/B; fallback is the internal counter plus gap detection from 0131 if it replies.")
        }
        AlertDialog.Builder(this)
            .setTitle(if (ar) "عدادات المسافة" else "Distance counters")
            .setMessage(msg)
            .setPositiveButton(if (ar) "صفّر Trip B" else "Reset Trip B") { _, _ ->
                prefs().edit().putFloat("trip_b_km", 0f).apply(); refreshSummary()
            }
            .setNegativeButton(S.cancel, null).showRtl()
    }

    private fun updateGearBtn() {
        if (!::settingsBtn.isInitialized) return
        val on = ObdHub.state.connected
        settingsBtn.setTextColor(if (on) 0xFF00E676.toInt() else 0xFF9AA7B4.toInt())
        if (on) settingsBtn.setShadowLayer(dp(10).toFloat(), 0f, 0f, 0xFF00E676.toInt())
        else settingsBtn.setShadowLayer(0f, 0f, 0f, Color.TRANSPARENT)
    }

    private var pendingSurvey = false
    override fun onResume() {
        super.onResume()
        // تجديد جدولة تنبيه الأذان مع كل رجوع (الشاشة بتطفي/تشتغل مع
        // السويتش والمنبهات ممكن تضيع؛ ولو جوه الخمس دقائق بينبّه طوالي)
        runCatching { PrayerAlert.schedule(this) }
        if (pendingSurvey) { pendingSurvey = false; showSurvey() }
    }

    override fun onPause() {
        saveMusicPosition()
        super.onPause()
    }

    private fun prefs() = getSharedPreferences("benprado", MODE_PRIVATE)

    // ---------- الشاشة الرئيسية القابلة للتخصيص + المشغل ----------
    private fun tileOptions(): List<String> =
        // v37 بطاقات بندر المقسومة: CT|BV، LTFT|STFT، km/L|L/100km،
        // وL/100km في محل البطارية (البطارية ما عادت بطاقة مستقلة).
        listOf("coolant", "maf", "ltft", "throttle", "kml", "l100", "fuelLevel", "range", "tripA", "tripB", "odometer") +
            ExtraPids.all.map { it.code }
    private fun tileLabel(key: String): String {
        val ar = S.arabic
        return when (key) {
            "coolant" -> "CT | BV"; "maf" -> S.maf; "stft" -> S.stft; "ltft" -> "LTFT | STFT"
            "throttle" -> S.throttle; "battery" -> S.battery
            "kml" -> "km/L | L/100km"
            "l100" -> "L/100km"
            "range" -> if (ar) "مدى الوقود" else "Fuel range"
            "fuelLevel" -> if (ar) "البنزين" else "Fuel"
            "tripA" -> "Trip A"
            "tripB" -> "Trip B"
            "odometer" -> if (ar) "عداد المسافة الداخلي" else "Internal odometer"
            else -> ExtraPids.byCode(key)?.label ?: key
        }
    }
    /** L/100km شغالة في السلنسي: ماشية = لتر/100كم، واقفة والمحرك شغال =
     *  لتر/ساعة بنفس البطاقة (L/100 عند سرعة صفر غير معرّفة رياضيًا). */
    private fun l100Text(st: PradoState): String {
        if (!st.connected || st.maf <= 0) return "--"
        return if (st.speed >= 5) {
            val raw = FuelCalc.kmPerLiter(st.maf, st.speed)?.takeIf { it in 1.0..30.0 }
            if (raw != null) lastKml = if (lastKml == null) raw else lastKml!! * 0.7 + raw * 0.3
            val kml = raw?.let { lastKml ?: it }
            kml?.let { "%.1f".format(100.0 / it) } ?: "--"
        } else if (st.rpm > 400) {
            "%.1f L/h".format(FuelCalc.litersPerHour(st.maf))
        } else "--"
    }

    private fun tileValue(key: String, st: PradoState): Triple<String, String, Int> {
        val ar = S.arabic
        return when (key) {
            // بطاقة مقسومة: حرارة المبرد CT | جهد البطارية BV
            "coolant" -> Triple(tileLabel(key),
                "${FuelCalc.tempDisplay(st.coolant)} | ${st.voltage.ifBlank { "--" }}",
                if (st.coolant >= 98) 0xFFFF5252.toInt() else 0)
            "maf" -> Triple(tileLabel(key), "%.1f ".format(st.maf) + if (ar) "غ/ث" else "g/s", 0)
            "stft" -> Triple(tileLabel(key), "%.1f%%".format(st.stft), if (kotlin.math.abs(st.stft) > 10) 0xFFFF5252.toInt() else 0)
            // بطاقة مقسومة: LTFT | STFT
            "ltft" -> Triple(tileLabel(key),
                "%.1f%% | %.1f%%".format(st.ltft, st.stft),
                if (kotlin.math.abs(st.ltft) > 10 || kotlin.math.abs(st.stft) > 10) 0xFFFF5252.toInt() else 0)
            "throttle" -> Triple(tileLabel(key), if (st.throttle >= 0) "%.0f%%".format(st.throttle) else "--", if (st.throttle >= 70) 0xFFFF5252.toInt() else 0)
            "battery" -> Triple(tileLabel(key), st.voltage, 0)
            // L/100km في محل البطارية
            "l100" -> Triple(tileLabel(key), l100Text(st), 0)
            // بطاقة استهلاك مقسومة: km/L | L/100km
            "kml" -> {
                val raw = if (st.connected && st.speed >= 5)
                    FuelCalc.kmPerLiter(st.maf, st.speed)?.takeIf { it in 1.0..30.0 } else null
                if (raw != null) lastKml = if (lastKml == null) raw else lastKml!! * 0.7 + raw * 0.3
                val kml = raw?.let { lastKml ?: it }
                val color = when {
                    kml == null -> 0xFF9AA7B4.toInt()
                    kml >= 7.0 -> 0xFF00E676.toInt()
                    else -> 0xFFFF9800.toInt()
                }
                Triple(tileLabel(key),
                    "${kml?.let { "%.1f".format(it) } ?: "--"} | ${l100Text(st)}", color)
            }
            "fuelLevel" -> {
                val lvl = ExtraData.values["012F"]
                Triple(tileLabel(key), lvl?.let { "%.0f%%".format(it) } ?: dashboard.rangeLine, when { lvl == null -> 0xFFFFD600.toInt(); lvl < 15 -> 0xFFFF5252.toInt(); lvl < 30 -> 0xFFFFD600.toInt(); else -> 0xFF00E676.toInt() })
            }
            "range" -> Triple(tileLabel(key), dashboard.rangeLine.ifBlank { "--" }, 0xFFFFD600.toInt())
            "tripA" -> Triple("Trip A", "%.0f ".format(prefs().getFloat("trip_a_km", 0f)) + if (ar) "كم" else "km", 0)
            "tripB" -> Triple("Trip B", "%.0f ".format(prefs().getFloat("trip_b_km", 0f)) + if (ar) "كم" else "km", 0)
            "odometer" -> Triple(tileLabel(key),
                (ExtraData.odometerKm ?: prefs().getFloat("internal_odo_km", 0f).toDouble())
                    .let { "%.0f ".format(it) + if (ar) "كم" else "km" }, 0)
            else -> {
                val def = ExtraPids.byCode(key)
                if (def == null) Triple(key, "--", 0)
                else Triple(def.label, ExtraData.values[def.code]?.let { v ->
                    (if (v == v.toLong().toDouble() && kotlin.math.abs(v) >= 10) v.toLong().toString() else "%.1f".format(v)) +
                        if (def.unit.isEmpty()) "" else " " + def.unitLabel
                } ?: "--", if (key == "012F") 0xFFFFD600.toInt() else 0)
            }
        }
    }
    private fun homeTiles(): List<String> =
        // ترحيل v37: البطارية المستقلة -> L/100km في محلها، وSTFT المستقلة
        // -> بطاقة LTFT المقسومة، بدون ما بندر يعيد التخصيص.
        (prefs().getString("home_tiles", null)?.split(",")?.filter { it.isNotBlank() }
            ?.map { when (it) { "battery" -> "l100"; "stft" -> "ltft"; else -> it } }
            ?.distinct()
            ?: listOf("coolant", "maf", "kml", "ltft", "throttle", "l100")).take(6)
    private fun updateDashboardData(st: PradoState) {
        dashboard.tilesData = homeTiles().map { tileValue(it, st) }
    }
    private fun summaryOptions() = listOf("lastTrip", "range", "lastFill", "kml", "tripA", "tripB", "odometer", "fillAmount")
    private fun summaryLabel(key: String): String {
        val ar = S.arabic
        return when (key) {
            "lastTrip" -> if (ar) "آخر رحلة" else "Last trip"
            "range" -> if (ar) "مدى الوقود" else "Fuel range"
            "lastFill" -> if (ar) "آخر تفويلة" else "Last fill"
            "kml" -> if (ar) "الاستهلاك كم/لتر" else "Consumption km/L"
            "tripA" -> "Trip A"
            "tripB" -> "Trip B"
            "odometer" -> if (ar) "عداد المسافة" else "Odometer"
            "fillAmount" -> if (ar) "قيمة آخر تفويلة" else "Last fill amount"
            else -> key
        }
    }
    private fun homeSummary(): List<String> =
        (prefs().getString("home_summary", null)?.split(",")?.filter { it.isNotBlank() }
            ?: listOf("lastTrip", "range", "lastFill")).take(3)

    private fun showCustomizeMenu() {
        val ar = S.arabic
        AlertDialog.Builder(this)
            .setTitle(if (ar) "تخصيص الشاشة الرئيسية" else "Customize home screen")
            .setItems(arrayOf(
                if (ar) "بيانات النص (6 بلاطات)" else "Middle data (6 tiles)",
                if (ar) "شريط تحت (آخر رحلة / مدى / آخر تفويلة)" else "Bottom strip (last trip / range / last fill)"
            )) { _, which -> if (which == 0) pickTiles() else pickSummary() }
            .setNegativeButton(S.cancel, null).showRtl()
    }
    private fun pickTiles() {
        val ar = S.arabic
        val keys = tileOptions().distinct()
        val labels = keys.map { tileLabel(it) }.toTypedArray()
        val chosen = homeTiles().toMutableSet()
        val checked = keys.map { it in chosen }.toBooleanArray()
        AlertDialog.Builder(this)
            .setTitle(if (ar) "اختر 6 بيانات تطلع في النص" else "Pick 6 values for the middle")
            .setMultiChoiceItems(labels, checked) { _, which, isChecked ->
                if (isChecked) chosen.add(keys[which]) else chosen.remove(keys[which])
            }
            .setPositiveButton(S.ok) { _, _ ->
                val list = keys.filter { it in chosen }.take(6)
                if (list.isEmpty()) { toast(if (ar) "اختر واحدة على الأقل" else "Pick at least one"); return@setPositiveButton }
                prefs().edit().putString("home_tiles", list.joinToString(",")).apply()
                updateDashboardData(ObdHub.state); dashboard.invalidate()
            }
            .setNegativeButton(S.cancel, null).showRtl()
    }
    private fun pickSummary(slot: Int = -1) {
        val ar = S.arabic
        val keys = summaryOptions()
        if (slot >= 0) {
            AlertDialog.Builder(this)
                .setTitle(if (ar) "الخانة ${slot + 1} تحت" else "Bottom slot ${slot + 1}")
                .setItems(keys.map { summaryLabel(it) }.toTypedArray()) { _, which ->
                    val cur = homeSummary().toMutableList()
                    while (cur.size < 3) cur.add(keys[cur.size % keys.size])
                    cur[slot] = keys[which]
                    prefs().edit().putString("home_summary", cur.joinToString(",")).apply()
                    refreshSummary()
                }
                .setNegativeButton(S.cancel, null).showRtl()
            return
        }
        // اختيار 3 بالترتيب: خانة خانة
        pickSummary(0)
    }
    private fun onDashboardZone(zone: String) {
        when {
            zone == "music_play" -> toggleMusic()
            zone == "music_next" -> stepTrack(1)
            zone == "music_prev" -> stepTrack(-1)
            zone == "music_list" || zone == "music_art" -> showPlaylist()
            zone.startsWith("long_tile") -> pickTiles()
            zone.startsWith("long_summary") -> pickSummary(zone.removePrefix("long_summary").toIntOrNull() ?: 0)
            zone.startsWith("summary") -> pickSummary(zone.removePrefix("summary").toIntOrNull() ?: 0)
        }
    }

    // مشغل ملفات صوتية من الجهاز نفسه (قرآن/موسيقى محفوظة في الشاشة أو التلفون)
    private fun audioPermission(): String? = when {
        Build.VERSION.SDK_INT >= 33 -> Manifest.permission.READ_MEDIA_AUDIO
        Build.VERSION.SDK_INT >= 23 -> Manifest.permission.READ_EXTERNAL_STORAGE
        else -> null
    }
    private fun loadTracks(): List<Track> {
        val out = mutableListOf<Track>()
        runCatching {
            val uri = MediaStore.Audio.Media.EXTERNAL_CONTENT_URI
            val cols = arrayOf(MediaStore.Audio.Media._ID, MediaStore.Audio.Media.TITLE, MediaStore.Audio.Media.ARTIST)
            // كل الصوتيات: قرآن ومحاضرات مصنفة غير موسيقى غالبًا
            contentResolver.query(uri, cols, null, null,
                "${MediaStore.Audio.Media.TITLE} ASC")?.use { cur ->
                while (cur.moveToNext() && out.size < 500) {
                    val id = cur.getLong(0)
                    out.add(Track(Uri.withAppendedPath(uri, id.toString()),
                        cur.getString(1) ?: "—", cur.getString(2) ?: ""))
                }
            }
        }
        return out
    }
    private fun ensureTracks(): Boolean {
        val perm = audioPermission()
        if (perm != null && checkSelfPermission(perm) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(perm), 55)
            toast(if (S.arabic) "فعّل إذن الصوتيات عشان المشغل يلقى ملفاتك" else "Allow audio access so the player finds your files")
            return false
        }
        if (tracks.isEmpty()) tracks = loadTracks()
        if (tracks.isEmpty()) {
            toast(if (S.arabic) "ما لقينا ملفات صوتية في الجهاز" else "No audio files found on this device")
            return false
        }
        return true
    }
    /** حفظ آخر مقطع (بالرابط، ثابت لو ترتيب المكتبة اتغير) وآخر ثانية. */
    private fun saveMusicPosition() {
        val p = player ?: return
        if (trackIdx !in tracks.indices) return
        runCatching {
            prefs().edit()
                .putInt("music_track_idx", trackIdx)
                .putString("music_track_uri", tracks[trackIdx].uri.toString())
                .putInt("music_position_ms", p.currentPosition.coerceAtLeast(0))
                .apply()
        }
    }
    private fun playTrack(idx: Int, resumeMs: Int = 0) {
        if (!ensureTracks()) return
        saveMusicPosition() // موضع المقطع الحالي قبل الانتقال لغيره
        trackIdx = ((idx % tracks.size) + tracks.size) % tracks.size
        val tr = tracks[trackIdx]
        prefs().edit().putInt("music_track_idx", trackIdx)
            .putString("music_track_uri", tr.uri.toString())
            .putInt("music_position_ms", resumeMs.coerceAtLeast(0)).apply()
        runCatching {
            musicSaveHandler.removeCallbacks(musicSaveTick)
            player?.release()
            player = MediaPlayer().apply {
                setDataSource(this@MainActivity, tr.uri)
                setOnCompletionListener {
                    // المقطع خلص: الموضع صفر، والتالي يبدأ من أوله
                    prefs().edit().putInt("music_position_ms", 0).apply()
                    stepTrack(1)
                }
                prepare()
                // استرجاع آخر ثانية (بهامش ثانيتين من النهاية عشان ما يقفز للتالي)
                if (resumeMs > 0 && duration > 0)
                    seekTo(resumeMs.coerceIn(0, maxOf(0, duration - 2000)))
                start()
            }
            musicSaveHandler.postDelayed(musicSaveTick, 2000)
            dashboard.musicTitle = tr.title; dashboard.musicArtist = tr.artist
            dashboard.musicPlaying = true
            dashboard.musicArt = runCatching {
                val mmr = MediaMetadataRetriever()
                mmr.setDataSource(this@MainActivity, tr.uri)
                val pic = mmr.embeddedPicture
                mmr.release()
                pic?.let { android.graphics.BitmapFactory.decodeByteArray(it, 0, it.size) }
            }.getOrNull()
            dashboard.invalidate()
        }.onFailure {
            runCatching { player?.release() }; player = null
            dashboard.musicPlaying = false; dashboard.invalidate()
            toast(if (S.arabic) "ما قدرنا نشغّل الملف" else "Could not play this file")
        }
    }
    private fun autoPlayMusic() {
        if (musicAutoStarted) return
        musicAutoStarted = true
        runCatching {
            val am = getSystemService(Context.AUDIO_SERVICE) as android.media.AudioManager
            am.setStreamVolume(android.media.AudioManager.STREAM_MUSIC, 3, 0)
        }
        android.os.Handler(mainLooper).postDelayed({
            if (player?.isPlaying != true && ensureTracks()) {
                // آخر مقطع بالرابط أولًا (الترتيب ممكن يتغير)، ثم الرقم،
                // ويبدأ من آخر ثانية محفوظة ما من الأول.
                val savedUri = prefs().getString("music_track_uri", null)
                val byUri = tracks.indexOfFirst { it.uri.toString() == savedUri }
                val idx = if (byUri >= 0) byUri else prefs().getInt("music_track_idx", 0)
                playTrack(idx, prefs().getInt("music_position_ms", 0))
            }
        }, 1500)
    }
    private fun toggleMusic() {
        val p = player
        if (p == null) {
            if (ensureTracks()) {
                val savedUri = prefs().getString("music_track_uri", null)
                val byUri = tracks.indexOfFirst { it.uri.toString() == savedUri }
                playTrack(if (byUri >= 0) byUri else if (trackIdx >= 0) trackIdx
                          else prefs().getInt("music_track_idx", 0),
                          prefs().getInt("music_position_ms", 0))
            }
            return
        }
        runCatching {
            if (p.isPlaying) { p.pause(); dashboard.musicPlaying = false; saveMusicPosition() }
            else { p.start(); dashboard.musicPlaying = true }
            dashboard.invalidate()
        }
    }
    private fun stepTrack(dir: Int) {
        if (!ensureTracks()) return
        playTrack(if (trackIdx < 0) 0 else trackIdx + dir)
    }
    private fun showPlaylist() {
        if (!ensureTracks()) return
        AlertDialog.Builder(this)
            .setTitle(if (S.arabic) "🎵 قائمة التشغيل" else "🎵 Playlist")
            .setItems(tracks.map { if (it.artist.isBlank()) it.title else "${it.title} — ${it.artist}" }.toTypedArray()) { _, which ->
                playTrack(which)
            }
            .setNegativeButton(S.cancel, null).showRtl()
    }

    /** الوقود بند واحد: سجل التفويل + إعدادات الوقود والوحدات جواه. */
    private fun showFuelMenu() {
        val ar = S.arabic
        AlertDialog.Builder(this)
            .setTitle(if (ar) "⛽ الوقود" else "⛽ Fuel")
            .setItems(arrayOf(
                if (ar) "تفويلة جديدة" else "New fill-up",
                if (ar) "سجل التفويل" else "Fuel log",
                if (ar) "إعدادات الوقود والوحدات" else "Fuel & units settings"
            )) { _, which ->
                when (which) { 0 -> showFuelEntry(); 1 -> showFuelLog(); else -> showFuelSettings() }
            }
            .setNegativeButton(S.cancel, null).showRtl()
    }

    /** مزامنة Google Sheet automatic: كل ما يدخل النت، بدون زر ولا كلام في الواجهة. */
    private fun registerAutoSheetSync() {
        if (netCallback != null) return
        val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return
        val cb = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) { syncSheet(manual = false) }
        }
        netCallback = cb
        runCatching {
            cm.registerNetworkCallback(
                NetworkRequest.Builder().addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET).build(), cb)
        }
        // ولو النت موجود أصلًا عند الفتح
        syncSheet(manual = false)
    }


    /** قسم الصلاة والأذان: موقع + مواقيت اليوم + تنبيه قبل الأذان بـ5 دقائق + صوت. */
    private fun showPrayerSettings() {
        val ar = S.arabic
        val day = PrayerAlert.today(this)
        val fmt = java.text.SimpleDateFormat("HH:mm", java.util.Locale.US)
        val (nextName, nextAt) = PrayerAlert.nextPrayer(this)
        val on = PrayerAlert.enabled(this)
        val soundLabel = when (PrayerAlert.sound(this)) {
            "tone" -> if (ar) "نغمة تنبيه" else "Notification tone"
            "silent" -> if (ar) "بدون صوت (إشعار بس)" else "Silent (notification only)"
            else -> if (ar) "«الله أكبر» بصوت عربي من الجهاز" else "\u201cAllahu Akbar\u201d device Arabic voice"
        }
        val times = day.list().joinToString("\n") { (n, t) -> "$n  ${fmt.format(java.util.Date(t))}" }
        val (yr, yrDays) = PrayerAlert.yearInfo(this)
        val msg = if (ar) """
الموقع: ${PrayerAlert.locName(this)}
(${ "%.4f".format(PrayerAlert.lat(this))}، ${"%.4f".format(PrayerAlert.lon(this))})

مواقيت اليوم (حساب محلي بطريقة قطر):
$times

الصلاة الجاية: $nextName ${fmt.format(java.util.Date(nextAt))}
مواقيت سنة $yr كاملة محفوظة داخل التطبيق ($yrDays يوم، بدون تحديث يومي)
التنبيه قبل الأذان بـ5 دقائق: ${if (on) "مفعّل ✓" else "موقوف"} (التنبيه الجاي ${fmt.format(java.util.Date(nextAt - 5 * 60_000L))})
الصوت: $soundLabel

المواقيت محسوبة على الجهاز بدون نت، وقد تختلف دقيقة أو دقيقتين عن جدول الأوقاف. صوت «الله أكبر» من نطق الجهاز العربي؛ ما في تسجيل أذان حرمي مضمّن لعدم وضوح ترخيص التسجيلات الجاهزة.
""".trimIndent() else """
Location: ${PrayerAlert.locName(this)}
(${ "%.4f".format(PrayerAlert.lat(this))}, ${"%.4f".format(PrayerAlert.lon(this))})

Today (local Qatar-method calculation):
$times

Next prayer: $nextName ${fmt.format(java.util.Date(nextAt))}
Full year $yr saved in-app ($yrDays days, no daily update)
Alert 5 minutes before adhan: ${if (on) "On ✓" else "Off"} (next alert ${fmt.format(java.util.Date(nextAt - 5 * 60_000L))})
Sound: $soundLabel

Times are calculated on-device, no internet, and may differ by a minute or two from the Awqaf table. The voice is the device Arabic TTS; no Haram adhan recording is bundled because ready recordings' licensing is unclear.
""".trimIndent()
        lateinit var dlg: AlertDialog
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; setPadding(dp(20), dp(12), dp(20), dp(8))
        }
        col.addView(TextView(this).apply {
            text = msg; textSize = 16f; setTextColor(0xFFF4F1EA.toInt())
            setPadding(0, 0, 0, dp(12))
        })
        fun btn(label: String, action: () -> Unit) {
            col.addView(Button(this).apply {
                text = label; textSize = 17f; isAllCaps = false
                layoutParams = LinearLayout.LayoutParams(-1, dp(56)).apply { bottomMargin = dp(10) }
                setOnClickListener { action() }
            })
        }
        btn(if (on) (if (ar) "إيقاف تنبيه قبل الأذان" else "Turn pre-adhan alert off")
            else (if (ar) "تفعيل تنبيه قبل الأذان بـ5 دقائق" else "Turn 5-minute pre-adhan alert on")) {
            PrayerAlert.setEnabled(this, !on); dlg.dismiss(); showPrayerSettings()
        }
        btn(if (ar) "الصوت: $soundLabel" else "Sound: $soundLabel") {
            val next = when (PrayerAlert.sound(this)) {
                "tts" -> "tone"; "tone" -> "silent"; else -> "tts"
            }
            PrayerAlert.setSound(this, next); dlg.dismiss(); showPrayerSettings()
        }
        btn(if (ar) "تجربة الصوت الآن" else "Test sound now") {
            PrayerAlert.playSound(this)
        }
        btn(if (ar) "🔄 تحديث الموقع والمواقيت (GPS)" else "🔄 Update location & times (GPS)") {
            if (updatePrayerLocationFromGps()) { dlg.dismiss(); showPrayerSettings() }
        }
        btn(if (ar) "🔄 تجديد مواقيت السنة كاملة" else "🔄 Regenerate full-year times") {
            val days = PrayerAlert.ensureYear(this, force = true)
            PrayerAlert.schedule(this)
            toast(if (ar) "اتجددت مواقيت السنة ($days يوم) ✓" else "Year times regenerated ($days days) ✓")
            dlg.dismiss(); showPrayerSettings()
        }
        val scroll = ScrollView(this).apply { addView(col) }
        dlg = AlertDialog.Builder(this)
            .setTitle(if (ar) "🕌 الصلاة والأذان" else "🕌 Prayer & adhan")
            .setView(scroll).setNegativeButton(S.cancel, null).create()
        dlg.showRtl()
    }

    @SuppressLint("MissingPermission")
    private fun updatePrayerLocationFromGps(): Boolean {
        if (checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) !=
                PackageManager.PERMISSION_GRANTED) {
            requestNeededPermissions(); startGps()
            toast(if (S.arabic) "فعّل إذن الموقع ثم جرّب التحديث تاني"
                  else "Allow location, then try updating again")
            return false
        }
        startGps()
        val lm = getSystemService(Context.LOCATION_SERVICE) as? LocationManager
        val loc = listOf(LocationManager.GPS_PROVIDER, LocationManager.NETWORK_PROVIDER)
            .mapNotNull { runCatching { lm?.getLastKnownLocation(it) }.getOrNull() }
            .maxByOrNull { it.time }
        if (loc == null) {
            toast(if (S.arabic) "لسه ما في موقع GPS — المواقيت على الريان، جرّب بعد لحظة"
                  else "No GPS fix yet — times stay on Al Rayyan, try again shortly")
            return false
        }
        PrayerAlert.saveLocation(this, loc.latitude, loc.longitude,
            if (S.arabic) "موقع GPS الحالي" else "Current GPS location")
        toast(if (S.arabic) "اتحدث الموقع والمواقيت ✓" else "Location & times updated ✓")
        return true
    }


    /**
     * تتبع العربية من GPS الشاشة: كل مستخدم يدخل رقمه ورمز الربط ورابط سيرفره
     * بنفسه بعد التثبيت (ما في رقم ثابت)، ونفس الرمز يدخله في تطبيق التلفون.
     */
    private fun showAbout() {
        val ar = S.arabic
        val msg = if (ar)
            "برادو بن — قارئ OBD2 لبرادو 4 و6 سلندر عبر ELM327 بلوتوث.\n\nالمطور: بندر\nالإصدار: ${BuildConfig.VERSION_NAME}\n\nجميع الحقوق محفوظة © بندر"
        else
            "Ben Prado — OBD2 reader for Prado 2006 GX via ELM327 Bluetooth.\n\nDeveloper: Bndr\nVersion: ${BuildConfig.VERSION_NAME}\n\nAll rights reserved © Bndr"
        AlertDialog.Builder(this)
            .setTitle(if (ar) "عن التطبيق" else "About")
            .setMessage(msg)
            .setPositiveButton(S.ok, null).showRtl()
    }

    private fun showTrackingSettings() {
        val ar = S.arabic; val p = prefs()
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; setPadding(dp(20), dp(8), dp(20), dp(8))
        }
        fun field(hint: String, value: String, phone: Boolean = false) = EditText(this).apply {
            this.hint = hint; setSingleLine(true); setText(value)
            if (phone) inputType = android.text.InputType.TYPE_CLASS_PHONE
            layoutParams = LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(8) }
        }
        val lastFix = p.getLong("track_last_fix", 0)
        val info = if (ar) """
الحالة: ${if (CarTracker.enabled(this)) "التتبع شغال ✓" else "التتبع موقوف"}${if (p.getBoolean("track_parked", false)) " • تنبيه الحركة شغال" else ""}
آخر موقع: ${if (lastFix > 0) SimpleDateFormat("HH:mm:ss", Locale.US).format(Date(lastFix)) else "لسه ما في"} • نقاط منتظرة الإرسال: ${CarTracker.queuedCount(this)}

كل مستخدم يدخل رقم تلفونه ورمز ربط من عنده هنا، ويدخل نفس الرمز في تطبيق التلفون عشان يشوف العربية. السيرفر الافتراضي حق أنور شغال automatic بدون ما تدخل حاجة، وتقدر تغيّره يدويًا تحت لو عايز. الموقع بيترسل أول ما الشاشة تلقى نت؛ ولو ما في نت النقاط بتتحفظ وتترسل لما يرجع.

⚠️ حدود صريحة: التتبع شغال والشاشة شغالة وفيها كهرباء وبرادو بن مفتوح. الشاشة طافية أو البطارية مفصولة أو ما في نت = ما في موقع جديد يوصل تلفونك. للتتبع والعربية مطفية وواقفة لازم جهاز GPS منفصل بشريحة وبطارية.
""".trimIndent() else """
Status: ${if (CarTracker.enabled(this)) "Tracking on ✓" else "Tracking off"}${if (p.getBoolean("track_parked", false)) " • movement alert on" else ""}
Last fix: ${if (lastFix > 0) SimpleDateFormat("HH:mm:ss", Locale.US).format(Date(lastFix)) else "none yet"} • queued points: ${CarTracker.queuedCount(this)}

Each user enters their own phone number and a pairing code here, and the same code in the phone app. The default Anwr server works automatically, nothing to enter, and you can change it manually below. Location is sent as soon as the head unit has internet; offline points are stored and sent when internet returns.

⚠️ Honest limits: tracking works while the head unit is powered and Ben Prado is open. Screen off, battery disconnected, or no internet = no new location reaches your phone. Tracking a parked, switched-off car needs a separate GPS device with SIM and battery.
""".trimIndent()
        col.addView(TextView(this).apply {
            text = info; textSize = 15f; setTextColor(0xFFF4F1EA.toInt()); setPadding(0, 0, 0, dp(10))
        })
        val phoneF = field(if (ar) "رقم تلفونك" else "Your phone number", userPhone(), phone = true)
        val codeF = field(if (ar) "رمز الربط (نفسه في تطبيق التلفون)" else "Pairing code (same in phone app)",
            p.getString("track_code", "") ?: "")
        val urlF = field(if (ar) "رابط السيرفر (الافتراضي حق أنور — غيّره يدويًا لو عايز)" else "Server URL (Anwr default - change manually if you want)",
            CarTracker.serverUrl(this))
        col.addView(phoneF); col.addView(codeF); col.addView(urlF)
        lateinit var dlg: AlertDialog
        fun btn(label: String, action: () -> Unit) {
            col.addView(Button(this).apply {
                text = label; textSize = 17f; isAllCaps = false
                layoutParams = LinearLayout.LayoutParams(-1, dp(54)).apply { bottomMargin = dp(8) }
                setOnClickListener { action() }
            })
        }
        fun saveFields() {
            p.edit()
                .putString("user_phone", phoneF.text.toString().trim())
                .putString("track_code", codeF.text.toString().trim())
                .putString("track_server_url", urlF.text.toString().trim())
                .apply()
        }
        btn(if (CarTracker.enabled(this)) (if (ar) "إيقاف التتبع" else "Turn tracking off")
            else (if (ar) "تشغيل التتبع" else "Turn tracking on")) {
            saveFields()
            val on = !CarTracker.enabled(this)
            p.edit().putBoolean("track_enabled", on).apply()
            if (on) startGps()
            dlg.dismiss(); showTrackingSettings()
        }
        btn(if (p.getBoolean("track_parked", false))
                (if (ar) "إلغاء تنبيه الحركة" else "Cancel movement alert")
            else (if (ar) "🅿️ وضع الوقوف: نبّهني لو العربية اتحركت" else "🅿️ Parked mode: alert if car moves")) {
            saveFields()
            if (p.getBoolean("track_parked", false)) {
                p.edit().putBoolean("track_parked", false).apply()
            } else {
                val lat = p.getString("track_last_lat", null); val lon = p.getString("track_last_lon", null)
                if (lat == null || lon == null) {
                    toast(if (ar) "انتظر أول موقع GPS" else "Wait for first GPS fix"); return@btn
                }
                p.edit().putBoolean("track_parked", true)
                    .putString("track_anchor_lat", lat).putString("track_anchor_lon", lon).apply()
            }
            dlg.dismiss(); showTrackingSettings()
        }
        btn(if (ar) "احفظ وجرّب الإرسال" else "Save & test sending") {
            saveFields()
            toast(if (ar) "جاري التجربة…" else "Testing…")
            CarTracker.testSend(this) { ok, sent ->
                runOnUiThread {
                    toast(when {
                        ok -> if (ar) "✅ الإرسال شغال (اترسلت $sent نقطة)" else "✅ Sending works ($sent points sent)"
                        urlF.text.isBlank() -> if (ar) "رابط السيرفر فاضي" else "Server URL is empty"
                        !CarTracker.hasInternet(this) -> if (ar) "ما في نت هسي — النقاط محفوظة" else "No internet now — points stored"
                        else -> if (ar) "❌ السيرفر ما رد — راجع الرابط والرمز" else "❌ Server did not respond — check URL/code"
                    })
                }
            }
        }
        btn(if (ar) "شارك آخر موقع" else "Share last location") {
            val lat = p.getString("track_last_lat", null); val lon = p.getString("track_last_lon", null)
            if (lat == null || lon == null) {
                toast(if (ar) "لسه ما في موقع" else "No location yet")
            } else {
                startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).apply {
                    type = "text/plain"
                    putExtra(Intent.EXTRA_TEXT,
                        (if (ar) "موقع العربية: " else "Car location: ") + "https://maps.google.com/?q=$lat,$lon")
                }, if (ar) "شارك الموقع" else "Share location"))
            }
        }
        dlg = AlertDialog.Builder(this)
            .setTitle(if (ar) "📍 تتبع العربية GPS" else "📍 Car GPS tracking")
            .setView(ScrollView(this).apply { addView(col) })
            .setNegativeButton(S.cancel, null).create()
        dlg.showRtl()
    }

    private fun showPrivacy() {
        val ar = S.arabic
        val msg = if (ar) """
سياسة خصوصية «برادو بن»

١. البيانات محلية بالكامل: بيانات سيارتك ورحلاتك وإعداداتك تُحفظ على هاتفك/شاشتك فقط، ولا تُرسل إلى أي سيرفر.
٢. لا حسابات ولا تسجيل: التطبيق لا يطلب اسمك أو بريدك أو رقمك.
٣. لا تتبّع ولا إعلانات: لا أدوات تحليلات ولا إعلانات ولا بيع بيانات.
٤. المشاركة باختيارك فقط: تقرير «حلّل بالذكاء الاصطناعي» لا يُرسل إلا عندما تضغط الزر وتختار بنفسك أين تبعته.
٥. إذن البلوتوث للاتصال بقطعة ELM327، وإذن الموقع لتسجيل مسار رحلاتك GPS على جهازك. تتبع العربية اختياري وموقوف افتراضيًا: لو فعّلته وحطيت رمز الربط، موقعك بيترسل للسيرفر الافتراضي حق أنور (أو رابط تغيّره يدويًا) عشان تشوفه في تلفونك؛ بدون تفعيل ما بيترسل أي موقع.
٦. إحصاءات صفحة الإدارة (مرات الفتح/التحليل/الرحلات ونتائج الاستبيان) محلية على جهازك فقط. إحصاءات كل المستخدمين تحتاج سيرفرًا لاحقًا ولن تُفعَّل إلا بموافقتك الصريحة.
٧. المشغل الصوتي: يقرأ ملفاتك الصوتية من جهازك بإذنك ويشغّلها محليًا، لا يرفعها ولا يشاركها.
٨. مزامنة Google Sheet (اختيارية): لو حطيت رابط المزامنة في الإدارة، تُرسل تقارير رحلاتك وتفويلاتك لذلك الرابط فقط تلقائيًا عند وجود نت. بدون رابط لا يُرسل شيء.
٩. سعر بنزين 91: عند وجود نت يقرأ التطبيق الإعلان الرسمي الشهري لقطر للطاقة من موقع وكالة الأنباء القطرية (قنا) فقط، دون إرسال أي بيانات عنك أو سيارتك. بدون نت يبقى آخر سعر محفوظ، وتعديلك اليدوي لا يُستبدل في نفس الشهر.
١٠. حذف البيانات: مسح بيانات التطبيق من إعدادات أندرويد يحذف كل شيء نهائيًا.

المطور: بندر — جميع الحقوق محفوظة.
""".trimIndent() else """
Ben Prado Privacy Policy

1. Fully local data: your car data, trips and settings stay on your phone/head unit only and are never sent to any server.
2. No accounts: the app never asks for your name, email or number.
3. No tracking or ads: no analytics, no advertising, no data selling.
4. Sharing only by your choice: the AI-analysis report is sent only when you tap the button and choose where to send it.
5. Bluetooth connects to the ELM327 adapter; location records your trip GPS track on your device. Car tracking is optional and off by default: if you enable it and enter a pairing code, your location is sent to the default Anwr server (or a URL you change manually) so you can see it on your phone; without enabling it, no location is sent.
6. Admin-page statistics (opens/analyses/trips and survey answers) are local to your device. Statistics across all users would require a server later and will only be enabled with your explicit consent.
7. Audio player: reads your audio files on your device with your permission and plays them locally; nothing is uploaded or shared.
8. Google Sheet sync (optional): if you set a sync URL in Admin, trip/fuel reports are sent only to that URL automatically when online. Without a URL, nothing is sent.
9. Petrol 91 price: when online, the app only reads QatarEnergy's official monthly announcement from the Qatar News Agency (QNA) website, sending no data about you or your car. Offline it keeps the last saved price, and your manual edit is not replaced within the same month.
10. Deleting data: clearing the app data in Android settings deletes everything permanently.

Developer: Bndr — All rights reserved.
""".trimIndent()
        AlertDialog.Builder(this)
            .setTitle(if (ar) "سياسة الخصوصية" else "Privacy policy")
            .setMessage(msg).setPositiveButton(S.ok, null).showRtl()
    }

    /** صفحة إدارة بندر: إحصاءات محلية على هذا الجهاز فقط. */
    private fun showAdmin() {
        val ar = S.arabic; val p = prefs()
        val trips = TripRecorder.listTrips().size + if (TripRecorder.current != null) 1 else 0
        val msg = if (ar) """
إحصاءات محلية (هذا الجهاز فقط):
• مرات فتح التطبيق: ${p.getInt("stat_opens", 0)}
• مرات التحليل بالذكاء الاصطناعي: ${p.getInt("stat_analyses", 0)}
• الرحلات المسجلة: $trips

استبيان «هل اتعالجت مشكلتك؟»:
• نعم: ${p.getInt("survey_yes", 0)}
• جزئيًا: ${p.getInt("survey_partial", 0)}
• لا: ${p.getInt("survey_no", 0)}

تنبيه صريح: دي إحصاءات جهازك أنت بس. إحصاءات كل المستخدمين تحتاج سيرفرًا لاحقًا، وما حتتفعل إلا بموافقتك.
""".trimIndent() else """
Local statistics (this device only):
• App opens: ${p.getInt("stat_opens", 0)}
• AI analyses: ${p.getInt("stat_analyses", 0)}
• Recorded trips: $trips

Survey "Was your problem solved?":
• Yes: ${p.getInt("survey_yes", 0)}
• Partially: ${p.getInt("survey_partial", 0)}
• No: ${p.getInt("survey_no", 0)}

Note: these are your device's statistics only. Statistics across all users require a server later and will only be enabled with your consent.
""".trimIndent()
        AlertDialog.Builder(this)
            .setTitle(if (ar) "الإدارة" else "Admin")
            .setMessage(msg + "\n\n" + (if (ar)
                "الإصدار: ${BuildConfig.VERSION_NAME}\nبروتوكول الاتصال: ${ExtraData.protocol.ifBlank { "—" }}\nالمحرك: ${detectedCylinders().ifBlank { "غير معروف بعد" }} سلندر\nآخر مزامنة: ${if (p.getLong("sheet_last_sync", 0L) > 0) SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.US).format(Date(p.getLong("sheet_last_sync", 0L))) else "لا"}"
                else
                "Version: ${BuildConfig.VERSION_NAME}\nProtocol: ${ExtraData.protocol.ifBlank { "—" }}\nEngine: ${detectedCylinders().ifBlank { "unknown yet" }}-cylinder"))
            .setNeutralButton(if (ar) "رابط مزامنة Google Sheet" else "Google Sheet sync URL") { _, _ -> showSheetSync() }
            .setPositiveButton(S.ok, null).showRtl()
    }

    /** استبيان بعد التحليل — تُحفظ النتيجة محليًا وتظهر في الإدارة. */
    private fun showSurvey() {
        val ar = S.arabic
        val labels = listOf(
            if (ar) "نعم، اتعالجت ✓" else "Yes, solved ✓",
            if (ar) "جزئيًا" else "Partially",
            if (ar) "لا، لسه" else "No, not yet"
        )
        val keys = listOf("survey_yes", "survey_partial", "survey_no")
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(12), dp(20), dp(8))
        }
        lateinit var dlg: AlertDialog
        labels.forEachIndexed { i, label ->
            col.addView(Button(this).apply {
                text = label; textSize = 19f; isAllCaps = false
                isClickable = true; isFocusable = true
                layoutParams = LinearLayout.LayoutParams(-1, dp(60)).apply { bottomMargin = dp(10) }
                setOnClickListener {
                    val p = prefs()
                    p.edit().putInt(keys[i], p.getInt(keys[i], 0) + 1).apply()
                    toast(if (ar) "اتسجلت ✓" else "Saved ✓")
                    dlg.dismiss()
                }
            })
        }
        dlg = AlertDialog.Builder(this)
            .setTitle(if (ar) "هل اتعالجت مشكلتك؟" else "Was your problem solved?")
            .setView(col)
            .setNegativeButton(if (ar) "لاحقًا" else "Later", null)
            .create()
        dlg.showRtl()
    }

    override fun onDestroy() {
        runCatching { brightnessObserver?.let { contentResolver.unregisterContentObserver(it) } }
        uiTickHandler.removeCallbacks(brightnessCheck)
        runCatching { locationManager?.removeUpdates(gpsListener) }
        saveMusicPosition()
        musicSaveHandler.removeCallbacks(musicSaveTick)
        runCatching { player?.release() }
        runCatching {
            netCallback?.let { cb ->
                (getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager)
                    ?.unregisterNetworkCallback(cb)
            }
        }
        ObdHub.listener = null
        super.onDestroy()
    }

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    private fun actionButton(onClick: () -> Unit): Button = Button(this).apply {
        setTextColor(Color.WHITE); textSize = 24f; isAllCaps = false
gravity = Gravity.CENTER
        background = GradientDrawable().apply {
            cornerRadius = dp(36).toFloat()
            setColor(0xB3141A21.toInt()) // زجاجي شفاف عائم فوق المشهد
            setStroke(dp(1), 0x66D8B36A.toInt())
        }
        elevation = dp(8).toFloat()
        val lp = LinearLayout.LayoutParams(dp(76), dp(72))
        lp.bottomMargin = dp(10)
        layoutParams = lp
        setPadding(dp(4), 0, dp(4), 0)
        setOnClickListener { onClick() }
    }

    private fun applyLanguage(root: View) {
        contentCol.layoutDirection = if (S.arabic) View.LAYOUT_DIRECTION_RTL else View.LAYOUT_DIRECTION_LTR
        titleView.text = S.appTitle
        subtitleView.text = ""
        subtitleView.visibility = View.GONE
        statusView.text = S.statusText(ObdHub.state)
        buttons.forEach { (b, label) -> b.text = label() }
        dashboard.invalidate()
    }

    private fun toggleLanguage(root: View) {
        S.arabic = !S.arabic
        getSharedPreferences("benprado", MODE_PRIVATE).edit().putBoolean("arabic", S.arabic).apply()
        applyLanguage(root)
    }

    private fun neededPermissions(): List<String> {
        val perms = mutableListOf<String>()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            perms += Manifest.permission.BLUETOOTH_CONNECT
            perms += Manifest.permission.BLUETOOTH_SCAN
        }
        perms += Manifest.permission.ACCESS_FINE_LOCATION
        // لا طلب إشعارات عند الفتح: كان من محيط v29-v32 المشتبه في إعادة بدء الاتصال
        return perms.filter { checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED }
    }

    private fun requestNeededPermissions() {
        val missing = neededPermissions()
        if (missing.isNotEmpty()) requestPermissions(missing.toTypedArray(), 1)
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        runCatching { startGps() }
        if (requestCode == 1) {
            pendingBtFlow = false
            // رفض الموقع/الإشعارات ما يمنع البلوتوث؛ الفشل لصلاحية BT بس
            val btMissing = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S)
                listOf(Manifest.permission.BLUETOOTH_CONNECT, Manifest.permission.BLUETOOTH_SCAN)
                    .any { checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED }
            else false
            if (!btMissing) {
                autoBtStarted = false
                autoStartBluetooth()
            } else {
                ObdHub.publishConn(ConnPhase.FAILED,
                    if (S.arabic) "صلاحية البلوتوث مرفوضة — فعّلها من إعدادات التطبيق ثم أعد المحاولة"
                    else "Bluetooth permission denied — enable it in app settings and retry")
                showConnPopup()
            }
        }
    }

    /** نافذة حالة الاتصال المنبثقة: خطوات لحظية + سجل + أجهزة وُجدت. */
    private fun showConnPopup() {
        if (connDialog?.isShowing == true) { renderConnPopup(); return }
        val ar = S.arabic
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; setPadding(dp(18), dp(12), dp(18), dp(8))
        }
        connStepsView = TextView(this).apply { textSize = 16f; setTextColor(0xFFF4F1EA.toInt()) }
        col.addView(connStepsView)
        connDevicesCol = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        col.addView(connDevicesCol)
        connLogView = TextView(this).apply {
            textSize = 12f; setTextColor(0xFF9AA7B4.toInt()); setPadding(0, dp(10), 0, 0)
        }
        col.addView(connLogView)
        val scroll = ScrollView(this).apply { addView(col) }
        connDialog = AlertDialog.Builder(this)
            .setTitle(if (ar) "حالة الاتصال" else "Connection status")
            .setView(scroll)
            .setPositiveButton(if (ar) "إخفاء" else "Hide", null)
            .setNeutralButton(if (ar) "إعادة المحاولة" else "Retry") { _, _ ->
                // ما نهدم اتصال شغال/منتظر تدوير بدوسة إعادة محاولة
                if (ObdHub.connPhase == ConnPhase.FAILED ||
                    ObdHub.connPhase == ConnPhase.DISCONNECTED ||
                    ObdHub.connPhase == ConnPhase.IDLE) chooseBluetoothDevice()
                else toast(if (S.arabic) "الاتصال شغال — ما في داعي لإعادة المحاولة"
                           else "Connection is active — no retry needed")
            }
            .create()
        connAutoHideScheduled = false
        connDialog?.showRtl()
        renderConnPopup()
        if (ObdHub.connPhase == ConnPhase.ECU_CONNECTED) scheduleConnAutoHide()
    }

    private fun renderConnPopup() {
        val steps = connStepsView ?: return
        if (connDialog?.isShowing != true) return
        val ar = S.arabic
        // v32: حالة واحدة فقط في أي لحظة — لا قائمة خطوات تجمع
        // «متصل ✓» و«منتظر التدوير» و«فشل» في شاشة واحدة، ولا سجل
        // قديم تحت الحالة الحالية. التشخيص الكامل في تقرير JSON.
        val phase = ObdHub.connPhase
        val label = when (phase) {
            ConnPhase.IDLE -> if (ar) "غير متصل" else "Disconnected"
            ConnPhase.SCANNING -> if (ar) "جاري البحث عن القطعة…" else "Searching for adapter…"
            ConnPhase.FOUND -> if (ar) "وجدنا القطعة" else "Adapter found"
            ConnPhase.CONNECTING_ADAPTER -> if (ar) "جاري الاتصال بالقطعة…" else "Connecting to adapter…"
            ConnPhase.ADAPTER_CONNECTED -> if (ar) "متصل بالقطعة" else "Connected to adapter"
            ConnPhase.CONNECTING_ECU -> if (ar) "جاري الاتصال بكمبيوتر السيارة…" else "Connecting to car ECU…"
            ConnPhase.ECU_CONNECTED -> if (ar) "متصل بكمبيوتر السيارة ✓" else "Connected to car ECU ✓"
            ConnPhase.WAITING_IGNITION -> if (ar) "منتظر تدوير المحرك…" else "Waiting for engine start…"
            ConnPhase.FAILED -> if (ar) "فشل الاتصال" else "Connection failed"
            ConnPhase.DISCONNECTED -> if (ar) "غير متصل" else "Disconnected"
            ConnPhase.RECONNECTING -> if (ar) "إعادة اتصال تلقائية…" else "Reconnecting…"
        }
        val icon = when (phase) {
            ConnPhase.ECU_CONNECTED, ConnPhase.ADAPTER_CONNECTED, ConnPhase.FOUND -> "✅"
            ConnPhase.FAILED -> "✗"
            ConnPhase.DISCONNECTED, ConnPhase.IDLE -> "⏹"
            else -> "⏳"
        }
        // التفصيل يظهر بس لو بيضيف معلومة وما بيكرر الحالة نفسها،
        // ورسالة الفشل تظهر حصرًا لما الحالة الحالية فشل فعلًا.
        val detail = ObdHub.connDetail.trim()
        val detailAdds = detail.isNotBlank() &&
            !detail.contains("منتظر تدوير") && !detail.contains("Waiting for engine") &&
            !detail.contains("متصل بكمبيوتر") && !detail.contains("ECU connected") &&
            !detail.contains("جاري الاتصال بكمبيوتر") &&
            !(phase != ConnPhase.FAILED && detail.contains("ما لقينا قطعة"))
        steps.text = if (detailAdds) "$icon  $label\n\n$detail" else "$icon  $label"
        connLogView?.text = ""
        connLogView?.visibility = View.GONE
        renderFoundDevices()
    }

    @SuppressLint("MissingPermission")
    private fun renderFoundDevices() {
        val col = connDevicesCol ?: return
        if (connDialog?.isShowing != true) return
        col.removeAllViews()
        if (scanFound.isEmpty()) return
        if (ObdHub.connPhase != ConnPhase.FAILED) return // الاختيار تلقائي — لا دوس
        col.addView(TextView(this).apply {
            text = if (S.arabic) "أو اختر قطعة يدويًا:" else "Or pick an adapter manually:"
            textSize = 13f; setTextColor(0xFFD8B36A.toInt()); setPadding(0, dp(10), 0, dp(2))
        })
        val sorted = scanFound.values.sortedByDescending { isObdName(ObdHub.safeName(it)) }
        for (d in sorted.take(8)) {
            col.addView(TextView(this).apply {
                text = "🔌 ${ObdHub.safeName(d)}  (${d.address})"
                textSize = 16f; setTextColor(0xFF7DD3FC.toInt())
                setPadding(dp(6), dp(9), dp(6), dp(9))
                setOnClickListener { stopBleScan(); connectDevice(d) }
            })
        }
    }

    private fun isObdName(name: String): Boolean {
        val n = name.uppercase()
        return n.contains("OBD") || n.contains("ELM") || n.contains("V-LINK") ||
            n.contains("KONNWEI") || n.contains("VGATE")
    }

    @SuppressLint("MissingPermission")
    private fun stopBleScan() {
        val cb = bleScanCb ?: return
        bleScanCb = null
        runCatching { BluetoothAdapter.getDefaultAdapter()?.bluetoothLeScanner?.stopScan(cb) }
    }

    @SuppressLint("MissingPermission")
    private fun chooseBluetoothDevice() {
        ObdHub.clearConnLog()
        showConnPopup()
        val missing = neededPermissions()
        if (missing.isNotEmpty()) {
            pendingBtFlow = true
            ObdHub.publishConn(ConnPhase.SCANNING,
                if (S.arabic) "طلب صلاحية البلوتوث…" else "Requesting Bluetooth permission…")
            requestPermissions(missing.toTypedArray(), 1)
            return
        }
        val adapter = BluetoothAdapter.getDefaultAdapter()
        if (adapter == null) {
            ObdHub.publishConn(ConnPhase.FAILED, S.noBt); return
        }
        if (!adapter.isEnabled) {
            pendingBtFlow = true
            ObdHub.publishConn(ConnPhase.SCANNING,
                if (S.arabic) "طلب تشغيل البلوتوث…" else "Requesting Bluetooth on…")
            runCatching { startActivityForResult(Intent(BluetoothAdapter.ACTION_REQUEST_ENABLE), 42) }
                .onFailure { ObdHub.publishConn(ConnPhase.FAILED, S.btOff) }
            return
        }
        // بحث BLE حي + أجهزة مقترنة، واتصال تلقائي بالمحفوظة/OBDII
        stopBleScan()
        scanFound = linkedMapOf()
        scanAutoConnected = false
        val remembered = prefs().getString("last_bt_address", null)
        val bonded = runCatching { adapter.bondedDevices?.toList() }.getOrNull().orEmpty()
        bonded.filter { isObdName(ObdHub.safeName(it)) || it.address == remembered }
            .forEach { scanFound[it.address] = it }
        ObdHub.publishConn(ConnPhase.SCANNING,
            if (S.arabic) "جاري البحث عن قطعة OBDII قريبة…" else "Scanning for nearby OBDII adapter…")
        renderConnPopup()
        // v19 (تجربة الشاشة الصينية PRADO): بحث BLE أولًا دائمًا حتى لو القطعة
        // مقترنة/محفوظة — لا اختصار كلاسيك ولا اقتران PIN يعلّق. المحفوظة
        // تُختار تلقائيًا أول ما تظهر في البحث، وإن لم تظهر يُجرَّب GATT مباشرة
        // عليها بعد نهاية البحث (هي محمّلة في scanFound من المقترنة).
        val scanner = adapter.bluetoothLeScanner
        if (scanner == null) {
            // لا ماسح BLE: جرّب المقترنة مباشرة
            val target = scanFound.values.firstOrNull()
            if (target != null) connectDevice(target)
            else ObdHub.publishConn(ConnPhase.FAILED,
                if (S.arabic) "لا ماسح BLE ولا قطعة مقترنة" else "No BLE scanner and no paired adapter")
            return
        }
        val cb = object : ScanCallback() {
            override fun onScanResult(callbackType: Int, result: ScanResult) {
                val d = result.device
                // الاسم من بث BLE نفسه أولًا (اسم الكاش الكلاسيك قد يضلّل النوع/الاسم)
                val name = runCatching { result.scanRecord?.deviceName }.getOrNull()
                    ?: runCatching { d.name }.getOrNull()
                // الأجهزة بدون اسم تُحفظ أيضًا (القطعة ظهرت مرة بدون اسم) للاختيار اليدوي،
                // لكن الاختيار التلقائي للمحفوظة/OBDII بالاسم فقط.
                val isNew = d.address !in scanFound
                scanFound[d.address] = d
                if (isNew && (isObdName(name ?: "") || d.address == remembered) &&
                    (ObdHub.connPhase == ConnPhase.SCANNING || ObdHub.connPhase == ConnPhase.FOUND)) {
                    ObdHub.publishConn(ConnPhase.FOUND,
                        "${name ?: d.address} (${d.address}) RSSI ${result.rssi}")
                }
                runOnUiThread { renderConnPopup() }
                // اتصال تلقائي: المحفوظة فورًا، أو أول OBDII بعد لحظة
                val isTarget = if (remembered != null) d.address == remembered else isObdName(name ?: "")
                if (!scanAutoConnected && isTarget) {
                    scanAutoConnected = true
                    runOnUiThread {
                        android.os.Handler(mainLooper).postDelayed({
                            if (ObdHub.connPhase == ConnPhase.SCANNING ||
                                ObdHub.connPhase == ConnPhase.FOUND) {
                                // زي الفحص الناجح: وقف المسح والاكتشاف الكلاسيك، و800ms تهدئة
                                stopBleScan()
                                runCatching { BluetoothAdapter.getDefaultAdapter()?.cancelDiscovery() }
                                android.os.Handler(mainLooper).postDelayed({ connectDevice(d) }, 800)
                            }
                        }, 0)
                    }
                }
            }
            override fun onScanFailed(errorCode: Int) {
                if (bleScanCb == null) return // بحث موقوف/قديم
                if (ObdHub.connPhase != ConnPhase.SCANNING &&
                    ObdHub.connPhase != ConnPhase.FOUND) return
                ObdHub.publishConn(ConnPhase.FAILED,
                    (if (S.arabic) "فشل بحث BLE (كود $errorCode)" else "BLE scan failed (code $errorCode)") +
                    if (errorCode == 2) " — أعد تشغيل البلوتوث" else "")
                // المقترنة ما زالت قابلة للضغط في النافذة
                runOnUiThread { renderConnPopup() }
            }
        }
        bleScanCb = cb
        val settings = ScanSettings.Builder()
            .setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY)
            .build()
        val started = runCatching { scanner.startScan(null, settings, cb) }.isSuccess
        if (!started) {
            ObdHub.publishConn(ConnPhase.FAILED,
                if (S.arabic) "تعذّر بدء بحث BLE — تحقق الصلاحيات والموقع" else "Could not start BLE scan")
            return
        }
        // نهاية البحث بعد 12 ثانية: إن وُجدت OBD اتصل، وإن لا فشل واضح بسبب
        android.os.Handler(mainLooper).postDelayed({
            if (bleScanCb !== cb) return@postDelayed
            stopBleScan()
            if (ObdHub.connPhase != ConnPhase.SCANNING && ObdHub.connPhase != ConnPhase.FOUND)
                return@postDelayed
            val target = scanFound.values.firstOrNull { it.address == remembered }
                ?: scanFound.values.firstOrNull { isObdName(ObdHub.safeName(it)) }
            if (target != null) connectDevice(target)
            else ObdHub.publishConn(ConnPhase.FAILED,
                if (S.arabic) "ما لقينا قطعة OBDII — تأكد القطعة راكبة والسويتش شغال وقرّب التلفون، ثم إعادة المحاولة"
                else "No OBDII adapter found — check it is plugged in, ignition on, phone nearby, then retry")
        }, 12000)
    }

    @SuppressLint("MissingPermission")
    private fun connectDevice(device: BluetoothDevice, showPopup: Boolean = true) {
        prefs().edit().putString("last_bt_address", device.address).apply()
        if (showPopup) showConnPopup()
        // v22: BLE GATT فقط وبدون اقتران إطلاقًا — لا كلاسيك نهائيًا.
        // الشاشة PRADO أثبتت BLE مباشر (إشارة -58، ELM327 v2.1 رد)،
        // والرجوع للكلاسيك كان سبب حلقة إعادة الربط في صورة بندر.
        ObdHub.connectBle(this, device)
    }

    /** إعدادات الوقود والوحدات — محفوظة. الاستهلاك تقديري من MAF. */
    private fun showFuelSettings() {
        val ar = S.arabic; val p = prefs()
        fun save() {
            p.edit().putFloat("engine_l", FuelCalc.engineLiters.toFloat())
                .putBoolean("diesel", FuelCalc.diesel)
                .putFloat("fuel_cal", FuelCalc.calibration.toFloat())
                .putBoolean("unit_mph", FuelCalc.speedMph)
                .putBoolean("unit_kml", FuelCalc.consumptionKmPerLiter)
                .putBoolean("unit_f", FuelCalc.tempFahrenheit).apply()
            dashboard.invalidate()
        }
        val items = arrayOf(
            (if (ar) "سعة المحرك: " else "Engine: ") + "${FuelCalc.engineLiters}L",
            (if (ar) "نوع الوقود: " else "Fuel: ") + if (FuelCalc.diesel) (if (ar) "ديزل" else "Diesel") else (if (ar) "بنزين" else "Petrol"),
            (if (ar) "معايرة الاستهلاك: ×" else "Calibration: ×") + "%.2f".format(FuelCalc.calibration),
            (if (ar) "وحدة السرعة: " else "Speed unit: ") + if (FuelCalc.speedMph) "mph" else "km/h",
            (if (ar) "وحدة الاستهلاك: " else "Consumption: ") + if (FuelCalc.consumptionKmPerLiter) "km/L" else "L/100km",
            (if (ar) "وحدة الحرارة: " else "Temperature: ") + if (FuelCalc.tempFahrenheit) "°F" else "°C",
            (if (ar) "سعر لتر 91 (ريال): " else "Petrol 91 price (QAR/L): ") + "%.2f".format(fuelPrice()),
            fuelPriceUpdatedLabel(),
            "🔄 " + (if (ar) "حدّث سعر 91 الآن من قطر للطاقة (قنا)" else "Update 91 price now (QatarEnergy via QNA)")
        )
        AlertDialog.Builder(this)
            .setTitle(if (ar) "الوقود والوحدات" else "Fuel & units")
            .setItems(items) { _, which ->
                when (which) {
                    0 -> inputNumber(if (ar) "سعة المحرك باللتر" else "Engine liters", FuelCalc.engineLiters) {
                        FuelCalc.engineLiters = it; save(); showFuelSettings() }
                    1 -> { FuelCalc.diesel = !FuelCalc.diesel; save(); showFuelSettings() }
                    2 -> inputNumber(if (ar) "معامل المعايرة (1.00 = بدون تعديل)" else "Calibration factor (1.00 = none)", FuelCalc.calibration) {
                        FuelCalc.calibration = it.coerceIn(0.5, 1.5); save(); showFuelSettings() }
                    3 -> { FuelCalc.speedMph = !FuelCalc.speedMph; save(); showFuelSettings() }
                    4 -> { FuelCalc.consumptionKmPerLiter = !FuelCalc.consumptionKmPerLiter; save(); showFuelSettings() }
                    5 -> { FuelCalc.tempFahrenheit = !FuelCalc.tempFahrenheit; save(); showFuelSettings() }
                    6 -> inputNumber(if (ar) "سعر لتر بنزين 91 بالريال (يدوي — لن يستبدله التحديث التلقائي هذا الشهر)" else "Petrol 91 price per liter (QAR, manual — auto-update won't replace it this month)", fuelPrice()) {
                        prefs().edit().putFloat("fuel_price", it.toFloat())
                            .putString("fuel_price_source", "manual")
                            .putString("fuel_price_manual_month", FuelPriceUpdater.currentMonthKey())
                            .putLong("fuel_price_updated_at", System.currentTimeMillis())
                            .apply(); showFuelSettings() }
                    7 -> showFuelSettings()
                    8 -> {
                        toast(if (ar) "جارٍ جلب سعر 91 الرسمي…" else "Fetching official 91 price…")
                        FuelPriceUpdater.updateNow(this, force = true) { r ->
                            runOnUiThread {
                                if (r != null) toast(if (ar) "✓ سعر 91: ${"%.2f".format(r.price)} ريال/لتر — قطر للطاقة عبر قنا"
                                                     else "✓ 91 price: ${"%.2f".format(r.price)} QAR/L — QatarEnergy via QNA")
                                else toast(if (ar) "ما وصلنا للمصدر الرسمي — بقى السعر المحفوظ ${"%.2f".format(fuelPrice())} ريال/لتر"
                                           else "Official source unreachable — kept saved price ${"%.2f".format(fuelPrice())} QAR/L")
                                showFuelSettings()
                            }
                        }
                    }
                }
            }
            .setNegativeButton(S.ok, null).showRtl()
    }

    private fun inputNumber(title: String, current: Double, onOk: (Double) -> Unit) {
        val input = EditText(this).apply {
            setText("%.2f".format(current)); setSingleLine(true)
            inputType = android.text.InputType.TYPE_CLASS_NUMBER or android.text.InputType.TYPE_NUMBER_FLAG_DECIMAL
        }
        AlertDialog.Builder(this).setTitle(title).setView(input)
            .setPositiveButton(S.ok) { _, _ -> input.text.toString().toDoubleOrNull()?.let(onOk) }
            .setNegativeButton(S.cancel, null).showRtl()
    }

    /** S: عريض أحمر بلهب في الرياضي، مفرّغ باهت في العادي — بدون دائرة. */
    private fun updateSportBtn() {
        if (!::sportBtn.isInitialized) return
        sportBtn.sport = dashboard.mode == DriveMode.SPORT
        sportBtn.invalidate()
    }


    /** قراءات غير طبيعية حاليًا بالتفصيل — فاضية يعني كل شيء طبيعي. */
    private fun currentWarnings(): List<String> {
        val ar = S.arabic
        val st = ObdHub.state
        if (!st.connected) return emptyList()
        val out = mutableListOf<String>()
        if (st.coolant >= 100) out.add(
            if (ar) "🔥 حرارة ماء المحرك ${st.coolant}°C — عالية (الطبيعي ~82–95). وقّف في مكان آمن، لا تفتح غطاء الرديتر وهو ساخن، وافحص ماء الرديتر والمروحة والثرموستات."
            else "🔥 Coolant ${st.coolant}°C — high (normal ~82–95). Stop safely, never open the radiator cap hot, check coolant, fan and thermostat.")
        val volts = st.voltage.filter { it.isDigit() || it == '.' }.toDoubleOrNull()
            ?: ExtraData.values["0142"]
        if (volts != null && st.rpm > 400 && volts < 12.0) out.add(
            if (ar) "🔋 جهد الشحن ${"%.1f".format(volts)}V — منخفض والمحرك شغال (الطبيعي ~13.5–14.5). افحص الدينمو وسيره وأطراف البطارية."
            else "🔋 Charging voltage ${"%.1f".format(volts)}V — low with engine running (normal ~13.5–14.5). Check alternator, belt and battery terminals.")
        if (volts != null && volts > 15.0) out.add(
            if (ar) "🔋 جهد الشحن ${"%.1f".format(volts)}V — عالٍ زيادة، ممكن يضر البطارية والإلكترونيات. افحص منظم الدينمو."
            else "🔋 Charging voltage ${"%.1f".format(volts)}V — too high, can harm battery and electronics. Check the alternator regulator.")
        if (kotlin.math.abs(st.ltft) > 15) out.add(
            if (ar) "⛽ تصحيح الوقود الطويل ${"%.1f".format(st.ltft)}% — خارج الطبيعي (±10%). موجب كبير: هواء زائد/بنزين ناقص (تسريب هواء، حساس هواء، بخاخات/طرمبة). سالب كبير: بنزين زائد."
            else "⛽ Long-term fuel trim ${"%.1f".format(st.ltft)}% — out of range (±10%). Large positive: extra air / low fuel. Large negative: excess fuel.")
        if (kotlin.math.abs(st.stft) > 20) out.add(
            if (ar) "⛽ تصحيح الوقود الفوري ${"%.1f".format(st.stft)}% — متذبذب بقوة، الكمبيوتر يعوّض خللًا في الهواء أو البنزين."
            else "⛽ Short-term fuel trim ${"%.1f".format(st.stft)}% — swinging hard; the ECU is compensating an air/fuel fault.")
        if (st.dtcs.isNotEmpty()) out.add(
            (if (ar) "⚠ أكواد أعطال مسجلة: " else "⚠ Trouble codes stored: ") + st.dtcs.joinToString(", ") +
            (if (ar) " — افتح «أكواد الأعطال» من الإعدادات لوصف كل كود." else " — open Trouble codes in Settings for each description."))
        ExtraData.values["015C"]?.let { oil ->
            if (oil >= 130) out.add(
                if (ar) "🛢 حرارة زيت المحرك ${"%.0f".format(oil)}°C — عالية. خفف الحمل وافحص مستوى الزيت والتبريد."
                else "🛢 Engine oil ${"%.0f".format(oil)}°C — high. Ease off and check oil level and cooling.")
        }
        ExtraData.atfTempC?.let { atf ->
            if (atf >= 120) out.add(
                if (ar) "⚙ حرارة زيت الجير ${"%.0f".format(atf)}°C — عالية (قراءة تجريبية). وقّف وخلّي الجير يبرد، وافحص زيت الجير ومبرده."
                else "⚙ Gearbox oil ${"%.0f".format(atf)}°C — high (experimental reading). Stop, let it cool, check ATF and its cooler.")
        }
        ExtraData.values["010F"]?.let { intake ->
            if (intake >= 70) out.add(
                if (ar) "🌡 حرارة هواء الدخول ${"%.0f".format(intake)}°C — عالية جدًا، الأداء والصرفية يتأثران. افحص فلتر الهواء ومجراه."
                else "🌡 Intake air ${"%.0f".format(intake)}°C — very high; performance and economy suffer. Check the air filter and intake path.")
        }
        if (st.rpm > 5500) out.add(
            if (ar) "🏁 دورات المحرك ${st.rpm} — قريبة من الحد الأحمر، خفف الدعسة."
            else "🏁 Engine speed ${st.rpm} rpm — near the redline, ease off.")
        if (st.rpm > 1000 && st.maf <= 0.1) out.add(
            if (ar) "💨 حساس الهواء يقرأ صفر والمحرك شغال — افحص فيشته وحساس الهواء."
            else "💨 Air sensor reads zero with the engine running — check its connector and the sensor.")
        return out
    }

    /** ⚠ مفرّغ رمادي عادة، ويولع أحمر بتوهج عند أي قراية غير طبيعية. */
    private fun warningKeys(): List<String> = currentWarnings().map { it.take(12) }
    private fun updateWarnBtn() {
        val keys = warningKeys()
        ackedWarnings.retainAll(keys.toSet())
        val bad = keys.any { it !in ackedWarnings }
        warnBtn.setTextColor(if (bad) 0xFFFF1744.toInt() else 0xFF9AA7B4.toInt())
        warnBtn.alpha = if (bad) 1f else 0.5f
        if (bad) warnBtn.setShadowLayer(dp(12).toFloat(), 0f, 0f, 0xFFFF1744.toInt())
        else warnBtn.setShadowLayer(0f, 0f, 0f, Color.TRANSPARENT)
    }

    private fun showWarnings() {
        val ar = S.arabic
        val warnings = currentWarnings()
        val msg = when {
            !ObdHub.state.connected ->
                if (ar) "غير متصل بالقطعة بعد — وصّلها من الإعدادات ⚙ وستظهر هنا أي قراية غير طبيعية بالتفصيل."
                else "Not connected yet — connect from Settings ⚙ and any abnormal reading will be detailed here."
            warnings.isEmpty() ->
                if (ar) "✓ كل القراءات طبيعية الآن: الحرارة والجهد وتصحيح الوقود والأكواد ضمن الحدود."
                else "✓ All readings are normal now: temperature, voltage, fuel trim and codes are within limits."
            else -> warnings.joinToString("\n\n")
        }
        val b = AlertDialog.Builder(this)
            .setTitle(if (ar) "⚠ تحذير" else "⚠ Warning")
            .setMessage(msg)
            .setPositiveButton(S.ok, null)
        if (warnings.isNotEmpty()) b.setNeutralButton(if (ar) "تمام، وقّف التنبيه" else "OK, stop alert") { _, _ ->
            ackedWarnings.addAll(warningKeys()); updateWarnBtn()
        }
        b.showRtl()
    }

    private fun toggleMode() {
        val sport = dashboard.mode != DriveMode.SPORT
        dashboard.mode = if (sport) DriveMode.SPORT else DriveMode.NORMAL
        getSharedPreferences("benprado", MODE_PRIVATE).edit().putBoolean("sport", sport).apply()
        updateSportBtn()
    }



    // ---------- سجل التفويل ----------
    // سعر لتر 91: يُحدَّث تلقائيًا من إعلان قطر للطاقة الشهري عبر قنا عند وجود نت،
    // والافتراضي 2.05 (ديسمبر 2026) أو آخر سعر محفوظ/يدوي عند غياب النت.
    private fun fuelPrice(): Double = prefs().getFloat("fuel_price", 2.05f).toDouble()

    /** سطر تاريخ آخر تحديث لسعر 91 ومصدره — يظهر في إعدادات الوقود. */
    private fun fuelPriceUpdatedLabel(): String {
        val ar = S.arabic; val p = prefs()
        val ts = p.getLong("fuel_price_updated_at", 0L)
        val source = when (p.getString("fuel_price_source", "")) {
            "qna" -> if (ar) "قطر للطاقة عبر قنا" else "QatarEnergy via QNA"
            "manual" -> if (ar) "يدوي" else "manual"
            else -> if (ar) "افتراضي" else "default"
        }
        val month = p.getString("fuel_price_month", "") ?: ""
        if (ts <= 0L) return (if (ar) "آخر تحديث للسعر: لم يُحدَّث بعد ($source)"
                              else "Price last updated: not yet ($source)")
        val fmt = SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.US)
        fmt.timeZone = java.util.TimeZone.getTimeZone("Asia/Qatar")
        val whenStr = fmt.format(Date(ts))
        return if (ar) "آخر تحديث للسعر: $whenStr ($source${if (month.isNotEmpty()) " • شهر $month" else ""})"
               else "Price last updated: $whenStr ($source${if (month.isNotEmpty()) " • for $month" else ""})"
    }

    private data class FuelEntry(val ts: Long, val amount: Double, val price: Double,
                                 val liters: Double, val cumKm: Double, val kmSince: Double = -1.0)
    private fun showTrackMap() {
        val ar = S.arabic
        val trips = (listOfNotNull(TripRecorder.current) + TripRecorder.listTrips())
            .filter { it.gpsPoints.size >= 2 }.take(5)
        if (trips.isEmpty()) {
            AlertDialog.Builder(this).setTitle(if (ar) "🗺 مسارات GPS" else "🗺 GPS tracks")
                .setMessage(if (ar) "لا مسارات مسجلة بعد. امشِ مشوار والGPS شغال وحتظهر هنا."
                            else "No tracks yet. Drive with GPS on and they will appear here.")
                .setPositiveButton(S.ok, null).showRtl(); return
        }
        val container = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        container.addView(TrackMapView(this, trips.map { tr ->
            val pts = tr.gpsPoints
            if (pts.size <= 800) pts else pts.filterIndexed { i, _ ->
                i == 0 || i == pts.lastIndex || i % (pts.size / 800 + 1) == 0
            }
        }),
            LinearLayout.LayoutParams(-1, dp(420)))
        val info = trips.joinToString("\n") { tr ->
            "${SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.US).format(Date(tr.startMs))} • " +
            "${"%.1f".format(tr.gpsDistanceKm)} ${if (ar) "كم" else "km"} • ${tr.gpsPoints.size} ${if (ar) "نقطة" else "pts"}"
        }
        container.addView(TextView(this).apply {
            text = info; textSize = 13f; setPadding(dp(16), dp(8), dp(16), dp(8))
        })
        AlertDialog.Builder(this).setTitle(if (ar) "🗺 مسارات GPS" else "🗺 GPS tracks")
            .setView(container).setPositiveButton(S.ok, null).showRtl()
    }


    private fun userPhone(): String = prefs().getString("user_phone", "") ?: ""
    private fun detectedCylinders(): String {
        // جهة 2 (Bank 2) موجودة في 6 سلندر بس: لو حساساتها ردت فهي 6،
        // ولو فحصنا وما ردت فهي 4. بدون اتصال: غير معروف بعد.
        val bank2 = listOf("0108", "0109", "0116", "0117").any { it in ExtraData.responded }
        return when {
            bank2 -> "6"
            ExtraData.probed -> "4"
            else -> prefs().getString("car_cylinders", "") ?: ""
        }
    }
    private fun showPhoneSetting() {
        val ar = S.arabic
        val nameInput = EditText(this).apply {
            hint = if (ar) "الاسم" else "Name"; setSingleLine(true)
            setText(prefs().getString("user_name", "") ?: "")
        }
        val input = EditText(this).apply {
            hint = if (ar) "رقم التلفون" else "Phone number"
            inputType = android.text.InputType.TYPE_CLASS_PHONE
            setSingleLine(true); setText(userPhone())
        }
        val cyl = detectedCylinders()
        val cylTv = TextView(this).apply {
            text = if (ar) "المحرك: ${if (cyl.isBlank()) "يُعرف تلقائيًا عند الاتصال بالكمبيوتر" else "$cyl سلندر (عرفه التطبيق من الكمبيوتر)"}"
                   else "Engine: ${if (cyl.isBlank()) "detected automatically when connected" else "$cyl-cylinder (detected from the ECU)"}"
            textSize = 15f; setPadding(dp(4), dp(12), dp(4), dp(4))
        }
        val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL
            addView(nameInput); addView(input); addView(cylTv) }
        AlertDialog.Builder(this)
            .setTitle(if (ar) "👤 ملفي الشخصي" else "👤 My profile")
            .setView(col)
            .setPositiveButton(if (ar) "حفظ" else "Save") { _, _ ->
                prefs().edit().putString("user_phone", input.text.toString().trim())
                    .putString("user_name", nameInput.text.toString().trim())
                    .putString("car_cylinders", detectedCylinders()).apply()
                toast(if (ar) "اتحفظ ✓" else "Saved ✓")
            }
            .setNegativeButton(S.cancel, null).showRtl()
    }

    private fun fuelEntries(): MutableList<FuelEntry> = fuelEntriesRaw()

    /** Google Sheet عبر رابط Apps Script في Drive بندر؛ أسبوعيًا عند النت أو يدويًا. */
    private fun showSheetSync() {
        val ar = S.arabic
        val input = EditText(this).apply {
            hint = if (ar) "رابط مزامنة Google Sheet" else "Google Sheet sync URL"
            setSingleLine(true); setText(prefs().getString("sheet_sync_url", "") ?: "")
        }
        AlertDialog.Builder(this)
            .setTitle(if (ar) "📗 مزامنة Google Sheet" else "📗 Google Sheet sync")
            .setMessage(if (ar) "تتزامن أسبوعيًا أول ما يلقى نت، أو الآن. تقريرك برقم تلفونك."
                        else "Syncs weekly when online, or now. Your report is keyed by phone.")
            .setView(input)
            .setPositiveButton(if (ar) "مزامنة الآن" else "Sync now") { _, _ ->
                prefs().edit().putString("sheet_sync_url", input.text.toString().trim()).apply()
                syncSheet(manual = true)
            }
            .setNeutralButton(if (ar) "حفظ الرابط" else "Save URL") { _, _ ->
                prefs().edit().putString("sheet_sync_url", input.text.toString().trim()).apply()
                toast(if (ar) "اتحفظ ✓" else "Saved ✓")
            }
            .setNegativeButton(S.cancel, null).showRtl()
    }

    private fun syncSheet(manual: Boolean) {
        val ar = S.arabic
        val url = (prefs().getString("sheet_sync_url", "") ?: "").trim()
        if (!url.startsWith("https://")) {
            if (manual) toast(if (ar) "حط رابط مزامنة Google Sheet أولًا" else "Add the Google Sheet sync URL first")
            return
        }
        val trips = org.json.JSONArray()
        TripRecorder.listTrips().forEach { tr ->
            trips.put(org.json.JSONObject()
                .put("start", SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.US).format(Date(tr.startMs)))
                .put("distanceKm", tr.distanceKm).put("gpsKm", tr.gpsDistanceKm)
                .put("fuelLiters", tr.fuelLiters).put("maxSpeed", tr.maxSpeed)
                .put("maxRpm", tr.maxRpm).put("maxCoolant", tr.maxCoolant)
                .put("starts", tr.starts).put("dtcs", tr.dtcs.joinToString(" ")))
        }
        val fuel = org.json.JSONArray()
        fuelEntries().forEach { e ->
            fuel.put(org.json.JSONObject()
                .put("date", SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date(e.ts)))
                .put("amountQar", e.amount).put("pricePerLiter", e.price).put("liters", e.liters))
        }
        val payload = org.json.JSONObject()
            .put("app", "Prado Ben").put("phone", userPhone()).put("name", prefs().getString("user_name","") ?: "").put("carCylinders", prefs().getString("car_cylinders","") ?: "").put("faults", org.json.JSONArray(TripRecorder.listTrips().flatMap { it.dtcs }.distinct()))
            .put("syncedAt", System.currentTimeMillis())
            .put("trips", trips).put("fuelLog", fuel).toString()
        Thread {
            val ok = runCatching {
                val conn = java.net.URL(url).openConnection() as java.net.HttpURLConnection
                conn.requestMethod = "POST"; conn.doOutput = true
                conn.connectTimeout = 15000; conn.readTimeout = 15000
                conn.setRequestProperty("Content-Type", "application/json; charset=utf-8")
                conn.outputStream.use { it.write(payload.toByteArray(Charsets.UTF_8)) }
                conn.responseCode in 200..399
            }.getOrDefault(false)
            if (ok) prefs().edit().putLong("sheet_last_sync", System.currentTimeMillis()).apply()
            runOnUiThread {
                if (manual) toast(
                    if (ok) (if (ar) "اتزامن Google Sheet ✓" else "Google Sheet synced ✓")
                    else (if (ar) "ما اتزامن — يتحفظ ويتعاد لاحقًا" else "Sync failed — will retry later"))
            }
        }.start()
    }

    private fun fuelEntriesRaw(): MutableList<FuelEntry> {
        val raw = prefs().getString("fuel_log", "[]") ?: "[]"
        val out = mutableListOf<FuelEntry>()
        runCatching {
            val arr = org.json.JSONArray(raw)
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                out.add(FuelEntry(o.optLong("ts"), o.optDouble("amount"), o.optDouble("price"),
                    o.optDouble("liters"), o.optDouble("cumKm"), o.optDouble("kmSince", -1.0)))
            }
        }
        return out
    }
    private fun saveFuelEntries(list: List<FuelEntry>) {
        val arr = org.json.JSONArray()
        list.forEach { e -> arr.put(org.json.JSONObject().put("ts", e.ts).put("amount", e.amount)
            .put("price", e.price).put("liters", e.liters).put("cumKm", e.cumKm).put("kmSince", e.kmSince)) }
        prefs().edit().putString("fuel_log", arr.toString()).apply()
    }
    /** كيلومترات تراكمية أساسية GPS بس؛ ECU للمقارنة الشهرية فقط. */
    private fun cumulativeKm(): Double {
        val cur = TripRecorder.current
        return TripRecorder.listTrips().filter { it.id != cur?.id }
            .sumOf { it.primaryKm } + (cur?.primaryKm ?: 0.0)
    }

    /** لمبة البنزين: تولع لو مستوى الوقود 012F منخفض، وإلا تقدير من الاستهلاك. */
    private fun fuelLow(): Pair<Boolean, String> {
        val now = System.currentTimeMillis()
        fuelLowCache?.takeIf { now - fuelLowCacheAt < 30_000 }?.let { return it }
        val result = fuelLowUncached()
        fuelLowCache = result; fuelLowCacheAt = now
        return result
    }
    private fun fuelLowUncached(): Pair<Boolean, String> {
        val level = ExtraData.values["012F"]
        if (level != null) return (level < 15.0) to
            (if (S.arabic) "مستوى الوقود ${"%.0f".format(level)}%" else "Fuel level ${"%.0f".format(level)}%")
        val entries = fuelEntries()
        if (entries.isNotEmpty()) {
            val last = entries.last()
            val usedSince = TripRecorder.listTrips().filter { it.startMs >= last.ts }.sumOf { it.fuelLiters } +
                (TripRecorder.current?.takeIf { it.startMs >= last.ts }?.fuelLiters ?: 0.0)
            val remaining = last.liters - usedSince
            return (remaining < 10.0) to
                (if (S.arabic) "تقدير: باقي ~${"%.0f".format(remaining.coerceAtLeast(0.0))} لتر من آخر تفويلة (حساس المستوى ما رد)"
                 else "Est. ~${"%.0f".format(remaining.coerceAtLeast(0.0))} L left since last fill (level sensor silent)")
        }
        return false to (if (S.arabic) "حساس مستوى الوقود ما رد بعد" else "Fuel level sensor not responding yet")
    }
    private fun updateFuelLamp() {
        val (low, _) = fuelLow()
        // لمبة بنزين براها بدون دائرة: باهتة عادة، مولّعة بتوهج عند الحاجة لتفويلة
        fuelLampBtn.alpha = if (low) 1f else 0.45f
        if (low) fuelLampBtn.setShadowLayer(dp(10).toFloat(), 0f, 0f, 0xFFFF8A00.toInt())
        else fuelLampBtn.setShadowLayer(0f, 0f, 0f, Color.TRANSPARENT)
    }

    /** أرقام عربية/فارسية وفاصلة عشرية تتحول لأرقام يفهمها التطبيق. */
    private fun parseNum(raw: String): Double? {
        val norm = raw.trim().map { ch ->
            when (ch) {
                in '٠'..'٩' -> '0' + (ch - '٠')
                in '۰'..'۹' -> '0' + (ch - '۰')
                '٫', ',' -> '.'
                else -> ch
            }
        }.joinToString("").filter { it.isDigit() || it == '.' }
        return norm.toDoubleOrNull()
    }

    /** الضغط على اللمبة عند التفويل: يدخل المبلغ المدفوع فقط. */
    private fun showFuelEntry() {
        val ar = S.arabic
        val (_, note) = fuelLow()
        val amountInput = EditText(this).apply {
            hint = if (ar) "المبلغ المدفوع (ريال)" else "Amount paid (QAR)"
            inputType = android.text.InputType.TYPE_CLASS_NUMBER or android.text.InputType.TYPE_NUMBER_FLAG_DECIMAL
            setSingleLine(true)
        }
        val litersInput = EditText(this).apply {
            hint = if (ar) "أو اللترات (لو عارفها)" else "Or liters (if known)"
            inputType = android.text.InputType.TYPE_CLASS_NUMBER or android.text.InputType.TYPE_NUMBER_FLAG_DECIMAL
            setSingleLine(true)
        }
        val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL
            addView(amountInput); addView(litersInput) }
        AlertDialog.Builder(this)
            .setTitle(if (ar) "⛽ تفويلة جديدة" else "⛽ New fill-up")
            .setMessage((if (ar) "$note\n91: ${"%.2f".format(fuelPrice())} ريال/لتر\nTrip A: ${"%.0f".format(prefs().getFloat("trip_a_km", 0f))} كم منذ آخر تفويلة"
                         else "$note\n91: ${"%.2f".format(fuelPrice())} QAR/L\nTrip A: ${"%.0f".format(prefs().getFloat("trip_a_km", 0f))} km since last fill"))
            .setView(col)
            .setPositiveButton(if (ar) "سجّل" else "Save") { _, _ ->
                val price = fuelPrice()
                var amount = parseNum(amountInput.text.toString())
                var liters = parseNum(litersInput.text.toString())
                if ((amount == null || amount <= 0) && (liters == null || liters <= 0)) {
                    toast(if (ar) "دخّل المبلغ بالريال أو اللترات" else "Enter amount (QAR) or liters")
                    return@setPositiveButton
                }
                if (liters == null || liters <= 0) liters = amount!! / price
                if (amount == null || amount <= 0) amount = liters * price
                val kmSince = prefs().getFloat("trip_a_km", 0f).toDouble()
                val entries = fuelEntries()
                entries.add(FuelEntry(System.currentTimeMillis(), amount, price, liters, cumulativeKm(), kmSince))
                saveFuelEntries(entries)
                prefs().edit().putFloat("trip_a_km", 0f).apply()
                lastCumKm = cumulativeKm()
                updateFuelLamp(); refreshSummary()
                toast(if (ar) "اتسجلت: ${"%.1f".format(liters)} لتر بـ ${"%.0f".format(amount)} ريال ✓"
                      else "Saved: ${"%.1f".format(liters)} L for ${"%.0f".format(amount)} QAR ✓")
                showFuelLog()
            }
            .setNegativeButton(S.cancel, null).showRtl()
    }

    /** سجل التفويلات + تحليل الصرفية عبر الزمن. */
    private fun showFuelLog() {
        val ar = S.arabic
        val entries = fuelEntries()
        if (entries.isEmpty()) {
            AlertDialog.Builder(this).setTitle(if (ar) "⛽ سجل التفويل" else "⛽ Fuel log")
                .setMessage(if (ar) "لا تفويلات مسجلة بعد. عند التفويل اضغط لمبة ⛽ ودخّل المبلغ المدفوع بس، والتطبيق يحسب اللترات ويسجل كل شيء."
                            else "No fill-ups yet. Tap the ⛽ lamp when you fill and enter only the amount paid.")
                .setPositiveButton(S.ok, null).showRtl(); return
        }
        val fmt = SimpleDateFormat(if (ar) "EEEE yyyy-MM-dd" else "EEEE yyyy-MM-dd", if (ar) Locale("ar") else Locale.US)
        val sb = StringBuilder()
        val kmls = mutableListOf<Double>()
        entries.forEachIndexed { i, e ->
            val kmSince = when { e.kmSince > 0 -> e.kmSince; i == 0 || e.cumKm < 0 || entries[i - 1].cumKm < 0 -> null; else -> e.cumKm - entries[i - 1].cumKm }
            // كم/لتر التفويلة = كم منذ التفويلة السابقة ÷ لترات هذه التفويلة (تقريب تفويلة-لتفويلة)
            val kml = if (kmSince != null && kmSince > 1 && e.liters > 0) kmSince / e.liters else null
            if (kml != null) kmls.add(kml)
            sb.appendLine("${fmt.format(Date(e.ts))} • ${"%.0f".format(e.amount)} ${if (ar) "ريال" else "QAR"} • ${"%.1f".format(e.liters)}L • ${"%.2f".format(e.price)} ${if (ar) "ريال/لتر" else "QAR/L"}" +
                (kmSince?.let { " • ${"%.0f".format(it)} ${if (ar) "كم منذ آخر تفويلة" else "km since last"}" } ?: "") +
                (kml?.let { " • ${"%.1f".format(it)} ${if (ar) "كم/لتر" else "km/L"}" } ?: ""))
        }
        sb.appendLine("• Trip A: ${"%.1f".format(prefs().getFloat("trip_a_km", 0f))} ${if (ar) "كم منذ آخر تفويلة" else "km since last fill"}")
        sb.appendLine()
        val yearAgo = System.currentTimeMillis() - 365L * 24 * 3600 * 1000
        val yearEntries = entries.filter { it.ts >= yearAgo }
        sb.appendLine(if (ar) "تحليل الصرفية:" else "Consumption analysis:")
        if (kmls.isNotEmpty()) {
            sb.appendLine("• " + (if (ar) "متوسط كم/لتر (كل التفويلات): " else "Average km/L (all): ") + "%.1f".format(kmls.average()))
            if (kmls.size >= 2) {
                val last = kmls.last(); val prevAvg = kmls.dropLast(1).average()
                val diff = (last - prevAvg) / prevAvg * 100
                sb.appendLine("• " + if (ar)
                    "آخر تفويلة ${"%.1f".format(last)} كم/لتر — ${if (diff >= 0) "أحسن" else "أسوأ"} من متوسطك السابق بـ ${"%.0f".format(kotlin.math.abs(diff))}% (${if (diff >= 0) "الصرفية نقصت ✓" else "الصرفية زادت ⚠"})"
                    else "Last fill ${"%.1f".format(last)} km/L — ${"%.0f".format(kotlin.math.abs(diff))}% ${if (diff >= 0) "better" else "worse"} than your previous average")
            }
        }
        sb.appendLine("• " + (if (ar) "آخر سنة: ${yearEntries.size} تفويلة، مجموع ${"%.0f".format(yearEntries.sumOf { it.amount })} ريال، ${"%.0f".format(yearEntries.sumOf { it.liters })} لتر"
                               else "Last year: ${yearEntries.size} fills, ${"%.0f".format(yearEntries.sumOf { it.amount })} QAR, ${"%.0f".format(yearEntries.sumOf { it.liters })} L"))
        sb.appendLine("• " + (if (ar) "سعر لتر 91 الحالي: ${"%.2f".format(fuelPrice())} ريال — ${fuelPriceUpdatedLabel()}"
                               else "Current 91 price: ${"%.2f".format(fuelPrice())} QAR/L — ${fuelPriceUpdatedLabel()}"))
        // مجموع شهري وسنوي
        val byMonth = entries.groupBy { SimpleDateFormat("yyyy-MM", Locale.US).format(Date(it.ts)) }
        sb.appendLine()
        sb.appendLine(if (ar) "المجموع الشهري:" else "Monthly totals:")
        byMonth.toSortedMap().forEach { (m, list) ->
            sb.appendLine("• $m: ${"%.0f".format(list.sumOf { it.amount })} ${if (ar) "ريال" else "QAR"} (${list.size})")
        }
        entries.groupBy { SimpleDateFormat("yyyy", Locale.US).format(Date(it.ts)) }
            .toSortedMap().forEach { (y, list) ->
                sb.appendLine("• ${if (ar) "مجموع" else "Total"} $y: ${"%.0f".format(list.sumOf { it.amount })} ${if (ar) "ريال" else "QAR"}")
            }
        val chartData = byMonth.toSortedMap().map { (m, list) -> m to list.sumOf { it.amount } }
        val container = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        container.addView(FuelChartView(this, chartData, ar),
            LinearLayout.LayoutParams(-1, dp(240)))
        val scroll = android.widget.ScrollView(this)
        scroll.addView(TextView(this).apply {
            text = sb.toString(); textSize = 14f; setPadding(dp(16), dp(8), dp(16), dp(8))
        })
        container.addView(scroll, LinearLayout.LayoutParams(-1, dp(300)))
        AlertDialog.Builder(this).setTitle(if (ar) "⛽ تقرير استهلاك الوقود" else "⛽ Fuel consumption report")
            .setView(container)
            .setPositiveButton(if (ar) "تفويلة جديدة" else "New fill-up") { _, _ -> showFuelEntry() }
            .setNegativeButton(S.ok, null).showRtl()
    }

    // ---------- تصدير البيانات CSV/JSON (حفظ ملف أو مشاركة) ----------

    private var pendingExport: String? = null

    // الرحلة الحالية التافهة (بدون محرك ومسافة شبه صفر، زي ما كان بيحصل
    // بعد قفل السويتش) ما تخفي آخر رحلة حقيقية محفوظة في التصدير.
    private fun latestTrip(): Trip? {
        val cur = TripRecorder.current
        val saved = TripRecorder.listTrips().firstOrNull { it.id != cur?.id }
        val curReal = cur != null && (cur.maxRpm > 400 || cur.primaryKm > 0.1)
        return if (curReal) cur else saved ?: cur
    }

    private fun showExport() {
        val ar = S.arabic
        val items = arrayOf(
            "🤖 " + if (ar) "حلّل بالذكاء الاصطناعي (نفس ملف التقرير)" else "AI analysis (same report file)",
            "🧭 " + if (ar) "بيانات الرحلة CSV" else "Trip data CSV",
            "🧭 " + if (ar) "بيانات الرحلة JSON" else "Trip data JSON",
            "📊 " + if (ar) "كل البيانات الحية CSV" else "All live data CSV",
            "📊 " + if (ar) "كل البيانات الحية JSON" else "All live data JSON",
            "🗂 " + if (ar) "كل شيء (رحلات + بيانات) JSON" else "Everything (trips + data) JSON",
            "🛰 " + if (ar) "مسار الرحلة GPX (خرائط)" else "Trip track GPX (maps)",
            "📦 " + if (ar) "مشاركة تقرير الرحلة (ملف واحد)" else "Share trip report (one file)"
        )
        AlertDialog.Builder(this)
            .setTitle(if (ar) "تصدير البيانات" else "Export data")
            .setItems(items) { _, which ->
                val trip = latestTrip()
                if (which == 0) {
                    if (trip == null) toast(if (ar) "لا رحلة بعد" else "No trip yet")
                    else shareTrip(trip)
                    return@setItems
                }
                val (name, mime, content) = when (which) {
                    1 -> Triple("ben-prado-trip.csv", "text/csv", trip?.let { tripCsv(it) })
                    2 -> Triple("ben-prado-trip.json", "application/json", trip?.let { tripJson(it) })
                    3 -> Triple("ben-prado-all-data.csv", "text/csv", allDataCsv())
                    4 -> Triple("ben-prado-all-data.json", "application/json", allDataJson())
                    else -> Triple("ben-prado-export.json", "application/json", everythingJson())
                }
                if (which == 6) {
                    if (trip == null || trip.gpsPoints.isEmpty())
                        toast(if (ar) "لا مسار GPS بعد — فعّل الموقع وسُق" else "No GPS track yet — enable location and drive")
                    else chooseExportAction("ben-prado-track.gpx", "application/gpx+xml", TripRecorder.toGpx(trip))
                    return@setItems
                }
                if (which == 7) {
                    if (trip == null) toast(if (ar) "لا رحلة بعد" else "No trip yet")
                    else shareTripFiles(trip)
                    return@setItems
                }
                if (content == null) {
                    toast(if (ar) "لا رحلة بعد — اتصل بالقطعة وسُق أولًا" else "No trip yet — connect and drive first")
                } else chooseExportAction(name, mime, content)
            }
            .setNegativeButton(S.cancel, null).showRtl()
    }

    private fun chooseExportAction(name: String, mime: String, content: String) {
        val ar = S.arabic
        AlertDialog.Builder(this).setTitle(name)
            .setItems(arrayOf(
                "💾 " + if (ar) "حفظ كملف" else "Save as file",
                "📤 " + if (ar) "مشاركة" else "Share"
            )) { _, which ->
                if (which == 0) {
                    pendingExport = content
                    val intent = Intent(Intent.ACTION_CREATE_DOCUMENT).apply {
                        addCategory(Intent.CATEGORY_OPENABLE)
                        type = mime
                        putExtra(Intent.EXTRA_TITLE, name)
                    }
                    runCatching { startActivityForResult(intent, 77) }
                        .onFailure { shareExportText(name, content) }
                } else shareExportText(name, content)
            }
            .setNegativeButton(S.cancel, null).showRtl()
    }

    private fun shareExportText(name: String, content: String) {
        val intent = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_SUBJECT, name)
            putExtra(Intent.EXTRA_TEXT, content)
        }
        startActivity(Intent.createChooser(intent, if (S.arabic) "تصدير البيانات" else "Export data"))
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == 42 && pendingBtFlow) {
            pendingBtFlow = false
            val adapter = BluetoothAdapter.getDefaultAdapter()
            if (adapter?.isEnabled == true) chooseBluetoothDevice()
            else {
                ObdHub.publishConn(ConnPhase.FAILED,
                    if (S.arabic) "البلوتوث مطفي — شغّله ثم أعد المحاولة" else "Bluetooth is off — turn it on and retry")
                showConnPopup()
            }
        }
        if (requestCode == 77) {
            val content = pendingExport; pendingExport = null
            val uri = data?.data
            if (resultCode == RESULT_OK && uri != null && content != null) {
                val ok = runCatching {
                    contentResolver.openOutputStream(uri)?.use { it.write(content.toByteArray(Charsets.UTF_8)) }
                }.isSuccess
                toast(if (ok) (if (S.arabic) "اتحفظ الملف ✓" else "File saved ✓")
                      else (if (S.arabic) "ما قدرنا نحفظ الملف" else "Could not save the file"))
            }
        }
    }

    private fun csvCell(v: String): String =
        if (v.contains(',') || v.contains('"') || v.contains('\n')) "\"" + v.replace("\"", "\"\"") + "\"" else v

    private fun tripCsv(trip: Trip): String {
        val sb = StringBuilder()
        sb.appendLine("# Ben Prado trip export")
        sb.appendLine("# HOW TO READ: Displayed speed/RPM are ECU PID 010D/010C directly, never GPS. GPS distance is primary everywhere. ECU km counts only while Bluetooth connected and stops on disconnect. GPS km is independent and keeps counting during Bluetooth disconnect (app+GPS running). ECU<GPS after disconnect is EXPECTED, NOT a faulty car speedometer/odometer. Primary km = GPS; ECU km supporting comparison only; fuel range/Trip A/B/odometer move by GPS km. GPS reliable outdoors, may weaken in tunnels/basements.")
        sb.appendLine("# primary_gps_km,${"%.2f".format(trip.primaryKm)},ecu_segment_km,${"%.2f".format(trip.ecuSegmentKm)},gps_segment_km,${"%.2f".format(trip.gpsSegmentKm)},bluetooth_disconnects,${trip.disconnects.size}")
        trip.disconnects.forEachIndexed { i, p ->
            sb.appendLine("# disconnect_${i + 1},reason,${p.reason},label,${if (p.reason == "ecu_silent") "ECU silent (BLE connected, not Bluetooth disconnect)" else "Bluetooth disconnect"},start_ms,${p.startMs},end_ms,${p.endMs},gps_km_during,${"%.2f".format(p.gpsKmDuring)}")
        }
        sb.appendLine("# connection_diagnostics: full attempts/AT/ATSP order/ATDP/ATDPN/UUID/MTU/host in JSON/text report")
        sb.appendLine("# transport,${csvCell(ConnDiag.transportType)},host,${csvCell(ConnDiag.hostClassification)},device,${csvCell(ConnDiag.deviceName)},address,${ConnDiag.deviceAddress},mtu_actual,${ConnDiag.mtuActual},write_char,${ConnDiag.writeCharUuid},notify_char,${ConnDiag.notifyCharUuid},saved_protocol,${ConnDiag.savedProtocol},negotiated_via,${ConnDiag.negotiatedViaAtsp},atdp,${csvCell(ConnDiag.protocolAtDp)},atdpn,${csvCell(ConnDiag.protocolAtDpn)}")
        sb.appendLine("# start,${SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(Date(trip.startMs))}")
        sb.appendLine("# duration_s,${trip.durationSec},distance_km_ecu,${"%.2f".format(trip.distanceKm)},distance_km_gps,${"%.2f".format(trip.gpsDistanceKm)},gps_max_kmh,${"%.0f".format(trip.gpsMaxSpeed)},gps_points,${trip.gpsPoints.size},fuel_l_est,${"%.2f".format(trip.fuelLiters)},starts,${trip.starts},max_speed_kmh,${trip.maxSpeed},max_rpm,${trip.maxRpm},max_coolant_c,${trip.maxCoolant},dtcs,${csvCell(trip.dtcs.joinToString(" "))}")
        sb.appendLine("t_sec,rpm,speed_kmh,coolant_c,maf_g_s,stft_pct,ltft_pct,throttle_pct,voltage_v")
        for (s in trip.samples) sb.appendLine(
            "${s.tSec},${s.rpm},${s.speed},${s.coolant},${"%.2f".format(s.maf)},${"%.1f".format(s.stft)},${"%.1f".format(s.ltft)},${"%.1f".format(s.throttle)},${"%.2f".format(s.volt)}")
        return sb.toString()
    }

    private fun tripJson(trip: Trip): String = org.json.JSONObject()
        .put("app", "Ben Prado").put("exportedAt", System.currentTimeMillis())
        .put("displayedSpeedSource", "ECU PID 010D direct; GPS never drives the speedometer; GPS distance is primary everywhere").put("howToReadDistances", "Displayed speed/RPM are ECU PID 010D/010C directly, never GPS. GPS distance is primary everywhere. ECU km counts only while Bluetooth connected and stops on disconnect. GPS km is independent and keeps counting during Bluetooth disconnect (app+GPS running). ECU<GPS after disconnect is EXPECTED and NOT a faulty car speedometer/odometer. Primary km = GPS shown everywhere; ECU km supporting comparison only; fuel range/Trip A/B/odometer move by GPS km. GPS reliable outdoors, may weaken/drop in tunnels/basements/underground parking.")
        .put("odometer", org.json.JSONObject()
            .put("ecuOdometerKm_01A6", ExtraData.odometerKm ?: org.json.JSONObject.NULL)
            .put("distanceSinceCodesClearedKm_0131", ExtraData.distSinceClearKm ?: org.json.JSONObject.NULL)
            .put("distanceWithMilOnKm_0121", ExtraData.distMilKm ?: org.json.JSONObject.NULL)
            .put("internalAccumulatedKm", ExtraData.internalOdoKm)
            .put("untrackedDetectedKmTotal", ExtraData.untrackedKmTotal)
            .put("lastGapKm", ExtraData.lastGapKm))
        .put("connectionDiagnostics", ConnDiag.toJson())
        .put("trip", TripRecorder.toJson(trip))
        .put("sampleFields", org.json.JSONArray(listOf("tSec","rpm","speedKmh","coolantC","mafGs","stftPct","ltftPct","throttlePct","volt")))
        .toString(2)

    private fun allDataCsv(): String {
        val sb = StringBuilder("code,name_ar,name_en,value,unit,display\n")
        for (def in ExtraPids.all) {
            val v = ExtraData.values[def.code]
            sb.appendLine(listOf(def.code, csvCell(def.labelAr), csvCell(def.labelEn),
                v?.toString() ?: "", def.unit, csvCell(ExtraData.displayValue(def))).joinToString(","))
        }
        sb.appendLine("21D9,حرارة زيت الجير ATF (تجريبي),ATF temp (experimental),${ExtraData.atfTempC ?: ""},°C,")
        sb.appendLine("PROTOCOL,بروتوكول الاتصال,Protocol,,${csvCell(ExtraData.protocol)}")
        return sb.toString()
    }

    private fun allDataJson(): String {
        val arr = org.json.JSONArray()
        for (def in ExtraPids.all) arr.put(org.json.JSONObject()
            .put("code", def.code).put("nameAr", def.labelAr).put("nameEn", def.labelEn)
            .put("value", ExtraData.values[def.code] ?: org.json.JSONObject.NULL)
            .put("unit", def.unit).put("display", ExtraData.displayValue(def)))
        val st = ObdHub.state
        return org.json.JSONObject()
            .put("app", "Ben Prado").put("exportedAt", System.currentTimeMillis())
            .put("connected", st.connected).put("protocol", ExtraData.protocol)
            .put("connectionDiagnostics", ConnDiag.toJson())
            .put("live", org.json.JSONObject().put("rpm", st.rpm).put("speedKmh", st.speed)
                .put("coolantC", st.coolant).put("mafGs", st.maf).put("stftPct", st.stft)
                .put("ltftPct", st.ltft).put("throttlePct", st.throttle).put("voltage", st.voltage)
                .put("dtcs", org.json.JSONArray(st.dtcs)))
            .put("atfTempC_experimental", ExtraData.atfTempC ?: org.json.JSONObject.NULL)
            .put("sensors", arr).toString(2)
    }

    private fun everythingJson(): String {
        val trips = org.json.JSONArray()
        TripRecorder.listTrips().forEach { trips.put(TripRecorder.toJson(it)) }
        TripRecorder.current?.let { cur ->
            if (TripRecorder.listTrips().none { it.id == cur.id }) trips.put(TripRecorder.toJson(cur))
        }
        return org.json.JSONObject()
            .put("app", "Ben Prado").put("exportedAt", System.currentTimeMillis())
            .put("allData", org.json.JSONObject(allDataJson()))
            .put("trips", trips).toString(2)
    }

    // ---------- الرحلات والتحليل ----------

    private fun tripSummaryLine(trip: Trip): String {
        val fmt = SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.US)
        val dur = "${trip.durationSec / 3600}h ${(trip.durationSec % 3600) / 60}m"
        return if (S.arabic)
            "${fmt.format(Date(trip.startMs))} • $dur • ${"%.1f".format(trip.primaryKm)} كم • قصوى ${trip.maxSpeed} • تدوير ${trip.starts}"
        else
            "${fmt.format(Date(trip.startMs))} • $dur • ${"%.1f".format(trip.primaryKm)} km • max ${trip.maxSpeed} • starts ${trip.starts}"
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
                .setPositiveButton(S.ok, null).showRtl()
            return
        }
        AlertDialog.Builder(this)
            .setTitle(if (S.arabic) "سجل الرحلات" else "Trip log")
            .setItems(trips.map { tripSummaryLine(it) }.toTypedArray()) { _, which -> showTripDetail(trips[which]) }
            .setNegativeButton(S.cancel, null).showRtl()
    }

    private fun showTripDetail(trip: Trip) {
        val ar = S.arabic
        val msg = StringBuilder()
        msg.appendLine(tripSummaryLine(trip))
        msg.appendLine(if (ar) "سرعة متوسطة ${"%.0f".format(trip.avgSpeed)} كم/س • RPM أقصى ${trip.maxRpm} • حرارة قصوى ${trip.maxCoolant}°"
            else "Avg speed ${"%.0f".format(trip.avgSpeed)} km/h • Max RPM ${trip.maxRpm} • Max coolant ${trip.maxCoolant}°C")
        msg.appendLine(if (ar) "دعس قوي ${trip.heavyThrottleSec} ث • RPM عالٍ ${trip.highRpmSec} ث • عيّنات منحنى ${trip.samples.size}"
            else "Heavy throttle ${trip.heavyThrottleSec}s • High RPM ${trip.highRpmSec}s • Curve samples ${trip.samples.size}")
        if (trip.gpsPoints.isNotEmpty()) msg.appendLine(
            if (ar) "GPS: ${"%.1f".format(trip.gpsDistanceKm)} كم • قصوى ${"%.0f".format(trip.gpsMaxSpeed)} كم/س • ${trip.gpsPoints.size} نقطة مسار (ECU: ${"%.1f".format(trip.distanceKm)} كم)"
            else "GPS: ${"%.1f".format(trip.gpsDistanceKm)} km • max ${"%.0f".format(trip.gpsMaxSpeed)} km/h • ${trip.gpsPoints.size} trackpoints (ECU: ${"%.1f".format(trip.distanceKm)} km)")
        msg.appendLine()
        msg.appendLine(if (ar) "التحليل المحلي:" else "Local analysis:")
        TripAnalysis.localFindings(trip).forEach { msg.appendLine("• $it") }
        AlertDialog.Builder(this)
            .setTitle(if (ar) "تفاصيل الرحلة" else "Trip details")
            .setMessage(msg.toString())
            .setPositiveButton(if (ar) "🤖 حلّل الآن (ملف واحد)" else "🤖 Analyze now (one file)") { _, _ -> shareTrip(trip) }
            .setNeutralButton("QR") { _, _ -> showTripQr(trip) }
            .setNegativeButton(S.cancel, null).showRtl()
    }

    private fun shareLatestTrip() {
        val trip = latestTrip()
        if (trip == null) {
            toast(if (S.arabic) "لا رحلة بعد — اتصل بالقطعة وسُق أولًا" else "No trip yet — connect and drive first")
            return
        }
        shareTrip(trip)
    }

    private fun shareTrip(trip: Trip) {
        val p = prefs()
        p.edit().putInt("stat_analyses", p.getInt("stat_analyses", 0) + 1).apply()
        pendingSurvey = true
        shareTripFiles(trip)
    }

    /** ملف واحد فيه كل شيء: ملخص + منحنيات CSV + مسار GPX + JSON. */
    private fun singleReportFile(trip: Trip): String = buildString {
        appendLine(TripAnalysis.shareReport(trip)); if (userPhone().isNotEmpty()) appendLine("رقم التلفون/Phone: ${userPhone()}")
        appendLine()
        appendLine("===== منحنيات الرحلة / Trip curves (CSV) =====")
        appendLine(tripCsv(trip))
        if (trip.gpsPoints.isNotEmpty()) {
            appendLine("===== مسار GPS / GPS track (GPX) =====")
            appendLine(TripRecorder.toGpx(trip))
        }
        appendLine("===== البيانات الخام / Raw data (JSON) =====")
        appendLine(tripJson(trip))
    }

    /** «حلّل الآن»: ملف واحد فقط يُرسل، لا ثلاثة. */
    private fun shareTripFiles(trip: Trip) {
        val ar = S.arabic
        val dir = File(cacheDir, "reports").apply { mkdirs() }
        val stamp = SimpleDateFormat("yyyyMMdd-HHmm", Locale.US).format(Date(trip.startMs))
        val file = File(dir, "ben-prado-$stamp-report.json")
        runCatching { file.writeText(org.json.JSONObject().put("app","Prado Ben").put("phone",userPhone()).put("report",singleReportFile(trip)).put("connectionDiagnostics",ConnDiag.toJson()).put("trip",TripRecorder.toJson(trip)).toString(2)) }
            .onFailure { toast(if (ar) "تعذّر تجهيز ملف التقرير" else "Could not prepare report file"); return }
        val uri = runCatching {
            androidx.core.content.FileProvider.getUriForFile(this, "com.benprado.obd.fileprovider", file)
        }.getOrNull()
        if (uri == null) { toast(if (ar) "تعذّرت مشاركة الملف" else "Could not share file"); return }
        val intent = Intent(Intent.ACTION_SEND).apply {
            type = "application/json"
            clipData = android.content.ClipData.newUri(contentResolver, file.name, uri)
            putExtra(Intent.EXTRA_STREAM, uri)
            putExtra(Intent.EXTRA_TEXT, TripAnalysis.shareReport(trip) + if (userPhone().isNotEmpty()) "\nرقم التلفون/Phone: ${userPhone()}" else "")
            putExtra(Intent.EXTRA_SUBJECT, if (ar) "تقرير رحلة برادو بن" else "Prado trip report")
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        runCatching {
            startActivity(Intent.createChooser(intent,
                if (ar) "ابعت ملف التقرير (واتساب/بلوتوث/…)" else "Send report file"))
        }.onFailure { toast(if (ar) "لا تطبيق مشاركة متاح" else "No share app available") }
    }

    /** QR ملخص صغير يتصوّر بالتلفون — المنحنيات الكاملة في الملفات. */
    private fun showTripQr(trip: Trip) {
        val ar = S.arabic
        val summary = buildString {
            appendLine("Prado Ben trip ${SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.US).format(Date(trip.startMs))}")
            appendLine("${trip.durationSec / 60}min GPS-primary ${"%.1f".format(trip.primaryKm)}km ECU-supporting ${"%.1f".format(trip.distanceKm)}km")
            if (userPhone().isNotEmpty()) appendLine("phone ${userPhone()}")
            appendLine("max ${trip.maxSpeed}km/h rpm ${trip.maxRpm} coolant ${trip.maxCoolant}C starts ${trip.starts}")
            appendLine("fuel ${"%.2f".format(trip.fuelLiters)}L DTC ${if (trip.dtcs.isEmpty()) "none" else trip.dtcs.joinToString()}")
            TripAnalysis.localFindings(trip).take(4).forEach { appendLine("- $it") }
        }
        val bmp = runCatching {
            val matrix = com.google.zxing.qrcode.QRCodeWriter().encode(
                summary, com.google.zxing.BarcodeFormat.QR_CODE, 720, 720)
            Bitmap.createBitmap(720, 720, Bitmap.Config.RGB_565).apply {
                for (x in 0 until 720) for (y in 0 until 720)
                    setPixel(x, y, if (matrix[x, y]) Color.BLACK else Color.WHITE)
            }
        }.getOrNull()
        if (bmp == null) { toast(if (ar) "تعذّر توليد QR" else "QR failed"); return }
        val iv = ImageView(this).apply {
            setImageBitmap(bmp); adjustViewBounds = true
            setPadding(dp(16), dp(16), dp(16), dp(16))
        }
        AlertDialog.Builder(this)
            .setTitle(if (ar) "QR ملخص الرحلة — صوّره بتلفونك" else "Trip summary QR — scan it")
            .setView(iv).setPositiveButton(S.ok, null).showRtl()
    }

    // ---------- كل البيانات والمفضلة ----------

    private fun favoriteCodes(): MutableSet<String> =
        getSharedPreferences("benprado", MODE_PRIVATE).getStringSet("favorites", emptySet())!!.toMutableSet()

    private fun updateFavorites() {
        val favs = favoriteCodes().mapNotNull { ExtraPids.byCode(it) }
        favoritesView.text = if (favs.isEmpty()) "" else
            "⭐ " + favs.joinToString("   •   ") { "${it.label}: ${ExtraData.displayValue(it)}" }
    }

    /** كل البيانات: قائمة احترافية مرصوصة تنسحب لفوق، صفوف أنيقة اسم/قيمة/وحدة. */
    private fun showAllData() {
        val ar = S.arabic
        val favs = favoriteCodes()
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(0xFF0D1219.toInt())
            setPadding(dp(10), dp(8), dp(10), dp(8))
        }
        fun row(name: String, value: String, unit: String, code: String?, zebra: Boolean) {
            val r = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                layoutDirection = if (S.arabic) View.LAYOUT_DIRECTION_RTL else View.LAYOUT_DIRECTION_LTR
                setPadding(dp(12), dp(10), dp(12), dp(10))
                background = GradientDrawable().apply {
                    cornerRadius = dp(12).toFloat()
                    setColor(if (zebra) 0xFF141C26.toInt() else 0xFF10161F.toInt())
                }
            }
            val star = TextView(this).apply {
                text = if (code != null && code in favs) "⭐" else "☆"
                textSize = 17f; setPadding(0, 0, dp(8), 0)
            }
            val nameTv = TextView(this).apply {
                text = name; setTextColor(0xFFF4F1EA.toInt()); textSize = 16f
                layoutParams = LinearLayout.LayoutParams(0, -2, 1f)
            }
            val valTv = TextView(this).apply {
                text = value; setTextColor(0xFF38E1FF.toInt()); textSize = 17f
                typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
                gravity = Gravity.END
            }
            val unitTv = TextView(this).apply {
                text = unit; setTextColor(0xFF9AA7B4.toInt()); textSize = 13f
                setPadding(dp(5), 0, 0, 0); minWidth = dp(44)
            }
            r.addView(star); r.addView(nameTv); r.addView(valTv); r.addView(unitTv)
            if (code != null) r.setOnClickListener {
                val set = favoriteCodes()
                if (code in set) set.remove(code) else set.add(code)
                getSharedPreferences("benprado", MODE_PRIVATE).edit().putStringSet("favorites", set).apply()
                star.text = if (code in set) "⭐" else "☆"
                updateFavorites()
            }
            val lp = LinearLayout.LayoutParams(-1, -2); lp.bottomMargin = dp(6)
            col.addView(r, lp)
        }
        ExtraPids.all.forEachIndexed { i, def ->
            val v = ExtraData.values[def.code]
            val disp = ExtraData.displayValue(def)
            // افصل الرقم عن الوحدة لصف أنيق، والنصوص الوصفية تبقى كاملة
            val numPart = if (v != null && def.code !in listOf("0103", "011C"))
                disp.removeSuffix(" " + def.unitLabel) else disp
            row("${def.label}  (${def.code})", numPart, if (v != null) def.unitLabel else "", def.code, i % 2 == 0)
        }
        val atf = ExtraData.atfTempC
        row(if (ar) "حرارة زيت الجير ATF — تجريبي (21D9)" else "ATF temp — experimental (21D9)",
            atf?.let { "%.0f".format(it) } ?: (if (ar) "ما ردت وحدة الجير" else "No reply"),
            if (atf != null) "°C" else "", null, true)
        if (ExtraData.protocol.isNotEmpty())
            row(if (ar) "بروتوكول الاتصال" else "Protocol", ExtraData.protocol, "", null, false)
        val scroll = ScrollView(this).apply {
            setBackgroundColor(0xFF0D1219.toInt())
            isVerticalScrollBarEnabled = true
            addView(col)
        }
        AlertDialog.Builder(this)
            .setTitle(if (ar) "📊 كل البيانات — اضغط الصف لتثبيت ⭐" else "📊 All data — tap a row to pin ⭐")
            .setView(scroll)
            .setNegativeButton(S.ok, null).showRtl()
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
                    .setPositiveButton(S.ok, null).showRtl()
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
            .setNegativeButton(S.cancel, null).showRtl()
    }

    private fun toast(msg: String) = Toast.makeText(this, msg, Toast.LENGTH_LONG).show()
}

/** حرف S عريض: مفرّغ باهت في العادي، وأحمر متدرج في الرياضي. بدون دائرة. */
class SportSView(context: Context) : View(context) {
    var sport: Boolean = false
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD_ITALIC)
        textAlign = Paint.Align.CENTER
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat(); val h = height.toFloat()
        paint.textSize = h * 0.70f
        paint.textScaleX = 1.12f
        val baseline = h / 2f - (paint.descent() + paint.ascent()) / 2f
        if (sport) {
            paint.style = Paint.Style.FILL
            paint.shader = LinearGradient(0f, h, 0f, 0f,
                intArrayOf(0xFFB71C1C.toInt(), 0xFFE53935.toInt(), 0xFFFF7043.toInt()),
                null, Shader.TileMode.CLAMP)
            paint.setShadowLayer(h * 0.16f, 0f, 0f, 0xCCFF5722.toInt())
            canvas.drawText("S", w * 0.5f, baseline, paint)
            paint.shader = null; paint.clearShadowLayer()
        } else {
            paint.style = Paint.Style.STROKE
            paint.strokeWidth = h * 0.045f
            paint.color = 0x8C9AA7B4.toInt()
            paint.shader = null; paint.clearShadowLayer()
            canvas.drawText("S", w * 0.5f, baseline, paint)
            paint.style = Paint.Style.FILL
        }
    }
}



/** منحنى استهلاك شهري: الشهور تحت، ريال فوق، خط ونقاط وقيم. */
class FuelChartView(context: Context, private val data: List<Pair<String, Double>>,
                    private val ar: Boolean) : View(context) {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (data.isEmpty()) return
        val w = width.toFloat(); val h = height.toFloat()
        val left = 64f; val right = w - 24f; val top = 36f; val bottom = h - 52f
        val maxV = maxOf(100.0, data.maxOf { it.second } * 1.15)
        // شبكة ومحور ريال فوق/يسار
        paint.textSize = 26f; paint.textAlign = Paint.Align.RIGHT
        for (i in 0..4) {
            val v = maxV * i / 4; val y = bottom - (bottom - top) * i / 4f
            paint.color = 0x33FFFFFF; paint.strokeWidth = 1f; paint.style = Paint.Style.STROKE
            canvas.drawLine(left, y, right, y, paint)
            paint.style = Paint.Style.FILL; paint.color = 0xFF9AA7B4.toInt()
            canvas.drawText("%.0f".format(v), left - 8f, y + 9f, paint)
        }
        paint.textAlign = Paint.Align.LEFT; paint.color = 0xFFD8B36A.toInt(); paint.textSize = 28f
        canvas.drawText(if (ar) "ريال" else "QAR", left, 28f, paint)
        val stepX = if (data.size > 1) (right - left) / (data.size - 1) else 0f
        val pts = data.mapIndexed { i, (_, v) ->
            (left + stepX * i) to (bottom - ((bottom - top) * (v / maxV)).toFloat())
        }
        // تعبئة تحت المنحنى
        val area = Path().apply {
            moveTo(pts.first().first, bottom)
            pts.forEach { lineTo(it.first, it.second) }
            lineTo(pts.last().first, bottom); close()
        }
        paint.style = Paint.Style.FILL; paint.color = 0x2638E1FF
        canvas.drawPath(area, paint)
        // الخط
        paint.style = Paint.Style.STROKE; paint.color = 0xFF38E1FF.toInt(); paint.strokeWidth = 5f
        paint.strokeJoin = Paint.Join.ROUND; paint.strokeCap = Paint.Cap.ROUND
        val line = Path().apply {
            moveTo(pts.first().first, pts.first().second)
            pts.drop(1).forEach { lineTo(it.first, it.second) }
        }
        canvas.drawPath(line, paint)
        // نقاط وقيم وشهور تحت
        paint.textAlign = Paint.Align.CENTER
        pts.forEachIndexed { i, (x, y) ->
            paint.style = Paint.Style.FILL; paint.color = 0xFFD8B36A.toInt()
            canvas.drawCircle(x, y, 8f, paint)
            paint.color = 0xFFF4F1EA.toInt(); paint.textSize = 24f
            canvas.drawText("%.0f".format(data[i].second), x, y - 18f, paint)
            paint.color = 0xFF9AA7B4.toInt(); paint.textSize = 23f
            canvas.drawText(data[i].first.takeLast(2), x, bottom + 36f, paint)
        }
    }
}


/** خريطة مسارات GPS مرسومة من النقاط المحفوظة (بدون بلاطات خارجية). */
class TrackMapView(context: Context, private val tracks: List<List<GpsPoint>>) : View(context) {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat(); val h = height.toFloat()
        canvas.drawColor(0xFF0B1016.toInt())
        val pts = tracks.flatten(); if (pts.isEmpty()) return
        var minLat = pts.minOf { it.lat }; var maxLat = pts.maxOf { it.lat }
        var minLon = pts.minOf { it.lon }; var maxLon = pts.maxOf { it.lon }
        if (maxLat - minLat < 0.001) { maxLat += 0.0005; minLat -= 0.0005 }
        if (maxLon - minLon < 0.001) { maxLon += 0.0005; minLon -= 0.0005 }
        val pad = 36f
        fun x(lon: Double) = pad + ((lon - minLon) / (maxLon - minLon)).toFloat() * (w - pad * 2)
        fun y(lat: Double) = h - pad - ((lat - minLat) / (maxLat - minLat)).toFloat() * (h - pad * 2)
        paint.style = Paint.Style.STROKE; paint.color = 0x22FFFFFF; paint.strokeWidth = 1f
        for (i in 0..6) {
            canvas.drawLine(pad + (w - pad * 2) * i / 6f, pad, pad + (w - pad * 2) * i / 6f, h - pad, paint)
            canvas.drawLine(pad, pad + (h - pad * 2) * i / 6f, w - pad, pad + (h - pad * 2) * i / 6f, paint)
        }
        val colors = listOf(0xFF38E1FF.toInt(), 0xFFD8B36A.toInt(), 0xFF00E676.toInt(),
            0xFFFF7A18.toInt(), 0xFFFF2D55.toInt())
        tracks.forEachIndexed { ti, track ->
            paint.color = colors[ti % colors.size]; paint.strokeWidth = 5f
            paint.strokeJoin = Paint.Join.ROUND; paint.strokeCap = Paint.Cap.ROUND
            val path = Path()
            track.forEachIndexed { i, pt ->
                if (i == 0) path.moveTo(x(pt.lon), y(pt.lat)) else path.lineTo(x(pt.lon), y(pt.lat))
            }
            canvas.drawPath(path, paint)
            paint.style = Paint.Style.FILL
            paint.color = 0xFF00E676.toInt()
            canvas.drawCircle(x(track.first().lon), y(track.first().lat), 9f, paint)
            paint.color = 0xFFFF2D2D.toInt()
            canvas.drawCircle(x(track.last().lon), y(track.last().lat), 9f, paint)
            paint.style = Paint.Style.STROKE
        }
        paint.style = Paint.Style.FILL; paint.textSize = 26f
        paint.textAlign = Paint.Align.LEFT
        paint.color = 0xFFFFFFFF.toInt(); canvas.drawText("N ↑", pad, 30f, paint)
        paint.color = 0xFF00E676.toInt()
        canvas.drawText(if (S.arabic) "● البداية" else "● start", pad + 70f, 30f, paint)
        paint.color = 0xFFFF2D2D.toInt()
        canvas.drawText(if (S.arabic) "● النهاية" else "● end", pad + 230f, 30f, paint)
    }
}
