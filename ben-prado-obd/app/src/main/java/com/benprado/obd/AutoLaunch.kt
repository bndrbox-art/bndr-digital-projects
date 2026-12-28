package com.benprado.obd

import android.Manifest
import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager

/**
 * التشغيل التلقائي (v29): التطبيق يفتح براه أول ما العربية تدور/الشاشة تشتغل
 * عشان الرحلات تتسجل بدون ما بندر يفتحه يدويًا كل مرة.
 *
 * الطرق كلها مع بعض، لأن شاشات MTK الصينية بتختلف في البتسمح بيه:
 *  1. BOOT_COMPLETED / QUICKBOOT_POWERON / MY_PACKAGE_REPLACED (BootReceiver)
 *  2. POWER_CONNECTED (طاقة وصلت = السويتش اتفتح في أغلب الشاشات)
 *  3. بلوتوث اشتغل (STATE_ON) أو قطعة OBDII اتصلت (ACL_CONNECTED)
 *  4. خدمة أمامية خفيفة (TripForegroundService) تبقي العملية حية وتسجل
 *     GPS/زمن حتى لو الواجهة ما فتحت، وإشعارها فيه fullScreenIntent
 *     بيفتح الواجهة لو النظام منع الفتح المباشر من الخلفية.
 *  5. مستقبِل حي داخل الخدمة لـ SCREEN_ON (ما بيصل عبر المانيفست).
 *
 * حد صريح: منطق اتصال BLE مربوط بـ MainActivity (المسار المثبت على شاشة
 * بندر)، فما اتنقل للخدمة. الخدمة تسجل GPS/زمن كحد أدنى وتفتح الواجهة؛
 * قرايات ECU تبدأ أول ما الواجهة تفتح وتربط كالمعتاد.
 */
object AutoLaunch {
    const val PREF = "auto_launch"
    const val FGS_NOTIF_ID = 2901
    const val FSI_NOTIF_ID = 2902
    private const val CHANNEL_ID = "benprado_trip"

    /** الواجهة ظاهرة الآن؟ يحدّثها MainActivity في onResume/onPause. */
    @Volatile var activityVisible = false

    @Volatile private var lastLaunchMs = 0L

    fun enabled(ctx: Context): Boolean =
        ctx.getSharedPreferences("benprado", Context.MODE_PRIVATE).getBoolean(PREF, true)

    fun setEnabled(ctx: Context, on: Boolean) {
        ctx.getSharedPreferences("benprado", Context.MODE_PRIVATE)
            .edit().putBoolean(PREF, on).apply()
        if (on) startService(ctx, launchUi = false)
        else runCatching { ctx.stopService(Intent(ctx, TripForegroundService::class.java)) }
    }

    /** عند فتح التطبيق يدويًا: شغّل الخدمة عشان العملية تعيش وتسجل. */
    fun onAppOpened(ctx: Context) {
        if (enabled(ctx)) startService(ctx, launchUi = false)
    }

    fun isObdName(name: String): Boolean {
        val n = name.uppercase()
        return n.contains("OBD") || n.contains("ELM") || n.contains("V-LINK") ||
            n.contains("KONNWEI") || n.contains("VGATE")
    }

    /**
     * نقطة دخول كل المحفزات. force=true لمحفزات الإقلاع/الطاقة (تتجاوز
     * التهدئة)، وباقي المحفزات مهدّأة 10 ثوانٍ عشان ما تتكرر الفتحات.
     */
    fun handleTrigger(ctx: Context, reason: String, force: Boolean = false) {
        if (!enabled(ctx)) return
        val app = ctx.applicationContext
        TripRecorder.init(app)
        val serviceOk = startService(app, launchUi = true)
        if (!activityVisible) {
            val now = System.currentTimeMillis()
            if (force || now - lastLaunchMs > 10_000) {
                lastLaunchMs = now
                launchUi(app, reason)
                // لو الخدمة ما قامت (النظام منع FGS من الخلفية)، إشعار
                // full-screen هو الطريق البديل لفتح الواجهة.
                if (!serviceOk) postFullScreenNotification(app)
            }
        }
    }

