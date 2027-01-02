package app.wavefold.converter

/** Swap two fully written sibling documents without opening the old one for writing.
 * The original is renamed first and retained unless the new exact name is confirmed.
 * A provider failure must prefer a recoverable backup over destructive rollback. */
internal object SafeReplacement {
    fun <T> swap(old:T,fresh:T,originalName:String,temporaryName:String,backupName:String,
        rename:(T,String)->T,hasName:(T,String)->Boolean,same:(T,T)->Boolean,
        verify:(T)->Boolean,deleteBackup:(T)->Unit):T {
        check(!same(old,fresh) && hasName(old,originalName) && hasName(fresh,temporaryName))
        val backup=rename(old,backupName)
        var replacement:T?=null
        try {
            check(hasName(backup,backupName) && !same(backup,fresh))
            val renamed=rename(fresh,originalName)
            replacement=renamed
            check(!same(backup,renamed) && hasName(renamed,originalName) && verify(renamed))
            // Reconfirm the identity of the backup immediately before deletion.
            if(hasName(backup,backupName))runCatching{deleteBackup(backup)}
            return renamed
        } catch(e:Exception) {
            // Only restore if the staged file is demonstrably still at its temporary
            // name. If a rename outcome is uncertain, preserve both documents.
            if(replacement==null && hasName(fresh,temporaryName) && hasName(backup,backupName))
                runCatching{rename(backup,originalName)}
            throw e
        }
    }
}
