package app.wavefold.converter

import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import android.provider.DocumentsContract.Document
import android.provider.OpenableColumns

/** All access is relative to the local tree that the user explicitly chose with SAF. */
internal class LibraryOutput(private val context: Context, private val tree: Uri) {
    companion object {
        fun allowedTree(uri: Uri): Boolean = uri.scheme == "content" &&
            uri.authority in setOf("com.android.externalstorage.documents", "com.android.providers.downloads.documents") &&
            DocumentsContract.isTreeUri(uri)
    }
    private data class Child(val id: String, val name: String, val directory: Boolean, val mime: String? = null, val stamp: LocalDocuments.Stamp? = null)
    data class Folder(val uri: Uri, val path: String = "")
    private val root = Folder(DocumentsContract.buildDocumentUriUsingTree(tree, DocumentsContract.getTreeDocumentId(tree)))
    private val cr get() = context.contentResolver
    private val lists = HashMap<Uri, MutableList<Child>>()
    private val directories = HashMap<Pair<Uri, String>, Folder>()
    private fun children(parent: Uri): MutableList<Child> = lists.getOrPut(parent) {
        val uri = DocumentsContract.buildChildDocumentsUriUsingTree(tree, DocumentsContract.getDocumentId(parent))
        cr.query(uri, arrayOf(Document.COLUMN_DOCUMENT_ID, Document.COLUMN_DISPLAY_NAME, Document.COLUMN_MIME_TYPE, Document.COLUMN_SIZE, Document.COLUMN_LAST_MODIFIED),
            null, null, null)?.use { cursor ->
            buildList {
                while (cursor.moveToNext()) {
                    val stamp = if (!cursor.isNull(3) && !cursor.isNull(4))
                        LocalDocuments.Stamp(cursor.getLong(3), cursor.getLong(4))
                            .takeIf { it.size > 0 && it.modified > 0 } else null
                    add(Child(cursor.getString(0), cursor.getString(1), cursor.getString(2) == Document.MIME_TYPE_DIR, cursor.getString(2), stamp))
                }
            }.toMutableList()
        } ?: error("Cannot read destination folder")
    }

    data class Existing(val uri: Uri, val path: String, val stamp: LocalDocuments.Stamp? = null)
    private val frontier = DestinationFrontier(root, { DocumentsContract.getDocumentId(it.uri) }, { it.path })
    fun existingAudio(target: AudioConversionPolicy.Format, hints: DestinationSearchHints,
                      checkCancelled: () -> Unit): Sequence<List<Existing>> =
        frontier.batches(hints, checkCancelled) { parent ->
            val folders = ArrayList<Folder>()
            val found = ArrayList<Existing>()
            for (child in children(parent.uri)) {
                checkCancelled()
                val uri = DocumentsContract.buildDocumentUriUsingTree(tree, child.id)
                if (child.directory) folders.add(Folder(uri, parent.path + child.name + "/"))
                else if (AudioConversionPolicy.fromMime(child.mime) == target ||
                    child.name.endsWith("." + target.extension, ignoreCase = true))
                    found.add(Existing(uri, parent.path + child.name, child.stamp))
            }
            folders to found
        }

    fun folder(organize: Boolean, albumArtist: String?, artist: String?, album: String?): Folder {
        if (!organize) return root
        val artistName = LibraryPathPolicy.artist(albumArtist, artist, context.getString(R.string.library_unknown_artist))
        val albumName = LibraryPathPolicy.component(album, context.getString(R.string.library_unknown_album))
        return directory(directory(root, artistName), albumName)
    }

    private fun directory(parent: Folder, name: String): Folder = directories.getOrPut(parent.uri to LibraryPathPolicy.key(name)) {
        val list = children(parent.uri)
        var candidate = name
        var suffix = 2
        while (true) {
            val found = list.firstOrNull { LibraryPathPolicy.key(it.name) == LibraryPathPolicy.key(candidate) }
            if (found == null) break
            if (found.directory) return@getOrPut Folder(DocumentsContract.buildDocumentUriUsingTree(tree, found.id), parent.path + found.name + "/")
            candidate = "$name (${suffix++})"
        }
        val uri = DocumentsContract.createDocument(cr, parent.uri, Document.MIME_TYPE_DIR, candidate)
            ?: error("Cannot create music folder")
        val id = DocumentsContract.getDocumentId(uri)
        check(list.none { it.id == id }) { "Destination directory already exists" }
        val scoped = DocumentsContract.buildDocumentUriUsingTree(tree, id)
        val actual = displayName(scoped, candidate)
        list.add(Child(id, actual, true))
        Folder(scoped, parent.path + actual + "/")
    }

    class Collision(val path: String) : IllegalStateException("Destination already exists: $path")
    data class Plan(val folder: Folder, val name: String)
    private fun refreshed(folder: Folder): MutableList<Child> {
        lists.remove(folder.uri)
        return children(folder.uri)
    }

    fun plan(folder: Folder, inputName: String, target: AudioConversionPolicy.Format): Plan {
        val filename = LibraryPathPolicy.destinationName(inputName,target)
        LibraryPathPolicy.collision(filename, refreshed(folder).map { it.name })?.let {
            throw Collision(folder.path + it)
        }
        return Plan(folder,filename)
    }

    /** Recheck immediately before SAF creation, and never accept provider-generated (2) names.
     * A conflicting provider response is never opened for writing. */
    fun create(plan: Plan, target: AudioConversionPolicy.Format, original: Uri): Pair<Uri, String> {
        val folder = plan.folder
        val list = refreshed(folder)
        val filename = plan.name
        LibraryPathPolicy.collision(filename,list.map { it.name })?.let { throw Collision(folder.path + it) }
        val uri = DocumentsContract.createDocument(cr, folder.uri, target.mime, filename)
            ?: error("Cannot create destination file")
        val id = DocumentsContract.getDocumentId(uri)
        check(list.none { it.id == id }) { "Provider returned an existing document" }
        val scoped = DocumentsContract.buildDocumentUriUsingTree(tree, id)
        check(!sameDocument(original,scoped)) { "Provider returned the source document" }
        val actual = displayName(scoped, "")
        if (LibraryPathPolicy.key(actual) != LibraryPathPolicy.key(filename)) {
            // Only remove the newly created EMPTY placeholder, not an existing audio file.
            val empty = runCatching {
                cr.query(scoped,arrayOf(OpenableColumns.SIZE),null,null,null)?.use {
                    it.moveToFirst() && !it.isNull(0) && it.getLong(0) == 0L
                } == true
            }.getOrDefault(false)
            if (empty) runCatching { DocumentsContract.deleteDocument(cr,scoped) }
            lists.remove(folder.uri)
            throw Collision(folder.path + filename)
        }
        list.add(Child(id, actual, false, target.mime))
        return scoped to (folder.path + actual)
    }

    fun sameDocument(a: Uri,b: Uri): Boolean =
        a == b || a.authority == b.authority && runCatching {
            DocumentsContract.getDocumentId(a) == DocumentsContract.getDocumentId(b)
        }.getOrDefault(false)

    private fun displayName(uri: Uri, fallback: String): String =
        runCatching { cr.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use {
            if (it.moveToFirst()) it.getString(0) else null
        } }.getOrNull() ?: fallback

    fun forget(uri: Uri) {
        val id = DocumentsContract.getDocumentId(uri)
        lists.values.forEach { list -> list.removeAll { it.id == id } }
    }
}
