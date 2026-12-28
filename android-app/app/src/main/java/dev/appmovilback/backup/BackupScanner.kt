package dev.appmovilback.backup

import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
import java.io.InputStream
import java.net.URLEncoder
import kotlinx.coroutines.delay
import kotlinx.coroutines.runInterruptible

internal data class SourceDocument(val id: String, val name: String)
internal data class SourceMetadata(val size: Long?, val modified: Long?)

internal interface BackupSourceProvider {
    fun checkAccess()
    fun children(): List<SourceDocument>
    fun metadata(document: SourceDocument): SourceMetadata?
    fun open(document: SourceDocument): InputStream
}

internal enum class Reason(val state: String) {
    CONFIRMED("OK"), UNCHANGED("NO_CHANGES"), EMPTY("NO_CHANGES"), UNSTABLE("NO_CHANGES"),
    TREE_ACCESS_LOST("PERMISSION_REVOKED"), LOCAL_IO("UPLOAD_ERROR"), NETWORK("UPLOAD_ERROR"),
    AUTH("UPLOAD_ERROR"), INTEGRITY("UPLOAD_ERROR"), SERVER("UPLOAD_ERROR"),
    FGS_RESTRICTED("UPLOAD_ERROR"), REJECTED("UPLOAD_ERROR")
}

internal class BackupProblem(val reason: Reason, val retryable: Boolean = false, val retryAt: Long = 0L,
    val payloadTooLarge: Boolean = false) : IOException(reason.name)

internal interface BackupJournal {
    suspend fun detected(name: String)
    suspend fun confirmed(hash: String)
    suspend fun retain(hashes: Set<String>)
    suspend fun oversized(): Set<String>
    suspend fun rejectSize(hash: String)
}

internal object BackupPolicy {
    const val MAX_BYTES = 8L * 1024 * 1024 * 1024
    const val FOREGROUND_THRESHOLD = 50_000_000L
    val candidate = Regex("""^msgstore.*\.crypt(14|15)$""")

    fun wireName(name: String): String {
        if (!candidate.matches(name) || !Charsets.UTF_8.newEncoder().canEncode(name) ||
            name.toByteArray(Charsets.UTF_8).size > 160 || name.any { it == '/' || it == '\\' || it.isISOControl() }
        ) throw BackupProblem(Reason.REJECTED)
        return URLEncoder.encode(name, "UTF-8").replace("+", "%20").replace("*", "%2A")
    }
}

internal class BackupScanner(
    private val cache: File,
    private val betweenSamples: suspend () -> Unit = { delay(5_000) }
) {
    fun recover() {
        if (!cache.exists()) return
        val leftovers = cache.listFiles() ?: throw IOException("Private cache unavailable")
        for (file in leftovers) if (file.name.startsWith("snapshot-") && file.name.endsWith(".part")) discard(file)
    }

    suspend fun scan(
        source: BackupSourceProvider,
        previous: Set<String>,
        journal: BackupJournal,
        enterForeground: suspend () -> Unit,
        upload: suspend (File, String, String) -> Unit
    ): Reason {
        if (!cache.isDirectory && !cache.mkdirs()) throw IOException("Private cache unavailable")
        recover()
        source.checkAccess()
        val candidates = source.children().filter { BackupPolicy.candidate.matches(it.name) }
            .sortedWith(compareBy(SourceDocument::name, SourceDocument::id))
        val known = previous.toMutableSet()
        val oversized = journal.oversized().toMutableSet()
        val present = mutableSetOf<String>()
        var unstable = false
        var error: Reason? = null
        var sent = false

        for (document in candidates) {
            journal.detected(document.name)
            val wireName = try { BackupPolicy.wireName(document.name) } catch (_: BackupProblem) {
                error = Reason.REJECTED
                continue
            }
            val first = source.metadata(document)
            if (first?.size == null || first.size <= 0 || first.modified == null || first.modified <= 0) {
                unstable = true
                continue
            }
            betweenSamples()
            if (source.metadata(document) != first) { unstable = true; continue }
            if (first.size > BackupPolicy.MAX_BYTES) { error = Reason.REJECTED; continue }
            if (cache.usableSpace < first.size + 1024 * 1024) throw BackupProblem(Reason.LOCAL_IO)
            if (first.size > BackupPolicy.FOREGROUND_THRESHOLD) enterForeground()

            val temp = File.createTempFile("snapshot-", ".part", cache)
            try {
                val input = try { source.open(document) } catch (missing: FileNotFoundException) {
                    source.checkAccess()
                    if (source.metadata(document) != null) throw missing
                    unstable = true
                    continue
                }
                val copied = input.use { stream ->
                    temp.outputStream().use { output ->
                        try { runInterruptible { HashUtils.copy(stream, output, first.size) } }
                        catch (_: ByteLimitExceeded) { -1L }
                    }
                }
                source.checkAccess()
                if (copied != first.size || temp.length() != first.size || source.metadata(document) != first) {
                    unstable = true
                    continue
                }
                val hash = runInterruptible { HashUtils.sha256(temp) }
                if (hash !in known) {
                    if (hash in oversized) { error = Reason.REJECTED; continue }
                    source.checkAccess()
                    try {
                        upload(temp, wireName, hash)
                    } catch (problem: BackupProblem) {
                        if (problem.reason != Reason.REJECTED && problem.reason != Reason.INTEGRITY) throw problem
                        if (problem.payloadTooLarge) { journal.rejectSize(hash); oversized.add(hash) }
                        error = problem.reason
                        continue
                    }
                    journal.confirmed(hash)
                    known.add(hash)
                    sent = true
                }
                present.add(hash)
            } finally {
                discard(temp)
            }
        }
        source.checkAccess()
        if (!unstable) journal.retain(present)
        return when {
            error != null -> error
            sent -> Reason.CONFIRMED
            unstable -> Reason.UNSTABLE
            candidates.isEmpty() -> Reason.EMPTY
            else -> Reason.UNCHANGED
        }
    }

    private fun discard(file: File) {
        if (!file.delete() && file.exists()) throw IOException("Snapshot cleanup failed")
    }
}