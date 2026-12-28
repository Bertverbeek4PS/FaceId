package nl.bert.faceid

import android.content.Context
import android.graphics.Bitmap
import org.tensorflow.lite.DataType
import org.tensorflow.lite.Interpreter
import java.io.FileInputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.channels.FileChannel
import kotlin.math.max
import kotlin.math.sqrt

/**
 * Turns a cropped face into an embedding: a list of numbers where the distance
 * between two lists tells you whether they are the same person.
 *
 * Input size and output size are read from the model itself, so this works
 * unchanged with facenet.tflite (160px, 128 numbers), facenet_512.tflite
 * (160px, 512 numbers) or MobileFaceNet.tflite (112px, 192 numbers).
 */
class FaceEmbedder(context: Context, assetName: String = MODEL_ASSET) : AutoCloseable {

    companion object {
        const val MODEL_ASSET = "facenet.tflite"
    }

    private val interpreter: Interpreter
    private val inputBuffer: ByteBuffer
    private val pixels: IntArray
    private var closed = false

    /** Side length in pixels the model expects, e.g. 160. */
    val inputSize: Int

    /** Number of values in one embedding, e.g. 128. */
    val dim: Int

    init {
        val options = Interpreter.Options().setNumThreads(4)
        interpreter = Interpreter(loadModel(context, assetName), options)
        try {
            require(interpreter.inputTensorCount == 1 && interpreter.outputTensorCount == 1) {
                "Expected one model input and one embedding output"
            }
            val input = interpreter.getInputTensor(0)
            val output = interpreter.getOutputTensor(0)
            val shape = input.shape()
            val embedding = output.shape()
            require(input.dataType() == DataType.FLOAT32 && shape.size == 4 &&
                shape[0] == 1 && shape[1] in 1..1024 && shape[1] == shape[2] && shape[3] == 3
            ) { "Expected float32 RGB input [1, side, side, 3]" }
            require(output.dataType() == DataType.FLOAT32 && embedding.size == 2 &&
                embedding[0] == 1 && embedding[1] in 2..8192
            ) { "Expected float32 embedding [1, dimension]" }
            inputSize = shape[1]
            dim = embedding[1]
            inputBuffer = ByteBuffer.allocateDirect(inputSize * inputSize * 3 * 4)
                .order(ByteOrder.nativeOrder())
            pixels = IntArray(inputSize * inputSize)
        } catch (failure: Throwable) {
            interpreter.close()
            throw failure
        }
    }

    private fun loadModel(context: Context, assetName: String): ByteBuffer {
        context.assets.openFd(assetName).use { fd ->
            FileInputStream(fd.fileDescriptor).use { stream ->
                return stream.channel.map(
                    FileChannel.MapMode.READ_ONLY,
                    fd.startOffset,
                    fd.declaredLength
                )
            }
        }
    }

    /**
     * [face] should be a tight crop around one face. Returns a length-[dim]
     * vector, already scaled to length 1 so that a plain dot product gives
     * cosine similarity.
     */
    @Synchronized
    fun embed(face: Bitmap): FloatArray {
        check(!closed) { "FaceEmbedder is closed" }
        val scaled = if (face.width == inputSize && face.height == inputSize) {
            face
        } else {
            Bitmap.createScaledBitmap(face, inputSize, inputSize, true)
        }

        try {
            scaled.getPixels(pixels, 0, inputSize, 0, 0, inputSize, inputSize)
        } finally {
            if (scaled !== face) scaled.recycle()
        }

        // Per-image standardisation, the same "prewhitening" FaceNet was trained with.
        var sum = 0.0
        var sumSq = 0.0
        for (p in pixels) {
            val r = (p shr 16 and 0xFF).toDouble()
            val g = (p shr 8 and 0xFF).toDouble()
            val b = (p and 0xFF).toDouble()
            sum += r + g + b
            sumSq += r * r + g * g + b * b
        }
        val n = pixels.size * 3.0
        val mean = sum / n
        val variance = (sumSq / n) - (mean * mean)
        val std = max(sqrt(max(variance, 0.0)), 1.0 / sqrt(n)).toFloat()
        val meanF = mean.toFloat()

        inputBuffer.rewind()
        for (p in pixels) {
            inputBuffer.putFloat(((p shr 16 and 0xFF) - meanF) / std)
            inputBuffer.putFloat(((p shr 8 and 0xFF) - meanF) / std)
            inputBuffer.putFloat(((p and 0xFF) - meanF) / std)
        }

        val output = Array(1) { FloatArray(dim) }
        inputBuffer.rewind()
        interpreter.run(inputBuffer, output)

        return l2Normalise(output[0])
    }

    private fun l2Normalise(v: FloatArray): FloatArray {
        var sum = 0.0
        for (x in v) sum += x.toDouble() * x
        val norm = sqrt(sum)
        check(norm.isFinite() && norm > 1e-10) { "Model produced an invalid embedding" }
        for (i in v.indices) v[i] = (v[i] / norm).toFloat()
        return v
    }

    @Synchronized
    override fun close() {
        if (closed) return
        closed = true
        interpreter.close()
    }
}
