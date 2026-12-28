package com.shomer.messages.util

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class VerificationCodesTest {
    @Test fun realCodeTextsAreRecognised() {
        for (text in listOf(
            "Your verification code is 482913",
            "G-482913 is your Google verification code.",
            "<#> 482913 is your Uber code. qlRnn4A1sbt",
            "Your Amazon OTP is 4829. Do not share it with anyone.",
            "482913 is your Facebook confirmation code",
            "Use 482913 to verify your Instagram account.",
            "WhatsApp code: 482-913",
            "Your WhatsApp code: 482-913 You can also tap on this link to verify your phone: v.whatsapp.com/482913",
            "Your Chase one-time code is 48291304. We will never call you for this code. Call us at 800-935-9935.",
            "Bank of America: DO NOT share this code. We will NEVER call you or text you for it. Code 482913. Reply HELP if you didn't request it.",
            "Your security code is: 2024",
            "Telegram code 48291",
            "Your Apple ID Code is: 482913. Don't share it with anyone.",
            "Your login code is AB12CD",
            "Microsoft access code: 4829",
            "PayPal: 482913 is your security code. It expires in 10 minutes. Don't share this code with anyone.",
            "קוד האימות שלך הוא 482913",
            "הקוד שלך: 4829",
            "סיסמה חד פעמית: 482913",
            "482913 הוא קוד האימות שלך",
            "קוד הכניסה לבנק הוא 123456 בתוקף ל-5 דקות",
            "דיין קאד איז 482913",
            "Tu código de verificación es 482913",
            "482913 es tu código de Facebook",
            "Votre code de vérification est 482913",
            "Your verification code expires in 10 minutes.\n\n482913",
            "Enter 482913 to log in to your account",
            "@example.com #482913",
            "[TikTok] 482913 is your verification code, valid for 5 minutes. To keep your account safe, never forward this code.",
            "Citi ID Code: 482913. We'll NEVER call or text for this code.",
            "Your one-time passcode is 482 913.",
            "Venmo here! NEVER share this code via call/text. ONLY YOU should enter the code. BEWARE: If someone asks for the code, it's a scam. Code: 482913",
            "Your PIN is 4829",
            "Verizon: Your one-time PIN is 482913"
        )) assertTrue(text, VerificationCodes.isCode(text))
    }

    @Test fun everythingElseStaysOut() {
        for (text in listOf(
            "Hey are you coming at 8?",
            "Use code WELCOME10 to save on dinner",
            "Sale! 50% off, text STOP to 48291",
            "Your order will arrive at 1430. Confirmation number 482913",
            "Building code is 4829, come up",
            "Use code SAVE20 at checkout for 20% off",
            "Use promo code 48291 for \$10 off your next order",
            "Your coupon code is 482913. Shop now!",
            "The zip code is 11211",
            "My area code is 7182",
            "Dress code: black tie, 2026 gala",
            "Your order #482913 has shipped. Track it at ups.com/482913",
            "Your balance is \$4829.13 on card ending in 4829",
            "Call me at 718-555-1234",
            "Call me at 7185551234",
            "Meeting moved to 1430, bring 2500 flyers",
            "Your package 482913 was delivered",
            "Never share your OTP or PIN with anyone. Your balance is 48291.",
            "We will never ask for your security code. Call 800-555-1234.",
            "Mincha today 1345",
            "Happy new year 2027!",
            "The door code is 4829",
            "Gate code 4829#",
            "קוד קופון 482913 להנחה 20%",
            "המיקוד שלי 9134501",
            "Your verification code was changed on 12/23/2026",
            "One-time code SAVE2026 at checkout, 30% off",
            "I have the code review meeting in room 4829",
            "482913",
            "Appointment confirmation: 12/24 at 3:30PM, 1234 Main St",
            "Your account ending 4829 was charged \$120.00",
            "Your flight AA1234 departs at 0930",
            "Payment of \$5000 received. Thank you",
            "Tracking code 1Z482913",
            "Bus code",
            "Your password was changed. If this wasn't you call 1-800-555-1234",
            "Can you send me the pin code for 1234 Main street"
        )) assertFalse(text, VerificationCodes.isCode(text))
    }

    @Test fun onlyTheTokenIsReturned() {
        val cases = listOf(
            "[otp-handle:EXAMPLE_abc123] whats up bro" to "[otp-handle:EXAMPLE_abc123]",
            "Some unrelated prose [otp-handle:AbCdEfghijkl_MN] more text" to "[otp-handle:AbCdEfghijkl_MN]",
            "Your verification code is 000042. Do not share it. Call us at 800-555-1234." to "000042",
            "G-000042 is your Google verification code." to "G-000042",
            "Google: G-000042" to "G-000042",
            "G-000042" to "G-000042",
            "Your login code is ab12Cd. Meeting later." to "ab12Cd",
            "WhatsApp code: 001-234, unrelated information" to "001-234",
            "Your one-time passcode is 012 345." to "012 345",
            "Verification code: 0012 3456" to "0012 3456",
            "Your login code is 0 0 1 2 3 4." to "0 0 1 2 3 4",
            "Your login code is １２３４５６. Other text." to "１２３４５６",
            "رمز التحقق هو ٠١٢٣٤٥" to "٠١٢٣٤٥",
            "קוד האימות שלך הוא \u200f001234\u200e. תודה" to "001234",
            "Your verification code expires in ten minutes.\n\n001234" to "001234",
            "<#> 001234 is your Uber code. AbCdEfgh2JK" to "001234",
            "Unrelated prose\n@example.test #001234" to "001234",
            "Unrelated prose\n@example.test #12aB34 @iframe.example.test" to "12aB34",
            "Your login code is 001234. Your login code is 001234." to "001234",
            "Your login code is 001234. Order code 345678." to "001234",
            "Your login code is 001234. Visit https://example.test/654321." to "001234"
        )
        for ((body, expected) in cases) {
            assertEquals(body, expected, VerificationCodes.extract(body)?.token)
            assertTrue(body, VerificationCodes.isCode(body))
        }
        assertEquals(VerificationCodes.Reason.OTP_HANDLE,
            VerificationCodes.extract(cases.first().first)?.reason)
        assertEquals(VerificationCodes.Confidence.STRUCTURED,
            VerificationCodes.extract(cases.first().first)?.confidence)
    }

    @Test fun rejectAmbiguityAndUnrelatedContent() {
        val ordinary = listOf(
            "[otp-handle:EXAMPLE_abc123] then [otp-handle:DIFFERENT_456]",
            "Your login code is 001234. Your OTP is 765432.",
            "Verification code expires at 1234. Amount 567890.",
            "We will never ask for your security code. Order number 001234.",
            "The code was changed. Call me at 1234567890.",
            "Use 123456 to pay and then log in.",
            "Your code is 1234 Main Street",
            "Your password is unchanged. Reference number 12345",
            "Your activation code is \$123456",
            "Your OTP is 000123456789",
            "Your code is 2027-12-31",
            "Verification code: 1234 minutes",
            "One-time code SAVE2026 at checkout, 30% off",
            "Google tracking ticket G-123456",
            "https://example.test/[otp-handle:EXAMPLE_abc123]",
            "https://example.test/G-123456",
            "Your verification code is 123456@example.test",
            "Your verification code is 123456.example",
            "Google verification code G-123456@example.test",
            "[otp-handle:EXAMPLE_abc123]@example.test",
            "[otp-handle:abc def123456]",
            "[otp-handle:x]",
            "[otp-handle:" + "a".repeat(65) + "]",
            "@example.test #123456 trailing words",
            "@example.test #123456\nThis is a regular message.",
            "@example.test #ONLYLETTERS",
            "Your verification code is 123456. " + "x".repeat(4100)
        )
        for (body in ordinary) {
            assertNull(body.take(100), VerificationCodes.extract(body))
            assertFalse(body.take(100), VerificationCodes.isCode(body))
        }
    }


    @Test fun ambiguityNeverAuthorizesAnAutoReply() {
        val withheld = listOf(
            "Your verification codes are 001234 and 654321",
            "Your OTP is 001234 or 654321",
            "001234 or 654321 is your login code",
            "Your OTP is 001234. Your OTP is 765432.",
            "Your verification code status changed from 001234 to 765432.",
            "[otp-handle:EXAMPLE_abc123] then [otp-handle:DIFFERENT_456]",
            "[otp-handle:abc def123456]",
            "Unrelated prose\n@example.test #ONLYLETTERS",
            "x".repeat(4100)
        )
        for (body in withheld) {
            assertNull(body.take(100), VerificationCodes.extract(body))
            assertTrue(body.take(100), VerificationCodes.shouldSuppressAutoReply(body))
        }
        // Do not auto-answer a recognizable but malformed/case-varied OTP marker.
        assertTrue(VerificationCodes.shouldSuppressAutoReply("[OTP-HANDLE:bad]"))
        assertTrue(VerificationCodes.shouldSuppressAutoReply("Your login code is 001234. Other text."))
        assertFalse(VerificationCodes.shouldSuppressAutoReply("Hey, are you coming at 8?"))
        assertFalse(VerificationCodes.shouldSuppressAutoReply("Coupon code 482913 for 20% off."))
        assertFalse(VerificationCodes.shouldSuppressAutoReply("Order 482913 shipped; ref 765432."))
    }


    @Test fun extendedVerificationMessageFormats() {
        val cases = listOf(
            "Your verification code for Example is 012345" to "012345",
            "Your verification code is (012345). Private text" to "012345",
            "Your verification code: [012345]. Private text" to "012345",
            "Use the following code to verify your account: 012345" to "012345",
            "To verify your phone number, use 012345." to "012345",
            "To sign in to Example, enter 012345." to "012345",
            "Use 012345 as your verification code." to "012345",
            "Enter 012345 as your one-time password." to "012345",
            "Your verification code is 012345, in order to finish signing in." to "012345",
            "Your OTP is 012345 for order 876543." to "012345",
            "Your OTP for signing in is 012345." to "012345",
            "Verification code for your account: 012345." to "012345",
            "Your code for Example is: 012345." to "012345",
            "Your code to confirm your phone number is 012345." to "012345",
            "Your code is 012345 - it expires in 5 minutes." to "012345",
            "Verification code:\n(012345)\nThis is your login code." to "012345",
            "Your verification code is: 01-23-45." to "01-23-45",
            "One-time password: 01 23 45." to "01 23 45",
            "Your verification code is 123-456-789." to "123-456-789",
            "Your login code is 0000001234." to "0000001234",
            "Your verification code is: #012345." to "012345",
            "Verify your account with 012345." to "012345",
            "To complete verification enter this code 012345." to "012345",
            "Your security code is 012345; order number 987654." to "012345",
            "Your password reset code is 012345." to "012345",
            "Your authentication code is 012345 for the transaction." to "012345",
            "Your 6-digit code is 012345. Use it to confirm." to "012345",
            "Your verification code for signing in is 012345 and will expire shortly." to "012345",
            "Your one time password for secure login is 012345." to "012345",
            "Enter the code below to verify your email:\n012345" to "012345",
            "Your verification number is 012345. You have 10 minutes." to "012345",
            "Your 2FA is 012345." to "012345",
            "Your security PIN for the transfer is 012345." to "012345",
            "Your login PIN: (012345)." to "012345",
            "Google verification code: G-012345." to "G-012345",
            "Your login code is 012345, use it to reset your password." to "012345",
            "Your login code is 012345. Visit example.test/123456." to "012345",
            "Your verification code is 012345 and your reference is 987654." to "012345",
            "קוד האימות שלך לכניסה הוא 012345" to "012345",
            "קוד לאימות מספר הטלפון: 012345" to "012345",
            "הקוד לאימות מספר הטלפון הוא 012345" to "012345",
            "קוד לאישור הפעולה: 012345" to "012345",
            "הקוד לביצוע הפעולה הוא 012345" to "012345",
            "קוד כניסה חד פעמי: 012345" to "012345",
            "דיין קאָד איז 012345" to "012345",
            "Your code is 012345 — do not share." to "012345",
            "Your passcode is 012345. Private text with order 654321" to "012345",
            "Your OTP is 012345 for order number 876543." to "012345",
            "The verification code is 012345 and 876543 is your reference number." to "012345",
            "Use 012345 as the code to verify your account." to "012345",
            "Your verification code is 012345. Please call +1 800 555 1234 for help." to "012345",
            "Please enter the following code to authenticate: 012345" to "012345",
            "Código de verificación para Example: 012345" to "012345",
            "Votre code de vérification pour Example est 012345" to "012345",
            "Votre code de vérification est : (012345)" to "012345",
            "Your verification code is ٠١٢٣٤٥, valid for 5 minutes." to "٠١٢٣٤٥",
            "Your verification code is ０１２３４５. Do not share." to "０１２３４５",
            "Your verification code is 012345. Google tracking ticket G-654321." to "012345",
            "Your code is [012345], in order to finish signing in." to "012345",
            "To sign in, enter (012345). Never share it." to "012345",
            "012345. Do not share this code with anyone." to "012345",
            "Example service.\n(012345)\nNever share this verification code." to "012345",
            "קוד ההזדהות שלך הוא 012345" to "012345",
            "קוד אישור: 012345" to "012345"
        )
        for ((body, expected) in cases) {
            assertEquals(body, expected, VerificationCodes.extract(body)?.token)
            assertTrue(body, VerificationCodes.shouldSuppressAutoReply(body))
        }
    }

    @Test fun embeddedCodesAcrossLongBodiesAndDelimiters() {
        val labels = listOf(
            "Your verification code is ",
            "Your verification code for Example is ",
            "Your security PIN: ",
            "Use the following code to verify your email: ",
            "To sign in to Example, enter ",
            "Your one-time password for secure login is ",
            "קוד האימות שלך לכניסה הוא ",
            "دخول. رمز التحقق هو "
        )
        val tokens = listOf("001234", "0012", "00123456", "001-234", "00 12 34", "A1B2C3", "٠٠١٢٣٤")
        val wrappers = listOf("" to "", "(" to ")", "[" to "]", "\"" to "\"")
        val remainder = ". Private content must stay hidden. Reference number 987654. Call 800-555-1234. " +
            "This is a longer synthetic multipart-length text with unrelated words and no extra verification code."
        for (label in labels) for (token in tokens) for ((open, close) in wrappers) {
            val body = "Example service notification. " + label + open + token + close + remainder
            assertEquals(body, token, VerificationCodes.extract(body)?.token)
        }
    }

    @Test fun expandedRecognitionStillRejectsNonCodesAndAmbiguity() {
        val cases = listOf(
            "Your order confirmation code is (123456).",
            "Your tracking verification code is 123456.",
            "Your door access code is 123456.",
            "For the door, your code is 123456.",
            "Use the following coupon code to purchase: 123456.",
            "Your code for the gate is: 123456.",
            "Your promo code for this order is 123456.",
            "Your product activation code is not a verification code. Order #123456.",
            "The security code was changed on 12/23/2026.",
            "Your OTP was changed at 123456.",
            "Order number 123456. Never share this code.",
            "Your bank balance is 123456. We never ask for your security code.",
            "We never ask for your verification code. Account number 123456.",
            "Verification code: 123456 or 654321",
            "Your verification code for Example is 123456. Your OTP is 654321.",
            "Your verification code is 123456 and 654321",
            "012345 or 654321 is your verification code.",
            "Your verification code is 12345678901.",
            "Your verification code is 123456-789012",
            "Your verification code is 123456.abc",
            "Your verification code is https://example.test/123456",
            "Your code is 7185551234.",
            "Use 123456 to order dinner.",
            "Your verification code is 123456 hours.",
            "123456 is your order confirmation code.",
            "Your code for discount is 123456.",
            "Your code for the building is 123456.",
            "Your login code is 123456. Your security code is 654321.",
            "Your verification code is 123456. " + "x".repeat(4100)
        )
        for (body in cases) assertNull(body.take(150), VerificationCodes.extract(body))
        assertTrue(VerificationCodes.shouldSuppressAutoReply("Your verification code was not delivered. Request a new one."))
    }

}
