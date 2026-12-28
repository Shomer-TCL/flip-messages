package com.shomer.messages.util

/**
 * Recognizes an exact login/verification token, not permission to expose a
 * whole message. This is a conservative local heuristic, not sender or OTP
 * authentication. Multiple different plausible tokens are ambiguous.
 *
 * Ordinary tokens must be tied to a code label or verification instruction.
 * A strong cue can also precede a code on its own line. Dedicated structured
 * markers have their own bounded syntax, with no surrounding text in the result.
 */
object VerificationCodes {

    enum class Reason { OTP_HANDLE, WEB_OTP, GOOGLE_STYLE, TIED_CONTEXT, CODE_LINE }
    enum class Confidence { STRUCTURED, CONTEXTUAL }
    data class Extraction(val token: String, val reason: Reason) {
        val confidence: Confidence get() = when (reason) {
            Reason.OTP_HANDLE, Reason.WEB_OTP, Reason.GOOGLE_STYLE -> Confidence.STRUCTURED
            Reason.TIED_CONTEXT, Reason.CODE_LINE -> Confidence.CONTEXTUAL
        }
    }

    private const val MAX_LENGTH = 4_096
    private const val NEAR = 160

    private val hiddenMarks = Regex("[\\u200B-\\u200F\\u202A-\\u202E\\u2060-\\u2069\\uFEFF]")
    private val links = Regex("(?:https?://|www\\.)\\S+|\\b[a-z0-9-]+(?:\\.[a-z0-9-]+)+/\\S*", RegexOption.IGNORE_CASE)
    private val phones = Regex(
        "(?<!\\p{Nd})(?:\\+?\\p{Nd}{1,3}[ .-]?)?\\(?\\p{Nd}{3}\\)?[ .-]\\p{Nd}{3}[ .-]\\p{Nd}{4}(?!\\p{Nd})" +
            "|\\+\\p{Nd}[\\p{Nd} ().-]{7,16}\\p{Nd}|(?<!\\p{Nd})\\p{Nd}{3}-\\p{Nd}{4}(?!\\p{Nd})|(?<!\\p{Nd})0\\p{Nd}{1,2}-\\p{Nd}{7}(?!\\p{Nd})"
    )

    private val handle = Regex("(?<![\\p{L}\\p{N}_@/])\\[otp-handle:[A-Za-z0-9_-]{8,64}\\](?![\\p{L}\\p{N}_@/])")
    private const val DOMAIN = "[A-Za-z0-9](?:[A-Za-z0-9-]{0,61}[A-Za-z0-9])?(?:\\.[A-Za-z0-9](?:[A-Za-z0-9-]{0,61}[A-Za-z0-9])?)+"
    // WebOTP requires a dedicated last line. Return the code, not its domain.
    private val webBound = Regex("^@$DOMAIN[ \\t]+#([A-Za-z0-9]{4,10})(?:[ \\t]+@$DOMAIN)?[ \\t]*$")
    private val googleStyle = Regex("(?<![\\p{L}\\p{N}_@/])G-\\p{Nd}{6}(?![\\p{L}\\p{N}_@/]|\\.[A-Za-z]{2,24}\\b)")
    private val googleLabel = Regex("^Google[ :\\t]+$", RegexOption.IGNORE_CASE)

    private const val START = "(?<![\\p{L}\\p{N}_@])(?<!\\p{Nd}[.,:/-])(?<![\\$€£₪¥])(?<![\\$€£₪¥] )"
    private const val END = "(?![\\p{L}\\p{N}_@])(?!\\.[A-Za-z]{2,24}\\b)(?![.,:/-]\\p{Nd})(?! ?(?:%|\\$|€|£|₪|(?:dollars?|usd|nis|percent|points?|miles?)\\b))"
    private val candidates = Regex(
        "$START(?:\\p{Nd}{3}(?:[ -]\\p{Nd}{3}){1,2}(?![ -]?\\p{Nd})|" +
            "\\p{Nd}{4}[ -]\\p{Nd}{4}(?![ -]?\\p{Nd})|\\p{Nd}{2}(?:[ -]\\p{Nd}{2}){2,3}(?![ -]?\\p{Nd})|" +
            "\\p{Nd}(?:[ -]\\p{Nd}){3,9}(?![ -]?\\p{Nd})|\\p{Nd}{4,10}|(?=[A-Za-z0-9\\p{Nd}]{0,9}\\p{Nd})(?=[A-Za-z0-9\\p{Nd}]{0,9}[A-Za-z])[A-Za-z0-9\\p{Nd}]{4,10})$END",
        RegexOption.IGNORE_CASE
    )

