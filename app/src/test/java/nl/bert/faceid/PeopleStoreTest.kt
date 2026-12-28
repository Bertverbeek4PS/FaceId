package nl.bert.faceid

import android.app.Application
import android.graphics.Bitmap
import android.graphics.Rect
import com.google.mlkit.vision.face.Face
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.Mockito
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.ByteArrayOutputStream
import java.io.File
import java.security.GeneralSecurityException
import javax.crypto.spec.SecretKeySpec

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], application = Application::class)
class PeopleStoreTest {
    private val app get() = RuntimeEnvironment.getApplication()
    private val key = SecretKeySpec(ByteArray(32), "AES")
    private val store by lazy { PeopleStore(app, key) }
    private fun image() = Bitmap.createBitmap(64, 64, Bitmap.Config.ARGB_8888)

    @Test
    fun migrationKeepsInvalidImagesAndUnrelatedFilesAndRejectsTampering() {
        val dir = File(app.getExternalFilesDir(null), "People/Anna").apply { mkdirs() }
        val original = File(dir, "a.jpg")
        original.outputStream().use { assertTrue(image().compress(Bitmap.CompressFormat.JPEG, 95, it)) }
        val corrupt = File(dir, "bad.jpg").apply { writeText("not an image") }
        val other = File(dir, "notes.txt").apply { writeText("notes") }
        val cache = File(app.filesDir, "embeddings.json").apply { writeText("old cache") }
        val id = store.photoIds("Anna").single()
        assertFalse(original.exists())
        assertFalse(cache.exists())
        assertTrue(corrupt.exists() && other.exists())
        assertEquals(1, store.migrationWarnings)
        assertEquals(64, PeopleStore(app, key).readPhoto("Anna", id).width)
        val file = File(store.root, "$id.photo")
        val bytes = file.readBytes()
        bytes[bytes.lastIndex] = bytes.last().inc()
        file.writeBytes(bytes)
        assertThrows(GeneralSecurityException::class.java) { store.readPhoto("Anna", id) }
    }

    @Test
    fun editsValidateOwnershipAndRemoveTheLastPhotoAndItsName() {
        assertEquals(0, store.savePerson("../", listOf(image())))
        assertEquals(2, store.savePerson("Anna", listOf(image(), image())))
        store.savePerson("Bert", listOf(image()))
        val ids = store.photoIds("Anna")
        assertFalse(store.renamePerson("Anna", ".."))
        assertFalse(store.renamePerson("Anna", "Bert"))
        assertTrue(store.renamePerson("Anna", "Anne"))
        assertFalse(store.deletePhoto("Bert", ids.first()))
        assertFalse(store.deletePhotos("Anne", listOf(ids.first(), "../index")))
        assertEquals(ids, store.photoIds("Anne"))
        assertTrue(store.deletePhoto("Anne", ids.first()))
        assertTrue(store.deletePhoto("Anne", ids.last()))
        assertEquals(listOf("Bert"), store.personNames())
    }

    @Test
    fun failedSaveAndInvalidBackupsDoNotPublishPartialPhotos() {
        val recycled = image().apply { recycle() }
        assertThrows(IllegalStateException::class.java) { store.savePerson("Anna", listOf(image(), recycled)) }
        assertEquals(0, store.photoCount())
        store.savePerson("Anna", listOf(image(), image()))
        val password = "backup sentence".toCharArray()
        val out = ByteArrayOutputStream()
        store.exportBackup(out, password)
        val bytes = out.toByteArray()
        assertFalse(String(bytes).contains("Anna"))
        assertTrue(store.deletePerson("Anna"))
        assertThrows(GeneralSecurityException::class.java) {
            store.importBackup(bytes.inputStream(), "different password".toCharArray())
        }
        assertThrows(GeneralSecurityException::class.java) {
            store.importBackup(bytes.clone().apply { this[lastIndex] = last().inc() }.inputStream(), password)
        }
        assertEquals(0, store.photoCount())
        store.importBackup(bytes.inputStream(), password)
        assertEquals(2, store.photoIds("Anna").size)
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun enrolmentRejectsBatchIfSecondJpegHasNoFace() = runBlocking {
        val face = Mockito.mock(Face::class.java)
        Mockito.`when`(face.boundingBox).thenReturn(Rect(4, 4, 60, 60))
        val original = image()
        for (x in 0 until 64) for (y in 0 until 64) {
            original.setPixel(x, y, if (x % 8 < 4) android.graphics.Color.WHITE else android.graphics.Color.BLACK)
        }
        var detections = 0
        val finder = Mockito.mock(FaceFinder::class.java) {
            if (it.method.name == "detect") {
                assertNotSame(original, it.getArgument<Bitmap>(0))
                if (++detections == 1) listOf(face) else emptyList<Face>()
            } else null
        }
        val embedder = Mockito.mock(FaceEmbedder::class.java) {
            when (it.method.name) {
                "getDim" -> 2
                "embed" -> floatArrayOf(1f, 0f)
                else -> null
            }
        }
        assertEquals(0, store.savePerson("Anna", listOf(original, original), embedder, finder))
        assertEquals(2, detections)
        assertEquals(0, store.photoCount())
    }

    @Test
    fun encryptedCacheSurvivesReloadAndIsRemovedWithPhoto() = runBlocking {
        val face = Mockito.mock(Face::class.java)
        Mockito.`when`(face.boundingBox).thenReturn(Rect(4, 4, 60, 60))
        val finder = Mockito.mock(FaceFinder::class.java) { if (it.method.name == "detect") listOf(face) else null }
        var calls = 0
        val embedder = Mockito.mock(FaceEmbedder::class.java) {
            when (it.method.name) {
                "getDim" -> 2
                "embed" -> { calls++; floatArrayOf(1f, 0f) }
                else -> null
            }
        }
        store.savePerson("Anna", listOf(image()))
        store.load(embedder, finder)
        val result = PeopleStore(app, key).load(embedder, finder)
        assertArrayEquals(floatArrayOf(1f, 0f), result.single().vectors.single(), 0f)
        assertEquals(1, calls)
        val vector = store.root.listFiles()!!.single { it.extension == "vector" }
        assertTrue(vector.length() > 8)
        assertTrue(store.deletePerson("Anna"))
        assertFalse(vector.exists())
    }
}
