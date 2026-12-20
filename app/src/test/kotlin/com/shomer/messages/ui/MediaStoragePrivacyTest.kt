package com.shomer.messages.ui

import com.shomer.messages.util.ContactSharePolicy
import java.io.ByteArrayInputStream
import java.io.File
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import org.junit.Assert.*
import org.junit.Test

class MediaStoragePrivacyTest {
    @Test fun simultaneousPublishesKeepBothIntactAndRetainExistingFile() {
        val dir = kotlin.io.path.createTempDirectory("export-test-").toFile()
        val pool = Executors.newFixedThreadPool(2)
        try {
            File(dir, "card.vcf").writeText("original")
            val ready = CountDownLatch(2)
            val release = CountDownLatch(1)
            val tasks = listOf("first derivative", "second derivative").map { text ->
                pool.submit<File> {
                    val target = AtomicPublicFile.open(dir)
                    try {
                        target.out.use { it.write(text.toByteArray()) }
                        ready.countDown()
                        check(release.await(10, TimeUnit.SECONDS))
                        target.publish("card.vcf")
                    } finally { target.discard() }
                }
            }
            assertTrue(ready.await(5, TimeUnit.SECONDS))
            assertEquals(listOf("card.vcf"), dir.listFiles()!!.filterNot { it.isHidden }.map { it.name })
            release.countDown()
            val published = tasks.map { it.get(10, TimeUnit.SECONDS) }
            assertEquals(2, published.map(File::getName).distinct().size)
            assertEquals(setOf("first derivative", "second derivative"), published.map { it.readText() }.toSet())
            assertEquals("original", File(dir, "card.vcf").readText())
            assertFalse(dir.listFiles()!!.any { it.name.endsWith(".pending") })
        } finally { pool.shutdownNow(); dir.deleteRecursively() }
    }

    @Test fun discardNeverPublishesStagedBytes() {
        val dir = kotlin.io.path.createTempDirectory("export-test-").toFile()
        try {
            val target = AtomicPublicFile.open(dir)
            target.out.write(byteArrayOf(1, 2))
            try {
                target.publish("unclosed")
                fail("publish accepted unclosed stream")
            } catch (_: IOException) { }
            target.discard()
            assertTrue(dir.list().isNullOrEmpty())
            assertEquals("file", AtomicPublicFile.safeName(".."))
            assertFalse(AtomicPublicFile.safeName("a/../b\n").contains('/'))
        } finally { dir.deleteRecursively() }
    }

    @Test fun thumbnailChecksHeaderAndCapsDecodingDimensions() {
        assertEquals(null, VCardPreviewPolicy.imageSample(32000, 20, 48))
        assertEquals(null, VCardPreviewPolicy.imageSample(4096, 4096, 48))
        assertEquals(null, VCardPreviewPolicy.imageSample(0, 160, 48))
        assertEquals(1, VCardPreviewPolicy.imageSample(90, 80, 48))
        assertEquals(32, VCardPreviewPolicy.imageSample(3072, 2048, 48))
    }

    @Test fun vcardReadsAtMostFixedBudgetAndExactByteKeysDiffer() {
        val input = ByteArrayInputStream(ByteArray(240_000))
        assertEquals(null, VCardPreviewPolicy.readBounded(input))
        assertEquals(119_999, input.available())
        val a = byteArrayOf(1, 2, 3)
        val b = byteArrayOf(1, 2, 4)
        assertArrayEquals(a, VCardPreviewPolicy.readBounded(ByteArrayInputStream(a)))
        assertFalse(VCardPreviewPolicy.digest(a).contentEquals(VCardPreviewPolicy.digest(b)))
        assertEquals("TEL", VCardPreviewPolicy.property("item1.TEL;TYPE=CELL:+123"))
        assertEquals("FNX", VCardPreviewPolicy.property("FNX:No"))
    }

    @Test fun basicShareNeverAddsOtherContactFieldsNorNewlineProperties() {
        val name = "Name\r\nNOTE:private"
        val card = ContactSharePolicy.basicCard(name, "CELL", "+123")
        assertTrue(card.contains("FN:Name\\nNOTE:private"))
        assertFalse(card.contains("\r\nNOTE:"))
        assertEquals(listOf("TEL;CELL:+123"),
            card.lineSequence().filter { it.startsWith("TEL;") }.toList())
        assertFalse(ContactSharePolicy.basicCard(name, null, null).contains("TEL;"))
    }
}
