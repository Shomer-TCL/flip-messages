package com.shomer.messages.data

import android.app.Activity
import android.app.PendingIntent
import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Telephony
import androidx.test.platform.app.InstrumentationRegistry
import com.google.android.mms.pdu_alt.EncodedStringValue
import com.google.android.mms.pdu_alt.NotificationInd
import com.google.android.mms.pdu_alt.PduBody
import com.google.android.mms.pdu_alt.PduComposer
import com.google.android.mms.pdu_alt.PduHeaders
import com.google.android.mms.pdu_alt.PduParser
import com.google.android.mms.pdu_alt.PduPart
import com.google.android.mms.pdu_alt.RetrieveConf
import com.google.android.mms.pdu_alt.SendReq
import com.shomer.messages.sms.IncomingCarrierHooks
import com.shomer.messages.sms.IncomingMmsCarrier
import com.shomer.messages.sms.IncomingQueue
import com.shomer.messages.sms.MmsPushReceiver
import com.shomer.messages.util.Prefs
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.util.UUID

/** Full production ingress, actual provider/Room, actual immutable callback,
 * no carrier network. This class is only run on the disposable Android emulator.
 */
class IncomingMmsLifecycleDeviceTest {
    private data class Handoff(val sim: Int, val location: String, val uri: Uri, val done: PendingIntent)
    private class HeldCarrier(private val prefix: String) : IncomingMmsCarrier {
        private val requests = ArrayList<Handoff>()
        private val outstanding = HashSet<Int>()
        var peak = 0
            private set
        @Synchronized override fun hasLine(sim: Int) = sim in setOf(5, 6)
        @Synchronized override fun download(context: Context, sim: Int, location: String, uri: Uri,
                                             overrides: Bundle, done: PendingIntent) {
            check(location.startsWith(prefix))
            check(sim in setOf(5, 6))
            check(outstanding.add(sim)) { "duplicate active carrier slot" }
            peak = maxOf(peak, outstanding.size)
            check(peak <= 2)
            requests.add(Handoff(sim, location, uri, done))
        }
        override fun acknowledge(context: Context, sim: Int, uri: Uri) {
            // Intentionally no platform acknowledgement in fixture.
            check(sim in setOf(5, 6))
        }
        @Synchronized fun all() = requests.toList()
        @Synchronized fun release(request: Handoff) { check(outstanding.remove(request.sim)) }
    }

    private fun notification(location: String, tx: String, number: String): ByteArray {
        val out = ByteArrayOutputStream()
        fun octet(n: Int) { out.write(n) }
        fun ascii(s: String) { out.write(s.toByteArray(Charsets.US_ASCII)); octet(0) }
        octet(PduHeaders.MESSAGE_TYPE); octet(PduHeaders.MESSAGE_TYPE_NOTIFICATION_IND)
        octet(PduHeaders.TRANSACTION_ID); ascii(tx)
        octet(PduHeaders.MMS_VERSION); octet(0x92)
        octet(PduHeaders.DATE); octet(4)
        out.write(ByteBuffer.allocate(4).putInt((System.currentTimeMillis()/1000).toInt()).array())
        octet(PduHeaders.FROM); octet(number.length + 2); octet(0x80); ascii(number)
        octet(PduHeaders.MESSAGE_CLASS); octet(0x80)
        octet(PduHeaders.MESSAGE_SIZE); octet(1); octet(128)
        octet(PduHeaders.EXPIRY); octet(3); octet(0x81); octet(1); octet(120)
        octet(PduHeaders.CONTENT_LOCATION); ascii(location)
        return out.toByteArray().also {
            assertTrue("valid synthetic carrier NotificationInd", PduParser(it, true).parse() is NotificationInd)
        }
    }

    companion object {
        private val PDF = "%PDF-1.4\n1 0 obj <</Type /Catalog>> endobj\n%%EOF".toByteArray()
        private val DOCUMENT = byteArrayOf(0x41, 0x00, 0x42, 0x7f)
    }

    private fun payload(c: Context, number: String, text: String, image: ByteArray): ByteArray {
        // The pinned composer supports SendReq but not RetrieveConf. Both
        // use identical multipart body encoding; the parser requires Date and
        // Content-Type for retrieve. Replace only the fixture's message type.
        val req = SendReq().apply {
            from = EncodedStringValue(number)
            addTo(EncodedStringValue("2025550199"))
            date = System.currentTimeMillis()/1000
            body = com.klinker.android.send_message.SystemMmsSender.buildBody(text, listOf(
                Triple(image, "image/png", "synthetic.png"),
                Triple(PDF, "application/pdf", "receipt.pdf"),
                Triple(DOCUMENT, "text/plain", "notes.txt")
            ), false)
        }
        val bytes = checkNotNull(PduComposer(c, req).make())
        assertEquals(PduHeaders.MESSAGE_TYPE, bytes[0].toInt() and 255)
        assertEquals(PduHeaders.MESSAGE_TYPE_SEND_REQ, bytes[1].toInt() and 255)
        bytes[1] = PduHeaders.MESSAGE_TYPE_RETRIEVE_CONF.toByte()
        val parsed = PduParser(bytes, true).parse() as? RetrieveConf
        assertNotNull("valid synthetic carrier RetrieveConf", parsed)
        assertEquals(5, parsed!!.body.partsNum)
        return bytes
    }

    private suspend fun <T: Any> eventually(label: String, block: suspend () -> T?): T {
        return try { withTimeout(90_000) {
            var value: T? = null
            while (value == null) { value = block(); if (value == null) delay(100) }
            value!!
        } } catch (e: kotlinx.coroutines.TimeoutCancellationException) {
            throw AssertionError(label, e)
        }
    }

