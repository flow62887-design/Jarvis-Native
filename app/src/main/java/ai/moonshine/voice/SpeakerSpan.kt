package ai.moonshine.voice

/**
 * Kotlin port of `SpeakerSpan.java`.
 *
 * One diarized speaker span inside a [TranscriptLine]. Field names are
 * identical to the Java original — the native code fills them by field.
 * The explicit no-arg constructor mirrors Java's implicit one, which the
 * JNI layer uses to instantiate this class.
 */
data class SpeakerSpan(
    var duration: Float = 0f,
    var endChar: Long = 0L,
    var speakerId: Long = 0L,
    var speakerIndex: Int = 0,
    var startChar: Long = 0L,
    var startTime: Float = 0f,
) {
    constructor() : this(0f, 0L, 0L, 0, 0L, 0f)

    override fun toString(): String {
        return "SpeakerSpan(startTime=$startTime, duration=$duration, " +
            "speakerId=$speakerId, speakerIndex=$speakerIndex, " +
            "startChar=$startChar, endChar=$endChar)"
    }
}
