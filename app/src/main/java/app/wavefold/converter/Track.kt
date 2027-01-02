package app.wavefold.converter

/** Metadata read locally from a user-selected document. */
internal data class Track(val title:String,val localUri:String,val artist:String?=null,val selectedStamp:LocalDocuments.Stamp?=null)
