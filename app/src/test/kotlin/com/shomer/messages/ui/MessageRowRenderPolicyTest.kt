package com.shomer.messages.ui

import com.shomer.messages.data.MessageEntity
import com.shomer.messages.data.MsgStatus
import com.shomer.messages.data.PartEntity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MessageRowRenderPolicyTest {
    private val message = MessageEntity(id = 11, convoId = 2, address = "fixture",
        body = "test text", date = 100L, isMine = true, status = MsgStatus.SENT)
    private val part = PartEntity(id = 4, messageId = 11, mimeType = "image/png",
        filePath = "old-test-file", fileName = "picture", size = 1234)
    private val row = MessageRow(message, listOf(part), emptyList(), "Test contact")

    @Test fun replacementOrMetadataChangeWithSamePartCountNeedsFullBind() {
        val replacement = row.copy(parts = listOf(part.copy(filePath = "new-test-file")))
        val dimensions = row.copy(parts = listOf(part.copy(width = 20, height = 10)))
        val name = row.copy(senderName = "Renamed test contact")
        for (updated in listOf(replacement, dimensions, name)) {
            assertFalse(row == updated)
            assertFalse(messageRowMetaOnly(row, updated))
        }
    }

    @Test fun recipientStatusAndTimeCanStillUpdateWithoutFlashingTheBubble() {
        val updated = row.copy(msg = message.copy(recipientStatuses = "fixture=5", date = 200L))
        assertTrue(messageRowMetaOnly(row, updated))
        assertFalse(messageRowMetaOnly(row, row))
    }

    @Test fun nonrenderedReceiptAndReadTokensDoNotRebindWhilePrivacyAndTransferStillDo() {
        val receipt = row.copy(msg = message.copy(read = !message.read, dispatchToken = "fixture-token",
            deliveryDebug = "fixture-receipt", elementsExtracted = !message.elementsExtracted,
            incomingNoticeClaimed = !message.incomingNoticeClaimed))
        assertTrue(messageRowMetaOnly(row, receipt))
        assertFalse(messageRowMetaOnly(row, row.copy(msg = message.copy(mmsTransferState = 1))))
        assertFalse(messageRowMetaOnly(row, row.copy(msg = message.copy(filterCode = "fixture-code"))))
        assertFalse(messageRowMetaOnly(row, row.copy(msg = message.copy(policyRevoked = !message.policyRevoked))))
    }

    @Test fun emptyMmsStatusAndIncompleteNoticeRequireFullBind() {
        val empty = row.copy(msg = message.copy(body = "", isMms = true), parts = emptyList())
        assertFalse(messageRowMetaOnly(empty, empty.copy(msg = empty.msg.copy(status = MsgStatus.FAILED))))
        assertFalse(messageRowMetaOnly(row, row.copy(msg = message.copy(mmsIncomplete = true))))
    }

    @Test fun cachedDimensionsBelongToExactSourceAndStayBounded() {
        val cache = ThumbnailSizes(maximum = 2)
        val original = ThumbnailSource.of(part)
        val replacement = ThumbnailSource.of(part.copy(filePath = "replacement"))
        val third = ThumbnailSource.of(part.copy(size = 222))
        assertFalse(cache.remember(original, -1 to 0))
        assertTrue(cache.remember(original, 10 to 20))
        assertNull(cache[replacement])
        assertTrue(cache.remember(replacement, 20 to 10))
        assertFalse(cache.remember(replacement, 40 to 40))
        assertEquals(20 to 10, cache[replacement])
        assertTrue(cache.remember(third, 30 to 30))
        assertNull(cache[original])
        assertEquals(20 to 10, cache[replacement])
    }
}
