package com.hacrubin.hacbox.ui.screens

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import com.google.zxing.BarcodeFormat
import com.google.zxing.BinaryBitmap
import com.google.zxing.DecodeHintType
import com.google.zxing.LuminanceSource
import com.google.zxing.MultiFormatReader
import com.google.zxing.NotFoundException
import com.google.zxing.PlanarYUVLuminanceSource
import com.google.zxing.RGBLuminanceSource
import com.google.zxing.common.GlobalHistogramBinarizer
import com.google.zxing.common.HybridBinarizer
import java.nio.ByteBuffer
import java.util.EnumMap

/**
 * Pure-ZXing offline QR code decoder for both live CameraX YUV frames and local gallery images.
 * Zero Google Play Services dependency; supports standard and inverted (dark-mode) QR codes.
 */
object QrCodeDecoder {

    private fun newReader(): MultiFormatReader = MultiFormatReader().apply {
        val hints = EnumMap<DecodeHintType, Any>(DecodeHintType::class.java)
        hints[DecodeHintType.POSSIBLE_FORMATS] = listOf(BarcodeFormat.QR_CODE)
        hints[DecodeHintType.TRY_HARDER] = java.lang.Boolean.TRUE
        hints[DecodeHintType.CHARACTER_SET] = "UTF-8"
        setHints(hints)
    }

    /**
     * Copies plane-0 Y luminance data from a CameraX [ByteBuffer] into a tightly packed
     * `width * height` byte array, handling arbitrary [rowStride] / [pixelStride] padding safely
     * across Qualcomm/MediaTek/Samsung ISPs without out-of-bounds reads.
     */
    fun extractLuminancePlane(
        buffer: ByteBuffer,
        width: Int,
        height: Int,
        rowStride: Int,
        pixelStride: Int,
    ): ByteArray {
        if (width <= 0 || height <= 0) return ByteArray(0)
        val out = ByteArray(width * height)
        val dup = buffer.duplicate()
        dup.rewind()
        val limit = dup.limit()
        if (pixelStride == 1 && rowStride == width && limit >= out.size) {
            dup.get(out, 0, out.size)
            return out
        }
        val safeRowStride = maxOf(rowStride, width * maxOf(pixelStride, 1))
        val safePixelStride = maxOf(pixelStride, 1)
        for (row in 0 until height) {
            val rowStart = row * safeRowStride
            if (rowStart >= limit) break
            val dstStart = row * width
            if (safePixelStride == 1) {
                val avail = minOf(width, limit - rowStart)
                dup.position(rowStart)
                dup.get(out, dstStart, avail)
            } else {
                for (col in 0 until width) {
                    val srcIdx = rowStart + col * safePixelStride
                    if (srcIdx >= limit) break
                    out[dstStart + col] = dup.get(srcIdx)
                }
            }
        }
        return out
    }

    /**
     * Decodes a QR code from tightly packed Y-channel luminance bytes (`yBytes.size >= width * height`).
     */
    fun decodeYuvLuminance(yBytes: ByteArray, width: Int, height: Int): String? {
        if (width <= 0 || height <= 0 || yBytes.size < width * height) return null
        val source = PlanarYUVLuminanceSource(yBytes, width, height, 0, 0, width, height, false)
        return decodeFromSource(source, tryGlobalHistogram = false)
    }

    /**
     * Pure-JVM QR decode helper for ARGB_8888 pixel arrays (directly unit-testable without Android runtime).
     */
    fun decodeArgbPixels(pixels: IntArray, width: Int, height: Int): String? {
        if (width <= 0 || height <= 0 || pixels.size < width * height) return null
        val source = RGBLuminanceSource(width, height, pixels)
        return decodeFromSource(source, tryGlobalHistogram = true)
    }

    /**
     * Decodes a QR code from an Android [Bitmap], downscaling oversized bitmaps if needed.
     */
    fun decodeBitmap(bitmap: Bitmap): String? {
        if (bitmap.width <= 0 || bitmap.height <= 0) return null
        val pixels = IntArray(bitmap.width * bitmap.height)
        bitmap.getPixels(pixels, 0, bitmap.width, 0, 0, bitmap.width, bitmap.height)
        return decodeArgbPixels(pixels, bitmap.width, bitmap.height)
    }

    /**
     * Decodes a QR code from a local image [Uri] (gallery / photo picker) with OOM-safe downsampling.
     * Performs a fast pass capped at 1600px, and if the original image was downsampled and no QR was
     * detected (e.g., a tall screenshot with a small embedded QR), performs a single higher-resolution
     * fallback pass capped at 2600px.
     */
    fun decodeUri(context: Context, uri: Uri): String? {
        val (origW, origH) = readImageBounds(context, uri) ?: return null
        if (origW <= 0 || origH <= 0) return null

        val firstSample = computeSampleSize(origW, origH, maxDimension = 1600)
        decodeUriWithSample(context, uri, firstSample)?.let { return it }

        if (firstSample > 1) {
            val secondSample = computeSampleSize(origW, origH, maxDimension = 2600)
            if (secondSample < firstSample) {
                decodeUriWithSample(context, uri, secondSample)?.let { return it }
            }
        }
        return null
    }

    private fun readImageBounds(context: Context, uri: Uri): Pair<Int, Int>? {
        return runCatching {
            val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            context.contentResolver.openInputStream(uri)?.use { stream ->
                BitmapFactory.decodeStream(stream, null, opts)
            }
            if (opts.outWidth > 0 && opts.outHeight > 0) opts.outWidth to opts.outHeight else null
        }.getOrNull()
    }

    private fun decodeUriWithSample(context: Context, uri: Uri, sampleSize: Int): String? {
        val bitmap = runCatching {
            val opts = BitmapFactory.Options().apply {
                inSampleSize = maxOf(1, sampleSize)
                inPreferredConfig = Bitmap.Config.ARGB_8888
            }
            context.contentResolver.openInputStream(uri)?.use { stream ->
                BitmapFactory.decodeStream(stream, null, opts)
            }
        }.getOrNull() ?: return null

        return try {
            decodeBitmap(bitmap)
        } finally {
            bitmap.recycle()
        }
    }

    internal fun computeSampleSize(width: Int, height: Int, maxDimension: Int): Int {
        var sample = 1
        val maxSide = maxOf(width, height)
        while (maxSide / (sample * 2) >= maxDimension) {
            sample *= 2
        }
        return sample
    }

    private fun decodeFromSource(source: LuminanceSource, tryGlobalHistogram: Boolean): String? {
        val reader = newReader()
        val candidates = buildList {
            add(BinaryBitmap(HybridBinarizer(source)))
            if (tryGlobalHistogram) {
                add(BinaryBitmap(GlobalHistogramBinarizer(source)))
            }
            val inverted = source.invert()
            add(BinaryBitmap(HybridBinarizer(inverted)))
            if (tryGlobalHistogram) {
                add(BinaryBitmap(GlobalHistogramBinarizer(inverted)))
            }
        }
        for (candidate in candidates) {
            try {
                val result = reader.decodeWithState(candidate)
                val text = result?.text?.trim()
                if (!text.isNullOrEmpty()) return text
            } catch (_: NotFoundException) {
                // Try next binarizer / polarity
            } catch (_: Throwable) {
                // Defensive catch for malformed frames
            } finally {
                reader.reset()
            }
        }
        return null
    }
}
