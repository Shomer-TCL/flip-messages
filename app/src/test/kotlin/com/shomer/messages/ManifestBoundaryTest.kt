package com.shomer.messages

import java.io.File
import javax.xml.parsers.DocumentBuilderFactory
import org.junit.Assert.*
import org.junit.Test
import org.w3c.dom.Element

class ManifestBoundaryTest {
    private fun manifest() = DocumentBuilderFactory.newInstance().apply {
        setFeature("http://apache.org/xml/features/disallow-doctype-decl", true)
    }.newDocumentBuilder().parse(listOf(File("src/main/AndroidManifest.xml"),
        File("app/src/main/AndroidManifest.xml")).first { it.isFile })

    @Test fun onlyPublicComposeReceivesShareAndInternalMmsReceiversStayPrivate() {
        val xml = manifest()
        fun find(tag: String, name: String): Element {
            val candidates = xml.getElementsByTagName(tag)
            return (0 until candidates.length).map { candidates.item(it) as Element }
                .single { it.getAttribute("android:name") == name }
        }
        val internal = find("activity", ".ui.ComposeActivity")
        val public = find("activity", ".ui.ExternalComposeActivity")
        assertEquals("false", internal.getAttribute("android:exported"))
        assertEquals(0, internal.getElementsByTagName("intent-filter").length)
        assertEquals("true", public.getAttribute("android:exported"))
        assertTrue(public.getElementsByTagName("intent-filter").length >= 3)
        assertEquals("false", find("receiver", ".sms.MmsReceiver").getAttribute("android:exported"))
        assertEquals("false", find("receiver", ".sms.MmsSentReceiverImpl").getAttribute("android:exported"))
        assertEquals("false", find("receiver", ".sms.MmsPushReceiver\$DownloadResultReceiver").getAttribute("android:exported"))
        assertEquals("android.permission.BROADCAST_WAP_PUSH",
            find("receiver", ".sms.MmsPushReceiver").getAttribute("android:permission"))
        assertEquals("false", (xml.getElementsByTagName("application").item(0) as Element)
            .getAttribute("android:allowBackup"))
    }
}
