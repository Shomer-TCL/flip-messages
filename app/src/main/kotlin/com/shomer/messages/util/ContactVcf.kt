package com.shomer.messages.util

import android.content.Context
import android.net.Uri
import android.provider.ContactsContract
import java.io.IOException
import java.io.Writer
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

/** Builds vCards from the contacts provider: one contact for attaching, or the
 *  whole book for export. Minimal, widely-compatible vCard 2.1 output. */
object ContactVcf {

    data class Card(val name: String, val vcf: String)

    internal data class Phone(val type: String, val number: String)
    internal data class Selection(val id: Long, val lookup: String, val name: String, val numbers: List<Phone>)
    private data class Contact(val id: Long, val lookup: String, val name: String)

    private fun readContact(context: Context, uri: Uri): Contact? {
        if (uri.scheme != "content" || uri.authority != ContactsContract.AUTHORITY) return null
        return context.contentResolver.query(uri, arrayOf(ContactsContract.Contacts._ID,
            ContactsContract.Contacts.LOOKUP_KEY, ContactsContract.Contacts.DISPLAY_NAME),
            null, null, null)?.use { c ->
            if (!c.moveToFirst()) return null
            val lookup = c.getString(1)?.takeIf { it.isNotBlank() } ?: return null
            Contact(c.getLong(0), lookup, c.getString(2).orEmpty())
        }
    }

    /** Fetch only name and phone choices for ordinary sharing. */
    internal fun shareSelection(context: Context, uri: Uri): Selection? = try {
        readContact(context, uri)?.let {
            Selection(it.id, it.lookup, it.name, phones(context, it.id, limit = 32))
        }
    } catch (_: Exception) { null }

    internal fun basicShare(selection: Selection, phone: Phone?): Card = Card(
        selection.name.ifBlank { "contact" },
        ContactSharePolicy.basicCard(selection.name, phone?.type, phone?.number)
    )

    /** Snapshot all available fields only after the user requests full details.
     *  The exact resulting card must be previewed before it can be attached. */
    internal fun fullShare(context: Context, uri: Uri, selection: Selection): Card? = try {
        val current = readContact(context, uri)
        current?.takeIf { it.id == selection.id && it.lookup == selection.lookup }?.let {
            buildForContact(context, it.id, it.name)
        }
    } catch (_: Exception) { null }

    private fun phones(context: Context, contactId: Long, limit: Int = Int.MAX_VALUE): List<Phone> {
        val list = ArrayList<Phone>()
        context.contentResolver.query(
            ContactsContract.CommonDataKinds.Phone.CONTENT_URI,
            arrayOf(ContactsContract.CommonDataKinds.Phone.NUMBER,
                ContactsContract.CommonDataKinds.Phone.TYPE),
            ContactsContract.CommonDataKinds.Phone.CONTACT_ID + " = ?",
            arrayOf(contactId.toString()), null
        )?.use { c ->
            while (list.size < limit && c.moveToNext()) {
                val number = c.getString(0)?.takeIf { it.isNotBlank() } ?: continue
                list.add(Phone(phoneTypeLabel(c.getInt(1)), number))
            }
        }
        return list.distinct()
    }

    private fun phoneTypeLabel(t: Int): String = when (t) {
        ContactsContract.CommonDataKinds.Phone.TYPE_HOME -> "HOME"
        ContactsContract.CommonDataKinds.Phone.TYPE_WORK -> "WORK"
        ContactsContract.CommonDataKinds.Phone.TYPE_FAX_HOME,
        ContactsContract.CommonDataKinds.Phone.TYPE_FAX_WORK -> "FAX"
        else -> "CELL"
    }

