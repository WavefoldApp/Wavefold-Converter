package app.wavefold.converter

import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import java.io.File
import kotlin.coroutines.coroutineContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.ensureActive

/** Disk-backed destination inventory. Only a small page of candidates exists in RAM. */
internal class DestinationDuplicates(
    private val context: Context,
    private val destination: LibraryOutput,
    private val target: AudioConversionPolicy.Format,
    private val dir: File,
    resumeGeneration: Long? = null,
) {
    data class Match(val path: String, val sameDocument: Boolean, val uri: Uri, val stamp: LocalDocuments.Stamp? = null)
    private val catalog=DestinationCatalog(context,destination.tree,target,resumeGeneration)
    val generation get()=catalog.generation
    var healthy=true
        private set
    private val legacyFile=File(context.cacheDir,"destination-audio-index.v1")
    private val legacy by lazy { if(legacyFile.isFile) DestinationInfoCache(legacyFile) else null }
    private var inventoryComplete=false
    private var closed=false

    /** Only three independent header reads at once; all SQL work is confined to the caller.
     * One transaction per page, not a disk sync for each track. */
    private suspend fun probePage(rows:List<DestinationCatalog.Row>):List<Pair<DestinationCatalog.Row,LocalAudioFingerprint.Info?>> = coroutineScope {
        val result=ArrayList<Pair<DestinationCatalog.Row,LocalAudioFingerprint.Info?>>(rows.size)
        for(group in rows.chunked(3)) {
            coroutineContext.ensureActive()
            val reads=group.map { row ->
                val stamp=row.document.stamp?.let{DestinationInfoCache.Key(it.size,it.modified)}
                val saved=legacy?.get(row.document.uri.toString(),stamp)
                    ?.let{LocalAudioFingerprint.Info(it.format,it.channels,it.duration)}
                async(Dispatchers.IO) { row to (saved ?: LocalAudioFingerprint.quickInfo(context,row.document.uri)) }
            }.awaitAll()
            result.addAll(reads)
        }
        catalog.rowInfo(result)
        result
    }

    private data class Scanned(val folder:DestinationCatalog.Directory,val titleMatch:Boolean)
    private suspend fun scanOne(hints:DestinationSearchHints, direct:DestinationCatalog.Directory?=null,
                               onFound:suspend(Int)->Unit={}):Scanned? {
        val ctx=coroutineContext
        val folder=direct ?: catalog.nextDirectory() ?: return null
        var named=false
        destination.scanFolder(catalog.folder(folder),target,{ctx.ensureActive()}) { files,folders ->
            if(!named && hints.titleKeys.isNotEmpty())named=files.any { DestinationSearchHints.normalizedTitle(it.path.substringAfterLast('/')) in hints.titleKeys }
            catalog.discover(folder.id,files,folders,hints)
            onFound(files.size)
        }
        catalog.completeDirectory(folder.id)
        return Scanned(folder,named)
    }

    private fun finishInventory() {
        if(!inventoryComplete) { catalog.completeScan();inventoryComplete=true }
    }

    suspend fun find(source:Uri,info:LocalAudioFingerprint.Info,hints:DestinationSearchHints,
                     onChecked:suspend(Int)->Unit={}, newOnly:Boolean=false):Match? {
        val ctx=coroutineContext
        if(!newOnly)catalog.startSearch()
        val sourcePcm=File(dir,"source.fingerprint")
        val destPcm=File(dir,"destination.fingerprint")
        var decoded:AudioFingerprint.Signature?=null
        var decodeAttempted=false
        var hashed=false
        var inputHash:ByteArray?=null
        var checked=0
        var lastReport=System.nanoTime()
        suspend fun report(count:Int) {
            checked+=count
            val now=System.nanoTime()
            if(now-lastReport>=250_000_000L){lastReport=now;onChecked(checked)}
        }

        suspend fun verify(row:DestinationCatalog.Row,header:LocalAudioFingerprint.Info?=row.info,preferName:Boolean=false):Match? {
            ctx.ensureActive()
            val current=row.generation==catalog.generation
            val candidate=row.document
            // Prior-generation rows are only a shortcut for positive matches. They cannot
            // exclude changed media; current inventory and fallback still run on a miss.
            if(!preferName && (header==null || header.channels!=info.channels ||
                    !AudioFingerprint.durationCandidate(info.durationUs,header.durationUs,2_500_000L)))return null
            if(current && !newOnly && catalog.alreadyCompared(row.rid))return null
            if(info.format==target && sameDocument(source,candidate.uri))return Match(candidate.path,true,candidate.uri)
            report(1)
            val actual=LocalAudioFingerprint.info(context,candidate.uri)?:return null
            if(current && !newOnly)catalog.compared(row.rid)
            if(current && !newOnly && row.info!=actual)catalog.rowInfo(listOf(row to actual))
            if(actual.format!=target || actual.channels!=info.channels ||
                !AudioFingerprint.durationCandidate(info.durationUs,actual.durationUs))return null
            if(info.format==target){
                if(!hashed){inputHash=LocalAudioFingerprint.packetHash(context,source);hashed=true}
                val hash=inputHash
                val otherHash=hash?.let{LocalAudioFingerprint.packetHash(context,candidate.uri)}
                if(hash!=null && otherHash!=null && hash.contentEquals(otherHash))
                    return Match(candidate.path,false,candidate.uri)
            }
            if(!decodeAttempted){decoded=LocalAudioFingerprint.decode(context,source,sourcePcm);decodeAttempted=true}
            val input=decoded?:return null
            val before=LocalDocuments.stamp(context,candidate.uri)
            val other=LocalAudioFingerprint.decode(context,candidate.uri,destPcm,comparePrefix=input)?:return null
            try {
                if(AudioFingerprint.matches(input,other){ctx.ensureActive()})
                    return Match(candidate.path,false,candidate.uri,before?.takeIf{LocalDocuments.stamp(context,candidate.uri)==it})
            } finally {destPcm.delete()}
            return null
        }

        suspend fun named(parent:String?=null):Match? {
            var after=0L
            // One normalized title at a time: the title/rid index supplies ordered keyset pages.
            for(title in hints.titleKeys) {
                after=0L
                while(true) {
                    ctx.ensureActive()
                    val page=catalog.named(listOf(title),parent,after)
                    if(page.isEmpty())break
                    for(row in page)verify(row,preferName=true)?.let{return it}
                    after=page.last().rid
                }
            }
            return null
        }

        suspend fun directFiles(folder:LibraryOutput.Folder):Match? {
            // Query only deterministic names within the selected tree; no actual directory walk.
            val matches=destination.directFiles(folder,target,hints)
            if(matches.isEmpty())return null
            catalog.discover(DocumentsContract.getDocumentId(folder.uri),matches,emptyList(),hints)
            for(document in matches){
                val row=catalog.direct(DocumentsContract.getDocumentId(document.uri)) ?: continue
                verify(row,preferName=true)?.let{return it}
            }
            return null
        }

        try {
            if(newOnly) {
                check(inventoryComplete) { "Destination inventory is incomplete" }
                var afterDuration=0L
                var afterId=0L
                while(true) {
                    ctx.ensureActive()
                    val page=catalog.newNearby(info.durationUs,afterDuration,afterId)
                    if(page.isEmpty())return null
                    afterDuration=page.last().info!!.durationUs;afterId=page.last().rid
                    for(row in page)verify(row)?.let{return it}
                }
            }
            // Warm exact title lookup before touching the directory tree.
            named()?.let{return it}
            if(!inventoryComplete)directFiles(destination.root)?.let{return it}
            // Resolve the expected artist/album directly on path-backed SAF before walking
            // the entire root. Direct misses never suppress the renamed-file fallback.
            if(!inventoryComplete)for(direct in destination.directFolders(hints)){
                ctx.ensureActive()
                if(catalog.registerDirect(direct)) {
                    directFiles(catalog.folder(direct))?.let{return it}
                    val scanned=scanOne(hints,direct,::report)
                    if(scanned?.titleMatch==true)named(direct.id)?.let{return it}
                }
            }
            // Inventory refresh is lazy, scoped, and paginated; do not rewalk after a full scan.
            while(!inventoryComplete){
                val folder=scanOne(hints,onFound=::report)
                if(folder==null){finishInventory();break}
                if(folder.titleMatch)named(folder.folder.id)?.let{return it}
            }
            // All current files with unchanged headers are found by indexed duration range.
            var afterDuration=0L
            var afterId=0L
            while(true) {
                ctx.ensureActive()
                val page=catalog.nearby(info.durationUs,afterDuration,afterId)
                if(page.isEmpty())break
                // Capture cursor before verify can refresh the row's header.
                afterDuration=page.last().info!!.durationUs;afterId=page.last().rid
                for(row in page.sortedByDescending { hints.fileScore(it.document.path) }) verify(row)?.let{return it}
            }
            // Remaining unknown headers only. No million-element list or sort on JVM heap.
            while(true){
                ctx.ensureActive()
                val page=catalog.pending()
                if(page.isEmpty())break
                val results=probePage(page)
                report(page.size)
                for((row,header) in results.sortedByDescending{hints.fileScore(it.first.document.path)})verify(row,header)?.let{return it}
            }
            if(legacyFile.isFile)legacyFile.delete()
            return null
        } finally {sourcePcm.delete();destPcm.delete()}
    }

    /** Optional warmup is time-bounded by its caller and persists each small page. */
    suspend fun prime(){
        try {
            val hints=DestinationSearchHints()
            while(true){
                coroutineContext.ensureActive()
                val folder=scanOne(hints)?:break
                // Warm headers already observed; no decode or file writes.
                while(true){
                    coroutineContext.ensureActive()
                    val page=catalog.pending()
                    if(page.isEmpty())break
                    probePage(page)
                }
            }
            finishInventory()
            if(legacyFile.isFile)legacyFile.delete()
        } finally {saveCache()}
    }

    fun indexedCollision(folder:LibraryOutput.Folder,filename:String):String? {
        check(inventoryComplete) { "Destination inventory is incomplete" }
        val title=DestinationSearchHints.normalizedTitle(filename)
        val parent=DocumentsContract.getDocumentId(folder.uri)
        val matcher=LibraryPathPolicy.CollisionMatcher(filename)
        var after=0L
        while(true) {
            val page=catalog.named(listOf(title),parent,after)
            if(page.isEmpty())return matcher.result
            for(row in page){
                matcher.accept(row.document.path.substringAfterLast('/'))
                matcher.exact?.let{return it}
            }
            after=page.last().rid
        }
    }

    fun added(uri:Uri,path:String,info:LocalAudioFingerprint.Info,parent:Uri) {
        // An export already succeeded: a cache write failure must not relabel it failed.
        // Stop the following tracks instead of continuing with an incomplete inventory.
        try {catalog.added(LibraryOutput.Existing(uri,path,LocalDocuments.stamp(context,uri)),info,DocumentsContract.getDocumentId(parent))}
        catch(_:Exception){healthy=false}
    }
    fun saveCache(){if(!closed){closed=true;catalog.close()}}
    private fun sameDocument(a:Uri,b:Uri):Boolean =
        a==b || a.authority==b.authority && runCatching{DocumentsContract.getDocumentId(a)==DocumentsContract.getDocumentId(b)}.getOrDefault(false)
}