    /** The number right after one of these is an account, an order or a place. */
    private val notACodeBefore = Regex(
        "(?<![\\p{L}\\p{N}])(?:ending(?: in| with)?|ends in|card|account|acct|a/c|order|invoice|ref|reference|ticket|tracking|" +
            "confirmation (?:number|no)|balance(?: of| is)?|flight|room|apt|suite|unit|bus|route|ext|x|" +
            "zip(?: code)?|area code|price|amount|total|cost|payment|since|year|in|by|at|until|on|call|text|reply|dial|to|from|for|" +
            "חשבון|כרטיס|הזמנה|יתרה|מסתיים ב)[ :.#*-]*$",
        RegexOption.IGNORE_CASE
    )

    private const val W = "(?<![\\p{L}\\p{N}])"
    private const val E = "(?![\\p{L}\\p{N}])"

    private val clear = Regex(
        W + "(?:" +
            "verif(?:ication|y|ying)?[ -](?:code|pin|number|passcode)s?|(?:code|pin) (?:to|for) verif\\w*|" +
            "(?:security|authentication|authorization|auth|activation|validation|log-?in|sign-?in|sign-?on|" +
            "access|confirmation|identification|identity|2fa|two[- ]factor|two[- ]step|2-step|registration) (?:code|pin|passcode)|" +
            "one[- ]time[- ](?:\\w+ )?(?:code|pin|password|passcode|passkey)|otp|passcode|2fa code|" +
            "temporary (?:code|pin|password|passcode)|(?:password reset|identity verification|device verification|transaction verification|phone verification|email verification) (?:code|pin)|2fa|" +
            "[הבל]?קוד (?:ה?אימות|ה?אבטחה|ה?גישה|ה?כניסה|ה?זיהוי|ה?הזדהות|ה?אישור|ה?התחברות|ה?הפעלה|חד[- ]?פעמי|ה?סודי|לאימות|לאישור|לזיהוי|להתחברות|לכניסה|לביצוע)(?: חד[- ]?פעמי)?|" +
            "[הבל]?סיסמ[הא](?: ה?זמנית)? ?ה?חד[- ]?פעמית|סיסמ[הא] זמנית|" +
            "קא\\p{M}*ד (?:צו|פאר) (?:באשטעטיגן|וועריפיצירן)|וועריפיקאציע קאד|באשטעטיגונגס? קאד|באשטעטיגונגס? קאָד|" +
            "c[oó]digo de (?:verificaci[oó]n|seguridad|acceso|confirmaci[oó]n|autenticaci[oó]n)|" +
            "clave (?:din[aá]mica|temporal|de acceso)|" +
            "code de (?:v[eé]rification|s[eé]curit[eé]|confirmation|connexion|validation)|" +
            "c[oó]digo de verifica[cç][aã]o|(?:best[aä]tigungs|sicherheits|verifizierungs)code|код подтверждения|رمز التحقق|رمز الأمان|رمز الدخول" +
            ")" + E, RegexOption.IGNORE_CASE
    )