    private fun buildForContact(context: Context, contactId: Long, name: String): Card {
        val tels = ArrayList<Phone>()
        val emails = ArrayList<String>()
        var given = ""; var family = ""
        var org = ""; var note = ""; var bday = ""
        val addresses = ArrayList<String>()
        var photoB64: String? = null
        run {
            tels.addAll(phones(context, contactId))
            context.contentResolver.query(
                ContactsContract.CommonDataKinds.Email.CONTENT_URI,
                arrayOf(ContactsContract.CommonDataKinds.Email.ADDRESS),
                ContactsContract.CommonDataKinds.Email.CONTACT_ID + " = ?",
                arrayOf(contactId.toString()), null
            )?.use { while (it.moveToNext()) it.getString(0)?.let { e -> emails.add(e) } }
            // structured name / org / note / birthday / postal, one data query
            context.contentResolver.query(
                ContactsContract.Data.CONTENT_URI,
                arrayOf(ContactsContract.Data.MIMETYPE, "data1", "data2", "data3"),
                ContactsContract.Data.CONTACT_ID + " = ?",
                arrayOf(contactId.toString()), null
            )?.use { c ->
                while (c.moveToNext()) {
                    when (c.getString(0)) {
                        ContactsContract.CommonDataKinds.StructuredName.CONTENT_ITEM_TYPE -> {
                            given = c.getString(2) ?: given
                            family = c.getString(3) ?: family
                        }
                        ContactsContract.CommonDataKinds.Organization.CONTENT_ITEM_TYPE ->
                            org = c.getString(1) ?: org
                        ContactsContract.CommonDataKinds.Note.CONTENT_ITEM_TYPE ->
                            note = c.getString(1) ?: note
                        ContactsContract.CommonDataKinds.Event.CONTENT_ITEM_TYPE ->
                            if (c.getInt(2) == ContactsContract.CommonDataKinds.Event.TYPE_BIRTHDAY)
                                bday = c.getString(1) ?: bday
                        ContactsContract.CommonDataKinds.StructuredPostal.CONTENT_ITEM_TYPE ->
                            c.getString(1)?.let { a -> addresses.add(a) }
                    }
                }
            }
            // contact photo (user request: pictures were being left out)
            context.contentResolver.query(
                ContactsContract.Data.CONTENT_URI,
                arrayOf(ContactsContract.CommonDataKinds.Photo.PHOTO),
                ContactsContract.Data.CONTACT_ID + " = ? AND " +
                    ContactsContract.Data.MIMETYPE + " = ?",
                arrayOf(contactId.toString(),
                    ContactsContract.CommonDataKinds.Photo.CONTENT_ITEM_TYPE), null
            )?.use { c ->
                if (c.moveToFirst()) {
                    val bytes = c.getBlob(0)
                    if (bytes != null && bytes.isNotEmpty()) {
                        photoB64 = android.util.Base64.encodeToString(
                            bytes, android.util.Base64.NO_WRAP)
                    }
                }
            }
        }
        val vcf = buildString {
            fun safe(value: String) = ContactSharePolicy.escape(value)
            append("BEGIN:VCARD\r\n")
            append("VERSION:2.1\r\n")
            append("N:").append(safe(family)).append(';')
                .append(safe(given.ifBlank { name })).append(";;;\r\n")
            append("FN:").append(safe(name)).append("\r\n")
            tels.forEach { (t, n) -> append("TEL;").append(t).append(':').append(safe(n)).append("\r\n") }
            emails.forEach { append("EMAIL:").append(safe(it)).append("\r\n") }
            if (org.isNotBlank()) append("ORG:").append(safe(org)).append("\r\n")
            addresses.forEach { append("ADR:;;").append(safe(it)).append(";;;;\r\n") }
            if (bday.isNotBlank()) append("BDAY:").append(safe(bday)).append("\r\n")
            if (note.isNotBlank()) append("NOTE:").append(safe(note)).append("\r\n")
            photoB64?.let { b64 ->
                // vCard 2.1 photo with folded base64 (importers expect the
                // continuation lines to start with a space)
                append("PHOTO;ENCODING=BASE64;JPEG:")
                b64.chunked(74).forEachIndexed { i, chunk ->
                    if (i > 0) append(" ")
                    append(chunk).append("\r\n")
                }
                append("\r\n")
            }
            append("END:VCARD\r\n")
        }
        return Card(name.ifBlank { "contact" }, vcf)
    }

    /** Preserve full/plaintext address-book export without buffering all contacts or
     * sharing an intermediate path between simultaneous requests. */
    internal suspend fun exportAll(context: Context, out: Writer): Int {
        val job = currentCoroutineContext()
        val rows = context.contentResolver.query(
            ContactsContract.Contacts.CONTENT_URI,
            arrayOf(ContactsContract.Contacts._ID, ContactsContract.Contacts.DISPLAY_NAME),
            null, null, ContactsContract.Contacts.DISPLAY_NAME + " ASC"
        ) ?: throw IOException("contacts unavailable")
        return rows.use { c ->
            var count = 0
            while (c.moveToNext()) {
                job.ensureActive()
                val card = buildForContact(context, c.getLong(0), c.getString(1).orEmpty())
                out.write(card.vcf)
                count++
            }
            count
        }
    }
}
