package com.yarosfpv.ymirror.goggles

import android.annotation.SuppressLint
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorMatrix
import android.graphics.ColorMatrixColorFilter
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.Rect
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.ImageReader
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.projection.MediaProjection
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.view.Surface
import kotlin.math.abs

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
    private var imageReader: ImageReader? = null
    private var readerThread: HandlerThread? = null
    private var display: VirtualDisplay? = null
    private var drainer: Thread? = null
    private var reusableBitmap: Bitmap? = null

    private val drawPaint = Paint(Paint.FILTER_BITMAP_FLAG or Paint.DITHER_FLAG)

    @Volatile
    private var running = false

    @Volatile
    private var activeFitScale: Float = fitScale.coerceIn(0.5f, 1.5f)

    @Volatile
    private var activeBrightness: Float = brightness.coerceIn(0.4f, 1.2f)

    private var parameterSets = ByteArray(0)

    fun setFitScale(scale: Float) {
        activeFitScale = scale.coerceIn(0.5f, 1.5f)
    }

    fun setBrightness(value: Float) {
        activeBrightness = value.coerceIn(0.4f, 1.2f)
    }

    private fun updateBrightnessFilter(factor: Float) {
        if (abs(factor - 1.0f) < 0.005f) {
            drawPaint.colorFilter = null
        } else {
            val matrix = ColorMatrix(
                floatArrayOf(
                    factor, 0f, 0f, 0f, 0f,
                    0f, factor, 0f, 0f, 0f,
                    0f, 0f, factor, 0f, 0f,
                    0f, 0f, 0f, 1f, 0f,
                )
            )
            drawPaint.colorFilter = ColorMatrixColorFilter(matrix)
        }
    }

    @SuppressLint("WrongConstant")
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

        val captureWidth = 2400
        val captureHeight = 1080

        val thread = HandlerThread("image-reader").apply { start() }
        readerThread = thread
        val handler = Handler(thread.looper)

        val reader = ImageReader.newInstance(captureWidth, captureHeight, PixelFormat.RGBA_8888, 2)
        imageReader = reader

        reader.setOnImageAvailableListener({ r ->
            if (!running) return@setOnImageAvailableListener
            val image = r.acquireLatestImage() ?: return@setOnImageAvailableListener
            try {
                val plane = image.planes[0]
                val buffer = plane.buffer
                val pixelStride = plane.pixelStride
                val rowStride = plane.rowStride
                val rowPadding = rowStride - pixelStride * captureWidth
                val bitmapWidth = captureWidth + rowPadding / pixelStride

                val bmp = reusableBitmap?.takeIf {
                    it.width == bitmapWidth && it.height == captureHeight
                } ?: Bitmap.createBitmap(bitmapWidth, captureHeight, Bitmap.Config.ARGB_8888).also {
                    reusableBitmap = it
                }

                bmp.copyPixelsFromBuffer(buffer)

                val srcRect = Rect(0, 0, captureWidth, captureHeight)
                val dstRect = computeCenteredRect(
                    srcW = captureWidth,
                    srcH = captureHeight,
                    dstW = width,
                    dstH = height,
                    scaleFactor = activeFitScale,
                )

                updateBrightnessFilter(activeBrightness)

                val canvas: Canvas = inputSurface.lockHardwareCanvas()
                try {
                    canvas.drawColor(Color.BLACK)
                    canvas.drawBitmap(bmp, srcRect, dstRect, drawPaint)
                } finally {
                    inputSurface.unlockCanvasAndPost(canvas)
                }
            } catch (_: Exception) {
            } finally {
                image.close()
            }
        }, handler)

        display = projection.createVirtualDisplay(
            "ymirror",
            captureWidth,
            captureHeight,
            densityDpi,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
            reader.surface,
            null,
            null,
        )

        running = true
        drainer = Thread { drain() }.apply { name = "screen-encoder"; start() }
    }

    private fun computeCenteredRect(
        srcW: Int,
        srcH: Int,
        dstW: Int,
        dstH: Int,
        scaleFactor: Float,
    ): Rect {
        val baseScale = minOf(dstW.toFloat() / srcW.toFloat(), dstH.toFloat() / srcH.toFloat())
        val finalScale = baseScale * scaleFactor.coerceIn(0.5f, 1.5f)
        val outW = (srcW * finalScale).toInt().coerceAtLeast(1)
        val outH = (srcH * finalScale).toInt().coerceAtLeast(1)
        val left = (dstW - outW) / 2
        val top = (dstH - outH) / 2
        return Rect(left, top, left + outW, top + outH)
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
        runCatching { imageReader?.close() }
        runCatching { readerThread?.quitSafely() }
        runCatching { codec?.stop() }
        runCatching { codec?.release() }
        runCatching { codecSurface?.release() }
        runCatching { projection.stop() }
        reusableBitmap?.recycle()
        reusableBitmap = null
        display = null
        imageReader = null
        readerThread = null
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
