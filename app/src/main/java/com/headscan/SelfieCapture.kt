package com.headscan

import android.graphics.ImageFormat
import android.os.SystemClock
import com.google.ar.core.AugmentedFace
import com.google.ar.core.Frame
import com.google.ar.core.Session
import com.google.ar.core.TrackingState
import com.google.ar.core.exceptions.NotYetAvailableException
import com.headscan.core.Keyframe
import java.io.File
import kotlin.math.acos
import kotlin.math.asin
import kotlin.math.atan2
import kotlin.math.sqrt

/**
 * Selfie mode capture (front camera + ARCore Augmented Faces). Runs on the GL thread.
 *
 * Every keyframe is stored in the *face* frame (ARCore face centre pose: +Y up, +Z out of the face),
 * so the person turning their head becomes a camera orbiting a still head. The face mesh is averaged
 * over all keyframes to smooth out expression changes.
 */
class SelfieCapture(private val workDir: File, private val saveJpeg: (ByteArray, Int, Int, File) -> Unit) {
    val keyframes = ArrayList<Keyframe>()
    private val dirs = ArrayList<FloatArray>()
    private var vertexSum: DoubleArray? = null
    private var vertexCount = 0
    var triangles: IntArray? = null
        private set
    val coverage = BooleanArray(YAW_BINS)
    private var lastMs = 0L
    private var sideA = false
    private var sideB = false
    private var up = false
    private var down = false

    /** Sharp full-resolution stills of each side of the face (left, right), lined up with a tracked view. */
    val sideShots = ArrayList<Keyframe>()
    private val sideDone = BooleanArray(2)
    private val sideTries = IntArray(2)
    /** Set when the head is turned to a side that has no sharp still yet: (side, the tracked view to line up with). */
    @Volatile var sideShotRequest: Pair<Int, Keyframe>? = null

    /**
     * Guided capture (like the 5-photo mode): the pose the person is asked for, as an index into [PoseGuide.STEPS]
     * ([PoseGuide.STEPS].size = all done). A step is done once the head has been held in that pose for a moment
     * and a view from there has been captured. Views are still taken all the way through, not just at the poses.
     */
    @Volatile var guideStep = 0
        private set
    /** Live head turn (+ = to the person's left) and tilt (+ = chin up), degrees; null = no face. */
    @Volatile var liveTurn: Float? = null
        private set
    @Volatile var liveTilt: Float? = null
        private set
    /** The head is in the pose asked for. */
    @Volatile var liveGood = false
        private set
    private var goodSince = 0L
    /** +1 when the face frame's +X is the person's left, -1 when it's their right (0 = not known yet). */
    private var leftSign = 0f

    /** Which sides (one way, the other way) have a sharp still. */
    fun sidesDone(): BooleanArray = sideDone.copyOf()

    fun sideShotResult(side: Int, shot: Keyframe?) {
        if (shot != null) { sideShots.add(shot); sideDone[side] = true } else sideTries[side]++
    }

    fun reset() {
        keyframes.clear(); dirs.clear(); vertexSum = null; vertexCount = 0; triangles = null
        coverage.fill(false); lastMs = 0; sideA = false; sideB = false; up = false; down = false
        sideShots.clear(); sideDone.fill(false); sideTries.fill(0); sideShotRequest = null
        guideStep = 0; liveTurn = null; liveTilt = null; liveGood = false; goodSince = 0L
    }

    fun findFace(session: Session): AugmentedFace? =
        session.getAllTrackables(AugmentedFace::class.java).firstOrNull { it.trackingState == TrackingState.TRACKING }

    /** Averaged face mesh vertices (face frame), or null if nothing captured. */
    fun averagedVertices(): FloatArray? {
        val sum = vertexSum ?: return null
        return FloatArray(sum.size) { (sum[it] / vertexCount).toFloat() }
    }

    /** Called every frame while capturing. Returns the hint to show. */
    fun update(session: Session, frame: Frame, force: Boolean = false): String {
        val face = findFace(session) ?: return noPose("Can't see your face – look at the screen, with your whole face in view.")
        val camInFace = face.centerPose.inverse().compose(frame.camera.pose)
        val t = camInFace.translation
        val dist = sqrt(t[0] * t[0] + t[1] * t[1] + t[2] * t[2])
        if (dist < 0.15f) return noPose("Too close – hold the phone a bit further away.")
        if (dist > 0.8f) return noPose("Too far – bring the phone closer.")
        val dir = floatArrayOf(t[0] / dist, t[1] / dist, t[2] / dist)
        val now = SystemClock.uptimeMillis()
        followGuide(face, dir, now)
        if (!force) {
            if (now - lastMs < MIN_INTERVAL_MS || keyframes.size >= MAX_KEYFRAMES) return progressText(null)
            var minAngle = 180.0
            for (d in dirs) {
                val dot = (d[0] * dir[0] + d[1] * dir[1] + d[2] * dir[2]).coerceIn(-1f, 1f)
                minAngle = minOf(minAngle, Math.toDegrees(acos(dot.toDouble())))
            }
            if (minAngle < NEW_VIEW_DEG) return progressText(null)
        }
        if (capture(frame, face, camInFace)) {
            dirs.add(dir)
            lastMs = now
            val yaw = Math.toDegrees(atan2(dir[0].toDouble(), dir[2].toDouble()))
            val pitch = Math.toDegrees(asin(dir[1].toDouble()))
            if (yaw < -35) sideA = true
            if (yaw > 35) sideB = true
            if (pitch < -12) up = true      // camera below the face = chin up
            if (pitch > 12) down = true
            // Turned about half way to one side, looking level: take a sharp still of that side of the face.
            val side = if (yaw in -50.0..-25.0) 0 else if (yaw in 25.0..50.0) 1 else -1
            if (side >= 0 && kotlin.math.abs(pitch) < 12 && !sideDone[side] && sideTries[side] < SIDE_TRIES && sideShotRequest == null)
                sideShotRequest = side to keyframes.last()
            val bin = ((yaw + 60) / 120 * YAW_BINS).toInt()
            if (bin in 0 until YAW_BINS) coverage[bin] = true
        }
        return progressText(null)
    }

