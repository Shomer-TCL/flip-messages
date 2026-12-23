package com.shomer.messages.util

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
}
