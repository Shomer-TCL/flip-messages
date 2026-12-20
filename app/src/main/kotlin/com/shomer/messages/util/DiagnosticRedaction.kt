package com.shomer.messages.util

/** Redact routinely logged identifiers before they ever reach an exportable file. */
internal object DiagnosticRedaction {
    private val uri = Regex("""(?i)\b(?:https?://|content://|file://|mms:|sms:|mailto:)\S+""")
    private val localPath = Regex("""(?<!\w)/(?:data|storage|sdcard|mnt|proc)/[^\s'"]+""")
    private val email = Regex("""[A-Za-z0-9.!#$%&'*+/=?^_`{|}~-]+@[A-Za-z0-9-]+(?:\.[A-Za-z0-9-]+)+""")
    private val phone = Regex("""(?<![\w])\+?\(?[\p{Nd}][\p{Nd}(). \-]{5,30}[\p{Nd}](?![\w])""")

    fun clean(message: String): String {
        val scrubbed = email.replace(localPath.replace(uri.replace(message, "[link]"), "[file]"), "[email]")
        return phone.replace(scrubbed) { match ->
            if (match.value.count(Char::isDigit) >= 7) "[number]" else match.value
        }.take(4096)
    }
}
