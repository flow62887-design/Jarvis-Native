package ai.moonshine.voice

/**
 * Kotlin port of `TtsChunk.java`.
 *
 * One streamed chunk of synthesized speech. Field names are identical to
 * the Java original — the native code fills them by field. The explicit
 * no-arg constructor mirrors Java's implicit one, which the JNI layer uses
 * to instantiate this class.
 */
data class TtsChunk(
    var isFinal: Boolean = false,
    var sampleRateHz: Int = 0,
    var samples: FloatArray = FloatArray(0),
    var status: Int = 0,
    var text: String = "",
    var utteranceId: Long = 0L,
) {
    constructor() : this(
        isFinal = false,
        sampleRateHz = 0,
        samples = FloatArray(0),
        status = 0,
        text = "",
        utteranceId = 0L,
    )
}
