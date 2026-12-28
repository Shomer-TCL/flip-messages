package com.shomer.messages.data

import org.junit.Assert.*
import org.junit.Test

class IncomingSmsLinePolicyTest {
    private fun choice(raw: List<Any?>, active: List<Int>, legacy: Boolean = false, provider: Int? = null) =
        IncomingSmsLinePolicy.resolve(raw, active, legacy, provider)

    @Test fun explicitReceivingLineMustBeValidActiveAndUnambiguous() {
        assertEquals(22, choice(listOf(22), listOf(11, 22)).line)
        assertEquals(22, choice(listOf(22, 22L), listOf(11, 22)).line)
        assertEquals(22, choice(listOf(-1, 22), listOf(11, 22)).line)
        assertEquals(22, choice(listOf(22, -1L), listOf(11, 22)).line)
        assertNull(choice(listOf(11, -1, 22), listOf(11, 22)).line)
        assertNull(choice(listOf(-1, null), listOf(22)).line)
        for (bad in listOf(null, -2, Int.MAX_VALUE, Int.MAX_VALUE.toLong() + 1, "22", "-1", 22.0)) {
            val result = choice(listOf(bad), listOf(22), provider = 22)
            assertNull(result.line)
            assertEquals(IncomingSmsLinePolicy.Reason.INVALID_EXPLICIT, result.reason)
        }
        assertEquals(IncomingSmsLinePolicy.Reason.INVALID_EXPLICIT,
            choice(listOf(22, null), listOf(22)).reason)
        assertNull(choice(listOf(11, 22), listOf(22)).line)
        assertEquals(IncomingSmsLinePolicy.Reason.CONFLICTING_EXPLICIT,
            choice(listOf(11, 22), listOf(11, 22)).reason)
        assertEquals(IncomingSmsLinePolicy.Reason.INACTIVE_LINE, choice(listOf(11), listOf(22)).reason)
        assertNull(choice(listOf(22), emptyList()).line)
    }

    @Test fun noEvidenceMayUseOnlyASolePositivelyActiveSubscription() {
        val absent = emptyList<Any?>()
        assertEquals(22, choice(absent, listOf(22)).line)
        assertEquals(22, choice(listOf(-1, -1L), listOf(22)).line)
        assertNull(choice(listOf(-1), listOf(11, 22)).line)
        assertNull(choice(listOf(-1), emptyList()).line)
        assertEquals(IncomingSmsLinePolicy.Reason.SOLE_ACTIVE, choice(absent, listOf(22)).reason)
        assertEquals(22, choice(absent, listOf(-1, Int.MAX_VALUE, 22, 22)).line)
        assertNull(choice(absent, listOf(11, 22)).line)
        assertEquals(IncomingSmsLinePolicy.Reason.MULTIPLE_ACTIVE, choice(absent, listOf(11, 22)).reason)
        assertNull(choice(absent, emptyList()).line)
        assertEquals(IncomingSmsLinePolicy.Reason.NO_ACTIVE, choice(absent, emptyList()).reason)
    }

    @Test fun independentlyVerifiedProviderEvidenceCanPinButCannotOverrideOrGuess() {
        assertEquals(11, choice(emptyList(), listOf(11, 22), provider = 11).line)
        assertEquals(IncomingSmsLinePolicy.Reason.VERIFIED_PROVIDER,
            choice(emptyList(), listOf(11, 22), provider = 11).reason)
        assertNull(choice(emptyList(), listOf(22), provider = 11).line)
        assertEquals(22, choice(emptyList(), listOf(22), provider = -1).line)
        assertNull(choice(emptyList(), listOf(11, 22), provider = -1).line)
        assertNull(choice(emptyList(), listOf(22), provider = -2).line)
        assertEquals(11, choice(listOf(-1), listOf(11, 22), provider = 11).line)
        assertNull(choice(listOf(11), listOf(11, 22), provider = 22).line)
        assertEquals(IncomingSmsLinePolicy.Reason.CONFLICTING_PROVIDER,
            choice(listOf(11), listOf(11, 22), provider = 22).reason)
        assertEquals(22, choice(listOf(22), listOf(11, 22), provider = 22).line)
    }

    @Test fun selfInsertedProviderReadbackOnlyContradictsExistingKnownPin() {
        assertTrue(IncomingSmsLinePolicy.readbackConflicts(11, 22))
        assertFalse(IncomingSmsLinePolicy.readbackConflicts(22, 22))
        assertFalse(IncomingSmsLinePolicy.readbackConflicts(22, -1))
        assertFalse(IncomingSmsLinePolicy.readbackConflicts(22, null))
        assertFalse(IncomingSmsLinePolicy.readbackConflicts(IncomingSmsLinePolicy.UNVERIFIED, 22))
    }

    @Test fun legacySingleLineIsExplicitAndCannotConfuseDenialWithDefault() {
        val legacy = choice(emptyList(), emptyList(), legacy = true)
        assertEquals(OutgoingLinePolicy.LEGACY_SINGLE_LINE, legacy.storedLine)
        assertTrue(OutgoingLinePolicy.reusable(legacy.storedLine, emptyList(), legacy = true))
        assertEquals(legacy, choice(listOf(-1), emptyList(), legacy = true))
        val invalid = choice(listOf(-2), emptyList(), legacy = true)
        assertNull(invalid.line)
        assertFalse(OutgoingLinePolicy.reusable(invalid.storedLine, emptyList(), legacy = true))
        // A legacy API with explicit line-specific evidence cannot promise to
        // send from that line; default manager is not a substitute.
        assertNull(choice(listOf(11), emptyList(), legacy = true).line)
        assertNull(choice(listOf(11, 22), emptyList(), legacy = true).line)
    }
}
