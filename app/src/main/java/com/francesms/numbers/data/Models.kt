package com.francesms.numbers.data

import java.io.Serializable

data class FrenchNumber(
    val id: String,
    val provider: String,
    val e164: String,
    val inboxUrl: String,
    val statusHint: String,
    val isPrivateOrder: Boolean = false
) : Serializable {

    val digitsOnly: String
        get() = e164.filter { it.isDigit() }

    val nationalWithoutCode: String
        get() {
            val d = digitsOnly
            return if (d.startsWith("33") && d.length > 2) d.substring(2) else d
        }

    val frenchLocalZero: String
        get() = "0$nationalWithoutCode"

    val isMobileRange: Boolean
        get() = nationalWithoutCode.startsWith("6") || nationalWithoutCode.startsWith("7")

    val formattedDisplay: String
        get() {
            val nat = nationalWithoutCode
            if (nat.length == 9) {
                return "+33 ${nat[0]} ${nat.substring(1, 3)} ${nat.substring(3, 5)} ${nat.substring(5, 7)} ${nat.substring(7, 9)}"
            }
            return if (e164.startsWith("+")) e164 else "+$digitsOnly"
        }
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
