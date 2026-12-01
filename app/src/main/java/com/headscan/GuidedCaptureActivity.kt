package com.headscan

import android.annotation.SuppressLint
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.os.Bundle
import android.os.SystemClock
import android.speech.tts.TextToSpeech
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageCapture
import androidx.camera.core.ImageCaptureException
import androidx.camera.core.ImageProxy
import androidx.camera.core.Preview
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import com.google.android.gms.tasks.Tasks
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.facemesh.FaceMesh
import com.google.mlkit.vision.facemesh.FaceMeshDetection
import com.google.mlkit.vision.facemesh.FaceMeshDetector
import com.google.mlkit.vision.facemesh.FaceMeshDetectorOptions
import com.headscan.core.MultiPhotoFace
import com.headscan.core.PhotoFace
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.util.Locale
import java.util.concurrent.Executors
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.sqrt

/**
 * "Front (5 guided photos)": takes five full-resolution photos with the front camera (front, each side, chin up,
 * head down), talking the person through each pose and drawing the pose on screen. Each photo is taken by itself
 * once the head has been held in the right pose for a moment. The photos and the face points found in them are left
 * in [GuidedPhotos] for [MainActivity] to build the head from.
 */
class GuidedCaptureActivity : AppCompatActivity(), TextToSpeech.OnInitListener {

    /** One pose. [yaw]/[pitch] are the target turn (+ = to the person's left) and tilt (+ = chin up), degrees. */
    private class Step(val title: String, val speech: String, val yaw: Float, val pitch: Float)

    private val steps = listOf(
        Step("Look straight at the screen", "Hold the phone at arm's length, straight in front of your face, and look at the screen. Fit your face inside the oval.", 0f, 0f),
        Step("Turn your head to your left", "Now slowly turn your head to your left, as if looking over your left shoulder. Keep your eyes on the screen if you can.", 35f, 0f),
        Step("Turn your head to your right", "Now slowly turn your head to your right.", -35f, 0f),
        Step("Tilt your chin up", "Face the screen again, then tilt your chin up towards the ceiling, so the phone can see under your chin.", 0f, 28f),
        Step("Tilt your head down", "Now tilt your head down, so the phone can see the top of your head. Keep your eyes on the screen.", 0f, -28f),
    )

    private lateinit var previewView: PreviewView
    private lateinit var overlay: GuideOverlay
    private lateinit var title: TextView
    private lateinit var detail: TextView
    private var tts: TextToSpeech? = null
    private var ttsReady = false
    private val analysisExecutor = Executors.newSingleThreadExecutor()
    private var detector: FaceMeshDetector? = null
    private var capture: ImageCapture? = null

    private var step = 0
    @Volatile private var busy = false            // taking / checking a photo
    private var goodSince = 0L
    private var lastHintMs = 0L
    private var lastHint = ""
    private var retries = 0

