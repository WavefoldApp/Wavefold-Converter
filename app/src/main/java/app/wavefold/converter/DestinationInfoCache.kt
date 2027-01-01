package app.wavefold.converter

import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.security.MessageDigest

/** Disposable, app-private metadata only. A fresh SAF listing supplies every stamp;
 * a missing/changed stamp always requires probing the actual file. Never proves audio equality. */
internal class DestinationInfoCache(private val file: File) {
    data class Key(val size: Long, val modified: Long) {
        val valid get() = size > 0 && modified > 0
    }
    data class Entry(val key: Key, val format: AudioConversionPolicy.Format, val channels: Int, val duration: Long)
    private val entries = LinkedHashMap<String, Entry>(128, 0.75f, true)
    private var dirty = false

    init {
        runCatching {
            DataInputStream(file.inputStream().buffered()).use { input ->
                require(input.readInt() == VERSION)
                val count = input.readInt()
                require(count in 0..LIMIT)
                repeat(count) {
                    val id = input.readUTF()
                    require(id.length == 64)
                    val key = Key(input.readLong(), input.readLong())
                    val format = AudioConversionPolicy.Format.valueOf(input.readUTF())
                    val channels = input.readInt()
                    val duration = input.readLong()
                    require(key.valid && channels > 0 && duration > 0)
                    entries[id] = Entry(key, format, channels, duration)
                }
            }
        }.onFailure { entries.clear() }
    }

    private fun identity(uri: String): String =
        buildString(64) {
            val digest = MessageDigest.getInstance("SHA-256").digest(uri.toByteArray(Charsets.UTF_8))
            for (byte in digest) {
                val value = byte.toInt() and 255
                append(HEX[value ushr 4]); append(HEX[value and 15])
            }
        }

    fun get(uri: String, key: Key?): Entry? {
        if (key?.valid != true) return null
        val id = identity(uri)
        val found = entries[id] ?: return null
        if (found.key == key) return found
        entries.remove(id)
        dirty = true
        return null
    }

    fun put(uri: String, entry: Entry) {
        if (!entry.key.valid || entry.channels <= 0 || entry.duration <= 0) return
        entries[identity(uri)] = entry
        if (entries.size > LIMIT) entries.remove(entries.keys.first())
        dirty = true
    }

    fun save() {
        if (!dirty) return
        runCatching {
            val staging = File(file.parentFile, file.name + ".tmp")
            try {
                DataOutputStream(staging.outputStream().buffered()).use { output ->
                    output.writeInt(VERSION)
                    output.writeInt(entries.size)
                    entries.forEach { (id, entry) ->
                        output.writeUTF(id)
                        output.writeLong(entry.key.size)
                        output.writeLong(entry.key.modified)
                        output.writeUTF(entry.format.name)
                        output.writeInt(entry.channels)
                        output.writeLong(entry.duration)
                    }
                }
                Files.move(staging.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
                dirty = false
            } finally { staging.delete() }
        }
    }

    companion object {
        private const val HEX = "0123456789abcdef"
        private const val VERSION = 1
        private const val LIMIT = 50_000
    }
}
