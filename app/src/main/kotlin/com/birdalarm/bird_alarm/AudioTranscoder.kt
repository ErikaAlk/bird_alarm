package com.birdalarm.bird_alarm

import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMuxer
import java.io.File
import java.io.OutputStream
import java.nio.channels.FileChannel
import java.nio.ByteBuffer
import kotlin.math.max
import kotlin.math.min

/** 一个应用进程共用一个实例。首次处理录音时清理上一进程留下的工作文件。 */
internal class AudioWorkspace(cache: File) {
    private val directory = File(cache, "audio-work")
    private val initialized by lazy {
        java.nio.file.Files.createDirectories(directory.toPath())
        java.nio.file.Files.newDirectoryStream(directory.toPath()).use { entries ->
            for (file in entries) {
                if (java.nio.file.Files.isRegularFile(file, java.nio.file.LinkOption.NOFOLLOW_LINKS)) {
                    java.nio.file.Files.deleteIfExists(file)
                }
            }
        }
        directory
    }

    fun directory(): File = initialized.also {
        if (!it.isDirectory) java.nio.file.Files.createDirectories(it.toPath())
    }
}

/** 下载完成后到转码启动之前也可能出错，原始文件始终由下载任务清理。 */
internal inline fun <T> withAudioSource(directory: File, use: (File) -> T): T {
    val source = File.createTempFile("source-", ".mp3", directory)
    try {
        return use(source)
    } finally {
        java.nio.file.Files.deleteIfExists(source.toPath())
    }
}

/**
 * 下载的鸟鸣转成 AAC（m4a）并放大 [gain] 倍：xeno-canto 的录音普遍偏小声，当闹钟不够响。
 * 很耗时，**必须在后台线程调**（Flutter 版曾在主线程转码，下载时整个界面卡死）。
 */
object AudioTranscoder {
    fun transcode(inputPath: String, outputPath: String, gain: Float): String {
        val pcm = File.createTempFile("bird-", ".pcm", File(outputPath).parentFile)
        try {
            val decoded = pcm.outputStream().buffered().use { decodeToPcm(inputPath, gain, it) }
            pcm.inputStream().channel.use { encodeAac(it, decoded.sampleRate, decoded.channelCount, outputPath) }
            return outputPath
        } finally {
            pcm.delete()
        }
    }

    private data class DecodedAudio(
        val sampleRate: Int,
        val channelCount: Int
    )

    private fun decodeToPcm(inputPath: String, gain: Float, output: OutputStream): DecodedAudio {
        val extractor = MediaExtractor()
        try {
            return decode(extractor, inputPath, gain, output)
        } finally {
            extractor.release()
        }
    }

    private fun decode(extractor: MediaExtractor, inputPath: String, gain: Float, output: OutputStream): DecodedAudio {
        extractor.setDataSource(inputPath)
        var trackIndex = -1
        var format: MediaFormat? = null
        for (index in 0 until extractor.trackCount) {
            val candidate = extractor.getTrackFormat(index)
            val mime = candidate.getString(MediaFormat.KEY_MIME) ?: continue
            if (mime.startsWith("audio/")) {
                trackIndex = index
                format = candidate
                break
            }
        }
        if (trackIndex < 0 || format == null) {
            throw IllegalArgumentException("文件中没有音轨")
        }

        extractor.selectTrack(trackIndex)
        val mime = format.getString(MediaFormat.KEY_MIME)
            ?: throw IllegalArgumentException("缺少音频格式")
        val decoder = MediaCodec.createDecoderByType(mime)
        try {
            decoder.configure(format, null, null, 0)
            decoder.start()
            return decodeFrames(decoder, extractor, gain, output, inputPath, format)
        } finally {
            decoder.release()
        }
    }