    fun launchUi(ctx: Context, reason: String) {
        if (activityVisible) return
        val intent = Intent(ctx, MainActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or
                Intent.FLAG_ACTIVITY_SINGLE_TOP)
            putExtra("auto_launch_reason", reason)
        }
        // على رومات MTK المتساهلة ده بيفتح طوالي؛ على أندرويد صارم
        // (10+) ممكن النظام يتجاهله بصمت، وعشان كده في fullScreenIntent.
        runCatching { ctx.startActivity(intent) }
    }

    private fun hasLocationPermission(ctx: Context): Boolean =
        ctx.checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) ==
            PackageManager.PERMISSION_GRANTED ||
            ctx.checkSelfPermission(Manifest.permission.ACCESS_COARSE_LOCATION) ==
            PackageManager.PERMISSION_GRANTED

    /** يرجع true لو الخدمة قامت أو كانت قائمة أصلًا. */
    fun startService(ctx: Context, launchUi: Boolean): Boolean {
        if (TripForegroundService.running) {
            // حدّث إشعارها (fullScreenIntent) واطلب فتح الواجهة منها
            runCatching {
                ctx.startService(Intent(ctx, TripForegroundService::class.java)
                    .putExtra("launch_ui", launchUi))
            }
            return true
        }
        // أندرويد 14+: خدمة أمامية نوع location بدون صلاحية موقع = انهيار،
        // فما نبدأها أصلًا لحدي ما الصلاحية تتاخد من الواجهة.
        if (Build.VERSION.SDK_INT >= 34 && !hasLocationPermission(ctx)) return false
        val intent = Intent(ctx, TripForegroundService::class.java)
            .putExtra("launch_ui", launchUi)
        return runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O)
                ctx.startForegroundService(intent)
            else ctx.startService(intent)
            true
        }.getOrDefault(false)
    }

    private fun mainPendingIntent(ctx: Context, requestCode: Int): PendingIntent {
        val intent = Intent(ctx, MainActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or
                Intent.FLAG_ACTIVITY_SINGLE_TOP)
        }
        return PendingIntent.getActivity(
            ctx, requestCode, intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
    }

    fun ensureChannel(ctx: Context) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val nm = ctx.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
            ?: return
        if (nm.getNotificationChannel(CHANNEL_ID) == null) {
            val ch = NotificationChannel(
                CHANNEL_ID,
                if (S.arabic) "تسجيل الرحلة" else "Trip recording",
                NotificationManager.IMPORTANCE_HIGH
            ).apply {
                description = if (S.arabic) "برادو بن يسجل رحلتك"
                else "Ben Prado is recording your trip"
                setShowBadge(false)
            }
            nm.createNotificationChannel(ch)
        }
    }

    /** إشعار الخدمة/الفتح: ضغطة أو full-screen بيفتح الواجهة. */
    fun buildNotification(ctx: Context): Notification {
        ensureChannel(ctx)
        val ar = ctx.getSharedPreferences("benprado", Context.MODE_PRIVATE)
            .getBoolean("arabic", true)
        val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O)
            Notification.Builder(ctx, CHANNEL_ID) else Notification.Builder(ctx)
        val pi = mainPendingIntent(ctx, 29)
        builder
            .setSmallIcon(android.R.drawable.stat_sys_data_bluetooth)
            .setContentTitle(if (ar) "برادو بن" else "Ben Prado")
            .setContentText(
                if (ar) "تسجيل الرحلة شغال — اضغط للفتح"
                else "Trip recording is on — tap to open"
            )
            .setContentIntent(pi)
            .setFullScreenIntent(pi, true)
            .setOngoing(true)
            .setCategory(Notification.CATEGORY_CALL)
            .setVisibility(Notification.VISIBILITY_PUBLIC)
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O)
            builder.setPriority(Notification.PRIORITY_HIGH)
        return builder.build()
    }

    private fun postFullScreenNotification(ctx: Context) {
        val nm = ctx.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
            ?: return
        runCatching { nm.notify(FSI_NOTIF_ID, buildNotification(ctx)) }
    }

    fun cancelFullScreenNotification(ctx: Context) {
        val nm = ctx.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
            ?: return
        runCatching { nm.cancel(FSI_NOTIF_ID) }
    }
}

/** مستقبِل الإقلاع/الطاقة/البلوتوث — معلن في المانيفست. */
class BootReceiver : BroadcastReceiver() {
    @SuppressLint("MissingPermission")
    override fun onReceive(context: Context, intent: Intent) {
        when (intent.action) {
            Intent.ACTION_BOOT_COMPLETED,
            Intent.ACTION_LOCKED_BOOT_COMPLETED,
            "android.intent.action.QUICKBOOT_POWERON",
            "com.htc.intent.action.QUICKBOOT_POWERON",
            Intent.ACTION_MY_PACKAGE_REPLACED ->
                AutoLaunch.handleTrigger(context, "boot", force = true)

            Intent.ACTION_POWER_CONNECTED ->
                AutoLaunch.handleTrigger(context, "power", force = true)

            BluetoothAdapter.ACTION_STATE_CHANGED -> {
                val state = intent.getIntExtra(BluetoothAdapter.EXTRA_STATE, -1)
                if (state == BluetoothAdapter.STATE_ON)
                    AutoLaunch.handleTrigger(context, "bluetooth_on")
            }

            BluetoothDevice.ACTION_ACL_CONNECTED -> {
                val device: BluetoothDevice? = runCatching {
                    if (Build.VERSION.SDK_INT >= 33)
                        intent.getParcelableExtra(
                            BluetoothDevice.EXTRA_DEVICE, BluetoothDevice::class.java
                        )
                    else @Suppress("DEPRECATION")
                        intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE)
                }.getOrNull()
                if (device == null) return
                val remembered = context.getSharedPreferences("benprado", Context.MODE_PRIVATE)
                    .getString("last_bt_address", null)
                val name = runCatching { device.name }.getOrNull() ?: ""
                // بس قطعتنا: المحفوظة أو اسم OBDII/ELM — لا أي جهاز بلوتوث
                if (device.address == remembered || AutoLaunch.isObdName(name))
                    AutoLaunch.handleTrigger(context, "obd_connected")
            }
        }
    }
}

