package com.jridder.cloudphotos

import android.graphics.Bitmap
import android.graphics.ColorSpace
import android.graphics.ImageDecoder
import android.graphics.Matrix
import android.graphics.RectF
import android.os.Build
import java.io.File
import kotlin.math.cbrt
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sqrt
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext

/**
 * Photo edits, as the desktop app makes them (src/edit.rs): the same
 * sliders, looks and color math, so an edit looks the same on either.
 */

/** Exposure is in stops (-3..3); the rest are -1..1, 0 meaning unchanged; sepia 0..1. */
data class Adjustments(
    val exposure: Float = 0f,
    val contrast: Float = 0f,
    val highlights: Float = 0f,
    val shadows: Float = 0f,
    val saturation: Float = 0f,
    val vibrance: Float = 0f,
    val warmth: Float = 0f,
    val tint: Float = 0f,
    val sepia: Float = 0f,
) {
    val isIdentity get() = this == Adjustments()
}

val LOOKS: List<Pair<String, Adjustments>> = listOf(
    "Original" to Adjustments(),
    "Vivid" to Adjustments(contrast = 0.15f, saturation = 0.2f, vibrance = 0.35f),
    "Vivid Warm" to Adjustments(contrast = 0.15f, saturation = 0.15f, vibrance = 0.3f, warmth = 0.3f),
    "Vivid Cool" to Adjustments(contrast = 0.15f, saturation = 0.15f, vibrance = 0.3f, warmth = -0.3f),
    "Warm" to Adjustments(warmth = 0.45f, vibrance = 0.1f),
    "Cool" to Adjustments(warmth = -0.4f, tint = -0.05f),
    "Dramatic" to Adjustments(exposure = -0.15f, contrast = 0.4f, highlights = -0.35f, shadows = -0.2f, saturation = -0.1f),
    "Soft" to Adjustments(contrast = -0.35f, highlights = -0.15f, shadows = 0.35f, saturation = -0.25f),
    "Mono" to Adjustments(saturation = -1f),
    "Noir" to Adjustments(exposure = -0.25f, contrast = 0.55f, shadows = -0.2f, saturation = -1f),
    "Silvertone" to Adjustments(exposure = 0.1f, contrast = -0.15f, highlights = 0.15f, shadows = 0.3f, saturation = -1f),
    "Sepia" to Adjustments(contrast = 0.1f, sepia = 1f),
)

/**
 * A whole edit. [crop] is a fraction of the image after turning and
 * flipping (0..1 each way).
 */
data class Recipe(
    val quarterTurns: Int = 0,
    val flipHorizontal: Boolean = false,
    val crop: RectF = RectF(0f, 0f, 1f, 1f),
    val color: Adjustments = Adjustments(),
) {
    val cropIsFull get() = crop.left <= 1e-4f && crop.top <= 1e-4f && crop.right >= 1 - 1e-4f && crop.bottom >= 1 - 1e-4f
    val isIdentity get() = quarterTurns % 4 == 0 && !flipHorizontal && cropIsFull && color.isIdentity

    /** Turning swaps width and height, so the crop restarts. */
    fun rotated(): Recipe = copy(quarterTurns = (quarterTurns + 1) % 4, crop = RectF(0f, 0f, 1f, 1f))

    fun flipped(): Recipe = copy(flipHorizontal = !flipHorizontal, crop = RectF(1 - crop.right, crop.top, 1 - crop.left, crop.bottom))
}

object Edit {
    /** Turns and flips [source] (a new bitmap unless nothing changes). */
    fun orient(source: Bitmap, recipe: Recipe): Bitmap {
        if (recipe.quarterTurns % 4 == 0 && !recipe.flipHorizontal) return source
        val m = Matrix()
        m.postRotate(90f * (recipe.quarterTurns % 4))
        if (recipe.flipHorizontal) m.postScale(-1f, 1f)
        return Bitmap.createBitmap(source, 0, 0, source.width, source.height, m, true)
    }

    fun crop(oriented: Bitmap, recipe: Recipe): Bitmap {
        if (recipe.cropIsFull) return oriented
        val w = oriented.width
        val h = oriented.height
        val x = (recipe.crop.left * w).roundToInt().coerceIn(0, w - 1)
        val y = (recipe.crop.top * h).roundToInt().coerceIn(0, h - 1)
        val cw = (recipe.crop.width() * w).roundToInt().coerceIn(1, w - x)
        val ch = (recipe.crop.height() * h).roundToInt().coerceIn(1, h - y)
        return Bitmap.createBitmap(oriented, x, y, cw, ch)
    }

