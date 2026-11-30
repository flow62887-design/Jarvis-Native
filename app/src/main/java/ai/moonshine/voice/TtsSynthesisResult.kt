package ai.moonshine.voice

/**
 * Kotlin port of `TtsSynthesisResult.java`.
 *
 * The result of a one-shot text-to-speech synthesis. Field names and both
 * constructors (no-arg and `(samples, sampleRateHz)`) are identical to the
 * Java original — the native code constructs it with either.
 */
data class TtsSynthesisResult(
    var sampleRateHz: Int = 0,
    var samples: FloatArray? = null,
) {
    constructor() : this(0, null)

    constructor(samples: FloatArray, sampleRateHz: Int) : this(sampleRateHz, samples)
}
