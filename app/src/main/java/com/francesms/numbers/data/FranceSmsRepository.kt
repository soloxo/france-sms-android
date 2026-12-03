package com.francesms.numbers.data

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import org.jsoup.Jsoup
import java.net.HttpURLConnection
import java.net.URL

object FranceSmsRepository {

    private const val USER_AGENT =
        "Mozilla/5.0 (Linux; Android 14; Pixel 8) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0.0.0 Mobile Safari/537.36"

    private val OTP_KEYWORD_REGEX = Regex(
        """(?:code|otp|pin|passcode|vérification|verification|validation|confirmer|saisissez|رمز|كود)[^\d]{0,25}\b(\d{4,8})\b""",
        RegexOption.IGNORE_CASE
    )
    private val GOOGLE_STYLE_REGEX = Regex("""\b[A-Z]-(\d{5,6})\b""")
    private val STANDALONE_DIGITS_REGEX = Regex("""\b(\d{4,8})\b""")

    suspend fun fetchAllFreeFrenchNumbers(): Result<List<FrenchNumber>> = coroutineScope {
        val g1 = async(Dispatchers.IO) { runCatching { fetchReceiveSmsCoNumbers() }.getOrDefault(emptyList()) }
        val g2 = async(Dispatchers.IO) { runCatching { fetchMyTempSmsNumbers() }.getOrDefault(emptyList()) }
        val g3 = async(Dispatchers.IO) { runCatching { fetchReceiveSmssLiveNumbers() }.getOrDefault(emptyList()) }

        val combined = (g1.await() + g2.await() + g3.await())
            .distinctBy { it.digitsOnly }
            .sortedWith(
                compareByDescending<FrenchNumber> { it.isMobileRange }
                    .thenBy { it.provider }
            )

        if (combined.isNotEmpty()) {
            Result.success(combined)
        } else {
            Result.failure(IllegalStateException("تعذر الوصول لبوابات الأرقام الفرنسية حالياً — تحقق من الإنترنت وحاول التحديث"))
        }
    }

    suspend fun fetchInboxMessages(
        number: FrenchNumber,
        fiveSimApiKey: String = ""
    ): Result<List<SmsMessageItem>> = withContext(Dispatchers.IO) {
        runCatching {
            when {
                number.inboxUrl.startsWith("5sim:") -> {
                    val orderId = number.inboxUrl.removePrefix("5sim:")
                    fetchFiveSimOrderMessages(orderId, fiveSimApiKey)
                }
                number.inboxUrl.contains("receivesms.co") -> {
                    parseReceiveSmsCoInbox(number.inboxUrl)
                }
                number.inboxUrl.contains("receive-smss.live") -> {
                    parseReceiveSmssLiveInbox(number.inboxUrl)
                }
                number.inboxUrl.contains("mytempsms.com") -> {
                    parseMyTempSmsInbox(number.inboxUrl)
                }
                else -> emptyList()
            }
        }
    }

    // -------------------------------------------------------------------------
    // Gateway 1: receivesms.co (Live +33 6 / +33 7 French Mobile SIMs)
    // -------------------------------------------------------------------------
    private fun fetchReceiveSmsCoNumbers(): List<FrenchNumber> {
        val doc = Jsoup.connect("https://receivesms.co/french-phone-numbers/fr/")
            .userAgent(USER_AGENT)
            .timeout(10000)
            .get()

        val list = mutableListOf<FrenchNumber>()
        val cards = doc.select("a.card-link[href*=/fr-phone-number/], a[href*=/fr-phone-number/]")
        for (card in cards) {
            val href = card.attr("href").trim()
            if (href.isBlank()) continue
            val rawNum = card.selectFirst("strong")?.text()?.trim() ?: card.text()
            val digits = rawNum.filter { it.isDigit() }
            if (!digits.startsWith("33") || digits.length < 11) continue

            val fullUrl = if (href.startsWith("http")) href else "https://receivesms.co$href"
            val addedText = card.selectFirst(".added-at")?.text()?.trim().orEmpty()
            val mobileTag = if (digits.drop(2).let { it.startsWith("6") || it.startsWith("7") }) {
                "موبايل فرنسي (+33 ${digits[2]}) • نشط"
            } else {
                "رقم فرنسي (+33) • نشط"
            }

            list.add(
                FrenchNumber(
                    id = "co_$digits",
                    provider = "بوابة فرنسا السريعة #1",
                    e164 = "+$digits",
                    inboxUrl = fullUrl,
                    statusHint = if (addedText.isNotBlank()) "$mobileTag • $addedText" else mobileTag
                )
            )
        }
        return list
    }

