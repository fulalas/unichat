package org.unichat.app

import android.graphics.Canvas
import android.graphics.ColorFilter
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.drawable.Drawable
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.os.Handler
import android.os.Looper
import android.util.LruCache
import java.nio.ByteOrder
import java.util.concurrent.Executors
import kotlin.math.abs

object Waveform {
    private const val BARS = 48
    private const val TIMEOUT_US = 10_000L

    private val cache = LruCache<String, ByteArray>(96)
    private val worker = Executors.newSingleThreadExecutor()
    private val main = Handler(Looper.getMainLooper())

    fun cached(path: String): ByteArray? = cache.get(path)

    fun load(path: String, done: (ByteArray) -> Unit) = worker.execute {
        val bars = cache.get(path) ?: compute(path)?.also { cache.put(path, it) } ?: return@execute
        main.post { done(bars) }
    }

    private fun compute(path: String): ByteArray? {
        val extractor = MediaExtractor()
        var codec: MediaCodec? = null
        return try {
            extractor.setDataSource(path)
            val track = (0 until extractor.trackCount).firstOrNull {
                extractor.getTrackFormat(it).getString(MediaFormat.KEY_MIME)?.startsWith("audio/") == true
            } ?: return null
            val format = extractor.getTrackFormat(track)
            extractor.selectTrack(track)
            val decoder = MediaCodec.createDecoderByType(format.getString(MediaFormat.KEY_MIME)!!)
            codec = decoder
            decoder.configure(format, null, null, 0)
            decoder.start()
            val peaks = ArrayList<Int>()
            val info = MediaCodec.BufferInfo()
            var inputDone = false
            while (true) {
                if (!inputDone) {
                    val inIndex = decoder.dequeueInputBuffer(TIMEOUT_US)
                    if (inIndex >= 0) {
                        val size = extractor.readSampleData(decoder.getInputBuffer(inIndex)!!, 0)
                        if (size < 0) {
                            decoder.queueInputBuffer(inIndex, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                            inputDone = true
                        } else {
                            decoder.queueInputBuffer(inIndex, 0, size, extractor.sampleTime, 0)
                            extractor.advance()
                        }
                    }
                }
                val outIndex = decoder.dequeueOutputBuffer(info, TIMEOUT_US)
                if (outIndex < 0) continue
                val samples = decoder.getOutputBuffer(outIndex)!!.order(ByteOrder.nativeOrder()).asShortBuffer()
                var peak = 0
                while (samples.hasRemaining()) peak = maxOf(peak, abs(samples.get().toInt()))
                if (info.size > 0) peaks.add(peak)
                decoder.releaseOutputBuffer(outIndex, false)
                if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) break
            }
            if (peaks.isEmpty()) return null
            val bars = IntArray(BARS) { i ->
                val from = i * peaks.size / BARS
                val to = maxOf(from + 1, (i + 1) * peaks.size / BARS)
                (from until minOf(to, peaks.size)).maxOfOrNull { peaks[it] } ?: 0
            }
            val top = maxOf(bars.max(), 1)
            ByteArray(BARS) { (bars[it] * 100 / top).toByte() }
        } catch (_: Exception) {
            null
        } finally {
            runCatching { codec?.stop() }
            codec?.release()
            extractor.release()
        }
    }
}

class WaveformDrawable(private val bars: ByteArray, private val played: Int, private val rest: Int) : Drawable() {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)

    override fun draw(canvas: Canvas) {
        val b = bounds
        if (bars.isEmpty() || b.width() <= 0) return
        val step = b.width().toFloat() / bars.size
        val barWidth = step * 0.6f
        val cut = b.left + b.width() * level / 10_000f
        val mid = b.exactCenterY()
        for (i in bars.indices) {
            val x = b.left + i * step + (step - barWidth) / 2
            val h = maxOf(barWidth, b.height() * bars[i] / 100f)
            paint.color = if (x + barWidth / 2 <= cut) played else rest
            canvas.drawRoundRect(x, mid - h / 2, x + barWidth, mid + h / 2, barWidth / 2, barWidth / 2, paint)
        }
    }

    override fun onLevelChange(level: Int): Boolean {
        invalidateSelf()
        return true
    }

    override fun setAlpha(alpha: Int) {
        paint.alpha = alpha
    }

    override fun setColorFilter(colorFilter: ColorFilter?) {
        paint.colorFilter = colorFilter
    }

    @Deprecated("Deprecated in Java")
    override fun getOpacity() = PixelFormat.TRANSLUCENT
}