    private const val LOOSE = W + "(?:code|pin|otp|passcode|password|passwort|c[oó]digo|clave|contrase[nñ]a|mot de passe|" +
        "[הבל]?קוד|[הבל]?סיסמ[הא]|קא\\p{M}*ד|код|رمز(?: التحقق| الأمان| الدخول)?)" + E
    private const val IS = "(?:is|are|:|：|=|-|–|—|es|est|ist|é|הוא|היא|הינו|איז|هو)"
    // Opening/closing code delimiters are not part of the visible token.
    private const val OPEN = "[\\s:：=–—\\-\\\"'«*#(\\[{]*"
    private const val CLOSE = "[\\s\\\"'»*\\])}]*"
    private val looseThenCode = Regex(
        "$LOOSE(?:[ \\t]+(?:שלך|שלכם|דיין|הכניסה לבנק|de seguridad|de verificaci[oó]n|de v[eé]rification))?" +
            "(?:[ \\t]*$IS)?$OPEN$", RegexOption.IGNORE_CASE
    )
    private val codeThenLoose = Regex(
        "^$CLOSE[, \\t]*(?:$IS[ \\t]*|as[ \\t]+|(?:your|the|tu|su|votre|ihr|seu|dein|זה|דיין|אייער)[ \\t]+)" +
            "(?:[\\p{L}\\p{M}0-9]{1,20}[ \\t-]+){0,7}$LOOSE", RegexOption.IGNORE_CASE
    )
    // A finite, explicitly introduced purpose/service phrase, ending in a
    // separator ("verification code for Example is:", not arbitrary prose).
    // Do not cross a sentence boundary or accept an unlabelled nearby number.
    private const val PURPOSE_WORD = "[\\p{L}\\p{M}][\\p{L}\\p{M}0-9'’_-]{0,23}"
    private const val PURPOSE = "(?:for|to|of|pour|para|de|für|ל[\\p{L}\\p{M}]{1,23}|של|צו|פאר)"
    private val qualifiedSuffix = Regex(
        "[ \\t]+(?:(?:your|שלך|שלכם|דיין)[ \\t]+)?$PURPOSE(?:[ \\t]+$PURPOSE_WORD){0,8}[ \\t]*$IS$OPEN$",
        RegexOption.IGNORE_CASE
    )
    private val looseQualified = Regex(
        "$LOOSE(?:[ \\t]+(?:שלך|שלכם|דיין))?[ \\t]+$PURPOSE(?:[ \\t]+$PURPOSE_WORD){0,8}[ \\t]*$IS$OPEN$",
        RegexOption.IGNORE_CASE
    )
    private val securityWarningAfterCode = Regex(
        "^$CLOSE[.!,:;–—-]?[ \\t\\r\\n]*(?:please[ \\t]+)?(?:do not|don['’]t|never)[ \\t]+" +
            "(?:share|disclose|forward|give|send)[ \\t]+(?:(?:anyone|anybody)[ \\t]+)?(?:this|the|your)[ \\t]+" +
            "(?:verification[ \\t]+|security[ \\t]+|one[- ]time[ \\t]+)?(?:code|pin|otp|passcode|password)" + E,
        RegexOption.IGNORE_CASE
    )
    private val enterThis = Regex(
        W + "(?:use|enter|type|input|הזן|הזינו|הקלד|הקלידו)(?: the)?(?: code| pin)?$OPEN$", RegexOption.IGNORE_CASE)
    private const val VERIFY_ACTION = "(?:verif(?:y|ying|ication)|authenticat(?:e|ing|ion)|log(?:ging)?[ -]?in|sign(?:ing)?[ -]?(?:in|up|on)|" +
        "reset(?:ting)?[ \\t]+(?:your|the)[ \\t]+password|confirm(?:ing)?[ \\t]+(?:your|the)[ \\t]+(?:identity|account|phone|email|transaction)|" +
        "activat(?:e|ing|ion)|לאימות|להתחברות|לכניסה|לאישור)"
    private val toLogIn = Regex(
        "^$CLOSE(?:to[ \\t]+)?$VERIFY_ACTION" + E, RegexOption.IGNORE_CASE)
    private val afterCodePurpose = Regex(
        "^$CLOSE[, \\t]*(?:in[ \\t]+order[ \\t]+to|to)[ \\t]+(?:(?:finish|complete|continue)[ \\t]+)?$VERIFY_ACTION" + E,
        RegexOption.IGNORE_CASE
    )
    private val purposeThenCode = Regex(
        W + "(?:to[ \\t]+)?$VERIFY_ACTION(?:[ \\t]+$PURPOSE_WORD){0,10}[ \\t]*[,;:]?[ \\t]+" +
            "(?:please[ \\t]+)?(?:use|enter|type|input|with)(?:[ \\t]+(?:the|this|following|code|pin|passcode)){0,4}$OPEN$",
        RegexOption.IGNORE_CASE
    )
    private val codeForPurpose = Regex(
        W + "(?:use|enter|type|input)[ \\t]+(?:the[ \\t]+)?(?:following[ \\t]+)?(?:code|pin|passcode)" +
            "(?:[ \\t]+below)?[ \\t]+to[ \\t]+$VERIFY_ACTION(?:[ \\t]+$PURPOSE_WORD){0,8}[ \\t]*[:：=]$OPEN$",
        RegexOption.IGNORE_CASE
    )
    private val explicitAfter = Regex(
        "^$CLOSE[, \\t]*(?:(?:$IS|as)[ \\t]*|(?:your|the|tu|su|votre|ihr|seu|dein|זה|דיין)[ \\t]+)" +
            "(?:$PURPOSE_WORD[ \\t]+){0,7}${clear.pattern}", RegexOption.IGNORE_CASE
    )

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
    private val adjacentStreetOrUnits = Regex(
        "^[ \\t]+(?:main[ \\t]+street|street|avenue|road|st\\.|ave\\.|dollars?|points?|miles?|minutes?|hours?|days?)\\b",
        RegexOption.IGNORE_CASE
    )
    private val clauseBreak = Regex("[.!?;\\r\\n|]")
    private val alternative = Regex("[ \\t]*(?:,|or|and|and/or|&)[ \\t]+", RegexOption.IGNORE_CASE)
    private val handlePrefix = Regex("\\[otp-handle:", RegexOption.IGNORE_CASE)
    // A malformed or overlong origin-bound token still indicates a
    // verification flow. Suppress replies without exposing a display token.
    private val webBoundPrefix = Regex("^@$DOMAIN[ \\t]+#")
    private fun normalized(message: String) =
        hiddenMarks.replace(message, "").replace('\u00a0', ' ').replace('\u202f', ' ')
    private val clearSuffix = Regex(
        "$OPEN(?:(?:שלך|לבנק|שלכם|your|דיין)[ \\t]+)?(?:(?:$IS)$OPEN)?$",
        RegexOption.IGNORE_CASE
    )
    // An attached non-authentication label still vetoes even a strong-looking
    // "confirmation code" phrase. Remote words in the remainder do not.
    private val nonAuthLabel = Regex(
        W + "(?:promo(?:tional)?|coupon|discount|voucher|gift|referral|zip|postal|area|dress|building|gate|door|lockbox|garage|tracking|order|delivery|error|country|product|item|color|colour|fare|קופון|הנחה|משלוח)" +
            "[ \\t-]*(?:(?:confirmation|verification|security|access|activation|one[- ]time)[ \\t-]+)?(?:code|pin|number|password|passcode)" + E,
        RegexOption.IGNORE_CASE
    )
    private val nonAuthAfter = Regex(
        "^$CLOSE(?:is|are|as|:|=)?[ \\t]*(?:(?:your|the|an?)[ \\t]+)?" +
            "(?:order|invoice|reference|ref|ticket|tracking|account|card|room|gate|door|building|zip|postal|phone|product|item|error)" +
            "(?:[ \\t]+(?:confirmation|verification|security|access))?[ \\t]+(?:code|pin|number|id)" + E,
        RegexOption.IGNORE_CASE
    )
    private fun nonAuthBefore(text: String): Boolean = nonAuthLabel.findAll(text.takeLast(NEAR)).any {
        val rest = text.takeLast(NEAR).substring(it.range.last + 1)
        clearSuffix.matches(rest) || qualifiedSuffix.matches(rest)
    }
    private fun attachedNonCode(text: String, candidate: MatchResult): Boolean {
        val before = beforeClause(text.substring(0, candidate.range.first).takeLast(NEAR))
        val after = text.substring(candidate.range.last + 1).take(NEAR)
        return nonAuthBefore(before) || notACodeBefore.containsMatchIn(before.takeLast(32)) ||
            nonAuthAfter.containsMatchIn(after) || adjacentStreetOrUnits.containsMatchIn(after)
    }
    private fun beforeClause(s: String) = s.split(clauseBreak).last()
    private fun afterClause(s: String) = s.split(clauseBreak).first()
    private fun unique(matches: List<Extraction>): Extraction? =
        matches.firstOrNull()?.takeIf { first -> matches.all { it.token == first.token } }