    @Test fun durableBurstShowsPendingBeforeCarrierAndCompletesExactStableRowWhileOtherTransferHeld() =
        runBlocking {
            val app = InstrumentationRegistry.getInstrumentation().targetContext
            assertTrue(app.packageName.endsWith(".debug"))
            assertTrue(Build.HARDWARE in setOf("ranchu", "goldfish") ||
                Build.FINGERPRINT.contains("generic") || Build.FINGERPRINT.contains("sdk_gphone"))
            assertEquals(app.packageName, Telephony.Sms.getDefaultSmsPackage(app))
            val repo = Repo.get(app)
            val prefs = Prefs.get(app).sp
            val previousAuto = prefs.getBoolean("auto_download_mms", true)
            val previousRespond = prefs.getBoolean("respond_delivery", true)
            val base = "https://synthetic.invalid/${UUID.randomUUID()}/"
            val fake = HeldCarrier(base)
            IncomingCarrierHooks.installForInstrumentation(fake)
            prefs.edit().putBoolean("auto_download_mms", true).putBoolean("respond_delivery", false).commit()
            val number = "2025550190"
            val count = 72 // exceeds the old startup recovery cap of 64
            fun providerRows(): List<Pair<Long,String>> = app.contentResolver.query(
                Telephony.Mms.CONTENT_URI, arrayOf("_id","ct_l"), "ct_l LIKE ?",
                arrayOf("$base%"), "_id"
            )!!.use { c -> buildList { while (c.moveToNext()) add(c.getLong(0) to c.getString(1)) } }

            try {
                repeat(count) { i ->
                    IncomingQueue.admit(app, IncomingEvent(eventKey = "wap-test:$base$i",
                        kind = IncomingQueue.WAP, subId = if (i % 2 == 0) 5 else 6,
                        payload = notification("$base$i", "test-$i", number)))
                }
                val before = eventually("all 72 provider indications with local pending rows") {
                    val rows = providerRows()
                    if (rows.size != count) null else {
                        val local = rows.map { (id,_) ->
                            repo.db.messages().providerCandidates(id,true).singleOrNull()
                        }
                        if (local.any { it == null || !MmsStub.isStub(it.body) }) null
                        else rows.zip(local.filterNotNull()).toMap()
                    }
                }
                val active = eventually("one active handoff on each SIM") {
                    fake.all().takeIf { it.size==2 && it.map { r -> r.sim }.toSet()==setOf(5,6) }
                }
                assertEquals(2, fake.peak)
                assertEquals(2, active.size)
                val target = active.first()
                val initial = before.entries.single { it.key.second==target.location }.value
                eventually("active mailbox bubble shows Downloading") {
                    repo.db.messages().byId(initial.id)?.takeIf { it.mmsTransferState==MmsTransferState.DOWNLOADING }
                }
                assertEquals(count, before.size)
                assertTrue(before.values.all { it.body==MmsStub.pendingBody() })
                val bmp = android.graphics.Bitmap.createBitmap(2,2,android.graphics.Bitmap.Config.ARGB_8888)
                bmp.eraseColor(android.graphics.Color.BLUE)
                val image = ByteArrayOutputStream().also { bmp.compress(android.graphics.Bitmap.CompressFormat.PNG,100,it) }.toByteArray()
                bmp.recycle()
                val caption = "Synthetic completed MMS"
                val bytes = payload(app,number,caption,image)
                app.contentResolver.openOutputStream(target.uri,"w")!!.use { it.write(bytes) }
                fake.release(target)
                target.done.send(Activity.RESULT_OK)
                val complete = eventually("authenticated callback replaces exact local message with verified body and image") {
                    repo.db.messages().byId(initial.id)?.takeIf {
                        it.body==caption && !it.mmsIncomplete && it.telephonyId != initial.telephonyId
                    }
                }
                assertEquals(initial.id,complete.id)
                val part = eventually("verified original attachment") {
                    repo.db.parts().byMessage(complete.id).singleOrNull { it.mimeType=="image/png" }
                }
                // Other SIM's carrier callback remains withheld. Reading
                // completed media must not wait for that carrier result.
                val output = ByteArrayOutputStream()
                withTimeout(5_000) { repo.writeCompleteAttachment(part,output) }
                assertArrayEquals(image,output.toByteArray())
                for ((name, mime, expected) in listOf(
                    Triple("receipt.pdf", "application/pdf", PDF),
                    Triple("notes.txt", "application/octet-stream", DOCUMENT))) {
                    val doc = eventually("verified received document $name") {
                        repo.db.parts().byMessage(complete.id).singleOrNull { it.mimeType == mime }
                    }
                    assertEquals(name, doc.fileName)
                    val contents = ByteArrayOutputStream()
                    repo.writeCompleteAttachment(doc, contents)
                    assertArrayEquals(expected, contents.toByteArray())
                }

                eventually("freed SIM slot advances durable backlog") {
                    fake.all().takeIf { it.size >= 3 }
                }
                assertEquals(2,fake.peak)
                assertEquals(1,repo.db.messages().providerCandidates(complete.telephonyId!!,true).size)
            } finally {
                // No live carrier calls can escape the fixture. Disable auto
                // first, delete only the synthetic provider rows, and keep the
                // hook installed until the emulator process ends.
                prefs.edit().putBoolean("auto_download_mms",false).commit()
                for ((id,_) in providerRows()) app.contentResolver.delete(
                    android.content.ContentUris.withAppendedId(Telephony.Mms.CONTENT_URI,id),null,null)
                // This dedicated emulator shard is discarded after instrumentation.
                // Do not reinstate the real auto-download path while held fake
                // callbacks or queued synthetic entries may still exist.
                prefs.edit().putBoolean("respond_delivery",previousRespond).commit()
            }
        }
}
