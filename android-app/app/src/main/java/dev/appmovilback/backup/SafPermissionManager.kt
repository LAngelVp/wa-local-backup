package dev.appmovilback.backup

import android.content.ContentResolver
import android.content.Context
import android.content.Intent
import android.database.Cursor
import android.net.Uri
import android.os.CancellationSignal
import android.os.OperationCanceledException
import android.provider.DocumentsContract
import android.provider.DocumentsContract.Document
import androidx.documentfile.provider.DocumentFile
import java.io.FileNotFoundException
import java.io.FilterInputStream
import java.io.IOException
import java.io.InputStream
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal class SafPermissionManager(private val context: Context) {
    private val resolver = context.contentResolver
    private val read = Intent.FLAG_GRANT_READ_URI_PERMISSION

    fun picker(): Intent = Intent(Intent.ACTION_OPEN_DOCUMENT_TREE).apply {
        addFlags(read or Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION or Intent.FLAG_GRANT_PREFIX_URI_PERMISSION)
        putExtra(DocumentsContract.EXTRA_INITIAL_URI, DocumentsContract.buildDocumentUri(AUTHORITY, "primary:$MODERN"))
    }

    fun persisted(tree: Uri): Boolean = resolver.persistedUriPermissions.any { it.uri == tree && it.isReadPermission }

    suspend fun replace(store: BackupStore, tree: Uri, flags: Int) {
        require(tree.scheme == ContentResolver.SCHEME_CONTENT && DocumentsContract.isTreeUri(tree) && flags and read != 0)
        if (tree.authority == AUTHORITY) require(DocumentsContract.getTreeDocumentId(tree).substringAfter(':') in setOf(MODERN, "WhatsApp/Databases"))
        val previous = requireNotNull(store.profile()).tree
        val alreadyHeld = persisted(tree)
        resolver.takePersistableUriPermission(tree, read)
        var saved = false
        try {
            withSafSource(context, tree) { provider -> provider.checkAccess(); provider.children() }
            withContext(NonCancellable) {
                store.tree(tree.toString())
                saved = true
                if (previous != tree.toString()) release(previous)
            }
        } finally {
            if (!saved && !alreadyHeld) release(tree.toString())
        }
    }

    fun release(value: String?) {
        if (value != null) try { resolver.releasePersistableUriPermission(Uri.parse(value), read) }
        catch (_: SecurityException) { return }
    }

    private companion object {
        const val AUTHORITY = "com.android.externalstorage.documents"
        const val MODERN = "Android/media/com.whatsapp/WhatsApp/Databases"
    }
}

internal suspend fun <T> withSafSource(context: Context, tree: Uri, action: suspend (SafBackupSource) -> T): T = coroutineScope {
    val source = SafBackupSource(context, tree)
    val watcher = launch(Dispatchers.IO, start = CoroutineStart.UNDISPATCHED) {
        try { awaitCancellation() } finally { source.cancelReads() }
    }
    try { action(source) } finally { watcher.cancel() }
}

internal class SafBackupSource(private val context: Context, private val tree: Uri) : BackupSourceProvider {
    private val resolver = context.contentResolver
    private val signal = CancellationSignal()
    private val active = AtomicReference<InputStream?>()
    private val root by lazy { DocumentFile.fromTreeUri(context, tree)?.uri ?: throw IOException("Invalid document tree") }
    private val childList = DocumentsContract.buildChildDocumentsUriUsingTree(tree, DocumentsContract.getTreeDocumentId(tree))
    private fun uri(document: SourceDocument) = DocumentsContract.buildDocumentUriUsingTree(tree, document.id)

    fun cancelReads() {
        signal.cancel()
        try { active.getAndSet(null)?.close() } catch (_: IOException) { return }
    }

    private inline fun <T> guarded(block: () -> T): T = try {
        block()
    } catch (_: SecurityException) {
        throw BackupProblem(Reason.TREE_ACCESS_LOST)
    } catch (_: OperationCanceledException) {
        if (signal.isCanceled) throw CancellationException("Document read cancelled")
        throw IOException("Provider interrupted")
    } catch (_: IllegalArgumentException) {
        throw IOException("Provider returned invalid metadata")
    }

    private fun <T> query(target: Uri, columns: Array<String>, read: (Cursor) -> T): T = guarded {
        val cursor = resolver.query(target, columns, null, null, null, signal) ?: throw IOException("Provider unavailable")
        cursor.use {
            if (it.extras.getBoolean(DocumentsContract.EXTRA_LOADING) || it.extras.containsKey(DocumentsContract.EXTRA_ERROR)) {
                throw IOException("Incomplete provider result")
            }
            read(it)
        }
    }

    override fun checkAccess() {
        if (!SafPermissionManager(context).persisted(tree)) throw BackupProblem(Reason.TREE_ACCESS_LOST)
        query(root, arrayOf(Document.COLUMN_MIME_TYPE)) { cursor ->
            if (!cursor.moveToFirst() || cursor.getString(0) != Document.MIME_TYPE_DIR) throw IOException("Tree unavailable")
        }
    }

    override fun children(): List<SourceDocument> = query(childList,
        arrayOf(Document.COLUMN_DOCUMENT_ID, Document.COLUMN_DISPLAY_NAME, Document.COLUMN_MIME_TYPE)) { cursor ->
        buildList {
            while (cursor.moveToNext()) {
                if (cursor.isNull(0) || cursor.isNull(1) || cursor.isNull(2)) throw IOException("Incomplete child listing")
                if (cursor.getString(2) != Document.MIME_TYPE_DIR) {
                    add(SourceDocument(cursor.getString(0), cursor.getString(1)))
                }
            }
        }
    }

    override fun metadata(document: SourceDocument): SourceMetadata? = try {
        query(uri(document), arrayOf(Document.COLUMN_SIZE, Document.COLUMN_LAST_MODIFIED, Document.COLUMN_DISPLAY_NAME, Document.COLUMN_MIME_TYPE)) { cursor ->
            if (!cursor.moveToFirst() || cursor.getString(2) != document.name || cursor.getString(3) == Document.MIME_TYPE_DIR) null
            else SourceMetadata(if (cursor.isNull(0)) null else cursor.getLong(0), if (cursor.isNull(1)) null else cursor.getLong(1))
        }
    } catch (_: FileNotFoundException) { checkAccess(); null }

    override fun open(document: SourceDocument): InputStream = guarded {
        val descriptor = resolver.openAssetFileDescriptor(uri(document), "r", signal) ?: throw IOException("No document stream")
        val input = try { descriptor.createInputStream() } catch (error: IOException) { descriptor.close(); throw error }
        active.set(input)
        if (signal.isCanceled) { cancelReads(); throw CancellationException("Document read cancelled") }
        object : FilterInputStream(input) {
            override fun close() { active.compareAndSet(input, null); super.close() }
        }
    }
}