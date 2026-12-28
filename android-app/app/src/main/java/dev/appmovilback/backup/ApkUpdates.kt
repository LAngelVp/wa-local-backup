package dev.appmovilback.backup

import android.content.ContentResolver
import android.content.Context
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.DocumentsContract
import android.provider.OpenableColumns
import androidx.core.content.pm.PackageInfoCompat
import java.io.File
import java.io.IOException
import kotlinx.coroutines.runInterruptible

internal class ApkUpdates(private val context: Context) {
    private val cache = File(context.cacheDir, "wa-updates")

    fun cached(name: String): File {
        require(name == File(name).name && name.startsWith("update-") && name.endsWith(".apk"))
        return File(cache, name)
    }

    suspend fun fetch(api: ApiClient, dest: Destination, release: AppRelease): File {
        if (!cache.isDirectory && !cache.mkdirs()) throw IOException("Update cache unavailable")
        cache.listFiles()?.filter { it.name.startsWith("update-") && it.lastModified() < System.currentTimeMillis() - 86_400_000L }?.forEach { it.delete() }
        val file = File.createTempFile("update-", ".apk", cache)
        var verified = false
        try {
            api.download(dest, release, file)
            checkPackage(file, release.versionCode)
            verified = true
            return file
        } finally { if (!verified) file.delete() }
    }

    @Suppress("DEPRECATION")
    private fun checkPackage(file: File, expectedCode: Long) {
        val pm = context.packageManager
        val flags = if (Build.VERSION.SDK_INT >= 28) PackageManager.GET_SIGNING_CERTIFICATES else PackageManager.GET_SIGNATURES
        val archive: PackageInfo?
        val installed: PackageInfo
        if (Build.VERSION.SDK_INT >= 33) {
            val modern = PackageManager.PackageInfoFlags.of(flags.toLong())
            archive = pm.getPackageArchiveInfo(file.absolutePath, modern)
            installed = pm.getPackageInfo(context.packageName, modern)
        } else {
            archive = pm.getPackageArchiveInfo(file.absolutePath, flags)
            installed = pm.getPackageInfo(context.packageName, flags)
        }
        fun signers(info: PackageInfo) = if (Build.VERSION.SDK_INT >= 28) info.signingInfo?.apkContentsSigners.orEmpty().toSet()
            else info.signatures.orEmpty().toSet()
        if (archive == null || archive.packageName != context.packageName || PackageInfoCompat.getLongVersionCode(archive) != expectedCode ||
            expectedCode <= PackageInfoCompat.getLongVersionCode(installed) || signers(installed).isEmpty() || signers(archive) != signers(installed)) {
            throw BackupProblem(Reason.INTEGRITY)
        }
    }

    suspend fun export(name: String, hash: String, version: Long, target: Uri) {
        val file = cached(name)
        try {
            require(target.scheme == ContentResolver.SCHEME_CONTENT)
            if (runInterruptible { HashUtils.sha256(file) } != hash) throw BackupProblem(Reason.INTEGRITY)
            checkPackage(file, version)
            val resolver = context.contentResolver
            val apkName = resolver.query(target, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use {
                it.moveToFirst() && it.getString(0)?.endsWith(".apk", ignoreCase = true) == true
            } == true
            if (!apkName) throw BackupProblem(Reason.REJECTED)
            val output = resolver.openOutputStream(target, "wt") ?: throw IOException("Export unavailable")
            var complete = false
            try {
                output.use { sink -> file.inputStream().use { source ->
                    if (runInterruptible { HashUtils.copy(source, sink, file.length()) } != file.length()) throw IOException("Incomplete export")
                } }
                complete = true
            } finally {
                if (!complete) runCatching { DocumentsContract.deleteDocument(resolver, target) }
            }
        } finally { file.delete() }
    }
}