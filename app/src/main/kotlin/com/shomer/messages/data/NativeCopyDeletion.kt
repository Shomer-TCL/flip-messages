package com.shomer.messages.data

import kotlinx.coroutines.CancellationException

/** Exact copy proofs outlive the bounded legacy mirror map. A hard delete may
 * erase the Room ledger only when every known native copy is absent or safely
 * deleted. Read failure is not absence; a reused locator is not ownership. */
internal object NativeCopyDeletion {
    data class Locator(val isMms: Boolean, val id: Long)
    data class Proof(val locator: Locator, val fingerprint: String?)

    fun proofs(message: MessageEntity, dispatches: List<OutgoingDispatch>): List<Proof> =
        listOfNotNull(message.telephonyId?.let { Proof(Locator(message.telephonyIsMms, it), message.providerFingerprint) }) +
            dispatches.mapNotNull { attempt ->
                attempt.providerId?.let { Proof(Locator(attempt.isMms, it), attempt.providerFingerprint) }
            }

    suspend fun complete(
        proofs: List<Proof>, expectedMine: Boolean, allowDelete: Boolean = true,
        read: suspend (Locator) -> ProviderMessageIdentity.Snapshot?,
        delete: suspend (ProviderMessageIdentity.Snapshot) -> Boolean,
        onUnverified: suspend (ProviderMessageIdentity.Snapshot) -> Unit = {},
        onOwnedFailure: suspend (ProviderMessageIdentity.Snapshot) -> Unit = {},
    ): Boolean {
        val verified = ArrayList<ProviderMessageIdentity.Snapshot>()
        // Preflight all copies before the first delete. Conflicting fingerprints
        // cannot be silently resolved by whichever historical attempt is first.
        for ((locator, claims) in proofs.groupBy { it.locator }) {
            if (locator.id <= 0L) return false
            val snapshot = try {
                read(locator)
            } catch (e: CancellationException) {
                throw e
            } catch (failure: Exception) {
                return false
            }
            if (snapshot == null) continue
            val fingerprints = claims.mapNotNull { it.fingerprint }.distinct()
            if (snapshot.id != locator.id || snapshot.isMms != locator.isMms ||
                fingerprints.size != 1 || !snapshot.matchesVerified(fingerprints.singleOrNull(), expectedMine)) {
                try {
                    onUnverified(snapshot)
                } catch (e: CancellationException) {
                    throw e
                } catch (failure: Exception) { /* Mismatch remains unresolved. */ }
                return false
            }
            verified.add(snapshot)
        }
        // Automatic bin expiry must not retry a phone-copy deletion that may
        // deliberately have been skipped on a locked message.
        if (!allowDelete) return verified.isEmpty()
        var allGone = true
        for (snapshot in verified) {
            val deleted = try {
                delete(snapshot)
            } catch (e: CancellationException) {
                throw e
            } catch (failure: Exception) {
                false
            }
            if (deleted) continue
            // A guarded delete returning zero may mean a concurrent removal.
            // Only a real, successful read proving absence lets us retire it.
            val locator = Locator(snapshot.isMms, snapshot.id)
            val fresh = try {
                read(locator)
            } catch (e: CancellationException) {
                throw e
            } catch (failure: Exception) {
                allGone = false
                continue
            }
            if (fresh == null) continue
            allGone = false
            if (fresh.id == locator.id && fresh.isMms == locator.isMms &&
                fresh.matchesVerified(snapshot.fingerprint, expectedMine)) {
                try {
                    onOwnedFailure(fresh)
                } catch (e: CancellationException) {
                    throw e
                } catch (failure: Exception) { /* Preserve the unresolved ledger regardless. */ }
            }
        }
        return allGone
    }
}
