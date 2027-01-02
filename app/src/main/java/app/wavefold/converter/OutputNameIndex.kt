package app.wavefold.converter

import android.database.sqlite.SQLiteDatabase
import android.net.Uri
import android.provider.DocumentsContract
import java.io.File
import kotlin.coroutines.coroutineContext
import kotlinx.coroutines.ensureActive

/** Optional filename-only inventory. No tag, fingerprint, source or existing-audio reads.
 * One bounded cursor per folder, SQLite indexes for exact names and provider suffixes. */
internal class OutputNameIndex(private val destination:LibraryOutput,file:File):AutoCloseable {
    private val db=SQLiteDatabase.openOrCreateDatabase(file,null)
    init {
        try {
            db.rawQuery("PRAGMA journal_mode=MEMORY",null).use{it.moveToFirst()}
            db.execSQL("PRAGMA synchronous=OFF")
            db.execSQL(FOLDERS)
            db.execSQL("CREATE INDEX pending_folder ON folders(done)")
            db.execSQL(NAMES)
            db.execSQL("CREATE INDEX existing_name ON names(name_key)")
            db.execSQL("CREATE INDEX existing_family ON names(family)")
            folder(DocumentsContract.getDocumentId(destination.root.uri),"")
        } catch(e:Exception){db.close();throw e}
    }
    private fun folder(id:String,path:String)=db.execSQL("INSERT OR IGNORE INTO folders(id,path) VALUES (?,?)",arrayOf(id,path))
    private fun name(id:String,path:String) {
        val key=LibraryPathPolicy.key(path.substringAfterLast('/'))
        db.execSQL("INSERT OR REPLACE INTO names VALUES (?,?,?,?)",arrayOf(id,path,key,family(key)))
    }
    suspend fun scan(target:AudioConversionPolicy.Format,onCount:suspend(Int)->Unit) {
        val ctx=coroutineContext
        var count=0
        var last=0L
        while(true){
            ctx.ensureActive()
            val next=db.rawQuery("SELECT id,path FROM folders WHERE done=0 LIMIT 1",null).use {
                if(it.moveToFirst())it.getString(0) to it.getString(1) else null
            }?:break
            val scoped=DocumentsContract.buildDocumentUriUsingTree(destination.tree,next.first)
            destination.scanNames(LibraryOutput.Folder(scoped,next.second),target,{ctx.ensureActive()}){entries->
                db.beginTransaction()
                try {
                    for(e in entries)if(e.directory)folder(e.id,e.path)else{name(e.id,e.path);count++}
                    db.setTransactionSuccessful()
                }finally{db.endTransaction()}
                val now=System.nanoTime()
                if(now-last>=250_000_000L){last=now;onCount(count)}
            }
            db.execSQL("UPDATE folders SET done=1 WHERE id=?",arrayOf(next.first))
        }
        onCount(count)
    }
    fun match(requested:String):String? {
        val key=LibraryPathPolicy.key(requested)
        // Only a positive match is revalidated. Stale entries are discarded and
        // never mistaken for a file that still exists.
        while(true){
            val match=db.rawQuery(FIND,arrayOf(key,key)).use{c->
                if(c.moveToFirst())c.getString(0) to c.getString(1) else null
            }?:return null
            val uri=DocumentsContract.buildDocumentUriUsingTree(destination.tree,match.first)
            val actual=destination.currentName(uri)
            if(actual!=null && (LibraryPathPolicy.key(actual)==key || family(LibraryPathPolicy.key(actual))==key))return match.second
            db.execSQL("DELETE FROM names WHERE id=?",arrayOf(match.first))
        }
    }
    fun saved(uri:Uri,path:String)=name(DocumentsContract.getDocumentId(uri),path)
    override fun close()=db.close()
    companion object {
        const val FOLDERS="CREATE TABLE folders(id TEXT PRIMARY KEY,path TEXT NOT NULL,done INTEGER NOT NULL DEFAULT 0)"
        const val NAMES="CREATE TABLE names(id TEXT PRIMARY KEY,path TEXT NOT NULL,name_key TEXT NOT NULL,family TEXT NOT NULL)"
        const val FIND="SELECT id,path FROM names WHERE name_key=? OR family=? LIMIT 1"
        private val numbered=Regex(""" \([1-9][0-9]*\)(?=\.[^.]+$)""")
        fun family(key:String)=if(")." in key)key.replace(numbered,"") else key
    }
}
