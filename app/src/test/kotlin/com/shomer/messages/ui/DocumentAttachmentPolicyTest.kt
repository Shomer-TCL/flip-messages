package com.shomer.messages.ui

import org.junit.Assert.*
import org.junit.Test

class DocumentAttachmentPolicyTest {
    @Test fun documentsAndGenericFilesAreValidMmsParts() {
        val p = DocumentAttachmentPolicy
        assertEquals("application/pdf", p.transport("Application/PDF; charset=binary", null))
        assertEquals("application/pdf", p.transport("application/octet-stream", "application/pdf"))
        assertEquals("application/pdf", p.transport(null, "application/pdf"))
        assertEquals("application/zip", p.transport("application/zip", null))
        assertEquals("application/vnd.openxmlformats-officedocument.wordprocessingml.document",
            p.transport("application/vnd.openxmlformats-officedocument.wordprocessingml.document", null))
        assertEquals("text/csv", p.transport("text/csv", null))
        assertEquals(p.BINARY, p.transport("text/plain", null))
        assertEquals(p.BINARY, p.transport("text/html", null))
        assertEquals(p.BINARY, p.transport(null, null))
        assertEquals("image/jpeg", p.transport("image/jpeg", null))
        assertEquals("audio/amr", p.transport("audio/amr", null))
        assertEquals("text/x-vcard", p.transport("text/x-vcard", null))
    }

    @Test fun controlTypesAreNeverTreatedAsOrdinaryFiles() {
        val p = DocumentAttachmentPolicy
        for (mime in listOf("application/smil", "application/vnd.wap.multipart.related",
                "multipart/mixed", "application/vnd.wap.mms-message", "application/vnd.oma.drm.content"))
            assertNull(p.transport(mime, null))
        assertNull(p.concrete("application/*"))
        assertEquals(p.BINARY, p.transport("application/pdf\nmalicious", null))
        assertEquals("pdf", p.extensionOf("Report.PDF"))
        assertNull(p.extensionOf("file.bad/ext"))
        assertEquals("report.pdf", p.label("../report.pdf", ".pdf"))
        assertEquals("report-2.pdf", p.label("report.pdf", ".pdf", listOf("REPORT.jpg")))
        assertEquals("smil-2.pdf", p.label("smil.pdf", ".pdf"))
        assertEquals("attachment.bin", p.label("..", ".bin"))
    }
}
