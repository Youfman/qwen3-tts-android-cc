
package com.qwen.tts.android.data

import android.content.Context
import android.media.AudioFormat
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.Uri
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.nio.ByteOrder
import kotlin.math.floor

data class ImportedAudio(
    val file: File,
    val durationMillis: Long
)

object AudioImporter {

    private const val TARGET_SAMPLE_RATE = 24000

    fun importAudio(
        context: Context,
        uri: Uri,
        outputFile: File
    ): ImportedAudio {

        val extractor = MediaExtractor()
        var codec: MediaCodec? = null

        try {
            extractor.setDataSource(context, uri, null)

            var trackIndex = -1
            var inputFormat: MediaFormat? = null

            for (i in 0 until extractor.trackCount) {
                val format = extractor.getTrackFormat(i)
                val mime = format.getString(MediaFormat.KEY_MIME)

                if (mime?.startsWith("audio/") == true) {
                    trackIndex = i
                    inputFormat = format
                    break
                }
            }

            require(trackIndex >= 0 && inputFormat != null) {
                "Aucune piste audio trouvée."
            }

            extractor.selectTrack(trackIndex)

            val mime = inputFormat.getString(MediaFormat.KEY_MIME)
                ?: error("Format audio inconnu.")

            codec = MediaCodec.createDecoderByType(mime)
            codec.configure(inputFormat, null, null, 0)
            codec.start()

            val samples = ArrayList<Float>()
            val info = MediaCodec.BufferInfo()

            var inputEnded = false
            var outputEnded = false

            var sampleRate = inputFormat.getInteger(
                MediaFormat.KEY_SAMPLE_RATE
            )

            var channels = inputFormat.getInteger(
                MediaFormat.KEY_CHANNEL_COUNT
            )

            var pcmEncoding = AudioFormat.ENCODING_PCM_16BIT

            while (!outputEnded) {

                if (!inputEnded) {
                    val inputIndex = codec.dequeueInputBuffer(10000)

                    if (inputIndex >= 0) {
                        val inputBuffer =
                            codec.getInputBuffer(inputIndex)
                                ?: error("Buffer audio indisponible.")

                        val size = extractor.readSampleData(
                            inputBuffer, 0
                        )

                        if (size < 0) {
                            codec.queueInputBuffer(
                                inputIndex,
                                0,
                                0,
                                0,
                                MediaCodec.BUFFER_FLAG_END_OF_STREAM
                            )
                            inputEnded = true
                        } else {
                            codec.queueInputBuffer(
                                inputIndex,
                                0,
                                size,
                                extractor.sampleTime,
                                0
                            )
                            extractor.advance()
                        }
                    }
                }

                when (val outputIndex =
                    codec.dequeueOutputBuffer(info, 10000)) {

                    MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                        val format = codec.outputFormat

                        sampleRate = format.getInteger(
                            MediaFormat.KEY_SAMPLE_RATE
                        )

                        channels = format.getInteger(
                            MediaFormat.KEY_CHANNEL_COUNT
                        )

                        if (format.containsKey(
                                MediaFormat.KEY_PCM_ENCODING
                            )
                        ) {
                            pcmEncoding = format.getInteger(
                                MediaFormat.KEY_PCM_ENCODING
                            )
                        }
                    }

                    MediaCodec.INFO_TRY_AGAIN_LATER -> {
                        // Attendre les prochaines données.
                    }

                    else -> {
                        if (outputIndex >= 0) {
                            val buffer =
                                codec.getOutputBuffer(outputIndex)

                            if (buffer != null && info.size > 0) {
                                buffer.position(info.offset)
                                buffer.limit(info.offset + info.size)

                                when (pcmEncoding) {
                                    AudioFormat.ENCODING_PCM_FLOAT -> {
                                        buffer.order(
                                            ByteOrder.nativeOrder()
                                        )

                                        while (buffer.remaining() >= 4) {
                                            samples.add(
                                                buffer.float.coerceIn(
                                                    -1f, 1f
                                                )
                                            )
                                        }
                                    }

                                    AudioFormat.ENCODING_PCM_16BIT -> {
                                        buffer.order(
                                            ByteOrder.LITTLE_ENDIAN
                                        )

                                        while (buffer.remaining() >= 2) {
                                            samples.add(
                                                buffer.short / 32768f
                                            )
                                        }
                                    }

                                    else -> error(
                                        "Encodage audio non pris en charge."
                                    )
                                }
                            }

                            if (info.flags and
                                MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0
                            ) {
                                outputEnded = true
                            }

                            codec.releaseOutputBuffer(
                                outputIndex, false
                            )
                        }
                    }
                }
            }

            require(samples.isNotEmpty()) {
                "Le fichier audio est vide ou illisible."
            }

            require(sampleRate > 0 && channels > 0) {
                "Informations audio invalides."
            }

            // Conversion en mono.
            val mono = ArrayList<Float>()
            var index = 0

            while (index + channels <= samples.size) {
                var sum = 0f

                for (c in 0 until channels) {
                    sum += samples[index + c]
                }

                mono.add(sum / channels)
                index += channels
            }

            require(mono.isNotEmpty()) {
                "Impossible de convertir l'audio."
            }

            // Rééchantillonnage en 24 kHz.
            val outputCount = floor(
                mono.size.toDouble() *
                    TARGET_SAMPLE_RATE / sampleRate
            ).toInt()

            require(outputCount > 0) {
                "Durée audio insuffisante."
            }

            val resampled = FloatArray(outputCount)

            for (i in 0 until outputCount) {
                val position =
                    i.toDouble() * sampleRate / TARGET_SAMPLE_RATE

                val left = position.toInt().coerceIn(
                    0, mono.lastIndex
                )

                val right = (left + 1).coerceAtMost(
                    mono.lastIndex
                )

                val fraction = (position - left).toFloat()

                resampled[i] =
                    (mono[left] * (1f - fraction) +
                        mono[right] * fraction).coerceIn(-1f, 1f)
            }

            writeWav(outputFile, resampled)

            val duration =
                outputCount * 1000L / TARGET_SAMPLE_RATE

            return ImportedAudio(outputFile, duration)

        } finally {
            runCatching { codec?.stop() }
            runCatching { codec?.release() }
            runCatching { extractor.release() }
        }
    }

    private fun writeWav(
        file: File,
        samples: FloatArray
    ) {
        file.parentFile?.mkdirs()

        FileOutputStream(file).use { output ->
            val dataSize = samples.size * 2

            fun writeInt(value: Int) {
                output.write(value and 0xff)
                output.write((value shr 8) and 0xff)
                output.write((value shr 16) and 0xff)
                output.write((value shr 24) and 0xff)
            }

            fun writeShort(value: Int) {
                output.write(value and 0xff)
                output.write((value shr 8) and 0xff)
            }

            output.write("RIFF".toByteArray())
            writeInt(36 + dataSize)
            output.write("WAVE".toByteArray())
            output.write("fmt ".toByteArray())
            writeInt(16)
            writeShort(1)
            writeShort(1)
            writeInt(TARGET_SAMPLE_RATE)
            writeInt(TARGET_SAMPLE_RATE * 2)
            writeShort(2)
            writeShort(16)
            output.write("data".toByteArray())
            writeInt(dataSize)

            for (sample in samples) {
                val value = (sample * 32767f).toInt()
                writeShort(value)
            }
        }
    }
}