    private fun parseReceiveSmsCoInbox(url: String): List<SmsMessageItem> {
        val doc = Jsoup.connect(url)
            .userAgent(USER_AGENT)
            .header("Cache-Control", "no-cache")
            .timeout(10000)
            .get()

        val results = mutableListOf<SmsMessageItem>()
        for (article in doc.select("article.entry-card")) {
            val sender = article.selectFirst(".from-link, .entry-left a, .entry-left")?.text()
                ?.replaceFirst(Regex("^From\\s*", RegexOption.IGNORE_CASE), "")
                ?.trim()
                ?.ifEmpty { "خدمة خارجية" } ?: "خدمة خارجية"

            val body = article.selectFirst(".entry-body .sms, .entry-body")?.text()?.trim().orEmpty()
            if (body.isBlank()) continue

            val explicitCode = article.selectFirst("[data-code]")?.attr("data-code")?.trim()
                ?.takeIf { it.isNotEmpty() }
            val timeStr = article.selectFirst(".entry-right .muted, .muted")?.text()?.trim()
                .orEmpty()

            results.add(
                SmsMessageItem(
                    sender = sender,
                    body = body,
                    relativeTime = localizeRelativeTime(timeStr),
                    extractedCode = extractOtpCode(body, explicitCode)
                )
            )
        }
        return results
    }