    val isComplete get() = guideStep >= PoseGuide.STEPS.size

    private fun noPose(problem: String): String {
        liveTurn = null; liveTilt = null; liveGood = false; goodSince = 0L
        return progressText(problem)
    }

    /** Works out the head's pose against the step asked for, and moves on to the next step once it's done. */
    private fun followGuide(face: AugmentedFace, dir: FloatArray, now: Long) {
        if (leftSign == 0f) {
            // Face points 33 and 263 are the outer corners of the person's right and left eye.
            val vb = face.meshVertices
            if (vb.limit() >= 3 * 264) {
                val d = vb.get(3 * 263) - vb.get(3 * 33)
                if (kotlin.math.abs(d) > 1e-4f) leftSign = if (d > 0) 1f else -1f
            }
        }
        val s = if (leftSign == 0f) 1f else leftSign
        // The camera seen from the face: turning the head to the left moves the camera toward the face's right.
        val turn = -Math.toDegrees(atan2(dir[0].toDouble(), dir[2].toDouble())).toFloat() * s
        val tilt = -Math.toDegrees(asin(dir[1].toDouble())).toFloat()
        liveTurn = turn; liveTilt = tilt
        val i = guideStep
        if (i >= PoseGuide.STEPS.size) { liveGood = true; return }
        val good = PoseGuide.problem(i, turn, tilt) == null
        liveGood = good
        if (!good) { goodSince = 0L; return }
        if (goodSince == 0L) goodSince = now
        // Held for a moment, with a view taken from about here: next pose.
        val covered = keyframes.size >= MAX_KEYFRAMES || dirs.any { d -> d[0] * dir[0] + d[1] * dir[1] + d[2] * dir[2] > COVERED_DOT }
        if (now - goodSince >= HOLD_MS && covered) { guideStep = i + 1; goodSince = 0L; liveGood = false }
    }

    private fun progressText(problem: String?): String {
        val n = PoseGuide.STEPS.size
        val i = guideStep
        val sb = StringBuilder()
        if (i < n) sb.append("Step ${i + 1} of $n: ${PoseGuide.STEPS[i].title}") else sb.append("All $n poses done · ${keyframes.size} views")
        sb.append('\n')
        if (problem != null) return sb.append(problem).toString()
        if (i >= n) return sb.append("Look straight at the screen and tap Finish – a full-resolution photo is taken then.").toString()
        val turn = liveTurn; val tilt = liveTilt
        val p = if (turn != null && tilt != null) PoseGuide.problem(i, turn, tilt) else null
        sb.append(p ?: "That's it, hold still…")
        return sb.toString()
    }

    private fun capture(frame: Frame, face: AugmentedFace, camInFace: com.google.ar.core.Pose): Boolean {
        val image = try { frame.acquireCameraImage() } catch (e: NotYetAvailableException) { return false }
        val raw = try {
            if (image.format != ImageFormat.YUV_420_888) null
            else Triple(ImageUtils.yuvToNv21(image), image.width, image.height)
        } finally {
            image.close()
        } ?: return false
        val (nv21, w, h) = raw
        // Face mesh (in face-local coordinates).
        val vb = face.meshVertices
        vb.rewind()
        val n = vb.remaining()
        val sum = vertexSum ?: DoubleArray(n).also { vertexSum = it }
        if (sum.size != n) return false
        for (i in 0 until n) sum[i] += vb.get(i).toDouble()
        vertexCount++
        if (triangles == null) {
            val ib = face.meshTriangleIndices
            ib.rewind()
            triangles = IntArray(ib.remaining()) { ib.get(it).toInt() and 0xFFFF }
        }

        val camToFace = FloatArray(16).also { camInFace.toMatrix(it, 0) }
        val faceToCam = FloatArray(16).also { camInFace.inverse().toMatrix(it, 0) }
        val colorIntr = ImageUtils.toIntrinsics(frame.camera.imageIntrinsics)
        val file = File(workDir, "selfie_%03d.jpg".format(keyframes.size))
        saveJpeg(nv21, w, h, file)
        // No depth on the front camera: a 1x1 empty depth map disables the occlusion test.
        keyframes.add(Keyframe(camToFace, faceToCam, ShortArray(1), 1, 1, colorIntr.scaledTo(1, 1), colorIntr, file.absolutePath,
            sharpness = com.headscan.core.Sharpness.of(nv21, w, h)))
        return true
    }

    companion object {
        const val YAW_BINS = 12
        private const val HOLD_MS = 700L
        private val COVERED_DOT = kotlin.math.cos(Math.toRadians(10.0)).toFloat()
        private const val NEW_VIEW_DEG = 6.0
        private const val MIN_INTERVAL_MS = 200L
        private const val MAX_KEYFRAMES = 40
        const val MIN_KEYFRAMES = 6
        private const val SIDE_TRIES = 2
    }
}