    /** Recognized candidates, even when their disagreement precludes display. */
    private fun recognize(message: String): List<Extraction> {
        // Never truncate a longer number into a shorter code, or ignore a
        // conflicting token beyond the scan boundary.
        if (message.length > MAX_LENGTH) return emptyList()
        val raw = normalized(message)
        val linkMasked = links.replace(raw, " ~ ")

        val structured = ArrayList<Extraction>()
        handle.findAll(linkMasked).forEach { structured += Extraction(it.value, Reason.OTP_HANDLE) }
        webBound.matchEntire(linkMasked.trimEnd().substringAfterLast('\n').trim())?.let {
            val code = it.groupValues[1]
            if (code.any { ch -> ch in '0'..'9' }) structured += Extraction(code, Reason.WEB_OTP)
        }
        googleStyle.findAll(linkMasked).forEach {
            val before = linkMasked.substring(0, it.range.first).takeLast(NEAR)
            val after = linkMasked.substring(it.range.last + 1).take(NEAR)
            val directLabel = clear.findAll(before).any { p ->
                val suffix = before.substring(p.range.last + 1)
                clearSuffix.matches(suffix) || qualifiedSuffix.matches(suffix)
            } || explicitAfter.containsMatchIn(after)
            if (linkMasked.trim() == it.value ||
                googleLabel.matches(before.trimStart()) ||
                (directLabel && !nonAuthBefore(beforeClause(before)) &&
                    !nonAuthAfter.containsMatchIn(after))
            ) structured += Extraction(it.value, Reason.GOOGLE_STYLE)
        }
        if (structured.isNotEmpty()) return structured

        val text = phones.replace(linkMasked, " ~ ")
        val tied = ArrayList<Extraction>()
        val onLine = ArrayList<Extraction>()
        val phrases = clear.findAll(text).toList()
        val marked = raw.trimStart().startsWith("<#>")
        val found = candidates.findAll(text).toList()
        for ((index, c) in found.withIndex()) {
            val value = c.value
            if (value.none { Character.isDigit(it) }) continue
            val before = text.substring(0, c.range.first)
            val after = text.substring(c.range.last + 1)
            val localBefore = beforeClause(before.takeLast(NEAR))
            val localAfter = afterClause(after.take(NEAR))
            val context = localBefore + " " + localAfter
            // Strong, exact attachment has priority over unrelated words
            // like "order" or "account" in the rest of a valid OTP message.
            // A coupon/door/order label attached to the code still wins.
            val explicitBefore = phrases.any { p ->
                p.range.last < c.range.first && c.range.first - p.range.last <= NEAR &&
                    text.substring(p.range.last + 1, c.range.first).let {
                        clearSuffix.matches(it) || qualifiedSuffix.matches(it)
                    }
            }
            val isolatedBefore = before.substringAfterLast('\n').trim().removePrefix("<#>").trim()
            val strong = explicitBefore || explicitAfter.containsMatchIn(after.take(NEAR)) ||
                (isolatedBefore.all { it in "[({#\"'«*" } && securityWarningAfterCode.containsMatchIn(after.take(NEAR))) ||
                purposeThenCode.containsMatchIn(before.takeLast(NEAR)) ||
                codeForPurpose.containsMatchIn(before.takeLast(NEAR)) ||
                (looseThenCode.containsMatchIn(before.takeLast(NEAR)) && afterCodePurpose.containsMatchIn(after.take(NEAR))) ||
                (enterThis.containsMatchIn(before.takeLast(70)) && toLogIn.containsMatchIn(after.take(NEAR)))
            if (nonAuthBefore(localBefore) || nonAuthAfter.containsMatchIn(after.take(NEAR)) || shopping.containsMatchIn(context) ||
                adjacentStreetOrUnits.containsMatchIn(after) ||
                (!strong && (otherCodes.containsMatchIn(localBefore.takeLast(50)) ||
                    otherCodes.containsMatchIn(localAfter.take(30)) ||
                    notACodeBefore.containsMatchIn(localBefore.takeLast(32))))
            ) continue

            val directlyTied = strong ||
                looseThenCode.containsMatchIn(before.takeLast(NEAR)) ||
                looseQualified.containsMatchIn(before.takeLast(NEAR)) ||
                codeThenLoose.containsMatchIn(after.take(NEAR))
            if (directlyTied) {
                if (!strong && value.count(Char::isDigit) > 9) continue
                if (couponWord.matches(value) && !strong &&
                    !clear.containsMatchIn(context)) continue
                tied += Extraction(value, Reason.TIED_CONTEXT)
                // A list of candidate tokens attached to the same label is
                // ambiguous ("code is 123456 or 654321"), not one code plus prose.
                found.getOrNull(index - 1)?.let { prior ->
                    if (alternative.matches(text.substring(prior.range.last + 1, c.range.first)) && !attachedNonCode(text, prior))
                        tied += Extraction(prior.value, Reason.TIED_CONTEXT)
                }
                found.getOrNull(index + 1)?.let { next ->
                    if (alternative.matches(text.substring(c.range.last + 1, next.range.first)) && !attachedNonCode(text, next))
                        tied += Extraction(next.value, Reason.TIED_CONTEXT)
                }
                continue
            }

            // A strong cue then a code on its own line: no arbitrary number
            // somewhere within a sentence near the cue.
            val prefixOnLine = before.substringAfterLast('\n').trim().removePrefix("<#>").trim()
            val suffixOnLine = after.substringBefore('\n').trim()
            if (prefixOnLine.isEmpty() && suffixOnLine.isEmpty() && !looksLikeYear(value) &&
                (marked || phrases.any { p ->
                    val gap = if (p.range.first > c.range.last) p.range.first - c.range.last else c.range.first - p.range.last
                    gap <= NEAR
                })
            ) onLine += Extraction(value, Reason.CODE_LINE)
        }
        return tied + onLine
    }

