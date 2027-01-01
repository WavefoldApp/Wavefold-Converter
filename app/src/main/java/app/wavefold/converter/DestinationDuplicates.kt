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
    private val preferOrganized:Boolean=false,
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
    private data class CachedPrefix(val stamp:LocalDocuments.Stamp,val prefix:AudioFingerprint.Prefix)
    private val prefixes=ValidationCache<String,CachedPrefix>(8*1024*1024){it.prefix.bytes+128}


    /** Only three independent header reads at once; all SQL work is confined to the caller.
     * One transaction per page, not a disk sync for each track. */
    private suspend fun probePage(rows:List<DestinationCatalog.Row>):List<Pair<DestinationCatalog.Row,LocalAudioFingerprint.Info?>> = coroutineScope {
        // Three long-lived workers per page, not 43 sequential awaitAll barriers.
        // A slow SAF metadata read no longer stalls unrelated reads in other workers.
        val result=rows.withIndex().groupBy { it.index%3 }.values.map { group ->
            async(Dispatchers.IO) {
                group.map { (_,row) ->
                    coroutineContext.ensureActive()
                    val stamp=row.document.stamp?.let{DestinationInfoCache.Key(it.size,it.modified)}
                    val saved=legacy?.let { cache -> synchronized(cache) { cache.get(row.document.uri.toString(),stamp) } }
                        ?.let{LocalAudioFingerprint.Info(it.format,it.channels,it.duration)}
                    row to (saved ?: LocalAudioFingerprint.quickInfo(context,row.document.uri))
                }
            }
        }.awaitAll().flatten()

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
                     onChecked:suspend(Int)->Unit={}, newOnly:Boolean=false, sourceKey:String?=null):Match? {
        val ctx=coroutineContext
        // At most 8192 exact IDs in RAM; evicted rows may be rechecked, never silently skipped.
        val compared=ValidationCache<Long,Unit>(8192){1}
        val sourcePcm=File(dir,"source.fingerprint")
        val destPcm=File(dir,"destination.fingerprint")
        var decoded:AudioFingerprint.Signature?=null
        var sourcePrefix:AudioFingerprint.PreparedPrefix?=null
        var prefixAttempted=false
        suspend fun getSourcePrefix():AudioFingerprint.PreparedPrefix? {
            if(!prefixAttempted) {
                prefixAttempted=true
                val input=decoded?.let(AudioFingerprint::readPrefix) ?: LocalAudioFingerprint.prefix(context,source)
                sourcePrefix=input?.let { AudioFingerprint.PreparedPrefix(it) }
            }
            return sourcePrefix
        }
        suspend fun candidatePrefix(candidate:LibraryOutput.Existing):AudioFingerprint.Prefix? {
            val key=candidate.uri.toString()
            val cached=prefixes[key]
            // Only cached negatives for a reliable current stamp. Positive candidates
            // always reopen and decode full audio regardless of this cache.
            if(cached!=null && LocalDocuments.stamp(context,candidate.uri)==cached.stamp)return cached.prefix
            prefixes.remove(key)
            val before=candidate.stamp
            val prefix=LocalAudioFingerprint.prefix(context,candidate.uri)
            if(prefix!=null && before!=null && LocalDocuments.stamp(context,candidate.uri)==before)
                prefixes.put(key,CachedPrefix(before,prefix))
            return prefix
        }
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

        fun remember(match:Match):Match {
            // Optional prioritization only. A failed hint write cannot change a verified match.
            if(!match.sameDocument)runCatching {
                catalog.remember(source,match.uri)
                sourceKey?.let { catalog.rememberReceipt(it,match.uri,match.stamp?:LocalDocuments.stamp(context,match.uri)) }
            }
            return match
        }

        suspend fun verify(row:DestinationCatalog.Row,header:LocalAudioFingerprint.Info?=row.info,preferName:Boolean=false):Match? {
            ctx.ensureActive()
            val current=row.generation==catalog.generation
            val candidate=row.document
            // Prior-generation rows are only a shortcut for positive matches. They cannot
            // exclude changed media; current inventory and fallback still run on a miss.
            if(!preferName && (header==null || header.channels!=info.channels ||
                    !AudioFingerprint.durationCandidate(info.durationUs,header.durationUs,2_500_000L)))return null
            if(current && compared[row.rid]!=null)return null
            if(info.format==target && sameDocument(source,candidate.uri))return Match(candidate.path,true,candidate.uri)
            report(1)
            // A broad duration candidate is usually unrelated. Decode only the first
            // 2.25s (reused across queue checks) and defer the long source decode.
            // Named paths keep their single-decoder fast route.
            if(!preferName && info.format!=target) {
                val inputPrefix=getSourcePrefix()
                if(inputPrefix!=null) {
                    val otherPrefix=candidatePrefix(candidate)
                    if(otherPrefix!=null && !AudioFingerprint.prefixCompatible(inputPrefix,otherPrefix){ctx.ensureActive()}) {
                        if(current)compared.put(row.rid,Unit)
                        return null
                    }
                }
            }
            val actual=LocalAudioFingerprint.info(context,candidate.uri)?:return null
            if(current)compared.put(row.rid,Unit)
            // Keep conservative header estimates within the widened prefilter. Tiny
            // MP3 padding differences do not merit a per-candidate SQLite write.
            if(current && !newOnly && (row.info==null || row.info.format!=actual.format ||
                    row.info.channels!=actual.channels || !AudioFingerprint.durationCandidate(row.info.durationUs,actual.durationUs,500_000L)))
                catalog.rowInfo(listOf(row to actual))
            if(actual.format!=target || actual.channels!=info.channels ||
                !AudioFingerprint.durationCandidate(info.durationUs,actual.durationUs))return null
            if(info.format==target){
                if(!hashed){inputHash=LocalAudioFingerprint.packetHash(context,source);hashed=true}
                val hash=inputHash
                val otherHash=hash?.let{LocalAudioFingerprint.packetHash(context,candidate.uri)}
                if(hash!=null && otherHash!=null && hash.contentEquals(otherHash))
                    return remember(Match(candidate.path,false,candidate.uri))
            }
            if(!decodeAttempted){decoded=LocalAudioFingerprint.decode(context,source,sourcePcm);decodeAttempted=true}
            val input=decoded?:return null
            val before=LocalDocuments.stamp(context,candidate.uri)
            val other=LocalAudioFingerprint.decode(context,candidate.uri,destPcm,comparePrefix=input)?:return null
            try {
                if(AudioFingerprint.matches(input,other){ctx.ensureActive()})
                    return remember(Match(candidate.path,false,candidate.uri,before?.takeIf{LocalDocuments.stamp(context,candidate.uri)==it}))
            } finally {destPcm.delete()}
            return null
        }

        suspend fun receiptMatch(tryMoved:Boolean):Match? {
            val key=sourceKey?:return null
            for(receipt in catalog.receipts(key)) {
                catalog.direct(receipt.destId)?.let { row->
                    if(!newOnly || catalog.isBatchOutput(row.rid))verify(row,preferName=true)?.let{return it}
                }
                if(tryMoved && !newOnly)receipt.stamp?.let { stamp->
                    // File providers can change document IDs after renaming/moving.
                    // Identical stamps merely prioritize potential copies; never prove one.
                    for(row in catalog.byStamp(stamp))verify(row,preferName=true)?.let{return it}
                }
            }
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
                receiptMatch(false)?.let{return it}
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
            // Previously verified source-to-destination route, useful for re-runs with
            // changed filenames/tags. This performs a fresh full verification, not trust.
            catalog.hinted(source)?.let { row -> verify(row,preferName=true)?.let{return it} }
            receiptMatch(inventoryComplete)?.let{return it}
            // Warm exact title lookup before touching the directory tree.
            named()?.let{return it}
            if(!inventoryComplete && !preferOrganized)directFiles(destination.root)?.let{return it}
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
            if(!inventoryComplete && preferOrganized)directFiles(destination.root)?.let{return it}
            // Inventory refresh is lazy, scoped, and paginated; do not rewalk after a full scan.
            while(!inventoryComplete){
                val folder=scanOne(hints,onFound=::report)
                if(folder==null){finishInventory();break}
                if(folder.titleMatch)named(folder.folder.id)?.let{return it}
            }
            // Retry receipt stamps after the refreshed inventory can see moved files.
            receiptMatch(true)?.let{return it}
            // All current files with unchanged headers are found by indexed duration range.
            var afterDuration=0L
            var afterId=0L
            while(true) {
                ctx.ensureActive()
                val page=catalog.nearby(info.durationUs,info.channels,afterDuration,afterId)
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
            // Index names first: many queue entries are exact artist/title hits. A
            // bounded 15-second warm-up must not spend its entire budget opening
            // every song header in the first few folders.
            while(true){
                coroutineContext.ensureActive()
                scanOne(hints)?:break
            }
            finishInventory()
            while(true){
                coroutineContext.ensureActive()
                val page=catalog.pending()
                if(page.isEmpty())break
                probePage(page)
            }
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

    fun added(uri:Uri,path:String,info:LocalAudioFingerprint.Info,parent:Uri,source:Uri,sourceKey:String?) {
        // An export already succeeded: a cache write failure must not relabel it failed.
        // Stop the following tracks instead of continuing with an incomplete inventory.
        try {
            val stamp=LocalDocuments.stamp(context,uri)
            catalog.added(LibraryOutput.Existing(uri,path,stamp),info,DocumentsContract.getDocumentId(parent))
            // Receipts are positive lookup hints on future batches only, even after a rename.
            runCatching {
                catalog.remember(source,uri)
                sourceKey?.let{catalog.rememberReceipt(it,uri,stamp)}
            }
        }
        catch(_:Exception){healthy=false}
    }
    fun saveCache(){if(!closed){closed=true;catalog.close()}}
    private fun sameDocument(a:Uri,b:Uri):Boolean =
        a==b || a.authority==b.authority && runCatching{DocumentsContract.getDocumentId(a)==DocumentsContract.getDocumentId(b)}.getOrDefault(false)
}
