package com.noop.data

import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract.Document
import android.provider.DocumentsContract as Docs

/**
 * The folder the user shares with their own computer, e.g. through Syncthing (noopCPAP fork). NOOP writes
 * the coach export into it and reads the meal log from it; both are plain local files.
 */
object SyncFolder {

    data class Entry(val uri: Uri, val lastModifiedMs: Long)

    private fun prefs(c: Context) =
        c.applicationContext.getSharedPreferences("noop_coach_export", Context.MODE_PRIVATE)

    /** The chosen folder (a document-tree Uri), or null when none is set. */
    fun uri(c: Context): Uri? = prefs(c).getString("tree_uri", null)?.let(Uri::parse)

    fun setUri(c: Context, uri: Uri?) = prefs(c).edit().putString("tree_uri", uri?.toString()).apply()

    /** The file called [name] in the folder, or null when there is none (or no folder). */
    fun find(c: Context, name: String): Entry? {
        val tree = uri(c) ?: return null
        val children = Docs.buildChildDocumentsUriUsingTree(tree, Docs.getTreeDocumentId(tree))
        val columns = arrayOf(Document.COLUMN_DOCUMENT_ID, Document.COLUMN_DISPLAY_NAME, Document.COLUMN_LAST_MODIFIED)
        return c.contentResolver.query(children, columns, null, null, null)?.use { cursor ->
            while (cursor.moveToNext()) {
                if (cursor.getString(1) == name) {
                    return@use Entry(Docs.buildDocumentUriUsingTree(tree, cursor.getString(0)), cursor.getLong(2))
                }
            }
            null
        }
    }

    fun readText(c: Context, entry: Entry): String? =
        c.contentResolver.openInputStream(entry.uri)?.use { it.readBytes().toString(Charsets.UTF_8) }

    /** Create or overwrite [name]. False when no folder is set or the provider refused. */
    fun write(c: Context, name: String, mime: String, bytes: ByteArray): Boolean {
        val tree = uri(c) ?: return false
        val target = find(c, name)?.uri ?: Docs.createDocument(
            c.contentResolver,
            Docs.buildDocumentUriUsingTree(tree, Docs.getTreeDocumentId(tree)),
            mime,
            name,
        ) ?: return false
        c.contentResolver.openOutputStream(target, "wt")?.use { it.write(bytes) } ?: return false
        return true
    }
}
