package app.wavefold.converter

import android.content.Context
import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import android.net.Uri
import android.provider.DocumentsContract
import java.io.Closeable
import java.io.File
import java.security.MessageDigest

/**
 * Disposable, app-private SQLite inventory scoped to the selected SAF tree and target format.
 * Only names, document identifiers, stamps and audio headers are stored; no recording bytes.
 * A fresh generation validates the current tree before negative results; cached positives
 * always reopen the authorized document and compare audio. Memory is bounded by PAGE.
 */
internal class DestinationCatalog(
    context: Context,
    private val tree: Uri,
    private val target: AudioConversionPolicy.Format,
    resumeGeneration: Long? = null,
) : Closeable {
    data class Row(val rid: Long, val document: LibraryOutput.Existing, val info: LocalAudioFingerprint.Info?, val generation: Long)
    data class Directory(val id: String, val path: String)
    private val db: SQLiteDatabase
    val generation: Long
    private var hintsSincePrune=0
    private var prefixWrites=0
    private var rejectionWrites=0
    private var proofWrites=0
    private data class MatchHint(val source:String,val key:String?,val id:String,val stamp:LocalDocuments.Stamp?)
    private val pendingHints=LinkedHashMap<String,MatchHint>()
    private data class RejectionKey(val hash:String,val id:String)
    private val pendingRejections=LinkedHashMap<RejectionKey,LocalDocuments.Stamp>()

    init {
        val folder=File(context.cacheDir,"destination-index")
        check(folder.mkdirs() || folder.isDirectory)
        val digest=MessageDigest.getInstance("SHA-256").digest((tree.toString()+"|"+target.name).toByteArray(Charsets.UTF_8))
        val name=buildString(68) { append("catalog-"); for(b in digest) { val v=b.toInt() and 255; append(HEX[v ushr 4]);append(HEX[v and 15]) };append(".db") }
        val file=File(folder,name)
        // Keep at most four previously authorized destinations/formats, all discardable.
        folder.listFiles()?.filter { it.isFile && it.name.matches(Regex("catalog-[0-9a-f]{64}\\.db")) && it != file }
            ?.sortedByDescending { it.lastModified() }?.drop(3)?.forEach { SQLiteDatabase.deleteDatabase(it) }
        // At least the encoder's reserve must remain. The inventory is discardable but a
        // failed database write must not turn into a false "no duplicate".
        check(folder.usableSpace>64L*1024*1024) { "Not enough free storage for destination index" }
        val opened=SQLiteDatabase.openOrCreateDatabase(file,null)
        try {
            opened.execSQL("PRAGMA cache_size=-2048")
            opened.execSQL("PRAGMA temp_store=FILE")
            opened.execSQL("PRAGMA synchronous=NORMAL")
            opened.setMaximumSize(1024L*1024*1024)
            opened.enableWriteAheadLogging()
            val schema=context.assets.open("destination-index.sql").bufferedReader().use { reader ->
                CatalogSchema.statements(reader.readText())
            }
            // Complete schema upgrades atomically, including recovery from a prior partial
            // install. Never clear a user's destination or treat a broken index as absent.
            opened.beginTransactionNonExclusive()
            try {
                schema.forEach { opened.execSQL(it) }
                val previous=opened.rawQuery("SELECT generation FROM catalog_meta WHERE id=1",null).use { c -> check(c.moveToFirst());c.getLong(0) }
                val resume=resumeGeneration==previous && previous>0 && opened.rawQuery("SELECT 1 FROM folders LIMIT 1",null).use{it.moveToFirst()}
                if(resume)generation=previous else {
                    generation=previous+1
                    opened.execSQL("UPDATE catalog_meta SET generation=? WHERE id=1",arrayOf(generation))
                    opened.execSQL("DELETE FROM folders")
                    opened.execSQL("INSERT INTO folders(doc_id,path,rank) VALUES(?,?,0)",arrayOf(DocumentsContract.getTreeDocumentId(tree),""))
                }
                opened.execSQL("DROP TABLE IF EXISTS compared")
                opened.execSQL("DELETE FROM batch_outputs")
                // Bounded, local positive hints only. A hint is not a previous verdict;
                // the current recording is independently verified before cleanup.
                opened.execSQL("DELETE FROM match_hints WHERE source_uri IN (SELECT source_uri FROM match_hints ORDER BY touched DESC,source_uri LIMIT -1 OFFSET 25000)")
                opened.execSQL(PRUNE_RECEIPTS)
                opened.execSQL(PRUNE_PREFIXES)
                opened.execSQL(PRUNE_REJECTIONS)
                opened.execSQL(PRUNE_PROOFS)
                opened.setTransactionSuccessful()
            } finally { opened.endTransaction() }
            db=opened
            file.setLastModified(System.currentTimeMillis())
        } catch(e:Exception) { opened.close(); throw e }
    }

    private inline fun transaction(block: () -> Unit) {
        db.beginTransactionNonExclusive()
        try { block(); db.setTransactionSuccessful() } finally { db.endTransaction() }
    }

    /** One bounded provider page per transaction. Old header survives only a reliable equal stamp. */
    fun discover(parent: String, documents: List<LibraryOutput.Existing>, folders: List<Directory>, hints: DestinationSearchHints) {
        require(documents.size+folders.size <= PAGE)
        transaction {
            db.compileStatement(TOUCH_UNCHANGED).use { touch ->
                db.compileStatement(UPDATE_DOCUMENT).use { update ->
                    db.compileStatement(INSERT_DOCUMENT).use { insert ->
                        documents.forEach { document ->
                            val id=DocumentsContract.getDocumentId(document.uri)
                            val modified=document.stamp?.modified ?: 0
                            val size=document.stamp?.size ?: 0
                            // The normal warm case touches only the generation indexes. Keep
                            // the existing stable duration/header and title, avoiding a rewrite
                            // of the path, title and unrelated indexes for every library file.
                            if(generation>1 && size>0 && modified>0) {
                                touch.clearBindings();touch.bindLong(1,generation);touch.bindString(2,id)
                                touch.bindString(3,parent);touch.bindString(4,document.path)
                                touch.bindLong(5,size);touch.bindLong(6,modified)
                                if(touch.executeUpdateDelete()>0)return@forEach
                            }
                            val title=DestinationSearchHints.normalizedTitle(document.path.substringAfterLast('/'))
                            update.clearBindings()
                            update.bindLong(1,size);update.bindLong(2,modified)
                            update.bindString(3,parent);update.bindString(4,document.path);update.bindString(5,title)
                            update.bindLong(6,size);update.bindLong(7,modified);update.bindLong(8,generation);update.bindString(9,id)
                            if(update.executeUpdateDelete()==0) {
                                insert.clearBindings()
                                insert.bindString(1,id);insert.bindString(2,parent);insert.bindString(3,document.path);insert.bindString(4,title)
                                insert.bindLong(5,size);insert.bindLong(6,modified);insert.bindLong(7,generation)
                                insert.executeInsert()
                            }
                        }
                    }
                }
            }
            db.compileStatement("INSERT OR IGNORE INTO folders(doc_id,path,rank) VALUES(?,?,?)").use { add ->
                folders.forEach { folder ->
                    add.clearBindings();add.bindString(1,folder.id);add.bindString(2,folder.path)
                    add.bindLong(3,hints.folderScore(folder.path).toLong());add.executeInsert()
                }
            }
        }
    }

    fun registerDirect(folder:Directory):Boolean {
        // Reserve in the same disk frontier so normal traversal cannot re-read this directory.
        db.execSQL("INSERT OR IGNORE INTO folders(doc_id,path,rank) VALUES(?,?,1000)",arrayOf<Any>(folder.id,folder.path))
        return db.rawQuery("SELECT done FROM folders WHERE doc_id=?",arrayOf(folder.id)).use { c -> c.moveToFirst() && c.getInt(0)==0 }
    }
    fun nextDirectory(): Directory? = db.rawQuery(NEXT_DIRECTORY,null).use { c ->
        if(c.moveToFirst()) Directory(c.getString(0),c.getString(1)) else null
    }
    fun nextDirectories(limit:Int):List<Directory> = db.rawQuery(NEXT_DIRECTORIES,arrayOf(limit.coerceIn(1,3).toString())).use { c ->
        buildList{while(c.moveToNext())add(Directory(c.getString(0),c.getString(1)))}
    }
    fun folder(directory: Directory)=LibraryOutput.Folder(DocumentsContract.buildDocumentUriUsingTree(tree,directory.id),directory.path)
    fun completeDirectory(id: String) { db.execSQL("UPDATE folders SET done=1 WHERE doc_id=?",arrayOf(id)) }
    fun completeScan() { transaction {
        // Indexed ranges avoid a table-wide delete predicate when nothing disappeared.
        db.execSQL(PRUNE_STALE_BEFORE,arrayOf(generation))
        db.execSQL(PRUNE_STALE_AFTER,arrayOf(generation))
    } }

    fun hinted(source:Uri):Row? {
        val id=pendingHints[source.toString()]?.id ?: db.rawQuery("SELECT dest_id FROM match_hints WHERE source_uri=?",arrayOf(source.toString())).use { c ->
            if(c.moveToFirst())c.getString(0)else null
        }?:return null
        return direct(id)
    }
    data class Receipt(val destId:String,val stamp:LocalDocuments.Stamp?)
    fun receipts(key:String):List<Receipt> {
        val recent=pendingHints.values.filter{it.key==key}.asReversed().map{Receipt(it.id,it.stamp)}
        val saved=db.rawQuery(RECEIPTS,arrayOf(key)).use { c ->
            buildList { while(c.moveToNext()) {
                val stamp=LocalDocuments.Stamp(c.getLong(1),c.getLong(2)).takeIf{it.size>0 && it.modified>0}
                add(Receipt(c.getString(0),stamp))
            } }
        }
        return (recent+saved).distinctBy{it.destId}.take(8)
    }
    fun byStamp(stamp:LocalDocuments.Stamp):List<Row> =
        query(BY_STAMP,listOf(generation.toString(),stamp.size.toString(),stamp.modified.toString()))
    /** Optional receipt hints share one bounded transaction. Pending entries are
     * visible to lookups immediately; losing them cannot authorize a duplicate. */
    fun rememberMatch(source:Uri,dest:Uri,key:String?,stamp:LocalDocuments.Stamp?) {
        val sourceUri=source.toString()
        pendingHints[sourceUri]=MatchHint(sourceUri,key,DocumentsContract.getDocumentId(dest),stamp)
        if(pendingHints.size>=64)flushHints()
    }
    private fun flushHints(){
        if(pendingHints.isEmpty())return
        runCatching {
            transaction {
                db.compileStatement("INSERT OR REPLACE INTO match_hints(source_uri,dest_id,touched) VALUES(?,?,?)").use { hint ->
                    db.compileStatement("INSERT OR REPLACE INTO source_receipts(source_key,dest_id,size,modified,touched) VALUES(?,?,?,?,?)").use { receipt ->
                        val time=System.currentTimeMillis()
                        for(entry in pendingHints.values){
                            hint.clearBindings();hint.bindString(1,entry.source);hint.bindString(2,entry.id);hint.bindLong(3,time);hint.executeInsert()
                            entry.key?.let{key->
                                receipt.clearBindings();receipt.bindString(1,key);receipt.bindString(2,entry.id)
                                receipt.bindLong(3,entry.stamp?.size?:0L);receipt.bindLong(4,entry.stamp?.modified?:0L)
                                receipt.bindLong(5,time);receipt.executeInsert()
                            }
                        }
                    }
                }
            }
            hintsSincePrune+=pendingHints.size
            if(hintsSincePrune>=2048){pruneHints();db.execSQL(PRUNE_RECEIPTS);hintsSincePrune=0}
        }
        pendingHints.clear()
    }
    // Optional cache, keyed by the exact scoped document ID and a reliable current stamp.
    // A corrupt/missing entry only causes another decode. No positive match uses these bytes.
    fun savedPrefix(id:String,stamp:LocalDocuments.Stamp):AudioFingerprint.Prefix? = runCatching {
        db.rawQuery(PREFIX_LOOKUP,arrayOf(id,stamp.size.toString(),stamp.modified.toString())).use { c ->
            if(c.moveToFirst()) PrefixStorage.decode(c.getInt(0),c.getInt(1),c.getBlob(2)) else null
        }
    }.getOrNull()

    fun rememberPrefix(id:String,stamp:LocalDocuments.Stamp,prefix:AudioFingerprint.Prefix) {
        runCatching {
            val bytes=PrefixStorage.encode(prefix) ?: return
            db.execSQL("INSERT OR REPLACE INTO audio_prefixes(doc_id,size,modified,version,channels,payload,touched) VALUES(?,?,?,?,?,?,?)",
                arrayOf<Any>(id,stamp.size,stamp.modified,PrefixStorage.VERSION,prefix.channels,bytes,System.currentTimeMillis()))
            if(++prefixWrites>=32){db.execSQL(PRUNE_PREFIXES);prefixWrites=0}
        }
    }

    fun rejected(sourceHash:String,id:String,stamp:LocalDocuments.Stamp):Boolean {
        if(pendingRejections[RejectionKey(sourceHash,id)]==stamp)return true
        return runCatching {
            db.rawQuery(REJECTION_LOOKUP,arrayOf(sourceHash,id,stamp.size.toString(),stamp.modified.toString(),PrefixStorage.VERSION.toString())).use{it.moveToFirst()}
        }.getOrDefault(false)
    }
    fun rememberRejection(sourceHash:String,id:String,stamp:LocalDocuments.Stamp) {
        pendingRejections[RejectionKey(sourceHash,id)]=stamp
        if(pendingRejections.size>=64)flushRejections()
    }
    private fun flushRejections(){
        if(pendingRejections.isEmpty())return
        runCatching {
            transaction {
                db.compileStatement("INSERT OR REPLACE INTO prefix_rejections(source_hash,doc_id,size,modified,version,touched) VALUES(?,?,?,?,?,?)").use{statement->
                    val now=System.currentTimeMillis()
                    for((key,stamp) in pendingRejections){
                        statement.clearBindings();statement.bindString(1,key.hash);statement.bindString(2,key.id)
                        statement.bindLong(3,stamp.size);statement.bindLong(4,stamp.modified)
                        statement.bindLong(5,PrefixStorage.VERSION.toLong());statement.bindLong(6,now)
                        statement.executeInsert()
                    }
                }
            }
            rejectionWrites+=pendingRejections.size
            if(rejectionWrites>=2048){db.execSQL(PRUNE_REJECTIONS);rejectionWrites=0}
        }
        pendingRejections.clear()
    }

    fun verifiedContent(key:String,id:String):VerifiedContent.Proof? = runCatching {
        db.rawQuery(PROOF_LOOKUP,arrayOf(key,id,VerifiedContent.VERSION.toString())).use { c ->
            if(c.moveToFirst()) VerifiedContent.Proof(c.getString(0),c.getString(1)).takeIf { it.valid() } else null
        }
    }.getOrNull()
    fun previousProofs(key:String):List<VerifiedContent.Proof> = runCatching {
        db.rawQuery(PROOF_SOURCE_LOOKUP,arrayOf(key,VerifiedContent.VERSION.toString())).use { c ->
            buildList{while(c.moveToNext())VerifiedContent.Proof(c.getString(0),c.getString(1)).takeIf{it.valid()}?.let(::add)}
        }
    }.getOrDefault(emptyList())
    fun rememberVerifiedContent(key:String,id:String,proof:VerifiedContent.Proof) {
        if(!proof.valid())return
        runCatching {
            db.execSQL("INSERT OR REPLACE INTO verified_content(source_key,dest_id,version,source_hash,dest_hash,touched) VALUES(?,?,?,?,?,?)",
                arrayOf<Any>(key,id,VerifiedContent.VERSION,proof.source,proof.destination,System.currentTimeMillis()))
            if(++proofWrites>=256){db.execSQL(PRUNE_PROOFS);proofWrites=0}
        }
    }

    fun direct(id:String):Row? = query("SELECT $COLUMNS FROM files WHERE doc_id=? LIMIT 1",listOf(id)).firstOrNull()


    fun named(titles: List<String>, parent: String? = null, after: Long=0): List<Row> {
        if(titles.isEmpty()) return emptyList()
        // Bound variable count, SQL parameters rather than interpolation of file/user text.
        val keys=titles.take(16)
        val placeholders=keys.joinToString(","){"?"}
        val clause=if(parent==null)"" else "AND parent_id=? AND generation=?"
        val args=keys + (if(parent==null) emptyList() else listOf(parent,generation.toString())) + after.toString()
        return query("SELECT $COLUMNS FROM files WHERE title IN ($placeholders) $clause AND rid>? ORDER BY rid LIMIT $PAGE",args)
    }

    /** Index range query + keyset cursor; no OFFSET or global sort of one million paths. */
    fun nearby(duration: Long, channels:Int, afterDuration: Long=0, afterId: Long=0): List<Row> {
        val lower=(duration-2_500_000L).coerceAtLeast(1)
        val upper=(duration+2_500_000L).coerceAtLeast(lower)
        return query(NEARBY,listOf(generation.toString(),channels.toString(),lower.toString(),upper.toString(),afterDuration.toString(),afterId.toString()))
    }
    fun isBatchOutput(rid:Long):Boolean = db.rawQuery("SELECT 1 FROM batch_outputs WHERE rid=?",arrayOf(rid.toString())).use{it.moveToFirst()}
    fun newNearby(duration: Long, afterDuration: Long=0, afterId: Long=0): List<Row> {
        val lower=(duration-2_500_000L).coerceAtLeast(1)
        val upper=(duration+2_500_000L).coerceAtLeast(lower)
        return query(NEW_NEARBY,listOf(lower.toString(),upper.toString(),afterDuration.toString(),afterId.toString()))
    }
    fun pending(): List<Row> = query(PENDING,listOf(generation.toString()))
    fun rowInfo(rows: List<Pair<Row,LocalAudioFingerprint.Info?>>) {
        transaction {
            db.compileStatement("UPDATE files SET status=?,channels=?,duration=? WHERE rid=?").use { statement ->
                for((row,info) in rows) {
                    val valid=info?.takeIf { it.format==target && it.channels>0 && it.durationUs>0 }
                    statement.clearBindings();statement.bindLong(1,if(valid!=null)1 else 2)
                    statement.bindLong(2,valid?.channels?.toLong() ?: 0)
                    statement.bindLong(3,valid?.durationUs ?: 0)
                    statement.bindLong(4,row.rid); statement.executeUpdateDelete()
                }
            }
        }
    }
    fun added(document: LibraryOutput.Existing, info: LocalAudioFingerprint.Info, parent: String) {
        discover(parent,listOf(document),emptyList(),DestinationSearchHints())
        val id=DocumentsContract.getDocumentId(document.uri)
        transaction {
            db.execSQL("UPDATE files SET status=1,channels=?,duration=? WHERE doc_id=?",arrayOf<Any>(info.channels,info.durationUs,id))
            db.execSQL("INSERT OR REPLACE INTO batch_outputs(rid,duration) SELECT rid,duration FROM files WHERE doc_id=?",arrayOf(id))
        }
    }
    private fun query(sql:String,args:List<String>): List<Row> = db.rawQuery(sql,args.toTypedArray()).use { c ->
        buildList { while(c.moveToNext()) add(row(c)) }
    }
    private fun row(c:Cursor):Row {
        val stamp=LocalDocuments.Stamp(c.getLong(3),c.getLong(4)).takeIf { it.size>0 && it.modified>0 }
        val document=LibraryOutput.Existing(DocumentsContract.buildDocumentUriUsingTree(tree,c.getString(1)),c.getString(2),stamp)
        val info=if(c.getInt(5)==1) LocalAudioFingerprint.Info(target,c.getInt(6),c.getLong(7)) else null
        return Row(c.getLong(0),document,info,c.getLong(8))
    }
    private fun pruneHints() { db.execSQL("DELETE FROM match_hints WHERE source_uri IN (SELECT source_uri FROM match_hints ORDER BY touched DESC,source_uri LIMIT -1 OFFSET 25000)") }
    override fun close() {
        try { flushHints();flushRejections();pruneHints();db.execSQL(PRUNE_RECEIPTS);runCatching{db.execSQL(PRUNE_PREFIXES);db.execSQL(PRUNE_REJECTIONS);db.execSQL(PRUNE_PROOFS)} }
        finally {db.close()}
    }

    companion object {
        const val PAGE=128
        private const val HEX="0123456789abcdef"
        const val COLUMNS="rid,doc_id,path,size,modified,status,channels,duration,generation"
        const val NEXT_DIRECTORY="SELECT doc_id,path FROM folders WHERE done=0 ORDER BY rank DESC,doc_id LIMIT 1"
        const val NEXT_DIRECTORIES="SELECT doc_id,path FROM folders WHERE done=0 ORDER BY rank DESC,doc_id LIMIT ?"
        // Numbered placeholders keep update binding simple. status=2 is deliberately retried next scan.
        const val TOUCH_UNCHANGED="UPDATE files SET generation=? WHERE doc_id=? AND parent_id=? AND path=? AND size=? AND modified=? AND size>0 AND modified>0 AND status=1"
        const val PRUNE_STALE_BEFORE="DELETE FROM files WHERE generation<?"
        const val PRUNE_STALE_AFTER="DELETE FROM files WHERE generation>?"
        const val UPDATE_DOCUMENT="""UPDATE files SET
            duration=CASE WHEN size=?1 AND modified=?2 AND size>0 AND modified>0 AND status=1 THEN duration ELSE 0 END,
            channels=CASE WHEN size=?1 AND modified=?2 AND size>0 AND modified>0 AND status=1 THEN channels ELSE 0 END,
            status=CASE WHEN size=?1 AND modified=?2 AND size>0 AND modified>0 AND status=1 THEN 1 ELSE 0 END,
            parent_id=?3,path=?4,title=?5,size=?6,modified=?7,generation=?8 WHERE doc_id=?9"""
        const val INSERT_DOCUMENT="INSERT INTO files(doc_id,parent_id,path,title,size,modified,generation) VALUES(?,?,?,?,?,?,?)"
        const val NEARBY="SELECT $COLUMNS FROM files WHERE generation=? AND channels=? AND duration BETWEEN ? AND ? AND (duration,rid)>(?,?) ORDER BY duration,rid LIMIT $PAGE"
        // The separate sparse index contains ONLY outputs from this invocation, not the
        // million-track destination. The subquery is paginated before joining.
        const val NEW_NEARBY="SELECT $COLUMNS FROM files WHERE rid IN (SELECT rid FROM batch_outputs WHERE duration BETWEEN ? AND ? AND (duration,rid)>(?,?) ORDER BY duration,rid LIMIT $PAGE) ORDER BY duration,rid"
        const val RECEIPTS="SELECT dest_id,size,modified FROM source_receipts WHERE source_key=? ORDER BY touched DESC,dest_id LIMIT 8"
        const val BY_STAMP="SELECT $COLUMNS FROM files WHERE generation=? AND size=? AND modified=? ORDER BY rid LIMIT $PAGE"
        const val PRUNE_RECEIPTS="DELETE FROM source_receipts WHERE (source_key,dest_id) IN (SELECT source_key,dest_id FROM source_receipts ORDER BY touched DESC,source_key,dest_id LIMIT -1 OFFSET 25000)"
        const val PREFIX_LOOKUP="SELECT version,channels,payload FROM audio_prefixes WHERE doc_id=? AND size=? AND modified=?"
        const val PRUNE_PREFIXES="DELETE FROM audio_prefixes WHERE doc_id IN (SELECT doc_id FROM audio_prefixes ORDER BY touched DESC,doc_id LIMIT -1 OFFSET 1536)"
        const val REJECTION_LOOKUP="SELECT 1 FROM prefix_rejections WHERE source_hash=? AND doc_id=? AND size=? AND modified=? AND version=?"
        const val PRUNE_REJECTIONS="DELETE FROM prefix_rejections WHERE (source_hash,doc_id) IN (SELECT source_hash,doc_id FROM prefix_rejections ORDER BY touched DESC,source_hash,doc_id LIMIT -1 OFFSET 100000)"
        const val PROOF_LOOKUP="SELECT source_hash,dest_hash FROM verified_content WHERE source_key=? AND dest_id=? AND version=?"
        const val PROOF_SOURCE_LOOKUP="SELECT source_hash,dest_hash FROM verified_content WHERE source_key=? AND version=? ORDER BY dest_id LIMIT 8"
        const val PRUNE_PROOFS="DELETE FROM verified_content WHERE (source_key,dest_id) IN (SELECT source_key,dest_id FROM verified_content ORDER BY touched DESC,source_key,dest_id LIMIT -1 OFFSET 25000)"
        const val PENDING="SELECT $COLUMNS FROM files WHERE generation=? AND status=0 ORDER BY rid LIMIT $PAGE"
    }
}
