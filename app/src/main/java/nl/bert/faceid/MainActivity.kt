package nl.bert.faceid

import android.Manifest
import android.app.AlertDialog
import android.content.ActivityNotFoundException
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.os.Bundle
import android.os.SystemClock
import android.speech.RecognizerIntent
import android.text.InputType
import android.util.Log
import android.view.WindowManager
import android.widget.EditText
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import com.google.mlkit.vision.face.Face
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import nl.bert.faceid.databinding.ActivityMainBinding
import java.io.FileNotFoundException
import java.util.Locale

open class MainActivity : AppCompatActivity() {
    private companion object {
        const val ENROLL_PHOTOS = 5
        const val TAG = "FaceID"
    }

    private enum class Mode { IDLE, LOOKING, ENROLLING, NAMING }
    private var mode = Mode.LOOKING
    private val prefs by lazy { getSharedPreferences("faceid", MODE_PRIVATE) }
    private val sensitivityLevels = listOf(
        0.48f to R.string.sens_relaxed, 0.55f to R.string.sens_normal,
        0.60f to R.string.sens_strict, 0.65f to R.string.sens_very_strict
    )
    private var sensitivity = 1
    private val threshold get() = sensitivityLevels[sensitivity].first
    private lateinit var ui: ActivityMainBinding
    private lateinit var speaker: Speaker
    private lateinit var camera: CameraController
    private lateinit var dialogs: PeopleDialogs
    private lateinit var offline: OfflineCommands
    private var language = ""
    private var pendingLanguage = ""
    private var requestingCommand = false

    private val store by lazy { createStore() }
    private val finder by lazy { createFinder() }
    private var embedder: FaceEmbedder? = null
    private var people = emptyList<Person>()
    private var loading = true
    private var visible = false
    private var resumed = false
    private var analysis: Job? = null
    private val tracker = RecognitionTracker()
    private var lastHint = 0
    private var lastSpoken = ""
    private val captured = mutableListOf<Bitmap>()
    private val references = mutableListOf<FloatArray>()
    private var captureRequested = false

    internal open fun createStore() = PeopleStore(this)
    internal open fun createFinder() = FaceFinder()
    internal open fun createEmbedder() = FaceEmbedder(this)
    internal open val glassesAvailable get() = FaceIdApp.glassesAvailable
    internal open suspend fun authorizeGlasses() = camera.authorize()
    internal open suspend fun openGlasses(): Flow<Bitmap> = glassesFrames()
    internal open fun startCamera() = camera.bindPhone()

