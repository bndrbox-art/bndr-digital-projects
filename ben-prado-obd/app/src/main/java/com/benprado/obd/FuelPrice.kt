package com.benprado.obd

import android.content.Context
import java.net.HttpURLConnection
import java.net.URL
import java.util.Calendar
import java.util.Locale
import java.util.TimeZone

/**
 * تحديث سعر بنزين 91 (ممتاز) تلقائيًا من الإعلان الرسمي الشهري لقطر للطاقة
 * كما تنشره وكالة الأنباء القطرية (قنا) على qna.org.qa.
 *
 * - يعمل فقط عند وجود نت، في خيط خلفي، ولا يعطّل التطبيق أبدًا.
 * - عند أي فشل (لا نت/تغيّر شكل الصفحة) يبقى السعر المحفوظ كما هو (يدوي أو آخر رسمي).
 * - تعديل بندر اليدوي في شهر ما لا يُستبدل تلقائيًا في نفس الشهر.
 * - لا تُرسل أي بيانات شخصية؛ طلب قراءة صفحة عامة فقط.
 */
object FuelPriceUpdater {

    data class Result(val price: Double, val effectiveMonth: String, val sourceUrl: String)

    private val MONTHS = arrayOf(
        "january", "february", "march", "april", "may", "june",
        "july", "august", "september", "october", "november", "december"
    )

    /** الشهر الساري حاليًا بتوقيت قطر بصيغة yyyy-MM. */
    fun currentMonthKey(nowMs: Long = System.currentTimeMillis()): String {
        val c = Calendar.getInstance(TimeZone.getTimeZone("Asia/Qatar"))
        c.timeInMillis = nowMs
        return "%04d-%02d".format(Locale.US, c.get(Calendar.YEAR), c.get(Calendar.MONTH) + 1)
    }

    /**
     * محاولة تحديث صامتة عند فتح التطبيق:
     * - لو السعر الرسمي لشهرنا الحالي محفوظ أصلًا، لا شيء.
     * - لو بندر عدّل السعر يدويًا هذا الشهر، لا نلمسه.
     * - محاولة فاشلة لا تتكرر إلا بعد 6 ساعات.
     */
    fun maybeUpdate(ctx: Context, onUpdated: (Double) -> Unit) {
        val p = ctx.getSharedPreferences("benprado", Context.MODE_PRIVATE)
        val month = currentMonthKey()
        if (p.getString("fuel_price_month", "") == month &&
            p.getString("fuel_price_source", "") == "qna") return
        if (p.getString("fuel_price_manual_month", "") == month) return
        val lastAttempt = p.getLong("fuel_price_last_attempt", 0L)
        if (System.currentTimeMillis() - lastAttempt < 6L * 3600 * 1000) return
        Thread {
            runCatching {
                p.edit().putLong("fuel_price_last_attempt", System.currentTimeMillis()).apply()
                val r = fetchCurrentPrice() ?: return@Thread
                save(ctx, r)
                onUpdated(r.price)
            }
        }.apply { isDaemon = true }.start()
    }

    /** تحديث فوري بطلب المستخدم من الإعدادات (يتجاوز التهدئة، ويحترم اليدوي إلا لو force). */
    fun updateNow(ctx: Context, force: Boolean, onDone: (Result?) -> Unit) {
        Thread {
            val r = runCatching { fetchCurrentPrice() }.getOrNull()
            if (r != null) {
                val p = ctx.getSharedPreferences("benprado", Context.MODE_PRIVATE)
                if (force) p.edit().remove("fuel_price_manual_month").apply()
                save(ctx, r)
            }
            onDone(r)
        }.apply { isDaemon = true }.start()
    }

    private fun save(ctx: Context, r: Result) {
        ctx.getSharedPreferences("benprado", Context.MODE_PRIVATE).edit()
            .putFloat("fuel_price", r.price.toFloat())
            .putString("fuel_price_source", "qna")
            .putString("fuel_price_month", r.effectiveMonth)
            .putString("fuel_price_url", r.sourceUrl)
            .putLong("fuel_price_updated_at", System.currentTimeMillis())
            .apply()
    }

