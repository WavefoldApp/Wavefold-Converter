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
import kotlinx.coroutines.launch
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.channels.Channel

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
    private var scannedFiles=0L
    private var scannedFolders=0L
    private var prefixHits=0L
    private var rejectionHits=0L
    private var prefixDecodes=0L
    private var fullDecodes=0L
    private var proofHits=0L
    fun timingSummary()="scanned_files=$scannedFiles scanned_folders=$scannedFolders prefix_cache_hits=$prefixHits rejection_hits=$rejectionHits prefix_decodes=$prefixDecodes full_decodes=$fullDecodes proof_hits=$proofHits"
    private var closed=false
    private data class CachedPrefix(val stamp:LocalDocuments.Stamp,val prefix:AudioFingerprint.Prefix)
    private val prefixes=ValidationCache<String,CachedPrefix>(8*1024*1024){it.prefix.bytes+128}
    private data class ComparedPair(val source:String,val destination:String)
    private data class ComparedStamps(val source:LocalDocuments.Stamp,val destination:LocalDocuments.Stamp)
    // Share definite acoustic rejections between the quick and exhaustive queue passes.
    private val rejectedPairs=ValidationCache<ComparedPair,ComparedStamps>(8192){1}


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
            scannedFiles+=files.size
            onFound(files.size)
        }
        catalog.completeDirectory(folder.id)
        scannedFolders++
        return Scanned(folder,named)
    }

    private sealed interface ScanEvent {
        data class Page(val folder:DestinationCatalog.Directory,val files:List<LibraryOutput.Existing>,
                        val folders:List<DestinationCatalog.Directory>):ScanEvent
        data class Done(val folder:DestinationCatalog.Directory):ScanEvent
    }

    /** Parallel provider enumeration, one serialized SQL writer. At most three open
     * cursors and two queued pages: no library-sized list, no cross-thread DB state.
     * A directory becomes done only after every one of its pages was committed. */
    private suspend fun scanBatch(hints:DestinationSearchHints,onFound:suspend(Int)->Unit={}):List<Scanned> = coroutineScope {
        val limit=if(Runtime.getRuntime().availableProcessors()>=4)3 else 2
        val dirs=catalog.nextDirectories(limit)
        if(dirs.isEmpty())return@coroutineScope emptyList()
        val events=Channel<ScanEvent>(capacity=2)
        val jobs=dirs.map { folder->
            val providerFolder=catalog.folder(folder)
            launch(Dispatchers.IO) {
                val ctx=coroutineContext
                destination.scanFolder(providerFolder,target,{ctx.ensureActive()}) { files,folders->
                    events.send(ScanEvent.Page(folder,files.toList(),folders.toList()))
                }
                events.send(ScanEvent.Done(folder))
            }
        }
        launch { jobs.joinAll();events.close() }
        val named=HashSet<String>()
        val scanned=ArrayList<Scanned>(dirs.size)
        try {
            for(event in events)when(event){
                is ScanEvent.Page->{
                    if(event.folder.id !in named && hints.titleKeys.isNotEmpty() &&
                        event.files.any{DestinationSearchHints.normalizedTitle(it.path.substringAfterLast('/')) in hints.titleKeys})
                        named.add(event.folder.id)
                    catalog.discover(event.folder.id,event.files,event.folders,hints)
                    scannedFiles+=event.files.size
                    onFound(event.files.size)
                }
                is ScanEvent.Done->{
                    catalog.completeDirectory(event.folder.id)
                    scannedFolders++
                    scanned.add(Scanned(event.folder,event.folder.id in named))
                }
            }
        }finally{events.cancel()}
        scanned
    }

    private fun finishInventory() {
        if(!inventoryComplete) { catalog.completeScan();inventoryComplete=true }
    }

    suspend fun find(source:Uri,info:LocalAudioFingerprint.Info,hints:DestinationSearchHints,
                     onChecked:suspend(Int)->Unit={}, newOnly:Boolean=false, sourceKey:String?=null, fastOnly:Boolean=false):Match? {
        val ctx=coroutineContext
        // At most 8192 exact IDs in RAM; evicted rows may be rechecked, never silently skipped.
        val compared=ValidationCache<Long,Unit>(8192){1}
        val sourcePcm=File(dir,"source.fingerprint")
        val destPcm=File(dir,"destination.fingerprint")
        var decoded:AudioFingerprint.Signature?=null
        // Only a live complete SHA-256 pair can reuse a previous decoded match.
        // A moved/retagged or replaced file simply falls back to normal verification.
        val proofEnabled=sourceKey!=null && info.format!=target
        val sourceStamp=if(proofEnabled)LocalDocuments.stamp(context,source) else null
        var sourceHashAttempted=false
        var sourceContentHash:String?=null
        var decodedContentHash:String?=null
        val knownProofs by lazy { if(proofEnabled)catalog.previousProofs(requireNotNull(sourceKey))else emptyList() }
        suspend fun sourceHash():String? {
            if(!sourceHashAttempted){
                sourceHashAttempted=true
                sourceContentHash=LocalDocuments.verifiedHash(context,source,sourceStamp)
            }
            return sourceContentHash
        }
        var sourcePrefix:AudioFingerprint.PreparedPrefix?=null
        var prefixAttempted=false
        var sourcePrefixKey:String?=null
        suspend fun getSourcePrefix():AudioFingerprint.PreparedPrefix? {
            if(!prefixAttempted) {
                prefixAttempted=true
                val input=decoded?.let(AudioFingerprint::readPrefix) ?: run {
                    prefixDecodes++
                    LocalAudioFingerprint.prefix(context,source)
                }
                sourcePrefix=input?.let { AudioFingerprint.PreparedPrefix(it) }
                sourcePrefixKey=sourcePrefix?.let(PrefixStorage::key)
            }
            return sourcePrefix
        }
        suspend fun candidatePrefix(candidate:LibraryOutput.Existing,before:LocalDocuments.Stamp?):AudioFingerprint.Prefix? {
            val key=candidate.uri.toString()
            val cached=prefixes[key]
            // Read a live stamp before trusting either cache. A match still reopens and
            // fully decodes both recordings; this only avoids repeated prefix decoding.
            if(cached!=null && before==cached.stamp){prefixHits++;return cached.prefix}
            prefixes.remove(key)
            val id=DocumentsContract.getDocumentId(candidate.uri)
            if(before!=null) {
                catalog.savedPrefix(id,before)?.let {
                    prefixHits++
                    prefixes.put(key,CachedPrefix(before,it))
                    return it
                }
            }
            prefixDecodes++
            val prefix=LocalAudioFingerprint.prefix(context,candidate.uri)
            if(prefix!=null && before!=null && LocalDocuments.stamp(context,candidate.uri)==before) {
                prefixes.put(key,CachedPrefix(before,prefix))
                catalog.rememberPrefix(id,before,prefix)
            }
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
                catalog.rememberMatch(source,match.uri,sourceKey,match.stamp?:LocalDocuments.stamp(context,match.uri))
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
            // A stale header is only a rejection hint if its live document stamp
            // still matches; otherwise fall through and inspect the real stream.
            if(preferName && header!=null && candidate.stamp!=null &&
                (header.channels!=info.channels || !AudioFingerprint.durationCandidate(info.durationUs,header.durationUs,2_500_000L)) &&
                LocalDocuments.stamp(context,candidate.uri)==candidate.stamp)return null
            report(1)
            val id=DocumentsContract.getDocumentId(candidate.uri)
            val pair=ComparedPair(source.toString(),id)
            rejectedPairs[pair]?.let{rejected->
                if(LocalDocuments.stamp(context,source)==rejected.source &&
                    LocalDocuments.stamp(context,candidate.uri)==rejected.destination){
                    if(current)compared.put(row.rid,Unit)
                    return null
                }
                rejectedPairs.remove(pair)
            }
            // Try known proofs before opening either decoder. Both files are read end-to-end
            // and validated by current stable stamps. Missing/changed proofs are only misses.
            val oldProofs=if(proofEnabled && preferName){
                val direct=catalog.verifiedContent(requireNotNull(sourceKey),id)
                if(direct!=null)listOf(direct) else knownProofs
            }else emptyList()
            var destinationStamp:LocalDocuments.Stamp?=null
            var destinationHash:String?=null
            if(oldProofs.isNotEmpty() && sourceStamp!=null){
                destinationStamp=LocalDocuments.stamp(context,candidate.uri)
                val input=sourceHash()
                if(oldProofs.any{it.source==input} && destinationStamp!=null){
                    destinationHash=LocalDocuments.verifiedHash(context,candidate.uri,destinationStamp)
                    if(oldProofs.any{VerifiedContent.matches(it,input,destinationHash)} &&
                        LocalDocuments.stamp(context,source)==sourceStamp && LocalDocuments.stamp(context,candidate.uri)==destinationStamp){
                        proofHits++
                        return remember(Match(candidate.path,false,candidate.uri,destinationStamp))
                    }
                }
            }
            // A broad duration candidate is usually unrelated. Decode only the first
            // 2.25s (reused across queue checks) and defer the long source decode.
            // Named paths keep their single-decoder fast route.
            if(!preferName && info.format!=target) {
                val inputPrefix=getSourcePrefix()
                if(inputPrefix!=null) {
                    val stamp=LocalDocuments.stamp(context,candidate.uri)
                    val id=DocumentsContract.getDocumentId(candidate.uri)
                    val sourceHash=sourcePrefixKey
                    if(stamp!=null && sourceHash!=null && catalog.rejected(sourceHash,id,stamp)) {
                        rejectionHits++
                        if(current)compared.put(row.rid,Unit)
                        return null
                    }
                    val otherPrefix=candidatePrefix(candidate,stamp)
                    if(otherPrefix!=null && !AudioFingerprint.prefixCompatible(inputPrefix,otherPrefix){ctx.ensureActive()}) {
                        if(current)compared.put(row.rid,Unit)
                        if(stamp!=null && sourceHash!=null && LocalDocuments.stamp(context,candidate.uri)==stamp)
                            catalog.rememberRejection(sourceHash,id,stamp)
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
            // Establish the exact compressed bytes before decoding. Only fully verified
            // audio plus an unchanged full digest after decoding can create a proof.
            if(!decodeAttempted){
                // Broad duration candidates must not incur extra whole-file hashing.
                decodedContentHash=if(proofEnabled && preferName)sourceHash()else null
                fullDecodes++;decoded=LocalAudioFingerprint.decode(context,source,sourcePcm);decodeAttempted=true
            }
            val input=decoded?:return null
            val before=LocalDocuments.stamp(context,candidate.uri)
            val priorHash=if(proofEnabled && preferName && before!=null){
                if(before==destinationStamp && destinationHash!=null)destinationHash
                else LocalDocuments.verifiedHash(context,candidate.uri,before)
            }else null
            fullDecodes++
            val other=LocalAudioFingerprint.decode(context,candidate.uri,destPcm,comparePrefix=input)?:return null
            try {
                if(AudioFingerprint.matches(input,other){ctx.ensureActive()}) {
                    if(proofEnabled && decodedContentHash!=null && priorHash!=null &&
                        LocalDocuments.verifiedHash(context,source,sourceStamp)==decodedContentHash &&
                        LocalDocuments.verifiedHash(context,candidate.uri,before)==priorHash) {
                        catalog.rememberVerifiedContent(requireNotNull(sourceKey),id,VerifiedContent.Proof(requireNotNull(decodedContentHash),priorHash))
                    }
                    return remember(Match(candidate.path,false,candidate.uri,before?.takeIf{LocalDocuments.stamp(context,candidate.uri)==it}))
                }
                if(sourceStamp!=null && before!=null && LocalDocuments.stamp(context,source)==sourceStamp &&
                    LocalDocuments.stamp(context,candidate.uri)==before)rejectedPairs.put(pair,ComparedStamps(sourceStamp,before))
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
            if(fastOnly){
                // Across the entire input queue, use index/known paths first. Never
                // let an inconclusive lookup trigger a recursive scan in this pass.
                if(!inventoryComplete)for(folder in destination.directFolders(hints)){
                    ctx.ensureActive()
                    directFiles(catalog.folder(folder))?.let{return it}
                }
                if(!inventoryComplete && preferOrganized)directFiles(destination.root)?.let{return it}
                return null
            }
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
                val folders=scanBatch(hints,::report)
                if(folders.isEmpty()){finishInventory();break}
                for(folder in folders)if(folder.titleMatch)named(folder.folder.id)?.let{return it}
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
                if(scanBatch(hints).isEmpty())break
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
                catalog.rememberMatch(source,uri,sourceKey,stamp)
            }
        }
        catch(_:Exception){healthy=false}
    }
    fun saveCache(){if(!closed){closed=true;catalog.close()}}
    private fun sameDocument(a:Uri,b:Uri):Boolean =
        a==b || a.authority==b.authority && runCatching{DocumentsContract.getDocumentId(a)==DocumentsContract.getDocumentId(b)}.getOrDefault(false)
}
