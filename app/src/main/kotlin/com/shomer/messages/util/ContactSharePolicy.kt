package com.shomer.messages.util

internal object ContactSharePolicy {
    fun escape(value: String): String = value.replace("\\", "\\\\")
        .replace("\r\n", "\n").replace("\r", "\n").replace("\n", "\\n")
        .replace(";", "\\;").replace(",", "\\,")

    fun basicCard(name: String, type: String?, number: String?): String = buildString {
        append("BEGIN:VCARD\r\nVERSION:2.1\r\nN:;").append(escape(name)).append(";;;\r\n")
        append("FN:").append(escape(name)).append("\r\n")
        if (!number.isNullOrBlank() && type in setOf("HOME", "WORK", "FAX", "CELL")) {
            append("TEL;").append(type).append(':').append(escape(number)).append("\r\n")
        }
        append("END:VCARD\r\n")
    }
}
