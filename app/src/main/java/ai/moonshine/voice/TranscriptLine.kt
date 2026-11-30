package ai.moonshine.voice

/**
 * Kotlin port of `TranscriptLine.java`.
 *
 * One line of a [Transcript]. Field names are identical to the Java
 * original — the native code fills them by field. The explicit no-arg
 * constructor mirrors Java's implicit one, which the JNI layer uses to
 * instantiate this class.
 */
data class TranscriptLine(
    var audioData: FloatArray = FloatArray(0),
    var duration: Float = 0f,
    var hasTextChanged: Boolean = false,
    var haveSpeakersChanged: Boolean = false,
    var id: Long = 0L,
    var isComplete: Boolean = false,
    var isNew: Boolean = false,
    var isUpdated: Boolean = false,
    var lastTranscriptionLatencyMs: Int = 0,
    var speakerSpans: List<SpeakerSpan> = emptyList(),
    var startTime: Float = 0f,
    var text: String = "",
    var words: List<WordTiming> = emptyList(),
) {
    constructor() : this(
        audioData = FloatArray(0),
        duration = 0f,
        hasTextChanged = false,
        haveSpeakersChanged = false,
        id = 0L,
        isComplete = false,
        isNew = false,
        isUpdated = false,
        lastTranscriptionLatencyMs = 0,
        speakerSpans = emptyList(),
        startTime = 0f,
        text = "",
        words = emptyList(),
    )

    override fun toString(): String {
        return "TranscriptLine(text=$text, audioData.length=${audioData.size}, " +
            "startTime=$startTime, duration=$duration, id=$id, " +
            "isComplete=$isComplete, isUpdated=$isUpdated, isNew=$isNew, " +
            "hasTextChanged=$hasTextChanged, " +
            "haveSpeakersChanged=$haveSpeakersChanged, " +
            "speakerSpans=${speakerSpans.size}, " +
            "lastTranscriptionLatencyMs=$lastTranscriptionLatencyMs, " +
            "words=${words.size})"
    }
}
