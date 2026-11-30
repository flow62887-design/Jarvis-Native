package ai.moonshine.voice

/**
 * Kotlin port of `Transcript.java`.
 *
 * The transcription of one stream. Field name is identical to the Java
 * original — the native code fills it by field. The explicit no-arg
 * constructor mirrors Java's implicit one, which the JNI layer uses to
 * instantiate this class.
 */
data class Transcript(
    var lines: List<TranscriptLine> = emptyList(),
) {
    constructor() : this(emptyList())

    fun text(): String {
        val text = StringBuilder()
        for (line in lines) {
            text.append(line.text).append("\n")
        }
        return text.toString()
    }
}
