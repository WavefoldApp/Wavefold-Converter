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
    private data class Child(val id: String, val name: String, val directory: Boolean, val mime: String? = null, val stamp: LocalDocuments.Stamp? = null)
    data class Folder(val uri: Uri, val path: String = "")
    data class Existing(val uri: Uri, val path: String, val stamp: LocalDocuments.Stamp? = null)
    internal val root = Folder(DocumentsContract.buildDocumentUriUsingTree(tree, DocumentsContract.getTreeDocumentId(tree)))
    private val cr get() = context.contentResolver
    private val directories=object: LinkedHashMap<Pair<Uri,String>,Folder>(64,0.75f,true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Pair<Uri,String>,Folder>?)=size>256
    }
    private val resolvedAlbums=ValidationCache<String,DestinationCatalog.Directory>(512){1}
    private val inventoryColumns=arrayOf(Document.COLUMN_DOCUMENT_ID,Document.COLUMN_DISPLAY_NAME,Document.COLUMN_MIME_TYPE,Document.COLUMN_SIZE,Document.COLUMN_LAST_MODIFIED)
    // Listings used only for names/IDs should not force a provider stat for every child.
    private val directoryColumns=arrayOf(Document.COLUMN_DOCUMENT_ID,Document.COLUMN_DISPLAY_NAME,Document.COLUMN_MIME_TYPE)
    private val collisionColumns=arrayOf(Document.COLUMN_DOCUMENT_ID,Document.COLUMN_DISPLAY_NAME)
    private fun query(parent:Uri,columns:Array<String> = inventoryColumns): Cursor {
        val uri=DocumentsContract.buildChildDocumentsUriUsingTree(tree,DocumentsContract.getDocumentId(parent))
        return cr.query(uri,columns,null,null,null) ?: error("Cannot read destination folder")
    }
    private fun child(cursor:Cursor):Child {
        val stamp=if(cursor.columnCount>=5 && !cursor.isNull(3) && !cursor.isNull(4))
            LocalDocuments.Stamp(cursor.getLong(3),cursor.getLong(4)).takeIf{it.size>0 && it.modified>0} else null
        val mime=cursor.getString(2)
        return Child(cursor.getString(0),cursor.getString(1),mime==Document.MIME_TYPE_DIR,mime,stamp)
    }
    /** Fully drain one directory through bounded pages; cancellation always closes its cursor. */
    suspend fun scanFolder(parent:Folder,target:AudioConversionPolicy.Format,checkCancelled:()->Unit,
                           onPage:suspend(List<Existing>,List<DestinationCatalog.Directory>)->Unit) {
        query(parent.uri).use { cursor ->
            val files=ArrayList<Existing>(DestinationCatalog.PAGE)
            val folders=ArrayList<DestinationCatalog.Directory>(DestinationCatalog.PAGE)
            while(cursor.moveToNext()) {
                checkCancelled()
                val c=child(cursor)
                if(c.directory) folders.add(DestinationCatalog.Directory(c.id,parent.path+c.name+"/"))
                else if(AudioConversionPolicy.fromMime(c.mime)==target || c.name.endsWith("."+target.extension,true))
                    files.add(Existing(DocumentsContract.buildDocumentUriUsingTree(tree,c.id),parent.path+c.name,c.stamp))
                if(files.size+folders.size>=DestinationCatalog.PAGE) {
                    onPage(files,folders);files.clear();folders.clear()
                }
            }
            if(files.isNotEmpty() || folders.isNotEmpty()) onPage(files,folders)
        }
    }

    /** Direct mode needs only names and IDs, not per-file stat or media reads. */
    suspend fun scanNames(parent:Folder,target:AudioConversionPolicy.Format,checkCancelled:()->Unit,
                          onPage:suspend(List<Existing>,List<DestinationCatalog.Directory>)->Unit) {
        query(parent.uri,directoryColumns).use { cursor ->
            val files=ArrayList<Existing>(DestinationCatalog.PAGE)
            val folders=ArrayList<DestinationCatalog.Directory>(DestinationCatalog.PAGE)
            while(cursor.moveToNext()) {
                checkCancelled()
                val c=child(cursor)
                if(c.directory) folders.add(DestinationCatalog.Directory(c.id,parent.path+c.name+"/"))
                else if(c.name.endsWith("."+target.extension,true))
                    files.add(Existing(DocumentsContract.buildDocumentUriUsingTree(tree,c.id),parent.path+c.name))
                if(files.size+folders.size>=DestinationCatalog.PAGE) {
                    onPage(files,folders);files.clear();folders.clear()
                }
            }
            if(files.isNotEmpty() || folders.isNotEmpty())onPage(files,folders)
        }
    }

    /** The local external storage provider uses path-based document IDs. Resolve exact
     * artist/album directories directly before walking a 50k-artist root. Missing/unusual
     * providers fall back to the normal SAF scan; no new permission or filesystem path. */
    fun directFolders(hints:DestinationSearchHints):List<DestinationCatalog.Directory> {
        if(tree.authority!="com.android.externalstorage.documents") return emptyList()
        val rootId=DocumentsContract.getTreeDocumentId(tree)
        if(!rootId.contains(':'))return emptyList()
        val prefix=if(rootId.endsWith(":") || rootId.endsWith("/")) rootId else "$rootId/"
        return hints.directAlbumFolders.mapNotNull { path->
            resolvedAlbums[path]?.let{return@mapNotNull it}
            val id=prefix+path
            val uri=DocumentsContract.buildDocumentUriUsingTree(tree,id)
            val exists=runCatching{
                cr.query(uri,arrayOf(Document.COLUMN_DOCUMENT_ID,Document.COLUMN_MIME_TYPE),null,null,null)?.use {
                    it.moveToFirst() && it.getString(0)==id && it.getString(1)==Document.MIME_TYPE_DIR
                }==true
            }.getOrDefault(false)
            if(exists)DestinationCatalog.Directory(id,path+"/").also{resolvedAlbums.put(path,it)} else null
        }
    }

    /** Exact names can also be resolved directly inside a huge flat directory. */
    fun directFiles(folder:Folder,target:AudioConversionPolicy.Format,hints:DestinationSearchHints):List<Existing> {
        if(tree.authority!="com.android.externalstorage.documents")return emptyList()
        val parentId=DocumentsContract.getDocumentId(folder.uri)
        val prefix=if(parentId.endsWith(":")||parentId.endsWith("/"))parentId else "$parentId/"
        return hints.directNames(target).mapNotNull { name ->
            val id=prefix+name
            val uri=DocumentsContract.buildDocumentUriUsingTree(tree,id)
            val c=runCatching {
                cr.query(uri,arrayOf(Document.COLUMN_DOCUMENT_ID,Document.COLUMN_DISPLAY_NAME,Document.COLUMN_MIME_TYPE,Document.COLUMN_SIZE,Document.COLUMN_LAST_MODIFIED),null,null,null)?.use {
                    if(it.moveToFirst())child(it)else null
                }
            }.getOrNull()
            c?.takeIf{it.id==id && !it.directory}?.let{Existing(uri,folder.path+it.name,it.stamp)}
        }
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
                if(c.directory && c.id==id && c.name==name)Folder(uri,parent.path+c.name+"/")else null
            }
        }.getOrNull()
    }

    private fun directory(parent:Folder,name:String):Folder=directories.getOrPut(parent.uri to LibraryPathPolicy.key(name)) {
        exactDirectory(parent,name)?.let{return@getOrPut it}
        var candidate=name
        var suffix=2
        while(true) {
            val expected=LibraryPathPolicy.key(candidate)
            val guard=DocumentIdGuard()
            var found:Child?=null
            query(parent.uri,directoryColumns).use { cursor->
                while(cursor.moveToNext()){
                    val c=child(cursor);guard.add(c.id)
                    if(LibraryPathPolicy.key(c.name)==expected) { found=c;break }
                }
            }
            val existing=found
            if(existing!=null) {
                if(existing.directory) return@getOrPut Folder(DocumentsContract.buildDocumentUriUsingTree(tree,existing.id),parent.path+existing.name+"/")
                candidate="$name (${suffix++})"
                continue
            }
            val uri=DocumentsContract.createDocument(cr,parent.uri,Document.MIME_TYPE_DIR,candidate) ?: error("Cannot create music folder")
            val id=DocumentsContract.getDocumentId(uri)
            check(!guard.contains(id)){"Destination directory already exists"}
            val scoped=DocumentsContract.buildDocumentUriUsingTree(tree,id)
            val actual=displayName(scoped,candidate)
            return@getOrPut Folder(scoped,parent.path+actual+"/")
        }
        @Suppress("UNREACHABLE_CODE")
        error("Cannot resolve destination folder")
    }

    class Collision(val path:String):IllegalStateException("Destination already exists: $path")
    data class Plan(val folder:Folder,val name:String)
    private fun checkCollision(folder:Folder,name:String,guard:DocumentIdGuard?=null,exactOnly:Boolean=false) {
        val matcher=LibraryPathPolicy.CollisionMatcher(name)
        query(folder.uri,collisionColumns).use { cursor ->
            while(cursor.moveToNext()) {
                matcher.accept(cursor.getString(1));guard?.add(cursor.getString(0))
                if(matcher.exact!=null) break
            }
        }
        (if(exactOnly)matcher.exact else matcher.result)?.let { throw Collision(folder.path+it) }
    }
    fun plan(folder:Folder,inputName:String,target:AudioConversionPolicy.Format,
             indexedCollision:((Folder,String)->String?)?=null):Plan {
        val filename=LibraryPathPolicy.destinationName(inputName,target)
        // The completed inventory avoids a redundant pre-encode folder read. The final
        // create still always rechecks the live provider, including non-audio children.
        if(indexedCollision==null) checkCollision(folder,filename)
        else indexedCollision(folder,filename)?.let { throw Collision(folder.path+it) }
        return Plan(folder,filename)
    }

    /** Recheck immediately before SAF creation. A compact id guard detects a provider
     * returning an already existing document without retaining its full directory in RAM. */
    fun create(plan:Plan,target:AudioConversionPolicy.Format,original:Uri,exactOnly:Boolean=false):Pair<Uri,String> {
        val folder=plan.folder
        val filename=plan.name
        val guard=DocumentIdGuard()
        if(exactOnly)checkCollision(folder,filename,guard,true) else checkCollision(folder,filename,guard)
        val uri=DocumentsContract.createDocument(cr,folder.uri,target.mime,filename) ?: error("Cannot create destination file")
        val id=DocumentsContract.getDocumentId(uri)
        check(!guard.contains(id)){"Provider returned an existing document"}
        val scoped=DocumentsContract.buildDocumentUriUsingTree(tree,id)
        check(!sameDocument(original,scoped)){"Provider returned the source document"}
        val actual=displayName(scoped,"")
        // Never open a preexisting or nonempty provider response for writing.
        val empty=runCatching {
            cr.query(scoped,arrayOf(OpenableColumns.SIZE),null,null,null)?.use {
                it.moveToFirst() && !it.isNull(0) && it.getLong(0)==0L
            }==true
        }.getOrDefault(false)
        if(LibraryPathPolicy.key(actual)!=LibraryPathPolicy.key(filename)){
            if(empty) runCatching{DocumentsContract.deleteDocument(cr,scoped)}
            throw Collision(folder.path+filename)
        }
        check(empty){"Provider did not return an empty new file"}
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

    /** Rename within the same SAF folder. Refuse providers without rename support;
     * the caller keeps the original as a separate backup until the new file is verified. */
    fun canReplace(uri:Uri):Boolean = runCatching {
        cr.query(uri,arrayOf(Document.COLUMN_FLAGS),null,null,null)?.use {
            it.moveToFirst() && it.getInt(0) and Document.FLAG_SUPPORTS_RENAME != 0
        }==true
    }.getOrDefault(false)

    fun rename(uri:Uri,name:String):Uri {
        val renamed=DocumentsContract.renameDocument(cr,uri,name) ?: error("Cannot rename destination")
        return DocumentsContract.buildDocumentUriUsingTree(tree,DocumentsContract.getDocumentId(renamed))
    }

    fun hasName(uri:Uri,name:String)=displayName(uri,"")==name

    // No file-name/cache map to invalidate after cleanup; next SAF query is authoritative.
    fun forget(uri:Uri) { }
}