    // The front photo's face points (face frame), used to measure the head's turn in the live view.
    private var frontVerts: FloatArray? = null
    private var depthSign = 1f
    private val views = ArrayList<MultiPhotoFace.View>()
    private var triangles: IntArray? = null
    private lateinit var dir: File

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        dir = File(cacheDir, "guided").apply { deleteRecursively(); mkdirs() }
        GuidedPhotos.clear()
        val root = FrameLayout(this)
        previewView = PreviewView(this).apply { scaleType = PreviewView.ScaleType.FILL_CENTER }
        root.addView(previewView, FrameLayout.LayoutParams(-1, -1))
        overlay = GuideOverlay(this)
        root.addView(overlay, FrameLayout.LayoutParams(-1, -1))
        val top = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(0xCC000000.toInt())
            val p = dp(16); setPadding(p, dp(36), p, p)
        }
        title = TextView(this).apply { setTextColor(Color.WHITE); setTextSize(TypedValue.COMPLEX_UNIT_SP, 22f) }
        detail = TextView(this).apply { setTextColor(0xFFDDDDDD.toInt()); setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f) }
        top.addView(title); top.addView(detail)
        root.addView(top, FrameLayout.LayoutParams(-1, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.TOP))
        val cancel = Button(this).apply {
            text = "Cancel"
            setOnClickListener { setResult(RESULT_CANCELED); finish() }
        }
        root.addView(cancel, FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT,
            Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL).apply { bottomMargin = dp(40) })
        setContentView(root)
        tts = TextToSpeech(this, this)
        detector = FaceMeshDetection.getClient(FaceMeshDetectorOptions.Builder().setUseCase(FaceMeshDetectorOptions.FACE_MESH).build())
        showStep()
        startCamera()
    }

    override fun onInit(status: Int) {
        if (status == TextToSpeech.SUCCESS) {
            tts?.language = Locale.getDefault()
            tts?.setSpeechRate(0.95f)
            ttsReady = true
            say(steps[step].speech, flush = true)
        }
    }

    override fun onDestroy() {
        tts?.stop(); tts?.shutdown()
        detector?.close()
        analysisExecutor.shutdown()
        super.onDestroy()
    }

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    private fun say(text: String, flush: Boolean = false) {
        if (!ttsReady) return
        tts?.speak(text, if (flush) TextToSpeech.QUEUE_FLUSH else TextToSpeech.QUEUE_ADD, null, "g${SystemClock.uptimeMillis()}")
    }

    private fun showStep() {
        val s = steps[step]
        title.text = "Photo ${step + 1} of ${steps.size}: ${s.title}"
        detail.text = s.speech
        overlay.setStep(step, steps.size, s.yaw, s.pitch)
        goodSince = 0L; lastHint = ""; retries = 0
    }

    private fun startCamera() {
        val future = ProcessCameraProvider.getInstance(this)
        future.addListener({
            val provider = future.get()
            val preview = Preview.Builder().build().also { it.surfaceProvider = previewView.surfaceProvider }
            val cap = ImageCapture.Builder()
                .setCaptureMode(ImageCapture.CAPTURE_MODE_MAXIMIZE_QUALITY)
                .setFlashMode(ImageCapture.FLASH_MODE_OFF)
                .setJpegQuality(95)
                .build()
            capture = cap
            val analysis = ImageAnalysis.Builder().setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST).build()
            analysis.setAnalyzer(analysisExecutor) { image -> analyse(image) }
            try {
                provider.unbindAll()
                provider.bindToLifecycle(this, CameraSelector.DEFAULT_FRONT_CAMERA, preview, cap, analysis)
            } catch (e: Exception) {
                detail.text = "The front camera couldn't be opened: ${e.message}"
            }
        }, ContextCompat.getMainExecutor(this))
    }

    /** Live view: where the head is turned, and whether the pose is right. */
    @SuppressLint("UnsafeOptInUsageError")
    private fun analyse(image: ImageProxy) {
        val media = image.image
        val det = detector
        if (media == null || det == null || busy) { image.close(); return }
        val rot = image.imageInfo.rotationDegrees
        val w = if (rot % 180 == 0) image.width else image.height
        val h = if (rot % 180 == 0) image.height else image.width
        val meshes = try { Tasks.await(det.process(InputImage.fromMediaImage(media, rot))) } catch (e: Exception) { null } finally { image.close() }
        val mesh = meshes?.maxByOrNull { it.boundingBox.width() * it.boundingBox.height() }
        runOnUiThread { onLive(mesh, w, h) }
    }

    private fun toView(mesh: FaceMesh, w: Int, h: Int, ref: String, scale: Float = 1f): MultiPhotoFace.View? {
        val pts = mesh.allPoints
        val n = pts.maxOf { it.index } + 1
        if (n < 468) return null
        val px = FloatArray(n); val py = FloatArray(n); val pz = FloatArray(n)
        for (p in pts) { px[p.index] = p.position.x * scale; py[p.index] = p.position.y * scale; pz[p.index] = p.position.z * scale }
        return MultiPhotoFace.View(px, py, pz, w, h, ref)
    }

    /** Current turn and tilt (degrees), and the eye distance as a fraction of the picture width. */
    private fun pose(v: MultiPhotoFace.View): Triple<Float, Float, Float> {
        val rx = (v.px[33] + v.px[133]) / 2; val ry = (v.py[33] + v.py[133]) / 2
        val lx = (v.px[362] + v.px[263]) / 2; val ly = (v.py[362] + v.py[263]) / 2
        val eye = sqrt((lx - rx) * (lx - rx) + (ly - ry) * (ly - ry))
        val ref = frontVerts
        val a = if (ref != null) MultiPhotoFace.angles(v, ref, depthSign) else null
        if (a != null) return Triple(a[0], a[1], eye / v.width)
        // Before the front photo: the nose's offset from between the eyes (along the eye line) gives the turn.
        val ex = lx - rx; val ey = ly - ry
        val ox = v.px[1] - (rx + lx) / 2; val oy = v.py[1] - (ry + ly) / 2
        val along = (ox * ex + oy * ey) / max(1f, ex * ex + ey * ey)
        // The person's left is on the right of the (unmirrored) camera picture.
        val yaw = Math.toDegrees(kotlin.math.asin((2.2f * along).coerceIn(-1f, 1f).toDouble())).toFloat()
        return Triple(yaw, 0f, eye / v.width)
    }

    private fun onLive(mesh: FaceMesh?, w: Int, h: Int) {
        if (busy || isFinishing) return
        val now = SystemClock.uptimeMillis()
        val s = steps[step]
        val v = mesh?.let { toView(it, w, h, "") }
        if (v == null) {
            overlay.setLive(null, null, false)
            hint("I can't see your face. Hold the phone in front of you, in good light.", now)
            goodSince = 0L
            return
        }
        val (yaw, pitch, eyeFrac) = pose(v)
        // Distance: the eyes should be about a sixth of the picture's width apart.
        val problem: String? = when {
            eyeFrac < 0.11f -> "Bring the phone a little closer."
            eyeFrac > 0.30f -> "Move the phone a little further away."
            else -> poseProblem(s, yaw, pitch)
        }
        overlay.setLive(yaw, pitch, problem == null)
        if (problem != null) { goodSince = 0L; hint(problem, now); return }
        if (goodSince == 0L) goodSince = now
        // (Not while the reason the last photo failed is still being said: the shutter would cut it off.)
        if (now - goodSince > HOLD_MS && now >= reasonUntil - 2000) takePhoto()
        else if (lastHint != "hold" && now >= reasonUntil) { lastHint = "hold"; detail.text = "That's it, hold still…" }
    }

    private fun poseProblem(s: Step, yaw: Float, pitch: Float): String? {
        val ty = s.yaw; val tp = s.pitch
        if (step == 0) {
            if (abs(yaw) > 7f) return if (yaw > 0) "Turn your head slightly to your right, to face the screen." else "Turn your head slightly to your left, to face the screen."
            return null
        }
        if (ty != 0f) {
            val want = abs(ty); val got = yaw * kotlin.math.sign(ty)
            val side = if (ty > 0) "left" else "right"
            if (got < want - 9f) return "Turn a bit more to your $side."
            if (got > want + 15f) return "That's too far. Turn back a little."
            if (abs(pitch) > 15f) return if (pitch > 0) "Lower your chin a little." else "Lift your chin a little."
            return null
        }
        val want = abs(tp); val got = pitch * kotlin.math.sign(tp)
        if (got < want - 8f) return if (tp > 0) "Tilt your chin up a bit more." else "Tilt your head down a bit more."
        if (got > want + 15f) return "That's too far. Come back a little."
        if (abs(yaw) > 12f) return if (yaw > 0) "Turn your head slightly to your right, to face the phone." else "Turn your head slightly to your left, to face the phone."
        return null
    }

    /** Until when the reason the last photo was turned down stays on screen. */
    private var reasonUntil = 0L

    private fun hint(text: String, now: Long) {
        if (now < reasonUntil) return          // keep why the last photo failed on screen for a moment
        detail.text = text
        if (text != lastHint && now - lastHintMs > 3000 && tts?.isSpeaking != true) {
            say(text, flush = true); lastHintMs = now; lastHint = text
        } else if (now - lastHintMs > 6000 && tts?.isSpeaking != true) {
            say(text, flush = true); lastHintMs = now
        }
    }

    private fun takePhoto() {
        val cap = capture ?: return
        busy = true
        say("Hold still.", flush = true)
        detail.text = "Hold still…"
        cap.takePicture(ContextCompat.getMainExecutor(this), object : ImageCapture.OnImageCapturedCallback() {
            override fun onCaptureSuccess(image: ImageProxy) {
                val rot = image.imageInfo.rotationDegrees
                val bytes = try {
                    val buf = image.planes[0].buffer; buf.rewind(); ByteArray(buf.remaining()).also { buf.get(it) }
                } finally { image.close() }
                lifecycleScope.launch(Dispatchers.Default) {
                    val problem = try { checkPhoto(bytes, rot) } catch (e: OutOfMemoryError) {
                        "The phone ran out of memory reading the photo."
                    } catch (e: Throwable) { "Something went wrong reading the photo." }
                    withContext(Dispatchers.Main) { afterPhoto(problem) }
                }
            }
            override fun onError(exception: ImageCaptureException) { afterPhoto("The camera couldn't take the photo.") }
        })
    }

    /**
     * Turns the photo upright, saves it, and finds the face points in it. Returns null when the photo is good, or
     * what was wrong with it, in words to say to the person.
     */
    private fun checkPhoto(jpeg: ByteArray, rotation: Int): String? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size, bounds)
        var sample = 1
        while (max(bounds.outWidth, bounds.outHeight) / (sample * 2) >= MAX_SIDE) sample *= 2
        var bmp = BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size, BitmapFactory.Options().apply { inSampleSize = sample })
            ?: return "The photo couldn't be read."
        if (rotation != 0) {
            val r = Bitmap.createBitmap(bmp, 0, 0, bmp.width, bmp.height, Matrix().apply { postRotate(rotation.toFloat()) }, true)
            if (r !== bmp) bmp.recycle(); bmp = r
        }
        val file = File(dir, "guided_$step.jpg")
        file.outputStream().use { bmp.compress(Bitmap.CompressFormat.JPEG, 95, it) }
        val det = detector ?: return "The face finder isn't ready yet."
        val k = minOf(1f, 960f / max(bmp.width, bmp.height))
        val small = if (k < 1f) Bitmap.createScaledBitmap(bmp, (bmp.width * k).toInt(), (bmp.height * k).toInt(), true) else bmp
        val w = bmp.width; val h = bmp.height
        var faceLight = -1f; var faceBox = 0f
        val meshes = try {
            val found = Tasks.await(det.process(InputImage.fromBitmap(small, 0)))
            found.maxByOrNull { it.boundingBox.width() * it.boundingBox.height() }?.let { m ->
                faceLight = meanBrightness(small, m.boundingBox)
                faceBox = m.boundingBox.width().toFloat() / small.width
            }
            found
        } finally { if (small !== bmp) small.recycle(); bmp.recycle() }
        if (meshes.size > 1 && step == 0) return "I can see more than one face. Make sure only you are in the picture."
        val mesh = meshes.maxByOrNull { it.boundingBox.width() * it.boundingBox.height() }
            ?: return "I couldn't find your face in the photo. You may have moved, or the light is too dim. Keep your whole face in the oval."
        if (faceLight in 0f..45f) return "The photo is too dark to see your face. Face a window or a lamp, and try again."
        if (faceLight > 235f) return "Your face is too bright in the photo. Move out of direct light, and try again."
        if (faceBox in 0.01f..0.18f) return "Your face is too small in the photo. Bring the phone a little closer."
        val v = toView(mesh, w, h, file.absolutePath, 1f / k)
            ?: return "Part of your face was hidden or out of the picture. Keep your whole face in the oval, and move hair or hands away from it."

        if (triangles == null) {
            val tris = ArrayList<Int>()
            for (t in mesh.allTriangles) { val a = t.allPoints; if (a.size == 3) { tris.add(a[0].index); tris.add(a[1].index); tris.add(a[2].index) } }
            triangles = tris.toIntArray()
        }
        if (step == 0) {
            val pf = PhotoFace.build(v.px, v.py, v.pz, triangles!!, w, h, file.absolutePath)
            frontVerts = pf.vertices
            var mean = 0f; for (z in v.pz) mean += z; mean /= v.pz.size
            depthSign = if (v.pz[1] < mean) 1f else -1f
        } else {
            // The still must show the pose too (the head may have moved as the photo was taken).
            val (yaw, pitch, _) = pose(v)
            poseProblem(steps[step], yaw, pitch)?.let { return "Your head moved as the photo was taken. $it" }
        }
        synchronized(views) { if (views.size > step) views[step] = v else views.add(v) }
        return null
    }

    /** Average brightness (0..255) of [bmp] inside [box], sampled sparsely. */
    private fun meanBrightness(bmp: Bitmap, box: android.graphics.Rect): Float {
        val x0 = box.left.coerceIn(0, bmp.width - 1); val x1 = box.right.coerceIn(x0 + 1, bmp.width)
        val y0 = box.top.coerceIn(0, bmp.height - 1); val y1 = box.bottom.coerceIn(y0 + 1, bmp.height)
        val step = max(1, (x1 - x0) / 40)
        var sum = 0f; var n = 0
        var y = y0
        while (y < y1) {
            var x = x0
            while (x < x1) {
                val c = bmp.getPixel(x, y)
                sum += 0.299f * ((c shr 16) and 255) + 0.587f * ((c shr 8) and 255) + 0.114f * (c and 255); n++
                x += step
            }
            y += step
        }
        return if (n > 0) sum / n else -1f
    }

    private fun afterPhoto(problem: String?) {
        if (isFinishing) return
        if (problem != null) {
            retries++
            busy = false; goodSince = 0L
            // Say exactly what was wrong, then how to carry on.
            val msg = if (retries >= 3) "I still couldn't use that photo. $problem Hold the pose and keep still until you hear Got it."
                else "I couldn't use that photo. $problem"
            detail.text = msg; say(msg, flush = true)
            lastHint = msg
            lastHintMs = SystemClock.uptimeMillis() + 4000   // let the reason be heard before any new correction
            reasonUntil = SystemClock.uptimeMillis() + 5000
            return
        }
        step++
        if (step >= steps.size) {
            say("All done. Building your head now.", flush = true)
            GuidedPhotos.set(ArrayList(views), triangles!!)
            setResult(RESULT_OK)
            // Let the last words play before leaving.
            overlay.postDelayed({ finish() }, 1200)
            return
        }
        say("Got it.", flush = true)
        showStep()
        say(steps[step].speech)
        lastHintMs = SystemClock.uptimeMillis() + 3000   // let the instruction finish before any correction
        busy = false
    }

    companion object {
        private const val HOLD_MS = 900L
        private const val MAX_SIDE = 2400
    }
}

