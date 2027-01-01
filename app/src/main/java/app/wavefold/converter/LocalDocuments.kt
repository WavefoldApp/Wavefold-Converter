package app.wavefold.converter

import android.net.Uri
import android.content.Context
import android.provider.DocumentsContract
import android.provider.DocumentsContract.Document

internal object LocalDocuments {
    private val localAuthorities = setOf(
        "com.android.externalstorage.documents",
        "com.android.providers.downloads.documents",
        "com.android.providers.media.documents",
        "media",
    )
    fun allowed(uri: Uri) = uri.scheme == "content" && uri.authority in localAuthorities

    data class Stamp(val size: Long,val modified: Long)
    // Missing or unreliable provider identity means no destructive cleanup.
    fun stamp(context: Context,uri: Uri): Stamp? = runCatching {
        context.contentResolver.query(uri,arrayOf(Document.COLUMN_SIZE,Document.COLUMN_LAST_MODIFIED),null,null,null)?.use {
            if (!it.moveToFirst() || it.isNull(0) || it.isNull(1)) null
            else Stamp(it.getLong(0),it.getLong(1)).takeIf { stamp -> stamp.size > 0 && stamp.modified > 0 }
        }
    }.getOrNull()

    fun deleteVerifiedFlac(context: Context,source: Uri,sourceStamp: Stamp?,copy: Uri,copyStamp: Stamp?): Boolean {
        // Source must be explicitly selected and writable, not merely somewhere in a granted tree.
        if (!allowed(source) || source == copy || sourceStamp == null || copyStamp == null ||
            !DocumentsContract.isDocumentUri(context,source)) return false
        val cr = context.contentResolver
        if (!cr.persistedUriPermissions.any { it.uri == source && it.isWritePermission }) return false
        if (stamp(context,source) != sourceStamp || stamp(context,copy) != copyStamp) return false
        if (LocalAudioFingerprint.info(context,source)?.format != AudioConversionPolicy.Format.FLAC ||
            LocalAudioFingerprint.info(context,copy)?.format != AudioConversionPolicy.Format.MP3) return false
        val canDelete = runCatching {
            cr.query(source,arrayOf(Document.COLUMN_FLAGS),null,null,null)?.use {
                it.moveToFirst() && it.getInt(0) and Document.FLAG_SUPPORTS_DELETE != 0
            } == true
        }.getOrDefault(false)
        if (!canDelete || stamp(context,source) != sourceStamp || stamp(context,copy) != copyStamp) return false
        return runCatching { DocumentsContract.deleteDocument(cr,source) }.getOrDefault(false)
    }
}
