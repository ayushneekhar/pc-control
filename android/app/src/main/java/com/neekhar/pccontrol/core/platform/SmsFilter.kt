package com.neekhar.pccontrol.core.platform

/**
 * Result of running [SmsFilter.evaluate] on a single SMS message on-device.
 */
data class SmsFilterDecision(
    val allowed: Boolean,
    val isOtp: Boolean,
    val reason: String,
)

/**
 * Pure on-device privacy filter for financial SMS sync & temporary live OTP forwarding.
 *
 * Rules:
 * 1. Only transactional / DLT / alphanumeric / short-code senders are allowed
 *    (e.g. `VM-PNBSMS`, `JD-ICICIB`, `AD-HDFCBK`, `AX-GROWW`, `SBIINB`, `567678`).
 *    Personal phone numbers (`+9198...`, `9876543210`, `09876543210`, etc.) are strictly excluded.
 * 2. By default, OTP / auth / secret messages are strictly dropped.
 * 3. When Temporary OTP Access is active (`nowMs < tempOtpUntilMs`), ONLY live incoming OTP
 *    messages (`isLiveIncoming == true`) from transactional senders are forwarded, tagged
 *    `isOtp = true`. Historical backfill (`isLiveIncoming == false`) NEVER includes OTPs.
 */
object SmsFilter {

    const val TEMP_OTP_DURATION_MS: Long = 10L * 60L * 1000L

    private val STRIP_PHONE_SEPARATORS = Regex("[\\s\\-().]+")
    private val DIGITS_ONLY = Regex("^\\d+$")
    private val DLT_SENDER_REGEX = Regex("^[A-Za-z]{2}-[A-Za-z0-9]{3,11}(?:-[A-Za-z])?$")
    private val ALPHANUMERIC_SENDER_REGEX = Regex("^[A-Za-z0-9_-]{3,15}$")
    private val CONTAINS_LETTER_REGEX = Regex("[A-Za-z]")

    private val OTP_KEYWORD_REGEXES: List<Regex> = listOf(
        Regex("\\botp\\b", RegexOption.IGNORE_CASE),
        Regex("one[\\s-]?time\\s+(?:password|passcode|pin|code)", RegexOption.IGNORE_CASE),
        Regex("verification\\s+code", RegexOption.IGNORE_CASE),
        Regex("security\\s+code", RegexOption.IGNORE_CASE),
        Regex("auth(?:entication)?\\s+code", RegexOption.IGNORE_CASE),
        Regex("login\\s+code", RegexOption.IGNORE_CASE),
        Regex("sign[\\s-]?in\\s+code", RegexOption.IGNORE_CASE),
        Regex("\\bpasscode\\b", RegexOption.IGNORE_CASE),
        Regex("\\bmpin\\b", RegexOption.IGNORE_CASE),
        Regex("\\btpin\\b", RegexOption.IGNORE_CASE),
        Regex("\\bcvv\\b", RegexOption.IGNORE_CASE),
        Regex("\\bcvc\\b", RegexOption.IGNORE_CASE),
        Regex("do\\s+not\\s+share", RegexOption.IGNORE_CASE),
        Regex("don'?t\\s+share", RegexOption.IGNORE_CASE),
        Regex("never\\s+share", RegexOption.IGNORE_CASE),
        Regex("confidential\\s+code", RegexOption.IGNORE_CASE),
        Regex("\\b2fa\\b", RegexOption.IGNORE_CASE),
        Regex("two[\\s-]?factor", RegexOption.IGNORE_CASE),
        Regex("\\b\\d{4,8}\\s+is\\s+your\\b", RegexOption.IGNORE_CASE),
        Regex("\\b(?:code|pin)\\s*(?:is|:|-)\\s*\\d{4,8}\\b", RegexOption.IGNORE_CASE),
        Regex(
            "use\\s+(?:code\\s+)?\\d{4,8}\\s+(?:to|for)\\s+(?:verify|login|log\\s+in|sign\\s+in|authenticate|confirm|complete|reset|approve)",
            RegexOption.IGNORE_CASE,
        ),
    )

