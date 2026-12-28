package nl.bert.faceid

import android.graphics.ImageDecoder
import android.util.Log
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File

/**
 * Run only on a dedicated test device with consent from everyone photographed.
 * In the target app's external files/FaceAccuracy directory, put independent
 * single-face JPEG/PNG images in references/<id>, known/<id>, and unknown/.
 * Use at least two IDs, two usable references and one held-out probe per ID.
 * Never reuse a reference as a probe. Remove the directory after the test.
 *
 * Pass instrumentation argument consentedFaceDataset=true. Only aggregate,
 * single-frame operating points are logged under FaceAccuracy, never names or vectors.
 */
class FaceAccuracyTest {
    private fun images(dir: File) = dir.listFiles().orEmpty().filter {
        it.isFile && it.extension.lowercase() in setOf("jpeg", "jpg", "png")
    }.sortedBy { it.name }.also { require(it.isNotEmpty()) { "Missing dataset images" } }

    @Test
    fun evaluateConsentedDataset() {
        assumeTrue(InstrumentationRegistry.getArguments().getString("consentedFaceDataset") == "true")
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val root = File(requireNotNull(context.getExternalFilesDir(null)), "FaceAccuracy")
        val ids = File(root, "references").listFiles().orEmpty().filter { it.isDirectory }
        require(ids.size >= 2) { "Need at least two enrolled identities" }

        FaceFinder().use { finder ->
            FaceEmbedder(context).use { model ->
                runBlocking {
                    suspend fun vector(file: File, reference: Boolean): FloatArray? {
                        val bitmap = ImageDecoder.decodeBitmap(ImageDecoder.createSource(file)) { decoder, info, _ ->
                            decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
                            val side = maxOf(info.size.width, info.size.height)
                            if (side > 1200) decoder.setTargetSampleSize((side + 1199) / 1200)
                        }
                        try {
                            val face = finder.detect(bitmap, thorough = reference).singleOrNull() ?: return null
                            if (reference && FaceCrop.quality(bitmap, face) != PhotoQuality.GOOD) return null
                            val crop = FaceCrop.aligned(bitmap, face) ?: return null
                            return try {
                                model.embed(crop)
                            } finally {
                                crop.recycle()
                            }
                        } finally {
                            bitmap.recycle()
                        }
                    }

                    var rejected = 0
                    val people = ids.map { dir ->
                        val refs = mutableListOf<FloatArray>()
                        for (file in images(dir)) {
                            val v = vector(file, true)
                            if (v != null && Matcher.consistent(v, refs)) refs.add(v) else rejected++
                        }
                        require(refs.size >= 2) { "Need two usable references per identity" }
                        Person(dir.name, refs)
                    }
                    val known = people.flatMap { p ->
                        images(File(root, "known/${p.name}")).map { p.name to vector(it, false) }
                    }
                    val unknown = images(File(root, "unknown")).map { vector(it, false) }
                    val knownMisses = known.count { it.second == null }
                    val unknownMisses = unknown.count { it == null }
                    Log.i("FaceAccuracy", "Rejected references=$rejected; unusable probes: " +
                        "known=$knownMisses/${known.size}, unknown=$unknownMisses/${unknown.size}")
                    require(knownMisses < known.size && unknownMisses < unknown.size) {
                        "Both probe groups need detectable faces"
                    }
                    for (threshold in listOf(0.48f, 0.55f, 0.60f, 0.65f)) {
                        var correct = 0
                        var wrong = 0
                        for ((expected, v) in known) {
                            val name = Matcher.match(v ?: continue, people, threshold).name ?: continue
                            if (name == expected) correct++ else wrong++
                        }
                        val falseAccepts = unknown.filterNotNull().count {
                            Matcher.match(it, people, threshold).recognised
                        }
                        Log.i("FaceAccuracy", "threshold=$threshold correct=$correct/${known.size} " +
                            "wrongID=$wrong rejected=${known.size - correct - wrong} " +
                            "unknownFalseAccepts=$falseAccepts/${unknown.size - unknownMisses} detectable")
                    }
                }
            }
        }
    }
}
