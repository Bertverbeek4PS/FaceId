package nl.bert.faceid

import android.graphics.Bitmap
import com.meta.wearable.dat.camera.addCamera
import com.meta.wearable.dat.camera.types.StreamConfiguration
import com.meta.wearable.dat.camera.types.VideoFrame
import com.meta.wearable.dat.camera.types.VideoQuality
import com.meta.wearable.dat.core.Wearables
import com.meta.wearable.dat.core.selectors.AutoDeviceSelector
import com.meta.wearable.dat.core.session.DeviceSessionState
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.buffer
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.filterNot
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.timeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.time.Duration.Companion.seconds

/** Collect on Main after registration and permission. Cancellation releases both DAT resources. */
internal fun glassesFrames(): Flow<Bitmap> = flow {
    // CameraController owns retries so the phone remains usable between attempts.
    val session = Wearables.createSession(AutoDeviceSelector())
        .getOrElse { error("Create session: $it") }
    try {
        session.start()
        val started = withTimeoutOrNull(15_000) {
            session.state.first { it == DeviceSessionState.STARTED }
        }
        checkNotNull(started) { "Glasses session did not start. Check that the glasses are awake and available." }
        val camera = session.addCamera(
            StreamConfiguration(videoQuality = VideoQuality.LOW, frameRate = 15, compressVideo = false)
        ).getOrElse { error("Add camera: $it") }
        try {
            camera.stream.start().getOrElse { error("Start stream: $it") }
            previewFrames(camera.stream.videoStream).collect { emit(it) }
            error("Glasses stream ended")
        } finally {
            camera.stop()
        }
    } finally {
        session.stop()
    }
}

@OptIn(FlowPreview::class)
internal fun previewFrames(frames: Flow<VideoFrame>): Flow<Bitmap> = flow {
    val converter = FrameConverter()
    frames.filterNot { it.isCodecConfig }
        .conflate()
        .map { converter.convert(it) }
        .flowOn(Dispatchers.Default)
        .buffer(0)
        .timeout(15.seconds)
        .collect { emit(it) }
}

/** DAT 0.9 requests COLOR_FormatYUV420Planar (I420): Y followed by quarter-sized U and V. */
private class FrameConverter {
    private var pixels = IntArray(0)
    private var bytes = ByteArray(0)

    fun convert(frame: VideoFrame): Bitmap = with(frame) {
        check(!isCompressed) { "Unexpected compressed glasses frame" }
        val data = buffer.duplicate().apply { rewind() }
        val size = width.toLong() * height
        check(width > 0 && height > 0 && width % 2 == 0 && height % 2 == 0 &&
            size + size / 2 <= data.remaining()) {
            "Invalid glasses frame: ${width}x$height, ${data.remaining()} bytes"
        }
        if (pixels.size != size.toInt()) {
            pixels = IntArray(size.toInt())
            bytes = ByteArray(pixels.size + pixels.size / 2)
        }
        data.get(bytes)
        val uStart = pixels.size
        val vStart = uStart + pixels.size / 4
        for (row in 0 until height) {
            for (col in 0 until width) {
                val i = row * width + col
                val chroma = (row / 2) * (width / 2) + col / 2
                val y = 298 * ((bytes[i].toInt() and 255) - 16) + 128
                val u = (bytes[uStart + chroma].toInt() and 255) - 128
                val v = (bytes[vStart + chroma].toInt() and 255) - 128
                val r = ((y + 409 * v) shr 8).coerceIn(0, 255)
                val g = ((y - 100 * u - 208 * v) shr 8).coerceIn(0, 255)
                val b = ((y + 516 * u) shr 8).coerceIn(0, 255)
                pixels[i] = (255 shl 24) or (r shl 16) or (g shl 8) or b
            }
        }
        Bitmap.createBitmap(pixels, width, height, Bitmap.Config.ARGB_8888)
    }
}