    private fun decodeFrames(
        decoder: MediaCodec, extractor: MediaExtractor, gain: Float, output: OutputStream,
        inputPath: String, inputFormat: MediaFormat,
    ): DecodedAudio {
        val bufferInfo = MediaCodec.BufferInfo()
        var decoded: DecodedAudio? = null
        var formatChanged = true
        var inputBytes = 0L
        var lastSampleUs = 0L

        var inputDone = false
        var outputDone = false
        var chunk = ByteArray(16_384)
        while (!outputDone) {
            var fed = false
            if (!inputDone) {
                val inputBufferIndex = decoder.dequeueInputBuffer(0)
                if (inputBufferIndex >= 0) {
                    fed = true
                    val inputBuffer = checkNotNull(decoder.getInputBuffer(inputBufferIndex)) { "无法读取录音数据" }
                    val sampleSize = extractor.readSampleData(inputBuffer, 0)
                    if (sampleSize < 0) {
                        decoder.queueInputBuffer(
                            inputBufferIndex,
                            0,
                            0,
                            0,
                            MediaCodec.BUFFER_FLAG_END_OF_STREAM
                        )
                        inputDone = true
                    } else {
                        inputBytes += sampleSize
                        lastSampleUs = extractor.sampleTime
                        decoder.queueInputBuffer(
                            inputBufferIndex,
                            0,
                            sampleSize,
                            lastSampleUs,
                            0
                        )
                        extractor.advance()
                    }
                }
            }

            // 还能送入下一帧时立即继续，只有输入已满或结束后才阻塞等待输出。
            when (val outputBufferIndex = decoder.dequeueOutputBuffer(bufferInfo, if (fed) 0 else 10_000)) {
                MediaCodec.INFO_TRY_AGAIN_LATER -> Unit
                MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> formatChanged = true
                else -> {
                    if (outputBufferIndex >= 0) {
                        if (bufferInfo.size > 0) {
                            if (formatChanged) {
                                val format = decoder.getOutputFormat(outputBufferIndex)
                                check(!format.containsKey(MediaFormat.KEY_PCM_ENCODING) ||
                                    format.getInteger(MediaFormat.KEY_PCM_ENCODING) == android.media.AudioFormat.ENCODING_PCM_16BIT) {
                                    "不支持此录音的采样格式"
                                }
                                val current = DecodedAudio(format.getInteger(MediaFormat.KEY_SAMPLE_RATE),
                                    format.getInteger(MediaFormat.KEY_CHANNEL_COUNT))
                                check(decoded == null || decoded == current) {
                                    "录音中途改变了采样率或声道数，请选择其他录音"
                                }
                                decoded = current
                                formatChanged = false
                            }
                            val outputBuffer = checkNotNull(decoder.getOutputBuffer(outputBufferIndex)) { "无法读取解码后的录音" }
                            outputBuffer.position(bufferInfo.offset)
                            outputBuffer.limit(bufferInfo.offset + bufferInfo.size)
                            if (chunk.size < bufferInfo.size) chunk = ByteArray(bufferInfo.size)
                            outputBuffer.get(chunk, 0, bufferInfo.size)
                            amplifyPcm16(chunk, bufferInfo.size, gain)
                            output.write(chunk, 0, bufferInfo.size)
                        }
                        if ((bufferInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                            outputDone = true
                        }
                        decoder.releaseOutputBuffer(outputBufferIndex, false)
                    }
                }
            }
        }

        val result = checkNotNull(decoded) { "录音中没有可播放的内容" }
        if (extractor.trackCount == 1 && inputFormat.getString(MediaFormat.KEY_MIME) == MediaFormat.MIMETYPE_AUDIO_MPEG &&
            inputFormat.containsKey(MediaFormat.KEY_DURATION) && inputFormat.getLong(MediaFormat.KEY_DURATION) - lastSampleUs > 1_000_000L) {
            checkMp3Tail(File(inputPath), inputBytes, inputFormat)
        }
        return result
    }

    // Android 可能在采样率变化处提前报告结束。可变码率录音的时长是估算值，单凭时长无法确定漏读。
    private fun checkMp3Tail(file: File, consumed: Long, format: MediaFormat) {
        val remaining = file.length() - consumed
        if (remaining < 16_384L) return
        val metadata = android.media.MediaMetadataRetriever()
        val artwork = try {
            metadata.setDataSource(file.path)
            metadata.embeddedPicture?.size ?: 0
        } finally {
            metadata.release()
        }
        if (remaining - artwork < 16_384L) return
        val offset = consumed + artwork + (remaining - artwork) / 2
        val tail = MediaExtractor()
        try {
            file.inputStream().use { tail.setDataSource(it.fd, offset, file.length() - offset) }
            if (tail.trackCount != 1) return
            val other = tail.getTrackFormat(0)
            if (other.getString(MediaFormat.KEY_MIME) != MediaFormat.MIMETYPE_AUDIO_MPEG) return
            tail.selectTrack(0)
            if (tail.sampleTime < 0 || !tail.advance() || !tail.advance()) return
            check(other.getInteger(MediaFormat.KEY_SAMPLE_RATE) == format.getInteger(MediaFormat.KEY_SAMPLE_RATE) &&
                other.getInteger(MediaFormat.KEY_CHANNEL_COUNT) == format.getInteger(MediaFormat.KEY_CHANNEL_COUNT)) {
                "录音中途改变了采样率或声道数，请选择其他录音"
            }
        } finally {
            tail.release()
        }
    }

    private fun amplifyPcm16(bytes: ByteArray, size: Int, gain: Float) {
        var index = 0
        while (index + 1 < size) {
            val low = bytes[index].toInt() and 0xff
            val high = bytes[index + 1].toInt()
            val sample = (high shl 8) or low
            val amplified = max(Short.MIN_VALUE.toInt(), min(Short.MAX_VALUE.toInt(), (sample * gain).toInt()))
            bytes[index] = (amplified and 0xff).toByte()
            bytes[index + 1] = ((amplified shr 8) and 0xff).toByte()
            index += 2
        }
    }

    private fun encodeAac(pcm: FileChannel, sampleRate: Int, channelCount: Int, outputPath: String) {
        check(pcm.size() > 0 && pcm.size() % (channelCount * 2) == 0L) { "音频数据不完整" }
        File(outputPath).parentFile?.mkdirs()
        val format = MediaFormat.createAudioFormat(
            MediaFormat.MIMETYPE_AUDIO_AAC,
            sampleRate,
            channelCount
        ).apply {
            setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
            setInteger(MediaFormat.KEY_BIT_RATE, 128_000)
            setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 16_384)
        }
        val encoder = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC)
        try {
            encoder.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            encoder.start()
            val muxer = MediaMuxer(outputPath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            try {
                encodeFrames(pcm, sampleRate, channelCount, encoder, muxer)
                muxer.stop()
            } finally {
                muxer.release()
            }
        } finally {
            encoder.release()
        }
    }

