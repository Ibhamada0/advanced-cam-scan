package com.scanmaster

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorMatrix
import android.graphics.ColorMatrixColorFilter
import android.graphics.Matrix
import android.graphics.Paint
import android.media.ExifInterface
import com.google.android.gms.tasks.Tasks
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.util.concurrent.TimeUnit
import kotlin.math.max
import kotlin.math.min

/** Shared capture processing used by the native scanner activity and RN module. */
object ScanProcessing {

    data class Processed(val path: String, val originalPath: String, val corners: FloatArray, val detected: Boolean)

    fun process(context: Context, path: String, mode: String): Processed {
        val forcePortrait = mode == "document" || mode == "id" || mode == "passport"
        val upright = bakeOrientation(File(path), forcePortrait)
        val (flat, detected) = detectCorners(upright.absolutePath)
        var finalPath = upright.absolutePath
        if (detected && mode != "qr") {
            finalPath = perspectiveCrop(context, upright.absolutePath, flat)
            bakeOrientation(File(finalPath), forcePortrait)
        }
        return Processed(finalPath, upright.absolutePath, flat, detected)
    }

    private fun mlKitTextRotation(sample: Bitmap): Int {
        return try {
            val recognizer = TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)
            val result = Tasks.await(recognizer.process(InputImage.fromBitmap(sample, 0)), 20, TimeUnit.SECONDS)
            val angles = mutableListOf<Double>()
            for (block in result.textBlocks) for (line in block.lines) {
                val pts = line.cornerPoints ?: continue
                if (pts.size < 2) continue
                val dx = (pts[1].x - pts[0].x).toDouble()
                val dy = (pts[1].y - pts[0].y).toDouble()
                if (kotlin.math.hypot(dx, dy) < 24) continue
                var deg = Math.toDegrees(kotlin.math.atan2(dy, dx))
                if (deg < 0) deg += 360
                angles.add(deg)
            }
            recognizer.close()
            if (angles.size < 2) return 0
            angles.sort()
            val median = angles[angles.size / 2]
            when {
                median < 45 || median >= 315 -> 0
                median < 135 -> 270
                median < 225 -> 180
                else -> 90
            }
        } catch (e: Exception) { 0 }
    }

    fun bakeOrientation(file: File, forcePortrait: Boolean): File {
        try {
            val orientation = FileInputStream(file).use { input ->
                ExifInterface(input).getAttributeInt(
                    ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL)
            }
            var bmp = BitmapFactory.decodeFile(file.absolutePath) ?: return file
            var changed = false
            if (orientation != ExifInterface.ORIENTATION_NORMAL &&
                orientation != ExifInterface.ORIENTATION_UNDEFINED) {
                bmp = applyExifOrientation(bmp, orientation); changed = true
            }
            val scale = 1100f / max(bmp.width, bmp.height)
            val sample = if (scale < 1f) Bitmap.createScaledBitmap(
                bmp, max(1, (bmp.width * scale).toInt()), max(1, (bmp.height * scale).toInt()), true) else bmp
            var rotation = mlKitTextRotation(sample)
            if (sample !== bmp) sample.recycle()
            if (rotation == 0 && forcePortrait && bmp.width > bmp.height) rotation = 90
            if (rotation != 0) { bmp = rotateBitmap(bmp, rotation); changed = true }
            if (changed) {
                FileOutputStream(file).use { bmp.compress(Bitmap.CompressFormat.JPEG, 97, it) }
            }
            bmp.recycle()
        } catch (e: Exception) { /* keep original */ }
        return file
    }

    fun applyExifOrientation(bmp: Bitmap, orientation: Int): Bitmap {
        val matrix = Matrix()
        when (orientation) {
            ExifInterface.ORIENTATION_FLIP_HORIZONTAL -> matrix.postScale(-1f, 1f)
            ExifInterface.ORIENTATION_ROTATE_180 -> matrix.postRotate(180f)
            ExifInterface.ORIENTATION_FLIP_VERTICAL -> matrix.postScale(1f, -1f)
            ExifInterface.ORIENTATION_TRANSPOSE -> { matrix.postRotate(90f); matrix.postScale(-1f, 1f) }
            ExifInterface.ORIENTATION_ROTATE_90 -> matrix.postRotate(90f)
            ExifInterface.ORIENTATION_TRANSVERSE -> { matrix.postRotate(270f); matrix.postScale(-1f, 1f) }
            ExifInterface.ORIENTATION_ROTATE_270 -> matrix.postRotate(270f)
            else -> return bmp
        }
        val out = Bitmap.createBitmap(bmp, 0, 0, bmp.width, bmp.height, matrix, true)
        if (out !== bmp) bmp.recycle()
        return out
    }

    fun loadBitmap(path: String, maxDim: Int = 4200): Bitmap {
        val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(path, opts)
        var sample = 1
        while (max(opts.outWidth, opts.outHeight) / (sample * 2) >= maxDim) sample *= 2
        val o2 = BitmapFactory.Options().apply { inSampleSize = sample }
        val decoded = BitmapFactory.decodeFile(path, o2) ?: throw IllegalArgumentException("صورة غير صالحة")
        return try {
            val orientation = FileInputStream(path).use { input ->
                ExifInterface(input).getAttributeInt(
                    ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL)
            }
            applyExifOrientation(decoded, orientation)
        } catch (e: Exception) { decoded }
    }

    fun saveBitmap(context: Context, bmp: Bitmap, prefix: String): String {
        val dir = File(context.cacheDir, "processed").apply { mkdirs() }
        val f = File(dir, "${prefix}_${System.currentTimeMillis()}_${System.nanoTime()}.jpg")
        FileOutputStream(f).use { bmp.compress(Bitmap.CompressFormat.JPEG, 97, it) }
        return f.absolutePath
    }

    fun rotateBitmap(src: Bitmap, degrees: Int): Bitmap {
        if (degrees % 360 == 0) return src
        val m = Matrix().apply { postRotate(degrees.toFloat()) }
        return Bitmap.createBitmap(src, 0, 0, src.width, src.height, m, true)
    }

    fun rotateFile(context: Context, path: String, degrees: Int): String {
        val src = loadBitmap(path, 4200)
        val out = rotateBitmap(src, degrees)
        val saved = saveBitmap(context, out, "rot")
        if (out !== src) src.recycle()
        out.recycle()
        return saved
    }

    fun filterFile(context: Context, path: String, filter: String): String {
        val src = loadBitmap(path)
        val result = when (filter) {
            "bw" -> adaptiveThreshold(src)
            "magic" -> magicColor(src)
            else -> src
        }
        val saved = saveBitmap(context, result, "page")
        if (result !== src) src.recycle()
        result.recycle()
        return saved
    }

    private fun adaptiveThreshold(src: Bitmap): Bitmap {
        val w = src.width; val h = src.height
        val px = IntArray(w * h); src.getPixels(px, 0, w, 0, 0, w, h)
        val gray = IntArray(w * h)
        for (i in px.indices) {
            val c = px[i]
            gray[i] = (0.299f * Color.red(c) + 0.587f * Color.green(c) + 0.114f * Color.blue(c)).toInt()
        }
        val integral = LongArray((w + 1) * (h + 1))
        for (y in 0 until h) {
            var rowSum = 0L
            for (x in 0 until w) {
                rowSum += gray[y * w + x]
                integral[(y + 1) * (w + 1) + x + 1] = integral[y * (w + 1) + x + 1] + rowSum
            }
        }
        val radius = max(12, min(w, h) / 40)
        val out = IntArray(w * h)
        for (y in 0 until h) {
            val y1 = max(0, y - radius); val y2 = min(h - 1, y + radius)
            for (x in 0 until w) {
                val x1 = max(0, x - radius); val x2 = min(w - 1, x + radius)
                val count = (x2 - x1 + 1) * (y2 - y1 + 1)
                val sum = integral[(y2 + 1) * (w + 1) + x2 + 1] - integral[y1 * (w + 1) + x2 + 1] -
                    integral[(y2 + 1) * (w + 1) + x1] + integral[y1 * (w + 1) + x1]
                val mean = sum / count
                out[y * w + x] = if (gray[y * w + x] < mean - 14) Color.BLACK else Color.WHITE
            }
        }
        val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        bmp.setPixels(out, 0, w, 0, 0, w, h)
        return bmp
    }

    private fun magicColor(src: Bitmap): Bitmap {
        val w = src.width; val h = src.height
        val small = Bitmap.createScaledBitmap(src, max(8, w / 24), max(8, h / 24), true)
        val bg = Bitmap.createScaledBitmap(small, w, h, true)
        val px = IntArray(w * h); src.getPixels(px, 0, w, 0, 0, w, h)
        val bgPx = IntArray(w * h); bg.getPixels(bgPx, 0, w, 0, 0, w, h)
        val out = IntArray(w * h)
        for (i in px.indices) {
            fun norm(v: Int, b: Int): Int {
                val r = (v * 255f / max(b, 70)).toInt()
                return min(255, max(0, ((r - 128) * 1.04f + 133).toInt()))
            }
            out[i] = Color.rgb(
                norm(Color.red(px[i]), Color.red(bgPx[i])),
                norm(Color.green(px[i]), Color.green(bgPx[i])),
                norm(Color.blue(px[i]), Color.blue(bgPx[i])))
        }
        val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        bmp.setPixels(out, 0, w, 0, 0, w, h)
        return bmp
    }

    fun detectCorners(path: String): Pair<FloatArray, Boolean> =
        detectCornersBitmap(loadBitmap(path, 900))

    fun detectCornersBitmap(full: Bitmap): Pair<FloatArray, Boolean> {
        val w = full.width; val h = full.height
        val px = IntArray(w * h); full.getPixels(px, 0, w, 0, 0, w, h)
        val gray = FloatArray(w * h)
        for (i in px.indices) {
            val c = px[i]
            gray[i] = 0.299f * Color.red(c) + 0.587f * Color.green(c) + 0.114f * Color.blue(c)
        }
        val blur = FloatArray(w * h)
        for (y in 1 until h - 1) for (x in 1 until w - 1) {
            val i = y * w + x
            blur[i] = (gray[i - w - 1] + gray[i - w] + gray[i - w + 1] +
                gray[i - 1] + gray[i] + gray[i + 1] +
                gray[i + w - 1] + gray[i + w] + gray[i + w + 1]) / 9f
        }
        val mag = FloatArray(w * h)
        var magSum = 0.0; var magCount = 0
        for (y in 2 until h - 2) for (x in 2 until w - 2) {
            val i = y * w + x
            val gx = -blur[i - w - 1] - 2 * blur[i - 1] - blur[i + w - 1] +
                blur[i - w + 1] + 2 * blur[i + 1] + blur[i + w + 1]
            val gy = -blur[i - w - 1] - 2 * blur[i - w] - blur[i - w + 1] +
                blur[i + w - 1] + 2 * blur[i + w] + blur[i + w + 1]
            val m = kotlin.math.abs(gx) + kotlin.math.abs(gy)
            mag[i] = m; magSum += m; magCount++
        }
        val thresh = max(60f, (magSum / max(1, magCount)).toFloat() * 2.2f)
        val pts = mutableListOf<FloatArray>()
        for (y in 2 until h - 2 step 2) for (x in 2 until w - 2 step 2) {
            if (mag[y * w + x] < thresh) continue
            pts.add(floatArrayOf(x.toFloat() / w, y.toFloat() / h))
        }
        full.recycle()
        if (pts.size < 40) {
            return floatArrayOf(0.04f,0.04f, 0.96f,0.04f, 0.96f,0.96f, 0.04f,0.96f) to false
        }
        val sorted = pts.sortedWith(compareBy({ it[0] }, { it[1] }))
        fun cross(o: FloatArray, a: FloatArray, b: FloatArray) =
            (a[0] - o[0]) * (b[1] - o[1]) - (a[1] - o[1]) * (b[0] - o[0])
        val lower = mutableListOf<FloatArray>(); val upper = mutableListOf<FloatArray>()
        for (p in sorted) {
            while (lower.size >= 2 && cross(lower[lower.size - 2], lower.last(), p) <= 0) lower.removeAt(lower.size - 1)
            lower.add(p)
        }
        for (p in sorted.reversed()) {
            while (upper.size >= 2 && cross(upper[upper.size - 2], upper.last(), p) <= 0) upper.removeAt(upper.size - 1)
            upper.add(p)
        }
        val hull = lower.dropLast(1) + upper.dropLast(1)
        var tl = hull[0]; var tr = hull[0]; var br = hull[0]; var bl = hull[0]
        for (p in hull) {
            if (p[0] + p[1] < tl[0] + tl[1]) tl = p
            if (p[0] - p[1] > tr[0] - tr[1]) tr = p
            if (p[0] + p[1] > br[0] + br[1]) br = p
            if (p[0] - p[1] < bl[0] - bl[1]) bl = p
        }
        val cx = (tl[0] + tr[0] + br[0] + bl[0]) / 4f
        val cy = (tl[1] + tr[1] + br[1] + bl[1]) / 4f
        fun expand(p: FloatArray) = floatArrayOf(
            (cx + (p[0] - cx) * 1.025f).coerceIn(0f, 1f),
            (cy + (p[1] - cy) * 1.025f).coerceIn(0f, 1f))
        val quad = listOf(expand(tl), expand(tr), expand(br), expand(bl))
        val flat = FloatArray(8)
        quad.forEachIndexed { i, p -> flat[i * 2] = p[0]; flat[i * 2 + 1] = p[1] }
        val area = kotlin.math.abs(
            (flat[0] * flat[3] - flat[2] * flat[1]) + (flat[2] * flat[5] - flat[4] * flat[3]) +
            (flat[4] * flat[7] - flat[6] * flat[5]) + (flat[6] * flat[1] - flat[0] * flat[7])) / 2f
        return flat to (area in 0.18f..0.99f)
    }

    fun perspectiveCrop(context: Context, path: String, flat: FloatArray): String {
        val src = loadBitmap(path, 4200)
        val w = src.width.toFloat(); val h = src.height.toFloat()
        val srcPts = FloatArray(8)
        for (i in 0 until 4) {
            srcPts[i * 2] = flat[i * 2].coerceIn(0f, 1f) * w
            srcPts[i * 2 + 1] = flat[i * 2 + 1].coerceIn(0f, 1f) * h
        }
        fun dist(a: Int, b: Int): Float {
            val dx = srcPts[a * 2] - srcPts[b * 2]; val dy = srcPts[a * 2 + 1] - srcPts[b * 2 + 1]
            return kotlin.math.sqrt(dx * dx + dy * dy)
        }
        val outW = max(200, ((dist(0, 1) + dist(3, 2)) / 2f).toInt())
        val outH = max(200, ((dist(0, 3) + dist(1, 2)) / 2f).toInt())
        val dstPts = floatArrayOf(0f, 0f, outW.toFloat(), 0f, outW.toFloat(), outH.toFloat(), 0f, outH.toFloat())
        val matrix = Matrix()
        if (!matrix.setPolyToPoly(srcPts, 0, dstPts, 0, 4)) return path
        val out = Bitmap.createBitmap(outW, outH, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(out); canvas.drawColor(Color.WHITE)
        canvas.drawBitmap(src, matrix, Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG))
        src.recycle()
        return saveBitmap(context, out, "crop")
    }
}
