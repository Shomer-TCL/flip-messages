package com.shomer.messages.ui

import android.net.Uri
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import com.shomer.messages.R
import com.shomer.messages.util.AttachLimits
import com.shomer.messages.util.ContactVcf
import java.io.File
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Both contact-picking paths show the exact fields before staging an explicit full card. */
internal object ContactAttachment {
    private const val MIME = "text/x-vcard"

    fun pick(
        activity: AppCompatActivity, uri: Uri, current: () -> List<Triple<String, String, String>>,
        canAttach: () -> Boolean, add: (String, String, String) -> Unit
    ) {
        fun unavailable() = DsmsToast.makeText(activity, R.string.contact_share_unavailable, Toast.LENGTH_SHORT).show()
        fun active() = !activity.isFinishing && !activity.isDestroyed &&
            activity.lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED) && canAttach()

        fun stage(card: ContactVcf.Card) {
            if (!active()) return
            activity.lifecycleScope.launch {
                val bytes = card.vcf.toByteArray(Charsets.UTF_8)
                if (!AttachLimits.fits(activity, current(), MIME, bytes.size.toLong())) {
                    DsmsToast.makeText(activity, R.string.attachment_too_large, Toast.LENGTH_SHORT).show()
                    return@launch
                }
                var pending: File? = null
                try {
                    val file = withContext(Dispatchers.IO) {
                        val dir = File(activity.filesDir, "parts").apply { mkdirs() }
                        File.createTempFile("contact_", ".vcf", dir).also {
                            pending = it
                            it.writeBytes(bytes)
                        }
                    }
                    if (!active()) return@launch
                    if (!AttachLimits.fits(activity, current(), MIME, bytes.size.toLong())) {
                        DsmsToast.makeText(activity, R.string.attachment_too_large, Toast.LENGTH_SHORT).show()
                        return@launch
                    }
                    val name = card.name.replace(Regex("[^A-Za-z0-9 _-]"), "").trim().take(60).ifBlank { "contact" }
                    add(file.absolutePath, MIME, "$name.vcf")
                    pending = null
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    if (active()) unavailable()
                } finally { pending?.delete() }
            }
        }

        activity.lifecycleScope.launch {
            val choice = withContext(Dispatchers.IO) { ContactVcf.shareSelection(activity, uri) }
            if (!active()) return@launch
            if (choice == null) { unavailable(); return@launch }
            val options = choice.numbers.map { activity.getString(R.string.contact_share_one_number, it.number) } +
                listOf(activity.getString(R.string.contact_share_name_only), activity.getString(R.string.contact_share_full))
            DsmsAlertBuilder(activity).setTitle(R.string.contact_share_title)
                .setItems(options.toTypedArray()) { _, selected ->
                    if (!active()) return@setItems
                    when {
                        selected < choice.numbers.size -> stage(ContactVcf.basicShare(choice, choice.numbers[selected]))
                        selected == choice.numbers.size -> stage(ContactVcf.basicShare(choice, null))
                        else -> activity.lifecycleScope.launch review@{
                            val card = withContext(Dispatchers.IO) { ContactVcf.fullShare(activity, uri, choice) }
                            if (!active()) return@review
                            if (card == null) { unavailable(); return@review }
                            val details = card.vcf.lineSequence()
                                .filter { it.startsWith("PHOTO;") || (it.isNotBlank() && it.first() != ' ' &&
                                    it.first() != '\t' && !it.startsWith("BEGIN:") &&
                                    !it.startsWith("VERSION:") && !it.startsWith("END:")) }
                                .map { if (it.startsWith("PHOTO;")) activity.getString(R.string.contact_share_photo_included) else it }
                                .joinToString("\n")
                            DsmsAlertBuilder(activity).destructive().setTitle(R.string.contact_share_full_title)
                                .setMessage(activity.getString(R.string.contact_share_full_body, details))
                                .setPositiveButton(R.string.contact_share_attach) { _, _ -> stage(card) }
                                .setNegativeButton(android.R.string.cancel, null).show()
                        }
                    }
                }.setNegativeButton(android.R.string.cancel, null).show()
        }
    }
}
