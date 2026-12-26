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
import android.util.Base64
import android.util.LruCache
import java.nio.ByteOrder
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import kotlin.math.sqrt

object Waveform {
    private const val BARS = 64
    private const val TIMEOUT_US = 10_000L

    private val cache = LruCache<String, ByteArray>(128)
    private val missing = ConcurrentHashMap.newKeySet<String>()
    private val worker = Executors.newSingleThreadExecutor()
    private val main = Handler(Looper.getMainLooper())

    private fun key(chatId: String, msgId: String) = chatId + "\u0000" + msgId

    fun forget(chatId: String, msgId: String) {
        val k = key(chatId, msgId)
        cache.remove(k)
        missing.removeAll { it.startsWith(k + "\u0000") }
    }

    fun cached(msg: MessageRow): ByteArray? = cache.get(key(msg.chatId, msg.id))

    fun load(msg: MessageRow, done: (ByteArray) -> Unit) {
        val k = key(msg.chatId, msg.id)
        val attempt = k + "\u0000" + msg.filePath
        if (attempt in missing) return
        worker.execute {
            val bars = cache.get(k) ?: Bridge.db.waveform(msg.chatId, msg.id)
                ?: (Bridge.embeddedWaveform(msg) ?: msg.filePath.takeIf { it.isNotEmpty() }?.let(::compute))
                    ?.also { Bridge.db.setWaveform(msg.chatId, msg.id, it) }
            if (bars == null || bars.isEmpty()) {
                missing.add(attempt)
                return@execute
            }
            cache.put(k, bars)
            main.post { done(bars) }
        }
    }

    fun fromTelegram(encoded: String): ByteArray {
        val packed = runCatching { Base64.decode(encoded, Base64.DEFAULT) }.getOrNull() ?: return ByteArray(0)
        val count = packed.size * 8 / 5
        return ByteArray(count) { i ->
            val bit = i * 5
            val byte = bit / 8
            val pair = (packed[byte].toInt() and 0xff) or
                ((packed.getOrNull(byte + 1)?.toInt() ?: 0) and 0xff shl 8)
            ((pair shr (bit % 8) and 31) * 100 / 31).toByte()
        }
    }

    fun toTelegram(bars: ByteArray): String {
        val packed = ByteArray((bars.size * 5 + 7) / 8)
        for (i in bars.indices) {
            val v = (bars[i].toInt().coerceIn(0, 100) * 31 / 100)
            val bit = i * 5
            val byte = bit / 8
            val shifted = v shl (bit % 8)
            packed[byte] = (packed[byte].toInt() or (shifted and 0xff)).toByte()
            if (byte + 1 < packed.size) packed[byte + 1] = (packed[byte + 1].toInt() or (shifted shr 8)).toByte()
        }
        return Base64.encodeToString(packed, Base64.NO_WRAP)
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
            val energy = ArrayList<Double>()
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
                if (samples.hasRemaining()) {
                    var sum = 0.0
                    val n = samples.remaining()
                    while (samples.hasRemaining()) {
                        val s = samples.get().toDouble()
                        sum += s * s
                    }
                    energy.add(sqrt(sum / n))
                }
                decoder.releaseOutputBuffer(outIndex, false)
                if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) break
            }
            if (energy.isEmpty()) return null
            val bars = DoubleArray(BARS) { i ->
                val from = i * energy.size / BARS
                val to = maxOf(from + 1, (i + 1) * energy.size / BARS).coerceAtMost(energy.size)
                (from until to).sumOf { energy[it] } / (to - from)
            }
            val top = bars.max().takeIf { it > 0 } ?: return null
            ByteArray(BARS) { (sqrt(bars[it] / top) * 100).toInt().toByte() }
        } catch (_: Exception) {
            null
        } finally {
            runCatching { codec?.stop() }
            codec?.release()
            extractor.release()
        }
    }
}

class WaveformDrawable(
    private val bars: ByteArray, private val played: Int, private val rest: Int, density: Float,
) : Drawable() {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val barWidth = 2.5f * density
    private val gap = 2f * density

    override fun draw(canvas: Canvas) {
        val b = bounds
        if (bars.isEmpty() || b.width() <= 0) return
        val count = maxOf(1, ((b.width() + gap) / (barWidth + gap)).toInt())
        val step = b.width().toFloat() / count
        val cut = b.left + b.width() * level / 10_000f
        val mid = b.exactCenterY()
        for (i in 0 until count) {
            val from = i * bars.size / count
            val to = maxOf(from + 1, (i + 1) * bars.size / count).coerceAtMost(bars.size)
            var v = 0
            for (j in from until to) v = maxOf(v, bars[j].toInt())
            val x = b.left + i * step + (step - barWidth) / 2
            val h = maxOf(barWidth, b.height() * v.coerceIn(0, 100) / 100f)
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
