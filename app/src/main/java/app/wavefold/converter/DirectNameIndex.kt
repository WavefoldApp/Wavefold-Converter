package app.wavefold.converter

import android.database.sqlite.SQLiteDatabase
import android.net.Uri
import android.provider.DocumentsContract
import java.io.File
import kotlin.coroutines.coroutineContext
import kotlinx.coroutines.ensureActive

/** A fresh, disk-backed, name-only inventory. No media metadata, stamps, fingerprinting
 * or existing audio reads during the walk. Only one folder cursor and bounded pages. */
internal class DirectNameIndex(private val destination:LibraryOutput, dbFile:File):AutoCloseable {
    private val db=SQLiteDatabase.openOrCreateDatabase(dbFile,null)
    init {
        // Ephemeral index only, discarded after this batch: no crash recovery or disk fsync needed.
        db.rawQuery("PRAGMA journal_mode=MEMORY",null).use{it.moveToFirst()}
        db.execSQL("PRAGMA synchronous=OFF")
        db.execSQL("CREATE TABLE folders(id TEXT PRIMARY KEY,path TEXT NOT NULL,done INTEGER NOT NULL DEFAULT 0)")
        db.execSQL("CREATE INDEX pending_folder ON folders(done)")
        db.execSQL("CREATE TABLE names(id TEXT PRIMARY KEY,parent TEXT NOT NULL,path TEXT NOT NULL,name_key TEXT NOT NULL,family TEXT NOT NULL)")
        db.execSQL("CREATE INDEX name_family ON names(family,name_key,parent)")
        db.execSQL("CREATE INDEX exact_name ON names(name_key)")
        addFolder(DocumentsContract.getDocumentId(destination.root.uri),"")
    }
    private fun addFolder(id:String,path:String) {
        db.execSQL("INSERT OR IGNORE INTO folders(id,path) VALUES (?,?)",arrayOf(id,path))
    }
    private fun addName(id:String,parent:String,path:String) {
        val name=path.substringAfterLast('/')
        db.execSQL("INSERT OR REPLACE INTO names VALUES (?,?,?,?,?)",arrayOf(id,parent,path,DirectNames.key(name),DirectNames.family(name)))
    }
    suspend fun scan(target:AudioConversionPolicy.Format,onCount:suspend(Int)->Unit) {
        val ctx=coroutineContext
        var count=0
        var lastReport=0L
        while(true) {
            ctx.ensureActive()
            val folder=db.rawQuery("SELECT id,path FROM folders WHERE done=0 LIMIT 1",null).use {
                if(it.moveToFirst())it.getString(0) to it.getString(1) else null
            } ?: break
            val scoped=DocumentsContract.buildDocumentUriUsingTree(destination.tree,folder.first)
            destination.scanNames(LibraryOutput.Folder(scoped,folder.second),target,{ctx.ensureActive()}) { files,folders ->
                db.beginTransaction()
                try {
                    folders.forEach { addFolder(it.id,it.path) }
                    files.forEach { addName(DocumentsContract.getDocumentId(it.uri),folder.first,it.path) }
                    db.setTransactionSuccessful()
                } finally { db.endTransaction() }
                count+=files.size
                val now=System.nanoTime()
                if(now-lastReport>=250_000_000L){lastReport=now;onCount(count)}
            }
            db.execSQL("UPDATE folders SET done=1 WHERE id=?",arrayOf(folder.first))
        }
        onCount(count)
    }
    data class Match(val uri:Uri,val folder:LibraryOutput.Folder,val path:String)
    fun match(folder:LibraryOutput.Folder,name:String):Match? {
        val parent=DocumentsContract.getDocumentId(folder.uri)
        return db.rawQuery("""SELECT n.id,n.parent,n.path,f.path FROM names n JOIN folders f ON f.id=n.parent
            WHERE n.family=? ORDER BY (n.parent=?) DESC,(n.name_key=?) DESC,n.path LIMIT 1""",
            arrayOf(DirectNames.family(name),parent,DirectNames.key(name))).use {
            if(!it.moveToFirst())null else Match(scoped(it.getString(0)),LibraryOutput.Folder(scoped(it.getString(1)),it.getString(3)),it.getString(2))
        }
    }
    fun nextName(name:String):String {
        var n=2
        while(true) {
            val candidate=DirectNames.copyName(name,n++)
            if(!db.rawQuery("SELECT 1 FROM names WHERE name_key=? LIMIT 1",arrayOf(DirectNames.key(candidate))).use{it.moveToFirst()})return candidate
        }
    }
    fun saved(uri:Uri,folder:LibraryOutput.Folder,path:String, replaced:Uri?=null) {
        if(replaced!=null)db.execSQL("DELETE FROM names WHERE id=?",arrayOf(DocumentsContract.getDocumentId(replaced)))
        val parent=DocumentsContract.getDocumentId(folder.uri)
        addFolder(parent,folder.path)
        addName(DocumentsContract.getDocumentId(uri),parent,path)
    }
    private fun scoped(id:String)=DocumentsContract.buildDocumentUriUsingTree(destination.tree,id)
    override fun close()=db.close()
}