    private fun encodeFrames(pcm: FileChannel, sampleRate: Int, channelCount: Int, encoder: MediaCodec, muxer: MediaMuxer) {
        val bufferInfo = MediaCodec.BufferInfo()
        val bytesPerFrame = max(1, channelCount * 2)
        var trackIndex = -1
        var muxerStarted = false
        var inputOffset = 0L
        var inputDone = false
        val total = pcm.size()

        while (true) {
            var fed = false
            if (!inputDone) {
                val inputBufferIndex = encoder.dequeueInputBuffer(0)
                if (inputBufferIndex >= 0) {
                    fed = true
                    val inputBuffer = checkNotNull(encoder.getInputBuffer(inputBufferIndex))
                    inputBuffer.clear()
                    val remaining = total - inputOffset
                    if (remaining <= 0) {
                        val presentationTimeUs =
                            (inputOffset / bytesPerFrame) * 1_000_000L / sampleRate
                        encoder.queueInputBuffer(
                            inputBufferIndex,
                            0,
                            0,
                            presentationTimeUs,
                            MediaCodec.BUFFER_FLAG_END_OF_STREAM
                        )
                        inputDone = true
                    } else {
                        val size = min(inputBuffer.capacity().toLong(), remaining).toInt() / bytesPerFrame * bytesPerFrame
                        check(size > 0)
                        inputBuffer.limit(size)
                        while (inputBuffer.hasRemaining()) check(pcm.read(inputBuffer) > 0)
                        val presentationTimeUs =
                            (inputOffset / bytesPerFrame) * 1_000_000L / sampleRate
                        encoder.queueInputBuffer(inputBufferIndex, 0, size, presentationTimeUs, 0)
                        inputOffset += size
                    }
                }
            }

            when (val outputBufferIndex = encoder.dequeueOutputBuffer(bufferInfo, if (fed) 0 else 10_000)) {
                MediaCodec.INFO_TRY_AGAIN_LATER -> Unit
                MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                    trackIndex = muxer.addTrack(encoder.outputFormat)
                    muxer.start()
                    muxerStarted = true
                }
                else -> {
                    if (outputBufferIndex >= 0) {
                        val outputBuffer: ByteBuffer? = encoder.getOutputBuffer(outputBufferIndex)
                        if (outputBuffer != null && bufferInfo.size > 0 && muxerStarted) {
                            if ((bufferInfo.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0) {
                                outputBuffer.position(bufferInfo.offset)
                                outputBuffer.limit(bufferInfo.offset + bufferInfo.size)
                                muxer.writeSampleData(trackIndex, outputBuffer, bufferInfo)
                            }
                        }
                        val done =
                            (bufferInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0
                        encoder.releaseOutputBuffer(outputBufferIndex, false)
                        if (done) break
                    }
                }
            }
        }

    }
}
