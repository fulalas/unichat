package org.unichat.app

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Movie
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.MediaMuxer
import java.io.File

object GifVideo {
    private const val FRAME_MS = 66
    private const val MAX_SIDE = 640
    private const val TIMEOUT_US = 10_000L

    @Suppress("DEPRECATION")
    fun isGif(path: String): Boolean = try {
        File(path).inputStream().use { input ->
            val head = ByteArray(4)
            input.read(head) == 4 && String(head, Charsets.US_ASCII) == "GIF8"
        }
    } catch (_: java.io.IOException) {
        false
    }

    fun convert(src: File, dst: File): Boolean {
        val movie = src.inputStream().use { Movie.decodeStream(it) } ?: return false
        if (movie.width() <= 0 || movie.height() <= 0) return false
        val scale = minOf(1f, MAX_SIDE.toFloat() / maxOf(movie.width(), movie.height()))
        val width = (movie.width() * scale).toInt() and 1.inv()
        val height = (movie.height() * scale).toInt() and 1.inv()
        if (width < 2 || height < 2) return false
        val durationMs = movie.duration().takeIf { it > 0 } ?: FRAME_MS
        val frames = maxOf(1, durationMs / FRAME_MS)
        val format = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, width, height).apply {
            setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible)
            setInteger(MediaFormat.KEY_BIT_RATE, width * height * 4)
            setInteger(MediaFormat.KEY_FRAME_RATE, 1000 / FRAME_MS)
            setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
        }
        val codec = runCatching { MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC) }
            .getOrNull() ?: return false
        var muxer: MediaMuxer? = null
        return try {
            codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            codec.start()
            muxer = MediaMuxer(dst.path, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
            val canvas = Canvas(bitmap)
            canvas.scale(width.toFloat() / movie.width(), height.toFloat() / movie.height())
            val pixels = IntArray(width * height)
            val info = MediaCodec.BufferInfo()
            var track = -1
            var frame = 0
            var inputDone = false
            while (true) {
                if (!inputDone) {
                    val index = codec.dequeueInputBuffer(TIMEOUT_US)
                    if (index >= 0) {
                        if (frame >= frames) {
                            codec.queueInputBuffer(index, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                            inputDone = true
                        } else {
                            canvas.drawColor(Color.WHITE)
                            movie.setTime(frame * FRAME_MS)
                            movie.draw(canvas, 0f, 0f)
                            bitmap.getPixels(pixels, 0, width, 0, 0, width, height)
                            val image = codec.getInputImage(index) ?: return false
                            writeYuv(image, pixels, width, height)
                            codec.queueInputBuffer(index, 0, width * height * 3 / 2, frame * FRAME_MS * 1000L, 0)
                            frame++
                        }
                    }
                }
                val out = codec.dequeueOutputBuffer(info, TIMEOUT_US)
                when {
                    out == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                        track = muxer.addTrack(codec.outputFormat)
                        muxer.start()
                    }
                    out >= 0 -> {
                        val data = codec.getOutputBuffer(out)
                        if (data != null && track >= 0 && info.size > 0 &&
                            info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG == 0
                        ) {
                            muxer.writeSampleData(track, data, info)
                        }
                        codec.releaseOutputBuffer(out, false)
                        if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) break
                    }
                }
            }
            bitmap.recycle()
            track >= 0
        } catch (_: Exception) {
            false
        } finally {
            runCatching { codec.stop() }
            codec.release()
            runCatching { muxer?.stop() }
            muxer?.release()
        }
    }

    private fun writeYuv(image: android.media.Image, argb: IntArray, width: Int, height: Int) {
        val planes = image.planes
        val y = planes[0]
        val u = planes[1]
        val v = planes[2]
        for (row in 0 until height) {
            for (col in 0 until width) {
                val c = argb[row * width + col]
                val r = (c shr 16) and 0xFF
                val g = (c shr 8) and 0xFF
                val b = c and 0xFF
                y.buffer.put(row * y.rowStride + col * y.pixelStride,
                    (((66 * r + 129 * g + 25 * b + 128) shr 8) + 16).toByte())
                if (row % 2 == 0 && col % 2 == 0) {
                    val cr = row / 2
                    val cc = col / 2
                    u.buffer.put(cr * u.rowStride + cc * u.pixelStride,
                        (((-38 * r - 74 * g + 112 * b + 128) shr 8) + 128).toByte())
                    v.buffer.put(cr * v.rowStride + cc * v.pixelStride,
                        (((112 * r - 94 * g - 18 * b + 128) shr 8) + 128).toByte())
                }
            }
        }
    }
}