    // -------------------------------------------------------------------------
    // Gateway 2: mytempsms.com (Real +33 757 French Mobile SIMs)
    // -------------------------------------------------------------------------
    private fun fetchMyTempSmsNumbers(): List<FrenchNumber> {
        val html = fetchRawHtml("https://mytempsms.com/receive-sms-online/france-phone-number.html")
        val list = mutableListOf<FrenchNumber>()

        val jsonMatch = Regex("""\[\s*\{\s*"phone_num"\s*:\s*"\+33[^]]+\]""").find(html)
        if (jsonMatch != null) {
            val arr = JSONArray(jsonMatch.value)
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                val phone = o.optString("phone_num").trim()
                val uid = o.optString("uid").trim()
                if (phone.isBlank() || uid.isBlank()) continue
                val digits = phone.filter { it.isDigit() }
                list.add(
                    FrenchNumber(
                        id = "mt_$uid",
                        provider = "بوابة فرنسا موبايل #2",
                        e164 = "+$digits",
                        inboxUrl = "https://mytempsms.com/receive-sms-online/france-phone-number-$uid.html",
                        statusHint = "شريحة موبايل فرنسية (+33 7)"
                    )
                )
            }
        }
        return list
    }

    private fun parseMyTempSmsInbox(url: String): List<SmsMessageItem> {
        val doc = Jsoup.connect(url)
            .userAgent(USER_AGENT)
            .header("Cache-Control", "no-cache")
            .timeout(10000)
            .get()

        val results = mutableListOf<SmsMessageItem>()
        for (item in doc.select("article")) {
            val body = item.selectFirst(".sms-message")?.text()?.trim().orEmpty()
            if (body.isBlank()) continue
            val sender = item.selectFirst(".sms-sender-name")?.text()?.trim()
                ?.ifEmpty { "رسالة تفعيل" } ?: "رسالة تفعيل"
            val timeStr = item.selectFirst("time.sms-time, time")?.text()?.trim().orEmpty()

            results.add(
                SmsMessageItem(
                    sender = sender,
                    body = body,
                    relativeTime = localizeRelativeTime(timeStr),
                    extractedCode = extractOtpCode(body, null)
                )
            )
        }
        return results
    }

    // -------------------------------------------------------------------------
    // Gateway 3: receive-smss.live (Live +33 French Gateways)
    // -------------------------------------------------------------------------
    private fun fetchReceiveSmssLiveNumbers(): List<FrenchNumber> {
        val html = fetchRawHtml("https://receive-smss.live/sms/fr")
        val list = mutableListOf<FrenchNumber>()

        val matches = Regex("""/sms/fr/(33\d{8,10})""").findAll(html)
        val seen = HashSet<String>()
        for (m in matches) {
            val digits = m.groupValues[1]
            if (seen.add(digits)) {
                list.add(
                    FrenchNumber(
                        id = "rs_$digits",
                        provider = "بوابة فرنسا المباشرة #3",
                        e164 = "+$digits",
                        inboxUrl = "https://receive-smss.live/sms/fr/$digits",
                        statusHint = "تحديث فوري للرسائل (+33)"
                    )
                )
            }
        }
        return list
    }

    private fun parseReceiveSmssLiveInbox(url: String): List<SmsMessageItem> {
        val doc = Jsoup.connect(url)
            .userAgent(USER_AGENT)
            .header("Cache-Control", "no-cache")
            .timeout(10000)
            .get()

        val senders = doc.select("[data-inbox-sender=true]")
        val times = doc.select("[data-inbox-relative=true]")
        val copyBtns = doc.select("button[aria-label='Copy Message'][data-inbox-copy]")

        val count = minOf(senders.size, copyBtns.size)
        val list = mutableListOf<SmsMessageItem>()
        for (i in 0 until count) {
            val sender = senders[i].text().trim().ifEmpty { "مرسل" }
            val rawBody = copyBtns[i].attr("data-inbox-copy").trim()
                .removeSurrounding("\"")
            if (rawBody.isBlank()) continue
            val timeStr = if (i < times.size) times[i].text().trim() else ""

            list.add(
                SmsMessageItem(
                    sender = sender,
                    body = rawBody,
                    relativeTime = localizeRelativeTime(timeStr),
                    extractedCode = extractOtpCode(rawBody, null)
                )
            )
        }
        return list
    }

    // -------------------------------------------------------------------------
    // Optional Private Dedicated +33 Number (5SIM REST API)
    // -------------------------------------------------------------------------
    suspend fun rentPrivateFiveSimFrenchNumber(
        apiKey: String,
        serviceCode: String
    ): Result<FrenchNumber> = withContext(Dispatchers.IO) {
        runCatching {
            val cleanKey = apiKey.trim()
            require(cleanKey.isNotEmpty()) { "يرجى إدخال مفتاح API الخاص بحسابك في 5SIM أولاً" }
            val product = serviceCode.trim().lowercase().ifEmpty { "any" }
            val url = "https://5sim.net/v1/user/buy/activation/france/any/$product"
            val conn = (URL(url).openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = 10000
                readTimeout = 10000
                setRequestProperty("Authorization", "Bearer $cleanKey")
                setRequestProperty("Accept", "application/json")
            }
            val body = (if (conn.responseCode in 200..299) conn.inputStream else conn.errorStream)
                ?.bufferedReader()?.use { it.readText() }.orEmpty()
            if (conn.responseCode !in 200..299 || !body.trim().startsWith("{")) {
                error("رفض المصدر الطلب (${body.take(120).ifBlank { "تحقق من الرصيد أو مفتاح API" }})")
            }
            val json = JSONObject(body)
            val id = json.getLong("id").toString()
            val phone = json.getString("phone")
            FrenchNumber(
                id = "5sim_$id",
                provider = "رقم فرنسي خاص حصري (5SIM)",
                e164 = if (phone.startsWith("+")) phone else "+$phone",
                inboxUrl = "5sim:$id",
                statusHint = "رقم خاص غير مشترك • الخدمة: $product",
                isPrivateOrder = true
            )
        }
    }

    private fun fetchFiveSimOrderMessages(orderId: String, apiKey: String): List<SmsMessageItem> {
        if (apiKey.isBlank()) return emptyList()
        val url = "https://5sim.net/v1/user/check/$orderId"
        val conn = (URL(url).openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            connectTimeout = 8000
            readTimeout = 8000
            setRequestProperty("Authorization", "Bearer ${apiKey.trim()}")
            setRequestProperty("Accept", "application/json")
        }
        if (conn.responseCode !in 200..299) return emptyList()
        val json = JSONObject(conn.inputStream.bufferedReader().use { it.readText() })
        val smsArr = json.optJSONArray("sms") ?: JSONArray()
        val list = mutableListOf<SmsMessageItem>()
        for (i in 0 until smsArr.length()) {
            val s = smsArr.getJSONObject(i)
            val text = s.optString("text")
            val code = s.optString("code").takeIf { it.isNotBlank() }
            val sender = s.optString("sender", "SMS")
            val created = s.optString("created_at", "الآن")
            list.add(
                SmsMessageItem(
                    sender = sender,
                    body = text,
                    relativeTime = created.take(19).replace('T', ' '),
                    extractedCode = extractOtpCode(text, code)
                )
            )
        }
        return list.reversed()
    }

    // -------------------------------------------------------------------------
    // Helpers: HTTP, OTP Extraction & Arabic Relative Time
    // -------------------------------------------------------------------------
    private fun fetchRawHtml(urlStr: String): String {
        val conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
            connectTimeout = 10000
            readTimeout = 10000
            setRequestProperty("User-Agent", USER_AGENT)
            setRequestProperty("Cache-Control", "no-cache")
        }
        if (conn.responseCode !in 200..299) {
            error("HTTP ${conn.responseCode}")
        }
        return conn.inputStream.bufferedReader().use { it.readText() }
    }

    fun extractOtpCode(body: String, explicit: String?): String? {
        if (!explicit.isNullOrBlank() && explicit.all { it.isDigit() }) {
            return explicit
        }
        GOOGLE_STYLE_REGEX.find(body)?.groupValues?.get(1)?.let { return it }
        OTP_KEYWORD_REGEX.find(body)?.groupValues?.get(1)?.let { return it }

        for (m in STANDALONE_DIGITS_REGEX.findAll(body)) {
            val candidate = m.groupValues[1]
            val asInt = candidate.toIntOrNull()
            // Skip years like 2025/2026 and long phone numbers
            if (candidate.length in 4..7 && asInt !in 2020..2035) {
                return candidate
            }
        }
        return null
    }

    private fun localizeRelativeTime(raw: String): String {
        val s = raw.trim()
        if (s.isEmpty()) return "حديثاً"
        val lower = s.lowercase()
        val num = Regex("""\d+""").find(lower)?.value ?: ""
        return when {
            "just now" in lower || "sec" in lower -> if (num.isNotEmpty()) "منذ $num ثانية" else "الآن"
            "min" in lower -> if (num.isNotEmpty()) "منذ $num دقيقة" else "منذ دقائق"
            "hour" in lower || "hr" in lower -> if (num.isNotEmpty()) "منذ $num ساعة" else "منذ ساعات"
            "day" in lower -> if (num.isNotEmpty()) "منذ $num يوم" else "منذ أيام"
            "week" in lower -> if (num.isNotEmpty()) "منذ $num أسبوع" else "منذ أسابيع"
            "month" in lower -> if (num.isNotEmpty()) "منذ $num شهر" else "منذ شهر"
            else -> s
        }
    }
}
