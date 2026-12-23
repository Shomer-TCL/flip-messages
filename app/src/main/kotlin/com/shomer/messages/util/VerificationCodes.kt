package com.shomer.messages.util

/**
 * Tells a login / verification code text from everything else.
 *
 * Two things are needed: words that say it is a code, and something that looks
 * like one. A clear phrase ("verification code", "OTP") only needs the code
 * close by. A loose word ("code", "PIN") needs the code tied to it: "code is
 * 1234", "1234 is your ... code", "use 1234 to log in". Prices, phone numbers,
 * dates, account endings and shop coupons never count.
 */
object VerificationCodes {

    private const val MAX_LENGTH = 1_600
    private const val NEAR = 120

    private val hiddenMarks = Regex("[\\u200B-\\u200F\\u202A-\\u202E\\u2060-\\u2069\\uFEFF]")
    private val links = Regex("(?:https?://|www\\.)\\S+|\\b[a-z0-9-]+\\.[a-z]{2,6}/\\S*", RegexOption.IGNORE_CASE)
    private val phones = Regex(
        "(?<!\\d)(?:\\+?\\d{1,3}[ .-]?)?\\(?\\d{3}\\)?[ .-]\\d{3}[ .-]\\d{4}(?!\\d)" +
            "|\\+\\d[\\d ().-]{7,16}\\d|(?<!\\d)\\d{3}-\\d{4}(?!\\d)|(?<!\\d)0\\d{1,2}-\\d{7}(?!\\d)"
    )

    /** Google's own marks for a code text: "<#> ..." and a last line "@site.com #123456". */
    private val webBound = Regex("(?m)^@[A-Za-z0-9.-]+\\s+#[A-Za-z0-9]{4,10}\\b")
    private val googleStyle = Regex("(?<![\\p{L}\\p{N}])G-\\d{6}(?!\\d)")

    private const val START = "(?<![\\p{L}\\p{N}])(?<!\\d[.,:/-])(?<![\\$€£₪¥])(?<![\\$€£₪¥] )"
    private const val END = "(?![\\p{L}\\p{N}])(?![.,:/-]\\d)(?! ?(?:%|\\$|€|£|₪|(?:dollars?|usd|nis|percent|points?|miles?)\\b))"
    private val candidates = Regex(
        "$START(?:\\d{3}[ -]\\d{3}(?![ -]?\\d)|\\d{4,9}|(?=[A-Z0-9]*\\d)(?=[A-Z0-9]*[A-Z])[A-Z0-9]{5,10})$END"
    )

    /** The number right after one of these is an account, an order or a place. */
    private val notACodeBefore = Regex(
        "(?:ending(?: in| with)?|ends in|card|account|acct|a/c|order|invoice|ref|reference|ticket|tracking|" +
            "confirmation (?:number|no)|balance(?: of| is)?|flight|room|apt|suite|unit|bus|route|ext|x|" +
            "zip(?: code)?|area code|since|year|in|by|at|until|call|text|reply|dial|to|from|" +
            "חשבון|כרטיס|הזמנה|יתרה|מסתיים ב)[ :.#*-]*$",
        RegexOption.IGNORE_CASE
    )

    private const val W = "(?<![\\p{L}\\p{N}])"
    private const val E = "(?![\\p{L}\\p{N}])"

    private val clear = Regex(
        W + "(?:" +
            "verif(?:ication|y|ying)?[ -](?:code|pin|number|passcode)s?|(?:code|pin) (?:to|for) verif\\w*|" +
            "(?:security|authentication|authorization|auth|activation|validation|log-?in|sign-?in|sign-?on|" +
            "access|confirmation|identification|2fa|two[- ]factor|two[- ]step|2-step|registration) (?:code|pin|passcode)|" +
            "one[- ]time[- ](?:\\w+ )?(?:code|pin|password|passcode|passkey)|otp|passcode|2fa code|" +
            "temporary (?:code|pin|password|passcode)|" +
            "[הבל]?קוד (?:ה?אימות|ה?אבטחה|ה?גישה|ה?כניסה|ה?זיהוי|ה?התחברות|ה?הפעלה|חד[- ]?פעמי|ה?סודי)|" +
            "[הבל]?סיסמ[הא](?: ה?זמנית)? ?ה?חד[- ]?פעמית|סיסמ[הא] זמנית|" +
            "קאד (?:צו|פאר) (?:באשטעטיגן|וועריפיצירן)|וועריפיקאציע קאד|באשטעטיגונגס? קאד|" +
            "c[oó]digo de (?:verificaci[oó]n|seguridad|acceso|confirmaci[oó]n|autenticaci[oó]n)|" +
            "clave (?:din[aá]mica|temporal|de acceso)|" +
            "code de (?:v[eé]rification|s[eé]curit[eé]|confirmation|connexion|validation)|" +
            "c[oó]digo de verifica[cç][aã]o|(?:best[aä]tigungs|sicherheits|verifizierungs)code|код подтверждения" +
            ")" + E, RegexOption.IGNORE_CASE
    )

