package com.shomer.messages.ui

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PickerPermissionsTest {
    @Test fun activityRecreationDoesNotTransferOldContinuation() {
        val store = PickerPermissions<Any, String>()
        val original = Any()
        val recreated = Any()
        assertTrue(store.begin(original, 73, "original picker"))
        store.clear(original)
        assertNull(store.take(recreated, 73))
        assertTrue(store.begin(recreated, 73, "new picker"))
        assertNull(store.take(original, 73))
        assertEquals("new picker", store.take(recreated, 73))
    }

    @Test fun resultCodeBelongsToExactlyOnePendingActivityAndRequest() {
        val store = PickerPermissions<Any, String>()
        val photo = Any()
        val contact = Any()
        assertTrue(store.begin(photo, 73, "photo"))
        assertTrue(store.begin(contact, 74, "contact"))
        assertFalse(store.begin(photo, 74, "another request while busy"))
        assertNull(store.take(photo, 74))
        assertNull(store.take(contact, 73))
        assertEquals("contact", store.take(contact, 74))
        assertEquals("photo", store.take(photo, 73))
        assertNull(store.take(photo, 73))
    }

    @Test fun emptyAudioDialogHasRecordAndCancelWithoutHiddenList() {
        val path = "src/main/kotlin/com/shomer/messages/ui/InAppPickers.kt"
        val file = sequenceOf(File(path), File("app/$path")).first(File::isFile)
        val empty = file.readText().substringAfter("if (labels.isEmpty()) {").substringBefore("} else {")
        assertTrue(empty.contains("setMessage(R.string.no_audio_found)"))
        assertTrue(empty.contains("setPositiveButton(R.string.attach_menu_record)"))
        assertTrue(empty.contains("setNegativeButton(android.R.string.cancel"))
        assertFalse(empty.contains("setItems"))
    }
}
