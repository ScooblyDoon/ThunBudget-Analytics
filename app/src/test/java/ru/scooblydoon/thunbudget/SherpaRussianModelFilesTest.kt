package ru.scooblydoon.thunbudget

import java.io.File
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertEquals
import org.junit.Test

class SherpaRussianModelFilesTest {
    @Test
    fun modelIsNotConsideredInstalledWhenDirectoryIsMissing() {
        val missing = File(System.getProperty("java.io.tmpdir"), "thunbudget-model-does-not-exist")
        assertNull(SherpaRussianModelFiles.fromDirectory(missing))
    }

    @Test
    fun modelIsNotConsideredInstalledWhenOneFileIsMissing() {
        val directory = createTempDir(prefix = "thunbudget-sherpa-incomplete-")
        try {
            listOf(
                SherpaRussianModelFiles.ENCODER_FILE,
                SherpaRussianModelFiles.DECODER_FILE,
                SherpaRussianModelFiles.JOINER_FILE
            ).forEach { File(directory, it).writeBytes(byteArrayOf(1, 2, 3)) }

            assertNull(SherpaRussianModelFiles.fromDirectory(directory))
        } finally {
            directory.deleteRecursively()
        }
    }

    @Test
    fun completeNonEmptyModelFilesAreResolvedByExpectedNames() {
        val directory = createTempDir(prefix = "thunbudget-sherpa-complete-")
        try {
            val names = listOf(
                SherpaRussianModelFiles.ENCODER_FILE,
                SherpaRussianModelFiles.DECODER_FILE,
                SherpaRussianModelFiles.JOINER_FILE,
                SherpaRussianModelFiles.TOKENS_FILE
            )
            names.forEach { File(directory, it).writeBytes(byteArrayOf(1, 2, 3)) }

            val files = SherpaRussianModelFiles.fromDirectory(directory)
            assertNotNull(files)
            assertEquals(names[0], files!!.encoder.name)
            assertEquals(names[1], files.decoder.name)
            assertEquals(names[2], files.joiner.name)
            assertEquals(names[3], files.tokens.name)
        } finally {
            directory.deleteRecursively()
        }
    }

    @Test
    fun zeroByteModelFilesAreRejected() {
        val directory = createTempDir(prefix = "thunbudget-sherpa-zero-")
        try {
            listOf(
                SherpaRussianModelFiles.ENCODER_FILE,
                SherpaRussianModelFiles.DECODER_FILE,
                SherpaRussianModelFiles.JOINER_FILE,
                SherpaRussianModelFiles.TOKENS_FILE
            ).forEach { File(directory, it).writeBytes(byteArrayOf()) }

            assertNull(SherpaRussianModelFiles.fromDirectory(directory))
        } finally {
            directory.deleteRecursively()
        }
    }
}
