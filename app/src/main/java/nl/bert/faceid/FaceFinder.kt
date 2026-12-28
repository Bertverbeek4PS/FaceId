package nl.bert.faceid

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Rect
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.face.Face
import com.google.mlkit.vision.face.FaceDetection
import com.google.mlkit.vision.face.FaceDetectorOptions
import com.google.mlkit.vision.face.FaceLandmark
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Finds where the faces are. ML Kit only locates faces, it does not identify
 * them — identification is [FaceEmbedder] plus [Matcher].
 *
 * Two detectors: the fast one for live camera frames, the accurate one for the
 * enrolment photos, where a few extra milliseconds do not matter and a better
 * crop pays off for the whole lifetime of that person's entry.
 */
class FaceFinder : AutoCloseable {

    private fun detector(mode: Int) = FaceDetection.getClient(
        FaceDetectorOptions.Builder()
            .setPerformanceMode(mode)
            .apply { if (mode == FaceDetectorOptions.PERFORMANCE_MODE_FAST) enableTracking() }
            .setLandmarkMode(FaceDetectorOptions.LANDMARK_MODE_ALL)
            .setContourMode(FaceDetectorOptions.CONTOUR_MODE_NONE)
            .setClassificationMode(FaceDetectorOptions.CLASSIFICATION_MODE_NONE)
            .setMinFaceSize(0.05f)
            .build()
    )

    private val fast = lazy { detector(FaceDetectorOptions.PERFORMANCE_MODE_FAST) }
    private val accurate = lazy { detector(FaceDetectorOptions.PERFORMANCE_MODE_ACCURATE) }
    private var closed = false

    suspend fun detect(bitmap: Bitmap, thorough: Boolean = false): List<Face> =
        suspendCancellableCoroutine { cont ->
            synchronized(this) {
                check(!closed) { "FaceFinder is closed" }
                val client = if (thorough) accurate.value else fast.value
                client.process(InputImage.fromBitmap(bitmap, 0))
            }
                .addOnSuccessListener { faces -> if (cont.isActive) cont.resume(faces) }
                .addOnFailureListener { e -> if (cont.isActive) cont.resumeWithException(e) }
                .addOnCanceledListener { cont.cancel() }
        }

    @Synchronized
    override fun close() {
        if (closed) return
        closed = true
        try {
            if (fast.isInitialized()) fast.value.close()
        } finally {
            if (accurate.isInitialized()) accurate.value.close()
        }
    }
}

enum class PhotoQuality { GOOD, BLURRY, DARK, POSE }

object FaceCrop {

    private const val SIDE = 160
    private const val SAMPLE = 64

    /** Same eye positions for reference and live photos, without mirroring the face. */
    fun aligned(bitmap: Bitmap, face: Face): Bitmap? {
        val box = face.boundingBox
        if (box.width() < 24 || box.height() < 24) return null
        val a = face.getLandmark(FaceLandmark.LEFT_EYE)?.position ?: return crop(bitmap, box)
        val b = face.getLandmark(FaceLandmark.RIGHT_EYE)?.position ?: return crop(bitmap, box)
        val (left, right) = if (a.x < b.x) a to b else b to a
        if (right.x - left.x !in box.width() * 0.2f..box.width() * 0.8f ||
            !box.contains(left.x.toInt(), left.y.toInt()) ||
            !box.contains(right.x.toInt(), right.y.toInt())
        ) return crop(bitmap, box)

        val matrix = Matrix()
        if (!matrix.setPolyToPoly(
                floatArrayOf(left.x, left.y, right.x, right.y), 0,
                floatArrayOf(48f, 64f, 112f, 64f), 0, 2
            )
        ) return crop(bitmap, box)
        return Bitmap.createBitmap(SIDE, SIDE, Bitmap.Config.ARGB_8888).also {
            Canvas(it).drawBitmap(bitmap, matrix, Paint(Paint.FILTER_BITMAP_FLAG))
        }
    }

    /** Enrolment only. Measure the face interior so a sharp background cannot mask blur. */
    fun quality(bitmap: Bitmap, face: Face): PhotoQuality {
        val box = face.boundingBox
        if (box.width() < 48 || box.height() < 48 ||
            !Rect(0, 0, bitmap.width, bitmap.height).contains(box) ||
            abs(face.headEulerAngleX) > 25f || abs(face.headEulerAngleY) > 30f ||
            abs(face.headEulerAngleZ) > 30f
        ) return PhotoQuality.POSE

        val region = Rect(box).apply { inset(width() / 8, height() / 8) }
        val pixels = IntArray(SAMPLE * SAMPLE)
        val sample = Bitmap.createBitmap(SAMPLE, SAMPLE, Bitmap.Config.ARGB_8888)
        try {
            Canvas(sample).drawBitmap(bitmap, region, Rect(0, 0, SAMPLE, SAMPLE), Paint(Paint.FILTER_BITMAP_FLAG))
            sample.getPixels(pixels, 0, SAMPLE, 0, 0, SAMPLE, SAMPLE)
        } finally {
            sample.recycle()
        }
        for (i in pixels.indices) {
            val p = pixels[i]
            pixels[i] = (77 * (p shr 16 and 255) + 150 * (p shr 8 and 255) + 29 * (p and 255)) shr 8
        }
        if (pixels.average() < 45) return PhotoQuality.DARK

        // Mean square Laplacian at a fixed scale. These starting thresholds need device calibration.
        var energy = 0L
        for (y in 1 until SAMPLE - 1) for (x in 1 until SAMPLE - 1) {
            val i = y * SAMPLE + x
            val lap = 4 * pixels[i] - pixels[i - 1] - pixels[i + 1] - pixels[i - SAMPLE] - pixels[i + SAMPLE]
            energy += lap * lap
        }
        return if (energy < 80L * (SAMPLE - 2) * (SAMPLE - 2)) PhotoQuality.BLURRY else PhotoQuality.GOOD
    }

    /**
     * Cuts [box] out of [src] with a margin on each side, because the
     * recognition models were trained on crops that include a bit of forehead,
     * chin and hair rather than the eyes-to-mouth region alone.
     */
    fun crop(src: Bitmap, box: Rect, margin: Float = 0.22f): Bitmap? {
        val padX = (box.width() * margin).roundToInt()
        val padY = (box.height() * margin).roundToInt()

        val left = (box.left - padX).coerceAtLeast(0)
        val top = (box.top - padY).coerceAtLeast(0)
        val right = (box.right + padX).coerceAtMost(src.width)
        val bottom = (box.bottom + padY).coerceAtMost(src.height)

        val w = right - left
        val h = bottom - top
        if (w < 24 || h < 24) return null

        // createBitmap may return the original immutable bitmap for a full-frame face.
        if (w == src.width && h == src.height) return src.copy(Bitmap.Config.ARGB_8888, false)
        return Bitmap.createBitmap(src, left, top, w, h)
    }

    /** Returns the biggest face in the list — the one nearest to the camera. */
    fun largest(faces: List<Face>): Face? =
        faces.maxByOrNull { it.boundingBox.width().toLong() * it.boundingBox.height() }
}
