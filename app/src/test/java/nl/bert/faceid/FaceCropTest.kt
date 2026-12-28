package nl.bert.faceid

import android.app.Application
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.PointF
import android.graphics.Rect
import com.google.mlkit.vision.face.Face
import com.google.mlkit.vision.face.FaceLandmark
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.Mockito
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], application = Application::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class FaceCropTest {
    private val face = Mockito.mock(Face::class.java).apply {
        Mockito.`when`(boundingBox).thenReturn(Rect(16, 16, 144, 144))
    }

    private fun image(luma: (Int, Int) -> Int): Bitmap {
        val pixels = IntArray(160 * 160) {
            val c = luma(it % 160, it / 160)
            Color.rgb(c, c, c)
        }
        return Bitmap.createBitmap(pixels, 160, 160, Bitmap.Config.ARGB_8888)
    }

    @Test
    fun lowLightAndSoftFacesAreRejectedEvenWithSharpBackgrounds() {
        val dark = image { x, _ -> if (x % 8 < 4) 5 else 32 }
        val soft = image { x, y ->
            if (x in 16..143 && y in 16..143) x + 48 else if (x % 8 < 4) 255 else 0
        }
        val sharp = image { x, _ -> if (x % 8 < 4) 60 else 180 }
        assertEquals(PhotoQuality.DARK, FaceCrop.quality(dark, face))
        assertEquals(PhotoQuality.BLURRY, FaceCrop.quality(soft, face))
        assertEquals(PhotoQuality.GOOD, FaceCrop.quality(sharp, face))
    }

    @Test
    fun clippedSmallOrTurnedFacesAreRejected() {
        val src = image { x, _ -> x }
        Mockito.`when`(face.boundingBox).thenReturn(Rect(-1, 0, 80, 80), Rect(0, 0, 35, 35), Rect(0, 0, 80, 80))
        repeat(2) { assertEquals(PhotoQuality.POSE, FaceCrop.quality(src, face)) }
        Mockito.`when`(face.headEulerAngleY).thenReturn(45f)
        assertEquals(PhotoQuality.POSE, FaceCrop.quality(src, face))
    }

    @Test
    fun fallbackCanBeRecycledWithoutRecyclingFullFrame() {
        val src = image { x, _ -> x }
        val crop = requireNotNull(FaceCrop.aligned(src, face))
        crop.recycle()
        assertFalse(src.isRecycled)
    }

    @Test
    fun tiltedEyesBecomeLevelWithoutSwappingLeftAndRight() {
        fun eye(type: Int, x: Float, y: Float) {
            val landmark = Mockito.mock(FaceLandmark::class.java)
            Mockito.`when`(landmark.position).thenReturn(PointF(x, y))
            Mockito.`when`(face.getLandmark(type)).thenReturn(landmark)
        }
        eye(FaceLandmark.LEFT_EYE, 110f, 80f)
        eye(FaceLandmark.RIGHT_EYE, 50f, 50f)
        val src = image { x, y ->
            when {
                x in 46..54 && y in 46..54 -> 100
                x in 106..114 && y in 76..84 -> 200
                else -> 0
            }
        }
        val crop = requireNotNull(FaceCrop.aligned(src, face))
        assertEquals(100, Color.red(crop.getPixel(48, 64)))
        assertEquals(200, Color.red(crop.getPixel(112, 64)))
    }
}