    /** The exact visible token; null for ordinary, oversized or ambiguous text. */
    fun extract(message: String): Extraction? = unique(recognize(message))

    fun isCode(message: String): Boolean = extract(message) != null

    /**
     * Auto-reply admission is deliberately more conservative than display.
     * An ambiguous verification message must not be turned into authorization
     * to send a reply. No token or raw message is exposed by this method.
     */
    fun shouldSuppressAutoReply(message: String): Boolean {
        // Do not send an automatic response when we could not inspect the full
        // body (including a potential verification marker beyond the budget).
        if (message.length > MAX_LENGTH) return true
        if (recognize(message).isNotEmpty()) return true
        val raw = normalized(message)
        val linkMasked = links.replace(raw, " ~ ")
        if (handlePrefix.containsMatchIn(linkMasked) ||
            webBoundPrefix.containsMatchIn(linkMasked.trimEnd().substringAfterLast('\n').trim())) return true
        val text = phones.replace(linkMasked, " ~ ")
        return clear.containsMatchIn(text) || purposeThenCode.containsMatchIn(text) || codeForPurpose.containsMatchIn(text)
    }

    private fun looksLikeYear(value: String): Boolean =
        value.length == 4 && value.all { it.isDigit() } &&
            value.map { Character.digit(it, 10) }.fold(0) { a, b -> a * 10 + b } in 1900..2099
}
