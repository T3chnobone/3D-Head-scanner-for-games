package com.headscan

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.BitmapFactory
import android.graphics.ImageFormat
import android.graphics.Rect
import android.graphics.YuvImage
import android.net.Uri
import android.opengl.GLES20
import android.opengl.GLSurfaceView
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.view.Surface
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.EditText
import androidx.appcompat.app.AlertDialog
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import android.view.ViewGroup
import com.headscan.core.HeadStyle
import com.headscan.core.HairStyle
import android.widget.SeekBar
import com.headscan.core.ScanResult
import android.widget.ProgressBar
import android.widget.RadioGroup
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import com.google.ar.core.ArCoreApk
import com.google.ar.core.Camera
import com.google.ar.core.CameraConfig
import com.google.ar.core.CameraConfigFilter
import com.google.ar.core.Config
import com.google.ar.core.Frame
import com.google.ar.core.Session
import com.google.ar.core.TrackingFailureReason
import com.google.ar.core.TrackingState
import java.util.EnumSet
import com.google.ar.core.exceptions.CameraNotAvailableException
import com.google.ar.core.exceptions.NotYetAvailableException
import com.google.ar.core.exceptions.UnavailableApkTooOldException
import com.google.ar.core.exceptions.UnavailableArcoreNotInstalledException
import com.google.ar.core.exceptions.UnavailableDeviceNotCompatibleException
import com.google.ar.core.exceptions.UnavailableSdkTooOldException
import com.google.ar.core.exceptions.UnavailableUserDeclinedInstallationException
import com.headscan.core.ColorSource
import com.headscan.core.HeadScanPipeline
import com.headscan.core.HeadModel
import com.headscan.core.RearFace
import com.headscan.core.Keyframe
import com.headscan.core.RgbImage
import com.headscan.core.ScanException
import com.headscan.core.ScanSettings
import com.headscan.core.Sharpness
import com.headscan.core.EraseDab
import com.headscan.core.EraseStroke
import com.headscan.core.IntList
import com.headscan.core.TextureEraser
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream
import java.util.concurrent.Executors
import javax.microedition.khronos.egl.EGLConfig
import javax.microedition.khronos.opengles.GL10
import kotlin.math.acos
import kotlin.math.atan2
import kotlin.math.sqrt

/**
 * Guided head scan:
 *  1. AIM      - centre the crosshair on the person's nose (30-80 cm away) and tap Start.
 *  2. CAPTURE  - walk slowly around the head; a keyframe (depth + photo + pose) is stored every ~9 degrees.
 *  3. PROCESS  - depth fusion -> surface -> 1500-triangle mesh -> 1024 px texture -> OBJ/MTL/PNG.
 *  4. DONE     - files are in Downloads/HeadScans/..., with a Share button.
 */
class MainActivity : AppCompatActivity(), GLSurfaceView.Renderer {

    private enum class State { AIM, CAPTURING, PROCESSING, PREVIEW, DONE }

    private lateinit var surfaceView: GLSurfaceView
    private lateinit var coverageView: CoverageView
    private lateinit var statusText: TextView
    private lateinit var actionButton: Button
    private lateinit var secondaryButton: Button
    private lateinit var progressBar: ProgressBar

    private var session: Session? = null
    private var installRequested = false
    private val background = BackgroundRenderer()
    private var viewportWidth = 0
    private var viewportHeight = 0
    @Volatile private var viewportChanged = false

    @Volatile private var state = State.AIM
    @Volatile private var startRequested = false
    @Volatile private var startRequestedMs = 0L
    /** Set when Finish is tapped: the GL thread takes one last tracked frame to line the detail photo up with. */
    private val finishRequested = java.util.concurrent.atomic.AtomicBoolean(false)
    private var arCameraId: String? = null

    // Capture data (touched on the GL thread while capturing).
    private val keyframes = ArrayList<Keyframe>()
    private val keyframeDirs = ArrayList<FloatArray>()
    private var headCenter: FloatArray? = null
    private var frontAngle = 0f
    private var lastCaptureMs = 0L
    private val coverage = BooleanArray(COVERAGE_BINS)
    private var highViews = 0
    private val jpegWriter = Executors.newSingleThreadExecutor()
    private lateinit var workDir: File
    private var lastHint = ""

    private var savedUris: List<Uri> = emptyList()

    // Options (remembered between launches)
    private lateinit var optionsPanel: View
    private val prefs by lazy { getSharedPreferences("settings", MODE_PRIVATE) }
    @Volatile private var selfieMode = false
    /** Image mode: the head is built from one picture chosen from the library (no camera). */
    private var imageMode = false
    /** Guided mode (an Image-mode variant): five full-resolution front-camera photos taken with spoken guidance. */
    private var guidedMode = false
    /** Guided mode: 5 photos (front, left, right, chin up, head down) or 3 (front, left, right). */
    private var guidedCount = 5
    private val GUIDED_HINT get() = if (guidedCount == 3) GUIDED_HINT_3 else GUIDED_HINT_5
    private val guidedLauncher = registerForActivityResult(androidx.activity.result.contract.ActivityResultContracts.StartActivityForResult()) { res ->
        if (res.resultCode == RESULT_OK && GuidedPhotos.views.isNotEmpty()) processGuided()
        else if (state == State.AIM) showStatus("Guided photos cancelled.\n\n$GUIDED_HINT")
    }
    // The system photo picker (opens over the app on recent Android; older phones get the file chooser).
    private val pickImage = registerForActivityResult(androidx.activity.result.contract.ActivityResultContracts.PickVisualMedia()) { uri ->
        if (uri != null) processImage(uri) else if (imageMode && state == State.AIM) showStatus("No picture chosen.\n\n$IMAGE_HINT")
    }
    private var targetTriangles = LOW_TRIANGLES
    private lateinit var selfie: SelfieCapture
    private var headStyle = HeadStyle.REALISTIC
    private var hairStyle = HairStyle.NONE
    private lateinit var hairGroup: View
    private lateinit var editPanel: View
    /** AI post-process options from the preview's Post process list (only one post process at a time). */
    private var postEnhance = com.headscan.core.Enhance.NONE
    private var postAiSkin = false
    /** "Match head skin to face" button on the preview. */
    private var matchSkin = false
    /** Debug texture options (⋮ menu), all off on each app start. */
    private var dbgWholeHead = true
    private var dbgPhotoHair = false
    private var dbgRealSkin = false
    private var dbgWideBlend = false
    private var dbgMirrorFace = true
    private var dbgScatter = false
    private var dbgTint = false
    private var dbgEarSkin = true
    private var dbgShineViews = true
    private var dbgLightingSH9 = true
    private var dbgShineColour = true
    private var dbgMatchPhotos = true
    /** Fix photo options (⋮ menu), off on each app start. */
    private var fixFacialHair = false
    /** Beard drop-down on the preview. */
    private var editBeard = com.headscan.core.Beard.NONE
    private lateinit var editBeardGroup: View
    private lateinit var editBeardSpinner: android.widget.Spinner
    private lateinit var matchButton: android.widget.Button
    private var lastFit: com.headscan.core.HeadFit.Result? = null
    private var rearInput: Pair<List<Keyframe>, FloatArray>? = null      // kept so the preview can rebuild a rear scan
    private lateinit var editPost: android.widget.Spinner
    private var minimised = false
    private var editHair = HairStyle.NONE
    private var editDirty = false
    private var suppressEditEvents = false
    private lateinit var applyButton: Button
    private lateinit var editHairGroup: View
    private lateinit var editHairSpinner: android.widget.Spinner
    // Kept after processing so the preview can rebuild the selfie head with new head size / hair.
    private var selfieInput: Triple<List<Keyframe>, FloatArray, IntArray>? = null
    private var lastSettings = ScanSettings()
    // Hair colour sliders (preview): null hue = natural colour from the photos; tone -1..1.
    private lateinit var colorSliders: View
    private var hairHue: Float? = null
    private var hairTone = 0f
    private var recolorJob: kotlinx.coroutines.Job? = null
    private lateinit var previewView: PreviewView
    private var pendingResult: ScanResult? = null
    private var pendingCheck: android.graphics.Bitmap? = null
    /** Rear scans: why the face couldn't be used (shown on the preview), or null. */
    @Volatile private var rearProblem: String? = null
    /** Whether the last scan's sharp still photo was used (null = none was taken, e.g. Image mode). */
    @Volatile private var detailUsed: Boolean? = null
    /** Last save format picked (remembered between runs). */
    private val saveFormatDefault get() = ScanExporter.Format.values()
        .getOrElse(getPreferences(MODE_PRIVATE).getInt("save_format", 0)) { ScanExporter.Format.OBJ }
    private var saveFormatSet: ScanExporter.Format? = null
    private var saveFormat: ScanExporter.Format
        get() = saveFormatSet ?: saveFormatDefault
        set(v) { saveFormatSet = v }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        installCrashLog()
        setContentView(R.layout.activity_main)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        surfaceView = findViewById(R.id.surface_view)
        coverageView = findViewById(R.id.coverage_view)
        setupGuide()
        statusText = findViewById(R.id.status_text)
        actionButton = findViewById(R.id.action_button)
        secondaryButton = findViewById(R.id.secondary_button)
        progressBar = findViewById(R.id.progress)
        findViewById<TextView>(R.id.version_text).text = "v${BuildConfig.VERSION_NAME}"
        optionsPanel = findViewById(R.id.options_panel)
        previewView = findViewById(R.id.preview_view)
        applySystemBarInsets()
        // Every scan starts plain (no post process) and with no hair; both can be changed on the preview.
        headStyle = HeadStyle.REALISTIC
        hairGroup = findViewById(R.id.hair_group)
        hairStyle = HairStyle.NONE
        val hairSpinner = findViewById<android.widget.Spinner>(R.id.hair_spinner)
        setupHairSpinner(hairSpinner, hairStyle) { h ->
            hairStyle = h
            prefs.edit().putString("hair", h.name).apply()
        }
        setupShapeEditor()
        setupHairColorSliders()
        setupEraser()
        findViewById<View>(R.id.settings_button).setOnClickListener { showSettings() }
        findViewById<TextView>(R.id.minimise_button).setOnClickListener { v -> setMinimised(!minimised, v as TextView) }

        selfieMode = prefs.getBoolean("selfie", false)
        imageMode = prefs.getBoolean("image", false)
        guidedMode = imageMode && prefs.getBoolean("guided", false)
        guidedCount = if (prefs.getInt("guided_count", 5) == 3) 3 else 5
        hairGroup.visibility = View.VISIBLE     // every mode now builds the head from the head model, with a hairstyle
        targetTriangles = prefs.getInt("triangles", LOW_TRIANGLES)
        val qualityGroup = findViewById<RadioGroup>(R.id.quality_group)
        qualityGroup.check(if (targetTriangles == HIGH_TRIANGLES) R.id.quality_high else R.id.quality_low)
        setupModeSpinner(findViewById(R.id.mode_spinner))
        // The head model (shape AI) loads in the background; until it's ready the simple head is used.
        lifecycleScope.launch(Dispatchers.IO) {
            if (HeadModel.default == null) HeadModel.default = try { assets.open("ict_head.bin").use { HeadModel.load(it) } } catch (e: Throwable) { null }
            try { AiNets.install(this@MainActivity) } catch (e: Throwable) { /* AI post process options are skipped */ }
        }
        qualityGroup.setOnCheckedChangeListener { _, id ->
            targetTriangles = if (id == R.id.quality_high) HIGH_TRIANGLES else LOW_TRIANGLES
            prefs.edit().putInt("triangles", targetTriangles).apply()
        }

        surfaceView.preserveEGLContextOnPause = true
        surfaceView.setEGLContextClientVersion(2)
        surfaceView.setEGLConfigChooser(8, 8, 8, 8, 16, 0)
        surfaceView.setRenderer(this)
        surfaceView.renderMode = GLSurfaceView.RENDERMODE_CONTINUOUSLY

        workDir = File(cacheDir, "capture").apply { deleteRecursively(); mkdirs() }
        selfie = SelfieCapture(workDir) { nv21, w, h, file -> writeJpeg(nv21, w, h, file) }

