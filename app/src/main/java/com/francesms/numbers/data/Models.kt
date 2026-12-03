package com.francesms.numbers.data

import java.io.Serializable

data class FrenchNumber(
    val id: String,
    val provider: String,
    val e164: String,
    val dialCode: String = "+33",
    val nationalNumberStr: String = "",
    val countryIso: String = "FR",
    val flagEmoji: String = "🇫🇷",
    val formattedDisplay: String = e164,
    val inboxUrl: String,
    val statusHint: String,
    val ageMinutes: Int = 999999,
    val isPrivateOrder: Boolean = false
) : Serializable {

    val nationalWithoutCode: String
        get() {
            if (nationalNumberStr.isNotBlank()) return nationalNumberStr
            val digits = e164.filter { it.isDigit() }
            val dc = dialCode.filter { it.isDigit() }
            return if (dc.isNotEmpty() && digits.startsWith(dc)) digits.substring(dc.length) else digits
        }

    val frenchLocalZero: String
        get() = "0$nationalWithoutCode"

    val isRecentlyActive: Boolean
        get() = isPrivateOrder || ageMinutes <= 24 * 60
}

data class SmsMessageItem(
    val sender: String,
    val body: String,
    val relativeTime: String,
    val extractedCode: String?,
    val isNewArrival: Boolean = false
) {
    val fingerprint: String
        get() = "${sender.trim()}|${body.trim()}"
}