/**
 * خدمة أمامية خفيفة: تبقي العملية حية، تسجل GPS/زمن في TripRecorder حتى
 * لو الواجهة ما فتحت، وتفتح الواجهة عند الشاشة/المحفزات. ما بتمس منطق
 * اتصال BLE في MainActivity/ObdHub إطلاقًا.
 */
class TripForegroundService : Service() {
    companion object {
        @Volatile var running = false
            private set
    }

    private var locationManager: LocationManager? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private val handler = Handler(Looper.getMainLooper())
    private var screenReceiver: BroadcastReceiver? = null
    private var lastScreenLaunchMs = 0L

    private val gpsListener = object : LocationListener {
        override fun onLocationChanged(loc: Location) {
            TripRecorder.onGps(
                GpsPoint(
                    loc.time, loc.latitude, loc.longitude,
                    if (loc.hasAltitude()) loc.altitude else 0.0,
                    if (loc.hasSpeed()) loc.speed * 3.6 else 0.0,
                    if (loc.hasAccuracy()) loc.accuracy.toDouble() else 999.0
                )
            )
        }
        @Deprecated("deprecated")
        override fun onStatusChanged(p: String?, st: Int, e: Bundle?) {}
        override fun onProviderEnabled(p: String) {}
        override fun onProviderDisabled(p: String) {}
    }

    /** حفظ دوري للرحلة الحالية حتى لو GPS واقف مؤقتًا. */
    private val saveTick = object : Runnable {
        override fun run() {
            TripRecorder.current?.let { TripRecorder.save(it) }
            handler.postDelayed(this, 60_000)
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        TripRecorder.init(this)
        S.arabic = getSharedPreferences("benprado", MODE_PRIVATE).getBoolean("arabic", true)
        val notif = AutoLaunch.buildNotification(this)
        val ok = runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q)
                startForeground(
                    AutoLaunch.FGS_NOTIF_ID, notif,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION
                )
            else startForeground(AutoLaunch.FGS_NOTIF_ID, notif)
            true
        }.getOrDefault(false)
        if (!ok) { stopSelf(); return }
        running = true
        startGps()
        acquireWakeLock()
        registerScreenReceiver()
        handler.postDelayed(saveTick, 60_000)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (!AutoLaunch.enabled(this)) { stopSelf(); return START_NOT_STICKY }
        // إعادة نشر الإشعار عشان fullScreenIntent يشتغل مع كل محفز جديد
        runCatching {
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
            nm?.notify(AutoLaunch.FGS_NOTIF_ID, AutoLaunch.buildNotification(this))
        }
        if (intent?.getBooleanExtra("launch_ui", false) == true)
            AutoLaunch.launchUi(this, "service")
        return START_STICKY
    }

    @SuppressLint("MissingPermission")
    private fun startGps() {
        if (checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) !=
            PackageManager.PERMISSION_GRANTED &&
            checkSelfPermission(Manifest.permission.ACCESS_COARSE_LOCATION) !=
            PackageManager.PERMISSION_GRANTED
        ) return
        val lm = getSystemService(Context.LOCATION_SERVICE) as? LocationManager ?: return
        locationManager = lm
        // نفس إيقاع الواجهة؛ TripRecorder بيرفض النقاط المتقاربة <900ms
        // فازدواج الخدمة+الواجهة ما بيضاعف المسافة.
        runCatching { lm.requestLocationUpdates(LocationManager.GPS_PROVIDER, 1000L, 2f, gpsListener) }
        runCatching { lm.requestLocationUpdates(LocationManager.NETWORK_PROVIDER, 2000L, 5f, gpsListener) }
    }

    private fun acquireWakeLock() {
        runCatching {
            val pm = getSystemService(Context.POWER_SERVICE) as? PowerManager ?: return
            wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "benprado:trip").apply {
                setReferenceCounted(false)
                acquire(6 * 60 * 60 * 1000L) // 6 ساعات كحد أقصى، لا للأبد
            }
        }
    }

    /** SCREEN_ON ما بيصل عبر المانيفست — مستقبِل حي طول ما الخدمة قائمة. */
    private fun registerScreenReceiver() {
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                if (intent.action != Intent.ACTION_SCREEN_ON) return
                val now = System.currentTimeMillis()
                if (now - lastScreenLaunchMs < 60_000) return
                lastScreenLaunchMs = now
                AutoLaunch.handleTrigger(context, "screen_on")
            }
        }
        screenReceiver = receiver
        runCatching { registerReceiver(receiver, IntentFilter(Intent.ACTION_SCREEN_ON)) }
    }

    override fun onDestroy() {
        running = false
        handler.removeCallbacks(saveTick)
        runCatching { locationManager?.removeUpdates(gpsListener) }
        runCatching { screenReceiver?.let { unregisterReceiver(it) } }
        runCatching { if (wakeLock?.isHeld == true) wakeLock?.release() }
        TripRecorder.current?.let { TripRecorder.save(it) }
        super.onDestroy()
    }
}
