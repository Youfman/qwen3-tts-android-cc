
package com.qwen.tts.android.data

import android.content.Context
import android.media.AudioFormat
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.Uri
import java.io.File
import java.io.FileOutputStream
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.floor

data class ImportedAudio(
    val file: File,
    val durationMillis: Long
)

private data class DecodedAudio(
    val samples: ArrayList<Float>,
    val sampleRate: Int,
    val channels: Int
)

object AudioImporter {

    private const val TARGET_SAMPLE_RATE = 24000

    fun importAudio(
        context: Context,
        uri: Uri,
        outputFile: File
    ): ImportedAudio {

        val decoded = if (isWavFile(context, uri)) {
            decodeWav(context, uri)
        } else {
            decodeCompressed(context, uri)
        }

        require(decoded.samples.isNotEmpty()) {
            "Le fichier audio est vide ou illisible."
        }

        require(decoded.sampleRate > 0 && decoded.channels > 0) {
            "Informations audio invalides."
        }

        // Conversion en mono.
        val mono = ArrayList<Float>()
        var index = 0

        while (index + decoded.channels <= decoded.samples.size) {
            var sum = 0f

            for (c in 0 until decoded.channels) {
                sum += decoded.samples[index + c]
            }

            mono.add(sum / decoded.channels)
            index += decoded.channels
        }

        require(mono.isNotEmpty()) {
            "Impossible de convertir l'audio."
        }

        // Rééchantillonnage en 24 kHz.
        val outputCount = floor(
            mono.size.toDouble() *
                TARGET_SAMPLE_RATE / decoded.sampleRate
        ).toInt()

        require(outputCount > 0) {
            "Durée audio insuffisante."
        }

        val resampled = FloatArray(outputCount)

        for (i in 0 until outputCount) {
            val position =
                i.toDouble() * decoded.sampleRate / TARGET_SAMPLE_RATE

            val left = position.toInt().coerceIn(0, mono.lastIndex)
            val right = (left + 1).coerceAtMost(mono.lastIndex)
            val fraction = (position - left).toFloat()

            resampled[i] = (
                mono[left] * (1f - fraction) +
                    mono[right] * fraction
                ).coerceIn(-1f, 1f)
        }

        writeWav(outputFile, resampled)

        val duration =
            outputCount * 1000L / TARGET_SAMPLE_RATE

        return ImportedAudio(outputFile, duration)
    }

    private fun isWavFile(
        context: Context,
        uri: Uri
    ): Boolean {
        return try {
            context.contentResolver.openInputStream(uri)?.use { input ->
                val header = ByteArray(12)
                if (input.read(header) != 12) {
                    false
                } else {
                    String(header, 0, 4, Charsets.US_ASCII) == "RIFF" &&
                        String(header, 8, 4, Charsets.US_ASCII) == "WAVE"
                }
            } ?: false
        } catch (_: Exception) {
            false
        }
    }

