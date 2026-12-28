package nl.bert.faceid

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class VoiceModelTest {
    @get:Rule val folder = TemporaryFolder(File("build").apply { mkdirs() })

    @Test fun exactCommandsRejectUnknownSpeechAndSpokenPhotoCounts() {
        val english = VoiceModel.EN.commands
        val dutch = VoiceModel.NL.commands
        assertEquals("who", english["who is this"])
        assertEquals("photo", english["take a picture"])
        assertEquals("who", dutch["wie is dit"])
        assertEquals("photo", dutch["maak een foto"])
        assertNull(english["[unk] take a picture"])
        assertNull(english["wie is dit"])
        assertNull(dutch["foto"])
        assertNull(dutch["foto een van vijf"])
    }

    @Test fun truncatedDownloadIsRejectedBeforeInstallation() {
        val voice = VoiceModel.EN
        assertThrows(IllegalStateException::class.java) {
            voice.verifyDownload(byteArrayOf(1, 2).inputStream(), folder.newFile())
        }
        assertFalse(File(folder.root, voice.id).exists())
    }

    @Test fun archiveCannotWriteOutsideSelectedModel() {
        val voice = VoiceModel.NL
        val zip = folder.newFile()
        ZipOutputStream(zip.outputStream()).use {
            it.putNextEntry(ZipEntry("${voice.id}/../outside"))
            it.write(1)
        }
        assertThrows(IllegalStateException::class.java) { voice.unpack(zip, folder.root) }
        assertFalse(File(folder.root, "outside").exists())
    }

    @Test fun installedModelCanBeReopenedWithoutNetwork() {
        val voice = VoiceModel.EN
        val installed = folder.newFolder(voice.id)
        assertEquals(installed, voice.prepare(folder.root))
    }
}