/** Hands the guided photos to [MainActivity]. */
object GuidedPhotos {
    var views: List<MultiPhotoFace.View> = emptyList(); private set
    var triangles: IntArray = IntArray(0); private set
    fun set(v: List<MultiPhotoFace.View>, t: IntArray) { views = v; triangles = t }
    fun clear() { views = emptyList(); triangles = IntArray(0) }
}

/**
 * Draws the oval the face should fill, a diagram of the pose wanted (a head seen as in a mirror, turned or tilted,
 * with an arrow), and a meter showing how far the head is turned or tilted now against the target.
 */
class GuideOverlay(context: android.content.Context) : View(context) {
    private var step = 0; private var steps = 5
    private var targetYaw = 0f; private var targetPitch = 0f
    private var liveYaw: Float? = null; private var livePitch: Float? = null; private var good = false
    private val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = 6f; color = Color.WHITE }
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val dim = Paint().apply { color = 0x66000000 }

    fun setStep(i: Int, n: Int, yaw: Float, pitch: Float) { step = i; steps = n; targetYaw = yaw; targetPitch = pitch; invalidate() }
    fun setLive(yaw: Float?, pitch: Float?, ok: Boolean) { liveYaw = yaw; livePitch = pitch; good = ok; invalidate() }

    override fun onDraw(c: Canvas) {
        val w = width.toFloat(); val h = height.toFloat()
        // Oval the face should fill.
        val ow = w * 0.62f; val oh = ow * 1.35f
        val oval = RectF((w - ow) / 2, h * 0.5f - oh / 2, (w + ow) / 2, h * 0.5f + oh / 2)
        val path = Path().apply { fillType = Path.FillType.EVEN_ODD; addRect(0f, 0f, w, h, Path.Direction.CW); addOval(oval, Path.Direction.CW) }
        c.drawPath(path, dim)
        stroke.color = if (good) 0xFF4CD964.toInt() else Color.WHITE
        stroke.strokeWidth = 8f
        c.drawOval(oval, stroke)
        // Pose diagram, bottom left.
        val r = w * 0.11f
        val dcx = w * 0.2f; val dcy = h - r * 3.2f
        fill.color = 0xCC000000.toInt()
        c.drawRoundRect(RectF(dcx - r * 1.7f, dcy - r * 1.7f, dcx + r * 1.7f, dcy + r * 1.9f), 24f, 24f, fill)
        drawHead(c, dcx, dcy, r, targetYaw, targetPitch)
        // Meter, bottom right: the live turn / tilt against the target band.
        drawMeter(c, w * 0.78f, dcy, r)
        // Step dots along the top of the oval.
        for (i in 0 until steps) {
            fill.color = when { i < step -> 0xFF4CD964.toInt(); i == step -> Color.WHITE; else -> 0x88FFFFFF.toInt() }
            c.drawCircle(w / 2 + (i - (steps - 1) / 2f) * 40f, oval.top - 30f, 10f, fill)
        }
    }

    /** A simple head as seen in a mirror: turned [yaw] (+ = to the person's left, which is screen left in a mirror), tilted [pitch]. */
    private fun drawHead(c: Canvas, cx: Float, cy: Float, r: Float, yaw: Float, pitch: Float) {
        val sx = -kotlin.math.sin(Math.toRadians(yaw.toDouble())).toFloat()     // mirror: the nose moves to screen left
        val sy = -kotlin.math.sin(Math.toRadians(pitch.toDouble())).toFloat()   // chin up: the features move up
        fill.color = 0xFFE0B89A.toInt()
        c.drawOval(RectF(cx - r, cy - r * 1.2f, cx + r, cy + r * 1.2f), fill)
        stroke.color = Color.WHITE; stroke.strokeWidth = 4f
        c.drawOval(RectF(cx - r, cy - r * 1.2f, cx + r, cy + r * 1.2f), stroke)
        // Ears: the far ear hides when turned.
        fill.color = 0xFFD09C7E.toInt()
        if (sx < 0.3f) c.drawOval(RectF(cx + r * 0.9f, cy - r * 0.2f, cx + r * 1.15f, cy + r * 0.3f), fill)
        if (sx > -0.3f) c.drawOval(RectF(cx - r * 1.15f, cy - r * 0.2f, cx - r * 0.9f, cy + r * 0.3f), fill)
        // Features, shifted by the pose and squeezed toward the edge.
        val fx = cx + sx * r * 0.65f; val fy = cy + sy * r * 0.7f
        val squeeze = 1f - 0.5f * abs(sx)
        fill.color = 0xFF333333.toInt()
        c.drawCircle(fx - r * 0.35f * squeeze, fy - r * 0.25f, r * 0.09f, fill)
        c.drawCircle(fx + r * 0.35f * squeeze, fy - r * 0.25f, r * 0.09f, fill)
        // Nose pointing the way the face turns.
        val nose = Path().apply {
            moveTo(fx, fy - r * 0.15f); lineTo(fx + sx * r * 0.35f + (if (abs(sx) < 0.1f) r * 0.1f else 0f), fy + r * 0.2f); lineTo(fx - (if (abs(sx) < 0.1f) r * 0.1f else 0f), fy + r * 0.22f); close()
        }
        fill.color = 0xFFB07858.toInt(); c.drawPath(nose, fill)
        fill.color = 0xFFB04050.toInt()
        c.drawRoundRect(RectF(fx - r * 0.25f * squeeze, fy + r * 0.45f, fx + r * 0.25f * squeeze, fy + r * 0.55f), 6f, 6f, fill)
        // Arrow showing which way to move.
        stroke.color = 0xFF4CD964.toInt(); stroke.strokeWidth = 7f
        fill.color = 0xFF4CD964.toInt()
        if (abs(sx) > 0.1f) {
            val dir = if (sx < 0) -1f else 1f
            val y = cy - r * 1.45f
            c.drawLine(cx - dir * r * 0.6f, y, cx + dir * r * 0.6f, y, stroke)
            c.drawPath(Path().apply { moveTo(cx + dir * r * 0.9f, y); lineTo(cx + dir * r * 0.55f, y - 18f); lineTo(cx + dir * r * 0.55f, y + 18f); close() }, fill)
        } else if (abs(sy) > 0.1f) {
            val dir = if (sy < 0) -1f else 1f
            val x = cx + r * 1.4f
            c.drawLine(x, cy - dir * r * 0.5f, x, cy + dir * r * 0.5f, stroke)
            c.drawPath(Path().apply { moveTo(x, cy + dir * r * 0.85f); lineTo(x - 18f, cy + dir * r * 0.5f); lineTo(x + 18f, cy + dir * r * 0.5f); close() }, fill)
        }
    }

    private fun drawMeter(c: Canvas, cx: Float, cy: Float, r: Float) {
        val tilt = targetPitch != 0f
        val len = r * 2.6f; val thick = 26f
        fill.color = 0xCC000000.toInt()
        c.drawRoundRect(RectF(cx - r * 1.6f, cy - r * 1.7f, cx + r * 1.6f, cy + r * 1.9f), 24f, 24f, fill)
        fill.color = 0x88FFFFFF.toInt()
        val range = 60f
        fun pos(deg: Float) = (deg / range).coerceIn(-1f, 1f) * len / 2
        if (!tilt) {
            c.drawRect(cx - len / 2, cy - thick / 2, cx + len / 2, cy + thick / 2, fill)
            // Mirror: turning to the left moves the marker left.
            val t = -targetYaw
            val band = if (targetYaw == 0f) 7f else 12f
            fill.color = 0xFF4CD964.toInt()
            c.drawRect(cx + pos(t - band), cy - thick / 2, cx + pos(t + band), cy + thick / 2, fill)
            liveYaw?.let { fill.color = if (good) 0xFF4CD964.toInt() else 0xFFFFCC00.toInt(); c.drawCircle(cx + pos(-it), cy, 22f, fill) }
        } else {
            c.drawRect(cx - thick / 2, cy - len / 2, cx + thick / 2, cy + len / 2, fill)
            val t = targetPitch
            fill.color = 0xFF4CD964.toInt()
            c.drawRect(cx - thick / 2, cy - pos(t + 12f), cx + thick / 2, cy - pos(t - 12f), fill)
            livePitch?.let { fill.color = if (good) 0xFF4CD964.toInt() else 0xFFFFCC00.toInt(); c.drawCircle(cx, cy - pos(it), 22f, fill) }
        }
    }
}
