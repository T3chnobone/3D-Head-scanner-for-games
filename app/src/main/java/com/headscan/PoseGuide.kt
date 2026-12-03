package com.headscan

import kotlin.math.abs

/**
 * The five head poses both guided front-camera modes walk the person through (front, each side, chin up, head down),
 * and what to say when the head isn't there yet. Turn [Step.yaw]: + = to the person's left; tilt [Step.pitch]: + = chin up.
 */
object PoseGuide {
    class Step(val title: String, val speech: String, val yaw: Float, val pitch: Float)

    val STEPS = listOf(
        Step("Look straight at the screen", "Hold the phone at arm's length, straight in front of your face, and look at the screen. Fit your face inside the oval.", 0f, 0f),
        Step("Turn your head to your left", "Now slowly turn your head to your left, as if looking over your left shoulder. Keep your eyes on the screen if you can.", 35f, 0f),
        Step("Turn your head to your right", "Now slowly turn your head to your right.", -35f, 0f),
        Step("Tilt your chin up", "Face the screen again, then tilt your chin up towards the ceiling, so the phone can see under your chin.", 0f, 28f),
        Step("Tilt your head down", "Now tilt your head down, so the phone can see the top of your head. Keep your eyes on the screen.", 0f, -28f),
    )

    /** What to change to reach step [i] from a head turned [yaw] and tilted [pitch] degrees, or null when it's right. */
    fun problem(i: Int, yaw: Float, pitch: Float): String? {
        val s = STEPS[i]
        val ty = s.yaw; val tp = s.pitch
        if (i == 0) {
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
}
