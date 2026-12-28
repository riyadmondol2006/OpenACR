package com.riyadm.openacr.data

import android.content.ContentResolver
import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.ParcelFileDescriptor
import android.provider.DocumentsContract
import androidx.core.content.FileProvider
import androidx.core.net.toUri
import androidx.documentfile.provider.DocumentFile
import com.riyadm.openacr.Graph
import java.io.File
import java.io.IOException
import java.io.InputStream

/** Where recordings live: a public folder by default, or any folder or card the user picked. */
class Store(private val ctx: Context) {
    class Saved(val uri: String, val name: String, val size: Long)

    val standard: File by lazy {
        val type = if (Build.VERSION.SDK_INT >= 31) Environment.DIRECTORY_RECORDINGS else Environment.DIRECTORY_MUSIC
        @Suppress("DEPRECATION") File(Environment.getExternalStoragePublicDirectory(type), "OpenACR")
    }
    private val inside = File(ctx.filesDir, "recordings")
    private val picked get() = Graph.prefs.folder.value.takeIf { it.isNotEmpty() }?.toUri()

    val pickedWorks get() = picked?.let { t -> runCatching { DocumentFile.fromTreeUri(ctx, t)?.canWrite() == true }.getOrDefault(false) } ?: true

    val label: String get() = picked?.let { t ->
        val id = DocumentsContract.getTreeDocumentId(t)
        id.substringAfter(':').ifEmpty { id }.let { if (id.startsWith("primary:")) it else "${id.substringBefore(':')} / $it" }
    } ?: standard.path.substringAfter("/0/")

    /** Copies a finished file to its place. Falls back step by step, because a full or missing card must not cost a recording. */
    fun save(from: File, base: String, ext: String, mime: String, onlyThere: Boolean = false): Saved {
        if (onlyThere) return picked?.let { saveTo(it, from, "$base.$ext", mime) } ?: saveTo(standard, from, base, ext)
        picked?.let { t -> runCatching { return saveTo(t, from, "$base.$ext", mime) }.onFailure { Graph.log.add("storage", "Your folder could not be used, saved to ${standard.name} instead: ${it.message}") } }
        for (dir in listOf(standard, inside)) runCatching { return saveTo(dir, from, base, ext) }.onFailure { android.util.Log.w("OpenACR", "store ${dir.path}", it) }
        throw IOException("No storage accepts the recording")
    }

    private fun saveTo(dir: File, from: File, base: String, ext: String): Saved {
        if (!dir.isDirectory && !dir.mkdirs()) throw IOException("cannot create ${dir.path}")
        var f = File(dir, "$base.$ext")
        var n = 2
        while (f.exists()) f = File(dir, "$base (${n++}).$ext")
        try { from.inputStream().use { i -> f.outputStream().use { o -> i.copyTo(o, 256 * 1024); o.fd.sync() } } } catch (t: Throwable) { f.delete(); throw t }
        if (f.length() != from.length()) { f.delete(); throw IOException("file is incomplete") }
        return Saved(f.toUri().toString(), f.name, f.length())
    }

    private fun saveTo(tree: Uri, from: File, name: String, mime: String): Saved {
        val dir = DocumentFile.fromTreeUri(ctx, tree) ?: throw IOException("folder is gone")
        val doc = dir.createFile(mime, name) ?: throw IOException("folder is not writable")
        try {
            from.inputStream().use { i -> (ctx.contentResolver.openOutputStream(doc.uri) ?: throw IOException("cannot write")).use { o -> i.copyTo(o, 256 * 1024) } }
            if (doc.length() != from.length()) throw IOException("file is incomplete")
        } catch (t: Throwable) { doc.delete(); throw t }
        return Saved(doc.uri.toString(), doc.name ?: name, from.length())
    }

    fun open(uri: String): InputStream = uri.toUri().let { u -> if (u.scheme == ContentResolver.SCHEME_FILE) File(u.path!!).inputStream() else ctx.contentResolver.openInputStream(u) ?: throw IOException("cannot open") }
    fun descriptor(uri: String): ParcelFileDescriptor = uri.toUri().let { u -> if (u.scheme == ContentResolver.SCHEME_FILE) ParcelFileDescriptor.open(File(u.path!!), ParcelFileDescriptor.MODE_READ_ONLY) else ctx.contentResolver.openFileDescriptor(u, "r") ?: throw IOException("cannot open") }
    fun exists(uri: String): Boolean = uri.toUri().let { u -> if (u.scheme == ContentResolver.SCHEME_FILE) File(u.path!!).exists() else runCatching { ctx.contentResolver.openFileDescriptor(u, "r")?.close(); true }.getOrDefault(false) }

    /** @return false when the file is still there afterwards */
    fun delete(uri: String): Boolean = uri.toUri().let { u ->
        if (u.scheme == ContentResolver.SCHEME_FILE) File(u.path!!).let { !it.exists() || it.delete() || !it.exists() }
        else runCatching { DocumentsContract.deleteDocument(ctx.contentResolver, u) }.getOrElse { reachable(u) && !exists(uri) }
    }

    /** False while the memory card with this file is not in the phone. Its files are not gone then. */
    private fun reachable(u: Uri): Boolean = !DocumentsContract.isTreeUri(u) || runCatching {
        ctx.contentResolver.query(DocumentsContract.buildDocumentUriUsingTree(u, DocumentsContract.getTreeDocumentId(u)), arrayOf(DocumentsContract.Document.COLUMN_DOCUMENT_ID), null, null, null)?.use { it.moveToFirst() } == true
    }.getOrDefault(false)

    fun share(uri: String): Uri = uri.toUri().let { u -> if (u.scheme == ContentResolver.SCHEME_FILE) FileProvider.getUriForFile(ctx, ctx.packageName + ".files", File(u.path!!)) else u }

    val freeBytes get() = runCatching { ctx.filesDir.usableSpace }.getOrDefault(Long.MAX_VALUE)
}