    private val mic = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        selectLanguage(if (granted) pendingLanguage else "")
        if (!granted) say(getString(R.string.mic_denied))
    }

    private val speechLauncher = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        if (mode != Mode.NAMING) return@registerForActivityResult
        val name = result.data?.getStringArrayListExtra(RecognizerIntent.EXTRA_RESULTS)?.firstOrNull()
        if (result.resultCode != RESULT_OK || name.isNullOrBlank()) promptTypedName() else confirmName(name)
    }

    private val commandLauncher = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        requestingCommand = false
        refreshAnalysis()
        resumeOffline()
        if (result.resultCode == RESULT_OK) {
            val text = result.data?.getStringArrayListExtra(RecognizerIntent.EXTRA_RESULTS)?.firstOrNull()
            command(text.orEmpty().lowercase(Locale.ROOT))
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        ui = ActivityMainBinding.inflate(layoutInflater)
        setContentView(ui.root)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON or WindowManager.LayoutParams.FLAG_SECURE)
        sensitivity = prefs.getInt("sensitivity_level", 1).coerceIn(sensitivityLevels.indices)
        language = prefs.getString("language", "").orEmpty()
        speaker = Speaker(this).apply { vibrations = prefs.getBoolean("vibration", true) }
        offline = OfflineCommands(this, { if (!speaker.speaking) command(it) }, { reason ->
            selectLanguage("")
            say(getString(when (reason) {
                "permission" -> R.string.mic_denied
                "microphone" -> R.string.mic_error
                else -> R.string.offline_error
            }))
        })
        camera = CameraController(this, ui, ::invalidateFrames, ::submitFrame) {
            if (!loading && mode != Mode.NAMING && !requestingCommand) say(it)
        }
        dialogs = PeopleDialogs(this, store, ::say) { reloadPeople(false) }
        ui.btnMain.setOnClickListener {
            speaker.tapFeedback()
            if (mode == Mode.ENROLLING) captureRequested = true
            else {
                changeMode(if (mode == Mode.LOOKING) Mode.IDLE else Mode.LOOKING)
                say(getString(if (mode == Mode.LOOKING) R.string.status_looking else R.string.status_stopped))
            }
        }
        ui.btnAdd.setOnClickListener {
            speaker.tapFeedback()
            if (mode == Mode.ENROLLING) cancelEnrolment() else {
                changeMode(Mode.ENROLLING)
                say(getString(R.string.enroll_hold))
            }
        }
        ui.btnPeople.setOnClickListener { dialogs.show() }
        ui.btnReload.setOnClickListener { reloadPeople(true) }
        ui.btnSensitivity.setOnClickListener {
            sensitivity = (sensitivity + 1) % sensitivityLevels.size
            prefs.edit().putInt("sensitivity_level", sensitivity).apply()
            invalidateFrames()
            say(getString(sensitivityLevels[sensitivity].second))
        }
        ui.btnCamera.setOnClickListener { speaker.tapFeedback(); camera.toggle() }
        ui.btnVoice.setOnClickListener {
            requestingCommand = true
            invalidateFrames()
            offline.stop()
            speaker.stop()
            try {
                commandLauncher.launch(speechIntent(R.string.voice_listening))
            } catch (e: ActivityNotFoundException) {
                requestingCommand = false
                refreshAnalysis()
                resumeOffline()
                say(getString(R.string.voice_unavailable))
            }
        }
        ui.btnSettings.setOnClickListener { settings() }
        ui.tvResult.setOnClickListener { if (lastSpoken.isNotEmpty()) speaker.say(lastSpoken, true) }
        refreshControls()
        lifecycleScope.launch {
            try {
                embedder = withContext(Dispatchers.IO) { createEmbedder() }
            } catch (e: Exception) {
                ensureActive()
                modelError(e)
                return@launch
            } catch (e: LinkageError) {
                modelError(e)
                return@launch
            }
            loading = false
            reloadPeople(false)
        }
    }

    private fun modelError(error: Throwable) {
        Log.e(TAG, "Model initialization failed", error)
        ui.btnSettings.isEnabled = true
        ui.btnPeople.isEnabled = true
        say(if (error is FileNotFoundException) getString(R.string.status_no_model)
            else getString(R.string.model_error, error.message ?: error.javaClass.simpleName))
    }

    override fun onStart() {
        super.onStart()
        visible = true
        camera.start()
        refreshAnalysis()
    }

    override fun onPostResume() {
        super.onPostResume()
        resumed = true
        resumeOffline()
    }

    override fun onPause() {
        resumed = false
        offline.stop()
        super.onPause()
    }

    override fun onStop() {
        visible = false
        camera.stop()
        speaker.stop()
        super.onStop()
    }

    override fun onDestroy() {
        camera.close()
        offline.close()
        clearPhotos()
        speaker.shutdown()
        super.onDestroy()
        finder.close()
        embedder?.close()
    }

    private fun settings() {
        val choices = arrayOf(R.string.feedback, R.string.hands_free, R.string.export_people, R.string.import_people)
        AlertDialog.Builder(this, R.style.DarkDialog).setTitle(R.string.settings)
            .setItems(choices.map { getString(it) }.toTypedArray()) { _, index ->
                when (choices[index]) {
                    R.string.feedback -> feedbackSettings()
                    R.string.hands_free -> voiceSettings()
                    R.string.export_people -> dialogs.exportBackup()
                    R.string.import_people -> dialogs.importBackup()
                }
            }.show()
    }

    private fun feedbackSettings() {
        val keys = arrayOf("aiming", "unknown", "vibration")
        val labels = arrayOf(R.string.aiming, R.string.unknown, R.string.vibration)
        AlertDialog.Builder(this, R.style.DarkDialog).setTitle(R.string.feedback)
            .setMultiChoiceItems(labels.map { getString(it) }.toTypedArray(),
                BooleanArray(keys.size) { prefs.getBoolean(keys[it], true) }) { _, index, enabled ->
                prefs.edit().putBoolean(keys[index], enabled).apply()
                speaker.vibrations = prefs.getBoolean("vibration", true)
            }.setPositiveButton(R.string.btn_ok, null).show()
    }

    private fun voiceSettings() {
        val languages = listOf("", "en", "nl")
        val info = android.widget.TextView(this).apply {
            setText(R.string.offline_info)
            val padding = (20 * resources.displayMetrics.density).toInt()
            setPadding(padding, padding, padding, 0)
        }
        AlertDialog.Builder(this, R.style.DarkDialog).setCustomTitle(info)
            .setSingleChoiceItems(arrayOf(getString(R.string.tap_only), "English", "Nederlands"),
                languages.indexOf(language)) { dialog, index ->
                dialog.dismiss()
                pendingLanguage = languages[index]
                if (index == 0 || checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED)
                    selectLanguage(pendingLanguage)
                else mic.launch(Manifest.permission.RECORD_AUDIO)
            }.show()
    }

    private fun selectLanguage(value: String) {
        offline.stop()
        language = value
        prefs.edit().putString("language", language).apply()
        resumeOffline()
    }

    private fun resumeOffline() {
        if (language.isNotEmpty() && resumed && !requestingCommand && mode != Mode.NAMING) offline.start(language)
    }

    private fun speechIntent(prompt: Int) = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
        putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
        putExtra(RecognizerIntent.EXTRA_LANGUAGE, Locale.getDefault().toLanguageTag())
        putExtra(RecognizerIntent.EXTRA_PROMPT, getString(prompt))
        putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, true)
        putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1)
    }

    private fun command(text: String) {
        if (loading || mode == Mode.NAMING) return
        val photo = Regex("\\b(picture|photo|foto|take|maak)\\b").containsMatchIn(text)
        when {
            mode == Mode.ENROLLING && photo -> captureRequested = true
            mode == Mode.ENROLLING -> return
            photo || Regex("\\b(who|wie)\\b").containsMatchIn(text) -> changeMode(Mode.LOOKING)
            else -> say(getString(R.string.voice_not_understood))
        }
    }

    private fun changeMode(next: Mode) {
        mode = next
        captureRequested = false
        invalidateFrames()
        refreshControls()
    }

    private fun refreshControls() {
        val enrolling = mode == Mode.ENROLLING
        val enabled = !loading && mode != Mode.NAMING
        ui.btnMain.text = when (mode) {
            Mode.ENROLLING -> getString(R.string.btn_take_photo, captured.size + 1, ENROLL_PHOTOS)
            Mode.LOOKING -> getString(R.string.btn_stop)
            else -> getString(R.string.btn_start)
        }
        ui.btnAdd.setText(if (enrolling) R.string.btn_cancel else R.string.btn_add)
        ui.btnMain.isEnabled = enabled
        ui.btnAdd.isEnabled = enabled
        ui.btnVoice.isEnabled = enabled
        ui.btnPeople.isEnabled = enabled && !enrolling
        ui.btnSettings.isEnabled = enabled && !enrolling
        ui.btnReload.isEnabled = enabled && !enrolling
        ui.btnSensitivity.isEnabled = enabled && !enrolling
        ui.btnCamera.isEnabled = !enrolling && mode != Mode.NAMING
        refreshAnalysis()
    }

    private fun reloadPeople(announce: Boolean) {
        val model = embedder ?: return
        if (loading) return
        loading = true
        lastSpoken = ""
        invalidateFrames()
        refreshControls()
        ui.tvResult.setText(R.string.status_loading)
        if (announce) speaker.say(getString(R.string.say_reloading), true)
        lifecycleScope.launch {
            try {
                if (announce) withContext(Dispatchers.IO) { store.rescanLegacyPhotos() }
                loadPeople(model)
                val message = when (people.size) {
                    0 -> getString(R.string.status_no_people)
                    1 -> getString(R.string.status_ready_one)
                    else -> getString(R.string.status_ready, people.size)
                }
                if (announce) say(message) else ui.tvResult.text = message
            } catch (e: Exception) {
                ensureActive()
                storageError(e)
            } finally {
                loading = false
                refreshControls()
            }
        }
    }

    private suspend fun loadPeople(model: FaceEmbedder) {
        people = withContext(Dispatchers.IO) { store.load(model, finder) }
        val count = withContext(Dispatchers.IO) { store.photoCount() }
        ui.tvDetail.text = getString(R.string.photo_count, count, threshold)
        if (store.migrationWarnings > 0) {
            AlertDialog.Builder(this, R.style.DarkDialog)
                .setMessage(getString(R.string.migration_warning, store.migrationWarnings))
                .setPositiveButton(R.string.btn_ok, null).show()
        }
    }

    private fun storageError(e: Exception) {
        people = emptyList()
        Log.e(TAG, "People storage failed: ${e.javaClass.simpleName}")
        say(getString(R.string.storage_error))
    }

    private fun invalidateFrames() {
        camera.invalidateAnalysis()
        analysis?.cancel()
        analysis = null
        tracker.reset()
        lastHint = 0
        refreshAnalysis()
    }

    private fun refreshAnalysis() {
        camera.analysing = visible && !loading && !requestingCommand && analysis == null &&
            (mode == Mode.ENROLLING || mode == Mode.LOOKING)
    }

    // All state changes are on Main. Switching mode/source cancels the work before
    // any suspended detection or embedding can publish a stale result.
    private fun submitFrame(bitmap: Bitmap) {
        if (!camera.analysing) return
        val model = embedder ?: return
        val job = lifecycleScope.launch(start = CoroutineStart.LAZY) {
            try {
                val faces = finder.detect(bitmap, thorough = mode == Mode.ENROLLING)
                ensureActive()
                if (mode == Mode.ENROLLING) enrol(bitmap, faces, model)
                else recognise(bitmap, faces, model)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e(TAG, "Frame processing failed", e)
                tracker.observe(emptyList(), SystemClock.elapsedRealtime())
                hint(R.string.processing_error)
            } finally {
                if (analysis === coroutineContext[Job]) {
                    analysis = null
                    refreshAnalysis()
                }
            }
        }
        analysis = job
        refreshAnalysis()
        job.start()
    }

    private suspend fun recognise(bitmap: Bitmap, faces: List<Face>, model: FaceEmbedder) {
        val usable = faces.filter { it.boundingBox.width() >= bitmap.width * 0.09f }
            .sortedBy { it.boundingBox.centerX() }
        val known = people
        val limit = threshold
        val results = withContext(Dispatchers.Default) {
            if (known.isEmpty()) return@withContext emptyList()
            usable.mapIndexedNotNull { index, face ->
                ensureActive()
                val vector = embedding(bitmap, face, model) ?: return@mapIndexedNotNull null
                val match = Matcher.match(vector, known, limit)
                RecognitionTracker.Identity(match.name, if (match.recognised) null else face.trackingId ?: index) to match
            }
        }
        val confirmed = tracker.observe(results.map { it.first }, SystemClock.elapsedRealtime())
        if (usable.isEmpty()) {
            hint(if (faces.isEmpty()) R.string.say_no_face else R.string.say_closer)
            return
        }
        results.firstOrNull()?.second?.let { match ->
            ui.tvDetail.text = match.runnerUpName?.let {
                getString(R.string.scores, match.score, it, match.runnerUpScore)
            } ?: "%.2f".format(match.score)
        }
        if (confirmed.isNotEmpty()) {
            val names = confirmed.filterNotNull()
            val unknown = null in confirmed && prefs.getBoolean("unknown", true)
            val messages = names + if (unknown) listOf(getString(R.string.say_unknown)) else emptyList()
            if (messages.isNotEmpty()) {
                if (names.isNotEmpty()) speaker.recognisedFeedback() else speaker.unknownFeedback()
                say(messages.joinToString(", "))
            }
        } else {
            val centre = usable.singleOrNull()?.boundingBox?.exactCenterX()?.div(bitmap.width) ?: 0.5f
            when {
                centre < 0.24f -> hint(R.string.say_left)
                centre > 0.76f -> hint(R.string.say_right)
                else -> lastHint = 0
            }
        }
    }

    private fun embedding(bitmap: Bitmap, face: Face, model: FaceEmbedder): FloatArray? {
        val aligned = FaceCrop.aligned(bitmap, face) ?: return null
        return try { model.embed(aligned) } finally { if (aligned !== bitmap) aligned.recycle() }
    }

    private suspend fun enrol(bitmap: Bitmap, faces: List<Face>, model: FaceEmbedder) {
        if (faces.isEmpty()) return hint(R.string.say_no_face)
        if (faces.size != 1) return hint(R.string.only_one)
        val face = faces.single()
        if (face.boundingBox.width() < bitmap.width * 0.22f) return hint(R.string.say_closer)
        if (!captureRequested) {
            lastHint = 0
            return
        }
        val quality = withContext(Dispatchers.Default) { FaceCrop.quality(bitmap, face) }
        when (quality) {
            PhotoQuality.BLURRY -> return hint(R.string.blurry)
            PhotoQuality.DARK -> return hint(R.string.dark)
            PhotoQuality.POSE -> return hint(R.string.pose)
            PhotoQuality.GOOD -> Unit
        }
        val vector = withContext(Dispatchers.Default) { embedding(bitmap, face, model) } ?: return hint(R.string.pose)
        if (!Matcher.consistent(vector, references)) return hint(R.string.different_face)
        val photo = FaceCrop.crop(bitmap, face.boundingBox, margin = 0.45f) ?: return hint(R.string.pose)
        captureRequested = false
        captured += photo
        references += vector
        lastHint = 0
        speaker.recognisedFeedback()
        say(getString(R.string.enroll_photo, captured.size, ENROLL_PHOTOS))
        if (captured.size == ENROLL_PHOTOS) {
            changeMode(Mode.NAMING)
            offline.stop()
            askForName()
        } else refreshControls()
    }

    private fun askForName() {
        try {
            speechLauncher.launch(speechIntent(R.string.name_prompt))
        } catch (e: ActivityNotFoundException) {
            promptTypedName()
        }
    }

    private fun confirmName(raw: String) {
        val name = store.sanitiseName(raw)
        if (name.isEmpty()) return promptTypedName()
        val question = getString(R.string.name_confirm, name)
        speaker.say(question, true)
        AlertDialog.Builder(this, R.style.DarkDialog).setTitle(question)
            .setPositiveButton(R.string.name_save) { _, _ -> checkDuplicate(name) }
            .setNeutralButton(R.string.name_again) { _, _ -> askForName() }
            .setNegativeButton(R.string.name_type) { _, _ -> promptTypedName() }
            .setOnCancelListener { cancelEnrolment() }.show()
    }

    private fun promptTypedName(title: Int = R.string.name_type_title) {
        val input = EditText(this).apply {
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_WORDS
            hint = getString(R.string.name_type_title)
        }
        AlertDialog.Builder(this, R.style.DarkDialog).setTitle(title).setView(input)
            .setPositiveButton(R.string.name_save) { _, _ ->
                val clean = store.sanitiseName(input.text.toString())
                if (clean.isEmpty()) promptTypedName() else checkDuplicate(clean)
            }.setNegativeButton(R.string.btn_cancel) { _, _ -> cancelEnrolment() }
            .setOnCancelListener { cancelEnrolment() }.show()
    }

    private fun checkDuplicate(name: String) {
        val duplicate = references.mapNotNull { Matcher.match(it, people, threshold).name }
            .groupingBy { it }.eachCount().entries.firstOrNull { it.value > ENROLL_PHOTOS / 2 }?.key
        val existing = people.firstOrNull { it.name.equals(name, ignoreCase = true) }
        if (existing != null && existing.name != duplicate) {
            speaker.say(getString(R.string.name_conflict), true)
            return promptTypedName(R.string.name_conflict)
        }
        if (duplicate == null || duplicate.equals(name, ignoreCase = true)) return savePerson(existing?.name ?: name)
        val question = getString(R.string.duplicate, duplicate, name)
        speaker.say(question, true)
        AlertDialog.Builder(this, R.style.DarkDialog).setTitle(question)
            .setPositiveButton(getString(R.string.use_existing, duplicate)) { _, _ -> savePerson(duplicate) }
            .setNeutralButton(R.string.name_save) { _, _ -> savePerson(name) }
            .setNegativeButton(R.string.btn_cancel) { _, _ -> cancelEnrolment() }
            .setOnCancelListener { cancelEnrolment() }.show()
    }

    private fun savePerson(name: String) {
        val model = embedder ?: return
        val photos = captured.toList()
        captured.clear()
        references.clear()
        lifecycleScope.launch {
            try {
                val written = withContext(Dispatchers.IO) { store.savePerson(name, photos, model, finder) }
                loadPeople(model)
                if (written == 0 || people.none { it.name == name }) {
                    say(getString(R.string.save_failed))
                    changeMode(Mode.IDLE)
                } else {
                    say(getString(R.string.saved_person, name, written))
                    changeMode(Mode.LOOKING)
                }
            } catch (e: Exception) {
                ensureActive()
                storageError(e)
                changeMode(Mode.IDLE)
            } finally {
                photos.forEach { it.recycle() }
                if (visible) resumeOffline()
            }
        }
    }

    private fun clearPhotos() {
        captured.forEach { it.recycle() }
        captured.clear()
        references.clear()
    }

    private fun cancelEnrolment() {
        clearPhotos()
        changeMode(Mode.IDLE)
        resumeOffline()
        say(getString(R.string.enroll_cancelled))
    }

    private fun hint(id: Int) {
        if (id == lastHint) return
        lastHint = id
        if (id == R.string.processing_error || prefs.getBoolean("aiming", true)) say(getString(id))
        else ui.tvResult.setText(id)
    }

    private fun say(message: String) {
        ui.tvResult.text = message
        lastSpoken = message
        if (visible) speaker.say(message, true)
    }
}
