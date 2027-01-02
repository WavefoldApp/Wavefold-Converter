package app.wavefold.converter

import android.database.sqlite.SQLiteDatabase
import java.io.File

/** Disposable, indexed SQLite work ledger. Only queue ordinals, never library metadata.
 * One coordinator claims bounded groups; a serialized completion updates their state. */
internal class BatchQueue(file:File, count:Int):AutoCloseable {
    private val db=SQLiteDatabase.openOrCreateDatabase(file,null)
    init {
        try {
            db.rawQuery("PRAGMA journal_mode=MEMORY",null).use{it.moveToFirst()}
            db.execSQL("PRAGMA synchronous=OFF")
            db.execSQL(CREATE)
            db.execSQL(INDEX)
            db.beginTransaction()
            try {
                db.compileStatement("INSERT INTO work(id,state) VALUES (?,0)").use { stmt ->
                    for(i in 0 until count){stmt.bindLong(1,i.toLong());stmt.executeInsert()}
                }
                db.setTransactionSuccessful()
            } finally {db.endTransaction()}
        } catch(e:Exception){db.close();throw e}
    }
    fun claim(limit:Int):List<Int> {
        require(limit in 1..4)
        db.beginTransaction()
        try {
            val ids=db.rawQuery(NEXT,arrayOf(limit.toString())).use { c ->
                buildList {while(c.moveToNext())add(c.getInt(0))}
            }
            db.compileStatement("UPDATE work SET state=1 WHERE id=? AND state=0").use { stmt ->
                for(i in ids){stmt.bindLong(1,i.toLong());check(stmt.executeUpdateDelete()==1)}
            }
            db.setTransactionSuccessful()
            return ids
        } finally {db.endTransaction()}
    }
    fun finish(i:Int){
        db.compileStatement("UPDATE work SET state=2 WHERE id=? AND state=1").use { stmt ->
            stmt.bindLong(1,i.toLong());check(stmt.executeUpdateDelete()==1)
        }
    }
    override fun close()=db.close()
    companion object {
        const val CREATE="CREATE TABLE work(id INTEGER PRIMARY KEY,state INTEGER NOT NULL CHECK(state BETWEEN 0 AND 2))"
        const val INDEX="CREATE INDEX work_state_id ON work(state,id)"
        const val NEXT="SELECT id FROM work WHERE state=0 ORDER BY id LIMIT ?"
    }
}
