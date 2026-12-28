package nl.bert.faceid

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.app.Application
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Rect
import android.graphics.drawable.BitmapDrawable
import android.os.Looper
import android.speech.RecognizerIntent
import android.speech.tts.TextToSpeech
import android.view.View
import android.widget.ImageView
import android.widget.TextView
import com.google.mlkit.vision.face.Face
import com.meta.wearable.dat.camera.types.VideoFrame
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.Mockito
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowAlertDialog
import org.robolectric.shadows.ShadowTextToSpeech
import java.nio.ByteBuffer
import java.time.Duration
import java.util.concurrent.atomic.AtomicInteger

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], application = Application::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class GlassesExperienceTest {
    class TestActivity : MainActivity() {
        val frames = Channel<VideoFrame>(Channel.UNLIMITED)
        val embeddings = AtomicInteger()
        var phoneStarted = false
        var connections = 0
        var group = false
        var otherPerson = false
        val vault by lazy { PeopleStore(this, javax.crypto.spec.SecretKeySpec(ByteArray(32), "AES")) }
        override fun createStore() = vault
        override fun startCamera() { phoneStarted = true }
        override val glassesAvailable = true
        override suspend fun authorizeGlasses() = Unit
        override suspend fun openGlasses() = previewFrames(frames.receiveAsFlow()).also { connections++ }

        override fun createFinder(): FaceFinder {
            val face = Mockito.mock(Face::class.java)
            Mockito.`when`(face.boundingBox).thenReturn(Rect(4, 4, 60, 60))
            val left = Mockito.mock(Face::class.java)
            val right = Mockito.mock(Face::class.java)
            Mockito.`when`(left.boundingBox).thenReturn(Rect(0, 8, 28, 56))
            Mockito.`when`(right.boundingBox).thenReturn(Rect(36, 8, 64, 56))
            return Mockito.mock(FaceFinder::class.java) {
                if (it.method.name != "detect") null
                else if (group && !it.getArgument<Boolean>(1)) listOf(right, left)
                else listOf(face)
            }
        }

        override fun createEmbedder(): FaceEmbedder = Mockito.mock(FaceEmbedder::class.java) {
            when (it.method.name) {
                "getDim" -> 2
                "embed" -> {
                    val bitmap = it.getArgument<Bitmap>(0)
                    check(!bitmap.isRecycled)
                    embeddings.incrementAndGet()
                    if (otherPerson || android.graphics.Color.green(bitmap.getPixel(bitmap.width / 2, 0)) > 180)
                        floatArrayOf(0f, 1f) else floatArrayOf(1f, 0f)
                }
                else -> null
            }
        }
    }

    private val main get() = shadowOf(Looper.getMainLooper())

    private fun await(description: String, condition: () -> Boolean) {
        val deadline = System.nanoTime() + Duration.ofSeconds(10).toNanos()
        while (System.nanoTime() < deadline) {
            main.idle()
            if (condition()) return
            Thread.sleep(10)
        }
        fail("Timed out waiting for $description")
    }

    private fun frame(timestamp: Long): VideoFrame {
        val plane = 64 * 64
        val bytes = ByteArray(plane * 3 / 2)
        for (i in 0 until plane) bytes[i] = if (i % 8 < 4) 81 else 180.toByte()
        bytes.fill(90, plane, plane + plane / 4)
        bytes.fill(240.toByte(), plane + plane / 4)
        return VideoFrame(ByteBuffer.wrap(bytes), 64, 64, timestamp, false, false)
    }

    @Test
    fun enrolByVoiceThenRecogniseFromTwoNewGlassesFrames() {
        shadowOf(RuntimeEnvironment.getApplication()).grantPermissions(
            Manifest.permission.CAMERA, Manifest.permission.BLUETOOTH_CONNECT,
            Manifest.permission.BLUETOOTH_SCAN
        )
        val controller = Robolectric.buildActivity(TestActivity::class.java).setup()
        val activity = controller.get()
        val shadow = shadowOf(activity)
        val speech = shadowOf(ShadowTextToSpeech.getLastTextToSpeechInstance())
        speech.onInitListener.onInit(TextToSpeech.SUCCESS)
        val preview = activity.findViewById<ImageView>(R.id.glassesPreview)
        val status = activity.findViewById<TextView>(R.id.tvResult)
        fun tap(id: Int) = activity.findViewById<View>(id).performClick()
        fun speak(text: String) {
            val request = shadow.nextStartedActivityForResult
            assertEquals(RecognizerIntent.ACTION_RECOGNIZE_SPEECH, request.intent.action)
            val result = Intent().putStringArrayListExtra(RecognizerIntent.EXTRA_RESULTS, arrayListOf(text))
            shadow.receiveResult(request.intent, Activity.RESULT_OK, result)
            main.idle()
        }
        fun send(index: Int) {
            main.idleFor(Duration.ofMillis(400))
            val previous = preview.drawable
            activity.frames.trySend(frame(index * 400_000L)).getOrThrow()
            await("preview $index") { preview.drawable !== previous }
        }
        try {
            await("initial load") { status.text == activity.getString(R.string.status_no_people) }
            assertNull(shadow.nextStartedActivityForResult)
            tap(R.id.btnAdd)
            for (index in 1..5) {
                if (index == 1) {
                    tap(R.id.btnVoice)
                    speak("Take a picture")
                } else tap(R.id.btnMain)
                send(index)
                await("photo $index") { status.text == activity.getString(R.string.enroll_photo, index, 5) }
            }
            assertEquals(View.VISIBLE, preview.visibility)
            assertEquals(View.GONE, activity.findViewById<View>(R.id.preview).visibility)
            val pixel = (preview.drawable as BitmapDrawable).bitmap.getPixel(0, 0)
            assertEquals(0xffff0000.toInt(), pixel)
            speak("... Anna")
            ShadowAlertDialog.getLatestAlertDialog().getButton(AlertDialog.BUTTON_POSITIVE).performClick()
            await("reload from local photos") { status.text == activity.getString(R.string.saved_person, "Anna", 5) }
            assertEquals(5, activity.vault.photoCount())
            assertEquals(activity.getString(R.string.btn_stop), activity.findViewById<TextView>(R.id.btnMain).text)
            val count = activity.embeddings.get()
            send(6)
            await("first match") { activity.embeddings.get() > count }
            main.idleFor(Duration.ofSeconds(2))
            assertNotEquals("Anna", status.text)
            send(7)
            await("confirmed name") { status.text == "Anna" }
            assertEquals("Anna", speech.lastSpokenText)
            tap(R.id.btnAdd)
            tap(R.id.btnMain)
            send(8)
            await("first enrolment frame") { status.text == activity.getString(R.string.enroll_photo, 1, 5) }
            activity.otherPerson = true
            tap(R.id.btnMain)
            send(9)
            await("reject another person") { status.text == activity.getString(R.string.different_face) }
            assertEquals(5, activity.vault.photoCount())
            activity.otherPerson = false
            for (index in 2..5) {
                if (index != 2) tap(R.id.btnMain)
                send(index + 8)
                await("duplicate photo $index") { status.text == activity.getString(R.string.enroll_photo, index, 5) }
            }
            speak("Different name")
            ShadowAlertDialog.getLatestAlertDialog().getButton(AlertDialog.BUTTON_POSITIVE).performClick()
            main.idle()
            assertEquals(activity.getString(R.string.duplicate, "Anna", "Different name"), speech.lastSpokenText)
            ShadowAlertDialog.getLatestAlertDialog().getButton(AlertDialog.BUTTON_NEGATIVE).performClick()
            main.idle()
            assertEquals(listOf("Anna"), activity.vault.personNames())
            val white = Bitmap.createBitmap(64, 64, Bitmap.Config.ARGB_8888).apply { eraseColor(-1) }
            activity.vault.savePerson("Bert", listOf(white))
            tap(R.id.btnReload)
            await("second identity") { status.text == activity.getString(R.string.status_ready, 2) }
            tap(R.id.btnVoice)
            speak("Wie is dit?")
            activity.group = true
            for (index in 14..15) {
                val before = activity.embeddings.get()
                val groupFrame = frame(index * 400_000L)
                for (y in 0 until 64) for (x in 32 until 64) groupFrame.buffer.put(y * 64 + x, 235.toByte())
                for (i in 4096 until 6144) if (i % 32 >= 16) groupFrame.buffer.put(i, 128.toByte())
                main.idleFor(Duration.ofMillis(400))
                activity.frames.trySend(groupFrame).getOrThrow()
                await("analyse both faces") { activity.embeddings.get() >= before + 2 }
            }
            await("two names in left-to-right order") { speech.lastSpokenText == "Anna, Bert" }
            main.idleFor(Duration.ofSeconds(3))
            assertNull(shadow.nextStartedActivityForResult)
            main.idleFor(Duration.ofSeconds(16))
            await("phone fallback") { activity.phoneStarted }
            assertEquals(View.GONE, preview.visibility)
            assertNull(preview.drawable)
            assertEquals(View.VISIBLE, activity.findViewById<View>(R.id.preview).visibility)
            main.idleFor(Duration.ofSeconds(6))
            await("automatic reconnect") { activity.connections == 2 }
            send(16)
            assertEquals(View.VISIBLE, preview.visibility)
            controller.pause().stop()
            assertNull(preview.drawable)
            main.idleFor(Duration.ofSeconds(60))
            assertEquals(2, activity.connections)
            controller.restart().start().resume()
            await("foreground reconnect") { activity.connections == 3 }
        } finally {
            controller.pause().stop().destroy()
        }
    }

    @Test
    fun cancellingACommandDoesNotRestartListening() {
        shadowOf(RuntimeEnvironment.getApplication()).grantPermissions(
            Manifest.permission.CAMERA, Manifest.permission.BLUETOOTH_CONNECT,
            Manifest.permission.BLUETOOTH_SCAN
        )
        val controller = Robolectric.buildActivity(TestActivity::class.java).setup()
        val activity = controller.get()
        val shadow = shadowOf(activity)
        try {
            await("initial model load") { activity.findViewById<View>(R.id.btnVoice).isEnabled }
            activity.findViewById<View>(R.id.btnVoice).performClick()
            val request = shadow.nextStartedActivityForResult
            shadow.receiveResult(request.intent, Activity.RESULT_CANCELED, null)
            main.idleFor(Duration.ofSeconds(5))
            assertNull(shadow.nextStartedActivityForResult)
            assertEquals(activity.getString(R.string.btn_stop), activity.findViewById<TextView>(R.id.btnMain).text)
            activity.findViewById<View>(R.id.btnCamera).performClick()
            assertTrue(activity.phoneStarted)
            controller.pause().stop().restart().start().resume()
            main.idleFor(Duration.ofSeconds(65))
            assertEquals(1, activity.connections)
        } finally {
            controller.pause().stop().destroy()
        }
    }

    @Test
    fun truncatedFramesFailInsteadOfShowingAReadyButBlankPreview() {
        val invalid = frame(0).copy(buffer = ByteBuffer.allocate(4))
        assertThrows(IllegalStateException::class.java) {
            runBlocking { previewFrames(flowOf(invalid)).first() }
        }
    }
}
