package app.wavefold.converter

import android.content.Context
import android.net.Uri
import android.database.Cursor
import android.provider.DocumentsContract
import android.provider.DocumentsContract.Document
import android.provider.OpenableColumns

/** All access is relative to the local tree explicitly chosen with SAF. Never cache a whole tree in RAM. */
internal class LibraryOutput(private val context: Context, internal val tree: Uri) {
    companion object {
        fun allowedTree(uri: Uri): Boolean = uri.scheme == "content" &&
            uri.authority in setOf("com.android.externalstorage.documents", "com.android.providers.downloads.documents") &&
            DocumentsContract.isTreeUri(uri)
    }
    private data class Child(val id:String,val name:String,val directory:Boolean)
    data class Folder(val uri: Uri, val path: String = "")
    internal val root = Folder(DocumentsContract.buildDocumentUriUsingTree(tree, DocumentsContract.getTreeDocumentId(tree)))
    private val cr get() = context.contentResolver
    private val directories=object: LinkedHashMap<Pair<Uri,String>,Folder>(64,0.75f,true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Pair<Uri,String>,Folder>?)=size>256
    }
    private val directoryColumns=arrayOf(Document.COLUMN_DOCUMENT_ID,Document.COLUMN_DISPLAY_NAME,Document.COLUMN_MIME_TYPE)
    private fun query(parent:Uri):Cursor {
        val uri=DocumentsContract.buildChildDocumentsUriUsingTree(tree,DocumentsContract.getDocumentId(parent))
        return cr.query(uri,directoryColumns,null,null,null)?:error("Cannot read destination folder")
    }
    private fun child(cursor:Cursor):Child {
        val mime=cursor.getString(2)
        return Child(cursor.getString(0),cursor.getString(1),mime==Document.MIME_TYPE_DIR)
    }

    fun folder(organize:Boolean,albumArtist:String?,artist:String?,album:String?):Folder {
        if(!organize) return root
        val artistName=LibraryPathPolicy.artist(albumArtist,artist,context.getString(R.string.library_unknown_artist))
        val albumName=LibraryPathPolicy.component(album,context.getString(R.string.library_unknown_album))
        return directory(directory(root,artistName),albumName)
    }

    private fun exactDirectory(parent:Folder,name:String):Folder? {
        if(tree.authority!="com.android.externalstorage.documents")return null
        val parentId=DocumentsContract.getDocumentId(parent.uri)
        val prefix=if(parentId.endsWith(":")||parentId.endsWith("/"))parentId else "$parentId/"
        val id=prefix+name
        val uri=DocumentsContract.buildDocumentUriUsingTree(tree,id)
        return runCatching {
            cr.query(uri,directoryColumns,null,null,null)?.use {
                if(!it.moveToFirst())return@use null
                val c=child(it)
                if(c.directory && LibraryPathPolicy.key(c.name)==LibraryPathPolicy.key(name))Folder(DocumentsContract.buildDocumentUriUsingTree(tree,c.id),parent.path+c.name+"/")else null
            }
        }.getOrNull()
    }

    private fun directory(parent:Folder,name:String):Folder=directories.getOrPut(parent.uri to LibraryPathPolicy.key(name)) {
        exactDirectory(parent,name)?.let{return@getOrPut it}
        // External storage uses path-based IDs: no artist-root enumeration for
        // every missing artist/album. The Downloads provider needs a local folder
        // lookup because its document IDs are opaque.
        if(tree.authority!="com.android.externalstorage.documents") {
            val expected=LibraryPathPolicy.key(name)
            query(parent.uri).use { cursor ->
                while(cursor.moveToNext()){
                    val c=child(cursor)
                    if(c.directory && LibraryPathPolicy.key(c.name)==expected)
                        return@getOrPut Folder(DocumentsContract.buildDocumentUriUsingTree(tree,c.id),parent.path+c.name+"/")
                }
            }
        }
        val uri=DocumentsContract.createDocument(cr,parent.uri,Document.MIME_TYPE_DIR,name)
            ?:error("Cannot create music folder")
        val scoped=DocumentsContract.buildDocumentUriUsingTree(tree,DocumentsContract.getDocumentId(uri))
        val actual=displayName(scoped,name)
        Folder(scoped,parent.path+actual+"/")
    }

    data class NameEntry(val id:String,val path:String,val directory:Boolean)
    suspend fun scanNames(parent:Folder,target:AudioConversionPolicy.Format,checkCancelled:()->Unit,
                          onPage:suspend(List<NameEntry>)->Unit) {
        query(parent.uri).use { cursor ->
            val page=ArrayList<NameEntry>(512)
            while(cursor.moveToNext()){
                checkCancelled()
                val c=child(cursor)
                if(c.directory)page.add(NameEntry(c.id,parent.path+c.name+"/",true))
                else if(c.name.endsWith("."+target.extension,true))page.add(NameEntry(c.id,parent.path+c.name,false))
                if(page.size>=512){onPage(page);page.clear()}
            }
            if(page.isNotEmpty())onPage(page)
        }
    }

    fun currentName(uri:Uri):String?=runCatching {
        cr.query(uri,directoryColumns,null,null,null)?.use {
            if(it.moveToFirst())child(it).takeUnless{c->c.directory}?.name else null
        }
    }.getOrNull()

    class DestinationExists(val path:String):IllegalStateException("Destination name is occupied")
    /** Android's local DocumentsProvider creates a NEW document and chooses an
     * available name if occupied. Never open an existing output for writing. */
    fun create(folder:Folder,filename:String,target:AudioConversionPolicy.Format,original:Uri,skipExisting:Boolean):Pair<Uri,String> {
        val uri=DocumentsContract.createDocument(cr,folder.uri,target.mime,filename)?:error("Cannot create destination file")
        val scoped=DocumentsContract.buildDocumentUriUsingTree(tree,DocumentsContract.getDocumentId(uri))
        check(!sameDocument(original,scoped)){"Provider returned the source document"}
        val actual=displayName(scoped,"")
        check(LocalDocuments.documentSize(context,scoped)==0L){"Provider did not return an empty new file"}
        if(skipExisting && LibraryPathPolicy.key(actual)!=LibraryPathPolicy.key(filename)){
            // Local provider may choose a numbered alternative when the desired
            // name is occupied. Never write it or silently overwrite the old file.
            runCatching{DocumentsContract.deleteDocument(cr,scoped)}
            if(LibraryPathPolicy.numberedAlternative(filename,actual))throw DestinationExists(folder.path+filename)
            error("Unexpected destination name")
        }
        check(actual.isNotBlank() && actual.endsWith("."+target.extension,true) && !actual.contains('/')){"Unexpected destination name"}
        return scoped to (folder.path+actual)
    }
    fun sameDocument(a:Uri,b:Uri):Boolean =
        a==b || a.authority==b.authority && runCatching {
            DocumentsContract.getDocumentId(a)==DocumentsContract.getDocumentId(b)
        }.getOrDefault(false)
    private fun displayName(uri:Uri,fallback:String):String =
        runCatching{cr.query(uri,arrayOf(OpenableColumns.DISPLAY_NAME),null,null,null)?.use {
            if(it.moveToFirst())it.getString(0)else null
        }}.getOrNull() ?: fallback

}
