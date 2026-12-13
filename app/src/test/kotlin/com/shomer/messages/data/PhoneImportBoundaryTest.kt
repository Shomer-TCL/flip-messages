package com.shomer.messages.data

import java.io.File
import javax.xml.parsers.DocumentBuilderFactory
import org.junit.Assert.*
import org.junit.Test

class PhoneImportBoundaryTest {
    @Test fun inboundSmsAndMmsDeclareCredentialStorageContract() {
        val a = "http://schemas.android.com/apk/res/android"
        val xml = mainFile("AndroidManifest.xml")
        val doc = DocumentBuilderFactory.newInstance().apply { isNamespaceAware = true }
            .newDocumentBuilder().parse(xml)
        val nodes = doc.getElementsByTagName("receiver")
        val inbound = (0 until nodes.length).map { nodes.item(it) as org.w3c.dom.Element }
            .filter { it.getAttributeNS(a, "name") in setOf(".sms.SmsDeliverReceiver", ".sms.MmsPushReceiver") }
        assertEquals(2, inbound.size)
        assertTrue(inbound.all { it.getAttributeNS(a, "directBootAware") == "false" })
        assertEquals(setOf("android.permission.BROADCAST_SMS", "android.permission.BROADCAST_WAP_PUSH"),
            inbound.map { it.getAttributeNS(a, "permission") }.toSet())
    }

    @Test fun bulkImportKeepsMmsStubWithoutInvokingAutomaticDownload() {
        val src = mainFile("kotlin/com/shomer/messages/data/Repo.kt").readText()
        val stub = src.substringAfter("if (mType == 130) {").substringBefore("val notDownloaded")
        assertTrue(stub.contains("if (!bulk && !forceStub && Prefs.get(context).autoDownloadMms &&"))
        assertTrue(stub.contains("MmsPushReceiver.startAutomatic(context, mmsId)"))
        assertTrue(src.contains("bulk = true, repairOnly = repairOnly"))
    }

    @Test fun smsImportDoesNotMixSeparateReadAndIdentityCursors() {
        val repo = mainFile("kotlin/com/shomer/messages/data/Repo.kt").readText()
        val identity = mainFile("kotlin/com/shomer/messages/data/ProviderMessageIdentity.kt").readText()
        assertFalse(repo.contains("arrayOf(Telephony.Sms._ID, Telephony.Sms.READ)"))
        assertTrue(repo.contains("read = native.read || mine"))
        val lookup = identity.substringAfter("internal fun readSmsForImport").substringBefore("/** Return SEEN")
        assertTrue(lookup.contains("""arrayOf("_id", "read", "seen")"""))
        assertTrue(lookup.contains("flags + keys"))
        assertTrue(lookup.contains("it.getLong(0) != id"))
        assertTrue(lookup.contains("Snapshot(id, false, keys.mapIndexed"))
        assertTrue(lookup.contains("SmsImportRow(identity,"))
    }

    private fun mainFile(path: String): File {
        val local = File("src/main", path)
        return if (local.isFile) local else File("app/src/main", path)
    }
}
