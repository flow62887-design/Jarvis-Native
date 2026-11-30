package com.jarvisvoice.app.offline

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pure JVM tests for the defect-5 readiness check ([OfflineReadiness]).
 * No Android APIs are involved: the file-existence answers are supplied
 * by a lambda, exactly as the production caller does.
 */
class OfflineReadinessTest {

    @Test
    fun allFilesPresent_isReady() {
        val result = OfflineReadiness.check { true }
        assertEquals(OfflineReadiness.ReadinessResult.Ready, result)
    }

    @Test
    fun oneFileMissing_listsExactlyThatFile() {
        val missing = "moonshine-ar/decoder_kv.ort"
        val result = OfflineReadiness.check { it != missing }
        assertTrue(result is OfflineReadiness.ReadinessResult.Missing)
        val files = (result as OfflineReadiness.ReadinessResult.Missing).files
        assertEquals(listOf(missing), files)
    }

    @Test
    fun allFilesMissing_listsAllEightInOrder() {
        val result = OfflineReadiness.check { false }
        assertTrue(result is OfflineReadiness.ReadinessResult.Missing)
        val files = (result as OfflineReadiness.ReadinessResult.Missing).files
        assertEquals(OfflineReadiness.REQUIRED_MODEL_FILES, files)
        assertEquals(8, files.size)
    }

    @Test
    fun requiredFiles_matchBundledAssets() {
        // The eight files the transcriber needs — keep in sync with
        // app/src/main/assets/moonshine-ar/.
        assertEquals(
            listOf(
                "moonshine-ar/encoder.ort",
                "moonshine-ar/decoder_kv.ort",
                "moonshine-ar/cross_kv.ort",
                "moonshine-ar/frontend.model.ort",
                "moonshine-ar/frontend.weights.ort",
                "moonshine-ar/adapter.ort",
                "moonshine-ar/tokenizer.bin",
                "moonshine-ar/streaming_config.json"
            ),
            OfflineReadiness.REQUIRED_MODEL_FILES
        )
    }
}
