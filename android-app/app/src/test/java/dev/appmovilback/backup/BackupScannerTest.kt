package dev.appmovilback.backup

import java.io.ByteArrayInputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class BackupScannerTest {
    @get:Rule val folder = TemporaryFolder()
    private val cache get() = File(folder.root, "snapshots")
    private val first = "msgstore-1.db.crypt14"
    private val second = "msgstore-2.db.crypt15"
    private val abc = "abc".toByteArray()
    private val abcHash = "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad"

    private class Source(val files: MutableMap<String, ByteArray>) : BackupSourceProvider {
        var readable = true
        var sample: (SourceDocument) -> SourceMetadata? = { doc -> files[doc.id]?.let { SourceMetadata(it.size.toLong(), 1L) } }
        var stream: (SourceDocument) -> InputStream = { files.getValue(it.id).inputStream() }
        var opened = 0
        override fun checkAccess() { if (!readable) throw BackupProblem(Reason.TREE_ACCESS_LOST) }
        override fun children() = files.keys.map { SourceDocument(it, it) }
        override fun metadata(document: SourceDocument) = sample(document)
        override fun open(document: SourceDocument): InputStream { opened++; return stream(document) }
    }

    private class Journal : BackupJournal {
        val index = mutableSetOf<String>()
        val rejected = mutableSetOf<String>()
        var last: String? = null
        val names = mutableListOf<String>()
        override suspend fun detected(name: String) { names.add(name) }
        override suspend fun confirmed(hash: String) { last = hash; index.add(hash) }
        override suspend fun retain(hashes: Set<String>) { index.retainAll(hashes) }
        override suspend fun oversized() = rejected.toSet()
        override suspend fun rejectSize(hash: String) { rejected.add(hash) }
        fun known(): Set<String> = index + listOfNotNull(last)
    }

    @Test fun confirmsDistinctContentsOnceAndDetectsRotation(): Unit = runBlocking {
        val source = Source(linkedMapOf(second to abc, first to abc, "notes.tmp" to abc, "msgstore.db.crypt15" to byteArrayOf(7)))
        val journal = Journal()
        val uploaded = mutableListOf<String>()
        val scanner = BackupScanner(cache) { }
        suspend fun scan() = scanner.scan(source, journal.known(), journal, { error("small archive") }) { file, name, hash ->
            assertEquals(HashUtils.sha256(file), hash); assertArrayEquals(source.files[name], file.readBytes()); uploaded.add(hash)
        }
        assertEquals(Reason.CONFIRMED, scan()); assertEquals(2, uploaded.size); assertEquals(abcHash, uploaded.first())
        assertEquals(listOf(first, second, "msgstore.db.crypt15"), journal.names)
        assertEquals(Reason.UNCHANGED, scan()); assertEquals(2, uploaded.size)
        source.files[first] = "rotated".toByteArray()
        assertEquals(Reason.CONFIRMED, scan()); assertEquals(3, uploaded.size); assertTrue(cache.listFiles()!!.isEmpty())
    }

    @Test fun unstableSnapshotsNeverReachUpload(): Unit = runBlocking {
        val ok = SourceMetadata(3, 5)
        val cases = listOf(listOf(null), listOf(SourceMetadata(0, 5)), listOf(SourceMetadata(3, null)),
            listOf(ok, null), listOf(ok, SourceMetadata(3, 6)), listOf(ok, SourceMetadata(4, 5)),
            listOf(ok, ok, SourceMetadata(3, 6)), listOf(ok, ok, null))
        for (samples in cases) {
            val source = Source(mutableMapOf(first to abc)); val iterator = samples.iterator(); source.sample = { iterator.next() }
            var waited = false
            val result = BackupScanner(cache) { waited = true }.scan(source, emptySet(), Journal(), {}) { _, _, _ -> error("unstable upload") }
            assertEquals(Reason.UNSTABLE, result); assertEquals(samples.size > 1, waited)
            assertEquals(if (samples.size == 3) 1 else 0, source.opened); assertTrue(cache.listFiles()!!.isEmpty())
        }
        for (content in listOf(byteArrayOf(1), byteArrayOf(1, 2, 3, 4))) {
            val source = Source(mutableMapOf(first to abc)); source.stream = { content.inputStream() }
            assertEquals(Reason.UNSTABLE, BackupScanner(cache) {}.scan(source, emptySet(), Journal(), {}) { _, _, _ -> error("wrong byte count") })
            assertTrue(cache.listFiles()!!.isEmpty())
        }
        assertEquals(Reason.EMPTY, BackupScanner(cache) {}.scan(Source(mutableMapOf()), emptySet(), Journal(), {}) { _, _, _ -> error("empty") })
    }

    @Test fun lostReceiptKeepsPreviousConfirmationAndCancellationCleansUp(): Unit = runBlocking {
        val source = Source(mutableMapOf(first to abc, second to byteArrayOf(42)))
        val journal = Journal(); val scanner = BackupScanner(cache) {}
        assertTrue(cache.mkdirs()); val orphan = File(cache, "snapshot-old.part").apply { writeText("fixture") }
        scanner.recover(); assertFalse(orphan.exists())
        try {
            scanner.scan(source, emptySet(), journal, {}) { _, name, _ -> if (name == second) throw IOException("no receipt") }
            fail("Missing failure")
        } catch (_: IOException) { assertEquals(abcHash, journal.last); assertEquals(setOf(abcHash), journal.index) }
        assertTrue(cache.listFiles()!!.isEmpty())
        try {
            scanner.scan(source, journal.known(), journal, {}) { _, name, _ -> assertEquals(second, name); throw CancellationException() }
            fail("Missing cancellation")
        } catch (_: CancellationException) { assertTrue(cache.listFiles()!!.isEmpty()); assertEquals(abcHash, journal.last) }
    }

    @Test fun rejectedSizeIsNotAConfirmationAndDoesNotStarveOtherFiles(): Unit = runBlocking {
        val source = Source(mutableMapOf(first to abc, second to byteArrayOf(42)))
        val journal = Journal(); var sends = 0
        suspend fun scan() = BackupScanner(cache) {}.scan(source, journal.known(), journal, {}) { _, name, _ ->
            sends++
            if (name == first) throw BackupProblem(Reason.REJECTED, payloadTooLarge = true)
        }
        assertEquals(Reason.REJECTED, scan()); assertEquals(2, sends)
        assertEquals(setOf(abcHash), journal.rejected); assertFalse(abcHash in journal.known()); assertNotNull(journal.last)
        assertEquals(Reason.REJECTED, scan()); assertEquals(2, sends); assertTrue(cache.listFiles()!!.isEmpty())
    }

    @Test fun revocationDuringReadIsNotAnEmptyDirectory(): Unit = runBlocking {
        val source = Source(mutableMapOf(first to abc)); val journal = Journal()
        source.stream = { source.readable = false; abc.inputStream() }
        try {
            BackupScanner(cache) {}.scan(source, emptySet(), journal, {}) { _, _, _ -> error("revoked upload") }
            fail("Revocation lost")
        } catch (problem: BackupProblem) { assertEquals(Reason.TREE_ACCESS_LOST, problem.reason) }
        assertNull(journal.last); assertTrue(cache.listFiles()!!.isEmpty())
    }

    @Test fun foregroundBeforeOpeningAndExactLimits(): Unit = runBlocking {
        for (size in listOf(50_000_000L, 50_000_001L, 8_589_934_593L)) {
            val source = Source(mutableMapOf(first to abc)); source.sample = { SourceMetadata(size, 10) }
            var requested = false
            try {
                val result = BackupScanner(cache) {}.scan(source, emptySet(), Journal(), {
                    requested = true; assertEquals(0, source.opened); throw BackupProblem(Reason.FGS_RESTRICTED)
                }) { _, _, _ -> error("invalid upload") }
                assertEquals(if (size > BackupPolicy.MAX_BYTES) Reason.REJECTED else Reason.UNSTABLE, result)
            } catch (problem: BackupProblem) { assertEquals(Reason.FGS_RESTRICTED, problem.reason) }
            assertEquals(size == 50_000_001L, requested); assertTrue(cache.listFiles()!!.isEmpty())
        }
    }

    @Test fun boundedBufferAndTransportNames() {
        val file = folder.newFile(); val payload = ByteArray(150_000) { (it % 127).toByte() }
        val input = object : ByteArrayInputStream(payload) {
            override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
                assertTrue(length in 1..65_536); return super.read(buffer, offset, length)
            }
        }
        file.outputStream().use { assertEquals(payload.size.toLong(), HashUtils.copy(input, it, payload.size.toLong())) }
        assertArrayEquals(payload, file.readBytes())
        assertEquals("msgstore%20d%C3%ADa%25%2A.db.crypt15", BackupPolicy.wireName("msgstore día%*.db.crypt15"))
        for (name in listOf("msgstore/one.crypt15", "msgstore\\two.crypt14", "msgstore" + "x".repeat(160) + ".crypt15")) {
            assertThrows(BackupProblem::class.java) { BackupPolicy.wireName(name) }
        }
    }
}