package app.wavefold.converter

/** Metadata read locally from a user-selected document. No audio or artwork bytes are retained here. */
internal data class Track(val title: String, val localUri: String, val artist: String? = null, val hints: ImportedTrackHints?=null)

/** The small metadata snapshot already read while importing a queue entry. */
internal data class ImportedTrackHints(val albumArtist:String?, val album:String?, val track:String?, val stamp:LocalDocuments.Stamp)
