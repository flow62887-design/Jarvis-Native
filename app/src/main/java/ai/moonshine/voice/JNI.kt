package ai.moonshine.voice

/**
 * Kotlin port of `JNI.java` (jadx decompile of the 4.21.7 APK).
 *
 * Thin JNI bridge to `libmoonshine-jni.so`. Native method names and
 * signatures are IDENTICAL to the Java originals — the `.so` was built
 * against them, so renaming or retyping any of them breaks the native
 * lookup (`Java_ai_moonshine_voice_JNI_<name>`).
 *
 * Call [ensureLibraryLoaded] once before any other call.
 */
object JNI {

    const val MOONSHINE_EMBEDDING_MODEL_ARCH_GEMMA_300M = 0
    const val MOONSHINE_ERROR_BUSY = -4
    const val MOONSHINE_ERROR_INVALID_ARGUMENT = -3
    const val MOONSHINE_ERROR_INVALID_HANDLE = -2
    const val MOONSHINE_ERROR_NONE = 0
    const val MOONSHINE_ERROR_UNKNOWN = -1
    const val MOONSHINE_FLAG_FORCE_UPDATE = 1
    const val MOONSHINE_FLAG_SPELLING_MODE = 2
    const val MOONSHINE_HEADER_VERSION = 30000
    const val MOONSHINE_MODEL_ARCH_BASE = 1
    const val MOONSHINE_MODEL_ARCH_BASE_STREAMING = 3
    const val MOONSHINE_MODEL_ARCH_MEDIUM_STREAMING = 5
    const val MOONSHINE_MODEL_ARCH_SMALL_STREAMING = 4
    const val MOONSHINE_MODEL_ARCH_TINY = 0
    const val MOONSHINE_MODEL_ARCH_TINY_STREAMING = 2

    @Volatile
    var isLibraryLoaded: Boolean = false
        private set

    @JvmStatic
    external fun moonshineAddAudioToStream(
        handle: Int,
        streamHandle: Int,
        audio: FloatArray,
        offset: Int,
        length: Int,
    ): Int

    @JvmStatic
    external fun moonshineCalculateEmbedding(handle: Int, text: String): FloatArray

    @JvmStatic
    external fun moonshineCalculateEmbeddingDistance(
        handle: Int,
        embedding1: FloatArray,
        embedding2: FloatArray,
    ): Float

    @JvmStatic
    external fun moonshineCreateEmbeddingModel(
        path: String,
        arch: Int,
        config: String,
    ): Int

    @JvmStatic
    external fun moonshineCreateGraphemeToPhonemizerFromFiles(
        path: String,
        files: Array<String>,
        options: Array<TranscriberOption>,
    ): Int

    @JvmStatic
    external fun moonshineCreateGraphemeToPhonemizerFromMemory(
        path: String,
        names: Array<String>,
        data: Array<ByteArray>,
        options: Array<TranscriberOption>,
    ): Int

    @JvmStatic
    external fun moonshineCreateStream(handle: Int, streamHandle: Int): Int

    @JvmStatic
    external fun moonshineCreateTtsSynthesizerFromFiles(
        path: String,
        files: Array<String>,
        options: Array<TranscriberOption>,
    ): Int

    @JvmStatic
    external fun moonshineCreateTtsSynthesizerFromMemory(
        path: String,
        names: Array<String>,
        data: Array<ByteArray>,
        options: Array<TranscriberOption>,
    ): Int

    @JvmStatic
    external fun moonshineErrorToString(error: Int): String

    @JvmStatic
    external fun moonshineExtractSpeechClip(
        audio: FloatArray,
        sampleRate: Int,
        offset: Int,
        startTime: Float,
        endTime: Float,
    ): SpeechClip

    @JvmStatic
    external fun moonshineFreeEmbeddingModel(handle: Int)

    @JvmStatic
    external fun moonshineFreeGraphemeToPhonemizer(handle: Int)

    @JvmStatic
    external fun moonshineFreeStream(handle: Int, streamHandle: Int): Int

