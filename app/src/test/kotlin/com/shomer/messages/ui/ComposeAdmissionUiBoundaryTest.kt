package com.shomer.messages.ui

import com.shomer.messages.ui.ComposeAdmissionJournal.*
import java.io.File
import org.junit.Assert.*
import org.junit.Test

class ComposeAdmissionUiBoundaryTest {
    @Test fun overlappingRecreationCannotStartAnotherWorkerAndOldFinishCannotRemoveNewOwner() {
        val owner = Owner(Kind.DRAFT, generation = 1_000_001)
        ComposeAdmissionInProcess.start(owner, "old")
        try {
            assertFalse(ComposeAdmissionInProcess.start(owner, "replacement"))
            assertEquals("old", ComposeAdmissionInProcess.running.value[owner])
            ComposeAdmissionInProcess.finish(owner, "old")
            assertTrue(ComposeAdmissionInProcess.start(owner, "replacement"))
            ComposeAdmissionInProcess.finish(owner, "old")
            assertEquals("replacement", ComposeAdmissionInProcess.running.value[owner])
        } finally {
            ComposeAdmissionInProcess.finish(owner, "old")
            ComposeAdmissionInProcess.finish(owner, "replacement")
        }
    }

    @Test fun coldRecoveryPrecedesConsumptionOfOriginalPrivateCheckpoints() {
        val compose = source("ui/ComposeActivity.kt")
        assertTrue(compose.indexOf("restoreAdmission(recovering ?:") in
            0 until compose.indexOf("ExternalShareSnapshot.readOwned("))
        assertTrue(compose.indexOf("restoreAdmission(recovering ?:") in
            0 until compose.indexOf("ForwardHandoff.open("))
        val save = compose.substringAfter("override fun onSaveInstanceState(")
        val admittedBundle = save.substringAfter("if (admissionHeld &&").substringBefore("super.onSaveInstanceState(")
        assertFalse(admittedBundle.contains("pendingAttachments"))
        assertFalse(admittedBundle.contains("bodyInput.text"))
        assertTrue(admittedBundle.contains("ADMISSION_TOKEN"))
    }

    @Test fun workerForEveryPayloadUsesOneQueueSeamNotUiLifecycleOrLegacySends() {
        val compose = source("ui/ComposeActivity.kt")
        val worker = compose.substringAfter("private fun startComposeAdmission(").substringBefore("private fun start()")
        assertTrue(worker.contains("queue.scope.launch(Dispatchers.IO)"))
        assertFalse(worker.contains("lifecycleScope"))
        assertTrue(worker.indexOf("editors.prepare(") in 0 until worker.indexOf("queue.queueComposeAdmission("))
        val submit = compose.substringAfter("private fun submit(scheduleAt")
        assertTrue(submit.contains("if (hasPayload || scheduleAt != null)"))
        assertTrue(submit.contains("startComposeAdmission(owner, convo.id, overrideMode, scheduleAt"))
        assertFalse(submit.contains("repo.scheduleMessage("))
        assertFalse(submit.contains("repo.sendAttachment("))
        assertFalse(submit.contains("repo.sendText("))
    }

    @Test fun knownCleanupWorkersConsultAdmissionCustodyBeforeUnlink() {
        for ((path, function) in listOf("data/Repo.kt" to "private suspend fun cleanCompressionSources()",
            "ui/ForwardHandoff.kt" to "fun pruneLater(",
            "ui/ComposeActivity.kt" to "override fun onDestroy()")) {
            val section = source(path).substringAfter(function)
            assertTrue(path, section.contains(".ifUnownedPart("))
        }
    }

    private fun source(relative: String): String {
        val path = "src/main/kotlin/com/shomer/messages/$relative"
        return File(path).takeIf { it.isFile }?.readText() ?: File("app", path).readText()
    }
}
