package com.shomer.messages.data

import org.junit.Assert.*
import org.junit.Test

class MmsRestoreMatcherTest {
    private val sender = "from@example.test"
    private val member = "other@example.test"
    private val own = "phone@example.test"

    private fun incoming(source: String = sender, to: List<String> = listOf(own)) =
        requireNotNull(MmsRestoreMatcher.people(false, listOf(source), to, setOf(own), String::lowercase))

    private fun part(value: String, mime: String = "image/jpeg") = requireNotNull(
        MmsRestoreMatcher.digestPart(value.byteInputStream(), mime, 16))

    private fun content(people: MmsRestoreMatcher.People = incoming(), body: String = "hello",
                        parts: List<MmsRestoreMatcher.Part> = listOf(part("abc"))) =
        requireNotNull(MmsRestoreMatcher.content(people, body, parts))

    @Test fun sameSlotDoesNotMatchDifferentSenderRecipientsBodyOrAttachment() {
        val exact = content()
        val copies = MmsRestoreMatcher.Copies().apply { add(42, exact) }
        assertNull(copies.take(content(people = incoming("someone@example.test"))))
        assertNull(copies.take(content(people = incoming(to = listOf(own, member)))))
        assertNull(copies.take(content(body = "other")))
        assertNull(copies.take(content(parts = listOf(part("def"))))) // same length, different bytes
        assertEquals(42L, copies.take(exact))
    }

    @Test fun exactExistingCopiesAreConsumedOneAtATimeAndNothingCountsTwice() {
        val exact = content()
        val copies = MmsRestoreMatcher.Copies().apply { add(2, exact); add(3, exact) }
        assertEquals(2L, copies.take(exact))
        assertEquals(3L, copies.take(exact))
        assertNull(copies.take(exact))
        assertTrue(copies.isEmpty())
    }

    @Test fun preservesAttachmentOrderTypeAndMultiplicity() {
        val first = part("abc")
        val second = part("def")
        val exact = content(parts = listOf(first, second))
        val copies = MmsRestoreMatcher.Copies().apply { add(1, exact) }
        assertNull(copies.take(content(parts = listOf(second, first))))
        assertNull(copies.take(content(parts = listOf(first, part("def", "image/png")))))
        assertNull(copies.take(content(parts = listOf(first, second, second))))
        assertEquals(1L, copies.take(exact))
    }

    @Test fun refusesMissingIdentityOrIncompleteContent() {
        assertNull(MmsRestoreMatcher.people(false, listOf("Unknown"), listOf(own), setOf(own), String::lowercase))
        assertNull(MmsRestoreMatcher.people(true, emptyList(), emptyList(), setOf(own), String::lowercase))
        assertNull(MmsRestoreMatcher.content(incoming(), "", emptyList()))
        assertNull(MmsRestoreMatcher.digestPart("abc".byteInputStream(), "image/jpeg", 2))
        assertNull(MmsRestoreMatcher.digestPart("abc".byteInputStream(), "image/jpeg", 10, expected = 4))
        assertEquals(3L, MmsRestoreMatcher.digestPart("abc".byteInputStream(), "image/jpeg", 3)?.bytes)
    }
    @Test fun metadataEvidenceRecordsAnAmbiguousNativeMatch() {
        val copies = MmsRestoreMatcher.Copies()
        val exact = content()
        copies.add(7L, exact)
        copies.add(8L, exact)
        assertEquals(MmsRestoreMatcher.Match(7L, false), copies.takeMatch(exact))
        assertEquals(MmsRestoreMatcher.Match(8L, true), copies.takeMatch(exact))
    }
}
