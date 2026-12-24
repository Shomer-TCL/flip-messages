package com.shomer.messages.ui

import java.io.File
import javax.xml.parsers.DocumentBuilderFactory
import org.junit.Assert.*
import org.junit.Test
import org.w3c.dom.Element

/** OK in the message box reaches hold-to-record before the keyboard; a short press then goes on to the keyboard. */
class OkHoldPreImeWiringTest {
    private fun main(path: String): File =
        listOf(File("src/main/$path"), File("app/src/main/$path")).first { it.isFile }

    private fun tagOf(layout: String, id: String): String {
        val xml = DocumentBuilderFactory.newInstance().apply {
            setFeature("http://apache.org/xml/features/disallow-doctype-decl", true)
        }.newDocumentBuilder().parse(main("res/layout/$layout"))
        val views = xml.getElementsByTagName("*")
        return (0 until views.length).map { views.item(it) as Element }
            .single { it.getAttribute("android:id") == "@+id/$id" }.tagName
    }

    @Test fun bothMessageBoxesTakeOkBeforeTheKeyboard() {
        assertEquals("com.shomer.messages.ui.OkHoldEditText", tagOf("activity_thread.xml", "composeInput"))
        assertEquals("com.shomer.messages.ui.OkHoldEditText", tagOf("activity_compose.xml", "bodyInput"))
        val box = main("kotlin/com/shomer/messages/ui/OkHoldEditText.kt").readText()
        assertTrue(box.contains("override fun dispatchKeyEventPreIme(event: KeyEvent): Boolean"))
        assertTrue(box.contains("preImeKeyHandler?.invoke(event) == true"))
    }

    @Test fun bothActivitiesRouteClaimedOkToTheirOwnDispatch() {
        val thread = main("kotlin/com/shomer/messages/ui/ThreadActivity.kt").readText()
        assertTrue(thread.contains("binding.composeInput.preImeKeyHandler = { e ->"))
        assertTrue(thread.contains("holdToRecord.claimPreIme(e) && (dispatchKeyEvent(e) || true)"))
        val compose = main("kotlin/com/shomer/messages/ui/ComposeActivity.kt").readText()
        assertTrue(compose.contains("binding.bodyInput.preImeKeyHandler = { e ->"))
        assertTrue(compose.contains("!admissionHeld && holdToRecord.claimPreIme(e) && (dispatchKeyEvent(e) || true)"))
    }

    @Test fun onlyTheCenterKeyIsClaimedAndOnlyAShortPressGoesOnToTheKeyboard() {
        val hold = main("kotlin/com/shomer/messages/ui/HoldToRecord.kt").readText()
        val claim = hold.substringAfter("fun claimPreIme(event: KeyEvent): Boolean {").substringBefore("\n    }\n")
        assertTrue(claim.contains("if (event.keyCode != KeyEvent.KEYCODE_DPAD_CENTER) return false"))
        // nothing is taken or typed before it is known whether this is a hold
        assertFalse(claim.contains("acceptComposingWord"))
        assertTrue(claim.contains("replays.owns(event.deviceId, event.downTime)"))
        val released = hold.substringAfter("when (release) {").substringBefore("return true")
        assertTrue(released.substringAfter("Release.TAP ->").substringBefore("Release.ATTACH").contains("giveToKeyboard()"))
        assertFalse(released.substringAfter("Release.ATTACH ->").contains("giveToKeyboard()"))
    }
}