    // Lecture directe des WAV PCM et IEEE Float.
    private fun decodeWav(
        context: Context,
        uri: Uri
    ): DecodedAudio {

        val tempFile = File(
            context.cacheDir,
            "audio_import_${System.currentTimeMillis()}.wav"
        )

        try {
            context.contentResolver.openInputStream(uri).use { input ->
                requireNotNull(input) {
                    "Impossible d'ouvrir le fichier WAV."
                }

                FileOutputStream(tempFile).use { output ->
                    input.copyTo(output)
                }
            }

            RandomAccessFile(tempFile, "r").use { file ->

                require(file.length() >= 44) {
                    "Fichier WAV invalide."
                }

                file.seek(12)

                var formatCode = -1
                var channels = 0
                var sampleRate = 0
                var bitsPerSample = 0
                var blockAlign = 0
                var dataOffset = -1L
                var dataSize = 0L

                while (file.filePointer + 8 <= file.length()) {

                    val chunkId = readFourCC(file)
                    val chunkSize = readUInt32(file)
                    val chunkStart = file.filePointer

                    require(chunkSize <= file.length() - chunkStart) {
                        "Structure WAV invalide."
                    }

                    when (chunkId) {
                        "fmt " -> {
                            require(chunkSize >= 16) {
                                "En-tête WAV invalide."
                            }

                            formatCode = readUInt16(file)
                            channels = readUInt16(file)
                            sampleRate = readUInt32(file).toInt()

                            readUInt32(file) // Byte rate

                            blockAlign = readUInt16(file)
                            bitsPerSample = readUInt16(file)
                        }

                        "data" -> {
                            dataOffset = chunkStart
                            dataSize = chunkSize
                        }
                    }

                    file.seek(
                        chunkStart + chunkSize + (chunkSize % 2)
                    )

                    if (formatCode != -1 && dataOffset >= 0) {
                        break
                    }
                }

                require(formatCode == 1 || formatCode == 3) {
                    "WAV non pris en charge : seuls PCM et IEEE Float sont acceptés."
                }

                require(channels > 0 && sampleRate > 0) {
                    "Informations WAV invalides."
                }

                require(bitsPerSample in listOf(8, 16, 24, 32)) {
                    "Profondeur audio WAV non prise en charge."
                }

                require(formatCode != 3 || bitsPerSample == 32) {
                    "Le WAV Float doit être en 32 bits."
                }

                val bytesPerSample = bitsPerSample / 8

                require(blockAlign >= channels * bytesPerSample) {
                    "Structure WAV incorrecte."
                }

                require(dataOffset >= 0 && dataSize > 0) {
                    "Données audio WAV introuvables."
                }

                val frameCount = dataSize / blockAlign

                require(frameCount > 0 && frameCount <= Int.MAX_VALUE) {
                    "Durée audio WAV invalide."
                }

                val samples = ArrayList<Float>(
                    (frameCount * channels).toInt()
                )

                val frame = ByteArray(blockAlign)

                file.seek(dataOffset)

                repeat(frameCount.toInt()) {

                    file.readFully(frame)

                    for (channel in 0 until channels) {

                        val offset = channel * bytesPerSample

                        val sample = when {
                            formatCode == 3 -> {
                                val bits = ByteBuffer.wrap(
                                    frame, offset, 4
                                ).order(ByteOrder.LITTLE_ENDIAN).int

                                java.lang.Float.intBitsToFloat(bits)
                                    .takeIf { it.isFinite() } ?: 0f
                            }

                            bitsPerSample == 8 -> {
                                ((frame[offset].toInt() and 0xff) - 128) / 128f
                            }

                            bitsPerSample == 16 -> {
                                val value =
                                    (frame[offset].toInt() and 0xff) or
                                        (frame[offset + 1].toInt() shl 8)

                                value.toShort() / 32768f
                            }

                            bitsPerSample == 24 -> {
                                var value =
                                    (frame[offset].toInt() and 0xff) or
                                        ((frame[offset + 1].toInt() and 0xff) shl 8) or
                                        ((frame[offset + 2].toInt() and 0xff) shl 16)

                                if ((value and 0x800000) != 0) {
                                    value = value or -0x1000000
                                }

                                value / 8388608f
                            }

                            else -> {
                                val value = ByteBuffer.wrap(
                                    frame, offset, 4
                                ).order(ByteOrder.LITTLE_ENDIAN).int

                                value / 2147483648f
                            }
                        }

                        samples.add(sample.coerceIn(-1f, 1f))
                    }
                }

                return DecodedAudio(samples, sampleRate, channels)
            }

        } finally {
            tempFile.delete()
        }
    }

    private fun readFourCC(file: RandomAccessFile): String {
        val bytes = ByteArray(4)
        file.readFully(bytes)
        return String(bytes, Charsets.US_ASCII)
    }

    private fun readUInt16(file: RandomAccessFile): Int {
        val a = file.read()
        val b = file.read()

        require(a >= 0 && b >= 0) {
            "Fichier WAV incomplet."
        }

        return a or (b shl 8)
    }

    private fun readUInt32(file: RandomAccessFile): Long {
        val a = file.read()
        val b = file.read()
        val c = file.read()
        val d = file.read()

        require(a >= 0 && b >= 0 && c >= 0 && d >= 0) {
            "Fichier WAV incomplet."
        }

        return (a.toLong()) or
            (b.toLong() shl 8) or
            (c.toLong() shl 16) or
            (d.toLong() shl 24)
    }

    // Décodage des formats MP3 et M4A avec MediaCodec.
    private fun decodeCompressed(
        context: Context,
        uri: Uri
    ): DecodedAudio {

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
                        val inputBuffer = codec.getInputBuffer(inputIndex)
                            ?: error("Buffer audio indisponible.")

                        inputBuffer.clear()

                        val size = extractor.readSampleData(inputBuffer, 0)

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

                        if (format.containsKey(MediaFormat.KEY_PCM_ENCODING)) {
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

                            val buffer = codec.getOutputBuffer(outputIndex)

                            if (buffer != null && info.size > 0) {

                                buffer.position(info.offset)
                                buffer.limit(info.offset + info.size)

                                buffer.order(ByteOrder.LITTLE_ENDIAN)

                                when (pcmEncoding) {

                                    AudioFormat.ENCODING_PCM_FLOAT -> {
                                        while (buffer.remaining() >= 4) {
                                            samples.add(
                                                buffer.float.coerceIn(-1f, 1f)
                                            )
                                        }
                                    }

                                    AudioFormat.ENCODING_PCM_16BIT -> {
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

                            if (
                                info.flags and
                                    MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0
                            ) {
                                outputEnded = true
                            }

                            codec.releaseOutputBuffer(outputIndex, false)
                        }
                    }
                }
            }

            return DecodedAudio(samples, sampleRate, channels)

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
