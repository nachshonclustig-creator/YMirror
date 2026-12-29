package com.yarosfpv.ymirror.goggles

import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.projection.MediaProjection
import android.os.Build
import android.os.Bundle
import android.view.Surface

class ScreenEncoder(
    private val projection: MediaProjection,
    private val width: Int,
    private val height: Int,
    private val fps: Int,
    private val bitRate: Int,
    private val bitrateMode: BitrateMode,
    private val densityDpi: Int,
    private val fitScale: Float = 0.98f,
    private val brightness: Float = 1.0f,
    private val onAccessUnit: (ByteArray) -> Unit,
) {
    private var codec: MediaCodec? = null
    private var codecSurface: Surface? = null
    private var display: VirtualDisplay? = null
    private var drainer: Thread? = null

    @Volatile
    private var running = false

    @Volatile
    private var activeFitScale: Float = fitScale.coerceIn(0.5f, 1.0f)

    @Volatile
    private var activeBrightness: Float = brightness.coerceIn(0.4f, 1.2f)

    private var parameterSets = ByteArray(0)

    fun setFitScale(scale: Float) {
        activeFitScale = scale.coerceIn(0.5f, 1.0f)
        resizeVirtualDisplay()
    }

    fun setBrightness(value: Float) {
        activeBrightness = value.coerceIn(0.4f, 1.2f)
    }

    private fun computeTargetSize(): Pair<Int, Int> {
        val srcW = 2400
        val srcH = 1080
        val baseScale = minOf(width.toFloat() / srcW.toFloat(), height.toFloat() / srcH.toFloat())
        val finalScale = baseScale * activeFitScale.coerceIn(0.5f, 1.0f)
        val outW = ((srcW * finalScale).toInt() / 2) * 2
        val outH = ((srcH * finalScale).toInt() / 2) * 2
        return outW.coerceAtLeast(2) to outH.coerceAtLeast(2)
    }

    private fun resizeVirtualDisplay() {
        val (outW, outH) = computeTargetSize()
        display?.resize(outW, outH, densityDpi)
    }

    fun start() {
        val format = MediaFormat.createVideoFormat(MIME, width, height).apply {
            setInteger(
                MediaFormat.KEY_COLOR_FORMAT,
                MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface
            )
            setInteger(MediaFormat.KEY_BIT_RATE, bitRate)
            setInteger(MediaFormat.KEY_FRAME_RATE, fps)
            setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
            setInteger(
                MediaFormat.KEY_BITRATE_MODE,
                when (bitrateMode) {
                    BitrateMode.CBR -> MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_CBR
                    BitrateMode.VBR -> MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_VBR
                }
            )
            setInteger(MediaFormat.KEY_PROFILE, MediaCodecInfo.CodecProfileLevel.AVCProfileHigh)
            setInteger(MediaFormat.KEY_LEVEL, MediaCodecInfo.CodecProfileLevel.AVCLevel42)
            setInteger(MediaFormat.KEY_MAX_B_FRAMES, 0)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                setInteger(MediaFormat.KEY_LATENCY, 1)
            }
        }

        val codec = MediaCodec.createEncoderByType(MIME)
        codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        val inputSurface = codec.createInputSurface()
        codec.start()
        this.codec = codec
        this.codecSurface = inputSurface

        val (outW, outH) = computeTargetSize()
        display = projection.createVirtualDisplay(
            "ymirror",
            outW,
            outH,
            densityDpi,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
            inputSurface,
            null,
            null,
        )

        running = true
        drainer = Thread { drain() }.apply { name = "screen-encoder"; start() }
    }

    fun requestKeyFrame() {
        codec?.setParameters(Bundle().apply {
            putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0)
        })
    }

    private fun drain() {
        val codec = codec ?: return
        val info = MediaCodec.BufferInfo()
        while (running) {
            val index = try {
                codec.dequeueOutputBuffer(info, 10_000)
            } catch (_: IllegalStateException) {
                break
            }
            when {
                index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                    val f = codec.outputFormat
                    val sps = f.getByteBuffer("csd-0")
                    val pps = f.getByteBuffer("csd-1")
                    parameterSets = byteArrayOf() + bytesOf(sps) + bytesOf(pps)
                }

                index >= 0 -> {
                    val buffer = codec.getOutputBuffer(index)
                    if (buffer != null && info.size > 0) {
                        buffer.position(info.offset)
                        buffer.limit(info.offset + info.size)
                        val payload = ByteArray(info.size).also { buffer.get(it) }
                        if (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0) {
                            parameterSets = payload
                        } else {
                            val keyframe = info.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME != 0
                            onAccessUnit(if (keyframe) parameterSets + payload else payload)
                        }
                    }
                    codec.releaseOutputBuffer(index, false)
                    if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) break
                }
            }
        }
    }

    fun stop() {
        running = false
        runCatching { display?.release() }
        runCatching { codec?.stop() }
        runCatching { codec?.release() }
        runCatching { codecSurface?.release() }
        runCatching { projection.stop() }
        display = null
        codec = null
        codecSurface = null
    }

    private fun bytesOf(buffer: java.nio.ByteBuffer?): ByteArray {
        if (buffer == null) return ByteArray(0)
        val out = ByteArray(buffer.remaining())
        buffer.get(out)
        return out
    }

    companion object {
        private const val MIME = MediaFormat.MIMETYPE_VIDEO_AVC
    }
}