    @JvmStatic
    external fun moonshineFreeTranscriber(handle: Int)

    @JvmStatic
    external fun moonshineFreeTtsSynthesizer(handle: Int)

    @JvmStatic
    external fun moonshineGetDiarizationDependencies(): String

    @JvmStatic
    external fun moonshineGetEmbeddingDependencies(
        path: String,
        options: Array<TranscriberOption>,
    ): String

    @JvmStatic
    external fun moonshineGetG2pDependencies(
        path: String,
        options: Array<TranscriberOption>,
    ): String

    @JvmStatic
    external fun moonshineGetSttDependencies(
        path: String,
        options: Array<TranscriberOption>,
    ): String

    @JvmStatic
    external fun moonshineGetTtsDependencies(
        path: String,
        options: Array<TranscriberOption>,
    ): String

    @JvmStatic
    external fun moonshineGetTtsVoices(
        path: String,
        options: Array<TranscriberOption>,
    ): String

    @JvmStatic
    external fun moonshineGetVersion(): Int

    @JvmStatic
    external fun moonshineLoadTranscriberFromFiles(
        path: String,
        arch: Int,
        args: Array<Any>,
    ): Int

    @JvmStatic
    external fun moonshineLoadTranscriberFromMemory(
        data1: ByteArray,
        data2: ByteArray,
        data3: ByteArray,
        data4: ByteArray,
        arch: Int,
        args: Array<Any>,
    ): Int

    @JvmStatic
    external fun moonshineLoadTranscriberFromMemoryFiles(
        names: Array<String>,
        data: Array<ByteArray>,
        arch: Int,
        args: Array<Any>,
    ): Int

    @JvmStatic
    external fun moonshinePhonemesToSpeech(
        handle: Int,
        phonemes: String,
        options: Array<TranscriberOption>,
    ): TtsSynthesisResult

    @JvmStatic
    external fun moonshineStartStream(handle: Int, streamHandle: Int): Int

    @JvmStatic
    external fun moonshineStopStream(handle: Int, streamHandle: Int): Int

    @JvmStatic
    external fun moonshineTextToPhonemes(
        handle: Int,
        text: String,
        options: Array<TranscriberOption>,
    ): String

    @JvmStatic
    external fun moonshineTextToSpeech(
        handle: Int,
        text: String,
        options: Array<TranscriberOption>,
    ): TtsSynthesisResult

    @JvmStatic
    external fun moonshineTranscribeStream(
        handle: Int,
        streamHandle: Int,
        flags: Int,
    ): Transcript

    @JvmStatic
    external fun moonshineTranscribeWithoutStreaming(
        handle: Int,
        audio: FloatArray,
        sampleRate: Int,
        flags: Int,
    ): Transcript

    @JvmStatic
    external fun moonshineTranscriberSetContext(handle: Int, context: String, flags: Int): Int

    @JvmStatic
    external fun moonshineTranscriberSetKeyterms(handle: Int, keyterms: String): Int

    @JvmStatic
    external fun moonshineTranscriptToString(transcript: Transcript): String

    @JvmStatic
    external fun moonshineTtsCancel(handle: Int): Int

    @JvmStatic
    external fun moonshineTtsEndInput(handle: Int): Int

    @JvmStatic
    external fun moonshineTtsFlush(handle: Int): Int

    @JvmStatic
    external fun moonshineTtsIsStreaming(handle: Int): Int

    @JvmStatic
    external fun moonshineTtsNextChunk(handle: Int): TtsChunk

    @JvmStatic
    external fun moonshineTtsPushText(handle: Int, text: String): Int

    @JvmStatic
    external fun moonshineTtsSplitUtterances(
        text: String,
        config: String,
        options: Array<TranscriberOption>,
    ): String

    @JvmStatic
    fun ensureLibraryLoaded() {
        if (isLibraryLoaded) {
            return
        }
        try {
            System.loadLibrary("moonshine-jni")
            isLibraryLoaded = true
        } catch (e: UnsatisfiedLinkError) {
            throw RuntimeException("Failed to load moonshine-jni library", e)
        }
    }
}
