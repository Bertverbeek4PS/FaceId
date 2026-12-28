package nl.bert.faceid

import android.Manifest
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Matrix
import android.os.Build
import android.os.SystemClock
import android.util.Log
import android.util.Size
import android.view.View
import androidx.activity.result.contract.ActivityResultContracts
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import androidx.camera.core.Preview
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.core.resolutionselector.ResolutionStrategy
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.withStarted
import com.meta.wearable.dat.core.Wearables
import com.meta.wearable.dat.core.types.Permission
import com.meta.wearable.dat.core.types.PermissionStatus
import com.meta.wearable.dat.core.types.RegistrationState
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import nl.bert.faceid.databinding.ActivityMainBinding
import java.util.concurrent.Executors

internal class CameraController(
    private val activity: MainActivity,
    private val ui: ActivityMainBinding,
    private val onSwitch: () -> Unit,
    private val onFrame: (Bitmap) -> Unit,
    private val notify: (String) -> Unit
) {
    private val prefs = activity.getSharedPreferences("faceid", 0)
    private var preferGlasses = prefs.getBoolean("preferGlasses", true)
    private val executor = Executors.newSingleThreadExecutor()
    private var provider: ProcessCameraProvider? = null
    private var stream: Job? = null
    private var permission: CompletableDeferred<Boolean>? = null
    private var connected = false
    private var retrying = false
    private var visible = false
    private var authorized = false
    private var awaitingBluetooth = false
    private var blocked = false
    @Volatile private var generation = 0
    @Volatile private var analysisGeneration = 0
    fun invalidateAnalysis() { analysisGeneration++ }
    @Volatile private var lastFrameAt = -320L
    @Volatile var analysing = false

    private val cameraPermission = activity.registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (granted) startSource() else {
            status(R.string.status_no_camera)
            notify(activity.getString(R.string.status_no_camera))
        }
    }
    private val bluetooth = activity.registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { result ->
        awaitingBluetooth = false
        blocked = result.isEmpty() || !result.values.all { it }
        if (blocked) notify(activity.getString(R.string.glasses_failed))
        startSource()
    }
    private val metaPermission = activity.registerForActivityResult(Wearables.RequestPermissionContract()) { result ->
        var granted = false
        result.onSuccess { granted = it == PermissionStatus.Granted }
        permission?.complete(granted)
    }

    private fun granted(name: String) = activity.checkSelfPermission(name) == PackageManager.PERMISSION_GRANTED
    private fun status(id: Int) { ui.tvConnection.setText(id) }

    fun start() {
        visible = true
        if (granted(Manifest.permission.CAMERA)) startSource()
        else cameraPermission.launch(Manifest.permission.CAMERA)
    }

    private fun startSource() {
        if (!visible || awaitingBluetooth || stream != null || !granted(Manifest.permission.CAMERA)) return
        if (!preferGlasses || blocked || !activity.glassesAvailable) {
            activity.startCamera()
            when {
                !preferGlasses -> status(R.string.btn_camera_phone)
                blocked -> status(R.string.glasses_failed)
                else -> ui.tvConnection.text = FaceIdApp.initError?.let {
                    activity.getString(R.string.glasses_sdk_error, it)
                } ?: activity.getString(R.string.glasses_unavailable)
            }
            return
        }
        if (Build.VERSION.SDK_INT >= 31 && (!granted(Manifest.permission.BLUETOOTH_CONNECT) ||
                !granted(Manifest.permission.BLUETOOTH_SCAN))) {
            awaitingBluetooth = true
            bluetooth.launch(arrayOf(Manifest.permission.BLUETOOTH_CONNECT, Manifest.permission.BLUETOOTH_SCAN))
            return
        }
        status(R.string.glasses_connecting)
        ui.btnCamera.setText(R.string.use_phone)
        stream = activity.lifecycleScope.launch(start = CoroutineStart.LAZY) {
            var backoff = 5_000L
            while (visible && preferGlasses) {
                try {
                    if (!authorized) {
                        activity.authorizeGlasses()
                        authorized = true
                    }
                    activity.lifecycle.withStarted { }
                    if (!visible) break
                    activity.openGlasses().collect { frame ->
                        if (!connected) {
                            switchSource()
                            connected = true
                            retrying = false
                            backoff = 5_000L
                            ui.preview.visibility = View.GONE
                            ui.glassesPreview.visibility = View.VISIBLE
                            ui.btnCamera.setText(R.string.btn_camera_glasses)
                            status(R.string.glasses_ready)
                            notify(activity.getString(R.string.glasses_ready))
                        }
                        ui.glassesPreview.setImageBitmap(frame)
                        if (ready()) onFrame(frame)
                    }
                    error("Glasses stream ended")
                } catch (e: Exception) {
                    ensureActive()
                    Log.e("FaceID", "Glasses connection failed", e)
                    if (!retrying) {
                        switchSource()
                        activity.startCamera()
                        notify(activity.getString(R.string.glasses_failed))
                    }
                    if (!authorized || e is SecurityException) {
                        authorized = false
                        blocked = true
                        stream = null
                        ui.tvConnection.text = activity.getString(R.string.glasses_sdk_error, e.message)
                        break
                    }
                    retrying = true
                    status(R.string.retrying)
                    ui.btnCamera.setText(R.string.use_phone)
                    delay(backoff)
                    backoff = (backoff * 2).coerceAtMost(60_000L)
                }
            }
        }
        stream?.start()
    }

    suspend fun authorize() {
        if (Wearables.registrationState.value != RegistrationState.REGISTERED) {
            Wearables.startRegistration(activity)
            val registered = withTimeoutOrNull(120_000) {
                Wearables.registrationState.first { it == RegistrationState.REGISTERED }
            }
            checkNotNull(registered) { activity.getString(R.string.glasses_reg_timeout) }
        }
        activity.lifecycle.withStarted { }
        var allowed = false
        Wearables.checkPermissionStatus(Permission.CAMERA).onSuccess { allowed = it == PermissionStatus.Granted }
        if (!allowed) {
            val result = CompletableDeferred<Boolean>()
            permission = result
            try {
                metaPermission.launch(Permission.CAMERA)
                check(withTimeoutOrNull(120_000) { result.await() } == true) {
                    activity.getString(R.string.glasses_no_camera_perm)
                }
            } finally {
                permission = null
            }
        }
    }

    fun toggle() {
        if (!granted(Manifest.permission.CAMERA)) {
            cameraPermission.launch(Manifest.permission.CAMERA)
            return
        }
        preferGlasses = stream == null
        if (!preferGlasses) notify(activity.getString(R.string.glasses_off))
        prefs.edit().putBoolean("preferGlasses", preferGlasses).apply()
        blocked = false
        stream?.cancel()
        stream = null
        retrying = false
        switchSource()
        startSource()
    }

    private fun switchSource() {
        generation++
        provider?.unbindAll()
        connected = false
        onSwitch()
        lastFrameAt = -320L
        ui.glassesPreview.setImageDrawable(null)
        ui.glassesPreview.visibility = View.GONE
        ui.preview.visibility = View.VISIBLE
        ui.btnCamera.setText(R.string.btn_camera_phone)
    }

    fun stop() {
        visible = false
        // Registration and permission can temporarily take the activity off screen.
        // Only their result wait may survive; the stream itself must never do so.
        if (authorized) {
            stream?.cancel()
            stream = null
        }
        retrying = false
        switchSource()
    }

    fun close() {
        stream?.cancel()
        executor.shutdown()
    }

    fun bindPhone() {
        val source = generation
        val future = ProcessCameraProvider.getInstance(activity)
        future.addListener({
            if (source != generation || !visible) return@addListener
            try {
                val camera = future.get()
                provider = camera
                val preview = Preview.Builder().build().also { it.setSurfaceProvider(ui.preview.surfaceProvider) }
                val analysis = ImageAnalysis.Builder()
                    .setResolutionSelector(ResolutionSelector.Builder().setResolutionStrategy(
                        ResolutionStrategy(Size(1280, 720), ResolutionStrategy.FALLBACK_RULE_CLOSEST_HIGHER_THEN_LOWER)
                    ).build())
                    .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                    .build()
                analysis.setAnalyzer(executor) { analysePhone(it, source) }
                camera.bindToLifecycle(activity, CameraSelector.DEFAULT_BACK_CAMERA, preview, analysis)
            } catch (e: Exception) {
                Log.e("FaceID", "CameraX startup failed", e)
                status(R.string.camera_error)
            }
        }, ContextCompat.getMainExecutor(activity))
    }

    private fun ready(): Boolean {
        val now = SystemClock.elapsedRealtime()
        if (!analysing || now - lastFrameAt < 320) return false
        lastFrameAt = now
        return true
    }

    private fun analysePhone(proxy: ImageProxy, source: Int) {
        try {
            val ticket = analysisGeneration
            if (generation != source || !ready()) return
            val rotation = proxy.imageInfo.rotationDegrees
            val raw = proxy.toBitmap()
            val image = if (rotation == 0) raw else Bitmap.createBitmap(
                raw, 0, 0, raw.width, raw.height, Matrix().apply { postRotate(rotation.toFloat()) }, true
            ).also { if (it !== raw) raw.recycle() }
            activity.runOnUiThread {
                if (generation == source && ticket == analysisGeneration && analysing) onFrame(image)
                else image.recycle()
            }
        } catch (e: Exception) {
            Log.e("FaceID", "CameraX frame failed", e)
        } finally {
            proxy.close()
        }
    }
}
