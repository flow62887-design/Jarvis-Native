package com.jarvisvoice.app.voice

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pure JVM tests for the defect-24 offline Jarvis voice
 * ([JarvisTts] + its pure helpers in `voice/JarvisTts.kt`).
 *
 * No Android APIs and no native calls are involved: the chunker, the PCM
 * assembler, the readiness check and the engine state machine are all
 * pure Kotlin, exactly as the production code uses them. The JNI-backed
 * synthesis/playback path itself can only be verified on a device (and
 * only once a TTS model bundle exists — see the `JarvisTts` KDoc).
 */
class JarvisTtsTest {

    // ---- TtsTextChunker -------------------------------------------------

    @Test
    fun blankText_yieldsNoChunks() {
        assertTrue(TtsTextChunker.split("").isEmpty())
        assertTrue(TtsTextChunker.split("   \n  ").isEmpty())
    }

    @Test
    fun shortText_isSingleChunk() {
        assertEquals(listOf("أهلاً بك"), TtsTextChunker.split("أهلاً بك"))
    }

    @Test
    fun shortSentences_packIntoOneChunk() {
        val text = "أهلاً بك. كيف حالك؟ أنا جارفيس."
        assertEquals(listOf(text), TtsTextChunker.split(text, maxChars = 200))
    }

    @Test
    fun longText_splitsAtSentenceBoundaries_noChunkExceedsMax() {
        val sentence = "أهلاً بك في عالم جارفيس الذكي."
        val text = (1..10).joinToString(" ") { sentence }
        val chunks = TtsTextChunker.split(text, maxChars = 60)
        assertTrue(chunks.size > 1)
        assertTrue(chunks.all { it.length <= 60 })
        // Order preserved: rejoining reproduces the original text.
        assertEquals(normalize(text), normalize(chunks.joinToString(" ")))
    }

    @Test
    fun arabicQuestionMark_isSentenceBoundary() {
        val first = "إزيك يا بوب عامل إيه النهاردة؟"
        val second = "أنا جاهز أساعدك في أي حاجة."
        val chunks = TtsTextChunker.split("$first $second", maxChars = 50)
        assertEquals(2, chunks.size)
        assertTrue(chunks[0].endsWith("؟"))
        assertEquals(first, chunks[0])
        assertEquals(second, chunks[1])
    }

    @Test
    fun newline_isSentenceBoundary() {
        val chunks = TtsTextChunker.split(
            "السطر الأول هنا للتجربة الطويلة.\nالسطر التاني هنا للتجربة الطويلة.",
            maxChars = 50
        )
        assertEquals(2, chunks.size)
        assertTrue(chunks.none { it.contains('\n') })
    }

    @Test
    fun overlongSentence_hardSplitsAtWordBoundaries() {
        val sentence = (1..60).joinToString(" ") { "كلمة" }
        val chunks = TtsTextChunker.split(sentence, maxChars = 100)
        assertTrue(chunks.size > 1)
        assertTrue(chunks.all { it.length <= 100 })
        assertEquals(normalize(sentence), normalize(chunks.joinToString(" ")))
    }

    @Test
    fun veryLongText_isCappedAtMaxChunks() {
        val text = (1..200).joinToString(" ") { "أهلاً بك في عالم جارفيس الذكي." }
        val chunks = TtsTextChunker.split(text, maxChars = 200, maxChunks = 20)
        assertTrue(chunks.isNotEmpty())
        assertTrue(chunks.size <= 20)
        assertTrue(chunks.all { it.length <= 200 })
    }

    @Test
    fun chunking_neverEmitsBlankChunks() {
        val text = "أهلاً.   كيف حالك؟   \n  تمام!"
        val chunks = TtsTextChunker.split(text, maxChars = 200)
        assertTrue(chunks.all { it.isNotBlank() })
    }

    // ---- PcmChunkAssembler ----------------------------------------------

    @Test
    fun assemble_preservesChunkOrder() {
        val assembled = PcmChunkAssembler.assemble(
            listOf(
                PcmChunk(16_000, floatArrayOf(0.1f, 0.2f)),
                PcmChunk(16_000, floatArrayOf(0.3f)),
                PcmChunk(16_000, floatArrayOf(0.4f, 0.5f, 0.6f))
            )
        )
        assertNotNull(assembled)
        assertEquals(
            listOf(0.1f, 0.2f, 0.3f, 0.4f, 0.5f, 0.6f),
            assembled!!.toList()
        )
    }

    @Test
    fun assemble_mismatchedSampleRates_returnsNull() {
        assertNull(
            PcmChunkAssembler.assemble(
                listOf(
                    PcmChunk(16_000, floatArrayOf(0.1f)),
                    PcmChunk(24_000, floatArrayOf(0.2f))
                )
            )
        )
    }

    @Test
    fun assemble_emptyList_returnsNull() {
        assertNull(PcmChunkAssembler.assemble(emptyList()))
    }

    @Test
    fun assemble_allEmptyChunks_returnsNull() {
        assertNull(
            PcmChunkAssembler.assemble(
                listOf(PcmChunk(16_000, floatArrayOf()), PcmChunk(16_000, floatArrayOf()))
            )
        )
    }

