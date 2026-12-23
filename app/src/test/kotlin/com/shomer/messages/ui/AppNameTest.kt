package com.shomer.messages.ui

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** The user only ever sees the name "Messages": no "Flip Messages" text and
 *  new saves go to the "Messages" folder, while old FlipMessages folders are still read. */
class AppNameTest {
    private val main = listOf(File("src/main"), File("app/src/main")).first { it.isDirectory }

    @Test fun noUserVisibleFlipMessagesName() {
        val res = File(main, "res").walkTopDown()
            .filter { it.isFile && it.extension == "xml" && it.parentFile.name.startsWith("values") }
        for (f in res) {
            val bad = f.readLines().filter {
                it.contains("Flip Messages") ||
                    (it.contains("FlipMessages") && !it.contains("name=\"no_backups_found\""))
            }
            assertTrue("${f.name}: $bad", bad.isEmpty())
        }
        val strings = File(main, "res/values/strings.xml").readText()
        assertTrue(strings.contains("<string name=\"app_name\">Messages</string>"))
        val code = File(main, "kotlin").walkTopDown().filter { it.isFile && it.extension == "kt" }
        for (f in code) {
            val text = f.readText()
            assertFalse(f.name, text.contains("\"Flip Messages"))
            if (f.name != "Saver.kt") assertFalse(f.name, Regex("\"[^\"]*FlipMessages").containsMatchIn(text))
        }
    }

    @Test fun newSavesGoToMessagesAndOldFolderIsStillRead() {
        val saver = File(main, "kotlin/com/shomer/messages/ui/Saver.kt").readText()
        assertTrue(saver.contains("const val ROOT = \"Messages\""))
        assertTrue(saver.contains("val OLD_ROOTS = listOf(\"FlipMessages\")"))
        assertTrue(saver.contains("for (root in listOf(ROOT) + OLD_ROOTS)"))
    }
}
