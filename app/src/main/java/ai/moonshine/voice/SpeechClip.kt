package ai.moonshine.voice

/**
 * Kotlin port of `SpeechClip.java`.
 *
 * One extracted speech segment. Field names and the constructor parameter
 * order are identical to the Java original — the native code constructs it
 * with the 5-argument constructor.
 */
data class SpeechClip(
    val audio: FloatArray,
    val startTime: Float,
    val speechDuration: Float,
    val isComplete: Boolean,
    val transcript: String,
) {
    companion object {
        const val SAMPLE_RATE = 16000
    }
}
