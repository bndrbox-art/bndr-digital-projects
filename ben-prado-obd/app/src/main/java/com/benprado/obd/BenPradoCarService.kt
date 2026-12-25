package com.benprado.obd

import android.content.Intent
import android.os.Handler
import android.os.Looper
import androidx.car.app.CarAppService
import androidx.car.app.Screen
import androidx.car.app.Session
import androidx.car.app.model.Action
import androidx.car.app.model.ItemList
import androidx.car.app.model.ListTemplate
import androidx.car.app.model.Row
import androidx.car.app.model.Template
import androidx.car.app.validation.HostValidator

/**
 * Android Auto: يعرض بيانات OBD الحية على شاشة السيارة عبر Car App Library.
 * بندر يشغّل التطبيق/الاتصال من الهاتف ويلمس/يعاين في شاشة السيارة.
 * ملاحظة: Android Auto يقيّد فئات التطبيقات المسموحة؛ التثبيت الجانبي (sideload)
 * يحتاج تفعيل "مصادر غير معروفة" في إعدادات Android Auto للمطوّرين على الهاتف.
 */
class BenPradoCarService : CarAppService() {
    override fun createHostValidator(): HostValidator = HostValidator.ALLOW_ALL_HOSTS_VALIDATOR
    override fun onCreateSession(): Session = object : Session() {
        override fun onCreateScreen(intent: Intent): Screen = BenPradoCarScreen(carContext)
    }
}

class BenPradoCarScreen(carContext: androidx.car.app.CarContext) : Screen(carContext) {
    private val handler = Handler(Looper.getMainLooper())
    private val refresher = object : Runnable {
        override fun run() {
            invalidate()
            handler.postDelayed(this, 2000)
        }
    }

    init {
        handler.postDelayed(refresher, 2000)
    }

    override fun onGetTemplate(): Template {
        val s = ObdHub.state
        val trip = TripRecorder.current
        val ar = S.arabic
        val list = ItemList.Builder()
            .addItem(Row.Builder().setTitle(S.statusText(s)).build())
            .addItem(Row.Builder().setTitle("RPM: ${s.rpm}   |   ${S.speed}: ${s.speed} ${S.kmh}").build())
            .addItem(Row.Builder().setTitle(
                "${S.coolant}: ${s.coolant}°C   |   MAF: ${"%.1f".format(s.maf)} g/s   |   ${S.battery}: ${s.voltage}"
            ).build())
            .addItem(Row.Builder().setTitle(
                "STFT: ${"%.1f".format(s.stft)}%   |   LTFT: ${"%.1f".format(s.ltft)}%" +
                    if (s.throttle >= 0) "   |   ${if (ar) "الدعس" else "Throttle"}: ${"%.0f".format(s.throttle)}%" else ""
            ).build())
        if (trip != null) {
            list.addItem(Row.Builder().setTitle(
                (if (ar) "الرحلة: " else "Trip: ") +
                    "${"%.1f".format(trip.distanceKm)} km • ${trip.durationSec / 60} min • " +
                    (if (ar) "تدوير ${trip.starts}" else "starts ${trip.starts}")
            ).build())
        }
        list.addItem(Row.Builder().setTitle(
            if (s.dtcs.isEmpty()) S.noFaults else "${S.faultsFound}: ${s.dtcs.joinToString()}"
        ).build())

        return ListTemplate.Builder()
            .setSingleList(list.build())
            .setTitle("بن برادو — Prado 2006 GX")
            .setHeaderAction(Action.APP_ICON)
            .build()
    }
}
