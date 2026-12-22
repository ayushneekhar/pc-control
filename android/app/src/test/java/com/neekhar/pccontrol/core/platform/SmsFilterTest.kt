package com.neekhar.pccontrol.core.platform

import com.neekhar.pccontrol.feature.settings.formatOtpCountdown
import com.neekhar.pccontrol.feature.settings.formatSmsLastSyncFooter
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SmsFilterTest {

    @Test
    fun transactionalSendersAllowedAndPersonalNumbersExcluded() {
        val allowed = listOf(
            "VM-PNBSMS",
            "JD-ICICIB",
            "AD-HDFCBK",
            "AX-GROWW",
            "BP-SBIINB-S",
            "TM-AXISBK",
            "SBIINB",
            "HDFCBK",
            "567678",
            "56161",
        )
        for (sender in allowed) {
            assertTrue("Expected transactional sender allowed: $sender", SmsFilter.isTransactionalSender(sender))
        }

        val blocked = listOf(
            "",
            "   ",
            "+919876543210",
            "9876543210",
            "09876543210",
            "919876543210",
            "+14155550199",
            "98765 43210",
            "(415) 555-0199",
            "John Doe",
        )
        for (sender in blocked) {
            assertFalse("Expected personal/invalid sender blocked: $sender", SmsFilter.isTransactionalSender(sender))
        }
    }

    @Test
    fun otpDetectionDropsAuthAndSecretMessages() {
        val otpBodies = listOf(
            "482910 is your OTP to login to Groww. Do not share with anyone.",
            "Your one-time password for HDFC NetBanking is 739104.",
            "Your one time password is 123456.",
            "Use verification code 884211 to sign in.",
            "Your security code is 552100.",
            "Auth code: 918273 for login.",
            "Login code 445566 valid for 5 minutes.",
            "Never share your MPIN with anyone.",
            "Do not share your CVV or card details.",
            "123456 is your Amazon sign-in code.",
        )
        for (body in otpBodies) {
            assertTrue("Expected OTP detected: $body", SmsFilter.isOtpMessage(body))
        }

        val financialBodies = listOf(
            "Rs. 450.00 debited from A/c XX1234 via UPI to ZOMATO on 22-Dec-26. Ref 635612345678.",
            "Your HDFC Bank Credit Card XX4321 has been used for Rs. 1,299.00 at SWIGGY. Avl limit Rs. 85,000.",
            "Dear Customer, Your A/c XX5678 is credited with INR 50,000.00 via NEFT.",
            "INR 5000.00 debited for Mutual Fund SIP on Groww. Folio 12345678.",
        )
        for (body in financialBodies) {
            assertFalse("Expected normal financial SMS allowed: $body", SmsFilter.isOtpMessage(body))
        }
    }

    @Test
    fun evaluateEnforcesTempOtpLiveOnlyAndBlocksBackfillOtps() {
        val now = 1_760_000_000_000L
        val activeUntil = now + SmsFilter.TEMP_OTP_DURATION_MS
        val expiredUntil = now - 1_000L
        val otpBody = "482910 is your OTP to login to Groww. Do not share."
        val txnBody = "Rs. 450.00 debited from A/c XX1234 via UPI to ZOMATO."

        // Normal financial SMS allowed for both live and backfill
        val txnLive = SmsFilter.evaluate("AD-HDFCBK", txnBody, isLiveIncoming = true, tempOtpUntilMs = 0L, nowMs = now)
        assertTrue(txnLive.allowed)
        assertFalse(txnLive.isOtp)

        val txnBackfill = SmsFilter.evaluate("AD-HDFCBK", txnBody, isLiveIncoming = false, tempOtpUntilMs = 0L, nowMs = now)
        assertTrue(txnBackfill.allowed)
        assertFalse(txnBackfill.isOtp)

        // Live OTP dropped when Temp OTP Access is off or expired
        val otpOff = SmsFilter.evaluate("AX-GROWW", otpBody, isLiveIncoming = true, tempOtpUntilMs = 0L, nowMs = now)
        assertFalse(otpOff.allowed)
        assertTrue(otpOff.isOtp)

        val otpExpired = SmsFilter.evaluate("AX-GROWW", otpBody, isLiveIncoming = true, tempOtpUntilMs = expiredUntil, nowMs = now)
        assertFalse(otpExpired.allowed)

        // Live OTP allowed when Temp OTP Access is active, tagged isOtp = true
        val otpActive = SmsFilter.evaluate("AX-GROWW", otpBody, isLiveIncoming = true, tempOtpUntilMs = activeUntil, nowMs = now)
        assertTrue(otpActive.allowed)
        assertTrue(otpActive.isOtp)

        // Historical backfill NEVER allows OTPs even when Temp OTP Access is active
        val otpBackfill = SmsFilter.evaluate("AX-GROWW", otpBody, isLiveIncoming = false, tempOtpUntilMs = activeUntil, nowMs = now)
        assertFalse(otpBackfill.allowed)
        assertTrue(otpBackfill.isOtp)

        // Personal phone number NEVER allowed even during Temp OTP Access
        val personalOtp = SmsFilter.evaluate("+919876543210", otpBody, isLiveIncoming = true, tempOtpUntilMs = activeUntil, nowMs = now)
        assertFalse(personalOtp.allowed)
    }

    @Test
    fun formattersRenderTabularCountdownAndSyncFooter() {
        assertEquals("10:00", formatOtpCountdown(600_000L))
        assertEquals("09:42", formatOtpCountdown(582_000L))
        assertEquals("00:01", formatOtpCountdown(250L))
        assertEquals("00:00", formatOtpCountdown(0L))

        val now = 1_760_000_000_000L
        assertEquals(
            "Not synced yet · Last 30 days",
            formatSmsLastSyncFooter(lastSyncMs = 0L, lastSyncedCount = 0, serverTotalCount = null, nowMs = now),
        )
        assertEquals(
            "Last sync just now · 12 messages",
            formatSmsLastSyncFooter(lastSyncMs = now - 10_000L, lastSyncedCount = 12, serverTotalCount = null, nowMs = now),
        )
        assertEquals(
            "Last sync 5m ago · 48 messages",
            formatSmsLastSyncFooter(lastSyncMs = now - 300_000L, lastSyncedCount = 12, serverTotalCount = 48, nowMs = now),
        )
    }
}
