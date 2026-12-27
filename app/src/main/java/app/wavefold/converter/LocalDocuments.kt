package app.wavefold.converter

import android.net.Uri

internal object LocalDocuments {
    private val localAuthorities = setOf(
        "com.android.externalstorage.documents",
        "com.android.providers.downloads.documents",
        "com.android.providers.media.documents",
        "media",
    )
    fun allowed(uri: Uri) = uri.scheme == "content" && uri.authority in localAuthorities
}
