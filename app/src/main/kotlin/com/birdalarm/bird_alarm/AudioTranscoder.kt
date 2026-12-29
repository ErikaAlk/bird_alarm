package com.birdalarm.bird_alarm

import android.media.AudioFormat
import android.media.MediaCodec
import android.media.MediaCodecInfo.CodecProfileLevel
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMuxer
import java.io.File
import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.channels.FileChannel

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
internal object AudioTranscoder {
    private const val BLOCK = 16_384
    private const val WAIT_US = 10_000L

    /** 16 位 PCM 的参数。一帧包含每个声道的一个采样。 */
    private data class PcmLayout(val rate: Int, val channels: Int) {
        val frameBytes get() = channels * Short.SIZE_BYTES
        fun timeUs(bytes: Long) = bytes / frameBytes * 1_000_000L / rate
    }

    /** 送入编解码器的一块数据，[bytes] 为 0 表示数据已经全部送完。 */
    private class Fed(val bytes: Int, val timeUs: Long)

    /** 解码结果先写入同目录的临时文件，再分块编码，长录音也不会占满内存。 */
    fun transcode(source: File, target: File, gain: Float) {
        val pcm = File.createTempFile("bird-", ".pcm", target.parentFile)
        try {
            val layout = pcm.outputStream().buffered().use { decode(source, gain, it) }
            pcm.inputStream().channel.use { encode(it, layout, target) }
        } finally {
            pcm.delete()
        }
    }

    private inline fun <T, R> T.releasing(release: T.() -> Unit, block: (T) -> R): R =
        try { block(this) } finally { release() }

    private fun MediaFormat.mime() = getString(MediaFormat.KEY_MIME).orEmpty()

    /** 运行已配置好的编解码器，直到取出最后一块结果。[feed] 写入缓冲区，[take] 读取非空结果。 */
    private inline fun MediaCodec.process(
        feed: (ByteBuffer) -> Fed,
        formatChanged: () -> Unit,
        take: (index: Int, data: ByteBuffer, info: MediaCodec.BufferInfo) -> Unit,
    ) {
        start()
        val info = MediaCodec.BufferInfo()
        var more = true
        var finished = false
        while (!finished) {
            val slot = if (more) dequeueInputBuffer(0L) else -1
            if (slot >= 0) {
                val fed = feed(checkNotNull(getInputBuffer(slot)) { "无法读取录音数据" })
                more = fed.bytes > 0
                queueInputBuffer(slot, 0, fed.bytes, fed.timeUs, if (more) 0 else MediaCodec.BUFFER_FLAG_END_OF_STREAM)
            }
            // 还能送入下一块时立即继续，只有输入已满或送完后才等待结果。
            val ready = dequeueOutputBuffer(info, if (slot >= 0) 0L else WAIT_US)
            if (ready == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) formatChanged()
            if (ready < 0) continue
            if (info.size > 0) take(ready, checkNotNull(getOutputBuffer(ready)) { "无法读取处理后的录音" }, info)
            finished = info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0
            releaseOutputBuffer(ready, false)
        }
    }

    private fun decode(source: File, gain: Float, output: OutputStream): PcmLayout =
        MediaExtractor().releasing(MediaExtractor::release) { reader ->
            reader.setDataSource(source.path)
            val track = requireNotNull((0 until reader.trackCount).find { reader.getTrackFormat(it).mime().startsWith("audio/") }) {
                "文件中没有音轨"
            }
            reader.selectTrack(track)
            val format = reader.getTrackFormat(track)
            var layout: PcmLayout? = null
            var changed = true
            var consumed = 0L
            var lastSampleUs = 0L
            MediaCodec.createDecoderByType(format.mime()).releasing(MediaCodec::release) { decoder ->
                decoder.configure(format, null, null, 0)
                decoder.process(
                    feed = { buffer ->
                        val bytes = reader.readSampleData(buffer, 0)
                        if (bytes < 0) Fed(0, 0L) else {
                            consumed += bytes
                            lastSampleUs = reader.sampleTime
                            reader.advance()
                            Fed(bytes, lastSampleUs)
                        }
                    },
                    formatChanged = { changed = true },
                    take = { index, data, _ ->
                        if (changed) {
                            val current = pcmLayout(decoder.getOutputFormat(index))
                            check(layout == null || layout == current) { "录音中途改变了采样率或声道数，请选择其他录音" }
                            layout = current
                            changed = false
                        }
                        output.write(amplify(data, gain))
                    },
                )
            }
            val result = checkNotNull(layout) { "录音中没有可播放的内容" }
            if (reader.trackCount == 1 && format.mime() == MediaFormat.MIMETYPE_AUDIO_MPEG &&
                format.containsKey(MediaFormat.KEY_DURATION) && format.getLong(MediaFormat.KEY_DURATION) - lastSampleUs > 1_000_000L) {
                checkMp3Tail(source, consumed, format)
            }
            result
        }

    private fun pcmLayout(format: MediaFormat): PcmLayout {
        val encoding = if (format.containsKey(MediaFormat.KEY_PCM_ENCODING)) format.getInteger(MediaFormat.KEY_PCM_ENCODING)
            else AudioFormat.ENCODING_PCM_16BIT
        check(encoding == AudioFormat.ENCODING_PCM_16BIT) { "不支持此录音的采样格式" }
        return PcmLayout(format.getInteger(MediaFormat.KEY_SAMPLE_RATE), format.getInteger(MediaFormat.KEY_CHANNEL_COUNT))
    }

    /** 放大后超出 16 位范围的采样取最大或最小值。 */
    private fun amplify(pcm: ByteBuffer, gain: Float): ByteArray {
        val samples = pcm.order(ByteOrder.nativeOrder()).asShortBuffer()
        val louder = ByteBuffer.allocate(samples.remaining() * Short.SIZE_BYTES).order(ByteOrder.nativeOrder())
        while (samples.hasRemaining()) {
            val value = (samples.get() * gain).toInt().coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt())
            louder.putShort(value.toShort())
        }
        return louder.array()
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

    private fun encode(pcm: FileChannel, layout: PcmLayout, target: File) {
        val total = pcm.size()
        check(total > 0 && total % layout.frameBytes == 0L) { "音频数据不完整" }
        val format = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, layout.rate, layout.channels)
        mapOf(
            MediaFormat.KEY_BIT_RATE to 128_000,
            MediaFormat.KEY_AAC_PROFILE to CodecProfileLevel.AACObjectLC,
            MediaFormat.KEY_MAX_INPUT_SIZE to BLOCK,
        ).forEach(format::setInteger)
        MediaCodec.createEncoderByType(format.mime()).releasing(MediaCodec::release) { encoder ->
            encoder.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            MediaMuxer(target.path, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4).releasing(MediaMuxer::release) { muxer ->
                var track = -1
                encoder.process(
                    feed = { buffer ->
                        val start = pcm.position()
                        buffer.clear()
                        buffer.limit(minOf((buffer.capacity() / layout.frameBytes * layout.frameBytes).toLong(), total - start).toInt())
                        while (buffer.hasRemaining()) check(pcm.read(buffer) > 0) { "音频数据不完整" }
                        Fed(buffer.position(), layout.timeUs(start))
                    },
                    formatChanged = {
                        track = muxer.addTrack(encoder.outputFormat)
                        muxer.start()
                    },
                    take = { _, data, info ->
                        // 编码参数已经随格式写入文件，不属于音频内容。
                        if (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG == 0) muxer.writeSampleData(track, data, info)
                    },
                )
                muxer.stop()
            }
        }
    }
}
