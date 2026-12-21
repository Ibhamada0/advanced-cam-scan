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
import com.googlecode.tesseract.android.TessBaseAPI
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

    /**
     * Capture pipeline. [liveQuad] is the confident live outline in
     * normalized analysis-frame coordinates (aspect [liveAspect]); it is
     * mapped into the full capture and used whenever re-detection on the
     * full-resolution frame fails or is less confident — previously the
     * live corners were discarded, so a page the preview had locked onto
     * could still come back uncropped when full-frame detection missed on
     * patterned backgrounds.
     */
    fun process(
        context: Context, path: String, mode: String,
        liveQuad: FloatArray? = null, liveConfidence: Float = 0f,
        liveAspect: Float = 0f
    ): Processed {
        val forcePortrait = mode == "document" || mode == "id" || mode == "passport"
        // EXIF only here: text-direction rotation happens on the cropped
        // page, where it is reliable, instead of rotating the whole scene.
        val upright = bakeExif(File(path))
        val full = detectWithConfidence(loadBitmap(upright.absolutePath, 900))
        var flat = full.quad
        var detected = full.detected
        val mappedLive = if (liveQuad != null && liveQuad.size == 8 &&
            liveConfidence >= 0.55f) {
            mapLiveQuad(liveQuad, liveAspect, upright.absolutePath)
        } else null
        if (mappedLive != null) {
            // The green outline the user saw is authoritative: full-frame
            // SA24 re-detection may expand past it into a dark laptop/desk
            // rim (v4.4.1 review pages kept dark top/right edges), so the
            // final quad is reconciled against the live quad and never
            // allowed to grow materially beyond it.
            flat = if (detected) {
                reconcileQuad(full.quad, mappedLive, full.confidence, liveConfidence)
            } else {
                insetQuad(mappedLive, 0.004f)
            }
            detected = true
        } else if (detected) {
            // AI quads carry no inset (the classical engine insets 0.2%);
            // a small safe inner crop removes any background rim without
            // eating page content (document margins are far wider).
            flat = insetQuad(full.quad, 0.007f)
        }
        var finalPath = upright.absolutePath
        if (detected && mode != "qr") {
            val cropped = perspectiveCrop(context, upright.absolutePath, flat,
                forcePortraitOutput = mode == "document" || mode == "passport")
            // perspectiveCrop returns the input path on matrix failure;
            // never silently keep the full frame in that case.
            if (cropped != upright.absolutePath) {
                finalPath = cropped
                bakeOrientation(context, File(finalPath), forcePortrait)
            } else {
                detected = false
            }
        }
        if (!detected) bakeOrientation(context, File(finalPath), forcePortrait)
        return Processed(finalPath, upright.absolutePath, flat, detected)
    }

    private fun quadArea(q: FloatArray): Float {
        var area2 = 0f
        for (i in 0 until 4) {
            val j = (i + 1) % 4
            area2 += q[i * 2] * q[j * 2 + 1] - q[j * 2] * q[i * 2 + 1]
        }
        return kotlin.math.abs(area2) / 2f
    }

    /** Pull every corner [fraction] of the way toward the centroid. */
    private fun insetQuad(q: FloatArray, fraction: Float): FloatArray {
        var cx = 0f; var cy = 0f
        for (i in 0 until 4) { cx += q[i * 2]; cy += q[i * 2 + 1] }
        cx /= 4f; cy /= 4f
        return FloatArray(8) { i ->
            val c = if (i % 2 == 0) cx else cy
            (q[i] + (c - q[i]) * fraction).coerceIn(0f, 1f)
        }
    }

    /**
     * Reconcile the final full-frame quad with the confident live outline.
     * Both are TL/TR/BR/BL in full-capture coordinates. When the final quad
     * expands beyond the live one (dark background rim), shrinks onto the
     * text block, or disagrees strongly, the live outline the user saw
     * wins. When they agree, blend toward the final model by confidence,
     * then inset slightly so no rim survives.
     */
    private fun reconcileQuad(
        finalQuad: FloatArray, liveQuad: FloatArray,
        finalConfidence: Float, liveConfidence: Float
    ): FloatArray {
        val liveArea = quadArea(liveQuad)
        val finalArea = quadArea(finalQuad)
        if (liveArea <= 0f || finalArea <= 0f) return insetQuad(liveQuad, 0.004f)
        var meanDiff = 0f
        for (i in 0 until 8) meanDiff += kotlin.math.abs(finalQuad[i] - liveQuad[i])
        meanDiff /= 8f
        val areaRatio = finalArea / liveArea
        if (areaRatio > 1.025f || areaRatio < 0.80f || meanDiff > 0.035f) {
            return insetQuad(liveQuad, 0.004f)
        }
        val finalWeight = (0.25f + (finalConfidence - liveConfidence))
            .coerceIn(0.15f, 0.45f)
        val blended = FloatArray(8) {
            liveQuad[it] + (finalQuad[it] - liveQuad[it]) * finalWeight
        }
        // Even a blended quad must not end up wider than the live outline.
        return if (quadArea(blended) > liveArea * 1.01f) {
            insetQuad(liveQuad, 0.004f)
        } else {
            insetQuad(blended, 0.007f)
        }
    }

    /** Map normalized analysis-frame quad into full-capture coordinates. */
    private fun mapLiveQuad(quad: FloatArray, liveAspect: Float, path: String): FloatArray {
        if (liveAspect <= 0f) return quad.copyOf()
        val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(path, opts)
        if (opts.outWidth <= 0 || opts.outHeight <= 0) return quad.copyOf()
        val captureAspect = opts.outWidth.toFloat() / opts.outHeight.toFloat()
        // Analysis and capture share the sensor centre; the narrower field
        // of view is centred inside the wider one.
        return FloatArray(8) { i ->
            val v = quad[i]
            val mapped = if (i % 2 == 0) {
                if (captureAspect > liveAspect)
                    0.5f + (v - 0.5f) * (liveAspect / captureAspect) else v
            } else {
                if (captureAspect < liveAspect)
                    0.5f + (v - 0.5f) * (captureAspect / liveAspect) else v
            }
            mapped.coerceIn(0f, 1f)
        }
    }

    /** Bake EXIF orientation into pixels, downsampling huge captures. */
    fun bakeExif(file: File): File {
        try {
            val orientation = FileInputStream(file).use { input ->
                ExifInterface(input).getAttributeInt(
                    ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL)
            }
            val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(file.absolutePath, opts)
            val huge = max(opts.outWidth, opts.outHeight) > 4200
            if (!huge && (orientation == ExifInterface.ORIENTATION_NORMAL ||
                    orientation == ExifInterface.ORIENTATION_UNDEFINED)) return file
            // loadBitmap downsamples to <=4200 and applies EXIF; decoding a
            // 50MP capture at full size used to OOM and silently leave the
            // sideways EXIF file untouched.
            val bmp = loadBitmap(file.absolutePath, 4200)
            FileOutputStream(file).use { bmp.compress(Bitmap.CompressFormat.JPEG, 97, it) }
            bmp.recycle()
        } catch (e: Exception) { /* keep original */ }
        return file
    }

    /** ML Kit line-direction evidence: rotation, line count, median angle. */
    private fun mlKitTextRotation(sample: Bitmap): Triple<Int, Int, Double> {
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
            if (angles.size < 2) return Triple(0, angles.size, 0.0)
            angles.sort()
            val median = angles[angles.size / 2]
            val rotation = when {
                median < 45 || median >= 315 -> 0
                median < 135 -> 270
                median < 225 -> 180
                else -> 90
            }
            Triple(rotation, angles.size, median)
        } catch (e: Exception) { Triple(0, 0, 0.0) }
    }

    private fun ensureTessData(context: Context): String {
        val base = File(context.filesDir, "tesseract")
        val tessDir = File(base, "tessdata").apply { mkdirs() }
        for (lang in listOf("ara", "eng")) {
            val out = File(tessDir, "$lang.traineddata")
            val assetSize = try {
                context.assets.openFd("tessdata/$lang.traineddata").use { it.length }
            } catch (e: Exception) { -1L }
            if (!out.exists() || (assetSize > 0 && out.length() != assetSize)) {
                context.assets.open("tessdata/$lang.traineddata").use { input ->
                    FileOutputStream(out).use { input.copyTo(it) }
                }
            }
        }
        return base.absolutePath
    }

    /**
     * OCR-score (Tesseract ara+eng) the given candidate rotations and
     * return the winner only on a clear margin. Arabic pages defeat the
     * Latin ML Kit recognizer, whose few spurious lines used to rotate an
     * already-upright portrait page sideways.
     */
    private fun tesseractBestRotation(
        context: Context, sample: Bitmap, candidates: IntArray
    ): Int {
        val tess = TessBaseAPI()
        try {
            if (!tess.init(ensureTessData(context), "ara+eng")) return 0
            tess.pageSegMode = TessBaseAPI.PageSegMode.PSM_AUTO
            fun score(rotation: Int): Pair<Double, Int> {
                val img = rotateBitmap(sample, rotation)
                tess.setImage(img)
                val text = tess.utF8Text ?: ""
                val letters = text.count { it.isLetter() }
                val conf = try { tess.meanConfidence() } catch (e: Exception) { 0 }
                if (img !== sample) img.recycle()
                return (conf * (1.0 + kotlin.math.ln(1.0 + letters)) + letters * 0.5) to letters
            }
            val base = score(0)
            var bestRotation = 0
            var best = base
            for (rotation in candidates) {
                if (rotation == 0) continue
                val candidate = score(rotation)
                if (candidate.first > best.first) { best = candidate; bestRotation = rotation }
            }
            return if (bestRotation != 0 && best.second >= 8 &&
                best.first > base.first * 1.18 + 4) bestRotation else 0
        } catch (e: Exception) {
            return 0
        } finally {
            try { tess.recycle() } catch (e: Exception) { /* ignore */ }
        }
    }

    fun bakeOrientation(context: Context, file: File, forcePortrait: Boolean): File {
        try {
            val orientation = FileInputStream(file).use { input ->
                ExifInterface(input).getAttributeInt(
                    ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL)
            }
            var bmp = loadBitmap(file.absolutePath, 4200)
            var changed = orientation != ExifInterface.ORIENTATION_NORMAL &&
                orientation != ExifInterface.ORIENTATION_UNDEFINED
            val scale = 1100f / max(bmp.width, bmp.height)
            val sample = if (scale < 1f) Bitmap.createScaledBitmap(
                bmp, max(1, (bmp.width * scale).toInt()), max(1, (bmp.height * scale).toInt()), true) else bmp
            val portrait = bmp.height >= bmp.width
            var rotation = 0
            if (forcePortrait && portrait) {
                // A portrait document crop is already the right way up or
                // upside down — NEVER rotate it 90/270 on text evidence.
                // Only a clear 180 verdict (many consistent ML Kit lines,
                // or Tesseract ara+eng scoring) flips it.
                val (mlRotation, lines, median) = mlKitTextRotation(sample)
                rotation = if (mlRotation == 180 && lines >= 4 &&
                    median in 155.0..205.0) 180
                    else tesseractBestRotation(context, sample, intArrayOf(180))
            } else if (forcePortrait && !portrait) {
                // Sideways page: choose the direction that reads upright.
                val (mlRotation, lines, _) = mlKitTextRotation(sample)
                rotation = if ((mlRotation == 90 || mlRotation == 270) && lines >= 4)
                    mlRotation
                    else tesseractBestRotation(context, sample, intArrayOf(90, 270))
                if (rotation == 0) rotation = 90
            } else {
                val (mlRotation, lines, _) = mlKitTextRotation(sample)
                rotation = if (lines >= 4) mlRotation
                    else tesseractBestRotation(context, sample, intArrayOf(90, 180, 270))
            }
            if (sample !== bmp) sample.recycle()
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

    /**
     * Decode with an EXACT cap (v4.10): power-of-two sampling alone
     * left the long side anywhere in [maxDim, 2*maxDim) — a 3200 cap
     * really decoded up to 6399px, which OOM-failed dewarp/filter on
     * the phone. Now sampling bounds the decode peak, then an exact
     * scale enforces maxDim and (when > 0) maxPixels precisely.
     */
    fun loadBitmap(path: String, maxDim: Int = 4200, maxPixels: Long = 0L): Bitmap {
        val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(path, opts)
        var sample = 1
        while (max(opts.outWidth, opts.outHeight) / (sample * 2) >= maxDim) sample *= 2
        val o2 = BitmapFactory.Options().apply { inSampleSize = sample }
        val decoded = BitmapFactory.decodeFile(path, o2) ?: throw IllegalArgumentException("صورة غير صالحة")
        val oriented = try {
            val orientation = FileInputStream(path).use { input ->
                ExifInterface(input).getAttributeInt(
                    ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL)
            }
            applyExifOrientation(decoded, orientation)
        } catch (e: Exception) { decoded }
        return capBitmap(oriented, maxDim, maxPixels)
    }

    /** Exact downscale so long side <= [maxDim] and pixels <= [maxPixels] (0 = no pixel cap). */
    fun capBitmap(src: Bitmap, maxDim: Int, maxPixels: Long = 0L): Bitmap {
        var scale = 1.0
        val longSide = max(src.width, src.height)
        if (maxDim > 0 && longSide > maxDim) scale = min(scale, maxDim.toDouble() / longSide)
        val pixels = src.width.toLong() * src.height.toLong()
        if (maxPixels > 0 && pixels > maxPixels) {
            scale = min(scale, kotlin.math.sqrt(maxPixels.toDouble() / pixels.toDouble()))
        }
        if (scale >= 1.0) return src
        val nw = max(1, (src.width * scale).toInt())
        val nh = max(1, (src.height * scale).toInt())
        val out = Bitmap.createScaledBitmap(src, nw, nh, true)
        if (out !== src) src.recycle()
        return out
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

    /**
     * Smart quad detection (multi-strategy candidates + confidence scoring,
     * see DocumentDetector). Consumes/recycles [full]. On low confidence it
     * returns a full-frame quad with detected=false so callers keep the whole
     * page instead of applying a wrong crop.
     */
    fun detectCornersBitmap(full: Bitmap): Pair<FloatArray, Boolean> {
        val result = DocumentDetector.detect(full)
        full.recycle()
        return result.quad to result.detected
    }

    /** Same detection with confidence; consumes/recycles [full]. */
    fun detectWithConfidence(full: Bitmap): DocumentDetector.Result {
        val result = DocumentDetector.detect(full)
        full.recycle()
        return result
    }

    fun perspectiveCrop(
        context: Context, path: String, flat: FloatArray,
        forcePortraitOutput: Boolean = false
    ): String {
        val src = loadBitmap(path, 4200)
        val w = src.width.toFloat(); val h = src.height.toFloat()
        var srcPts = FloatArray(8)
        for (i in 0 until 4) {
            srcPts[i * 2] = flat[i * 2].coerceIn(0f, 1f) * w
            srcPts[i * 2 + 1] = flat[i * 2 + 1].coerceIn(0f, 1f) * h
        }
        fun dist(a: Int, b: Int): Float {
            val dx = srcPts[a * 2] - srcPts[b * 2]; val dy = srcPts[a * 2 + 1] - srcPts[b * 2 + 1]
            return kotlin.math.sqrt(dx * dx + dy * dy)
        }
        var outW = max(200, ((dist(0, 1) + dist(3, 2)) / 2f).toInt())
        var outH = max(200, ((dist(0, 3) + dist(1, 2)) / 2f).toInt())
        if (forcePortraitOutput && outW > outH) {
            // Corner ordering made a long side the top edge, so the crop
            // would come out landscape/sideways. Rotate the corner start
            // by one so a short side is on top and the page is portrait;
            // bakeOrientation then resolves a possible 180 flip.
            srcPts = FloatArray(8) { i -> srcPts[(i + 2) % 8] }
            val tmp = outW; outW = outH; outH = tmp
        }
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
