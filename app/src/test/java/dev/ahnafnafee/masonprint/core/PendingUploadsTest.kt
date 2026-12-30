package dev.ahnafnafee.masonprint.core

import android.os.ParcelFileDescriptor
import java.io.ByteArrayInputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class PendingUploadsTest {

    @get:Rule val folder = TemporaryFolder()

    private class Documents(private val declaresSize: Boolean = true) : DocumentAccess {
        val bytes = mutableMapOf<String, ByteArray>()
        val granted = mutableSetOf<String>()
        var stream: (ByteArray) -> InputStream = { ByteArrayInputStream(it) }

        override fun describe(uri: String): DocumentAccess.Info? = bytes[uri]?.let {
            val size = if (declaresSize) it.size.toLong() else -1L
            DocumentAccess.Info(uri.substringAfterLast('/'), "application/pdf", size)
        }
        override fun open(uri: String): InputStream = stream(bytes.getValue(uri))
        override fun openDescriptor(uri: String): ParcelFileDescriptor = throw IOException("not on the JVM")
        override fun persistGrant(uri: String): Boolean {
            granted += uri
            return true
        }
        override fun releaseGrant(uri: String) { granted.remove(uri) }
    }

    private var clock = 1_000_000_000L
    private val limits = PendingLimits(
        maxItems = 3, maxFileBytes = 100, maxTotalBytes = 150, maxAgeMs = 1_000, freeSpaceMarginBytes = 0,
    )

    private fun queue(documents: Documents): PendingUploads =
        PendingUploads({ File(folder.root, "pending") }, documents, Dispatchers.IO, limits, { clock })

    /** Document copies on disk, without the index. */
    private fun copies(): List<File> =
        File(folder.root, "pending").listFiles().orEmpty().filter { !it.name.startsWith("index.json") }

    @Test fun `a share is copied and survives a new process`() = runBlocking<Unit> {
        val documents = Documents().apply { bytes["content://a/one.pdf"] = ByteArray(40) { 7 } }
        val result = queue(documents).addAddresses(listOf("content://a/one.pdf"), fromPicker = false)
        assertEquals(1, result.added)
        assertTrue(result.failed.isEmpty())

        val reopened = queue(documents)
        assertTrue(reopened.items.value.isEmpty())
        reopened.restore()
        val item = reopened.items.value.single()
        assertEquals("one.pdf", item.name)
        assertEquals(40L, item.sizeBytes)
        assertEquals(40, copies().single().readBytes().size)
        assertEquals(listOf("one.pdf"), reopened.sources().map { it.fileName })
    }

    @Test fun `a handed over document is not offered again unless asked for by id`() = runBlocking<Unit> {
        val documents = Documents().apply { bytes["content://a/one.pdf"] = ByteArray(10) }
        val pending = queue(documents)
        pending.addAddresses(listOf("content://a/one.pdf"), fromPicker = false)
        val id = pending.fresh.single().id
        pending.markHandedOver(listOf(id))
        assertTrue(pending.sources().isEmpty())
        assertEquals(1, pending.sources(listOf(id)).size)

        val reopened = queue(documents)
        reopened.restore()
        assertTrue(reopened.items.value.single().handedOver)
        reopened.remove(listOf(id))
        assertTrue(reopened.items.value.isEmpty())
        assertTrue(copies().isEmpty())
    }

    @Test fun `an oversize share of unknown length leaves no partial copy`() = runBlocking<Unit> {
        val documents = Documents(declaresSize = false).apply { bytes["content://a/big.pdf"] = ByteArray(101) }
        val pending = queue(documents)
        val result = pending.addAddresses(listOf("content://a/big.pdf"), fromPicker = false)
        assertEquals(0, result.added)
        assertEquals(listOf("big.pdf"), result.failed)
        assertTrue(copies().isEmpty())
    }

    @Test fun `a read that fails partway leaves no partial copy and keeps the others`() = runBlocking<Unit> {
        val documents = Documents().apply {
            bytes["content://a/bad.pdf"] = ByteArray(20)
            bytes["content://a/good.pdf"] = ByteArray(30)
            stream = { data ->
                if (data.size == 30) ByteArrayInputStream(data) else object : InputStream() {
                    private var reads = 0
                    override fun read(): Int = if (reads++ < 5) 1 else throw SecurityException("grant revoked")
                    override fun read(b: ByteArray, off: Int, len: Int): Int {
                        b[off] = read().toByte()
                        return 1
                    }
                }
            }
        }
        val pending = queue(documents)
        val result = pending.addAddresses(listOf("content://a/bad.pdf", "content://a/good.pdf"), fromPicker = false)
        assertEquals(listOf("bad.pdf"), result.failed)
        assertEquals(listOf("good.pdf"), pending.items.value.map { it.name })
        assertEquals(1, copies().size)
    }

    @Test fun `count and total bytes are bounded`() = runBlocking<Unit> {
        val names = (1..5).map { "content://a/$it.pdf" }
        val small = Documents().apply { names.forEach { bytes[it] = ByteArray(1) } }
        val byCount = queue(small)
        assertEquals(2, byCount.addAddresses(names, fromPicker = false).failed.size)
        assertEquals(3, byCount.items.value.size)
        byCount.clear()

        val large = Documents().apply { names.forEach { bytes[it] = ByteArray(80) } }
        val byBytes = queue(large)
        assertEquals(1, byBytes.addAddresses(names, fromPicker = false).added)
        assertEquals(80L, byBytes.items.value.copiedBytes())
    }

    @Test fun `picker documents stay references and the same one is not queued twice`() = runBlocking<Unit> {
        val documents = Documents().apply { bytes["content://a/one.pdf"] = ByteArray(10) }
        val pending = queue(documents)
        pending.addAddresses(listOf("content://a/one.pdf"), fromPicker = true)
        val again = pending.addAddresses(listOf("content://a/one.pdf"), fromPicker = true)
        assertEquals(0, again.added)
        assertTrue(again.failed.isEmpty())
        assertEquals("content://a/one.pdf", pending.items.value.single().uri)
        assertTrue(copies().isEmpty())

        pending.remove(pending.items.value.map { it.id })
        assertTrue(documents.granted.isEmpty())
    }

    @Test fun `old documents expire with their copies`() = runBlocking<Unit> {
        val documents = Documents().apply { bytes["content://a/one.pdf"] = ByteArray(10) }
        queue(documents).addAddresses(listOf("content://a/one.pdf"), fromPicker = false)
        clock += limits.maxAgeMs + 1
        val reopened = queue(documents)
        reopened.restore()
        assertTrue(reopened.items.value.isEmpty())
        assertTrue(copies().isEmpty())
    }

    @Test fun `leftovers the index does not know are deleted`() = runBlocking<Unit> {
        val dir = File(folder.root, "pending").apply { mkdirs() }
        val orphan = File(dir, "half-copied").apply { writeText("partial") }
        queue(Documents()).restore()
        assertFalse(orphan.exists())
    }

    @Test fun `sign-out during a copy does not wait for it and nothing is kept`() = runBlocking<Unit> {
        val documents = Documents().apply {
            bytes["content://a/one.pdf"] = ByteArray(10)
            bytes["content://a/two.pdf"] = ByteArray(10)
        }
        val pending = queue(documents)
        documents.stream = { data ->
            object : ByteArrayInputStream(data) {
                override fun read(b: ByteArray, off: Int, len: Int): Int {
                    runBlocking { pending.clear() }
                    return super.read(b, off, len)
                }
            }
        }
        val result = pending.addAddresses(listOf("content://a/one.pdf", "content://a/two.pdf"), fromPicker = false)
        assertEquals(0, result.added)
        assertTrue(pending.items.value.isEmpty())
        assertTrue(copies().isEmpty())
    }
}
