package org.unichat.app

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.net.Uri
import java.io.File

data class StickerRow(val path: String, val favorite: Boolean)

data class StickerShape(val width: Int, val height: Int, val animated: Boolean)

object Stickers {
    private const val SIDE = 512
    private const val MAX_BYTES = 1_000_000L

    private fun dir(ctx: Context): File = File(ctx.filesDir, "stickers").apply { mkdirs() }

    private fun store(ctx: Context, bytes: ByteArray) {
        val target = File(dir(ctx), sha256Hex(bytes).take(40) + ".webp")
        if (!target.exists()) target.writeBytes(bytes)
        Bridge.db.addSticker(target.absolutePath)
    }

    private fun isWebp(bytes: ByteArray): Boolean = bytes.size > 12 &&
        String(bytes, 0, 4, Charsets.US_ASCII) == "RIFF" &&
        String(bytes, 8, 4, Charsets.US_ASCII) == "WEBP"

    fun shape(path: String): StickerShape {
        val head = runCatching {
            File(path).inputStream().use { input -> ByteArray(4096).let { it.copyOf(input.read(it).coerceAtLeast(0)) } }
        }.getOrDefault(ByteArray(0))
        val animated = isWebp(head) && String(head, Charsets.ISO_8859_1).contains("ANIM")
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(path, bounds)
        val w = bounds.outWidth.takeIf { it > 0 } ?: SIDE
        val h = bounds.outHeight.takeIf { it > 0 } ?: SIDE
        return StickerShape(w, h, animated)
    }

    fun save(ctx: Context, source: File): Boolean = runCatching {
        val bytes = source.readBytes()
        val ok = isWebp(bytes) && bytes.size <= MAX_BYTES
        if (ok) store(ctx, bytes)
        ok
    }.getOrDefault(false)

    fun import(ctx: Context, uri: Uri): Boolean = runCatching { importBytes(ctx, uri) }.getOrDefault(false)

    private fun importBytes(ctx: Context, uri: Uri): Boolean {
        val raw = ctx.contentResolver.openInputStream(uri)?.use { it.readBytes() } ?: return false
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(raw, 0, raw.size, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return false
        if (isWebp(raw) && raw.size <= MAX_BYTES && bounds.outWidth == SIDE && bounds.outHeight == SIDE) {
            store(ctx, raw)
            return true
        }
        val opts = BitmapFactory.Options().apply {
            inSampleSize = sampleSizeFor(bounds.outWidth, bounds.outHeight, SIDE)
        }
        val src = BitmapFactory.decodeByteArray(raw, 0, raw.size, opts) ?: return false
        val scale = minOf(SIDE.toFloat() / src.width, SIDE.toFloat() / src.height)
        val w = (src.width * scale).toInt().coerceAtLeast(1)
        val h = (src.height * scale).toInt().coerceAtLeast(1)
        val scaled = Bitmap.createScaledBitmap(src, w, h, true)
        val canvasBmp = Bitmap.createBitmap(SIDE, SIDE, Bitmap.Config.ARGB_8888)
        Canvas(canvasBmp).drawBitmap(scaled, ((SIDE - w) / 2).toFloat(), ((SIDE - h) / 2).toFloat(), null)
        val out = java.io.ByteArrayOutputStream()
        var quality = 90
        while (true) {
            out.reset()
            canvasBmp.compress(webpFormat(), quality, out)
            if (out.size() <= 100_000 || quality <= 40) break
            quality -= 15
        }
        store(ctx, out.toByteArray())
        return true
    }

    @Suppress("DEPRECATION")
    private fun webpFormat(): Bitmap.CompressFormat =
        if (android.os.Build.VERSION.SDK_INT >= 30) Bitmap.CompressFormat.WEBP_LOSSY
        else Bitmap.CompressFormat.WEBP

    fun remove(path: String) {
        Bridge.db.removeSticker(path)
        File(path).delete()
    }
}
