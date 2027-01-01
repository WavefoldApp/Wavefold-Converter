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
    private data class Child(val id: String, val name: String, val directory: Boolean, val mime: String? = null)
    data class Folder(val uri: Uri, val path: String = "")
    private val root = Folder(DocumentsContract.buildDocumentUriUsingTree(tree, DocumentsContract.getTreeDocumentId(tree)))
    private val cr get() = context.contentResolver
    private val lists = HashMap<Uri, MutableList<Child>>()
    private val names = HashMap<Uri, MutableSet<String>>()
    private val directories = HashMap<Pair<Uri, String>, Folder>()
    private fun children(parent: Uri): MutableList<Child> = lists.getOrPut(parent) {
        val uri = DocumentsContract.buildChildDocumentsUriUsingTree(tree, DocumentsContract.getDocumentId(parent))
        cr.query(uri, arrayOf(Document.COLUMN_DOCUMENT_ID, Document.COLUMN_DISPLAY_NAME, Document.COLUMN_MIME_TYPE),
            null, null, null)?.use { cursor ->
            buildList {
                while (cursor.moveToNext()) add(Child(cursor.getString(0), cursor.getString(1), cursor.getString(2) == Document.MIME_TYPE_DIR, cursor.getString(2)))
            }.toMutableList()
        } ?: error("Cannot read destination folder")
    }

    data class Existing(val uri: Uri, val path: String)
    fun existingAudio(target: AudioConversionPolicy.Format, checkCancelled: () -> Unit): List<Existing> {
        val pending = ArrayDeque<Folder>()
        val seen = HashSet<String>()
        val found = ArrayList<Existing>()
        pending.add(root)
        while (pending.isNotEmpty()) {
            checkCancelled()
            val parent = pending.removeFirst()
            if (!seen.add(DocumentsContract.getDocumentId(parent.uri))) continue
            for (child in children(parent.uri)) {
                checkCancelled()
                val uri = DocumentsContract.buildDocumentUriUsingTree(tree, child.id)
                if (child.directory) pending.add(Folder(uri, parent.path + child.name + "/"))
                else if (AudioConversionPolicy.fromMime(child.mime) == target ||
                    child.name.endsWith("." + target.extension, ignoreCase = true))
                    found.add(Existing(uri, parent.path + child.name))
            }
        }
        return found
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
        names[parent.uri]?.add(LibraryPathPolicy.key(actual))
        Folder(scoped, parent.path + actual + "/")
    }

    fun create(folder: Folder, inputName: String, target: AudioConversionPolicy.Format): Pair<Uri, String> {
        val list = children(folder.uri)
        val occupied = names.getOrPut(folder.uri) { list.mapTo(HashSet()) { LibraryPathPolicy.key(it.name) } }
        val stem = LibraryPathPolicy.component(inputName.substringBeforeLast('.', inputName), "Wavefold")
        val filename = AudioConversionPolicy.fileNameFromNormalizedNames("$stem.${target.extension}", target, occupied)
        val uri = DocumentsContract.createDocument(cr, folder.uri, target.mime, filename)
            ?: error("Cannot create destination file")
        val id = DocumentsContract.getDocumentId(uri)
        check(list.none { it.id == id }) { "Destination file already exists" }
        val scoped = DocumentsContract.buildDocumentUriUsingTree(tree, id)
        val actual = displayName(scoped, filename)
        list.add(Child(id, actual, false, target.mime))
        occupied.add(LibraryPathPolicy.key(actual))
        return scoped to (folder.path + actual)
    }

    private fun displayName(uri: Uri, fallback: String): String =
        runCatching { cr.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use {
            if (it.moveToFirst()) it.getString(0) else null
        } }.getOrNull() ?: fallback

    fun forget(uri: Uri) {
        val id = DocumentsContract.getDocumentId(uri)
        lists.forEach { (parent, list) ->
            if (list.removeAll { it.id == id }) names.remove(parent)
        }
    }
}
