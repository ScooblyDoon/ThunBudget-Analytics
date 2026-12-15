package ru.scooblydoon.thunbudget

import com.k2fsa.sherpa.onnx.FeatureConfig
import com.k2fsa.sherpa.onnx.OfflineModelConfig
import com.k2fsa.sherpa.onnx.OfflineRecognizer
import com.k2fsa.sherpa.onnx.OfflineRecognizerConfig
import com.k2fsa.sherpa.onnx.OfflineTransducerModelConfig
import java.io.Closeable
import java.io.File

/**
 * Files required by the compact Russian Zipformer INT8 transducer model.
 *
 * The model is deliberately stored outside APK assets: users install it
 * explicitly, and recognition itself has no network dependency.
 */
internal data class SherpaRussianModelFiles(
    val encoder: File,
    val decoder: File,
    val joiner: File,
    val tokens: File
) {
    companion object {
        const val ENCODER_FILE = "encoder.int8.onnx"
        const val DECODER_FILE = "decoder.int8.onnx"
        const val JOINER_FILE = "joiner.int8.onnx"
        const val TOKENS_FILE = "tokens.txt"

        fun fromDirectory(directory: File): SherpaRussianModelFiles? {
            if (!directory.isDirectory) return null
            val files = SherpaRussianModelFiles(
                encoder = File(directory, ENCODER_FILE),
                decoder = File(directory, DECODER_FILE),
                joiner = File(directory, JOINER_FILE),
                tokens = File(directory, TOKENS_FILE)
            )
            return files.takeIf {
                listOf(it.encoder, it.decoder, it.joiner, it.tokens).all { file ->
                    file.isFile && file.length() > 0L
                }
            }
        }
    }
}

/**
 * File-backed offline recognizer adapter for Android API 26+.
 *
 * Call from a background dispatcher; model creation and decoding are CPU-heavy.
 * Input must be mono 16 kHz float PCM normalized to [-1.0, 1.0].
 */
internal class SherpaOfflineRussianTranscriber(
    modelFiles: SherpaRussianModelFiles,
    numThreads: Int = 2
) : Closeable {
    private val recognizer: OfflineRecognizer

    init {
        require(numThreads in 1..4) { "Число потоков должно быть от 1 до 4." }
        require(
            listOf(modelFiles.encoder, modelFiles.decoder, modelFiles.joiner, modelFiles.tokens)
                .all { it.isFile && it.length() > 0L }
        ) {
            "Файлы русской офлайн-модели отсутствуют или повреждены."
        }

        recognizer = OfflineRecognizer(
            config = OfflineRecognizerConfig(
                featConfig = FeatureConfig(sampleRate = 16_000, featureDim = 80),
                modelConfig = OfflineModelConfig(
                    transducer = OfflineTransducerModelConfig(
                        encoder = modelFiles.encoder.absolutePath,
                        decoder = modelFiles.decoder.absolutePath,
                        joiner = modelFiles.joiner.absolutePath
                    ),
                    tokens = modelFiles.tokens.absolutePath,
                    numThreads = numThreads,
                    provider = "cpu"
                )
            )
        )
    }

    fun transcribe(samples: FloatArray, sampleRate: Int = 16_000): String {
        require(samples.isNotEmpty()) { "Для распознавания передан пустой аудиобуфер." }
        require(sampleRate == 16_000) { "Офлайн-модель ожидает моно PCM с частотой 16 кГц." }

        val stream = recognizer.createStream()
        return try {
            stream.acceptWaveform(samples, sampleRate)
            recognizer.decode(stream)
            recognizer.getResult(stream).text.trim()
        } finally {
            stream.release()
        }
    }

    override fun close() {
        recognizer.release()
    }
}
