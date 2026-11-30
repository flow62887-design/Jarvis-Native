package ai.moonshine.voice

/**
 * Kotlin port of `WordTiming.java`.
 *
 * Timing + confidence for one transcribed word. Field names are identical
 * to the Java original — the native code fills them by field. The explicit
 * no-arg constructor mirrors Java's implicit one, which the JNI layer uses
 * to instantiate this class.
 */
data class WordTiming(
    var confidence: Float = 0f,
    var end: Float = 0f,
    var start: Float = 0f,
    var word: String = "",
) {
    constructor() : this(0f, 0f, 0f, "")

    override fun toString(): String {
        return "WordTiming(word=$word, start=$start, end=$end, confidence=$confidence)"
    }
}
