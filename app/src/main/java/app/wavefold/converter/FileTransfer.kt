package app.wavefold.converter

import java.io.IOException
import java.nio.channels.FileChannel
import kotlin.coroutines.coroutineContext
import kotlinx.coroutines.ensureActive

/** Try bounded kernel-assisted transfers; leave input positioned for buffered fallback.
 * Unsupported descriptor operations before any write are a safe fallback only. */
internal object FileTransfer {
    suspend fun direct(source:FileChannel,target:FileChannel,onBytes:suspend(Long)->Unit={}):Long {
        val length=runCatching{source.size()}.getOrDefault(0L)
        val seekable=runCatching{source.position()==0L && target.position()==0L}.getOrDefault(false)
        if(!seekable || length<=0L)return 0L
        var copied=0L
        while(copied<length){
            coroutineContext.ensureActive()
            val n=try{source.transferTo(copied,minOf(4L*1024*1024,length-copied),target)}
            catch(e:IOException){
                if(copied==0L && runCatching{target.position()==0L}.getOrDefault(false))0L else throw e
            }
            if(n<=0L)break
            copied+=n
            onBytes(copied)
        }
        source.position(copied)
        return copied
    }
}
