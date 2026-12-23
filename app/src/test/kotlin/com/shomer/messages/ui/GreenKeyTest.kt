package com.shomer.messages.ui

import com.shomer.messages.data.MessageEntity
import com.shomer.messages.data.MsgStatus
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class GreenKeyTest {
    private val received = MessageRow(
        MessageEntity(id = 1, convoId = 2, address = "+1 (202) 555-0107", body = "hi", date = 1L,
            isMine = false, status = MsgStatus.SENT), emptyList(), emptyList(), "Sender")
    private val mine = received.copy(msg = received.msg.copy(id = 2, isMine = true))
    private val system = received.copy(msg = received.msg.copy(id = 3, address = MessageRow.SYSTEM_ADDRESS))

    private fun source(path: String) = listOf(File("src/main/$path"), File("app/src/main/$path"))
        .first { it.isFile }.readText()

    @Test fun textBoxSends() {
        assertEquals(GreenKeyPolicy.Action.Send, GreenKeyPolicy.inChat(true, null))
        assertEquals(GreenKeyPolicy.Action.Send, GreenKeyPolicy.inChat(true, received))
    }

    @Test fun receivedBubbleCallsItsSender() {
        assertEquals(GreenKeyPolicy.Action.Call("+1 (202) 555-0107"), GreenKeyPolicy.inChat(false, received))
    }

    @Test fun ownBubbleSystemLineOrNothingFocusedDoesNothing() {
        assertEquals(GreenKeyPolicy.Action.None, GreenKeyPolicy.inChat(false, mine))
        assertEquals(GreenKeyPolicy.Action.None, GreenKeyPolicy.inChat(false, system))
        assertEquals(GreenKeyPolicy.Action.None, GreenKeyPolicy.inChat(false, null))
    }

    @Test fun onlyPhoneNumbersAreCalled() {
        for (address in listOf("AMAZON", "a@example.org", "", " ", "*123#", "#31#2025550107", "2025+550107", "Unknown")) {
            assertNull(address, GreenKeyPolicy.callableNumber(address))
            assertEquals(GreenKeyPolicy.Action.None,
                GreenKeyPolicy.inChat(false, received.copy(msg = received.msg.copy(address = address))))
        }
        assertEquals("2025550107", GreenKeyPolicy.callableNumber(" 2025550107 "))
        assertEquals("12345", GreenKeyPolicy.callableNumber("12345"))
    }

    @Test fun everyScreenAndPopUpTakesTheKeyAndNothingOpensADialer() {
        val key = source("kotlin/com/shomer/messages/ui/GreenKey.kt")
        assertTrue(key.contains("telecom.placeCall(Uri.fromParts(\"tel\", number, null), Bundle())"))
        assertTrue(key.contains("Manifest.permission.CALL_PHONE) != PackageManager.PERMISSION_GRANTED) return false"))
        assertFalse(key.contains("ACTION_DIAL"))
        assertFalse(key.contains("startActivity"))
        val guard = key.substringAfter("override fun dispatchKeyEvent(event: KeyEvent): Boolean {").substringBefore("}")
        assertTrue(guard.contains("if (!isGreen(event)) return inner.dispatchKeyEvent(event)"))
        assertTrue(guard.contains("return true"))

        val base = source("kotlin/com/shomer/messages/ui/Base.kt")
        val onCreate = base.substringAfter("TclMenuBar.beforeContent(this)")
        assertTrue(onCreate.indexOf("super.onCreate(savedInstanceState)") < onCreate.indexOf("GreenKey.install(window) { onGreenKey() }"))
        assertTrue(base.contains("protected open fun onGreenKey() {}"))
        assertTrue(source("kotlin/com/shomer/messages/ui/DsmsAlert.kt")
            .substringAfter("fun hook(d: Dialog) {").trimStart().startsWith("GreenKey.guard(d)"))
        assertTrue(source("kotlin/com/shomer/messages/ui/FullScreenPanel.kt").contains(".also(GreenKey::guard)"))

        for (path in listOf("ui/MainActivity.kt", "ui/ThreadActivity.kt", "ui/ComposeActivity.kt")) {
            assertFalse(path, source("kotlin/com/shomer/messages/$path").contains("KEYCODE_CALL"))
        }
        // pop-ups not built by DsmsAlertBuilder use the guarded builders
        val ui = listOf(File("src/main/kotlin"), File("app/src/main/kotlin")).first { it.isDirectory }
        val raw = ui.walk().filter { it.isFile && it.name.endsWith(".kt") }
            .filter { Regex("""(?<![A-Za-z.])AlertDialog\.Builder\(""").containsMatchIn(it.readText()) }
            .map { it.name }.toList()
        assertEquals(emptyList<String>(), raw)
    }

    @Test fun chatsSendFromTheBoxAndCallOnlyFromAReceivedBubble() {
        val thread = source("kotlin/com/shomer/messages/ui/ThreadActivity.kt").substringAfter("override fun onGreenKey()")
            .substringBefore("\n    }\n")
        assertTrue(thread.contains("composeMode && binding.composeInput.hasFocus()"))
        assertTrue(thread.contains("GreenKeyPolicy.Action.Send -> send()"))
        assertTrue(thread.contains("is GreenKeyPolicy.Action.Call -> GreenKey.call(this, action.number)"))
        val compose = source("kotlin/com/shomer/messages/ui/ComposeActivity.kt").substringAfter("override fun onGreenKey()")
            .substringBefore("\n    }\n")
        assertTrue(compose.contains("binding.bodyInput.hasFocus()"))
        assertTrue(compose.contains("start()"))
        assertTrue(source("AndroidManifest.xml").contains("<uses-permission android:name=\"android.permission.CALL_PHONE\" />"))
    }
}