    private const val LOOSE = W + "(?:code|pin|password|passwort|c[oó]digo|clave|contrase[nñ]a|mot de passe|" +
        "[הבל]?קוד|[הבל]?סיסמ[הא]|קאד|код)" + E
    private const val IS = "(?:is|are|:|=|-|–|es|est|ist|é|הוא|היא|הינו|איז)"
    private val looseThenCode = Regex("$LOOSE(?:[^.!?\\n]{0,40}(?:\\s$IS|:) ?:?| ?$IS)?[\\s\"'«*#]*$", RegexOption.IGNORE_CASE)
    // Android refuses a "?" after a word-edge mark ("\\b?") that desktop Java accepts, so none is used here.
    private val codeThenLoose = Regex(
        "^[\"'»*]*[ ,-]*(?:$IS)? ?(?:your|the|tu|su|votre|ihr|seu|dein|זה|הוא|דיין|אייער)?[^.!?\\n]{0,40}?$LOOSE",
        RegexOption.IGNORE_CASE
    )
    private val enterThis = Regex(
        W + "(?:use|enter|type|input|הזן|הזינו|הקלד|הקלידו)(?: the)?(?: code| pin)?[ :\"']*$", RegexOption.IGNORE_CASE)
    private val toLogIn = Regex(
        "^[\"']*[^.!?\\n]{0,25}\\b(?:verify|log ?in|sign ?in|sign up|authenticate|confirm your|reset your|activate)" +
            "|^[\"']*[^.!?\\n]{0,25}(?:לאימות|להתחברות|לכניסה)", RegexOption.IGNORE_CASE)

    private val shopping = Regex(
        W + "(?:promo(?:tion(?:al)?)?|coupons?|discounts?|voucher|checkout|sale|deals?|referral|" +
            "\\d+ ?% ?(?:off|הנחה)|save \\$?\\d+|free shipping|gift ?card|promocional|descuento|remise|" +
            "קופון|הנחה|מבצע|שובר)" + E, RegexOption.IGNORE_CASE
    )
    private val otherCodes = Regex(
        W + "(?:zip|postal|post|area|dress|gift|promo|discount|coupon|referral|qr|bar|source|building|gate|door|" +
            "lockbox|garage|tracking|order|error|country|product|item|color|colour|fare|" +
            "code de la route|c[oó]digo promocional|code postal|code promo|" +
            "קוד (?:קופון|הנחה|לדלת|לבניין|דלת|בניין|מוצר|פריט))(?: ?code)?" + E, RegexOption.IGNORE_CASE
    )

    private val couponWord = Regex("[A-Z]{4,}\\d+")

    fun isCode(message: String): Boolean {
        val raw = hiddenMarks.replace(message.take(MAX_LENGTH), "").replace(' ', ' ')
        if (raw.none { Character.isDigit(it) }) return false
        if (webBound.containsMatchIn(raw) || googleStyle.containsMatchIn(raw)) return true
        val text = phones.replace(links.replace(raw, " ~ "), " ~ ")
        val found = candidates.findAll(text).toList()
        if (found.isEmpty()) return false

        val phrases = clear.findAll(text).toList()
        val shop = shopping.containsMatchIn(text)
        val marked = raw.trimStart().startsWith("<#>")
        for (c in found) {
            val before = text.substring(0, c.range.first)
            val after = text.substring(c.range.last + 1)
            val tied = !otherCodes.containsMatchIn(before.takeLast(50) + " | " + after.take(50)) &&
                (looseThenCode.containsMatchIn(before.takeLast(70)) || codeThenLoose.containsMatchIn(after.take(70)) ||
                    (enterThis.containsMatchIn(before.takeLast(30)) && toLogIn.containsMatchIn(after.take(60))))
            // "Use code WELCOME10" is a coupon, not a login code.
            if (tied && !shop && !(phrases.isEmpty() && couponWord.matches(c.value))) return true
            if (phrases.isEmpty() && !marked) continue
            val direct = looseThenCode.containsMatchIn(before.takeLast(70)) || codeThenLoose.containsMatchIn(after.take(70))
            if (!direct && (notACodeBefore.containsMatchIn(before.takeLast(24)) || looksLikeYear(c.value))) continue
            // A shop's "one-time code SAVE20" is still a coupon.
            if (shop && c.value.any { it.isLetter() }) continue
            if (marked) return true
            if (phrases.any { p ->
                    val gap = if (p.range.first > c.range.last) p.range.first - c.range.last else c.range.first - p.range.last
                    gap <= NEAR
                }) return true
        }
        return false
    }

    private fun looksLikeYear(value: String): Boolean =
        value.length == 4 && value.all { it.isDigit() } && value.toInt() in 1900..2099
}
