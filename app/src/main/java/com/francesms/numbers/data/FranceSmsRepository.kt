package com.francesms.numbers.data

import com.google.i18n.phonenumbers.PhoneNumberUtil
import com.google.i18n.phonenumbers.PhoneNumberUtil.PhoneNumberType
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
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

    private val phoneUtil: PhoneNumberUtil by lazy { PhoneNumberUtil.getInstance() }

    private val OTP_KEYWORD_REGEX = Regex(
        """(?:code|otp|pin|passcode|vérification|verification|validation|confirmer|saisissez|رمز|كود)[^\d]{0,25}\b(\d{4,8})\b""",
        RegexOption.IGNORE_CASE
    )
    private val GOOGLE_STYLE_REGEX = Regex("""\b[A-Z]-(\d{5,6})\b""")
    private val STANDALONE_DIGITS_REGEX = Regex("""\b(\d{4,8})\b""")

    /**
     * Validates that the number is a genuine, carrier-allocated MOBILE number
     * in the given ISO region using Google's official libphonenumber — the exact
     * same library websites like Freebuff, Google, Clerk, and Twilio use.
     */
    private fun validateMobileNumber(rawE164: String, regionIso: String): Triple<String, String, String>? {
        return runCatching {
            val normalized = if (rawE164.startsWith("+")) rawE164 else "+${rawE164.filter { it.isDigit() }}"
            val parsed = phoneUtil.parse(normalized, regionIso)
            if (!phoneUtil.isValidNumberForRegion(parsed, regionIso)) return null
            val nType = phoneUtil.getNumberType(parsed)
            if (nType != PhoneNumberType.MOBILE && nType != PhoneNumberType.FIXED_LINE_OR_MOBILE) {
                return null
            }
            val e164 = phoneUtil.format(parsed, PhoneNumberUtil.PhoneNumberFormat.E164)
            val intl = phoneUtil.format(parsed, PhoneNumberUtil.PhoneNumberFormat.INTERNATIONAL)
            val nat = parsed.nationalNumber.toString()
            Triple(e164, intl, nat)
        }.getOrNull()
    }

    suspend fun fetchVerifiedFrenchNumbers(includeBonusEu: Boolean = false): Result<List<FrenchNumber>> =
        coroutineScope {
            val gOnlineSimFr = async(Dispatchers.IO) {
                runCatching { fetchOnlineSimCountryNumbers("france", "FR", "🇫🇷", "+33") }
                    .getOrDefault(emptyList())
            }
            val gReceiveSmsCo = async(Dispatchers.IO) {
                runCatching { fetchReceiveSmsCoVerifiedNumbers() }.getOrDefault(emptyList())
            }
            val gMyTempSms = async(Dispatchers.IO) {
                runCatching { fetchMyTempSmsVerifiedNumbers() }.getOrDefault(emptyList())
            }
            val gBonusEu = async(Dispatchers.IO) {
                if (!includeBonusEu) emptyList() else fetchBonusEuActiveNumbers()
            }

            val merged = (gOnlineSimFr.await() + gReceiveSmsCo.await() + gMyTempSms.await() + gBonusEu.await())
                .distinctBy { it.e164 }
                .sortedBy { it.ageMinutes }

            if (merged.isNotEmpty()) {
                Result.success(merged)
            } else {
                Result.failure(IllegalStateException("تعذر جلب الأرقام حالياً — تحقق من اتصال الإنترنت وحاول مجدداً"))
            }
        }

    private suspend fun fetchBonusEuActiveNumbers(): List<FrenchNumber> = coroutineScope {
        val targets = listOf(
            Quad("united-kingdom", "GB", "🇬🇧", "+44"),
            Quad("netherlands", "NL", "🇳🇱", "+31"),
            Quad("spain", "ES", "🇪🇸", "+34"),
            Quad("germany", "DE", "🇩🇪", "+49")
        )
        targets.map { (slug, iso, flag, dial) ->
            async(Dispatchers.IO) {
                runCatching {
                    fetchOnlineSimCountryNumbers(slug, iso, flag, dial, maxCount = 3)
                        .filter { it.ageMinutes <= 180 }
                }.getOrDefault(emptyList())
            }
        }.awaitAll().flatten()
    }

    private data class Quad(val a: String, val b: String, val c: String, val d: String)

    // -------------------------------------------------------------------------
    // Gateway 1: OnlineSim Official JSON API (Real Lycamobile/Lebara/Orange SIMs)
    // -------------------------------------------------------------------------
    private suspend fun fetchOnlineSimCountryNumbers(
        slug: String,
        regionIso: String,
        flag: String,
        dialCode: String,
        maxCount: Int = 8
    ): List<FrenchNumber> = coroutineScope {
        val raw = fetchRawText("https://onlinesim.io/api/v1/free_numbers_content/countries/$slug")
        val json = JSONObject(raw)
        val arr = json.optJSONArray("numbers") ?: JSONArray()

        val candidates = mutableListOf<Pair<String, String>>()
        for (i in 0 until minOf(arr.length(), maxCount)) {
            val o = arr.optJSONObject(i) ?: continue
            val fullNum = o.optString("full_number").trim()
            val fallbackHuman = o.optString("data_humans").trim()
            if (fullNum.length >= 9) {
                candidates.add(fullNum to fallbackHuman)
            }
        }

        candidates.map { (fullNum, fallbackHuman) ->
            async(Dispatchers.IO) {
                val validated = validateMobileNumber("+$fullNum", regionIso) ?: return@async null
                val (e164, intlFormatted, nat) = validated
                val inboxApiUrl = "https://onlinesim.io/api/v1/free_numbers_content/countries/$slug/$fullNum"

                // Probe live inbox JSON to get exact real latest SMS timestamp
                val realLatestHuman = runCatching {
                    val inbJson = JSONObject(fetchRawText(inboxApiUrl))
                    val dataArr = inbJson.optJSONObject("messages")?.optJSONArray("data")
                    if (dataArr != null && dataArr.length() > 0) {
                        dataArr.getJSONObject(0).optString("data_humans", fallbackHuman)
                    } else fallbackHuman
                }.getOrDefault(fallbackHuman)

                val mins = estimateMinutesAgo(realLatestHuman)
                val arTime = localizeRelativeTime(realLatestHuman)
                val status = when {
                    mins <= 60 -> "🟢 شغال ومفحوص الآن • آخر رسالة: $arTime"
                    mins <= 24 * 60 -> "🟢 شغال • آخر رسالة: $arTime"
                    else -> "⚪ رقم معتمد • آخر رسالة: $arTime"
                }

                FrenchNumber(
                    id = "os_$fullNum",
                    provider = if (regionIso == "FR") "شريحة فرنسا الرسمية (OnlineSim)" else "شريحة أوروبا المعتمدة ($regionIso)",
                    e164 = e164,
                    dialCode = dialCode,
                    nationalNumberStr = nat,
                    countryIso = regionIso,
                    flagEmoji = flag,
                    formattedDisplay = intlFormatted,
                    inboxUrl = inboxApiUrl,
                    statusHint = status,
                    ageMinutes = mins
                )
            }
        }.awaitAll().filterNotNull()
    }

    private fun parseOnlineSimInboxJson(url: String): List<SmsMessageItem> {
        val raw = fetchRawText(url)
        val root = JSONObject(raw)
        val data = root.optJSONObject("messages")?.optJSONArray("data") ?: JSONArray()
        val list = mutableListOf<SmsMessageItem>()

        for (i in 0 until data.length()) {
            val m = data.optJSONObject(i) ?: continue
            val text = m.optString("text").trim()
            if (text.isBlank()) continue
            val sender = m.optString("in_number", "SMS").trim().ifEmpty { "SMS" }
            val human = m.optString("data_humans", "")
            val codeField = m.optString("code").takeIf { it.isNotBlank() && it != "-" }

            list.add(
                SmsMessageItem(
                    sender = sender,
                    body = text,
                    relativeTime = localizeRelativeTime(human),
                    extractedCode = extractOtpCode(text, codeField)
                )
            )
        }
        return list
    }

    // -------------------------------------------------------------------------
    // Gateway 2: receivesms.co (Strictly libphonenumber-validated FR Mobile only!)
    // -------------------------------------------------------------------------
    private suspend fun fetchReceiveSmsCoVerifiedNumbers(): List<FrenchNumber> = coroutineScope {
        val doc = Jsoup.connect("https://receivesms.co/french-phone-numbers/fr/")
            .userAgent(USER_AGENT)
            .timeout(10000)
            .get()

        val cards = doc.select("a.card-link[href*=/fr-phone-number/], a[href*=/fr-phone-number/]")
        val validEntries = mutableListOf<Triple<String, Triple<String, String, String>, String>>()

        for (card in cards) {
            val href = card.attr("href").trim()
            if (href.isBlank()) continue
            val rawNum = card.selectFirst("strong")?.text()?.trim() ?: card.text()
            val digits = rawNum.filter { it.isDigit() }
            val validated = validateMobileNumber("+$digits", "FR") ?: continue
            val fullUrl = if (href.startsWith("http")) href else "https://receivesms.co$href"
            validEntries.add(Triple(fullUrl, validated, digits))
        }

        validEntries.map { (fullUrl, validated, digits) ->
            async(Dispatchers.IO) {
                val (e164, intlFormatted, nat) = validated
                val latestTimeRaw = runCatching {
                    val inbDoc = Jsoup.connect(fullUrl).userAgent(USER_AGENT).timeout(8000).get()
                    inbDoc.selectFirst("article.entry-card .muted")?.text()?.trim().orEmpty()
                }.getOrDefault("")

                val mins = estimateMinutesAgo(latestTimeRaw)
                val arTime = localizeRelativeTime(latestTimeRaw)
                val status = if (mins <= 180) {
                    "🟢 شغال ومفحوص الآن • آخر رسالة: $arTime"
                } else {
                    "🟢 موبايل فرنسي معتمد • آخر رسالة: $arTime"
                }

                FrenchNumber(
                    id = "co_$digits",
                    provider = "بوابة فرنسا السريعة (ReceiveSMS)",
                    e164 = e164,
                    dialCode = "+33",
                    nationalNumberStr = nat,
                    countryIso = "FR",
                    flagEmoji = "🇫🇷",
                    formattedDisplay = intlFormatted,
                    inboxUrl = fullUrl,
                    statusHint = status,
                    ageMinutes = mins
                )
            }
        }.awaitAll()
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
            val timeStr = article.selectFirst(".entry-right .muted, .muted")?.text()?.trim().orEmpty()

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
    // Gateway 3: mytempsms.com (Validated +33 757 Mobiweb France SIMs)
    // -------------------------------------------------------------------------
    private fun fetchMyTempSmsVerifiedNumbers(): List<FrenchNumber> {
        val html = fetchRawText("https://mytempsms.com/receive-sms-online/france-phone-number.html")
        val list = mutableListOf<FrenchNumber>()

        val jsonMatch = Regex("""\[\s*\{\s*"phone_num"\s*:\s*"\+33[^]]+\]""").find(html)
        if (jsonMatch != null) {
            val arr = JSONArray(jsonMatch.value)
            for (i in 0 until minOf(arr.length(), 4)) {
                val o = arr.optJSONObject(i) ?: continue
                val phone = o.optString("phone_num").trim()
                val uid = o.optString("uid").trim()
                val validated = validateMobileNumber(phone, "FR") ?: continue
                val (e164, intlFormatted, nat) = validated

                list.add(
                    FrenchNumber(
                        id = "mt_$uid",
                        provider = "شريحة فرنسا احتياطية (MyTempSMS)",
                        e164 = e164,
                        dialCode = "+33",
                        nationalNumberStr = nat,
                        countryIso = "FR",
                        flagEmoji = "🇫🇷",
                        formattedDisplay = intlFormatted,
                        inboxUrl = "https://mytempsms.com/receive-sms-online/france-phone-number-$uid.html",
                        statusHint = "⚪ رقم موبايل فرنسي معتمد (احتياطي)",
                        ageMinutes = 40000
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
                number.inboxUrl.contains("onlinesim.io/api/") -> {
                    parseOnlineSimInboxJson(number.inboxUrl)
                }
                number.inboxUrl.contains("receivesms.co") -> {
                    parseReceiveSmsCoInbox(number.inboxUrl)
                }
                number.inboxUrl.contains("mytempsms.com") -> {
                    parseMyTempSmsInbox(number.inboxUrl)
                }
                else -> emptyList()
            }
        }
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
            val validated = validateMobileNumber(phone, "FR")
            FrenchNumber(
                id = "5sim_$id",
                provider = "رقم فرنسي خاص حصري (5SIM)",
                e164 = validated?.first ?: if (phone.startsWith("+")) phone else "+$phone",
                dialCode = "+33",
                nationalNumberStr = validated?.third ?: "",
                countryIso = "FR",
                flagEmoji = "🇫🇷",
                formattedDisplay = validated?.second ?: phone,
                inboxUrl = "5sim:$id",
                statusHint = "🟢 رقم خاص حصري لك • الخدمة: $product",
                ageMinutes = 0,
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
    // Helpers
    // -------------------------------------------------------------------------
    private fun fetchRawText(urlStr: String): String {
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

    private fun estimateMinutesAgo(raw: String): Int {
        val s = raw.trim().lowercase()
        if (s.isEmpty()) return 99999
        val n = Regex("""\d+""").find(s)?.value?.toIntOrNull() ?: 1
        return when {
            "just now" in s || "sec" in s -> 0
            "min" in s -> n
            "hour" in s || "hr" in s -> n * 60
            "day" in s -> n * 1440
            "week" in s -> n * 10080
            "month" in s -> n * 43200
            else -> 50000
        }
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
