package app.wavefold.converter

import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import java.io.File
import kotlin.random.Random

class FileTransferTest {
    @Test fun boundedFileTransferMaintainsExactBytesAndProgress() = runBlocking {
        val dir=java.nio.file.Files.createTempDirectory("wavefold-transfer").toFile()
        try {
            val bytes=Random(14).nextBytes(9*1024*1024+17)
            val source=File(dir,"source").apply{writeBytes(bytes)}
            val dest=File(dir,"dest")
            val ticks=mutableListOf<Long>()
            source.inputStream().use{input->dest.outputStream().use{output->
                val count=FileTransfer.direct(input.channel,output.channel){ticks.add(it)}
                assertEquals(bytes.size.toLong(),count)
                assertEquals(count,input.channel.position())
            }}
            assertArrayEquals(bytes,dest.readBytes())
            assertTrue(ticks.zipWithNext().all{it.first<it.second})
            assertEquals(bytes.size.toLong(),ticks.last())
        } finally { dir.deleteRecursively() }
    }
    @Test fun nonzeroPositionFallsBackWithoutMovingEitherDescriptor() = runBlocking {
        val dir=java.nio.file.Files.createTempDirectory("wavefold-transfer").toFile()
        try {
            val source=File(dir,"source").apply{writeBytes(byteArrayOf(1,2,3))}
            val dest=File(dir,"dest")
            source.inputStream().use{input->dest.outputStream().use{output->
                input.channel.position(1)
                assertEquals(0L,FileTransfer.direct(input.channel,output.channel))
                assertEquals(1L,input.channel.position())
                assertEquals(0L,output.channel.position())
            }}
            assertEquals(0L,dest.length())
        } finally { dir.deleteRecursively() }
    }
}
