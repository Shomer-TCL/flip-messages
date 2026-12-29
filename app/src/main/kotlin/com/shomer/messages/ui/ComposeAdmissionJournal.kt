package com.shomer.messages.ui

import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.IOException

/**
 * Write-ahead ownership for composing one outgoing item. This journal never
 * starts work, infers acceptance from content, or expires an unresolved owner.
 * The store and all of its callers must share one lock for a given journal.
 */
internal class ComposeAdmissionJournal(
    private val store: Store,
    private val lock: Any,
    private val guardDetachedPart: (String, () -> Boolean) -> Boolean = { _, unlink -> unlink() },
) {
    interface Store {
        /** Missing file means empty; an unreadable or corrupt file must throw. */
        fun read(): List<Entry>
        /** Atomic replacement. On exception callers must stop, even if a later read shows the write. */
        fun replace(entries: List<Entry>)
    }

    enum class Kind { DRAFT, EXTERNAL, FORWARD, THREAD }
    data class Owner(val kind: Kind, val generation: Long = 0, val checkpoint: String = "",
                     val forwardOwner: String = "")

    data class Receipt(val conversation: Long, val message: Long)
    enum class State { PREPARED, ARMED, REJECTED, ACCEPTED }

    /**
     * Token and private editor checkpoint are locally generated. Part names
     * identify app-owned files under filesDir/parts, never absolute paths or URIs.
     */
    data class Entry(
        val owner: Owner, val token: String, val editor: String, val parts: List<String>,
        val state: State = State.PREPARED, val receipt: Receipt? = null,
        val destination: Long = 0L,
    )

    sealed interface Lookup {
        data object Editable : Lookup
        /** A previous checkpoint cannot become editable just because the journal no longer has its record. */
        data object StaleCheckpoint : Lookup
        data object Unavailable : Lookup
        data class Found(val entry: Entry) : Lookup
    }

    fun lookup(owner: Owner, checkpointToken: String? = null): Lookup = synchronized(lock) {
        if (!validOwner(owner) || (checkpointToken != null && !token.matches(checkpointToken)))
            return@synchronized Lookup.Unavailable
        try {
            val found = read().singleOrNull { it.owner == owner }
            if (checkpointToken != null && found?.token != checkpointToken) Lookup.StaleCheckpoint
            else if (found != null) Lookup.Found(found)
            else Lookup.Editable
        } catch (_: Exception) {
            Lookup.Unavailable
        }
    }

    /**
     * Persist custody before starting local admission. [verifyCustody] must
     * confirm durable, still-owned editor/parts without taking a lock that
     * might itself call into the journal. No automatic retries at capacity.
     */
    fun prepare(entry: Entry, verifyCustody: () -> Boolean): Boolean = synchronized(lock) {
        if (!valid(entry) || entry.state != State.PREPARED) return@synchronized false
        change { entries ->
            if (entries.size >= MAX_ENTRIES || entries.any {
                    it.owner == entry.owner || it.token == entry.token || it.editor == entry.editor ||
                        (entry.owner.kind == Kind.THREAD && it.owner.kind == Kind.THREAD && it.owner.checkpoint == entry.owner.checkpoint)
                } || !verifyCustody()) null
            else entries + entry.copy(parts = entry.parts.toList())
        }
    }

    fun arm(owner: Owner, attempt: String): Boolean =
        transition(owner, attempt, State.PREPARED, State.ARMED)

    /** Rejection is certain only while no durable-write authority was issued. */
    fun rejectUnarmed(owner: Owner, attempt: String): Boolean =
        transition(owner, attempt, State.PREPARED, State.REJECTED)

    /** The exact locally accepted queue row, not a claim about carrier delivery. */
    fun accept(owner: Owner, attempt: String, receipt: Receipt): Boolean =
        transition(owner, attempt, State.ARMED, State.ACCEPTED, receipt)

    /**
     * The caller has already reconciled the accepted or rejected editor and
     * transferred/delegated its custody. Old saved states must still carry the
     * attempt token; they resolve as stale rather than reopening the payload.
     */
    fun acknowledge(owner: Owner, attempt: String): Boolean = synchronized(lock) {
        change { entries ->
            val entry = entries.singleOrNull { it.owner == owner && it.token == attempt }
            if (entry == null || entry.state !in setOf(State.ACCEPTED, State.REJECTED)) null
            else entries.filterNot { it.token == attempt }
        }
    }

    /** A receipt can outlive the previous draft generation after durable retirement. */
    fun lookupThread(conversation: Long): Lookup = synchronized(lock) {
        if (conversation <= 0) return@synchronized Lookup.Unavailable
        try {
            val matches = read().filter { it.owner.kind == Kind.THREAD && it.owner.checkpoint == conversation.toString() }
            when (matches.size) { 0 -> Lookup.Editable; 1 -> Lookup.Found(matches.single()); else -> Lookup.Unavailable }
        } catch (_: Exception) { Lookup.Unavailable }
    }

    /** Serialize a part unlink with new claims; unavailable storage never authorizes deletion. */
    fun ifUnownedPart(part: String, action: () -> Boolean): Boolean = synchronized(lock) {
        if (!validPart(part)) return@synchronized false
        try {
            if (read().any { part in it.parts }) false else guardDetachedPart(part, action)
        } catch (_: Exception) {
            false
        }
    }

    /** Write an ordinary checkpoint only while no admission owns this editor. */
    fun ifEditableOwner(owner: Owner, action: () -> Boolean): Boolean = synchronized(lock) {
        if (!validOwner(owner)) return@synchronized false
        try {
            if (read().any { it.owner == owner }) false else action()
        } catch (_: Exception) {
            false
        }
    }

    /** Serialize private editor removal with claim and unreadable-journal checks. */
    fun ifUnownedEditor(editor: String, action: () -> Boolean): Boolean = synchronized(lock) {
        if (!token.matches(editor)) return@synchronized false
        try {
            if (read().any { it.editor == editor }) false else action()
        } catch (_: Exception) {
            false
        }
    }

    private fun transition(owner: Owner, attempt: String, before: State, after: State,
                           receipt: Receipt? = null): Boolean = synchronized(lock) {
        change { entries ->
            val entry = entries.singleOrNull { it.owner == owner && it.token == attempt }
                ?.takeIf { it.state == before } ?: return@change null
            val next = entry.copy(state = after, receipt = receipt)
            if (!valid(next)) null else entries.map { if (it.token == attempt) next else it }
        }
    }

    private fun read(): List<Entry> = store.read().also {
        if (!validEntries(it)) throw IOException("Invalid compose admission journal")
    }

    private fun change(transform: (List<Entry>) -> List<Entry>?): Boolean = try {
        val next = transform(read())
        if (next == null || !validEntries(next)) false
        else {
            store.replace(next)
            true
        }
    } catch (_: Exception) {
        false
    }

    companion object {
        const val MAX_ENTRIES = 32
        const val MAX_PARTS = 64
        const val MAX_BYTES = 512 * 1024
        private const val VERSION = 2
        private val token = Regex("[a-f0-9]{32}")
        private val part = Regex("[A-Za-z0-9_][A-Za-z0-9._-]{0,179}")
        private fun validPart(name: String) = part.matches(name)
        private fun validOwner(owner: Owner): Boolean = when (owner.kind) {
            Kind.THREAD -> owner.generation >= 0 && owner.checkpoint.toLongOrNull()?.let { it > 0 && it.toString() == owner.checkpoint } == true && owner.forwardOwner.isEmpty()
            Kind.DRAFT -> owner.generation >= 0 && owner.checkpoint.isEmpty() && owner.forwardOwner.isEmpty()
            Kind.EXTERNAL -> owner.generation == 0L && token.matches(owner.checkpoint) && owner.forwardOwner.isEmpty()
            Kind.FORWARD -> owner.generation == 0L && token.matches(owner.checkpoint) && token.matches(owner.forwardOwner)
        }
        private fun valid(entry: Entry): Boolean {
            val receipt = entry.receipt
            return validOwner(entry.owner) && entry.destination >= 0 &&
                (entry.owner.kind != Kind.THREAD || entry.destination.toString() == entry.owner.checkpoint) && token.matches(entry.token) && token.matches(entry.editor) &&
                entry.parts.size <= MAX_PARTS && entry.parts.all(::validPart) &&
                entry.parts.toSet().size == entry.parts.size &&
                if (entry.state == State.ACCEPTED) receipt != null && receipt.conversation > 0 && receipt.message > 0 &&
                    (entry.destination == 0L || receipt.conversation == entry.destination)
                else receipt == null
        }
        private fun validEntries(entries: List<Entry>) =
            entries.size <= MAX_ENTRIES && entries.all(::valid) &&
                entries.map { it.owner }.toSet().size == entries.size &&
                entries.map { it.token }.toSet().size == entries.size &&
                entries.map { it.editor }.toSet().size == entries.size

        fun encode(output: DataOutputStream, entries: List<Entry>) {
            require(validEntries(entries))
            output.writeInt(VERSION)
            output.writeInt(entries.size)
            for (entry in entries) {
                output.writeUTF(entry.owner.kind.name)
                output.writeLong(entry.owner.generation)
                output.writeUTF(entry.owner.checkpoint)
                output.writeUTF(entry.owner.forwardOwner)
                output.writeUTF(entry.token)
                output.writeUTF(entry.editor)
                output.writeUTF(entry.state.name)
                output.writeInt(entry.parts.size)
                entry.parts.forEach(output::writeUTF)
                output.writeLong(entry.destination)
                entry.receipt?.let { output.writeLong(it.conversation); output.writeLong(it.message) }
            }
        }

        fun decode(input: DataInputStream): List<Entry> {
            val version = input.readInt()
            if (version !in 1..VERSION) throw IOException("Unsupported compose admission journal")
            val count = input.readInt()
            if (count !in 0..MAX_ENTRIES) throw IOException("Compose admission journal size")
            val entries = List(count) {
                val owner = Owner(Kind.valueOf(input.readUTF()), input.readLong(), input.readUTF(), input.readUTF())
                val attempt = input.readUTF()
                val editor = input.readUTF()
                val state = State.valueOf(input.readUTF())
                val partCount = input.readInt()
                if (partCount !in 0..MAX_PARTS) throw IOException("Compose admission attachment count")
                val parts = List(partCount) {
                    input.readUTF().also { if (!validPart(it)) throw IOException("Invalid compose attachment name") }
                }
                val destination = if (version >= 2) input.readLong() else 0L
                val receipt = if (state == State.ACCEPTED) Receipt(input.readLong(), input.readLong()) else null
                Entry(owner, attempt, editor, parts, state, receipt, destination)
            }
            if (!validEntries(entries) || input.read() != -1) throw IOException("Invalid compose admission journal")
            return entries
        }
    }
}
