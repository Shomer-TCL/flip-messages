package com.shomer.messages.util

import org.junit.Assert.*
import org.junit.Test

class ChatFilterLockTest {
    private fun hex(b: ByteArray) = b.joinToString("") { "%02x".format(it.toInt() and 0xff) }

    @Test fun hashIsTheStandardOneAndDependsOnSaltAndPassword() {
        // The published test values of PBKDF2 with HMAC-SHA256.
        assertEquals("120fb6cffcf8b32c43e7225256c4f837a86548c92ccc35480805987cb70be17b",
            hex(ChatFilterLock.hash("password".toCharArray(), "salt".toByteArray(), 1, "PBKDF2WithHmacSHA256")))
        assertEquals("c5e478d59288c841aa530db6845c4c8d962893a001ce4e11a4963873aa98134a",
            hex(ChatFilterLock.hash("password".toCharArray(), "salt".toByteArray(), 4096, "PBKDF2WithHmacSHA256")))
        val one = hex(ChatFilterLock.hash("2580".toCharArray(), "a".toByteArray(), 10, "PBKDF2WithHmacSHA256"))
        assertNotEquals(one, hex(ChatFilterLock.hash("2580".toCharArray(), "b".toByteArray(), 10, "PBKDF2WithHmacSHA256")))
        assertNotEquals(one, hex(ChatFilterLock.hash("2581".toCharArray(), "a".toByteArray(), 10, "PBKDF2WithHmacSHA256")))
    }

    @Test fun waitsStartAfterFiveWrongTriesAndGrowToFifteenMinutes() {
        for (fails in 0..4) assertEquals(0L, ChatFilterLock.waitAfter(fails))
        assertEquals(listOf(30L, 60L, 120L, 300L, 900L, 900L), (5..10).map { ChatFilterLock.waitAfter(it) / 1000 })
        assertEquals(900_000L, ChatFilterLock.waitAfter(Int.MAX_VALUE))
    }

    @Test fun aRestartOfThePhoneDoesNotShortenTheWait() {
        assertEquals(20_000L, ChatFilterLock.waitLeft(30_000, 1_000, sameBoot = true, now = 11_000))
        assertEquals(0L, ChatFilterLock.waitLeft(30_000, 1_000, sameBoot = true, now = 31_000))
        assertEquals(0L, ChatFilterLock.waitLeft(30_000, 1_000, sameBoot = true, now = 99_000))
        assertEquals(30_000L, ChatFilterLock.waitLeft(30_000, 1_000, sameBoot = false, now = 99_000))
        assertEquals(30_000L, ChatFilterLock.waitLeft(30_000, 50_000, sameBoot = true, now = 2_000))
        assertEquals(0L, ChatFilterLock.waitLeft(0, 0, sameBoot = false, now = 5))
    }
}
