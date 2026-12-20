package com.shomer.messages.util

import org.junit.Assert.*
import org.junit.Test

class DiagnosticRedactionTest {
    @Test fun keepsStatusCodesButRemovesSensitiveIdentifiers() {
        val line = "rc=4 HTTP 503 send +1 (212) 555-0100 person@example.org content://media/external/private-photo"
        val result = DiagnosticRedaction.clean(line)
        assertTrue(result.startsWith("rc=4 HTTP 503"))
        assertTrue("[number]" in result && "[email]" in result && "[link]" in result)
        assertFalse("0100" in result || "example.org" in result || "private-photo" in result)
    }

    @Test fun handlesPrivatePathsAndUnicodeNumbers() {
        val result = DiagnosticRedaction.clean("source /data/user/0/app/files/secret.m4a dest=١٢١٢٥٥٥٠١٠٠")
        assertEquals("source [file] dest=[number]", result)
    }
}
