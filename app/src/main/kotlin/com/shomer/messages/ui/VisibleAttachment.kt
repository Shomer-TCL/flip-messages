package com.shomer.messages.ui

import android.content.Context
import com.shomer.messages.data.PartEntity
import com.shomer.messages.data.Repo
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import java.io.File

/** Metadata-only changes do not identify different bytes; compression swaps do. */
internal data class AttachmentSource(
    val id: Long, val message: Long, val path: String, val bytes: Long, val mime: String
) {
    companion object {
        fun of(part: PartEntity) = AttachmentSource(part.id, part.messageId,
            part.filePath, part.size, part.mimeType)
    }
}

/** Only complete app-owned bytes, and only the still-visible exact message/part.
 * Called outside all Room transactions; no carrier or network fetch. */
internal object VisibleAttachment {
    private val permits = Semaphore(2)
    suspend fun load(context: Context, repo: Repo, convo: Long, candidate: PartEntity,
                     exactSource: Boolean = false, allowFiltered: Boolean = false): PartEntity? = permits.withPermit {
        withContext(Dispatchers.IO) {
            try {
            suspend fun permitted(): Boolean {
                if (android.provider.Telephony.Sms.getDefaultSmsPackage(context) != context.packageName) return false
                val c = repo.db.conversations().byId(convo) ?: return false
                return !c.walled && (!c.filtered || allowFiltered)
            }
            if (!permitted()) return@withContext null
            val original = repo.db.parts().visiblePart(convo, candidate.id)
                ?.takeIf { it.messageId == candidate.messageId } ?: return@withContext null
            if (exactSource && AttachmentSource.of(original) != AttachmentSource.of(candidate))
                return@withContext null
            fun complete(p: PartEntity): Boolean {
                val root = File(context.filesDir, "parts").canonicalFile
                val file = File(p.filePath).canonicalFile
                return file.path.startsWith(root.path + File.separator) && file.isFile &&
                    file.length() > 0 && (p.size <= 0L || file.length() == p.size)
            }
            if (!complete(original)) repo.restoreIncomingMmsCopies(listOf(original))
            val fresh = repo.db.parts().visiblePart(convo, original.id)
                ?.takeIf { AttachmentSource.of(it) == AttachmentSource.of(original) }
                ?: return@withContext null
            fresh.takeIf { permitted() && complete(it) }
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) { null }
        }
    }
}
