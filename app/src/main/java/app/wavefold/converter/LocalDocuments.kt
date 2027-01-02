package app.wavefold.converter

import android.net.Uri
import android.content.Context
import android.provider.DocumentsContract
import android.provider.DocumentsContract.Document
import android.provider.OpenableColumns
import kotlinx.coroutines.ensureActive

internal object LocalDocuments {
    private val localAuthorities = setOf(
        "com.android.externalstorage.documents",
        "com.android.providers.downloads.documents",
        "com.android.providers.media.documents",
        "media",
    )
    fun allowed(uri: Uri) = uri.scheme == "content" && uri.authority in localAuthorities

    data class Stamp(val size: Long,val modified: Long)
    data class SourceInfo(val name: String?, val size: Long, val stamp: Stamp?)

    /** Reuse one provider query for filename, length and validation identity. Providers
     * which do not expose a reliable modification time retain the conservative fallback. */
    fun sourceInfo(context: Context, uri: Uri): SourceInfo? {
        fun query(withStamp: Boolean): SourceInfo? {
            val columns = if (withStamp) arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE, Document.COLUMN_LAST_MODIFIED)
                else arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE)
            return context.contentResolver.query(uri, columns, null, null, null)?.use { c ->
                if (!c.moveToFirst()) return@use null
                val size = if (c.isNull(1)) 0L else c.getLong(1)
                val stamp = if (withStamp && c.columnCount >= 3 && !c.isNull(2))
                    Stamp(size, c.getLong(2)).takeIf { it.size > 0 && it.modified > 0 } else null
                SourceInfo(c.getString(0), size, stamp)
            }
        }
        return runCatching { query(true) }.getOrNull()
            ?: runCatching { query(false) }.getOrNull()
    }

    /** Confirm the size of a newly exported local document after closing its writer. */
    fun documentSize(context:Context,uri:Uri):Long? {
        val stat=runCatching {
            context.contentResolver.openFileDescriptor(uri,"r")?.use { it.statSize.takeIf{n->n>=0L} }
        }.getOrNull()
        return stat ?: runCatching {
            context.contentResolver.query(uri,arrayOf(OpenableColumns.SIZE),null,null,null)?.use {
                if(it.moveToFirst() && !it.isNull(0))it.getLong(0).takeIf{n->n>=0L} else null
            }
        }.getOrNull()
    }

    // Missing or unreliable provider identity means no destructive cleanup.
    fun stamp(context: Context,uri: Uri): Stamp? = runCatching {
        context.contentResolver.query(uri,arrayOf(Document.COLUMN_SIZE,Document.COLUMN_LAST_MODIFIED),null,null,null)?.use {
            if (!it.moveToFirst() || it.isNull(0) || it.isNull(1)) null
            else Stamp(it.getLong(0),it.getLong(1)).takeIf { stamp -> stamp.size > 0 && stamp.modified > 0 }
        }
    }.getOrNull()

    /** Hash every byte of a stable authorized file; no decode or temporary file. */
    suspend fun verifiedHash(context:Context,uri:Uri,expected:Stamp?):String? {
        if(expected==null || stamp(context,uri)!=expected)return null
        val ctx=kotlin.coroutines.coroutineContext
        return try {
            val hash=context.contentResolver.openInputStream(uri)?.use {
                VerifiedContent.hash(it,expected.size) { ctx.ensureActive() }
            }
            hash?.takeIf { stamp(context,uri)==expected }
        } catch(e:kotlinx.coroutines.CancellationException){throw e}
        catch(_:Exception){null}
    }

    data class CleanupReceipt(val uri:String,val source:Stamp,val copy:Stamp,val digest:String)

    /** Receipt is created only by a successful new FLAC -> MP3 conversion.
     * Re-read the exported bytes immediately before removal; refuse changed files. */
    suspend fun cleanupConvertedFlac(context:Context,source:Uri,receipt:CleanupReceipt):Boolean {
        val copy=Uri.parse(receipt.uri)
        if(stamp(context,source)!=receipt.source)return false
        if(verifiedHash(context,copy,receipt.copy)!=receipt.digest)return false
        kotlin.coroutines.coroutineContext.ensureActive()
        return deleteVerifiedFlac(context,source,receipt.source,copy,receipt.copy)
    }

    private fun audioFormat(context:Context,uri:Uri):AudioConversionPolicy.Format? {
        val extractor=android.media.MediaExtractor()
        return try {
            extractor.setDataSource(context,uri,null)
            (0 until extractor.trackCount).firstNotNullOfOrNull {
                AudioConversionPolicy.fromMime(extractor.getTrackFormat(it).getString(android.media.MediaFormat.KEY_MIME))
            }
        } catch(_:Exception){null} finally {extractor.release()}
    }

    /** Explicit manual action on the selected source, never invoked by conversion
     * failure or filename collision. Require an unchanged, writable local document. */
    fun deleteSelectedOriginal(context:Context,source:Uri,expected:Stamp?):Boolean {
        if(!allowed(source) || expected==null || !DocumentsContract.isDocumentUri(context,source))return false
        val cr=context.contentResolver
        return runCatching {
            if(!cr.persistedUriPermissions.any{it.uri==source && it.isWritePermission})return@runCatching false
            if(stamp(context,source)!=expected)return@runCatching false
            val allowed=cr.query(source,arrayOf(Document.COLUMN_FLAGS),null,null,null)?.use {
                it.moveToFirst() && it.getInt(0) and Document.FLAG_SUPPORTS_DELETE != 0
            }==true
            allowed && stamp(context,source)==expected && DocumentsContract.deleteDocument(cr,source)
        }.getOrDefault(false)
    }

    private fun deleteVerifiedFlac(context: Context,source: Uri,sourceStamp: Stamp?,copy: Uri,copyStamp: Stamp?): Boolean {
        // Source must be explicitly selected and writable, not merely somewhere in a granted tree.
        if (!allowed(source) || !allowed(copy) || source == copy ||
            (source.authority == copy.authority && runCatching { DocumentsContract.getDocumentId(source)==DocumentsContract.getDocumentId(copy) }.getOrDefault(false)) || sourceStamp == null || copyStamp == null ||
            !DocumentsContract.isDocumentUri(context,source)) return false
        val cr = context.contentResolver
        if (!cr.persistedUriPermissions.any { it.uri == source && it.isWritePermission }) return false
        if (stamp(context,source) != sourceStamp || stamp(context,copy) != copyStamp) return false
        if (audioFormat(context,source) != AudioConversionPolicy.Format.FLAC ||
            audioFormat(context,copy) != AudioConversionPolicy.Format.MP3) return false
        val canDelete = runCatching {
            cr.query(source,arrayOf(Document.COLUMN_FLAGS),null,null,null)?.use {
                it.moveToFirst() && it.getInt(0) and Document.FLAG_SUPPORTS_DELETE != 0
            } == true
        }.getOrDefault(false)
        if (!canDelete || stamp(context,source) != sourceStamp || stamp(context,copy) != copyStamp) return false
        return runCatching { DocumentsContract.deleteDocument(cr,source) }.getOrDefault(false)
    }
}
