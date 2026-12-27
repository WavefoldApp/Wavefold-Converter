package app.wavefold.converter

import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest

/** A bounded, lossless editor for recognized metadata containers.
 * Unchanged frames/atoms/comments are copied byte-for-byte. In-place edits
 * never change file length or move audio. MP3/FLAC may also be exported as a
 * new file when there is insufficient padding; no original is truncated.
 */
internal object LocalMetadataEdit {
    enum class Field { TITLE, ARTIST, ALBUM, ALBUM_ARTIST, GENRE, DATE, TRACK, DISC }
    enum class Format { ID3, FLAC, MP4, WAVE }
    data class Snapshot(val format: Format, val values: Map<Field,String>, val supported: Set<Field>,
                        val fingerprint: String, val canExport: Boolean)
    data class Change(val offset: Long,val before: ByteArray,val after: ByteArray) {
        val inPlace get() = before.size == after.size
    }
    data class Document(val snapshot: Snapshot, private val patcher: (Map<Field,String>) -> Change?) {
        fun plan(values: Map<Field,String>): Change? {
            val updates=values.filter { (k,v) -> k in snapshot.supported && v!=snapshot.values[k].orEmpty() }
            if(updates.isEmpty() || updates.values.any{it.length>1024||it.contains('\u0000')})return null
            return patcher(updates)
        }
    }
    // Album-level edits exclude title and track number, which identify individual tracks.
    val batchFields=setOf(Field.ARTIST,Field.ALBUM,Field.ALBUM_ARTIST,Field.GENRE,Field.DATE,Field.DISC)
    enum class BatchDisposition { CHANGE, UNCHANGED, UNSUPPORTED, COPY_REQUIRED }
    fun batchDisposition(document:Document, values:Map<Field,String>):BatchDisposition {
        if(values.isEmpty()||values.keys.any{it !in batchFields||it !in document.snapshot.supported})return BatchDisposition.UNSUPPORTED
        if(values.all{(f,v)->v==document.snapshot.values[f].orEmpty()})return BatchDisposition.UNCHANGED
        val change=document.plan(values)?:return BatchDisposition.UNSUPPORTED
        return if(change.inPlace)BatchDisposition.CHANGE else BatchDisposition.COPY_REQUIRED
    }
    private const val MAX = 8*1024*1024
    private val textFields = Field.entries.toSet()
    private fun ByteArray.u(i:Int)=this[i].toInt() and 255
    private fun ByteArray.ascii(i:Int,n:Int)=String(this,i,n,Charsets.ISO_8859_1)
    private fun ByteArray.int(i:Int,order:ByteOrder=ByteOrder.BIG_ENDIAN)=ByteBuffer.wrap(this,i,4).order(order).int
    private fun be(n:Int)=ByteBuffer.allocate(4).putInt(n).array()
    private fun le(n:Int)=ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(n).array()
    private fun sync(b:ByteArray,at:Int):Int? = if((at until at+4).any{b.u(it)>127})null else (at until at+4).fold(0){n,i->(n shl 7) or b.u(i)}
    private fun sync(n:Int)=byteArrayOf((n shr 21).toByte(),(n shr 14 and 127).toByte(),(n shr 7 and 127).toByte(),(n and 127).toByte())
    private fun digest(b:ByteArray)=MessageDigest.getInstance("SHA-256").digest(b).joinToString(""){"%02x".format(it.toInt() and 255)}
    private fun frameText(b:ByteArray):String? {
        if(b.isEmpty())return null
        val c=when(b.u(0)){0->Charsets.ISO_8859_1;1->Charsets.UTF_16;2->Charsets.UTF_16BE;3->Charsets.UTF_8;else->return null}
        return String(b,1,b.size-1,c).trimEnd('\u0000').replace("\u0000","; ")
    }
    private fun bytes(out:ByteArrayOutputStream)=out.toByteArray()
    fun open(size:Long, read:(Long,Int)->ByteArray?):Document?=runCatching {
        if(size<12)return@runCatching null
        val h=read(0,12)?:return@runCatching null
        when {
            h.ascii(0,3)=="ID3" -> id3(size,read,0L,Format.ID3)
            h.ascii(0,4)=="fLaC" -> flac(size,read)
            h.ascii(4,4)=="ftyp" -> mp4(size,read)
            h.ascii(0,4)=="RIFF" && h.ascii(8,4)=="WAVE" -> wav(size,read)
            // Raw MPEG Layer III without an ID3 tag: new-file export only.
            h.u(0)==255 && (h.u(1) and 224)==224 && (h.u(1) and 6)==2 &&
                ((h.u(1) ushr 3) and 3)!=1 && ((h.u(2) ushr 4) and 15) in 1..14 &&
                ((h.u(2) ushr 2) and 3)!=3 -> rawMp3(size,h)
            else -> null
        }
    }.getOrNull()
    private fun rawMp3(size:Long,head:ByteArray):Document {
        val names=mapOf(Field.TITLE to "TIT2",Field.ARTIST to "TPE1",Field.ALBUM to "TALB",Field.ALBUM_ARTIST to "TPE2",Field.GENRE to "TCON",Field.DATE to "TDRC",Field.TRACK to "TRCK",Field.DISC to "TPOS")
        val identity=digest(head+ByteBuffer.allocate(8).putLong(size).array())
        return Document(Snapshot(Format.ID3,emptyMap(),textFields,identity,true)){updates->
            val body=ByteArrayOutputStream()
            updates.forEach{(f,v)->if(v.isNotBlank()){
                val payload=byteArrayOf(3)+v.toByteArray(Charsets.UTF_8)
                body.write(names.getValue(f).toByteArray());body.write(sync(payload.size));body.write(byteArrayOf(0,0));body.write(payload)
            }}
            val payload=body.toByteArray();val cap=payload.size+1024
            Change(0,byteArrayOf(),"ID3".toByteArray()+byteArrayOf(4,0,0)+sync(cap)+payload.copyOf(cap))
        }
    }
    private data class Frame(val field:Field?,val raw:ByteArray,val text:String?)
    // ID3v2.2/v2.3 use tag-level unsynchronisation. Refuse malformed
    // escape sequences; roundtrip so an unknown frame cannot lose data.
    private fun unsyncDecode(body:ByteArray):ByteArray {
        val out=ByteArrayOutputStream();var i=0
        while(i<body.size){val v=body.u(i++);out.write(v)
            if(v==255&&i<body.size&&body.u(i)==0)i++
        }
        return bytes(out)
    }
    private fun unsyncEncode(body:ByteArray):ByteArray {
        val out=ByteArrayOutputStream()
        for(i in body.indices){val v=body.u(i);out.write(v)
            if(v==255&&(i+1==body.size||body.u(i+1)==0||body.u(i+1)>=224))out.write(0)
        }
        return bytes(out)
    }
    private fun id3(size:Long,read:(Long,Int)->ByteArray?,offset:Long,format:Format,limit:Long=size):Document? {
        val header=read(offset,10)?:return null
        if(header.ascii(0,3)!="ID3")return null
        val version=header.u(3);val flags=header.u(5)
        if(version !in 2..4)return null
        // Experimental, compressed, and ID3v2.4 footer/extended-header layouts
        // remain read-only until their structural invariants are supported.
        if((flags and (if(version==2)0x80 else if(version==3)0xC0 else 0))!=flags)return null
        val unsync=flags and 0x80!=0
        val cap=sync(header,6)?:return null
        if(cap !in 0..MAX || offset+10+cap>size || offset+10+cap>limit)return null
        val old=read(offset,10+cap)?:return null
        val encodedBody=old.copyOfRange(10,old.size)
        val body=if(unsync)unsyncDecode(encodedBody) else encodedBody
        if(unsync&&!unsyncEncode(body).contentEquals(encodedBody))return null
        var pos=0
        var extended:ByteArray?=null
        if(version==3&&flags and 0x40!=0){
            if(body.size<10||body.int(0)!=6||body.u(4)!=0||body.u(5)!=0)return null // no CRC
            val padding=body.int(6)
            if(padding<0||padding>body.size-10)return null
            extended=body.copyOfRange(0,10);pos=10
        }
        val ids=if(version==2)mapOf(Field.TITLE to "TT2",Field.ARTIST to "TP1",Field.ALBUM to "TAL",Field.ALBUM_ARTIST to "TP2",Field.GENRE to "TCO",Field.DATE to "TYE",Field.TRACK to "TRK",Field.DISC to "TPA")
          else mapOf(Field.TITLE to "TIT2",Field.ARTIST to "TPE1",Field.ALBUM to "TALB",Field.ALBUM_ARTIST to "TPE2",Field.GENRE to "TCON",Field.DATE to if(version==3)"TYER" else "TDRC",Field.TRACK to "TRCK",Field.DISC to "TPOS")
        val rev=ids.entries.associate{it.value to it.key}
        val frames=ArrayList<Frame>()
        val nameLength=if(version==2)3 else 4
        val frameHeader=if(version==2)6 else 10
        while(pos+frameHeader<=body.size && body[pos]!=0.toByte()) {
            val name=body.ascii(pos,nameLength)
            if(!name.all{it in 'A'..'Z'||it in '0'..'9'})return null
            val n=when(version){2->(body.u(pos+3) shl 16) or (body.u(pos+4) shl 8) or body.u(pos+5);4->sync(body,pos+4)?:return null;else->body.int(pos+4)}
            if(n<0||n>body.size-pos-frameHeader)return null
            val field=rev[name]
            val raw=body.copyOfRange(pos,pos+frameHeader+n)
            val t=if(field!=null && (version==2||body.u(pos+8)==0 && body.u(pos+9)==0))
                if(n==0)"" else frameText(body.copyOfRange(pos+frameHeader,pos+frameHeader+n)) else null
            frames.add(Frame(field,raw,t));pos+=frameHeader+n
        }
        if((pos until body.size).any{body[it]!=0.toByte()})return null
        if(extended!=null&&extended.int(6)!=body.size-pos)return null
        val supported=textFields.filterNot{f->frames.any{it.field==f&&it.text==null}}.toSet()
        val values=frames.filter{it.field!=null&&it.text!=null}.groupBy{it.field!!}.mapValues{(_,v)->v.joinToString("; "){it.text!!}}
        val snap=Snapshot(format,values,supported,digest(old),format==Format.ID3)
        return Document(snap){ updates ->
            if(version<4 && updates[Field.DATE]?.let{it.isNotEmpty()&&!it.matches(Regex("[0-9]{4}"))}==true)return@Document null
            val result=ByteArrayOutputStream()
            val done=HashSet<Field>()
            fun add(f:Field,v:String){
                if(!done.add(f)||v.isBlank())return
                val payload=if(version<4)byteArrayOf(1)+v.toByteArray(Charsets.UTF_16) else byteArrayOf(3)+v.toByteArray(Charsets.UTF_8)
                result.write(ids.getValue(f).toByteArray())
                when(version){
                    2->result.write(byteArrayOf((payload.size shr 16).toByte(),(payload.size shr 8).toByte(),payload.size.toByte()))
                    3->result.write(be(payload.size))
                    else->result.write(sync(payload.size))
                }
                if(version!=2)result.write(byteArrayOf(0,0))
                result.write(payload)
            }
            for(frame in frames) {
                val field=frame.field
                if(field!=null&&updates.containsKey(field))add(field,updates.getValue(field))
                else result.write(frame.raw)
            }
            updates.forEach(::add)
            val framesBody=bytes(result)
            // Strip a non-CRC extended header and tag-level unsync encoding.
            // All frame payloads are preserved in their original logical form.
            val capacity=if(framesBody.size<=cap)cap else if(format==Format.ID3)(framesBody.size+1024).coerceAtMost(MAX) else return@Document null
            if(capacity<framesBody.size)return@Document null
            val after=old.copyOfRange(0,6).also{it[5]=0}+sync(capacity)+framesBody.copyOf(capacity)
            Change(offset,old,after)
        }
    }
    private data class Block(val type:Int,val body:ByteArray)
    private fun blockHeader(type:Int,n:Int,last:Boolean)=byteArrayOf((type or if(last)128 else 0).toByte(),(n shr 16).toByte(),(n shr 8).toByte(),n.toByte())
    private fun flac(size:Long,read:(Long,Int)->ByteArray?):Document? {
        var at=4L; val blocks=ArrayList<Block>(); var last=false
        while(!last && blocks.size<128) {
            val h=read(at,4)?:return null
            val n=(h.u(1) shl 16)or(h.u(2) shl 8)or h.u(3)
            if(at+4+n>size||at+4+n>MAX)return null
            last=h.u(0) and 128!=0
            blocks.add(Block(h.u(0)and 127,read(at+4,n)?:return null));at+=4+n
        }
        if(!last||blocks.firstOrNull()?.type!=0||blocks.count{it.type==4}>1)return null
        val old=read(0,at.toInt())?:return null
        val comments=blocks.firstOrNull{it.type==4}?.body
        val vendor:ByteArray
        val fields=ArrayList<ByteArray>()
        if(comments!=null){
            if(comments.size<8)return null
            val len=comments.int(0,ByteOrder.LITTLE_ENDIAN)
            if(len<0||len>comments.size-8)return null
            vendor=comments.copyOfRange(4,4+len)
            var p=4+len;val count=comments.int(p,ByteOrder.LITTLE_ENDIAN);p+=4
            if(count !in 0..4096)return null
            repeat(count){
                if(p+4>comments.size)return null
                val n=comments.int(p,ByteOrder.LITTLE_ENDIAN);p+=4
                if(n<0||n>comments.size-p)return null
                fields.add(comments.copyOfRange(p,p+n));p+=n
            }
            if(p!=comments.size)return null
        }else vendor="Wavefold".toByteArray()
        val names=mapOf(Field.TITLE to "TITLE",Field.ARTIST to "ARTIST",Field.ALBUM to "ALBUM",Field.ALBUM_ARTIST to "ALBUMARTIST",Field.GENRE to "GENRE",Field.DATE to "DATE",Field.TRACK to "TRACKNUMBER",Field.DISC to "DISCNUMBER")
        val rev=names.entries.associate{it.value to it.key}+mapOf("ALBUM ARTIST" to Field.ALBUM_ARTIST)
        fun f(bytes:ByteArray)=rev[String(bytes,Charsets.UTF_8).substringBefore('=').uppercase(java.util.Locale.ROOT)]
        val values=fields.mapNotNull{raw->f(raw)?.let{it to String(raw,Charsets.UTF_8).substringAfter('=',"")}}.groupBy{it.first}.mapValues{(_,v)->v.joinToString("; "){it.second}}
        return Document(Snapshot(Format.FLAC,values,textFields,digest(old),true)){updates->
            val revised=ArrayList<ByteArray>();val done=HashSet<Field>()
            fun add(k:Field,v:String){if(done.add(k)&&v.isNotBlank())revised.add((names.getValue(k)+"="+v).toByteArray())}
            for(raw in fields){
                val key=f(raw)
                if(key!=null&&updates.containsKey(key))add(key,updates.getValue(key)) else revised.add(raw)
            }
            updates.forEach(::add)
            val body=ByteArrayOutputStream()
            body.write(le(vendor.size));body.write(vendor);body.write(le(revised.size))
            for(raw in revised){body.write(le(raw.size));body.write(raw)}
            val newComment=Block(4,bytes(body))
            val edited=blocks.filter{it.type!=1}.map{if(it.type==4)newComment else it}.toMutableList()
            if(edited.none{it.type==4})edited.add(newComment)
            val base=4+edited.sumOf{4+it.body.size}
            val space=old.size-base
            if(space>=4)edited.add(Block(1,ByteArray(space-4)))
            else if(space!=0)edited.add(Block(1,ByteArray(1024)))
            if(edited.any{it.body.size>0xffffff} || 4+edited.sumOf{4L+it.body.size}>MAX)return@Document null
            val out=ByteArrayOutputStream();out.write("fLaC".toByteArray())
            edited.forEachIndexed{i,b->out.write(blockHeader(b.type,b.body.size,i==edited.lastIndex));out.write(b.body)}
            Change(0,old,bytes(out))
        }
    }
    /** RIFF/WAVE embedded ID3 only; preserve every chunk outside this tag. */
    private fun wav(size:Long,read:(Long,Int)->ByteArray?):Document? {
        var at=12L
        repeat(4096) {
            if(at+8>size)return null
            val header=read(at,8)?:return null
            val n=header.int(4,ByteOrder.LITTLE_ENDIAN).toLong() and 0xffffffffL
            if(at+8+n>size)return null
            if(header.ascii(0,4).equals("id3 ",true))return id3(size,read,at+8,Format.WAVE,at+8+n)
            at+=8+n+(n and 1)
        }
        return null
    }
    private data class Box(val pos:Int,val n:Int,val type:String){val end get()=pos+n}
    private fun boxes(b:ByteArray,start:Int,end:Int):List<Box>? {
        var p=start;val rows=ArrayList<Box>()
        while(p<end){if(p+8>end)return null;val n=b.int(p);if(n<8||n>end-p)return null;rows.add(Box(p,n,b.ascii(p+4,4)));p+=n}
        return rows
    }
    private fun box(type:String,body:ByteArray)=be(body.size+8)+type.toByteArray(Charsets.ISO_8859_1)+body
    private fun mp4(size:Long,read:(Long,Int)->ByteArray?):Document? {
        var at=0L
        repeat(512){
            if(at+8>size)return null
            val h=read(at,8)?:return null
            val n=h.int(0)
            if(n<8||at+n>size)return null
            if(h.ascii(4,4)=="moov"&&n<=MAX){
                val old=read(at,n)?:return null
                val udta=boxes(old,8,n)?.singleOrNull{it.type=="udta"}?:return null
                val meta=boxes(old,udta.pos+8,udta.end)?.singleOrNull{it.type=="meta"}?:return null
                val children=boxes(old,meta.pos+12,meta.end)?:return null
                val ilst=children.singleOrNull{it.type=="ilst"}?:return null
                val items=boxes(old,ilst.pos+8,ilst.end)?:return null
                val names=mapOf(Field.TITLE to "©nam",Field.ARTIST to "©ART",Field.ALBUM to "©alb",Field.ALBUM_ARTIST to "aART",Field.GENRE to "©gen",Field.DATE to "©day",Field.TRACK to "trkn",Field.DISC to "disk")
                val rev=names.entries.associate{it.value to it.key}
                val values=mutableMapOf<Field,String>();val supported=textFields.toMutableSet()
                for(item in items){
                    val field=rev[item.type]?:continue
                    val data=boxes(old,item.pos+8,item.end)?.singleOrNull{it.type=="data" && it.end==item.end && it.pos==item.pos+8}
                    if(data==null||data.n<16){supported.remove(field);continue}
                    val raw=old.copyOfRange(data.pos+16,data.end)
                    if(field==Field.TRACK||field==Field.DISC){
                        if(raw.size !in 6..8){supported.remove(field);continue}
                        val number=(raw.u(2)shl 8)or raw.u(3);val total=(raw.u(4)shl 8)or raw.u(5)
                        values[field]=if(total>0)"$number/$total" else number.toString()
                    }else if(old.int(data.pos+8)==1)values[field]=String(raw,Charsets.UTF_8).trimEnd('\u0000')
                    else supported.remove(field)
                }
                val pos=at
                return Document(Snapshot(Format.MP4,values,supported,digest(old),false)){updates->
                    val out=ByteArrayOutputStream();val done=HashSet<Field>()
                    fun add(k:Field,v:String){
                        if(!done.add(k)||v.isBlank())return
                        val payload=if(k==Field.TRACK||k==Field.DISC){
                            val nums=v.split('/')
                            val a=nums.firstOrNull()?.toIntOrNull()?:error("number")
                            val b=nums.getOrNull(1)?.toIntOrNull()?:0
                            require(nums.size<=2&&a in 1..65535&&b in 0..65535)
                            val buf=byteArrayOf(0,0,(a shr 8).toByte(),a.toByte(),(b shr 8).toByte(),b.toByte())
                            if(k==Field.TRACK)buf+byteArrayOf(0,0)else buf
                        }else v.toByteArray(Charsets.UTF_8)
                        out.write(box(names.getValue(k),box("data",be(if(k==Field.TRACK||k==Field.DISC)0 else 1)+be(0)+payload)))
                    }
                    runCatching {
                        for(item in items){
                            if(item.type=="free")continue
                            val f=rev[item.type]
                            if(f!=null&&updates.containsKey(f))add(f,updates.getValue(f)) else out.write(old,item.pos,item.n)
                        }
                        updates.forEach(::add)
                        val body=bytes(out)
                        val pad=children.getOrNull(children.indexOf(ilst)+1)?.takeIf{it.type=="free"}
                        val end=pad?.end?:ilst.end
                        val capacity=end-ilst.pos
                        val remaining=capacity-8-body.size
                        if(remaining<0||remaining in 1..7)return@runCatching null
                        val after=if(remaining==0)box("ilst",body)else box("ilst",body)+box("free",ByteArray(remaining-8))
                        Change(pos+ilst.pos,old.copyOfRange(ilst.pos,end),after)
                    }.getOrNull()
                }
            }
            at+=n
        }
        return null
    }
}