    /** The whole recipe applied to [source], as a new mutable bitmap. */
    suspend fun render(source: Bitmap, recipe: Recipe): Bitmap = withContext(Dispatchers.Default) {
        val geometry = crop(orient(source, recipe), recipe)
        val out = if (geometry === source || !geometry.isMutable) geometry.copy(Bitmap.Config.ARGB_8888, true) else geometry
        applyColor(out, recipe.color)
        out
    }

    /**
     * Decodes [file] (JPEG, HEIC…) upright, no bigger than [maxPixels]
     * (an iPhone's 48 MP originals would need ~200 MB as a bitmap).
     */
    fun decode(file: File, maxPixels: Int = 24_000_000, longEdge: Int? = null): Bitmap {
        if (Build.VERSION.SDK_INT >= 28) {
            return ImageDecoder.decodeBitmap(ImageDecoder.createSource(file)) { decoder, info, _ ->
                decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
                decoder.isMutableRequired = true
                val (w, h) = info.size.width to info.size.height
                var scale = 1.0
                if (longEdge != null && max(w, h) > longEdge) scale = longEdge.toDouble() / max(w, h)
                if (w.toLong() * h * scale * scale > maxPixels) scale = sqrt(maxPixels.toDouble() / (w.toLong() * h))
                if (scale < 1.0) decoder.setTargetSize((w * scale).roundToInt().coerceAtLeast(1), (h * scale).roundToInt().coerceAtLeast(1))
            }
        }
        val options = android.graphics.BitmapFactory.Options().apply { inMutable = true }
        return android.graphics.BitmapFactory.decodeFile(file.path, options) ?: error("Couldn't read the photo.")
    }

    // ── color (a port of edit.rs's apply_color) ─────────────────────────────

    private val decodeLut = FloatArray(256) { i ->
        val c = i / 255f
        if (c <= 0.04045f) c / 12.92f else ((c + 0.055f) / 1.055f).pow(2.4f)
    }

    private const val ENCODE_STEPS = 4096
    private val encodeLut = IntArray(ENCODE_STEPS + 1) { i ->
        val l = i.toFloat() / ENCODE_STEPS
        val c = if (l <= 0.0031308f) l * 12.92f else 1.055f * l.pow(1f / 2.4f) - 0.055f
        (c * 255f).roundToInt().coerceIn(0, 255)
    }

    private fun encode(l: Float): Int = encodeLut[(l.coerceIn(0f, 1f) * ENCODE_STEPS + 0.5f).toInt()]

    // Linear Display P3 <-> linear sRGB (D65 both).
    private val P3_TO_SRGB = floatArrayOf(1.224940f, -0.224940f, 0f, -0.042057f, 1.042057f, 0f, -0.019638f, -0.078636f, 1.098274f)
    private val SRGB_TO_P3 = floatArrayOf(0.822462f, 0.177538f, 0f, 0.033194f, 0.966806f, 0f, 0.017083f, 0.072397f, 0.910520f)

    private fun isP3(bitmap: Bitmap): Boolean =
        bitmap.colorSpace?.let { it == ColorSpace.get(ColorSpace.Named.DISPLAY_P3) } ?: false