    private val SHORT_VALIDITY_REGEX = Regex(
        "valid\\s+for\\s+\\d+\\s*(?:min|mins|minute|minutes|sec|secs|second|seconds)\\b",
        RegexOption.IGNORE_CASE,
    )
    private val NUMERIC_CODE_REGEX = Regex("\\b\\d{4,8}\\b")

    /**
     * Returns true iff [rawSender] looks like a transactional DLT / alphanumeric / short-code
     * sender and NOT a personal phone number.
     */
    fun isTransactionalSender(rawSender: String): Boolean {
        val sender = rawSender.trim()
        if (sender.isEmpty()) return false

        // Strictly reject international phone numbers (anything starting with '+')
        if (sender.startsWith("+")) return false

        // Reject any sender containing whitespace (e.g. formatted phone numbers or contact names)
        if (sender.any { it.isWhitespace() }) return false

        // Check numeric-only senders (after stripping common phone formatting)
        val stripped = STRIP_PHONE_SEPARATORS.replace(sender, "")
        if (stripped.startsWith("+")) return false
        if (DIGITS_ONLY.matches(stripped)) {
            // Strictly exclude personal 10/11/12-digit numbers (and 9+ digits generally).
            // Allow only 4..8 digit short codes (e.g. 56767, 56161, 611111).
            return stripped.length in 4..8 && sender == stripped
        }

        // Standard Indian TRAI DLT header (e.g. VM-PNBSMS, JD-ICICIB, AD-HDFCBK, BP-SBIINB-S)
        if (DLT_SENDER_REGEX.matches(sender)) return true

        // Alphanumeric sender ID containing at least one letter (e.g. SBIINB, HDFCBK, GROWW)
        if (ALPHANUMERIC_SENDER_REGEX.matches(sender) && CONTAINS_LETTER_REGEX.containsMatchIn(sender)) {
            return true
        }

        return false
    }

    /**
     * Returns true if [rawBody] matches any OTP, authentication, or secret code pattern.
     */
    fun isOtpMessage(rawBody: String): Boolean {
        val body = rawBody.trim()
        if (body.isEmpty()) return false
        if (OTP_KEYWORD_REGEXES.any { it.containsMatchIn(body) }) return true
        if (SHORT_VALIDITY_REGEX.containsMatchIn(body) && NUMERIC_CODE_REGEX.containsMatchIn(body)) {
            return true
        }
        return false
    }

    /**
     * Evaluates whether an SMS from [sender] with [body] may leave the phone.
     *
     * @param isLiveIncoming true only for real-time incoming broadcasts in [SmsReceiver];
     *   must be false during historical inbox backfill.
     * @param tempOtpUntilMs epoch ms until which temporary live OTP forwarding is armed.
     * @param nowMs current epoch ms.
     */
    fun evaluate(
        sender: String,
        body: String,
        isLiveIncoming: Boolean,
        tempOtpUntilMs: Long,
        nowMs: Long = System.currentTimeMillis(),
    ): SmsFilterDecision {
        if (!isTransactionalSender(sender)) {
            return SmsFilterDecision(allowed = false, isOtp = false, reason = "non_transactional_sender")
        }
        if (body.isBlank()) {
            return SmsFilterDecision(allowed = false, isOtp = false, reason = "empty_body")
        }
        val otp = isOtpMessage(body)
        if (otp) {
            return if (isLiveIncoming && tempOtpUntilMs > 0L && nowMs < tempOtpUntilMs) {
                SmsFilterDecision(allowed = true, isOtp = true, reason = "temp_otp_live")
            } else {
                SmsFilterDecision(
                    allowed = false,
                    isOtp = true,
                    reason = if (isLiveIncoming) "otp_dropped" else "otp_backfill_blocked",
                )
            }
        }
        return SmsFilterDecision(allowed = true, isOtp = false, reason = "transactional")
    }
}
