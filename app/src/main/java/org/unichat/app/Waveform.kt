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
    private val missing = ConcurrentHashMap<String, String>()

    private class Pending(var msg: MessageRow, val callbacks: MutableList<(ByteArray) -> Unit>)

    private val pending = HashMap<String, Pending>()
    private val lookups = Executors.newSingleThreadExecutor()
    private val decoder = Executors.newSingleThreadExecutor()
    private val main = Handler(Looper.getMainLooper())

    fun buckets(size: Int, count: Int): List<IntRange> = List(count) { i ->
        val from = i * size / count
        from until maxOf(from + 1, (i + 1) * size / count).coerceAtMost(size)
    }

    private fun normalized(levels: DoubleArray): ByteArray? {
        val top = levels.maxOrNull()?.takeIf { it > 0 } ?: return null
        return ByteArray(levels.size) { (levels[it] / top * 100).toInt().toByte() }
    }

    fun fromAmplitudes(samples: List<Int>): ByteArray {
        if (samples.isEmpty()) return ByteArray(0)
        val levels = buckets(samples.size, BARS).map { r -> r.maxOf { samples[it] }.toDouble() }
        return normalized(levels.toDoubleArray()) ?: ByteArray(0)
    }

    fun forget(chatId: String, msgId: String) {
        val k = Bridge.msgKey(chatId, msgId)
        cache.remove(k)
        missing.remove(k)
    }

    fun cached(msg: MessageRow): ByteArray? = cache.get(Bridge.msgKey(msg.chatId, msg.id))

    fun load(msg: MessageRow, done: (ByteArray) -> Unit) {
        val k = Bridge.msgKey(msg.chatId, msg.id)
        if (missing[k] == msg.filePath) return
        synchronized(pending) {
            pending[k]?.let { p ->
                p.callbacks.add(done)
                if (msg.filePath.isNotEmpty()) p.msg = msg
                return
            }
            pending[k] = Pending(msg, mutableListOf(done))
        }
        start(k, msg)
    }

    private fun start(k: String, msg: MessageRow) = lookups.execute {
        val stored = Bridge.db.waveform(msg.chatId, msg.id) ?: Bridge.embeddedWaveform(msg)
        when {
            stored != null -> finish(k, msg, stored)
            msg.filePath.isNotEmpty() -> decoder.execute { finish(k, msg, compute(msg.filePath)) }
            else -> finish(k, msg, null)
        }
    }

    private fun finish(k: String, attempted: MessageRow, bars: ByteArray?) {
        val found = bars != null && bars.isNotEmpty()
        val p = synchronized(pending) {
            val p = pending[k]
            if (!found && p != null && p.msg.filePath != attempted.filePath) {
                start(k, p.msg)
                return
            }
            pending.remove(k)
        }
        if (!found) {
            missing[k] = attempted.filePath
            return
        }
        Bridge.db.addWaveform(attempted.chatId, attempted.id, bars!!)
        cache.put(k, bars)
        main.post { p?.callbacks?.forEach { it(bars) } }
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
            val dec = MediaCodec.createDecoderByType(format.getString(MediaFormat.KEY_MIME)!!)
            codec = dec
            dec.configure(format, null, null, 0)
            dec.start()
            var energy = DoubleArray(256)
            var frames = 0
            val info = MediaCodec.BufferInfo()
            var inputDone = false
            while (true) {
                if (!inputDone) {
                    val inIndex = dec.dequeueInputBuffer(TIMEOUT_US)
                    if (inIndex >= 0) {
                        val size = extractor.readSampleData(dec.getInputBuffer(inIndex)!!, 0)
                        if (size < 0) {
                            dec.queueInputBuffer(inIndex, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                            inputDone = true
                        } else {
                            dec.queueInputBuffer(inIndex, 0, size, extractor.sampleTime, 0)
                            extractor.advance()
                        }
                    }
                }
                val outIndex = dec.dequeueOutputBuffer(info, TIMEOUT_US)
                if (outIndex < 0) continue
                val samples = dec.getOutputBuffer(outIndex)!!.order(ByteOrder.nativeOrder()).asShortBuffer()
                val n = samples.remaining()
                if (n > 0) {
                    var sum = 0.0
                    while (samples.hasRemaining()) {
                        val s = samples.get().toDouble()
                        sum += s * s
                    }
                    if (frames == energy.size) energy = energy.copyOf(frames * 2)
                    energy[frames++] = sqrt(sum / n)
                }
                dec.releaseOutputBuffer(outIndex, false)
                if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) break
            }
            if (frames == 0) return null
            val levels = buckets(frames, BARS).map { r -> r.sumOf { energy[it] } / (r.last - r.first + 1) }
            normalized(levels.toDoubleArray())
        } catch (_: Exception) {
            null
        } finally {
            runCatching { codec?.stop() }
            codec?.release()
            extractor.release()
        }
    }
}

class WaveformDrawable(private val played: Int, private val rest: Int, density: Float) : Drawable() {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val barWidth = 2.5f * density
    private val gap = 2f * density

    var bars: ByteArray = ByteArray(0)
        set(value) {
            field = value
            rebuild()
        }

    private var levels = IntArray(0)

    private fun rebuild() {
        val width = bounds.width()
        val count = if (width <= 0) 0 else maxOf(1, ((width + gap) / (barWidth + gap)).toInt())
        levels = if (bars.isEmpty()) IntArray(count)
        else Waveform.buckets(bars.size, count).map { r ->
            (r.sumOf { bars[it].toInt().coerceIn(0, 100) } / (r.last - r.first + 1))
        }.toIntArray()
        invalidateSelf()
    }

    override fun onBoundsChange(bounds: android.graphics.Rect) = rebuild()

    override fun draw(canvas: Canvas) {
        val b = bounds
        if (levels.isEmpty()) return
        val step = b.width().toFloat() / levels.size
        val cut = b.left + b.width() * level / 10_000f
        val mid = b.exactCenterY()
        for (i in levels.indices) {
            val x = b.left + i * step + (step - barWidth) / 2
            val h = maxOf(barWidth, b.height() * levels[i] / 100f)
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