    /** Applies [a] to [bitmap] in place, on all cores. */
    suspend fun applyColor(bitmap: Bitmap, a: Adjustments) {
        if (a.isIdentity) return
        val w = bitmap.width
        val h = bitmap.height
        val p3 = isP3(bitmap)
        val pixels = IntArray(w * h)
        bitmap.getPixels(pixels, 0, w, 0, 0, w, h)

        // White balance gains, normalized so overall brightness stays put.
        var wr = 2f.pow(0.35f * a.warmth)
        var wg = 2f.pow(-0.25f * a.tint)
        var wb = 2f.pow(-0.35f * a.warmth)
        val norm = 0.2126f * wr + 0.7152f * wg + 0.0722f * wb
        val gain = 2f.pow(a.exposure)
        wr = wr / norm * gain
        wg = wg / norm * gain
        wb = wb / norm * gain
        val tone = a.contrast != 0f || a.highlights != 0f || a.shadows != 0f || a.saturation != 0f || a.vibrance != 0f || a.sepia != 0f

        val chunks = Runtime.getRuntime().availableProcessors().coerceAtLeast(1) * 2
        val step = (pixels.size + chunks - 1) / chunks
        coroutineScope {
            (0 until chunks).map { c ->
                async(Dispatchers.Default) {
                    val end = min(pixels.size, (c + 1) * step)
                    for (i in c * step until end) {
                        val px = pixels[i]
                        var r = decodeLut[(px shr 16) and 0xff] * wr
                        var g = decodeLut[(px shr 8) and 0xff] * wg
                        var b = decodeLut[px and 0xff] * wb
                        if (tone) {
                            if (p3) {
                                val r2 = P3_TO_SRGB[0] * r + P3_TO_SRGB[1] * g + P3_TO_SRGB[2] * b
                                val g2 = P3_TO_SRGB[3] * r + P3_TO_SRGB[4] * g + P3_TO_SRGB[5] * b
                                val b2 = P3_TO_SRGB[6] * r + P3_TO_SRGB[7] * g + P3_TO_SRGB[8] * b
                                r = r2; g = g2; b = b2
                            }
                            // Oklab (Björn Ottosson).
                            val lc = cbrt(0.41222147f * r + 0.53633255f * g + 0.05144599f * b)
                            val mc = cbrt(0.2119035f * r + 0.6806995f * g + 0.10739696f * b)
                            val sc = cbrt(0.08830246f * r + 0.28171885f * g + 0.6299787f * b)
                            var l = 0.21045426f * lc + 0.7936178f * mc - 0.004072047f * sc
                            var ca = 1.9779985f * lc - 2.4285922f * mc + 0.4505937f * sc
                            var cb = 0.025904037f * lc + 0.78277177f * mc - 0.80867577f * sc

                            // Shadows act on the darker tones, highlights on the brighter.
                            l += a.shadows * 0.45f * l * (1 - l) * (1 - l)
                            l += a.highlights * 0.6f * l * l * (1 - l)
                            if (a.contrast != 0f) {
                                // S-curve about the mid tone.
                                val x = l.coerceIn(0f, 1f) - 0.5f
                                val k = 1 + a.contrast * 0.9f
                                l = 0.5f + x * k / (1 + max(k - 1, 0f) * (2 * x) * (2 * x) * 0.5f)
                            }
                            val chroma = sqrt(ca * ca + cb * cb)
                            var scale = 1 + a.saturation
                            if (a.vibrance != 0f) scale *= 1 + a.vibrance * (1 - min(chroma / 0.2f, 1f))
                            ca *= max(scale, 0f)
                            cb *= max(scale, 0f)
                            if (a.sepia != 0f) {
                                val s = a.sepia.coerceIn(0f, 1f)
                                val mid = (4 * l * (1 - l)).coerceIn(0f, 1f)
                                ca = ca * (1 - s) + s * 0.012f * mid
                                cb = cb * (1 - s) + s * 0.045f * mid
                            }
                            val l_ = (l + 0.39633778f * ca + 0.21580376f * cb).let { it * it * it }
                            val m_ = (l - 0.105561346f * ca - 0.06385417f * cb).let { it * it * it }
                            val s_ = (l - 0.08948418f * ca - 1.2914855f * cb).let { it * it * it }
                            r = 4.0767417f * l_ - 3.3077116f * m_ + 0.23096994f * s_
                            g = -1.268438f * l_ + 2.6097574f * m_ - 0.34131938f * s_
                            b = -0.0041960863f * l_ - 0.7034186f * m_ + 1.7076147f * s_
                            if (p3) {
                                val r2 = SRGB_TO_P3[0] * r + SRGB_TO_P3[1] * g + SRGB_TO_P3[2] * b
                                val g2 = SRGB_TO_P3[3] * r + SRGB_TO_P3[4] * g + SRGB_TO_P3[5] * b
                                val b2 = SRGB_TO_P3[6] * r + SRGB_TO_P3[7] * g + SRGB_TO_P3[8] * b
                                r = r2; g = g2; b = b2
                            }
                        }
                        pixels[i] = (px and -0x1000000) or (encode(r) shl 16) or (encode(g) shl 8) or encode(b)
                    }
                }
            }.awaitAll()
        }
        bitmap.setPixels(pixels, 0, w, 0, 0, w, h)
    }

    /**
     * Renders [recipe] on [original] at full size and writes a JPEG to
     * [out], carrying over the original's date, place and camera. If this
     * phone can't decode the original (some HEVC decoders refuse iPhone
     * HEICs), [fallback] (Apple's large JPEG) is used; returns false then.
     */
    suspend fun saveJpeg(original: File, recipe: Recipe, out: File, fallback: File? = null): Boolean = withContext(Dispatchers.Default) {
        var full = true
        val source = try {
            decode(original)
        } catch (e: Exception) {
            full = false
            decode(fallback ?: throw e)
        }
        val result = render(source, recipe)
        if (result !== source) source.recycle()
        out.parentFile?.mkdirs()
        out.outputStream().use { result.compress(Bitmap.CompressFormat.JPEG, 95, it) }
        result.recycle()
        Files.copyExif(original, out)
        full
    }
}
