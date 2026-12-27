package app.wavefold.converter

/** Metadata read locally from a user-selected document. No audio or artwork bytes are retained here. */
internal data class Track(val title: String, val localUri: String, val artist: String? = null)