        actionButton.setOnClickListener {
            when (state) {
                State.AIM -> if (guidedMode) {
                    guidedLauncher.launch(android.content.Intent(this, GuidedCaptureActivity::class.java).putExtra(GuidedCaptureActivity.EXTRA_PHOTOS, guidedCount))
                } else if (imageMode) {
                    showStatus("Opening your photos…")
                    pickImage.launch(androidx.activity.result.PickVisualMediaRequest(androidx.activity.result.contract.ActivityResultContracts.PickVisualMedia.ImageOnly))
                } else { startRequestedMs = SystemClock.uptimeMillis(); lastHint = ""; startRequested = true; showStatus(if (selfieMode) "Looking for your face…" else "Looking for the head…") }
                State.CAPTURING -> requestFinish()
                State.PREVIEW -> askNameAndSave()
                State.DONE -> resetScan()
                State.PROCESSING -> Unit
            }
        }
        secondaryButton.setOnClickListener {
            when (state) {
                State.CAPTURING -> resetScan()
                State.PREVIEW -> confirmDiscard()
                State.DONE -> shareResult()
                else -> Unit
            }
        }
        enterAim()
    }

    // ---------------------------------------------------------------- lifecycle

    override fun onResume() {
        super.onResume()
        if (state == State.PREVIEW || state == State.DONE) previewView.onResume()
        if (state != State.AIM && state != State.CAPTURING) return
        if (imageMode && state == State.AIM) return
        startArSession()
    }

    /** Switches between the rear (full head, depth) and front (selfie, face mesh) camera. */
    private fun switchCamera(useSelfie: Boolean) {
        surfaceView.onPause()
        session?.pause()
        session?.close()
        session = null
        selfieMode = useSelfie
        prefs.edit().putBoolean("selfie", useSelfie).apply()
        lastHint = ""
        viewportChanged = true
        actionButton.isEnabled = true
        startArSession()
    }

    private fun startArSession() {
        if (session == null) {
            try {
                if (ArCoreApk.getInstance().requestInstall(this, !installRequested) == ArCoreApk.InstallStatus.INSTALL_REQUESTED) {
                    installRequested = true
                    return
                }
                if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
                    ActivityCompat.requestPermissions(this, arrayOf(Manifest.permission.CAMERA), REQUEST_CAMERA)
                    return
                }
                val s = if (selfieMode) Session(this, EnumSet.of(Session.Feature.FRONT_CAMERA)) else Session(this)
                if (!selfieMode && !s.isDepthModeSupported(Config.DepthMode.AUTOMATIC)) {
                    s.close()
                    showFatal("This phone does not support the ARCore Depth API, which the rear-camera scan needs. Try Selfie mode instead.")
                    return
                }
                chooseCameraConfig(s, if (selfieMode) CameraConfig.FacingDirection.FRONT else CameraConfig.FacingDirection.BACK)
                val config = Config(s).apply {
                    if (selfieMode) {
                        augmentedFaceMode = Config.AugmentedFaceMode.MESH3D
                    } else {
                        depthMode = Config.DepthMode.AUTOMATIC
                        planeFindingMode = Config.PlaneFindingMode.DISABLED
                    }
                    focusMode = Config.FocusMode.AUTO
                    updateMode = Config.UpdateMode.LATEST_CAMERA_IMAGE
                    lightEstimationMode = Config.LightEstimationMode.DISABLED
                }
                try {
                    s.configure(config)
                } catch (e: Exception) {
                    s.close()
                    showFatal(if (selfieMode) "This phone doesn't support ARCore face tracking on the front camera." else "Could not configure AR: ${e.message}")
                    return
                }
                session = s
            } catch (e: UnavailableUserDeclinedInstallationException) {
                showFatal("Google Play Services for AR is required. Please install it and reopen the app."); return
            } catch (e: UnavailableArcoreNotInstalledException) {
                showFatal("Google Play Services for AR is required. Please install it and reopen the app."); return
            } catch (e: UnavailableApkTooOldException) {
                showFatal("Please update Google Play Services for AR."); return
            } catch (e: UnavailableSdkTooOldException) {
                showFatal("Please update this app."); return
            } catch (e: UnavailableDeviceNotCompatibleException) {
                showFatal("This phone does not support ARCore."); return
            } catch (e: Exception) {
                showFatal("Could not start AR: ${e.message}"); return
            }
        }
        try {
            session?.resume()
        } catch (e: CameraNotAvailableException) {
            showFatal("The camera is in use by another app.")
            session = null
            return
        }
        surfaceView.onResume()
    }

    override fun onPause() {
        super.onPause()
        surfaceView.onPause()
        previewView.onPause()
        session?.pause()
    }

    override fun onDestroy() {
        tts?.stop(); tts?.shutdown()
        session?.close()
        session = null
        jpegWriter.shutdown()
        super.onDestroy()
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQUEST_CAMERA && (grantResults.isEmpty() || grantResults[0] != PackageManager.PERMISSION_GRANTED)) {
            Toast.makeText(this, "Camera permission is needed to scan.", Toast.LENGTH_LONG).show()
            finish()
        }
        // On success onResume() runs again and creates the session.
    }

    /** Prefer a depth-sensor (ToF) config when available, then the largest CPU image (sharper texture). */
    private fun chooseCameraConfig(s: Session, facing: CameraConfig.FacingDirection) {
        val filter = CameraConfigFilter(s).setFacingDirection(facing)
        val configs = s.getSupportedCameraConfigs(filter)
        val best = configs
            // Larger tracking images can stop depth or tracking on some phones; the full-resolution
            // Finish photo gives the sharpness instead.
            .filter { it.imageSize.width <= 1920 }
            .maxWithOrNull(
                compareBy<CameraConfig> { if (it.depthSensorUsage == CameraConfig.DepthSensorUsage.REQUIRE_AND_USE) 1 else 0 }
                    .thenBy { it.imageSize.width * it.imageSize.height }
            )
        if (best != null) s.cameraConfig = best
        arCameraId = s.cameraConfig.cameraId
    }

    // ---------------------------------------------------------------- GL renderer

    override fun onSurfaceCreated(gl: GL10?, config: EGLConfig?) {
        GLES20.glClearColor(0f, 0f, 0f, 1f)
        background.createOnGlThread()
    }

    override fun onSurfaceChanged(gl: GL10?, width: Int, height: Int) {
        GLES20.glViewport(0, 0, width, height)
        viewportWidth = width
        viewportHeight = height
        viewportChanged = true
    }

    override fun onDrawFrame(gl: GL10?) {
        GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT or GLES20.GL_DEPTH_BUFFER_BIT)
        val s = session ?: return
        if (viewportChanged) {
            s.setDisplayGeometry(displayRotation(), viewportWidth, viewportHeight)
            viewportChanged = false
        }
        s.setCameraTextureName(background.textureId)
        val frame = try { s.update() } catch (e: Exception) { return }
        background.draw(frame)

        val camera = frame.camera
        if (selfieMode) {
            drawSelfieFrame(s, frame)
            return
        }
        if (camera.trackingState != TrackingState.TRACKING) {
            hint(trackingHint(camera.trackingFailureReason))
            return
        }
        when (state) {
            State.AIM -> if (startRequested) {
                startRequested = false
                tryStartCapture(frame, camera)
            } else {
                hint("Point the camera at the person's head from about half a metre away and tap Start – no need to aim.\n\nThe person being scanned must keep perfectly still.")
                showDistance(frame)
            }
            State.CAPTURING -> if (finishRequested.compareAndSet(true, false)) {
                val before = keyframes.size
                captureKeyframe(frame, camera)
                val fresh = keyframes.size > before
                runOnUiThread { finishCapture(fresh) }
            } else {
                maybeCaptureKeyframe(frame, camera)
            }
            else -> Unit
        }
    }

    private fun drawSelfieFrame(s: Session, frame: Frame) {
        when (state) {
            State.AIM -> {
                val face = selfie.findFace(s)
                if (startRequested) {
                    startRequested = false
                    if (face == null) { hint("No face found. Hold the phone at arm's length, face the screen, and tap Start again."); return }
                    selfie.reset()
                    state = State.CAPTURING
                    runOnUiThread { enterCapturing() }
                    hint(selfie.update(s, frame, force = true))
                } else {
                    hint(if (face == null) "Selfie mode: hold the phone at arm's length and look at the screen."
                    else "Face found. Hold the phone still, then tap Start and slowly turn your head.\n\nSelfie mode captures your real face and puts it on a generic head and neck.")
                }
            }
            State.CAPTURING -> {
                val before = selfie.keyframes.size
                if (finishRequested.compareAndSet(true, false)) {
                    selfie.update(s, frame, force = true)
                    val fresh = selfie.keyframes.size > before
                    runOnUiThread { finishCapture(fresh) }
                    return
                }
                hint(selfie.update(s, frame))
                showSelfieGuide()
                selfie.sideShotRequest?.let { req -> if (!sideShotBusy) { sideShotBusy = true; runOnUiThread { takeSideShot(req.first, req.second) } } }
                if (selfie.keyframes.size != before) {
                    val count = selfie.keyframes.size
                    runOnUiThread { actionButton.isEnabled = count >= SelfieCapture.MIN_KEYFRAMES }
                }
            }
            else -> Unit
        }
    }

    private fun writeJpeg(nv21: ByteArray, w: Int, h: Int, file: File) {
        jpegWriter.execute {
            FileOutputStream(file).use { YuvImage(nv21, ImageFormat.NV21, w, h, null).compressToJpeg(Rect(0, 0, w, h), 92, it) }
        }
    }

    @Suppress("DEPRECATION")
    private fun displayRotation(): Int =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) display?.rotation ?: Surface.ROTATION_0
        else windowManager.defaultDisplay.rotation

    private fun trackingHint(reason: TrackingFailureReason): String = when (reason) {
        TrackingFailureReason.INSUFFICIENT_LIGHT -> "Too dark – add more light."
        TrackingFailureReason.EXCESSIVE_MOTION -> "Moving too fast – slow down."
        TrackingFailureReason.INSUFFICIENT_FEATURES -> "Can't see enough detail – include more of the room in view."
        TrackingFailureReason.CAMERA_UNAVAILABLE -> "Camera unavailable."
        else -> "Move the phone slowly to start tracking…"
    }

    // ---------------------------------------------------------------- capture logic (GL thread)

    private var lastDistanceMs = 0L
    private var shownDistanceLabel = ""

    /** Rear camera, before Start: the Start button says if the person is too close or too far (middle of the view). */
    private fun showDistance(frame: Frame) {
        val now = SystemClock.uptimeMillis()
        if (now - lastDistanceMs < 300) return
        lastDistanceMs = now
        val d = try {
            frame.acquireDepthImage16Bits().use { img ->
                val w = img.width; val h = img.height
                val depth = ImageUtils.depthToShorts(img)
                val vals = ArrayList<Int>()
                for (y in h / 3 until 2 * h / 3) for (x in w / 3 until 2 * w / 3) {
                    val v = depth[y * w + x].toInt() and 0xFFFF
                    if (v in 100..5000) vals.add(v)
                }
                if (vals.size < 20) 0f else { vals.sort(); vals[vals.size / 4] / 1000f }   // nearer quarter: the head, not the wall
            }
        } catch (e: Exception) { 0f }
        val label = when {
            d <= 0f -> "Start"
            d < MIN_GOOD_DIST -> "Start · too close"
            d > MAX_GOOD_DIST -> "Start · too far"
            else -> "Start · distance OK"
        }
        if (label == shownDistanceLabel) return
        shownDistanceLabel = label
        runOnUiThread { if (state == State.AIM && !imageMode && !selfieMode) actionButton.text = label }
    }

    private fun tryStartCapture(frame: Frame, camera: Camera) {
        val depthImage = try { frame.acquireDepthImage16Bits() } catch (e: NotYetAvailableException) {
            // Depth can take a moment after tracking starts: keep trying for a few seconds before giving up.
            if (SystemClock.uptimeMillis() - startRequestedMs < START_RETRY_MS) {
                startRequested = true
                hint("Waiting for the depth sensor… move the phone very slightly side to side.")
            } else {
                hint("The depth sensor isn't ready yet – move the phone slowly side to side and tap Start again.")
            }
            return
        }
        // No aiming needed: the head is the nearest solid thing in the middle of the view.
        val found = depthImage.use { img ->
            val dw = img.width; val dh = img.height
            ImageUtils.nearestHead(ImageUtils.depthToShorts(img), dw, dh)?.let { Pair(it, ImageUtils.depthIntrinsics(camera, dw, dh)) }
        }
        if (found == null) {
            if (SystemClock.uptimeMillis() - startRequestedMs < START_RETRY_MS) {
                startRequested = true
                hint("Looking for the head… point the phone at the person from about half a metre away.")
            } else {
                hint("Couldn't find the head. Stand 30 cm – 1.2 m from the person with their head in view and tap Start again.")
            }
            return
        }
        val (uvd, di) = found
        val d = uvd.third
        val pose = camera.pose
        val t = pose.translation
        // Ray through the found pixel (depth is measured along the camera's view axis).
        val rx0 = (uvd.first - di.cx) / di.fx * d; val ry0 = -(uvd.second - di.cy) / di.fy * d
        val hitCam = floatArrayOf(rx0, ry0, -d)
        val hit = pose.transformPoint(hitCam)
        val fwd0 = floatArrayOf(hit[0] - t[0], hit[1] - t[1], hit[2] - t[2])
        val fl0 = sqrt(fwd0[0] * fwd0[0] + fwd0[1] * fwd0[1] + fwd0[2] * fwd0[2])
        val fwd = floatArrayOf(fwd0[0] / fl0, fwd0[1] / fl0, fwd0[2] / fl0)
        // Push the centre ~10 cm into the head along the horizontal view direction.
        var hx = fwd[0]; var hz = fwd[2]
        val hl = sqrt(hx * hx + hz * hz).coerceAtLeast(1e-4f)
        hx /= hl; hz /= hl
        headCenter = floatArrayOf(hit[0] + hx * HEAD_DEPTH, hit[1] + 0.02f, hit[2] + hz * HEAD_DEPTH)
        frontAngle = atan2(-hx, -hz)
        keyframes.clear(); keyframeDirs.clear(); coverage.fill(false); highViews = 0
        lastCaptureMs = 0
        state = State.CAPTURING
        runOnUiThread { enterCapturing() }
        captureKeyframe(frame, camera)
    }

    private fun maybeCaptureKeyframe(frame: Frame, camera: Camera) {
        val c = headCenter ?: return
        val t = camera.pose.translation
        val dx = t[0] - c[0]; val dy = t[1] - c[1]; val dz = t[2] - c[2]
        val dist = sqrt(dx * dx + dy * dy + dz * dz)
        val dir = floatArrayOf(dx / dist, dy / dist, dz / dist)
        val z = camera.pose.zAxis
        // angle between camera forward (-Z) and the direction to the head centre
        val aim = Math.toDegrees(acos((-(z[0] * -dir[0] + z[1] * -dir[1] + z[2] * -dir[2])).coerceIn(-1f, 1f).toDouble()))
        when {
            dist < MIN_DIST -> { hint(captureHint("Too close – step back a little.")); showPosition(dir); return }
            dist > MAX_DIST -> { hint(captureHint("Too far – move closer.")); showPosition(dir); return }
            aim > MAX_AIM_DEG -> { hint(captureHint("Point the phone back at the head.")); showPosition(dir); return }
        }
        hint(captureHint(null))
        showPosition(dir)
        val now = SystemClock.uptimeMillis()
        if (now - lastCaptureMs < MIN_INTERVAL_MS || keyframes.size >= MAX_KEYFRAMES) return
        var minAngle = 180.0
        for (k in keyframeDirs) {
            val dot = (k[0] * dir[0] + k[1] * dir[1] + k[2] * dir[2]).coerceIn(-1f, 1f)
            minAngle = minOf(minAngle, Math.toDegrees(acos(dot.toDouble())))
        }
        if (minAngle >= NEW_VIEW_DEG) captureKeyframe(frame, camera)
    }

    private fun captureHint(problem: String?): String {
        val covered = coverage.count { it }
        val sb = StringBuilder()
        sb.append("Captured ${keyframes.size} views · ${covered * 100 / COVERAGE_BINS}% of the way around\n")
        sb.append(problem ?: when {
            covered < FINISH_BINS -> walkText() + " You can finish at three-quarters of the ring."
            covered < COVERAGE_BINS || highViews < 2 -> "That's enough to finish: stand in front of the face and tap Finish. Or, for a better result, " +
                (if (covered < COVERAGE_BINS) walkText().replaceFirstChar { it.lowercase() } else "raise the phone over the top of the head, still pointing at it.")
            else -> "All done! Stand in front of the face and tap Finish – a full-resolution photo is taken from there."
        })
        return sb.toString()
    }

    private fun captureKeyframe(frame: Frame, camera: Camera) {
        val c = headCenter ?: return
        val depthImage = try { frame.acquireDepthImage16Bits() } catch (e: NotYetAvailableException) { return }
        val cameraImage = try { frame.acquireCameraImage() } catch (e: NotYetAvailableException) { depthImage.close(); return }
        class Raw(val depth: ShortArray, val dw: Int, val dh: Int, val nv21: ByteArray, val cw: Int, val ch: Int)
        val raw = try {
            if (cameraImage.format != ImageFormat.YUV_420_888) null
            else Raw(
                ImageUtils.depthToShorts(depthImage), depthImage.width, depthImage.height,
                ImageUtils.yuvToNv21(cameraImage), cameraImage.width, cameraImage.height,
            )
        } finally {
            depthImage.close()
            cameraImage.close()
        } ?: return
        val depth = raw.depth; val dw = raw.dw; val dh = raw.dh
        val nv21 = raw.nv21; val cw = raw.cw; val ch = raw.ch
        val camToWorld = FloatArray(16).also { camera.pose.toMatrix(it, 0) }
        val worldToCam = FloatArray(16).also { camera.pose.inverse().toMatrix(it, 0) }
        val depthIntr = ImageUtils.depthIntrinsics(camera, dw, dh)
        val colorIntr = ImageUtils.toIntrinsics(camera.imageIntrinsics)

        val file = File(workDir, "kf_%03d.jpg".format(keyframes.size))
        writeJpeg(nv21, cw, ch, file)
        keyframes.add(Keyframe(camToWorld, worldToCam, depth, dw, dh, depthIntr, colorIntr, file.absolutePath, sharpness = Sharpness.of(nv21, cw, ch)))

        val dx = camToWorld[12] - c[0]; val dy = camToWorld[13] - c[1]; val dz = camToWorld[14] - c[2]
        val dist = sqrt(dx * dx + dy * dy + dz * dz)
        keyframeDirs.add(floatArrayOf(dx / dist, dy / dist, dz / dist))
        val elevation = Math.toDegrees(Math.asin((dy / dist).toDouble()))
        if (elevation > 35) highViews++
        if (elevation < 60) {
            var az = Math.toDegrees((atan2(dx, dz) - frontAngle).toDouble())
            az = ((az % 360) + 360) % 360
            coverage[((az / 360.0) * COVERAGE_BINS).toInt().coerceIn(0, COVERAGE_BINS - 1)] = true
        }
        lastCaptureMs = SystemClock.uptimeMillis()
        buzz()
        val snapshot = coverage.copyOf()
        val count = keyframes.size
        runOnUiThread {
            coverageView.update(snapshot, crosshair = false)
            actionButton.isEnabled = count >= MIN_KEYFRAMES
        }
    }

    /** A short buzz for each captured view. */
    private fun buzz() {
        val v = getSystemService(android.content.Context.VIBRATOR_SERVICE) as? android.os.Vibrator ?: return
        try {
            if (Build.VERSION.SDK_INT >= 26) v.vibrate(android.os.VibrationEffect.createOneShot(18, 120))
            else @Suppress("DEPRECATION") v.vibrate(18)
        } catch (e: Throwable) { }
    }

    /** Moves the "you are here" dot on the ring and points the arrow towards the nearest gap. */
    private fun showPosition(dir: FloatArray) {
        var az = Math.toDegrees((atan2(dir[0], dir[2]) - frontAngle).toDouble())
        az = ((az % 360) + 360) % 360
        val bin = ((az / 360.0) * COVERAGE_BINS).toInt().coerceIn(0, COVERAGE_BINS - 1)
        var way = 0
        if (!coverage[bin] || coverage.count { it } < COVERAGE_BINS) {
            for (step in 0 until COVERAGE_BINS) {
                if (!coverage[(bin + step) % COVERAGE_BINS]) { way = if (step == 0) 0 else 1; break }
                if (!coverage[(bin - step + COVERAGE_BINS) % COVERAGE_BINS]) { way = -1; break }
            }
        }
        if (bin == shownBin && way == shownWay) return
        shownBin = bin; shownWay = way
        runOnUiThread { coverageView.setPosition(bin, way) }
    }
    private var shownBin = -2
    private var shownWay = 0

    /** Rear capture: which way to walk, in words (the yellow arrow on the ring points the same way). */
    private fun walkText(): String = when (shownWay) {
        1 -> "Walk slowly to your right around the head, keeping the phone pointed at it."
        -1 -> "Walk slowly to your left around the head, keeping the phone pointed at it."
        else -> "Hold the phone here, pointed at the head, for a moment."
    }

    // ---------------------------------------------------------------- processing

    /** Finish tapped: grab one last tracked frame on the GL thread, then take the detail photo. */
    private fun requestFinish() {
        val minFrames = if (selfieMode) SelfieCapture.MIN_KEYFRAMES else MIN_KEYFRAMES
        val have = if (selfieMode) selfie.keyframes.size else keyframes.size
        if (have < minFrames) {
            Toast.makeText(this, "Capture at least $minFrames views first.", Toast.LENGTH_SHORT).show()
            return
        }
        actionButton.isEnabled = false
        secondaryButton.isEnabled = false
        finishRequested.set(true)
        // If tracking is lost the GL thread won't get to it: go ahead without the detail photo.
        statusText.postDelayed({ if (finishRequested.compareAndSet(true, false)) finishCapture(false) }, 1500)
    }

    @Volatile private var sideShotBusy = false

    /**
     * Selfie mode, mid-scan: the head is turned to one side. Tracking is paused for about a second while the normal
     * camera takes a full-resolution still, which is lined up with the tracked view [anchor] taken just before.
     */
    private fun takeSideShot(side: Int, anchor: Keyframe) {
        if (state != State.CAPTURING || !selfieMode) { sideShotBusy = false; selfie.sideShotRequest = null; return }
        actionButton.isEnabled = false
        surfaceView.onPause()
        session?.pause()
        showStatus("Hold still – taking a sharp photo of this side of your face…")
        DetailPhoto.capture(this, front = true, cameraId = arCameraId) { shot ->
            lifecycleScope.launch(Dispatchers.Default) {
                jpegWriter.submit(Runnable {}).get()
                val kf = if (shot == null) null else try { DetailPhoto.toKeyframe(shot, anchor, workDir, "detail_side$side.jpg") } catch (e: Throwable) { null }
                withContext(Dispatchers.Main) {
                    selfie.sideShotResult(side, kf)
                    selfie.sideShotRequest = null
                    if (state != State.CAPTURING) { sideShotBusy = false; return@withContext }
                    showStatus(if (kf != null) "Got it. Carry on turning slowly." else "That sharp photo didn't line up; it will try again next time you turn this way.")
                    resumeTracking(0)
                }
            }
        }
    }

    /** Restarts ARCore after a sharp photo; the camera can take a moment to be released, so it retries. */
    private fun resumeTracking(attempt: Int) {
        if (state != State.CAPTURING) { sideShotBusy = false; return }
        try {
            session?.resume()
        } catch (e: CameraNotAvailableException) {
            if (attempt < 15) { statusText.postDelayed({ resumeTracking(attempt + 1) }, 200); return }
            sideShotBusy = false
            showStatus("The camera didn't come back. Tap Finish to build with what was captured.")
            actionButton.isEnabled = selfie.keyframes.size >= SelfieCapture.MIN_KEYFRAMES
            return
        }
        surfaceView.onResume()
        actionButton.isEnabled = selfie.keyframes.size >= SelfieCapture.MIN_KEYFRAMES
        sideShotBusy = false
    }

    /** @param anchorFresh the last keyframe was taken just now, so the detail photo can be lined up with it. */
    private fun finishCapture(anchorFresh: Boolean) {
        if (state != State.CAPTURING) return
        secondaryButton.isEnabled = true
        state = State.PROCESSING
        surfaceView.onPause()   // blocks until the GL thread is paused, so the keyframe list is stable
        session?.pause()
        val isSelfie = selfieMode
        val frames = ArrayList(if (isSelfie) selfie.keyframes else keyframes)
        enterProcessing()
        if (anchorFresh && frames.isNotEmpty()) {
            takeDetailPhoto(frames, 1)
        } else {
            processCapture(frames, null)
        }
    }

    /**
     * Takes the sharp still photo and lines it up with the last tracked view. If it doesn't line up (the head or
     * phone moved), it is taken again, up to [DETAIL_TRIES] times; then the person gets advice and can try again,
     * carry on without it, or cancel back to the start.
     */
    private fun takeDetailPhoto(frames: ArrayList<Keyframe>, attempt: Int) {
        val isSelfie = selfieMode
        val hold = if (isSelfie) "hold still and keep looking at the screen" else "hold the phone still"
        showStatus(if (attempt == 1) "Taking a sharp photo – $hold…"
            else "The sharp photo didn't line up. Taking another ($attempt of $DETAIL_TRIES) – $hold, just like when you tapped Finish…")
        DetailPhoto.capture(this, front = isSelfie, cameraId = arCameraId) { shot ->
            lifecycleScope.launch(Dispatchers.Default) {
                jpegWriter.submit(Runnable {}).get()   // the last tracked photo must be on disk to line up with
                runOnUiThread { showStatus("Lining up the sharp photo…") }
                val detail = if (shot == null) null else try { DetailPhoto.toKeyframe(shot, frames.last(), workDir) } catch (e: Throwable) { null }
                withContext(Dispatchers.Main) {
                    when {
                        detail != null -> processCapture(frames, detail)
                        attempt < DETAIL_TRIES -> takeDetailPhoto(frames, attempt + 1)
                        else -> askDetailFailed(frames)
                    }
                }
            }
        }
    }

    private fun askDetailFailed(frames: ArrayList<Keyframe>) {
        val selfie = selfieMode
        val advice = (if (selfie) "The sharp photo is what gives the face its detail (the scan photos are low resolution), " +
            "but it couldn't be lined up with your scan.\n\nTo help:\n" +
            "• Keep your head and the phone completely still for a second after tapping Finish.\n" +
            "• Keep looking at the screen, with your whole face in view, as you were when you tapped Finish.\n"
        else "The sharp photo couldn't be lined up with the scan.\n\nTo help:\n" +
            "• Keep the phone completely still for a second after tapping Finish, pointing at the face.\n" +
            "• Ask the person not to move.\n") +
            "• Use bright, even light: in dim light the camera blurs the photo.\n\n" +
            "Try again (get back into the same position first), carry on without it (a softer face), or cancel and start again."
        AlertDialog.Builder(this)
            .setTitle("The sharp photo didn't line up")
            .setMessage(advice)
            .setCancelable(false)
            .setPositiveButton("Try again") { _, _ -> takeDetailPhoto(frames, 1) }
            .setNeutralButton("Continue without it") { _, _ -> processCapture(frames, null, skippedDetail = true) }
            .setNegativeButton("Cancel") { _, _ -> resetScan() }
            .show()
    }

    private fun processCapture(frames: ArrayList<Keyframe>, detail: Keyframe?, skippedDetail: Boolean = false) {
        val isSelfie = selfieMode
        val center = if (isSelfie) FloatArray(3) else headCenter!!.copyOf()
        val faceVerts = if (isSelfie) selfie.averagedVertices() else null
        val faceTris = if (isSelfie) selfie.triangles else null
        val settings = ScanSettings(targetTriangles = targetTriangles, style = headStyle, hairStyle = hairStyle,
            faceOffsetZ = if (isSelfie) DEFAULT_FACE_Z else 0f, enhance = postEnhance, aiSkin = postAiSkin, matchHeadSkin = matchSkin,
            wholeHeadPhoto = dbgWholeHead, photoHair = dbgPhotoHair, realSkinFill = dbgRealSkin, wideBlend = dbgWideBlend, mirrorFace = dbgMirrorFace,
            skinScatter = dbgScatter, skinTint = dbgTint, beard = editBeard, continueFacialHair = fixFacialHair,
            earOwnSkin = dbgEarSkin, shineViews = dbgShineViews, lightingSH9 = dbgLightingSH9, shineColour = dbgShineColour, matchPhotos = dbgMatchPhotos)
        lastSettings = settings
        showStatus("Building 3D model…")
        lifecycleScope.launch(Dispatchers.Default) {
            try {
                jpegWriter.submit(Runnable {}).get()   // wait for pending JPEG writes
                var detailNote = if (skippedDetail) " (without the sharp photo)" else ""
                if (detail != null) frames.add(detail)
                // Sharp stills of the sides of the face, taken mid-scan (after the detail photo is lined up with the last view).
                if (isSelfie) frames.addAll(selfie.sideShots)
                detailUsed = if (detail != null) true else if (skippedDetail) false else null
                selfieInput = if (isSelfie && faceVerts != null && faceTris != null) Triple(frames, faceVerts, faceTris) else null
                rearInput = if (!isSelfie) Pair(frames, center) else null
                // Selfie mode: the person's outline in each photo, to measure the head.
                val outlines = if (isSelfie) {
                    runOnUiThread { showStatus("Measuring your head from the photos…") }
                    try { Silhouettes.compute(frames) } catch (e: Throwable) { null }
                } else null
                val colorSource = photoSource()
                val onProgress = { msg: String, p: Float ->
                    runOnUiThread { showStatus("Building 3D model$detailNote…\n$msg"); progressBar.progress = (p * 100).toInt() }
                }
                var pipeline = HeadScanPipeline(settings)
                // Rear camera: find the face in the scan photos, so the head model can be fitted and everything below
                // the neck (clothes) left out. Falls back to the plain depth scan if no face is found.
                rearProblem = null
                val rear = if (isSelfie) null else {
                    runOnUiThread { showStatus("Finding the face in the photos…") }
                    try {
                        val found = RearFaces.find(frames)
                        val built = if (found.landmarks.isEmpty()) null else RearFace.build(frames, found.landmarks, found.triangles)
                        if (built == null) rearProblem = if (found.landmarks.isEmpty())
                            "no face was found in any of the ${found.photos} photos (keep the whole face in view, in good light)."
                        else "a face was found in ${found.landmarks.size} of ${found.photos} photos, but " + (RearFace.lastProblem ?: "it couldn't be used") + "."
                        built
                    } catch (e: Throwable) { rearProblem = "Finding the face failed: ${e.message ?: e.javaClass.simpleName}."; null }
                }
                if (!isSelfie && rear == null) detailNote += " (no face found in the photos: plain depth scan)"
                val result = if (isSelfie) {
                    if (faceVerts == null || faceTris == null) throw ScanException("No face mesh was captured.")
                    pipeline.runSelfie(frames, faceVerts, faceTris, colorSource, onProgress, silhouettes = outlines)
                } else if (rear != null) {
                    pipeline = HeadScanPipeline(settings.copy(headShape = rear.shape))
                    selfieInput = Triple(rear.keyframes, rear.faceVertices, rear.faceTriangles)
                    rearInput = null
                    pipeline.runSelfie(rear.keyframes, rear.faceVertices, rear.faceTriangles, colorSource, onProgress)
                } else {
                    pipeline.run(frames, center, colorSource, onProgress)
                }
                // Selfie mode: also save a photo with the face mesh drawn on it, to check the texture lines up.
                val check = if (isSelfie && faceVerts != null) AlignmentCheck.draw(frames.first(), faceVerts) else null
                withContext(Dispatchers.Main) {
                    // Keep the measured head for rebuilds (hairstyle, style), so it isn't measured again.
                    lastSettings = settings.copy(headShape = result.headShape)
                    lastFit = result.headFit
                    reviewTexture(result, check)
                }
            } catch (e: Throwable) {
                withContext(Dispatchers.Main) {
                    savedUris = emptyList()
                    enterDone("Scan failed: ${e.message ?: e.javaClass.simpleName}\n\nTry again with better light, slower movement and the head kept centred.")
                }
            }
        }
    }

    private fun photoSource() = ColorSource { kf ->
        val bmp = BitmapFactory.decodeFile(kf.colorRef)
            ?: throw ScanException("Could not read captured photo ${kf.colorRef}")
        val px = IntArray(bmp.width * bmp.height)
        bmp.getPixels(px, 0, bmp.width, 0, 0, bmp.width, bmp.height)
        RgbImage(bmp.width, bmp.height, px).also { bmp.recycle() }
    }

    /** Rebuilds the selfie head with the head size and hairstyle chosen in the preview. */
    private fun applyEdits() {
        val input = selfieInput ?: return
        val settings = lastSettings.copy(
            hairStyle = editHair,
            style = headStyle,
            enhance = postEnhance,
            aiSkin = postAiSkin,
            matchHeadSkin = matchSkin,
            wholeHeadPhoto = dbgWholeHead,
            photoHair = dbgPhotoHair,
            realSkinFill = dbgRealSkin,
            wideBlend = dbgWideBlend,
            mirrorFace = dbgMirrorFace,
            skinScatter = dbgScatter,
            skinTint = dbgTint,
            beard = editBeard,
            continueFacialHair = fixFacialHair,
            earOwnSkin = dbgEarSkin, shineViews = dbgShineViews, lightingSH9 = dbgLightingSH9, shineColour = dbgShineColour, matchPhotos = dbgMatchPhotos,
        )
        state = State.PROCESSING
        actionButton.isEnabled = false
        secondaryButton.isEnabled = false
        applyButton.isEnabled = false
        progressBar.visibility = View.VISIBLE
        progressBar.progress = 0
        lifecycleScope.launch(Dispatchers.Default) {
            try {
                val result = HeadScanPipeline(settings).runSelfie(input.first, input.second, input.third, photoSource(), progress = { msg, p ->
                    runOnUiThread { showStatus("Rebuilding head…\n$msg"); progressBar.progress = (p * 100).toInt() }
                })
                withContext(Dispatchers.Main) {
                    lastSettings = settings
                    secondaryButton.isEnabled = true
                    enterPreview(result, pendingCheck, fresh = false)
                }
            } catch (e: Throwable) {
                withContext(Dispatchers.Main) {
                    state = State.PREVIEW
                    progressBar.visibility = View.GONE
                    actionButton.isEnabled = true
                    secondaryButton.isEnabled = true
                    applyButton.isEnabled = true
                    showStatus("Couldn't rebuild: ${e.message}. Try smaller changes.")
                }
            }
        }
    }

    private fun askNameAndSave() {
        val result = pendingResult ?: return
        val input = EditText(this).apply {
            setText(ScanExporter.defaultName())
            setSelectAllOnFocus(true)
            isSingleLine = true
        }
        val pad = (20 * resources.displayMetrics.density).toInt()
        val formats = ScanExporter.Format.values()
        val formatLabel = android.widget.TextView(this).apply { text = "Save as:"; setPadding(0, pad / 2, 0, 0) }
        val formatSpinner = android.widget.Spinner(this).apply {
            adapter = android.widget.ArrayAdapter(this@MainActivity, android.R.layout.simple_spinner_dropdown_item, formats.map { it.label })
            setSelection(saveFormat.ordinal)
        }
        val box = android.widget.LinearLayout(this).apply {
            orientation = android.widget.LinearLayout.VERTICAL
            setPadding(pad, pad / 2, pad, 0)
            addView(input); addView(formatLabel); addView(formatSpinner)
        }
        AlertDialog.Builder(this)
            .setTitle("Save head scan")
            .setMessage("Name for this model:")
            .setView(box)
            .setPositiveButton("Save") { _, _ ->
                saveFormat = formats[formatSpinner.selectedItemPosition.coerceIn(0, formats.size - 1)]
                getPreferences(MODE_PRIVATE).edit().putInt("save_format", saveFormat.ordinal).apply()
                save(result.withHairColor(hairHue, hairTone), input.text.toString())
            }
            .setNegativeButton("Cancel", null)
            .show()
        input.requestFocus()
    }

    private fun save(result: ScanResult, name: String) {
        actionButton.isEnabled = false
        secondaryButton.isEnabled = false
        showStatus("Saving…")
        val check = pendingCheck
        val strokes = eraseStrokes.toList()
        lifecycleScope.launch(Dispatchers.IO) {
            try {
                val format = saveFormat
                val saved = ScanExporter.save(this@MainActivity, TextureEraser.apply(result, strokes), name, check, format)
                withContext(Dispatchers.Main) {
                    pendingCheck = null
                    savedUris = saved.uris
                    secondaryButton.isEnabled = true
                    val tip = when (format) {
                        ScanExporter.Format.OBJ -> "Keep the .obj, .mtl and .png together when copying them."
                        ScanExporter.Format.GLB -> "The .glb holds the model and texture in one file."
                        ScanExporter.Format.SOURCE -> "Half-Life 2: copy the materials folder into your game folder, then compile the .qc with studiomdl (see README_Source.txt)."
                        ScanExporter.Format.ALL -> "OBJ, glTF (.glb) and the Half-Life 2 pack (see README_Source.txt) are all in the folder."
                    }
                    enterDone("Saved to ${saved.location}\n\n${result.triangleCount} triangles, ${result.textureSize}×${result.textureSize} texture. " + tip)
                }
            } catch (e: Throwable) {
                withContext(Dispatchers.Main) {
                    actionButton.isEnabled = true
                    secondaryButton.isEnabled = true
                    showStatus("Couldn't save: ${e.message}. Try again.")
                }
            }
        }
    }

    /** Preview editor: size (live), GoldenEye / realistic style and hairstyle; the head rebuilds by itself. */
    private fun setupShapeEditor() {
        editPanel = findViewById(R.id.edit_panel)
        applyButton = findViewById(R.id.edit_apply)
        editHairGroup = findViewById(R.id.edit_hair_group)
        editBeardGroup = findViewById(R.id.edit_beard_group)
        editBeardSpinner = findViewById(R.id.edit_beard_spinner)
        val beards = com.headscan.core.Beard.values()
        val beardAdapter = android.widget.ArrayAdapter(this, R.layout.spinner_item, beards.map { beardLabel(it) })
        beardAdapter.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item)
        editBeardSpinner.adapter = beardAdapter
        editBeardSpinner.setSelection(beards.indexOf(editBeard), false)
        editBeardSpinner.onItemSelectedListener = object : android.widget.AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: android.widget.AdapterView<*>?, view: View?, position: Int, id: Long) {
                val b = beards[position]
                if (b != editBeard) {
                    editBeard = b
                    if (!suppressEditEvents) markDirty()
                }
            }
            override fun onNothingSelected(parent: android.widget.AdapterView<*>?) {}
        }
        editHairSpinner = findViewById(R.id.edit_hair_spinner)
        editPost = findViewById(R.id.edit_postprocess)
        val postAdapter = android.widget.ArrayAdapter(this, R.layout.spinner_item, POST_PROCESSES)
        postAdapter.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item)
        editPost.adapter = postAdapter
        editPost.setSelection(postIndex(), false)
        editPost.onItemSelectedListener = object : android.widget.AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: android.widget.AdapterView<*>?, view: View?, position: Int, id: Long) {
                if (position != postIndex()) {
                    setPost(position)
                    if (!suppressEditEvents) markDirty()
                }
            }
            override fun onNothingSelected(parent: android.widget.AdapterView<*>?) {}
        }
        matchButton = findViewById(R.id.edit_match_skin)
        matchButton.setOnClickListener {
            matchSkin = !matchSkin
            updateMatchButton()
            markDirty()
        }
        updateMatchButton()
        setupHairSpinner(editHairSpinner, HairStyle.NONE) { h ->
            if (h != editHair) {
                editHair = h
                if (!suppressEditEvents) markDirty()
            }
        }
        applyButton.setOnClickListener { applyEdits() }
        findViewById<View>(R.id.edit_reset).setOnClickListener { previewView.resetZoom() }
        resetShape(HairStyle.NONE)
    }

    /** Position in the Post process list for the current choice. */
    private fun postIndex(): Int = when {
        headStyle == HeadStyle.GOLDENEYE_SOURCE -> 1
        postEnhance == com.headscan.core.Enhance.SHARPEN -> 2
        postEnhance == com.headscan.core.Enhance.DENOISE -> 3
        postAiSkin -> 4
        else -> 0
    }

    private fun setPost(position: Int) {
        headStyle = if (position == 1) HeadStyle.GOLDENEYE_SOURCE else HeadStyle.REALISTIC
        postEnhance = when (position) {
            2 -> com.headscan.core.Enhance.SHARPEN
            3 -> com.headscan.core.Enhance.DENOISE
            else -> com.headscan.core.Enhance.NONE
        }
        postAiSkin = position == 4
    }

    private fun updateMatchButton() {
        if (!::matchButton.isInitialized) return
        matchButton.text = if (matchSkin) "Undo head skin match" else "Match head skin to face"
    }

    /** The two vertical sliders at the side of the preview: hair colour (rainbow) and tone (dark to light). */
    private fun setupHairColorSliders() {
        colorSliders = findViewById(R.id.color_sliders)
        // Keep the sliders just below the instructions and the — / ⋮ buttons, so they never cover them
        // (the instructions change height as their text changes or when minimised).
        val topPanel = findViewById<View>(R.id.top_panel)
        topPanel.addOnLayoutChangeListener { _, _, _, _, bottom, _, _, _, _ ->
            val lp = colorSliders.layoutParams as android.widget.FrameLayout.LayoutParams
            val want = bottom + (8 * resources.displayMetrics.density).toInt()
            if (lp.topMargin != want) colorSliders.post { lp.topMargin = want; colorSliders.layoutParams = lp }
        }
        val hue = findViewById<SeekBar>(R.id.hair_hue)
        val tone = findViewById<SeekBar>(R.id.hair_tone)
        val hueLabel = findViewById<TextView>(R.id.hair_hue_label)
        val toneLabel = findViewById<TextView>(R.id.hair_tone_label)
        val density = resources.displayMetrics.density
        // Track: photo colour, then natural shades (black to white), then the rainbow — drawn by sampling
        // the slider evenly, so each colour sits where it will be picked.
        val rainbow = IntArray(60) { k ->
            val pos = (k + 0.5f) / 60f * hue.max
            val h = hueFor(pos.toInt(), hue.max)
            when {
                h == null -> 0xFF6A6A6A.toInt()
                h >= com.headscan.core.HairColor.NATURAL -> com.headscan.core.HairColor.naturalShade(h - com.headscan.core.HairColor.NATURAL)
                else -> com.headscan.core.HairColor.hsv(h, 0.9f, 0.95f)
            }
        }
        hue.progressDrawable = android.graphics.drawable.GradientDrawable(
            android.graphics.drawable.GradientDrawable.Orientation.LEFT_RIGHT, rainbow,
        ).apply { cornerRadius = 4 * density; setSize(0, (8 * density).toInt()) }
        tone.progressDrawable = android.graphics.drawable.GradientDrawable(
            android.graphics.drawable.GradientDrawable.Orientation.LEFT_RIGHT, intArrayOf(0xFF111111.toInt(), 0xFF888888.toInt(), 0xFFF2F2F2.toInt()),
        ).apply { cornerRadius = 4 * density; setSize(0, (8 * density).toInt()) }
        val listener = object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(sb: SeekBar, progress: Int, fromUser: Boolean) {
                hairHue = hueFor(hue.progress, hue.max)
                hairTone = (tone.progress - 50) / 50f
                hueLabel.text = when {
                    hairHue == null -> "Photo"
                    hairHue!! >= com.headscan.core.HairColor.NATURAL -> "Natural"
                    else -> "Rainbow"
                }
                toneLabel.text = "Tone"
                if (fromUser) refreshHairColor()
            }
            override fun onStartTrackingTouch(sb: SeekBar) {}
            override fun onStopTrackingTouch(sb: SeekBar) {}
        }
        hue.setOnSeekBarChangeListener(listener)
        tone.setOnSeekBarChangeListener(listener)
        findViewById<View>(R.id.edit_reset).setOnLongClickListener {
            hue.progress = 0; tone.progress = 50; refreshHairColor(); true
        }
        hueLabel.text = "Photo"
    }

    /** Colour slider position: photo colour, then natural shades, then rainbow hues (see [HairColor.target]). */
    private fun hueFor(progress: Int, max: Int): Float? {
        val f = progress.toFloat() / max
        return when {
            f < HUE_PHOTO_END -> null
            f < HUE_NATURAL_END -> com.headscan.core.HairColor.NATURAL + (f - HUE_PHOTO_END) / (HUE_NATURAL_END - HUE_PHOTO_END)
            else -> (f - HUE_NATURAL_END) / (1f - HUE_NATURAL_END) * 360f
        }
    }

    /** Recolours the preview texture in the background; only the latest slider position is applied. */
    private fun refreshHairColor() {
        val base = pendingResult ?: return
        val strokes = eraseStrokes.toList()
        if (!base.canRecolorHair && strokes.isEmpty()) return
        val hue = hairHue; val tone = hairTone
        recolorJob?.cancel()
        recolorJob = lifecycleScope.launch(Dispatchers.Default) {
            val recolored = TextureEraser.apply(base.withHairColor(hue, tone), strokes)
            if (kotlinx.coroutines.currentCoroutineContext()[kotlinx.coroutines.Job]?.isActive == true) {
                previewView.replaceTexture(recolored.texture, recolored.textureSize)
            }
        }
    }

    /** "Select capture method:" – Front (selfie), Rear (ARCore) or Image (a picture from the library). */
    private fun setupModeSpinner(spinner: android.widget.Spinner) {
        val labels = listOf("Front (selfie)", "Rear (ARCore)", "Image", "Front (5 guided photos)", "Front (3 guided photos)")
        val adapter = android.widget.ArrayAdapter(this, R.layout.spinner_item, labels)
        adapter.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item)
        spinner.adapter = adapter
        spinner.setSelection(if (guidedMode) (if (guidedCount == 3) 4 else 3) else if (imageMode) 2 else if (selfieMode) 0 else 1, false)
        spinner.onItemSelectedListener = object : android.widget.AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: android.widget.AdapterView<*>?, view: View?, position: Int, id: Long) {
                if (state != State.AIM) return
                val wantImage = position == 2 || position == 3 || position == 4
                val wantGuided = position == 3 || position == 4
                if (wantGuided) guidedCount = if (position == 4) 3 else 5
                prefs.edit().putBoolean("image", wantImage).putBoolean("guided", wantGuided).putInt("guided_count", guidedCount).apply()
                if (wantImage) {
                    val was = imageMode
                    guidedMode = wantGuided
                    if (was) { lastHint = ""; enterAim(); return }
                    imageMode = true
                    surfaceView.onPause(); session?.pause()
                    hairGroup.visibility = View.VISIBLE
                    lastHint = ""
                    enterAim()
                    return
                }
                val wantSelfie = position == 0
                val wasImage = imageMode
                imageMode = false; guidedMode = false
                if (wantSelfie != selfieMode) switchCamera(wantSelfie)
                else if (wasImage) { lastHint = ""; enterAim(); startArSession() }
            }
            override fun onNothingSelected(parent: android.widget.AdapterView<*>?) {}
        }
    }

    /** Image mode: finds the face in the chosen picture and builds the head from it. */
    private fun processImage(uri: android.net.Uri) {
        if (state == State.PROCESSING || state == State.CAPTURING) return
        if (state != State.AIM) resetScan()
        state = State.PROCESSING
        enterProcessing()
        showStatus("Finding the face in the picture…")
        val settings = ScanSettings(targetTriangles = targetTriangles, style = headStyle, hairStyle = hairStyle,
            enhance = postEnhance, aiSkin = postAiSkin, matchHeadSkin = matchSkin,
            wholeHeadPhoto = dbgWholeHead, photoHair = dbgPhotoHair, realSkinFill = dbgRealSkin, wideBlend = dbgWideBlend, mirrorFace = dbgMirrorFace,
            skinScatter = dbgScatter, skinTint = dbgTint, beard = editBeard, continueFacialHair = fixFacialHair,
            earOwnSkin = dbgEarSkin, shineViews = dbgShineViews, lightingSH9 = dbgLightingSH9, shineColour = dbgShineColour, matchPhotos = dbgMatchPhotos,
            singleFrontPhoto = true)
        lastSettings = settings
        lifecycleScope.launch(Dispatchers.Default) {
            try {
                // Wait for the head model if it's still loading.
                var waited = 0
                while (HeadModel.default == null && waited < 50) { kotlinx.coroutines.delay(100); waited++ }
                val face = PhotoImport.load(this@MainActivity, uri, workDir) { Breadcrumb.set(this@MainActivity, it) }
                Breadcrumb.set(this@MainActivity, "building the head from the picture")
                val frames = listOf(face.keyframe)
                selfieInput = Triple(frames, face.vertices, face.triangles)
                rearInput = null
                val result = HeadScanPipeline(settings).runSelfie(frames, face.vertices, face.triangles, photoSource(), { msg, p ->
                    runOnUiThread { showStatus("Building 3D model from the picture…\n$msg"); progressBar.progress = (p * 100).toInt() }
                })
                val check = AlignmentCheck.draw(face.keyframe, face.vertices)
                Breadcrumb.clear(this@MainActivity)
                withContext(Dispatchers.Main) {
                    lastSettings = settings.copy(headShape = result.headShape)
                    lastFit = result.headFit
                    reviewTexture(result, check)
                }
            } catch (e: Throwable) {
                Breadcrumb.clear(this@MainActivity)
                withContext(Dispatchers.Main) {
                    selfieInput = null
                    savedUris = emptyList()
                    enterDone("Couldn't build a head from that picture: ${e.message ?: e.javaClass.simpleName}\n\nUse a clear, well-lit photo of one face looking at the camera.")
                }
            }
        }
    }

    /** Guided mode: the five photos from [GuidedCaptureActivity] become the face and head texture. */
    private fun processGuided() {
        if (state == State.PROCESSING || state == State.CAPTURING) return
        if (state != State.AIM) resetScan()
        state = State.PROCESSING
        enterProcessing()
        showStatus("Lining up your five photos…")
        val settings = ScanSettings(targetTriangles = targetTriangles, textureSize = GUIDED_TEXTURE, style = headStyle, hairStyle = hairStyle,
            enhance = postEnhance, aiSkin = postAiSkin, matchHeadSkin = matchSkin,
            wholeHeadPhoto = dbgWholeHead, photoHair = dbgPhotoHair, realSkinFill = dbgRealSkin, wideBlend = dbgWideBlend, mirrorFace = dbgMirrorFace,
            skinScatter = dbgScatter, skinTint = dbgTint, beard = editBeard, continueFacialHair = fixFacialHair,
            earOwnSkin = dbgEarSkin, shineViews = dbgShineViews, lightingSH9 = dbgLightingSH9, shineColour = dbgShineColour, matchPhotos = dbgMatchPhotos)
        lastSettings = settings
        val views = GuidedPhotos.views; val tris = GuidedPhotos.triangles
        lifecycleScope.launch(Dispatchers.Default) {
            try {
                var waited = 0
                while (HeadModel.default == null && waited < 50) { kotlinx.coroutines.delay(100); waited++ }
                val face = com.headscan.core.MultiPhotoFace.build(views, tris)
                val frames = face.keyframes
                runOnUiThread { showStatus("Measuring your head from the photos…") }
                val outlines = try { Silhouettes.compute(frames) } catch (e: Throwable) { null }
                selfieInput = Triple(frames, face.vertices, face.triangles)
                rearInput = null
                detailUsed = null
                val result = HeadScanPipeline(settings).runSelfie(frames, face.vertices, face.triangles, photoSource(), { msg, p ->
                    runOnUiThread { showStatus("Building 3D model from ${frames.size} photos…\n$msg"); progressBar.progress = (p * 100).toInt() }
                }, silhouettes = outlines)
                val check = AlignmentCheck.draw(frames.first(), face.vertices)
                withContext(Dispatchers.Main) {
                    lastSettings = settings.copy(headShape = result.headShape)
                    lastFit = result.headFit
                    reviewTexture(result, check)
                }
            } catch (e: Throwable) {
                withContext(Dispatchers.Main) {
                    selfieInput = null
                    savedUris = emptyList()
                    enterDone("Couldn't build a head from the photos: ${e.message ?: e.javaClass.simpleName}\n\nTry again in good, even light.")
                }
            }
        }
    }

    private fun setupHairSpinner(spinner: android.widget.Spinner, initial: HairStyle, onPick: (HairStyle) -> Unit) {
        val adapter = android.widget.ArrayAdapter(this, R.layout.spinner_item, HAIR_CHOICES.map { hairLabel(it) })
        adapter.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item)
        spinner.adapter = adapter
        spinner.setSelection(HAIR_CHOICES.indexOf(initial).coerceAtLeast(0))
        spinner.onItemSelectedListener = object : android.widget.AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: android.widget.AdapterView<*>?, view: View?, position: Int, id: Long) {
                onPick(HAIR_CHOICES[position])
            }
            override fun onNothingSelected(parent: android.widget.AdapterView<*>?) {}
        }
    }

    private fun beardLabel(b: com.headscan.core.Beard) = when (b) {
        com.headscan.core.Beard.NONE -> "None"
        com.headscan.core.Beard.STUBBLE -> "Stubble"
        com.headscan.core.Beard.SHORT -> "Short beard"
        com.headscan.core.Beard.FULL -> "Full beard"
    }

    private fun hairLabel(h: HairStyle) = when (h) {
        HairStyle.NONE -> "No hair"
        HairStyle.SIDE_PART -> "Side parting"
        HairStyle.BUZZ -> "Buzz cut"
        HairStyle.MOHICAN -> "Mohican"
        HairStyle.CURTAINS -> "Curtains"
        HairStyle.SPIKY -> "Spiky"
        HairStyle.AUTO -> "Your hair (from photos)"
    }


    /** A head size or hairstyle change: rebuild the head shortly after the slider stops, no Apply needed. */
    private fun markDirty() {
        editDirty = true
        if (state != State.PREVIEW || (selfieInput == null && rearInput == null)) return
        actionButton.isEnabled = false
        statusText.removeCallbacks(liveRebuild)
        statusText.postDelayed(liveRebuild, 300)
    }

    private var rebuildJob: kotlinx.coroutines.Job? = null
    private var rebuildQueued = false
    private val liveRebuild = Runnable { startLiveRebuild() }

    /** Rebuilds the selfie head in the background while the current model stays on screen, then swaps it in. */
    private fun startLiveRebuild() {
        if (state != State.PREVIEW) return
        if (rebuildJob != null) { rebuildQueued = true; return }
        val input = selfieInput
        val rear = rearInput
        if (input == null && rear == null) return
        val settings = lastSettings.copy(
            hairStyle = editHair,
            style = headStyle,
            enhance = postEnhance,
            aiSkin = postAiSkin,
            matchHeadSkin = matchSkin,
            wholeHeadPhoto = dbgWholeHead,
            photoHair = dbgPhotoHair,
            realSkinFill = dbgRealSkin,
            wideBlend = dbgWideBlend,
            mirrorFace = dbgMirrorFace,
            skinScatter = dbgScatter,
            skinTint = dbgTint,
            beard = editBeard,
            continueFacialHair = fixFacialHair,
            earOwnSkin = dbgEarSkin, shineViews = dbgShineViews, lightingSH9 = dbgLightingSH9, shineColour = dbgShineColour, matchPhotos = dbgMatchPhotos,
        )
        editDirty = false
        actionButton.isEnabled = false
        progressBar.visibility = View.VISIBLE
        progressBar.progress = 0
        rebuildJob = lifecycleScope.launch(Dispatchers.Default) {
            var error: String? = null
            try {
                val onProgress = { msg: String, p: Float ->
                    runOnUiThread { if (state == State.PREVIEW) { showStatus("Updating head…\n$msg"); progressBar.progress = (p * 100).toInt() } }
                }
                val result = if (input != null) HeadScanPipeline(settings).runSelfie(input.first, input.second, input.third, photoSource(), onProgress)
                    else HeadScanPipeline(settings).run(rear!!.first, rear.second, photoSource(), onProgress)
                withContext(Dispatchers.Main) {
                    if (state == State.PREVIEW) {
                        lastSettings = settings
                        pendingResult = result
                        previewView.show(result)
                        colorSliders.visibility = if (result.canRecolorHair) View.VISIBLE else View.GONE
                        refreshHairColor()
                    }
                }
            } catch (e: Throwable) {
                error = e.message ?: e.javaClass.simpleName
            }
            withContext(Dispatchers.Main) {
                if (state != State.PREVIEW) { rebuildJob = null; rebuildQueued = false; return@withContext }
                rebuildJob = null      // this job is finishing; let the next rebuild start
                if (rebuildQueued) {
                    rebuildQueued = false
                    startLiveRebuild()
                } else {
                    progressBar.visibility = View.GONE
                    actionButton.isEnabled = true
                    showStatus(if (error != null) "Couldn't update: $error. Try a smaller move." else previewText(pendingResult))
                }
            }
        }
    }

    /** Puts every editor control back to neutral (used for a brand-new scan result). */
    private fun resetShape(hair: HairStyle) {
        suppressEditEvents = true
        previewView.resetZoom()
        editHair = hair
        editHairSpinner.setSelection(HAIR_CHOICES.indexOf(hair).coerceAtLeast(0))
        if (::editBeardSpinner.isInitialized) editBeardSpinner.setSelection(com.headscan.core.Beard.values().indexOf(editBeard), false)
        editPost.setSelection(postIndex(), false)
        updateMatchButton()
        suppressEditEvents = false
        editDirty = false
        applyButton.isEnabled = false
    }

    private fun confirmDiscard() {
        AlertDialog.Builder(this)
            .setTitle("Discard this scan?")
            .setMessage("The model will not be saved.")
            .setPositiveButton("Discard") { _, _ -> resetScan(); showShineTip() }
            .setNegativeButton("Keep", null)
            .show()
    }

    /** After a discard: how to stop shine on the skin at capture time (cross-polarised light). */
    private fun showShineTip() {
        val prefs = getPreferences(MODE_PRIVATE)
        if (prefs.getBoolean("hide_shine_tip", false)) return
        AlertDialog.Builder(this)
            .setTitle("Tip: no more shiny skin")
            .setMessage("Shine on the forehead, nose and cheeks is light bouncing straight off the skin, and it ends up " +
                "painted into the texture.\n\nThe way scanning studios stop it is cross-polarised light:\n" +
                "1. Put a linear polariser sheet over a ring light (or lamp).\n" +
                "2. Hold a linear polariser filter over the phone's camera lens.\n" +
                "3. Turn the lens filter until the shine on the skin disappears (about 90° to the light's sheet).\n\n" +
                "Polariser film and clip-on phone filters are cheap online. Without them, use soft, even light from in " +
                "front (a window on a cloudy day) and dab oily skin with a tissue before scanning.")
            .setPositiveButton("OK", null)
            .setNegativeButton("Don't show again") { _, _ -> prefs.edit().putBoolean("hide_shine_tip", true).apply() }
            .show()
    }

    /** Pads the on-screen controls so they clear the status bar and Android's navigation buttons. */
    private fun applySystemBarInsets() {
        val root = findViewById<View>(R.id.root)
        val bottomPanel = findViewById<View>(R.id.bottom_panel)
        val version = findViewById<View>(R.id.version_text)
        val topPanel = findViewById<View>(R.id.top_panel)
        val erasePanel = findViewById<View>(R.id.erase_panel)
        val base = (16 * resources.displayMetrics.density).toInt()
        val versionBase = (version.layoutParams as ViewGroup.MarginLayoutParams).bottomMargin
        ViewCompat.setOnApplyWindowInsetsListener(root) { _, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
            (topPanel.layoutParams as ViewGroup.MarginLayoutParams).topMargin = base + bars.top
            (bottomPanel.layoutParams as ViewGroup.MarginLayoutParams).bottomMargin = base + bars.bottom
            (erasePanel.layoutParams as ViewGroup.MarginLayoutParams).bottomMargin = base + bars.bottom
            erasePanel.requestLayout()
            (version.layoutParams as ViewGroup.MarginLayoutParams).bottomMargin = versionBase + bars.bottom
            topPanel.requestLayout(); bottomPanel.requestLayout(); version.requestLayout()
            insets
        }
    }

    private fun shareResult() {
        if (savedUris.isEmpty()) return
        val intent = Intent(Intent.ACTION_SEND_MULTIPLE).apply {
            type = "*/*"
            putParcelableArrayListExtra(Intent.EXTRA_STREAM, ArrayList(savedUris))
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        startActivity(Intent.createChooser(intent, "Share head scan"))
    }

    // ---------------------------------------------------------------- UI states

    private fun enterAim() {
        state = State.AIM
        editPanel.visibility = View.GONE
        colorSliders.visibility = View.GONE
        optionsPanel.visibility = View.VISIBLE
        progressBar.visibility = View.GONE
        secondaryButton.visibility = View.GONE
        actionButton.text = if (guidedMode) "Start" else if (imageMode) "Choose photo" else "Start"
        shownDistanceLabel = ""
        actionButton.isEnabled = true
        if (guidedMode) showStatus(GUIDED_HINT) else if (imageMode) showStatus(IMAGE_HINT)
        coverageView.update(BooleanArray(0), crosshair = false)
        coverageView.setPosition(-1, 0); shownBin = -2
        if (::guideOverlay.isInitialized) guideOverlay.visibility = View.GONE
    }

    private fun enterCapturing() {
        optionsPanel.visibility = View.GONE
        actionButton.text = "Finish"
        actionButton.isEnabled = false
        secondaryButton.isEnabled = true
        secondaryButton.text = "Cancel"
        secondaryButton.visibility = View.VISIBLE
        // Front camera: the pose guide (like the 5-photo mode) instead of the ring.
        coverageView.update(if (selfieMode) BooleanArray(0) else coverage.copyOf(), crosshair = false)
        if (selfieMode) { spokenStep = -1; guideOverlay.setStep(0, PoseGuide.STEPS.size, 0f, 0f); guideOverlay.setLive(null, null, false); guideOverlay.visibility = View.VISIBLE }
    }

    private fun enterProcessing() {
        guideOverlay.visibility = View.GONE
        tts?.stop()
        optionsPanel.visibility = View.GONE
        actionButton.isEnabled = false
        secondaryButton.visibility = View.GONE
        progressBar.visibility = View.VISIBLE
        progressBar.progress = 0
        coverageView.update(BooleanArray(0), crosshair = false)
        coverageView.setPosition(-1, 0); shownBin = -2
        showStatus("Building 3D model…")
    }

    private fun enterPreview(result: ScanResult, check: android.graphics.Bitmap?, fresh: Boolean) {
        state = State.PREVIEW
        pendingResult = result
        pendingCheck = check
        optionsPanel.visibility = View.GONE
        progressBar.visibility = View.GONE
        surfaceView.visibility = View.INVISIBLE
        previewView.visibility = View.VISIBLE
        previewView.onResume()
        previewView.show(result)
        if (fresh) { resetShape(lastSettings.hairStyle); eraseStrokes.clear() }
        editDirty = false
        applyButton.isEnabled = false
        val selfieEdits = selfieInput != null
        applyMinimisedSliders()
        editHairGroup.visibility = if (selfieEdits) View.VISIBLE else View.GONE
        editBeardGroup.visibility = if (selfieEdits) View.VISIBLE else View.GONE
        applyButton.visibility = View.GONE   // edits apply live
        editPanel.visibility = View.VISIBLE
        colorSliders.visibility = if (result.canRecolorHair) View.VISIBLE else View.GONE
        if (fresh) {
            findViewById<SeekBar>(R.id.hair_hue).progress = 0
            findViewById<SeekBar>(R.id.hair_tone).progress = 50
            hairHue = null; hairTone = 0f
        } else refreshHairColor()
        actionButton.text = "Save"
        actionButton.isEnabled = true
        secondaryButton.text = "Discard"
        secondaryButton.visibility = View.VISIBLE
        showStatus(previewText(result))
    }

    /** Settings page (the ⋮ button): head style, and the debug head texture options. */
    private fun showSettings() {
        val d = resources.displayMetrics.density
        fun px(v: Int) = (v * d).toInt()
        val box = android.widget.LinearLayout(this).apply {
            orientation = android.widget.LinearLayout.VERTICAL
            setPadding(px(22), px(8), px(22), px(8))
        }
        fun header(text: String) = TextView(this).apply {
            this.text = text
            textSize = 15f
            setTypeface(typeface, android.graphics.Typeface.BOLD)
            setPadding(0, px(14), 0, px(4))
        }
        box.addView(header("Head style"))
        val styles = RadioGroup(this)
        val realistic = android.widget.RadioButton(this).apply { id = View.generateViewId(); text = "Realistic" }
        val goldeneye = android.widget.RadioButton(this).apply { id = View.generateViewId(); text = "GoldenEye: Source" }
        styles.addView(realistic); styles.addView(goldeneye)
        styles.check(if (headStyle == HeadStyle.GOLDENEYE_SOURCE) goldeneye.id else realistic.id)
        box.addView(styles)

        box.addView(TextView(this).apply {
            text = "Also on the preview screen, where it updates the head straight away."
            textSize = 12f
            alpha = 0.7f
            setPadding(0, px(10), 0, 0)
        })

        box.addView(header("Fix photo"))
        val cbFacialHair = android.widget.CheckBox(this).apply { text = "Continue facial hair onto the head"; isChecked = fixFacialHair }.also { box.addView(it) }
        box.addView(TextView(this).apply {
            text = "Carries the stubble or beard seen at the edge of your face on over the cheeks, jaw and under the chin."
            textSize = 12f
            alpha = 0.7f
        })

        box.addView(header("Debug: head texture"))
        fun check(label: String, on: Boolean) = android.widget.CheckBox(this).apply { text = label; isChecked = on }.also { box.addView(it) }
        val cbWhole = check("1. Photos over the whole head", dbgWholeHead)
        val cbHair = check("2. Real hair from the photo", dbgPhotoHair)
        val cbSkin = check("3. Real skin where no photo reached", dbgRealSkin)
        val cbBlend = check("4. Wider blend + match head skin", dbgWideBlend)
        val cbMirror = check("5. Mirror weak side of face", dbgMirrorFace)
        val cbScatter = check("6. Real skin in random pieces (no repeats)", dbgScatter)
        val cbTint = check("7. Natural skin colour variation", dbgTint)
        val cbEar = check("8. Ears keep their own skin", dbgEarSkin)
        val cbShineViews = check("9. Remove shine using the other photos", dbgShineViews)
        val cbSH9 = check("10. Stronger lighting removal (9-term, on the 3D face)", dbgLightingSH9)
        val cbShineCol = check("11. Give shiny spots the skin colour back", dbgShineColour)
        val cbMatch = check("12. Even out colour between photos", dbgMatchPhotos)
        box.addView(TextView(this).apply {
            text = "While a head is being previewed it rebuilds with these straight away. Back to the defaults (1, 5 and 8 to 12 on, the rest off) when the app restarts."
            textSize = 12f
            alpha = 0.7f
            setPadding(0, px(6), 0, 0)
        })
        AlertDialog.Builder(this)
            .setTitle("Settings")
            .setView(android.widget.ScrollView(this).apply { addView(box) })
            .setPositiveButton("Done") { _, _ ->
                headStyle = if (styles.checkedRadioButtonId == goldeneye.id) HeadStyle.GOLDENEYE_SOURCE else HeadStyle.REALISTIC
                prefs.edit().putString("style", headStyle.name).apply()
                if (headStyle == HeadStyle.GOLDENEYE_SOURCE) { postEnhance = com.headscan.core.Enhance.NONE; postAiSkin = false }
                if (::editPost.isInitialized) editPost.setSelection(postIndex(), false)
                val changed = cbWhole.isChecked != dbgWholeHead || cbHair.isChecked != dbgPhotoHair ||
                    cbSkin.isChecked != dbgRealSkin || cbBlend.isChecked != dbgWideBlend || cbMirror.isChecked != dbgMirrorFace ||
                    cbScatter.isChecked != dbgScatter || cbTint.isChecked != dbgTint || cbFacialHair.isChecked != fixFacialHair ||
                    cbEar.isChecked != dbgEarSkin || cbShineViews.isChecked != dbgShineViews || cbSH9.isChecked != dbgLightingSH9 ||
                    cbShineCol.isChecked != dbgShineColour || cbMatch.isChecked != dbgMatchPhotos
                dbgWholeHead = cbWhole.isChecked; dbgPhotoHair = cbHair.isChecked
                dbgRealSkin = cbSkin.isChecked; dbgWideBlend = cbBlend.isChecked; dbgMirrorFace = cbMirror.isChecked
                dbgScatter = cbScatter.isChecked; dbgTint = cbTint.isChecked
                fixFacialHair = cbFacialHair.isChecked; dbgEarSkin = cbEar.isChecked
                dbgShineViews = cbShineViews.isChecked; dbgLightingSH9 = cbSH9.isChecked; dbgShineColour = cbShineCol.isChecked
                dbgMatchPhotos = cbMatch.isChecked
                if (changed && state == State.PREVIEW) markDirty()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    /** "Head 15.4 × 21.0 × 19.6 cm, measured from your photos." (or the average-proportions fallback). */
    private fun headSizeText(result: ScanResult?): String {
        val sz = result?.headSize ?: return ""
        val fit = result.headFit ?: lastFit
        fun cm(m: Float) = "%.1f".format(m * 100)
        val dims = "Head ${cm(sz[0])} × ${cm(sz[1])} × ${cm(sz[2])} cm (width × height × depth)"
        return when {
            fit != null && fit.depthMeasured -> "$dims, measured from your photos.\n"
            fit != null -> "$dims, measured from your photos (depth estimated: turn your head further next time).\n"
            else -> "$dims, average proportions: your outline couldn't be found in the photos (try a plain background).\n"
        }
    }

    private fun previewText(result: ScanResult?): String {
        val style = if (postIndex() == 0) "No post process" else POST_PROCESSES[postIndex()]
        val detailNote = if (guidedMode) "Built from ${selfieInput?.first?.size ?: 0} full-resolution photos. "
        else if (imageMode || !selfieMode || selfieInput == null) "" else {
            val sides = selfie.sidesDone()
            val got = listOfNotNull(if (detailUsed == true) "front" else null, if (sides[0]) "one side" else null, if (sides[1]) "other side" else null)
            if (got.isEmpty()) "No sharp photos lined up: the face is softer. "
            else "Sharp photos used (${got.size} of 3): ${got.joinToString(", ")}. "
        }
        val rearNote = if (rearInput != null) rearProblem?.let { "Plain depth scan, not a head: $it Scan again.\n" } ?: "" else ""
        return "Preview · ${result?.triangleCount ?: 0} triangles · ${result?.textureSize ?: 0}px texture · $style\n" + rearNote + detailNote +
            "Drag to spin, pinch to zoom. " +
            (if (selfieInput != null) headSizeText(result) + "Change the hairstyle or style and the head updates by itself. " +
                "The side sliders change hair colour and tone. " else "Pick a post process and the head updates by itself. ") +
            "Save it with a name, or discard it."
    }

    private fun enterDone(message: String) {
        editPanel.visibility = View.GONE
        colorSliders.visibility = View.GONE
        optionsPanel.visibility = View.GONE
        state = State.DONE
        progressBar.visibility = View.GONE
        actionButton.text = "New scan"
        actionButton.isEnabled = true
        secondaryButton.text = "Share"
        secondaryButton.visibility = if (savedUris.isEmpty()) View.GONE else View.VISIBLE
        showStatus(message)
    }

    private fun resetScan() {
        val wasRunning = state == State.CAPTURING || state == State.AIM
        statusText.removeCallbacks(liveRebuild)
        rebuildQueued = false
        rebuildJob?.cancel(); rebuildJob = null
        finishRequested.set(false)
        secondaryButton.isEnabled = true
        if (wasRunning) surfaceView.onPause()
        pendingResult = null
        pendingCheck?.recycle(); pendingCheck = null
        eraseStrokes.clear()
        selfieInput = null
        rearInput = null
        sideShotBusy = false
        detailUsed = null
        previewView.onPause()
        previewView.visibility = View.GONE
        surfaceView.visibility = View.VISIBLE
        keyframes.clear(); keyframeDirs.clear(); coverage.fill(false)
        selfie.reset()
        headCenter = null
        workDir.listFiles()?.forEach { it.delete() }
        lastHint = ""
        enterAim()
        if (imageMode) { if (wasRunning) surfaceView.onPause(); session?.pause(); return }
        if (wasRunning) {
            surfaceView.onResume()
        } else {
            try { session?.resume() } catch (e: CameraNotAvailableException) { showFatal("The camera is in use by another app."); return }
            surfaceView.onResume()
        }
    }

    private fun hint(text: String) {
        if (text == lastHint) return
        lastHint = text
        runOnUiThread { if (state == State.AIM || state == State.CAPTURING) statusText.text = text }
        // While capturing, the instruction (the line under the progress line) is spoken too, like the 5-photo mode.
        if (state == State.CAPTURING) speakHint(text.substringAfter('\n', "").substringBefore('\n'))
    }

    private fun showStatus(text: String) { statusText.text = text }

    /** Minimise: instructions shrink to one line and the size sliders fold away, leaving more of the view free. */
    private fun setMinimised(on: Boolean, button: TextView) {
        minimised = on
        button.text = if (on) "+" else "—"
        button.contentDescription = if (on) "Expand" else "Minimise"
        statusText.maxLines = if (on) 1 else Int.MAX_VALUE
        statusText.ellipsize = if (on) android.text.TextUtils.TruncateAt.END else null
        statusText.textSize = if (on) 13f else 16f
        applyMinimisedSliders()
    }

    private fun applyMinimisedSliders() {
        if (!::matchButton.isInitialized) return
        // Minimised: just the post process list stays, to leave room for the head.
        matchButton.visibility = if (!minimised && selfieInput != null) View.VISIBLE else View.GONE
    }

    /**
     * If the app crashes, the error is written to a file and shown the next time it opens, so a problem on the
     * phone can be reported (and fixed) instead of the app just disappearing.
     */
    private fun installCrashLog() {
        val file = File(filesDir, "last_crash.txt")
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { t, e ->
            try { file.writeText("v${BuildConfig.VERSION_NAME}\n" + android.util.Log.getStackTraceString(e).take(3000)) } catch (_: Throwable) {}
            previous?.uncaughtException(t, e)
        }
        val step = Breadcrumb.takeReport(this)
        if (file.exists() || step != null) {
            val text = (if (file.exists()) try { file.readText() } catch (_: Throwable) { "" } else "") + (step?.let { "\n$it" } ?: "")
            file.delete()
            if (text.isNotBlank()) window.decorView.post {
                android.app.AlertDialog.Builder(this).setTitle("The app crashed last time")
                    .setMessage("Please send a screenshot of this so it can be fixed:\n\n" + text.take(1200))
                    .setPositiveButton("OK", null).show()
            }
        }
    }

    private fun showFatal(text: String) {
        statusText.text = text
        actionButton.isEnabled = false
    }


    // ------------------------------------------------------------------ texture review and erase brush

    /**
     * Straight after a capture: the texture (UV map) that will be wrapped on the head, full screen.
     * Save goes on to the 3D head; Discard throws the scan away.
     */
    private fun reviewTexture(result: ScanResult, check: android.graphics.Bitmap?) {
        val d = resources.displayMetrics.density
        fun px(v: Int) = (v * d).toInt()
        val dialog = android.app.Dialog(this, android.R.style.Theme_Black_NoTitleBar_Fullscreen)
        val bmp = android.graphics.Bitmap.createBitmap(result.texture, result.textureSize, result.textureSize, android.graphics.Bitmap.Config.ARGB_8888)
        val box = android.widget.LinearLayout(this).apply {
            orientation = android.widget.LinearLayout.VERTICAL
            setBackgroundColor(0xFF000000.toInt())
            setPadding(px(16), px(16), px(16), px(16))
        }
        box.addView(TextView(this).apply {
            text = "Your head texture"
            textSize = 20f
            setTextColor(0xFFFFFFFF.toInt())
        })
        box.addView(TextView(this).apply {
            text = "This is the image (UV map) that gets wrapped onto the 3D head: ${result.textureSize}×${result.textureSize} px. " +
                "Save to see it on the head, or Discard to start again."
            textSize = 14f
            alpha = 0.8f
            setTextColor(0xFFFFFFFF.toInt())
            setPadding(0, px(4), 0, px(8))
        })
        box.addView(ZoomImageView(this).apply { setImageBitmap(bmp) },
            android.widget.LinearLayout.LayoutParams(android.widget.LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f))
        box.addView(TextView(this).apply {
            text = "Pinch to zoom in on the texture."
            textSize = 12f
            alpha = 0.6f
            setTextColor(0xFFFFFFFF.toInt())
            setPadding(0, px(4), 0, px(4))
        })
        val buttons = android.widget.LinearLayout(this).apply { orientation = android.widget.LinearLayout.HORIZONTAL }
        val discard = Button(this).apply { text = "Discard" }
        val keep = Button(this).apply { text = "Save" }
        buttons.addView(discard, android.widget.LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = px(8) })
        buttons.addView(keep, android.widget.LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        box.addView(buttons)
        dialog.setContentView(box)
        dialog.setCancelable(false)
        ViewCompat.setOnApplyWindowInsetsListener(box) { v, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
            v.setPadding(px(16), px(16) + bars.top, px(16), px(16) + bars.bottom)
            insets
        }
        var done = false
        keep.setOnClickListener {
            if (done) return@setOnClickListener
            done = true
            dialog.dismiss()
            enterPreview(result, check, fresh = true)
        }
        discard.setOnClickListener {
            if (done) return@setOnClickListener
            done = true
            dialog.dismiss()
            check?.recycle()
            resetScan()
            showShineTip()
        }
        dialog.setOnDismissListener { bmp.recycle() }
        dialog.show()
    }

    /** All erase strokes on the current head (kept in 3D, so they survive rebuilds of the head). */
    private val eraseStrokes = ArrayList<EraseStroke>()
    /** While erase mode is open: the strokes as they were when it opened (for Discard), else null. */
    private var eraseBackup: List<EraseStroke>? = null
    private lateinit var erasePanel: View
    private lateinit var eraseSize: SeekBar
    private lateinit var eraseStrength: SeekBar
    // Live painting state (erase mode only).
    private var eraseTris: TextureEraser.Tris? = null
    private var eraseBase: IntArray? = null       // texture before erasing (hair colour applied)
    private val eraseLock get() = pendingResult?.eraseLock
    private var eraseUnder: IntArray? = null      // the generic head it blends back to (null = see-through)
    private var eraseKeep: FloatArray? = null     // kept amount from the finished strokes
    private var eraseLive: FloatArray? = null     // this stroke's brush amount per texel
    private var eraseShown: IntArray? = null      // what is on screen
    private val eraseTouched = IntList(4096)
    private var eraseStroke: EraseStroke? = null
    private var eraseUploadQueued = false
    private var eraseBusy = false

    private fun brushRadius() = 0.003f * Math.pow(10.0, eraseSize.progress / 100.0).toFloat()     // 3 mm .. 3 cm
    private fun brushStrength() = 0.05f + 0.95f * eraseStrength.progress / 100f

    private fun setupEraser() {
        erasePanel = findViewById(R.id.erase_panel)
        eraseSize = findViewById(R.id.erase_size)
        eraseStrength = findViewById(R.id.erase_strength)
        val ring = findViewById<BrushRingView>(R.id.brush_ring)
        previewView.ringView = ring
        val sizeText = findViewById<TextView>(R.id.erase_size_value)
        val strengthText = findViewById<TextView>(R.id.erase_strength_value)
        fun labels() {
            sizeText.text = "%.1f cm".format(brushRadius() * 200)
            strengthText.text = "${(brushStrength() * 100).toInt()}%"
            previewView.brushRadius = brushRadius()
        }
        eraseSize.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(sb: SeekBar, p: Int, fromUser: Boolean) {
                labels()
                // Show the brush size on the head while the slider moves.
                if (fromUser) ring.showAt(previewView.width / 2f, previewView.height / 2f, brushRadius() * previewView.pixelsPerMetre())
            }
            override fun onStartTrackingTouch(sb: SeekBar) {}
            override fun onStopTrackingTouch(sb: SeekBar) { ring.hide() }
        })
        eraseStrength.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(sb: SeekBar, p: Int, fromUser: Boolean) = labels()
            override fun onStartTrackingTouch(sb: SeekBar) {}
            override fun onStopTrackingTouch(sb: SeekBar) {}
        })
        labels()
        findViewById<View>(R.id.edit_erase).setOnClickListener { enterEraseMode() }
        findViewById<View>(R.id.erase_save).setOnClickListener { exitEraseMode(keep = true) }
        findViewById<View>(R.id.erase_discard).setOnClickListener { exitEraseMode(keep = false) }
        findViewById<View>(R.id.erase_undo).setOnClickListener { undoErase() }
        previewView.onEraseStart = {
            if (eraseKeep != null && !eraseBusy) {
                eraseStroke = EraseStroke(brushRadius(), brushStrength()).also { eraseStrokes.add(it) }
            }
        }
        previewView.onEraseDab = { dab -> eraseDab(dab) }
        previewView.onEraseEnd = { finishEraseStroke() }
        onBackPressedDispatcher.addCallback(this, object : androidx.activity.OnBackPressedCallback(false) {
            override fun handleOnBackPressed() { exitEraseMode(keep = false) }
        }.also { eraseBack = it })
    }

    private var eraseBack: androidx.activity.OnBackPressedCallback? = null

    /** Erase mode: everything but the head is hidden, and the finger paints the texture see-through. */
    private fun enterEraseMode() {
        val result = pendingResult ?: return
        if (state != State.PREVIEW || eraseBackup != null) return
        if (rebuildJob != null || editDirty) { showStatus("Wait for the head to finish updating, then press Erase."); return }
        eraseBackup = eraseStrokes.toList()
        eraseBusy = true
        findViewById<View>(R.id.top_panel).visibility = View.GONE
        findViewById<View>(R.id.bottom_panel).visibility = View.GONE
        findViewById<View>(R.id.version_text).visibility = View.GONE
        colorSliders.visibility = View.GONE
        erasePanel.visibility = View.VISIBLE
        previewView.brushRadius = brushRadius()
        previewView.eraseMode = true
        eraseBack?.isEnabled = true
        val strokes = eraseStrokes.toList()
        val hue = hairHue; val tone = hairTone
        lifecycleScope.launch(Dispatchers.Default) {
            val colored = result.withHairColor(hue, tone)
            val base = colored.texture; val under = colored.skinUnder
            val tris = TextureEraser.Tris.of(result)
            val keep = TextureEraser.keepMap(tris, result.textureSize, strokes, result.eraseLock) ?: FloatArray(result.textureSize * result.textureSize) { 1f }
            val shown = TextureEraser.applyKeep(base, keep, under)
            withContext(Dispatchers.Main) {
                if (eraseBackup == null) return@withContext
                eraseBase = base; eraseUnder = under; eraseTris = tris; eraseKeep = keep; eraseShown = shown
                eraseLive = FloatArray(keep.size)
                eraseBusy = false
            }
        }
    }

    private fun eraseDab(dab: EraseDab) {
        val stroke = eraseStroke ?: return
        val tris = eraseTris ?: return
        val live = eraseLive ?: return
        val size = pendingResult?.textureSize ?: return
        stroke.dabs.add(dab)
        val before = eraseTouched.size
        TextureEraser.stamp(tris, size, dab, stroke.radius, live, eraseTouched)
        // Update the texels this stroke has reached (all of them: a later dab can raise an earlier texel).
        val base = eraseBase!!; val keep = eraseKeep!!; val shown = eraseShown!!; val under = eraseUnder
        for (i in 0 until eraseTouched.size) {
            val t = eraseTouched[i]
            val lock = eraseLock?.get(t) ?: 0f
            shown[t] = TextureEraser.blend(base[t], under?.get(t), TextureEraser.locked(keep[t] * (1f - stroke.strength * live[t]), lock))
        }
        if (eraseTouched.size >= before) queueEraseUpload()
    }

    /** Sends the erased texture to the preview at most every 50 ms. */
    private fun queueEraseUpload() {
        if (eraseUploadQueued) return
        eraseUploadQueued = true
        previewView.postDelayed({
            eraseUploadQueued = false
            val shown = eraseShown ?: return@postDelayed
            val size = pendingResult?.textureSize ?: return@postDelayed
            previewView.replaceTexture(shown, size)
        }, 50)
    }

    private fun finishEraseStroke() {
        val stroke = eraseStroke ?: return
        eraseStroke = null
        val keep = eraseKeep; val live = eraseLive
        if (keep != null && live != null) {
            for (i in 0 until eraseTouched.size) {
                val t = eraseTouched[i]
                keep[t] = TextureEraser.locked(keep[t] * (1f - stroke.strength * live[t]), eraseLock?.get(t) ?: 0f)
                live[t] = 0f
            }
        }
        eraseTouched.clear()
        if (stroke.dabs.isEmpty()) eraseStrokes.remove(stroke)
    }

    /** Takes back the last stroke made in this erase session. */
    private fun undoErase() {
        val backup = eraseBackup ?: return
        if (eraseBusy || eraseStrokes.size <= backup.size) return
        eraseStrokes.removeAt(eraseStrokes.size - 1)
        val result = pendingResult ?: return
        val tris = eraseTris ?: return
        val base = eraseBase ?: return
        val strokes = eraseStrokes.toList()
        eraseBusy = true
        lifecycleScope.launch(Dispatchers.Default) {
            val keep = TextureEraser.keepMap(tris, result.textureSize, strokes, result.eraseLock) ?: FloatArray(result.textureSize * result.textureSize) { 1f }
            val shown = TextureEraser.applyKeep(base, keep, eraseUnder)
            withContext(Dispatchers.Main) {
                if (eraseBackup == null) return@withContext
                eraseKeep = keep; eraseShown = shown
                eraseBusy = false
                previewView.replaceTexture(shown, result.textureSize)
            }
        }
    }

    private fun exitEraseMode(keep: Boolean) {
        val backup = eraseBackup ?: return
        finishEraseStroke()
        if (!keep) { eraseStrokes.clear(); eraseStrokes.addAll(backup) }
        eraseBackup = null
        eraseBack?.isEnabled = false
        eraseBase = null; eraseUnder = null; eraseKeep = null; eraseLive = null; eraseShown = null; eraseTris = null
        eraseBusy = false
        previewView.eraseMode = false
        erasePanel.visibility = View.GONE
        findViewById<View>(R.id.top_panel).visibility = View.VISIBLE
        findViewById<View>(R.id.bottom_panel).visibility = View.VISIBLE
        findViewById<View>(R.id.version_text).visibility = View.VISIBLE
        colorSliders.visibility = if (pendingResult?.canRecolorHair == true) View.VISIBLE else View.GONE
        refreshHairColor()
        // The view without erasing has to come back after Discard even when there is no hair colour to apply.
        if (eraseStrokes.isEmpty()) pendingResult?.let { r -> previewView.replaceTexture(r.withHairColor(hairHue, hairTone).texture, r.textureSize) }
        val n = eraseStrokes.size
        if (keep) showStatus(previewText(pendingResult) + if (n > 0 && pendingResult?.skinUnder == null) "\nErased parts are saved as see-through (PNG alpha)." else "")
    }


    // ------------------------------------------------------------------ capture guidance (spoken + drawn)

    private lateinit var guideOverlay: GuideOverlay
    private var tts: android.speech.tts.TextToSpeech? = null
    @Volatile private var ttsReady = false
    @Volatile private var spokenStep = -1
    private var lastSpoken = ""
    private var lastSpokenMs = 0L

    private fun setupGuide() {
        val root = findViewById<android.widget.FrameLayout>(R.id.root)
        guideOverlay = GuideOverlay(this).apply { visibility = View.GONE }
        // Over the camera view, under the instructions and buttons.
        root.addView(guideOverlay, root.indexOfChild(coverageView) + 1, android.widget.FrameLayout.LayoutParams(-1, -1))
        val bottomPanel = findViewById<View>(R.id.bottom_panel)
        bottomPanel.addOnLayoutChangeListener { v, _, top, _, _, _, _, _, _ ->
            guideOverlay.bottomInset = (root.height - top).toFloat().coerceAtLeast(0f) + 8 * resources.displayMetrics.density
        }
        tts = android.speech.tts.TextToSpeech(this) { status ->
            if (status == android.speech.tts.TextToSpeech.SUCCESS) {
                tts?.language = java.util.Locale.getDefault()
                tts?.setSpeechRate(0.95f)
                ttsReady = true
            }
        }
    }

    private fun say(text: String, flush: Boolean) {
        if (!ttsReady || text.isBlank()) return
        tts?.speak(text, if (flush) android.speech.tts.TextToSpeech.QUEUE_FLUSH else android.speech.tts.TextToSpeech.QUEUE_ADD, null, "c${SystemClock.uptimeMillis()}")
    }

    /** Says a capture instruction when it changes (not more than every 3 s), and repeats it every 8 s while it stands. */
    private fun speakHint(text: String) {
        if (text.isBlank() || text.startsWith("That's it")) return
        val now = SystemClock.uptimeMillis()
        if (tts?.isSpeaking == true) return
        if ((text != lastSpoken && now - lastSpokenMs > 3000) || now - lastSpokenMs > 8000) {
            say(text, flush = true); lastSpoken = text; lastSpokenMs = now
        }
    }

    /** Front ARCore capture: draws the pose asked for and the live head pose, and says each new step. */
    private fun showSelfieGuide() {
        val i = selfie.guideStep
        val n = PoseGuide.STEPS.size
        val turn = selfie.liveTurn; val tilt = selfie.liveTilt; val good = selfie.liveGood
        if (i != spokenStep) {
            val first = spokenStep < 0
            spokenStep = i
            if (!first) buzz()
            say(if (i < n) (if (first) "" else "Got it. ") + PoseGuide.STEPS[i].speech
                else "All done. Look straight at the screen and tap Finish.", flush = true)
            lastSpokenMs = SystemClock.uptimeMillis()
        }
        runOnUiThread {
            if (state != State.CAPTURING || !selfieMode) return@runOnUiThread
            if (i < n) guideOverlay.setStep(i, n, PoseGuide.STEPS[i].yaw, PoseGuide.STEPS[i].pitch)
            else guideOverlay.setStep(n, n, 0f, 0f)
            guideOverlay.setLive(turn, tilt, good)
        }
    }

    companion object {
        /** Preview Post process list, in [postIndex] order. */
        /** Hair offered in the app: your own hair from the photos, or none (the preset styles were removed). */
        private val HAIR_CHOICES = listOf(HairStyle.NONE, HairStyle.AUTO)
        private val POST_PROCESSES = listOf("None", "GoldenEye: Source style", "AI sharpen (Real-ESRGAN)", "AI denoise (Real-ESRGAN)", "AI skin detection")
        private const val REQUEST_CAMERA = 1
        /** Guided mode keeps the detail of its full-resolution photos with a bigger texture. */
        private const val GUIDED_TEXTURE = 2048
        /** Sharp-photo attempts before asking the person what to do. */
        private const val DETAIL_TRIES = 3
        private const val GUIDED_HINT_3 = "3 guided photos: tap Start, hold the phone at arm's length and follow the voice. " +
            "The front camera takes three full-resolution photos (front, your left, your right) by itself when you hold each pose; " +
            "an outline shows where your face goes and a diagram shows each pose. Turn the sound on. Quicker than 5 photos, " +
            "but the underside of the chin and the top of the head are filled in from the head model. " +
            "Soft, even light (a window in front of you) gives the best skin."
        private const val GUIDED_HINT_5 = "5 guided photos: tap Start, hold the phone at arm's length and follow the voice. " +
            "The front camera takes five full-resolution photos (front, your left, your right, chin up, head down) by itself " +
            "when you hold each pose; an outline shows where your face goes and a diagram shows each pose. Turn the sound on. " +
            "Soft, even light (a window in front of you) gives the best skin."
        private const val IMAGE_HINT = "Image mode: tap Choose photo and pick a clear, well-lit picture of one face looking at the camera. " +
            "The face comes from the picture; the rest of the head is predicted by the head-shape model."
        private const val COVERAGE_BINS = 24
        private const val HEAD_DEPTH = 0.10f       // nose tip to head centre, metres
        private const val MIN_DIST = 0.2f
        /** Best range for the rear scan (shown on the Start button). */
        private const val MIN_GOOD_DIST = 0.3f
        private const val MAX_GOOD_DIST = 0.9f
        private const val MAX_DIST = 1.3f
        private const val MAX_AIM_DEG = 45.0
        /** Ring sections needed before the hint says it's OK to finish (three-quarters). */
        private const val FINISH_BINS = 18
        private const val NEW_VIEW_DEG = 9.0
        private const val MIN_INTERVAL_MS = 250L
        private const val MAX_KEYFRAMES = 60
        private const val MIN_KEYFRAMES = 8
        /** How far the face can be moved on the head: ±2 cm sideways, ±3 cm up/down, ±2 cm in/out. */
        /** Hair colour slider positions below this mean "natural colour". */
        private const val HUE_PHOTO_END = 0.03f
        private const val HUE_NATURAL_END = 0.5f
        private const val START_RETRY_MS = 15000L
        /** New selfie heads start with the face 20 mm in. */
        private const val DEFAULT_FACE_Z = 0f      // the skull is now placed from the forehead depth
        private const val LOW_TRIANGLES = 1500
        private const val HIGH_TRIANGLES = 3500
    }
}
