package com.shomer.messages.util

import com.shomer.messages.ui.BadgeIdentity
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory
import org.junit.Assert.*
import org.junit.Test
import org.w3c.dom.Element

class AutoRetryLifecycleTest {
    private fun main(path: String) =
        listOf(File("src/main/$path"), File("app/src/main/$path")).first { it.isFile }

    private fun kotlin(path: String) = main("kotlin/com/shomer/messages/$path").readText()

    @Test fun bootUnlockAndJobResumeOnlyAnExplicitlyArmedRetry() {
        val app = kotlin("App.kt")
        val appInit = app.substringAfter("internal fun startUnlocked()")
        assertTrue(app.contains("IntentFilter(Intent.ACTION_USER_UNLOCKED)"))
        assertTrue(appInit.indexOf("UserStorage.isUnlocked(this)") in 0 until appInit.indexOf("AutoRetry.sweep(this)"))
        val boot = kotlin("sms/Receivers.kt").substringAfter("class BootReceiver")
        assertTrue(boot.indexOf("UserStorage.isUnlocked(context)") in 0 until boot.indexOf("AutoRetry.sweep(context)"))
        val worker = kotlin("util/AutoRetry.kt")
        assertTrue(worker.contains("pendingAutomaticRetryIds()"))
        assertTrue(worker.contains(".setPersisted(true)"))
        assertFalse(worker.contains(".setRequiredNetworkType("))
        val database = kotlin("data/Db.kt")
        assertTrue(database.contains("SELECT id FROM messages WHERE status = 8 AND isMine = 1"))
        val retry = kotlin("data/Repo.kt").substringAfter("suspend fun retry(messageId: Long")
        assertTrue(retry.indexOf("automatic && m.status != MsgStatus.RETRYING") in 0 until retry.indexOf("claimRetry("))
        assertTrue(retry.indexOf("hasServiceOnSubscription(context, m.subId)") in 0 until retry.indexOf("claimRetry("))

        val doc = DocumentBuilderFactory.newInstance().apply {
            setFeature("http://apache.org/xml/features/disallow-doctype-decl", true)
        }.newDocumentBuilder().parse(main("AndroidManifest.xml"))
        val services = doc.getElementsByTagName("service")
        val job = (0 until services.length).map { services.item(it) as Element }
            .single { it.getAttribute("android:name") == ".util.AutoRetryJob" }
        assertEquals("android.permission.BIND_JOB_SERVICE", job.getAttribute("android:permission"))
        assertEquals("false", job.getAttribute("android:exported"))
    }

    @Test fun legacyApiShortCircuitsDirectBootAndRetainsSupplementaryDigits() {
        val storage = kotlin("util/UserStorage.kt")
        assertTrue(storage.contains("Build.VERSION.SDK_INT < 24 ||"))
        val sim = kotlin("ui/SimMessageReader.kt")
        assertTrue(sim.indexOf("Build.VERSION.SDK_INT >= 29") in 0 until sim.indexOf("subscription.cardId"))
        assertTrue(sim.indexOf("Build.VERSION.SDK_INT < 24") in 0 until sim.indexOf("getDefaultSmsSubscriptionId"))
        val digit = String(Character.toChars(0x1D7D8))
        assertEquals("9$digit", BadgeIdentity.monogram("", emptyList(), "234-9$digit", false))
    }
}