    /** جلب إعلان الشهر الحالي من قنا وتجربة صيغ الروابط المعروفة. */
    fun fetchCurrentPrice(nowMs: Long = System.currentTimeMillis()): Result? {
        val cal = Calendar.getInstance(TimeZone.getTimeZone("Asia/Qatar"))
        cal.timeInMillis = nowMs
        val year = cal.get(Calendar.YEAR)
        val monthIdx = cal.get(Calendar.MONTH) // 0-based, الشهر الساري
        val monthName = MONTHS[monthIdx]
        // الإعلان يصدر آخر الشهر السابق
        val prev = Calendar.getInstance(TimeZone.getTimeZone("Asia/Qatar"))
        prev.timeInMillis = nowMs
        prev.add(Calendar.MONTH, -1)
        val prevYear = prev.get(Calendar.YEAR)
        val prevMonth = prev.get(Calendar.MONTH) + 1
        val lastDay = prev.getActualMaximum(Calendar.DAY_OF_MONTH)

        val slugs = listOf(
            "qatarenergy-sets-fuel-prices-for-$monthName-$year",
            "qatarenergy-announces-fuel-prices-for-$monthName-$year",
            "qatarenergy-sets-fuel-prices-for-$monthName",
            "qatarenergy-announces-fuel-prices-for-$monthName",
            "qatarenergy-sets-$monthName-fuel-prices",
            "qatarenergy-announces-$monthName-$year-fuel-prices",
            "qatarenergy-announces-$monthName-fuel-prices"
        )
        val urls = mutableListOf<String>()
        for (day in lastDay downTo (lastDay - 3)) {
            for (slug in slugs) {
                urls.add("https://qna.org.qa/en/News-Area/News/$prevYear-$prevMonth/$day/$slug")
            }
            for (slug in slugs) {
                val date = "%02d/%02d/%04d".format(Locale.US, day, prevMonth, prevYear)
                urls.add("https://qna.org.qa/en/news/news-details?id=$slug&date=$date")
            }
        }
        for (url in urls) {
            val html = fetch(url) ?: continue
            val price = parsePremium91(html, monthName, year) ?: continue
            return Result(price, currentMonthKey(nowMs), url)
        }
        return null
    }

    private fun fetch(url: String): String? {
        var conn: HttpURLConnection? = null
        return try {
            conn = (URL(url).openConnection() as HttpURLConnection).apply {
                connectTimeout = 6000
                readTimeout = 8000
                instanceFollowRedirects = true
                setRequestProperty("User-Agent", "BenPrado/11.0 (Android)")
                setRequestProperty("Accept", "text/html")
            }
            if (conn.responseCode != 200) return null
            conn.inputStream.bufferedReader(Charsets.UTF_8).use { reader ->
                val sb = StringBuilder()
                val buf = CharArray(8192)
                while (true) {
                    val n = reader.read(buf)
                    if (n <= 0) break
                    sb.append(buf, 0, n)
                    if (sb.length > 600_000) break
                }
                sb.toString()
            }
        } catch (t: Throwable) {
            null
        } finally {
            runCatching { conn?.disconnect() }
        }
    }

    /**
     * استخراج سعر الممتاز 91 من نص إعلان قنا، مع التأكد أن الإعلان
     * يخص الشهر والسنة المطلوبين فعلًا قبل قبول أي رقم.
     */
    fun parsePremium91(html: String, monthName: String, year: Int): Double? {
        val text = html
            .replace(Regex("(?is)<script.*?</script>"), " ")
            .replace(Regex("(?is)<style.*?</style>"), " ")
            .replace(Regex("(?s)<[^>]+>"), " ")
            .replace("&nbsp;", " ")
            .replace(Regex("\\s+"), " ")
        val lower = text.lowercase(Locale.US)
        if (!lower.contains("qatarenergy") && !lower.contains("qatar energy")) return null
        if (!lower.contains(monthName)) return null
        if (!lower.contains(year.toString())) return null

        val patterns = listOf(
            // "Premium Gasoline (91) at QAR 2.05" / "91-octane gasoline (premium) at QAR 2.00"
            Regex("""(?i)(?:premium gasoline\s*\(91\)|91[-\s]?octane gasoline\s*\(premium\)|gasoline\s*91\s*\(premium\)|premium gasoline\s*91)[^0-9]{0,40}?(?:qar|qr)?\s*([0-9]+(?:\.[0-9]+)?)"""),
            // "prices for Diesel, Super Gasoline (95), and Premium Gasoline (91) at QAR 2.05/liter, QAR 2.1/liter, and QAR 2/liter"
            Regex("""(?i)diesel,\s*super gasoline\s*\(95\),\s*and premium gasoline\s*\(91\)\s*at\s*(?:qar|qr)\s*[0-9.]+(?:/liter| per liter)?,\s*(?:qar|qr)\s*[0-9.]+(?:/liter| per liter)?,\s*and\s*(?:qar|qr)\s*([0-9]+(?:\.[0-9]+)?)(?:/liter| per liter)?"""),
            // عربي: "الجازولين 91 (ممتاز) بـ 2.05 ريال"
            Regex("""(?:الجازولين|البنزين)\s*91\s*\(ممتاز\)\s*(?:بـ|بسعر)?\s*([0-9]+(?:\.[0-9]+)?)""")
        )
        // النمط الثاني (قائمة الأسعار الثلاثة) يُفحص أولًا لأنه أدق في سياقه.
        // لو النص بصيغة القائمة الثلاثية ولم يطابقها النمط الدقيق، لا نخمّن برقم الديزل.
        val isListForm = lower.contains("diesel, super gasoline (95), and premium gasoline (91) at")
        val ordered = if (isListForm) listOf(patterns[1])
                      else listOf(patterns[1], patterns[0], patterns[2])
        for (re in ordered) {
            val m = re.find(text) ?: continue
            val price = m.groupValues[1].toDoubleOrNull() ?: continue
            if (price in 0.5..5.0) return price
        }
        return null
    }
}
