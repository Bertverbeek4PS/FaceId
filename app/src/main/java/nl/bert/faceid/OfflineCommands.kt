package nl.bert.faceid

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.Handler
import android.os.Looper
import org.json.JSONArray
import org.json.JSONObject
import org.vosk.Model
import org.vosk.Recognizer
import java.util.concurrent.Executors
import java.util.concurrent.Future

/** Main-thread API. A single worker owns the recorder and Vosk's native resources. */
internal class OfflineCommands(
    context: Context,
    private val onCommand: (String) -> Unit,
    private val onError: (String) -> Unit
) : AutoCloseable {
    private val app = context.applicationContext
    private val main = Handler(Looper.getMainLooper())
    private val worker = Executors.newSingleThreadExecutor()
    private var task: Future<*>? = null
    private var language: String? = null
    @Volatile private var generation = 0L

    fun start(language: String) {
        if (worker.isShutdown) return
        if (this.language == language && hasPermission()) return
        stop()
        val session = generation
        this.language = language
        task = worker.submit {
            var failure = "model"
            try {
                if (!hasPermission()) throw SecurityException()
                val voice = when (language) {
                    "en" -> VoiceModel.EN
                    "nl" -> VoiceModel.NL
                    else -> error("Unsupported language")
                }
                val directory = voice.prepare(app.noBackupFilesDir)
                if (session != generation) return@submit
                // The unknown word lets Vosk reject speech outside the command vocabulary.
                val grammar = JSONArray(voice.commands.keys + "[unk]").toString()
                Model(directory.absolutePath).use { model ->
                    Recognizer(model, SAMPLE_RATE.toFloat(), grammar).use { recognizer ->
                        failure = "microphone"
                        listen(session, voice, recognizer)
                    }
                }
                return@submit
            } catch (_: SecurityException) {
                failure = "permission"
            } catch (_: LinkageError) {
                failure = "model"
            } catch (_: Exception) {
                // Don't expose filesystem paths, network details or recognition results.
            }
            main.post {
                if (session == generation) {
                    stop()
                    onError(failure)
                }
            }
        }
    }

    private fun hasPermission() =
        app.checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED

    private fun listen(session: Long, voice: VoiceModel, recognizer: Recognizer) {
        if (generation != session) return
        if (app.checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            throw SecurityException()
        }
        val recorder = AudioRecord.Builder()
            .setAudioSource(MediaRecorder.AudioSource.VOICE_RECOGNITION)
            .setAudioFormat(
                AudioFormat.Builder()
                    .setSampleRate(SAMPLE_RATE)
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setChannelMask(AudioFormat.CHANNEL_IN_MONO)
                    .build()
            )
            .setBufferSizeInBytes(SAMPLE_RATE)
            .build()
        try {
            if (generation != session) return
            recorder.startRecording()
            check(recorder.recordingState == AudioRecord.RECORDSTATE_RECORDING)
            val samples = ShortArray(SAMPLE_RATE / 10)
            while (session == generation) {
                val count = recorder.read(samples, 0, samples.size, AudioRecord.READ_NON_BLOCKING)
                check(count >= 0)
                if (count == 0) {
                    Thread.sleep(40)
                } else if (recognizer.acceptWaveForm(samples, count)) {
                    val text = JSONObject(recognizer.result).optString("text")
                    val command = voice.commands[text] ?: continue
                    main.post { if (session == generation) onCommand(command) }
                }
            }
        } finally {
            recorder.release()
        }
    }

    fun stop() {
        generation++
        language = null
        task?.cancel(true)
        task = null
    }

    override fun close() {
        stop()
        worker.shutdown()
    }

    private companion object {
        const val SAMPLE_RATE = 16_000
    }
}
