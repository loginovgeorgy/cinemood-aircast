package com.cinemood.aircast.media

import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import java.nio.ByteBuffer

data class EncodedAudioPacket(
    val data: ByteArray,
    val ptsUs: Long,
    val flags: Int
)

data class SilentAudioTrack(
    val format: MediaFormat,
    val packets: List<EncodedAudioPacket>
)

/**
 * Generates a lightweight silent AAC (44.1 kHz, mono, 48 kbps) track in memory (~40 ms)
 * so ambient & doodle MP4s always carry continuous audio and keep the CINEMOOD's
 * Allwinner A33 audio amplifier awake without power-up/down speaker pops.
 */
object SilentAudioHelper {

    fun encodeSilentAac(durationSec: Int): SilentAudioTrack? {
        val sampleRate = 44100
        val channels = 1
        val samplesPerFrame = 1024
        val totalSamples = durationSec * sampleRate
        val frameBytes = samplesPerFrame * channels * 2 // 16-bit PCM
        val zeroPcm = ByteArray(frameBytes)

        var codec: MediaCodec? = null
        return try {
            val format = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, sampleRate, channels).apply {
                setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
                setInteger(MediaFormat.KEY_BIT_RATE, 48_000)
                setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, frameBytes * 2)
            }

            codec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC)
            codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            codec.start()

            val packets = ArrayList<EncodedAudioPacket>()
            var outFormat: MediaFormat? = null
            var submittedSamples = 0L
            var inputDone = false
            var outputDone = false
            val bufInfo = MediaCodec.BufferInfo()

            while (!outputDone) {
                if (!inputDone) {
                    val inIdx = codec.dequeueInputBuffer(5_000L)
                    if (inIdx >= 0) {
                        val inBuf = codec.getInputBuffer(inIdx)
                        if (submittedSamples >= totalSamples) {
                            codec.queueInputBuffer(
                                inIdx, 0, 0,
                                (submittedSamples * 1_000_000L) / sampleRate,
                                MediaCodec.BUFFER_FLAG_END_OF_STREAM
                            )
                            inputDone = true
                        } else if (inBuf != null) {
                            inBuf.clear()
                            inBuf.put(zeroPcm)
                            val ptsUs = (submittedSamples * 1_000_000L) / sampleRate
                            codec.queueInputBuffer(inIdx, 0, zeroPcm.size, ptsUs, 0)
                            submittedSamples += samplesPerFrame
                        }
                    }
                }

                val outIdx = codec.dequeueOutputBuffer(bufInfo, 5_000L)
                when {
                    outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                        outFormat = codec.outputFormat
                    }
                    outIdx >= 0 -> {
                        val outBuf = codec.getOutputBuffer(outIdx)
                        val isConfig = (bufInfo.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0
                        if (outBuf != null && !isConfig && bufInfo.size > 0) {
                            val copy = ByteArray(bufInfo.size)
                            outBuf.position(bufInfo.offset)
                            outBuf.get(copy)
                            packets.add(EncodedAudioPacket(copy, bufInfo.presentationTimeUs, bufInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM.inv()))
                        }
                        val eos = (bufInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0
                        codec.releaseOutputBuffer(outIdx, false)
                        if (eos) outputDone = true
                    }
                }
            }

            val fmt = outFormat ?: return null
            SilentAudioTrack(fmt, packets)
        } catch (_: Exception) {
            null
        } finally {
            try {
                codec?.stop()
            } catch (_: Exception) {
            }
            try {
                codec?.release()
            } catch (_: Exception) {
            }
        }
    }

    fun writePacketsToMuxer(
        muxer: android.media.MediaMuxer,
        audioTrackIndex: Int,
        track: SilentAudioTrack
    ) {
        val info = MediaCodec.BufferInfo()
        for (pkt in track.packets) {
            info.offset = 0
            info.size = pkt.data.size
            info.presentationTimeUs = pkt.ptsUs
            info.flags = pkt.flags
            muxer.writeSampleData(audioTrackIndex, ByteBuffer.wrap(pkt.data), info)
        }
    }
}