    @Test
    fun assemble_invalidSampleRate_returnsNull() {
        assertNull(
            PcmChunkAssembler.assemble(listOf(PcmChunk(0, floatArrayOf(0.1f))))
        )
    }

    @Test
    fun toPcm16_convertsAndClamps() {
        val pcm = PcmChunkAssembler.toPcm16(
            floatArrayOf(0.0f, 0.5f, -0.5f, 1.0f, -1.0f, 1.5f, -2.0f)
        )
        // NOTE: pcm.toList() is List<Short> — the expected list must be Shorts
        // too; comparing List<Int> to List<Short> always fails (Integer !=
        // Short as objects) even when every value matches.
        assertEquals(listOf<Short>(0, 16383, -16383, 32767, -32767, 32767, -32768), pcm.toList())
    }

    // ---- JarvisTtsStateMachine ------------------------------------------

    @Test
    fun initialState_isSystemAndUnavailable() {
        val machine = JarvisTtsStateMachine()
        assertEquals(JarvisTtsStateMachine.State.UNINITIALIZED, machine.state)
        assertFalse(machine.isMoonshineAvailable)
        assertEquals(TtsEngine.SYSTEM, machine.engine)
    }

    @Test
    fun initSuccess_afterPrepare_movesToMoonshine() {
        val machine = JarvisTtsStateMachine()
        machine.onPrepareStarted()
        assertEquals(JarvisTtsStateMachine.State.INITIALIZING, machine.state)
        machine.onInitSucceeded()
        assertEquals(JarvisTtsStateMachine.State.MOONSHINE_READY, machine.state)
        assertTrue(machine.isMoonshineAvailable)
        assertEquals(TtsEngine.MOONSHINE, machine.engine)
    }

    @Test
    fun modelMissing_fallsBackToSystem() {
        val machine = JarvisTtsStateMachine()
        machine.onPrepareStarted()
        machine.onModelMissing()
        assertEquals(JarvisTtsStateMachine.State.SYSTEM_FALLBACK, machine.state)
        assertFalse(machine.isMoonshineAvailable)
        assertEquals(TtsEngine.SYSTEM, machine.engine)
    }

    @Test
    fun initFailed_fallsBackToSystem() {
        val machine = JarvisTtsStateMachine()
        machine.onPrepareStarted()
        machine.onInitFailed()
        assertEquals(JarvisTtsStateMachine.State.SYSTEM_FALLBACK, machine.state)
        assertFalse(machine.isMoonshineAvailable)
    }

    @Test
    fun synthesisFailed_afterReady_demotesToSystem() {
        val machine = JarvisTtsStateMachine()
        machine.onPrepareStarted()
        machine.onInitSucceeded()
        assertTrue(machine.isMoonshineAvailable)
        machine.onSynthesisFailed()
        assertEquals(JarvisTtsStateMachine.State.SYSTEM_FALLBACK, machine.state)
        assertFalse(machine.isMoonshineAvailable)
    }

    @Test
    fun closed_afterReady_resetsToUninitialized() {
        val machine = JarvisTtsStateMachine()
        machine.onPrepareStarted()
        machine.onInitSucceeded()
        machine.onClosed()
        assertEquals(JarvisTtsStateMachine.State.UNINITIALIZED, machine.state)
        assertFalse(machine.isMoonshineAvailable)
    }

    @Test
    fun prepareAfterFallback_canSucceedAgain() {
        val machine = JarvisTtsStateMachine()
        machine.onPrepareStarted()
        machine.onInitFailed()
        machine.onPrepareStarted()
        assertEquals(JarvisTtsStateMachine.State.INITIALIZING, machine.state)
        machine.onInitSucceeded()
        assertTrue(machine.isMoonshineAvailable)
    }

    @Test
    fun initSucceeded_withoutPrepare_doesNotBecomeReady() {
        val machine = JarvisTtsStateMachine()
        machine.onInitSucceeded()
        assertEquals(JarvisTtsStateMachine.State.UNINITIALIZED, machine.state)
        assertFalse(machine.isMoonshineAvailable)
    }

    // ---- TtsModelReadiness ----------------------------------------------

    @Test
    fun nullAssets_isMissing() {
        assertEquals(TtsModelReadiness.Result.Missing, TtsModelReadiness.check(null))
    }

    @Test
    fun emptyAssets_isMissing() {
        assertEquals(TtsModelReadiness.Result.Missing, TtsModelReadiness.check(emptyList()))
        assertEquals(
            TtsModelReadiness.Result.Missing,
            TtsModelReadiness.check(listOf("", "   "))
        )
    }

    @Test
    fun nonEmptyAssets_isReadySorted() {
        val result = TtsModelReadiness.check(listOf("model.onnx", "config.json"))
        assertTrue(result is TtsModelReadiness.Result.Ready)
        assertEquals(
            listOf("config.json", "model.onnx"),
            (result as TtsModelReadiness.Result.Ready).files
        )
    }

    private fun normalize(text: String): String =
        text.trim().replace(Regex("\\s+"), " ")
}
